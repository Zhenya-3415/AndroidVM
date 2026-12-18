// Author: @Zhenya3415 (TG)
#include "log.h"

#include <fcntl.h>
#include <sys/syscall.h>
#include <sys/time.h>
#include <unistd.h>

#include <cerrno>
#include <cstdio>
#include <cstring>
#include <ctime>

#ifdef __ANDROID__
#include <android/log.h>
#endif

namespace avm {

namespace {
bool writeAll(int fd, const char* data, size_t len) {
    while (len > 0) {
        ssize_t n = ::write(fd, data, len);
        if (n < 0) {
            if (errno == EINTR) continue;
            return false;
        }
        data += n;
        len -= static_cast<size_t>(n);
    }
    return true;
}

char levelChar(Level l) {
    switch (l) {
        case Level::Debug: return 'D';
        case Level::Info: return 'I';
        case Level::Warning: return 'W';
        case Level::Error: return 'E';
    }
    return '?';
}
}  // namespace

bool parseLogSetting(const std::string& name, LogSetting* out) {
    static const struct { const char* n; LogSetting v; } kAll[] = {
        {"OFF", LogSetting::Off}, {"INFO", LogSetting::Info}, {"WARNING", LogSetting::Warning},
        {"ERROR", LogSetting::Error}, {"DEBUG", LogSetting::Debug},
    };
    for (const auto& e : kAll) {
        if (name == e.n) {
            *out = e.v;
            return true;
        }
    }
    return false;
}

const char* logSettingName(LogSetting s) {
    switch (s) {
        case LogSetting::Off: return "OFF";
        case LogSetting::Info: return "INFO";
        case LogSetting::Warning: return "WARNING";
        case LogSetting::Error: return "ERROR";
        case LogSetting::Debug: return "DEBUG";
    }
    return "INFO";
}

Logger& Logger::get() {
    // Намеренно не уничтожается при exit(): потоки могут ещё писать в журнал
    static Logger* const instance = new Logger;
    return *instance;
}

bool Logger::open(const std::string& appPath, const std::string& modulesPath, LogSetting setting) {
    close();
    setSetting(setting);
    // latest/modules — только текущий запуск; прошлый уходит в .prev
    logstore::startNewRun(appPath);
    logstore::startNewRun(modulesPath);
    const bool a = app_.open(appPath);
    const bool m = mod_.open(modulesPath);
    char mark[96];
    time_t now = time(nullptr);
    tm local;
    localtime_r(&now, &local);
    strftime(mark, sizeof mark, "-- session start %Y-%m-%d %H:%M:%S --\n", &local);
    app_.append(mark, strlen(mark));
    mod_.append(mark, strlen(mark));
    return a && m;
}

int64_t Logger::clearFiles() {
    const int64_t freed = app_.clearAll() + mod_.clearAll();
    clearRing();
    app_.append("-- logs cleared by the user --\n");
    mod_.append("-- logs cleared by the user --\n");
    return freed;
}

void Logger::close() {
    app_.close();
    mod_.close();
}

bool Logger::allowedInFile(Level lvl) const {
    switch (setting()) {
        case LogSetting::Off: return false;
        case LogSetting::Debug: return true;
        case LogSetting::Info: return lvl >= Level::Info;
        case LogSetting::Warning: return lvl >= Level::Warning;
        case LogSetting::Error: return lvl >= Level::Error;
    }
    return true;
}

void Logger::write(Source src, Level lvl, const char* tag, const char* fmt, ...) {
    va_list ap;
    va_start(ap, fmt);
    writeV(src, lvl, tag, fmt, ap);
    va_end(ap);
}

void Logger::writeV(Source src, Level lvl, const char* tag, const char* fmt, va_list ap) {
    writeRaw(src, lvl, tag, vformat(fmt, ap));
}

void Logger::writeRaw(Source src, Level lvl, const char* tag, const std::string& msg) {
    timeval tv;
    gettimeofday(&tv, nullptr);
    tm local;
    time_t secs = tv.tv_sec;
    localtime_r(&secs, &local);
    char head[96];
    snprintf(head, sizeof head, "%04d-%02d-%02d %02d:%02d:%02d.%03d %c/%s [%ld] ", local.tm_year + 1900,
             local.tm_mon + 1, local.tm_mday, local.tm_hour, local.tm_min, local.tm_sec,
             static_cast<int>(tv.tv_usec / 1000), levelChar(lvl), tag ? tag : "?",
             static_cast<long>(syscall(SYS_gettid)));

    std::string line = head;
    line += msg;
    if (line.empty() || line.back() != '\n') line += '\n';

#ifdef __ANDROID__
    {
        static const int prio[] = {ANDROID_LOG_DEBUG, ANDROID_LOG_INFO, ANDROID_LOG_WARN, ANDROID_LOG_ERROR};
        __android_log_write(prio[static_cast<int>(lvl)], src == Source::Module ? "AVM-mod" : "AVM", msg.c_str());
    }
#endif

    if (src == Source::Module) {
        // Всегда в кольцо, на любом уровне: из него собирается modules.log краш-отчёта
        uint64_t idx = head_.fetch_add(1, std::memory_order_relaxed) % kRingSlots;
        Slot& slot = ring_[idx];
        slot.len.store(0, std::memory_order_relaxed);
        size_t n = line.size() < kSlotSize ? line.size() : kSlotSize;
        memcpy(slot.text, line.data(), n);
        if (n == kSlotSize) slot.text[kSlotSize - 1] = '\n';
        slot.len.store(static_cast<uint16_t>(n), std::memory_order_release);
    }

    if (allowedInFile(lvl)) (src == Source::Module ? mod_ : app_).append(line);
}

void Logger::dumpModulesRing(int fd) const {
    uint64_t h = head_.load(std::memory_order_acquire);
    uint64_t start = h > kRingSlots ? h - kRingSlots : 0;
    for (uint64_t i = start; i < h; i++) {
        const Slot& s = ring_[i % kRingSlots];
        uint16_t n = s.len.load(std::memory_order_acquire);
        if (n > 0) writeAll(fd, s.text, n);
    }
}

std::string Logger::modulesRingText() const {
    std::string out;
    uint64_t h = head_.load(std::memory_order_acquire);
    uint64_t start = h > kRingSlots ? h - kRingSlots : 0;
    for (uint64_t i = start; i < h; i++) {
        const Slot& s = ring_[i % kRingSlots];
        uint16_t n = s.len.load(std::memory_order_acquire);
        if (n > 0) out.append(s.text, n);
    }
    return out;
}

void Logger::emergency(const char* data, size_t len) const {
    int fd = app_.fd();  // без блокировки: нужно из обработчика сигнала
    if (fd >= 0) writeAll(fd, data, len);
}

void Logger::clearRing() {
    for (auto& s : ring_) s.len.store(0);
    head_.store(0);
}

}  // namespace avm
