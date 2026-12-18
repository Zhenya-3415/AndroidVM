// Author: @Zhenya3415 (TG)
#include <dlfcn.h>
#include <fcntl.h>
#include <unistd.h>

#include <cerrno>
#include <cstdio>

#include "../core/common.h"
#include "../core/exec.h"
#include "../core/log.h"
#include "../core/rootsock.h"
#include "modules.h"

namespace avm {

namespace {
// Сколько ждать ответа на запрос root (Magisk показывает окно подтверждения)
constexpr int kRootTimeoutMs = 20000;

// Способы вызвать su. KernelSU перехватывает именно /system/bin/su, поэтому полный путь надёжнее поиска по PATH
const char* const kSuCandidates[] = {
    "su", "/system/bin/su", "/system/xbin/su", "/debug_ramdisk/su", "/sbin/su", "/data/adb/ksu/bin/su",
};

std::string selinuxWithoutRoot(const char* tag) {
    int fd = ::open("/sys/fs/selinux/enforce", O_RDONLY | O_CLOEXEC);
    if (fd < 0) {
        // Если чтение запрещает сама политика, значит она применяется
        MLOGD(tag, "/sys/fs/selinux/enforce: open errno=%d", errno);
        return errno == EACCES ? "enforcing" : "unknown";
    }
    char c = 0;
    ssize_t n = ::read(fd, &c, 1);
    ::close(fd);
    if (n == 1 && c == '0') return "permissive";
    if (n == 1 && c == '1') return "enforcing";
    return "unknown";
}

std::string clip(const std::string& s) {
    std::string t = trim(s);
    return t.size() > 160 ? t.substr(0, 160) + "..." : t;
}
}  // namespace

// Путь к helper: он лежит рядом с самой библиотекой (nativeLibraryDir)
std::string helperPath() {
    Dl_info info{};
    if (!::dladdr(reinterpret_cast<const void*>(&securityModule), &info) || !info.dli_fname) return {};
    const std::string self = info.dli_fname;
    const size_t slash = self.rfind('/');
    return (slash == std::string::npos ? std::string(".") : self.substr(0, slash)) + "/libavmroot.so";
}

// Слушающий сокет со случайным именем. -1 при ошибке
int listenRoot(std::string* name) {
    unsigned char random[16];
    if (::getentropy(random, sizeof random) != 0) return -1;
    *name = "avm.root.";
    for (unsigned char byte : random) {
        char hex[3];
        std::snprintf(hex, sizeof hex, "%02x", byte);
        *name += hex;
    }
    sockaddr_un addr;
    const socklen_t len = abstractAddress(*name, &addr);
    const int fd = ::socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC | SOCK_NONBLOCK, 0);
    if (fd >= 0 && (::bind(fd, reinterpret_cast<sockaddr*>(&addr), len) != 0 || ::listen(fd, 8) != 0)) {
        ::close(fd);
        return -1;
    }
    return fd;
}

// Разбирает очередь подключений: true, если среди них есть процесс с uid 0 (по данным ядра, SO_PEERCRED).
// Данные подключения сохраняются, даже когда сам helper уже завершился
bool acceptedRoot(int server) {
    bool root = false;
    for (int fd; (fd = ::accept4(server, nullptr, nullptr, SOCK_CLOEXEC)) >= 0; ::close(fd)) {
        ucred peer{};
        socklen_t len = sizeof peer;
        if (::getsockopt(fd, SOL_SOCKET, SO_PEERCRED, &peer, &len) == 0 && peer.uid == 0) root = true;
    }
    return root;
}

bool securityModule(ModuleContext& ctx) {
    const char* tag = ctx.name().c_str();
    ctx.beat();

    // MagiskSU отвечает на -v и -V сам, без запроса root: тип и версия известны даже без выданных прав
    std::string manager;
    std::string version;
    for (const char* cand : kSuCandidates) {
        ExecOptions opt;
        opt.timeoutMs = 5000;
        opt.tick = [&ctx] { ctx.beat(); };
        if (!containsIgnoreCase(execute({cand, "-v"}, opt).output, ":MAGISKSU")) continue;
        manager = "magisk";
        const ExecResult code = execute({cand, "-V"}, opt);
        if (code.ok()) version = trim(code.output);
        break;
    }

    // Перебираем способы вызова su. Root подтверждён, только когда ядро сообщает uid 0 у процесса,
    // который подключился к нашему сокету: тексту вывода su доверия нет
    std::string name;
    const int server = listenRoot(&name);
    const std::string helper = helperPath();
    if (server < 0 || helper.empty()) {
        if (server >= 0) ::close(server);
        MLOGE(tag, "root: failed to prepare the check (errno=%d)", errno);
        return false;
    }
    const std::string command = "'" + helper + "' " + name;
    std::string su;
    bool timedOut = false;
    bool denied = false;
    bool blocked = false;
    bool suStarted = false;  // хотя бы один вариант su реально запустился
    for (const char* cand : kSuCandidates) {
        ExecOptions opt;
        opt.timeoutMs = kRootTimeoutMs;
        opt.tick = [&ctx] { ctx.beat(); };
        ExecResult id = execute({cand, "-c", command}, opt);
        MLOGD(tag, "%s: started=%d exit=%d signal=%d timeout=%d out='%s'", cand, id.started, id.exitCode,
              id.signal, id.timedOut, clip(id.output).c_str());
        if (id.started) suStarted = true;
        if (acceptedRoot(server)) {
            su = cand;
            break;
        }
        if (id.timedOut) {
            // Окно подтверждения не закрыли: другие способы не пробуем, чтобы не открывать его снова
            timedOut = true;
            MLOGW(tag, "root: no response to the request within %d ms", kRootTimeoutMs);
            break;
        }
        // su выполнил helper, но тому не дали подключиться (политика SELinux)
        if (id.output.find("avmroot:") != std::string::npos) {
            blocked = true;
            break;
        }
        // Менеджер ответил явным отказом: остальные пути приведут к тому же и лишь повторят окно запроса
        if (id.started && containsIgnoreCase(id.output, "denied")) {
            MLOGW(tag, "root: manager denied access (%s)", cand);
            denied = true;
            break;
        }
    }

    ::close(server);

    // granted — ядро подтвердило uid 0; denied — менеджер явно отказал; unknown — окно запроса не закрыли
    // или helper не смог подключиться; missing — su есть, но root этому приложению не выдан;
    // nosu — su на устройстве не нашёлся вовсе (ни один способ вызова не запустился)
    const bool suExists = suStarted || !manager.empty();
    std::string root = !su.empty() ? "granted"
                       : (timedOut || blocked ? "unknown"
                          : (denied ? "denied" : (suExists ? "missing" : "nosu")));

    std::string selinux;
    if (!su.empty()) {
        // «su -v»: версия su, по ней видно Magisk или KernelSU
        ExecOptions vOpt;
        vOpt.timeoutMs = 5000;
        vOpt.tick = [&ctx] { ctx.beat(); };
        ExecResult ver = execute({su, "-v"}, vOpt);
        if (manager.empty() && ver.ok()) {
            if (containsIgnoreCase(ver.output, "SUPERSU")) manager = "supersu";
            else if (containsIgnoreCase(ver.output, "MAGISK")) manager = "magisk";
            else if (containsIgnoreCase(ver.output, "KernelSU") || containsIgnoreCase(ver.output, "KSU"))
                manager = "kernelsu";
            else if (containsIgnoreCase(ver.output, "APatch")) manager = "apatch";
        }
        // Версия не подсказала: смотрим на служебные файлы менеджеров
        if (manager.empty()) {
            ExecOptions mOpt;
            mOpt.timeoutMs = 5000;
            mOpt.tick = [&ctx] { ctx.beat(); };
            ExecResult m = execute(
                {su, "-c",
                 "[ -e /data/adb/ksud ] && echo ksu; [ -e /data/adb/apd ] && echo apatch; "
                 "[ -e /data/adb/magisk ] && echo magisk; true"},
                mOpt);
            if (m.started && !m.timedOut) {
                if (m.output.find("ksu") != std::string::npos) manager = "kernelsu";
                else if (m.output.find("apatch") != std::string::npos) manager = "apatch";
                else if (m.output.find("magisk") != std::string::npos) manager = "magisk";
            }
        }

        ExecOptions gOpt;
        gOpt.timeoutMs = 5000;
        gOpt.tick = [&ctx] { ctx.beat(); };
        ExecResult g = execute({su, "-c", "getenforce"}, gOpt);
        std::string out = toLower(trim(g.output));
        if (g.ok() && (out == "enforcing" || out == "permissive")) selinux = out;
    }
    if (selinux.empty()) selinux = selinuxWithoutRoot(tag);

    // SuperSU запрещён: его root не используется ни одним модулем
    if (manager == "supersu") {
        MLOGW(tag, "root: SuperSU is not supported");
        root = "unsupported";
        su.clear();
    }

    ctx.set("root", root);
    ctx.set("root_manager", manager);
    ctx.set("root_version", version);
    ctx.set("selinux", selinux);
    ctx.set("su", su);
    MLOGI(tag, "SELinux: %s, root: %s, su: %s, manager: %s", selinux.c_str(), root.c_str(),
          su.empty() ? "-" : su.c_str(), manager.empty() ? "-" : manager.c_str());
    return true;
}

}  // namespace avm
