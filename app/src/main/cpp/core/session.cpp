// Author: @Zhenya3415 (TG)
#include "session.h"

#include <fcntl.h>
#include <poll.h>
#include <signal.h>
#include <spawn.h>
#include <sys/stat.h>
#include <sys/utsname.h>
#include <sys/wait.h>
#include <time.h>
#include <unistd.h>

#include <atomic>
#include <map>
#include <memory>
#include <mutex>
#include <thread>
#include <vector>

#include "archive.h"
#include "common.h"
#include "logstore.h"
#include "core.h"
#include "fs.h"
#include "log.h"
#include "platform.h"

extern char** environ;

namespace avm {
namespace session {

namespace {

// Записи не ограничены ни временем, ни общим размером: на каждую хранится два сегмента (см. logstore.h).
// Оборвавшуюся сама запись монитор перезапускает, если она до этого работала не меньше kRecorderMinUptimeMs:
// быстро упавшую (нет su, отказ) не трогаем, чтобы не повторять окно запроса root
const int64_t kRecorderMinUptimeMs = 10 * 1000;
const int64_t kRecorderRestartDelayMs = 3 * 1000;
const size_t kTailBytes = 24 * 1024;

// Теги, которые нужны для разбора: свои, краши приложения, tombstone, виртуализация и отказы SELinux.
// Фильтр на стороне logcat: конвейер без grep, поэтому строки не копятся в буфере и не теряются при убийстве
const char* const kTags =
    "AVM:V AVM-mod:V AndroidRuntime:V DEBUG:V VirtualizationService:V virtmgr:V crosvm:V auditd:V *:S";

// Только то, что нужно для диагностики и не идентифицирует владельца
const char* const kProps[] = {
    "ro.product.cpu.abi",
    "ro.product.cpu.abilist",
    "ro.product.first_api_level",
    "ro.build.version.security_patch",
    "ro.build.type",
    "ro.build.tags",
    "ro.build.fingerprint",
    "ro.soc.manufacturer",
    "ro.soc.model",
    "ro.board.platform",
    "ro.boot.hypervisor.version",
    "ro.boot.hypervisor.vm.supported",
    "ro.boot.hypervisor.protected_vm.supported",
    "ro.boot.verifiedbootstate",
    "ro.boot.vbmeta.device_state",
    "init.svc.virtualizationservice",
};

// Намеренно не уничтожаются при exit(): detached-поток monitorLoop может ещё работать с ними
std::mutex& gMu = *new std::mutex;
Paths gPaths;
bool gInit = false;
std::vector<std::pair<std::string, std::string>> gSnap;  // порядок вставки сохраняется
std::vector<Stage> gStages;

// Вывод logcat идёт через канал в поток-читатель, который пишет в файл из двух сегментов
struct Pump {
    std::atomic<bool> stop{false};
    RotatingFile out;
};

struct Proc {
    pid_t pid = -1;
    int64_t startedMs = 0;
    int64_t endedMs = 0;
    std::string file;
    std::string mode;
    std::string su;       // чем запускать (пусто: без root)
    std::string ended;    // как закончился: «exit 0», «stopped by the app», ...
    bool wanted = false;  // запись нужна: если оборвалась сама, монитор запустит её снова
    int restarts = 0;
    std::shared_ptr<Pump> pump;
};
std::map<std::string, Proc>& gProcs = *new std::map<std::string, Proc>;
std::atomic<bool> gMonitorRunning{false};

std::string fmtTime(time_t t, const char* fmt) {
    struct tm lt;
    localtime_r(&t, &lt);
    char buf[64];
    strftime(buf, sizeof buf, fmt, &lt);
    return buf;
}

std::string tmpFile(const std::string& name) { return joinPath(gPaths.tmpDir, name); }

// ---- снимок ----

std::string snapshotTextLocked() {
    std::string out;
    for (const auto& kv : gSnap) out += kv.first + ": " + kv.second + "\n";
    out += "\n[stages]\n";
    for (const auto& s : gStages) {
        out += s.name + ": " + s.status + " (" + std::to_string(s.ms) + " ms, limit " + std::to_string(s.timeoutMs) +
               " ms)";
        if (!s.note.empty()) out += " - " + s.note;
        out += "\n";
    }
    return out;
}

void flushSnapshotLocked() {
    if (gPaths.tmpDir.empty()) return;
    writeFileAtomic(tmpFile("snapshot.txt"), snapshotTextLocked());
}

void setLocked(const std::string& key, const std::string& value) {
    for (auto& kv : gSnap) {
        if (kv.first == key) {
            kv.second = value;
            return;
        }
    }
    gSnap.emplace_back(key, value);
}

void snapshotSet(const std::string& key, const std::string& value) {
    std::lock_guard<std::mutex> lk(gMu);
    setLocked(key, value);
    flushSnapshotLocked();
}

std::string snapshotText() {
    std::lock_guard<std::mutex> lk(gMu);
    return snapshotTextLocked();
}

// ---- процесс-логгер ----

bool aliveLocked(Proc& p) {
    if (p.pid <= 0) return false;
    int st = 0;
    pid_t r = ::waitpid(p.pid, &st, WNOHANG);
    if (r == 0) return true;
    if (r == p.pid) {
        p.ended = WIFEXITED(st) ? "exit " + std::to_string(WEXITSTATUS(st))
                                : "signal " + std::to_string(WIFSIGNALED(st) ? WTERMSIG(st) : 0);
    } else {
        p.ended = "gone";
    }
    p.pid = -1;
    p.endedMs = steadyMs();
    if (p.pump) p.pump->stop = true;
    return false;
}

void killLocked(Proc& p, const std::string& why) {
    p.wanted = false;
    if (p.pid <= 0) return;
    ::killpg(p.pid, SIGKILL);
    ::kill(p.pid, SIGKILL);
    int st = 0;
    ::waitpid(p.pid, &st, 0);
    p.pid = -1;
    p.endedMs = steadyMs();
    p.ended = why;
    if (p.pump) p.pump->stop = true;
}

// Читает вывод процесса и пишет в файл целыми строками: сегменты меняются только между строками
void pumpLoop(int rfd, std::shared_ptr<Pump> pump) {
    std::string pending;
    char buf[16384];
    int quiet = 0;
    for (;;) {
        pollfd pfd{rfd, POLLIN, 0};
        const int r = ::poll(&pfd, 1, 500);
        if (r < 0) {
            if (errno == EINTR) continue;
            break;
        }
        if (r == 0) {
            // Процесс остановлен, а канал не закрылся (потомок держит его): ждём ещё немного и выходим
            if (pump->stop.load() && ++quiet >= 4) break;
            continue;
        }
        quiet = 0;
        const ssize_t n = ::read(rfd, buf, sizeof buf);
        if (n < 0) {
            if (errno == EINTR || errno == EAGAIN) continue;
            break;
        }
        if (n == 0) break;
        pending.append(buf, static_cast<size_t>(n));
        const size_t nl = pending.rfind('\n');
        if (nl != std::string::npos) {
            pump->out.append(pending.data(), nl + 1);
            pending.erase(0, nl + 1);
        } else if (pending.size() > 64 * 1024) {  // строка без конца: не копим бесконечно
            pump->out.append(pending.data(), pending.size());
            pending.clear();
        }
    }
    if (!pending.empty()) {
        pending += '\n';
        pump->out.append(pending.data(), pending.size());
    }
    ::close(rfd);
    pump->out.close();
}

bool spawnLocked(const std::string& name, Proc& p);

void monitorLoop() {
    while (gMonitorRunning.load()) {
        std::this_thread::sleep_for(std::chrono::seconds(1));
        std::lock_guard<std::mutex> lk(gMu);
        for (auto& kv : gProcs) {
            Proc& p = kv.second;
            if (p.pid > 0) {
                aliveLocked(p);
                continue;
            }
            if (!p.wanted || p.endedMs == 0) continue;
            if (p.endedMs - p.startedMs < kRecorderMinUptimeMs) {
                p.wanted = false;
                p.ended += " (ended too fast, not restarted)";
                continue;
            }
            if (steadyMs() - p.endedMs < kRecorderRestartDelayMs) continue;
            p.restarts++;
            ALOGW("session", "recorder '%s' ended (%s), restarting (#%d)", kv.first.c_str(), p.ended.c_str(), p.restarts);
            if (!spawnLocked(kv.first, p)) p.wanted = false;
        }
    }
}

std::string tailOf(const std::string& path, size_t maxBytes) {
    int fd = ::open(path.c_str(), O_RDONLY | O_CLOEXEC);
    if (fd < 0) return "<unavailable>\n";
    off_t size = ::lseek(fd, 0, SEEK_END);
    off_t start = size > static_cast<off_t>(maxBytes) ? size - static_cast<off_t>(maxBytes) : 0;
    std::string data(static_cast<size_t>(size - start), '\0');
    ssize_t n = ::pread(fd, &data[0], data.size(), start);
    ::close(fd);
    if (n < 0) return "<unavailable>\n";
    data.resize(static_cast<size_t>(n));
    if (start > 0) {  // обрезанную первую строку не показываем
        size_t nl = data.find('\n');
        data = nl == std::string::npos ? std::string() : data.substr(nl + 1);
    }
    if (data.empty()) return "<empty>\n";
    if (data.back() != '\n') data += '\n';
    return data;
}

std::string recordersText() {
    std::lock_guard<std::mutex> lk(gMu);
    std::string out;
    for (auto& kv : gProcs) {
        Proc& p = kv.second;
        bool alive = aliveLocked(p);
        out += kv.first + ": " + (alive ? "running" : "stopped") + " (" + p.mode + ")";
        if (p.restarts > 0) out += ", restarts=" + std::to_string(p.restarts);
        if (!alive && !p.ended.empty()) out += ", " + p.ended;
        out += "\n";
    }
    if (out.empty()) out = "no recorders started\n";
    return out;
}

// Запускает logcat с фильтром по тегам; вывод читает поток-читатель. Вызывать под gMu
bool spawnLocked(const std::string& name, Proc& p) {
    p.file = tmpFile(name + "-logcat.log");
    p.mode = p.su.empty() ? "no root: only this app's own lines are visible" : "root: system lines";

    // Перезапуск записи внутри одного запуска дописывает тот же файл: смена запуска делается в init()
    auto pump = std::make_shared<Pump>();
    if (!pump->out.open(p.file)) {
        p.ended = "cannot open " + p.file;
        ALOGW("session", "recorder '%s' did not start: %s", name.c_str(), p.ended.c_str());
        return false;
    }
    pump->out.append("# recorder '" + name + "' started " + fmtTime(time(nullptr), "%Y-%m-%d %H:%M:%S") + ", " + p.mode + "\n");

    int pipefd[2] = {-1, -1};
    if (::pipe2(pipefd, O_CLOEXEC) != 0) {
        p.ended = "pipe failed (errno " + std::to_string(errno) + ")";
        return false;
    }
    const std::string pipeline = std::string("exec logcat -b main,system,crash -v threadtime -T 1 ") + kTags;

    posix_spawn_file_actions_t fa;
    posix_spawn_file_actions_init(&fa);
    posix_spawn_file_actions_addopen(&fa, 0, "/dev/null", O_RDONLY, 0);
    posix_spawn_file_actions_adddup2(&fa, pipefd[1], 1);
    posix_spawn_file_actions_adddup2(&fa, pipefd[1], 2);

    posix_spawnattr_t attr;
    posix_spawnattr_init(&attr);
    sigset_t none;
    sigemptyset(&none);
    posix_spawnattr_setsigmask(&attr, &none);
    posix_spawnattr_setpgroup(&attr, 0);  // своя группа: убиваем её целиком
    posix_spawnattr_setflags(&attr, POSIX_SPAWN_SETSIGMASK | POSIX_SPAWN_SETPGROUP);

    std::string shell = p.su.empty() ? "sh" : p.su;
    char* argv[] = {const_cast<char*>(shell.c_str()), const_cast<char*>("-c"), const_cast<char*>(pipeline.c_str()),
                    nullptr};
    pid_t pid = -1;
    int rc = ::posix_spawnp(&pid, shell.c_str(), &fa, &attr, argv, environ);
    posix_spawn_file_actions_destroy(&fa);
    posix_spawnattr_destroy(&attr);
    ::close(pipefd[1]);
    if (rc != 0) {
        ::close(pipefd[0]);
        p.pid = -1;
        p.ended = "failed to start (errno " + std::to_string(rc) + ")";
        ALOGW("session", "recorder '%s' did not start: errno %d", name.c_str(), rc);
        return false;
    }
    try {
        std::thread(pumpLoop, pipefd[0], pump).detach();
    } catch (...) {
        ::close(pipefd[0]);
        ::killpg(pid, SIGKILL);
        ::kill(pid, SIGKILL);
        ::waitpid(pid, nullptr, 0);
        p.ended = "reader thread did not start";
        return false;
    }
    p.pid = pid;
    p.pump = pump;
    p.startedMs = steadyMs();
    p.endedMs = 0;
    p.ended.clear();
    ALOGI("session", "recorder '%s' started (%s)", name.c_str(), p.su.empty() ? "no root" : "root");
    return true;
}

}  // namespace

void init(const Paths& paths) {
    std::lock_guard<std::mutex> lk(gMu);
    gPaths = paths;
    makeDirs(gPaths.tmpDir);
    // Новый запуск приложения: прошлые записи logcat уходят в .prev, а эти файлы начинаются заново
    for (const char* name : {"app", "system"}) logstore::startNewRun(tmpFile(std::string(name) + "-logcat.log"));
    gSnap.clear();
    gStages.clear();
    gInit = true;
}

bool runStage(const std::string& name, int timeoutMs, std::function<void()> fn) {
    auto failed = std::make_shared<std::string>();
    const int64_t t0 = steadyMs();
    bool done = runWithTimeout(timeoutMs, [failed, fn = std::move(fn)] {
        try {
            fn();
        } catch (const std::exception& e) {
            *failed = std::string("exception: ") + e.what();
        } catch (...) {
            *failed = "exception";
        }
    });
    Stage s;
    s.name = name;
    s.ms = steadyMs() - t0;
    s.timeoutMs = timeoutMs;
    if (!done) {
        s.status = "timeout";
        s.note = "did not finish in time, continuing";
    } else if (!failed->empty()) {
        s.status = "failed";
        s.note = *failed;
    } else {
        s.status = "ok";
    }
    {
        std::lock_guard<std::mutex> lk(gMu);
        gStages.push_back(s);
        flushSnapshotLocked();
    }
    const bool ok = s.status == "ok";
    if (ok) ALOGI("session", "stage '%s' ok (%lld ms)", name.c_str(), static_cast<long long>(s.ms));
    else {
        ALOGE("session", "stage '%s' %s (%lld ms)", name.c_str(), s.status.c_str(), static_cast<long long>(s.ms));
        writeBugReport("stage '" + name + "' " + s.status + (s.note.empty() ? "" : ": " + s.note));
    }
    return ok;
}

void collectBasicSnapshot() {
    std::lock_guard<std::mutex> lk(gMu);
    setLocked("snapshot_time", fmtTime(time(nullptr), "%Y-%m-%d %H:%M:%S"));

    const std::string maker = getProp("ro.product.manufacturer");
    const std::string model = getProp("ro.product.model");
    const std::string market = getProp("ro.product.marketname");
    std::string device = maker;
    const std::string shown = market.empty() ? model : market;
    if (!shown.empty()) device += (device.empty() ? "" : " ") + shown;
    if (!market.empty() && !model.empty()) device += " (" + model + ")";
    setLocked("device", device.empty() ? "unknown" : device);

    const std::string release = getProp("ro.build.version.release");
    const std::string sdk = getProp("ro.build.version.sdk");
    setLocked("android", (release.empty() ? "unknown" : release) + " (SDK " + (sdk.empty() ? "?" : sdk) + ")");

    // uname -a без имени узла: оно иногда бывает именем устройства
    struct utsname u;
    if (::uname(&u) == 0) {
        setLocked("kernel", std::string(u.sysname) + " " + u.release + " " + u.version + " " + u.machine);
    } else {
        setLocked("kernel", "unknown");
    }

    std::string enforce;
    if (readFile("/sys/fs/selinux/enforce", &enforce, 16)) {
        enforce = trim(enforce);
        setLocked("selinux", enforce == "1" ? "enforcing" : enforce == "0" ? "permissive" : "unknown");
    } else {
        setLocked("selinux", "unknown (not readable by the app, the security module will update it)");
    }
    setLocked("root", "not checked yet");

    for (const char* key : kProps) {
        const std::string v = getProp(key);
        if (!v.empty()) setLocked(std::string("prop.") + key, v);
    }
    flushSnapshotLocked();
}

void collectPermissions() {
    auto h = [](const char* k) { return getHint(k, "unknown"); };
    snapshotSet("permissions", "storage=" + h("perm_storage") + ", notifications=" + h("perm_notifications") +
                                   ", battery_unrestricted=" + h("perm_battery"));
    const std::string ver = getHint("app_version", "");
    if (!ver.empty()) snapshotSet("app_version", ver);
}

bool startRecorder(const std::string& name, const std::string& su) {
    std::lock_guard<std::mutex> lk(gMu);
    if (!gInit || gPaths.tmpDir.empty()) return false;
    Proc& p = gProcs[name];
    if (aliveLocked(p)) return true;
    p.su = su;
    p.wanted = true;
    if (!spawnLocked(name, p)) {
        p.wanted = false;
        return false;
    }

    if (!gMonitorRunning.exchange(true)) {
        try {
            std::thread(monitorLoop).detach();
        } catch (...) {
            gMonitorRunning = false;
        }
    }
    return true;
}

int64_t clearTemp() {
    std::lock_guard<std::mutex> lk(gMu);
    if (gPaths.tmpDir.empty()) return 0;
    int64_t freed = 0;
    std::vector<std::string> keep;
    for (auto& kv : gProcs) {
        Proc& p = kv.second;
        if (p.pid > 0 && p.pump) {   // идёт запись: файл очищаем, но не удаляем из-под процесса
            freed += p.pump->out.clearAll();
            keep.push_back(p.file);
        }
    }
    for (const auto& name : listDir(gPaths.tmpDir)) {
        const std::string path = tmpFile(name);
        bool skip = false;
        for (const auto& k : keep) skip = skip || k == path;
        if (skip) continue;
        const int64_t size = fileSizeBytes(path);
        if (::unlink(path.c_str()) == 0) freed += size;
    }
    return freed;
}

std::string recordersStatus() { return recordersText(); }

void stopRecorders() {
    std::lock_guard<std::mutex> lk(gMu);
    for (auto& kv : gProcs) killLocked(kv.second, "stopped by the app");
}

void onModuleEvent(const Event& ev, const Supervisor& supervisor) {
    const ModuleInfo& i = ev.info;
    if (i.state == ModState::Done) {
        const auto r = supervisor.result(i.name);
        auto get = [&r](const char* k) {
            auto it = r.find(k);
            return it == r.end() ? std::string() : it->second;
        };
        if (i.name == "device") {
            snapshotSet("device_module", "abi=" + get("abi") + ", cpu=" + get("cpu") + ", sdk=" + get("sdk"));
        } else if (i.name == "security") {
            const std::string root = get("root");
            snapshotSet("root", root.empty() ? "unknown" : root + (get("root_manager").empty() ? "" : " (" + get("root_manager") + ")"));
            if (!get("selinux").empty()) snapshotSet("selinux", get("selinux"));
            if (root == "granted") {
                const std::string su = get("su").empty() ? "su" : get("su");
                snapshotSet("system_logs", "recording to system-logcat.log (root)");
                std::thread([su] { startRecorder("system", su); }).detach();
            } else {
                snapshotSet("system_logs", "not collected: no root, only this app's own lines are visible");
            }
        } else if (i.name == "virt") {
            snapshotSet("virt_module", "hypervisor=" + get("hypervisor") + ", avf=" + get("avf") + ", vm_node=" +
                                           get("hv_node") + ", protected_vm=" + get("protected_vm"));
        } else if (i.name == "support") {
            snapshotSet("support", get("status"));
        }
    } else if (i.state == ModState::Dead || i.state == ModState::Restarting) {
        const std::string reason = "module '" + i.name + "' " + stateName(i.state) +
                                   (i.error.empty() ? "" : ": " + i.error);
        std::thread([reason] { writeBugReport(reason); }).detach();
    }
}

std::string writeBugReport(const std::string& reason) {
    static std::mutex wmu;
    static std::string lastReason;
    static std::string lastPath;
    static int64_t lastMs = 0;
    std::lock_guard<std::mutex> lk(wmu);
    if (!gInit) return "";
    if (reason == lastReason && steadyMs() - lastMs < 3000) return lastPath;

    const time_t now = time(nullptr);

    std::string body = "==== AVM bug report ====\n";
    body += "time: " + fmtTime(now, "%Y-%m-%d %H:%M:%S") + "\n";
    body += "reason: " + reason + "\n\n[snapshot]\n" + snapshotText() + "\n";

    if (Core::get().initialized()) {
        body += "[modules]\n";
        for (const auto& m : Core::get().supervisor().list()) {
            body += m.name + ": " + stateName(m.state) + ", restarts=" + std::to_string(m.restarts);
            if (!m.error.empty()) body += ", error: " + m.error;
            body += "\n";
        }
        body += "\n";
    }
    body += "[recorders]\n" + recordersText() + "\n";
    body += "[modules.log, recent]\n";
    {
        const auto lines = splitLines(Logger::get().modulesRingText());
        size_t from = lines.size() > 150 ? lines.size() - 150 : 0;
        for (size_t k = from; k < lines.size(); ++k) body += lines[k] + "\n";
    }
    body += "\n[app-logcat.log, tail]\n" + tailOf(tmpFile("app-logcat.log"), kTailBytes);
    body += "\n[system-logcat.log, tail]\n" + tailOf(tmpFile("system-logcat.log"), kTailBytes);
    body += "\n[latest.log, tail]\n" + tailOf(gPaths.latestLog, 16 * 1024);
    body += "\n==== end ====\n\n";

    // Отчёт о сбое запуска — такой же архив, как краш-отчёт: /sdcard/AVM/crash-reports/crash-гггг-мм-дд-чч-мм.tar.gz,
    // внутри bug-report.txt. Если /sdcard недоступна, архив ложится в tmp/
    std::string path;
    TarBuilder tar;
    std::string gz;
    if (tar.add("bug-report.txt", body, now) && gzipCompress(tar.finish(), &gz)) {
        path = gPaths.crashReportsDir.empty() ? std::string() : saveArchive(gPaths.crashReportsDir, "crash", now, gz);
        // Запасной вариант не называется crash-…, чтобы не путаться с настоящими отчётами
        if (path.empty() && !gPaths.tmpDir.empty()) path = saveArchive(gPaths.tmpDir, "bug-report", now, gz);
    }
    lastReason = reason;
    lastMs = steadyMs();
    lastPath = path;
    if (path.empty()) ALOGE("session", "failed to write the bug report");
    else ALOGE("session", "bug report: %s", path.c_str());
    return path;
}

}  // namespace session
}  // namespace avm
