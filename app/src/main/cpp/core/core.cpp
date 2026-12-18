// Author: @Zhenya3415 (TG)
#include "core.h"

#include <unistd.h>

#include <condition_variable>
#include <cstdlib>
#include <ctime>
#include <stdexcept>
#include <thread>

#include "archive.h"
#include "crash.h"
#include "fs.h"
#include "log.h"
#include "session.h"
#include "../modules/modules.h"

namespace avm {

bool runWithTimeout(int timeoutMs, std::function<void()> fn) {
    struct Shared {
        std::mutex mu;
        std::condition_variable cv;
        bool done = false;
    };
    auto sh = std::make_shared<Shared>();
    try {
        std::thread([sh, fn = std::move(fn)] {
            try { fn(); } catch (...) {}
            std::lock_guard<std::mutex> lk(sh->mu);
            sh->done = true;
            sh->cv.notify_all();
        }).detach();
    } catch (...) {
        return false;
    }
    std::unique_lock<std::mutex> lk(sh->mu);
    return sh->cv.wait_for(lk, std::chrono::milliseconds(timeoutMs), [&] { return sh->done; });
}

Json infoToJson(const ModuleInfo& i) {
    Json o = Json::object();
    o.set("name", Json::string(i.name));
    o.set("state", Json::string(stateName(i.state)));
    o.set("critical", Json::boolean(i.critical));
    o.set("service", Json::boolean(i.service));
    o.set("restarts", Json::number(i.restarts));
    o.set("abandoned", Json::number(i.abandoned));
    o.set("error", Json::string(i.error));
    return o;
}

Json modulesToJson(const std::vector<ModuleInfo>& list) {
    Json a = Json::array();
    for (const auto& i : list) a.push(infoToJson(i));
    return a;
}

Json resultToJson(const std::map<std::string, std::string>& result) {
    Json o = Json::object();
    for (const auto& kv : result) o.set(kv.first, Json::string(kv.second));
    return o;
}

Core& Core::get() {
    static Core instance;
    return instance;
}

bool Core::init(const std::string& dataDir, const std::string& externalDir) {
    std::lock_guard<std::mutex> lk(mu_);
    if (initialized_) return true;
    paths_ = Paths::forDataDir(dataDir, externalDir);

    bool dirsOk = true;
    for (const auto* d : {&paths_.dataDir, &paths_.logsDir, &paths_.updaterDir, &paths_.containersDir,
                          &paths_.machinesDir, &paths_.pendingDir}) {
        dirsOk = makeDirs(*d) && dirsOk;
    }
    makeDirs(paths_.evidenceDir);  // не критично: без него просто не будет улик
    // /sdcard/AVM/{logs,crash-reports}: нужен доступ ко всем файлам. Без него каталогов не создать, но это не
    // «сбой хранилища»: Kotlin-часть не пускает дальше настройки, пока доступ не выдан, а дамп аварии ждёт в crash-pending/
    const bool externalOk = makeDirs(paths_.savedLogsDir) && makeDirs(paths_.crashReportsDir);

    // Сначала подбираем дамп прошлой аварии: логи ещё не затёрты новым запуском
    std::string recovered = crash::recoverPending(paths_);

    Logger& log = Logger::get();
    settings_.load(paths_.settingsFile);
    LogSetting level = LogSetting::Info;
    parseLogSetting(settings_.getString("log_level"), &level);
    logstore::setSegmentBytes(logstore::kDefaultSegment);   // лимит сегмента зафиксирован в коде: 16 МБ
    if (!log.open(paths_.latestLog, paths_.modulesLog, level)) {
        // Журнал недоступен: работаем дальше, пишет только logcat
        dirsOk = false;
    }
    settings_.setChangeListener([](const std::string& key) {
        if (key == "log_level") {
            LogSetting s;
            if (parseLogSetting(Core::get().settings().getString("log_level"), &s)) Logger::get().setSetting(s);
        }
    });

    autoDeleted_ = 0;
    autoCleanup();

    ALOGI("core", "AVM core started, data: %s, log level: %s", dataDir.c_str(), logSettingName(level));
    if (!dirsOk) ALOGW("core", "not all directories are writable");
    if (!externalOk) ALOGW("core", "%s is not writable (no all-files access?)", paths_.externalDir.c_str());
    if (!recovered.empty()) ALOGW("core", "previous run ended abnormally, report: %s", recovered.c_str());

    crash::installSignalHandlers(paths_);

    // Этапы запуска. Сначала поднимается логгер (он ждёт вывод системы и пишет в tmp/, а не копит в памяти),
    // потом снимок телефона. У каждого этапа свой таймаут; не уложился — отчёт о сбое в /sdcard/AVM/crash-reports
    session::init(paths_);
    session::runStage("logger", 3000, [] {
        if (!session::startRecorder("app", "")) throw std::runtime_error("recorder did not start");
    });
    session::runStage("snapshot", 3000, [] { session::collectBasicSnapshot(); });

    supervisor_ = std::make_unique<Supervisor>();
    supervisor_->setListener([this](const Event& e) {
        session::onModuleEvent(e, *supervisor_);
        std::function<void(const Event&)> fw;
        {
            std::lock_guard<std::mutex> lk(fwMu_);
            fw = forwarder_;
        }
        if (fw) fw(e);
    });
    supervisor_->setFatalHandler([this](const std::string& m, const std::string& r) { onFatal(m, r); });
    exitHandler_ = [](const std::string&) { _exit(70); };
    registerModules();
    initialized_ = true;
    return true;
}

void Core::registerModules() {
    ModuleSpec storage;
    storage.name = "storage";
    storage.critical = true;
    storage.run = [this](ModuleContext& ctx) {
        for (const auto* d : {&paths_.dataDir, &paths_.logsDir, &paths_.updaterDir, &paths_.containersDir,
                              &paths_.machinesDir}) {
            ctx.beat();
            if (!makeDirs(*d) || !probeWritable(*d)) {
                ctx.fail("directory is not writable: " + *d);
                return false;
            }
        }
        MLOGI("storage", "data directories are writable");
        return true;
    };
    supervisor_->add(storage);

    // Фоновая запись настроек. Если зависнет или упадёт 3 раза подряд, настройки не сохраняются,
    // поэтому модуль критичный: программа завершается, а при выходе настройки сбрасываются аварийно
    ModuleSpec settings;
    settings.name = "settings";
    settings.critical = true;
    settings.service = true;
    settings.deps = {"storage"};
    settings.heartbeatTimeoutMs = 6000;
    settings.run = [this](ModuleContext& ctx) {
        ctx.ready();
        int failedWrites = 0;
        while (!ctx.cancelled()) {
            ctx.beat();
            if (!settings_.waitDirty(300)) continue;
            if (!ctx.sleepMs(100)) break;  // пауза, чтобы собрать несколько быстрых изменений в одну запись
            ctx.beat();
            if (settings_.writeIfDirty()) {
                failedWrites = 0;
            } else if (++failedWrites >= 3) {
                ctx.fail("failed to write settings.json 3 times in a row");
                return false;
            } else if (!ctx.sleepMs(500)) {
                break;
            }
        }
        return true;
    };
    supervisor_->add(settings);

    ModuleSpec device;
    device.name = "device";
    device.run = deviceModule;
    supervisor_->add(device);

    ModuleSpec security;
    security.name = "security";
    security.run = securityModule;
    supervisor_->add(security);

    ModuleSpec virt;
    virt.name = "virt";
    virt.deps = {"security"};
    virt.run = virtModule;
    supervisor_->add(virt);

    ModuleSpec support;
    support.name = "support";
    support.deps = {"device", "virt"};
    support.run = supportModule;
    supervisor_->add(support);

    hooks_.emplace_back("settings", [this] { settings_.flushNow(); });  // mu_ уже занят в init()
}

void Core::start() {
    std::lock_guard<std::mutex> lk(mu_);
    if (!initialized_ || started_) return;
    started_ = true;
    // Разрешения сообщает Kotlin-часть подсказками до запуска модулей
    session::runStage("permissions", 1000, [] { session::collectPermissions(); });
    supervisor_->start();
}

void Core::addFatalHook(const std::string& name, std::function<void()> fn) {
    std::lock_guard<std::mutex> lk(mu_);
    hooks_.emplace_back(name, std::move(fn));
}

void Core::setExitHandler(std::function<void(const std::string&)> fn) {
    std::lock_guard<std::mutex> lk(mu_);
    exitHandler_ = std::move(fn);
}

int Core::resetSettings() {
    const int changed = settings_.resetToFactory({});
    settings_.flushNow();
    ALOGI("core", "settings reset to factory defaults (%d keys changed)", changed);
    return changed;
}

int64_t Core::clearCache() {
    int64_t freed = Logger::get().clearFiles();
    freed += session::clearTemp();
    // Все краш-отчёты и сохранённые логи на /sdcard/AVM стираются без остатков. updater/, containers/ и machines/ не трогаем
    for (const std::string& dir : {paths_.crashReportsDir, paths_.savedLogsDir, paths_.pendingDir, paths_.evidenceDir}) {
        freed += removeFilesIn(dir);
    }
    ALOGI("core", "logs and temporary files cleared, %lld bytes freed", static_cast<long long>(freed));
    return freed;
}

void Core::flush() { settings_.flushNow(); }

void Core::setEventForwarder(std::function<void(const Event&)> fn) {
    std::lock_guard<std::mutex> lk(fwMu_);
    forwarder_ = std::move(fn);
}

void Core::onFatal(const std::string& module, const std::string& reason) {
    crash("critical module '" + module + "': " + reason, true);
}

std::string Core::crash(const std::string& reason, bool requestExit) {
    std::vector<std::pair<std::string, std::function<void()>>> hooks;
    std::function<void(const std::string&)> exitFn;
    {
        std::lock_guard<std::mutex> lk(mu_);
        hooks = hooks_;
        exitFn = exitHandler_;
    }
    ALOGE("core", "EMERGENCY SHUTDOWN: %s", reason.c_str());

    // Сохранение критичных данных. Каждая операция с таймаутом: зависший диск не должен
    // помешать выйти
    for (const auto& h : hooks) {
        bool ok = runWithTimeout(2000, h.second);
        ALOGI("core", "flush '%s': %s", h.first.c_str(), ok ? "done" : "did not finish within 2 s");
    }

    // Отчёт о сбое в /sdcard/AVM/crash-reports (снимок, модули, хвосты логгеров). С таймаутом: диск может висеть
    {
        std::string why = reason;
        runWithTimeout(3000, [why] { session::writeBugReport("EMERGENCY SHUTDOWN: " + why); });
    }

    // Всё нужное копируется: если сборка зависнет, брошенный поток не должен трогать чужие переменные
    auto archivePtr = std::make_shared<std::string>();
    Paths paths = paths_;
    std::string fallback = settings_.snapshotJson();
    std::string modules = Logger::get().modulesRingText();
    time_t now = time(nullptr);
    bool ok = runWithTimeout(5000, [archivePtr, paths, modules, fallback, now] {
        *archivePtr = crash::writeArchive(paths, modules, fallback, now);
    });
    std::string archive = ok ? *archivePtr : std::string();
    if (archive.empty()) ALOGE("core", "failed to build the crash report");
    else ALOGE("core", "crash report: %s", archive.c_str());

    if (requestExit && exitFn) exitFn(archive);
    return archive;
}

int Core::autoCleanup() {
    const int days = atoi(settings_.getString("autodelete_days").c_str());
    const time_t now = time(nullptr);
    const int removed = pruneArchives(paths_.crashReportsDir, "crash", days, kMaxCrashReports, now) +
                        pruneArchives(paths_.savedLogsDir, "logs", days, 0, now);
    if (removed > 0) {
        autoDeleted_ += removed;
        ALOGW("core", "auto-delete removed %d crash reports and logs (retention: %d days)", removed, days);
    }
    return removed;
}

void Core::resetForTest() {
    std::lock_guard<std::mutex> lk(mu_);
    if (supervisor_) supervisor_->stop();
    supervisor_.reset();
    hooks_.clear();
    initialized_ = false;
    started_ = false;
    Logger::get().close();
}

}  // namespace avm
