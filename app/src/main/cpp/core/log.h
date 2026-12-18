// Author: @Zhenya3415 (TG)
#pragma once
#include <atomic>
#include <cstdarg>
#include <cstdint>
#include <mutex>
#include <string>

#include "common.h"
#include "logstore.h"

namespace avm {

// App  -> latest.log  (только сама программа)
// Module -> modules.log (только модули)
enum class Source { App, Module };
enum class Level { Debug = 0, Info = 1, Warning = 2, Error = 3 };
// Совпадает с enum LogLevel в Kotlin (по имени)
enum class LogSetting { Off = 0, Info = 1, Warning = 2, Error = 3, Debug = 4 };

bool parseLogSetting(const std::string& name, LogSetting* out);
const char* logSettingName(LogSetting s);

// Журнал. В файлы пишется то, что разрешает настройка. Записи МОДУЛЕЙ при этом ВСЕГДА
// попадают в кольцевой буфер на уровне Debug: из него краш-отчёт собирает полный modules.log
// независимо от настройки логгера.
class Logger {
public:
    static constexpr size_t kRingSlots = 4096;
    static constexpr size_t kSlotSize = 384;

    static Logger& get();

    // Открывает (с очисткой) файлы текущего запуска. Каталог должен существовать
    bool open(const std::string& appPath, const std::string& modulesPath, LogSetting setting);
    void close();
    // Стирает журналы (текущий, .1, .prev) и кольцо модулей; запись продолжается. Возвращает освобождённые байты
    int64_t clearFiles();
    void setSetting(LogSetting s) { setting_.store(static_cast<int>(s)); }
    LogSetting setting() const { return static_cast<LogSetting>(setting_.load()); }

    void write(Source src, Level lvl, const char* tag, const char* fmt, ...)
        __attribute__((format(printf, 5, 6)));
    void writeV(Source src, Level lvl, const char* tag, const char* fmt, va_list ap);
    void writeRaw(Source src, Level lvl, const char* tag, const std::string& msg);

    // Полный буфер модулей (все уровни). dumpModulesRing безопасна для вызова из обработчика сигнала
    void dumpModulesRing(int fd) const;
    std::string modulesRingText() const;
    // Безопасна для обработчика сигнала: пишет сырую строку прямо в latest.log
    void emergency(const char* data, size_t len) const;

    // Только для тестов: сбросить буфер
    void clearRing();

private:
    struct Slot {
        std::atomic<uint16_t> len{0};
        char text[kSlotSize];
    };
    bool allowedInFile(Level lvl) const;

    RotatingFile app_;
    RotatingFile mod_;
    std::atomic<int> setting_{static_cast<int>(LogSetting::Info)};
    Slot ring_[kRingSlots];
    std::atomic<uint64_t> head_{0};
};

}  // namespace avm

#define AVM_LOG(src, lvl, tag, ...) ::avm::Logger::get().write(src, lvl, tag, __VA_ARGS__)
#define ALOGD(tag, ...) AVM_LOG(::avm::Source::App, ::avm::Level::Debug, tag, __VA_ARGS__)
#define ALOGI(tag, ...) AVM_LOG(::avm::Source::App, ::avm::Level::Info, tag, __VA_ARGS__)
#define ALOGW(tag, ...) AVM_LOG(::avm::Source::App, ::avm::Level::Warning, tag, __VA_ARGS__)
#define ALOGE(tag, ...) AVM_LOG(::avm::Source::App, ::avm::Level::Error, tag, __VA_ARGS__)
#define MLOGD(tag, ...) AVM_LOG(::avm::Source::Module, ::avm::Level::Debug, tag, __VA_ARGS__)
#define MLOGI(tag, ...) AVM_LOG(::avm::Source::Module, ::avm::Level::Info, tag, __VA_ARGS__)
#define MLOGW(tag, ...) AVM_LOG(::avm::Source::Module, ::avm::Level::Warning, tag, __VA_ARGS__)
#define MLOGE(tag, ...) AVM_LOG(::avm::Source::Module, ::avm::Level::Error, tag, __VA_ARGS__)
