// Author: @Zhenya3415 (TG)
#include "crash.h"

#include <fcntl.h>
#include <signal.h>
#include <sys/stat.h>
#include <unistd.h>

#include <algorithm>
#include <atomic>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <ctime>
#include <vector>

#include "archive.h"
#include "fs.h"
#include "log.h"

namespace avm {
namespace crash {

namespace {
// Краш-архивы хранятся 30 дней; на случай падений в цикле есть ещё потолок по количеству
}  // namespace

std::string writeArchive(const Paths& paths, const std::string& modulesLog, const std::string& settingsFallback,
                         time_t when, const std::string* latestLog) {
    TarBuilder tar;

    // Журналы двухсегментные (текущий и .1): берём хвост каждого, чтобы архив не раздувался при большом лимите
    constexpr size_t kTail = 2u << 20;
    std::string latest;
    if (latestLog) latest = *latestLog;
    else if (!readFileTail(paths.latestLog, &latest, kTail)) latest = "<latest.log unavailable>\n";
    tar.add("latest.log", latest, when);
    std::string older;
    if (readFileTail(paths.latestLog + ".1", &older, kTail) && !older.empty()) tar.add("latest.log.1", older, when);
    std::string prevRun;
    if (readFileTail(paths.latestLog + ".prev", &prevRun, kTail) && !prevRun.empty()) tar.add("latest.log.prev", prevRun, when);
    tar.add("modules.log", modulesLog, when);

    // Снимок телефона и записи логгеров (tmp/): то, что система выводила, пока приложение работало
    for (const std::string& n : listDir(paths.tmpDir)) {
        std::string data;
        if (readFileTail(joinPath(paths.tmpDir, n), &data, kTail) && !data.empty()) tar.add("session/" + n, data, when);
    }

    std::string settings;
    if (!readFile(paths.settingsFile, &settings) || settings.empty()) settings = settingsFallback;
    if (!settings.empty()) tar.add("settings.json", settings, when);

    const std::pair<const char*, const std::string*> roots[] = {{"containers", &paths.containersDir},
                                                                {"machines", &paths.machinesDir}};
    for (const auto& r : roots) {
        for (const auto& id : listDir(*r.second)) {
            std::string file = joinPath(joinPath(*r.second, id), "settings.json");
            std::string data;
            if (readFile(file, &data)) tar.add(std::string(r.first) + "/" + id + "/settings.json", data, when);
        }
    }

    std::string gz;
    if (!gzipCompress(tar.finish(), &gz)) return std::string();
    // /sdcard/AVM/crash-reports: без доступа ко всем файлам запись не удастся, тогда вызывающий оставит данные у себя
    // Старые отчёты здесь не удаляем: авточистка идёт при запуске (Core::autoCleanup), чтобы о ней сообщить пользователю
    return saveArchive(paths.crashReportsDir, "crash", when, gz);
}

// ---- Обработка сигналов ----

namespace {

char gReasonPath[512];
char gModulesPath[512];
std::atomic<bool> gInside{false};
struct sigaction gOld[NSIG];
const int kSignals[] = {SIGSEGV, SIGABRT, SIGBUS, SIGFPE, SIGILL};

const char* signalName(int sig) {
    switch (sig) {
        case SIGSEGV: return "SIGSEGV";
        case SIGABRT: return "SIGABRT";
        case SIGBUS: return "SIGBUS";
        case SIGFPE: return "SIGFPE";
        case SIGILL: return "SIGILL";
    }
    return "SIG?";
}

// Строка без malloc и printf
size_t appendStr(char* buf, size_t pos, size_t cap, const char* s) {
    while (*s && pos + 1 < cap) buf[pos++] = *s++;
    return pos;
}
size_t appendNum(char* buf, size_t pos, size_t cap, unsigned long long v, int base) {
    char tmp[24];
    int n = 0;
    do {
        tmp[n++] = "0123456789abcdef"[v % static_cast<unsigned>(base)];
        v /= static_cast<unsigned>(base);
    } while (v && n < 23);
    while (n && pos + 1 < cap) buf[pos++] = tmp[--n];
    return pos;
}

void writeFd(int fd, const char* s, size_t n) {
    while (n > 0) {
        ssize_t w = ::write(fd, s, n);
        if (w <= 0) return;
        s += w;
        n -= static_cast<size_t>(w);
    }
}

void handler(int sig, siginfo_t* info, void* ctx) {
    if (gInside.exchange(true)) _exit(128 + sig);

    char line[256];
    size_t p = 0;
    p = appendStr(line, p, sizeof line, "\nFATAL: native signal ");
    p = appendNum(line, p, sizeof line, static_cast<unsigned long long>(sig), 10);
    p = appendStr(line, p, sizeof line, " (");
    p = appendStr(line, p, sizeof line, signalName(sig));
    p = appendStr(line, p, sizeof line, "), code ");
    p = appendNum(line, p, sizeof line, static_cast<unsigned long long>(info ? info->si_code : 0), 10);
    p = appendStr(line, p, sizeof line, ", addr 0x");
    p = appendNum(line, p, sizeof line, reinterpret_cast<unsigned long long>(info ? info->si_addr : nullptr), 16);
    p = appendStr(line, p, sizeof line, "\n");

    Logger::get().emergency(line, p);

    int fd = ::open(gModulesPath, O_WRONLY | O_CREAT | O_TRUNC, 0600);
    if (fd >= 0) {
        Logger::get().dumpModulesRing(fd);
        ::close(fd);
    }
    // reason пишется последним: его наличие означает, что дамп завершён
    fd = ::open(gReasonPath, O_WRONLY | O_CREAT | O_TRUNC, 0600);
    if (fd >= 0) {
        writeFd(fd, line, p);
        ::close(fd);
    }

    // Передаём сигнал прежнему обработчику (debuggerd сделает tombstone)
    const struct sigaction& old = gOld[sig];
    ::sigaction(sig, &old, nullptr);
    if (old.sa_flags & SA_SIGINFO) {
        if (old.sa_sigaction) old.sa_sigaction(sig, info, ctx);
    } else if (old.sa_handler != SIG_DFL && old.sa_handler != SIG_IGN && old.sa_handler) {
        old.sa_handler(sig);
    }
    // Для сигналов, посланных процессом (abort), повторяем их с прежним обработчиком
    if (!info || info->si_code <= 0 || sig == SIGABRT) {
        sigset_t set;
        sigemptyset(&set);
        sigaddset(&set, sig);
        ::sigprocmask(SIG_UNBLOCK, &set, nullptr);
        ::raise(sig);
    }
}

}  // namespace

void installSignalHandlers(const Paths& paths) {
    makeDirs(paths.pendingDir);
    snprintf(gReasonPath, sizeof gReasonPath, "%s/reason.txt", paths.pendingDir.c_str());
    snprintf(gModulesPath, sizeof gModulesPath, "%s/modules.log", paths.pendingDir.c_str());
    // Повторная установка запомнила бы НАШ обработчик как «прежний» и зациклила бы цепочку
    static std::atomic<bool> installed{false};
    if (installed.exchange(true)) return;
    struct sigaction sa;
    memset(&sa, 0, sizeof sa);
    sa.sa_sigaction = handler;
    sa.sa_flags = SA_SIGINFO | SA_ONSTACK;
    sigemptyset(&sa.sa_mask);
    for (int sig : kSignals) ::sigaction(sig, &sa, &gOld[sig]);
}

std::string recoverPending(const Paths& paths) {
    std::string reasonPath = joinPath(paths.pendingDir, "reason.txt");
    std::string modulesPath = joinPath(paths.pendingDir, "modules.log");
    std::string latestPath = joinPath(paths.pendingDir, "latest.log");
    struct stat st;
    if (::stat(reasonPath.c_str(), &st) != 0) {
        removePath(modulesPath);  // незавершённый дамп без reason.txt не используем
        removePath(latestPath);
        return std::string();
    }
    std::string modules;
    if (!readFile(modulesPath, &modules)) modules = "<modules.log unavailable>\n";
    // latest.log прошлого запуска: от прошлой неудачной попытки (лежит в crash-pending) или ещё не затёртый новым запуском
    std::string latest;
    const bool kept = readFile(latestPath, &latest);
    if (!kept && !readFile(paths.latestLog, &latest)) latest = "<latest.log unavailable>\n";

    std::string archive = writeArchive(paths, modules, std::string(), st.st_mtime, &latest);
    if (archive.empty()) {
        // Нельзя записать в /sdcard/AVM/crash-reports (нет доступа ко всем файлам): дамп остаётся и будет
        // перенесён при следующем запуске, а latest.log сохраняем, потому что новый запуск его затрёт
        if (!kept) writeFileAtomic(latestPath, latest);
        return std::string();
    }
    removePath(reasonPath);
    removePath(modulesPath);
    removePath(latestPath);
    return archive;
}

}  // namespace crash
}  // namespace avm
