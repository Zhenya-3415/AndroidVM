// Author: @Zhenya3415 (TG)
// JNI-мост к ru.zhenya3415.androidvm.Native. Имена функций: Java_ru_zhenya3415_androidvm_Native_<имя>
#include <jni.h>
#include <unistd.h>

#include <ctime>
#include <mutex>
#include <string>
#include <thread>

#include "../core/archive.h"
#include "../core/core.h"
#include "../core/exec.h"
#include "../core/log.h"
#include "../core/platform.h"

using namespace avm;

namespace {

JavaVM* gVm = nullptr;
std::mutex gCbMu;
jobject gCallback = nullptr;  // глобальная ссылка на Native.Callback
jmethodID gOnEvent = nullptr;
jmethodID gOnFatal = nullptr;

// Строка для NewStringUTF: только корректный UTF-8 из 1–3 байт, остальное заменяется на '?'
// (некорректные байты из свойств или логов не должны ронять ART)
std::string sanitizeUtf8(const std::string& in) {
    std::string out;
    out.reserve(in.size());
    size_t i = 0;
    while (i < in.size()) {
        unsigned char c = static_cast<unsigned char>(in[i]);
        size_t len = c < 0x80 ? 1 : (c >= 0xC2 && c <= 0xDF) ? 2 : (c >= 0xE0 && c <= 0xEF) ? 3 : 0;
        bool ok = len > 0 && i + len <= in.size();
        for (size_t k = 1; ok && k < len; k++) ok = (static_cast<unsigned char>(in[i + k]) & 0xC0) == 0x80;
        if (ok && len == 1 && c == 0) ok = false;
        if (ok) {
            out.append(in, i, len);
            i += len;
        } else {
            out.push_back('?');
            i += 1;
        }
    }
    return out;
}

jstring toJString(JNIEnv* env, const std::string& s) { return env->NewStringUTF(sanitizeUtf8(s).c_str()); }

std::string fromJString(JNIEnv* env, jstring js) {
    if (!js) return std::string();
    const char* chars = env->GetStringUTFChars(js, nullptr);
    if (!chars) return std::string();
    std::string s(chars);
    env->ReleaseStringUTFChars(js, chars);
    return s;
}

// Выполняет fn в потоке, прикреплённом к JVM (поток модуля/планировщика)
template <typename F>
void withEnv(F fn) {
    if (!gVm) return;
    JNIEnv* env = nullptr;
    bool attached = false;
    if (gVm->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6) == JNI_EDETACHED) {
#ifdef __ANDROID__
        if (gVm->AttachCurrentThread(&env, nullptr) != JNI_OK) return;
#else
        if (gVm->AttachCurrentThread(reinterpret_cast<void**>(&env), nullptr) != JNI_OK) return;
#endif
        attached = true;
    }
    if (env) {
        fn(env);
        if (env->ExceptionCheck()) env->ExceptionClear();
    }
    if (attached) gVm->DetachCurrentThread();
}

void notifyEvent(const Event& ev) {
    jobject cb;
    jmethodID mid;
    {
        std::lock_guard<std::mutex> lk(gCbMu);
        cb = gCallback;
        mid = gOnEvent;
    }
    if (!cb || !mid) return;
    std::string json = infoToJson(ev.info).dump(-1);
    withEnv([&](JNIEnv* env) {
        jstring name = toJString(env, ev.info.name);
        jstring data = toJString(env, json);
        env->CallVoidMethod(cb, mid, name, data);
        env->DeleteLocalRef(name);
        env->DeleteLocalRef(data);
    });
}

void notifyFatal(const std::string& archive) {
    jobject cb;
    jmethodID mid;
    {
        std::lock_guard<std::mutex> lk(gCbMu);
        cb = gCallback;
        mid = gOnFatal;
    }
    if (cb && mid) {
        withEnv([&](JNIEnv* env) {
            jstring path = toJString(env, archive);
            env->CallVoidMethod(cb, mid, path);
            env->DeleteLocalRef(path);
        });
    }
    // Если Java не завершила процесс за 5 секунд (главный поток завис), убиваем его сами
    std::thread([] {
        sleep(5);
        _exit(70);
    }).detach();
}

}  // namespace

extern "C" {

JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM* vm, void*) {
    gVm = vm;
    return JNI_VERSION_1_6;
}

JNIEXPORT jboolean JNICALL Java_ru_zhenya3415_androidvm_Native_nativeInit(JNIEnv* env, jclass, jstring dataDir,
                                                                      jstring externalDir) {
    bool ok = Core::get().init(fromJString(env, dataDir), fromJString(env, externalDir));
    if (ok) Core::get().setExitHandler(notifyFatal);
    return ok ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL Java_ru_zhenya3415_androidvm_Native_nativeSetHint(JNIEnv* env, jclass, jstring key,
                                                                        jstring value) {
    setHint(fromJString(env, key), fromJString(env, value));
}

JNIEXPORT void JNICALL Java_ru_zhenya3415_androidvm_Native_nativeSetCallback(JNIEnv* env, jclass, jobject cb) {
    std::lock_guard<std::mutex> lk(gCbMu);
    if (gCallback) {
        env->DeleteGlobalRef(gCallback);
        gCallback = nullptr;
    }
    if (!cb) return;
    jclass cls = env->GetObjectClass(cb);
    gOnEvent = env->GetMethodID(cls, "onEvent", "(Ljava/lang/String;Ljava/lang/String;)V");
    gOnFatal = env->GetMethodID(cls, "onFatal", "(Ljava/lang/String;)V");
    env->DeleteLocalRef(cls);
    if (!gOnEvent || !gOnFatal) {
        env->ExceptionClear();
        return;
    }
    gCallback = env->NewGlobalRef(cb);
    Core::get().setEventForwarder(notifyEvent);
}

JNIEXPORT void JNICALL Java_ru_zhenya3415_androidvm_Native_nativeStart(JNIEnv*, jclass) { Core::get().start(); }

JNIEXPORT jstring JNICALL Java_ru_zhenya3415_androidvm_Native_nativeGetString(JNIEnv* env, jclass, jstring key) {
    return toJString(env, Core::get().settings().getString(fromJString(env, key)));
}

JNIEXPORT jboolean JNICALL Java_ru_zhenya3415_androidvm_Native_nativeGetBool(JNIEnv* env, jclass, jstring key) {
    return Core::get().settings().getBool(fromJString(env, key)) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL Java_ru_zhenya3415_androidvm_Native_nativeSetString(JNIEnv* env, jclass, jstring key,
                                                                              jstring value) {
    return Core::get().settings().setString(fromJString(env, key), fromJString(env, value)) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL Java_ru_zhenya3415_androidvm_Native_nativeSetBool(JNIEnv* env, jclass, jstring key,
                                                                            jboolean value) {
    return Core::get().settings().setBool(fromJString(env, key), value == JNI_TRUE) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL Java_ru_zhenya3415_androidvm_Native_nativeFlush(JNIEnv*, jclass) { Core::get().flush(); }

JNIEXPORT jint JNICALL Java_ru_zhenya3415_androidvm_Native_nativeResetSettings(JNIEnv*, jclass) {
    return Core::get().resetSettings();
}

JNIEXPORT jlong JNICALL Java_ru_zhenya3415_androidvm_Native_nativeClearCache(JNIEnv*, jclass) {
    return static_cast<jlong>(Core::get().clearCache());
}

// Сколько файлов стёрло автоудаление при запуске (один раз: счётчик обнуляется)
JNIEXPORT jint JNICALL Java_ru_zhenya3415_androidvm_Native_nativeTakeAutoDeleted(JNIEnv*, jclass) {
    return static_cast<jint>(Core::get().takeAutoDeleted());
}

JNIEXPORT jboolean JNICALL Java_ru_zhenya3415_androidvm_Native_nativeRerunModule(JNIEnv* env, jclass, jstring name) {
    return Core::get().supervisor().rerun(fromJString(env, name)) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jstring JNICALL Java_ru_zhenya3415_androidvm_Native_nativeModulesJson(JNIEnv* env, jclass) {
    return toJString(env, modulesToJson(Core::get().supervisor().list()).dump(-1));
}

JNIEXPORT jstring JNICALL Java_ru_zhenya3415_androidvm_Native_nativeModuleResult(JNIEnv* env, jclass, jstring name) {
    return toJString(env, resultToJson(Core::get().supervisor().result(fromJString(env, name))).dump(-1));
}

JNIEXPORT jboolean JNICALL Java_ru_zhenya3415_androidvm_Native_nativeWaitModule(JNIEnv* env, jclass, jstring name,
                                                                               jint timeoutMs) {
    return Core::get().supervisor().waitFor(fromJString(env, name), timeoutMs) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL Java_ru_zhenya3415_androidvm_Native_nativeLog(JNIEnv* env, jclass, jint level, jstring tag,
                                                                    jstring msg) {
    int l = level < 0 ? 0 : (level > 3 ? 3 : level);
    Logger::get().writeRaw(Source::App, static_cast<Level>(l), fromJString(env, tag).c_str(), fromJString(env, msg));
}

JNIEXPORT jstring JNICALL Java_ru_zhenya3415_androidvm_Native_nativeCrash(JNIEnv* env, jclass, jstring reason) {
    // requestExit = false: процесс завершит сама Java после работы собственного обработчика
    return toJString(env, Core::get().crash(fromJString(env, reason), false));
}

JNIEXPORT jint JNICALL Java_ru_zhenya3415_androidvm_Native_nativeExecToFile(JNIEnv* env, jclass, jobjectArray argv,
                                                                           jint timeoutMs, jstring outPath) {
    std::vector<std::string> args;
    jsize n = env->GetArrayLength(argv);
    for (jsize i = 0; i < n; i++) {
        jstring s = static_cast<jstring>(env->GetObjectArrayElement(argv, i));
        args.push_back(fromJString(env, s));
        env->DeleteLocalRef(s);
    }
    ExecOptions opt;
    opt.timeoutMs = timeoutMs;
    opt.outFile = fromJString(env, outPath);
    ExecResult r = execute(args, opt);
    if (!r.started) return -1;
    if (r.timedOut) return -2;
    if (r.signal) return -3;
    return r.exitCode;
}

JNIEXPORT jboolean JNICALL Java_ru_zhenya3415_androidvm_Native_nativeTarGz(JNIEnv* env, jclass, jstring srcDir,
                                                                          jstring outPath) {
    std::string err;
    bool ok = tarGzDirectory(fromJString(env, srcDir), fromJString(env, outPath), &err);
    if (!ok) ALOGE("native", "tar.gz was not created: %s", err.c_str());
    return ok ? JNI_TRUE : JNI_FALSE;
}

// Свободное имя архива в каталоге: «<prefix>-гггг-мм-дд-чч-мм.tar.gz», при занятом имени суффикс -2, -3…
JNIEXPORT jstring JNICALL Java_ru_zhenya3415_androidvm_Native_nativeArchiveName(JNIEnv* env, jclass, jstring dir,
                                                                               jstring prefix) {
    const std::string name = uniqueArchiveName(fromJString(env, dir), fromJString(env, prefix), time(nullptr));
    return env->NewStringUTF(name.c_str());
}

}  // extern "C"
