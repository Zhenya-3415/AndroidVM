// Author: @Zhenya3415 (TG)
// Хранилище журналов. path — текущий запуск (самое новое в конце файла); когда он дорос до лимита, он
// становится path.1 (прежний path.1 удаляется) и начинается новый path. path.prev — прошлый запуск.
// Запись никогда не обрывается и не обнуляется целиком, а перезапуск приложения прошлый запуск не теряет
#pragma once
#include <atomic>
#include <cstddef>
#include <mutex>
#include <string>

namespace avm {
namespace logstore {

constexpr size_t kMinSegment = 256 * 1024;
constexpr size_t kMaxSegment = 64u * 1024 * 1024;
// Лимит одного сегмента журнала, зафиксирован в коде (выбора в настройках нет). На журнал хранится до трёх файлов
// (текущий, .1 и .prev), то есть до 48 МБ на диске
constexpr size_t kDefaultSegment = 16u * 1024 * 1024;

// Новый запуск: текущий файл становится path.prev (прежний .prev удаляется), а более старая часть
// прошлого запуска (path.1) удаляется. После этого path — только текущий запуск
void startNewRun(const std::string& path);

// Лимит одного сегмента, общий для всех журналов (по умолчанию kDefaultSegment, меняется только в тестах). Значение зажимается в допустимые рамки
void setSegmentBytes(size_t bytes);
size_t segmentBytes();

}  // namespace logstore

class RotatingFile {
public:
    ~RotatingFile() { close(); }
    // Дописывает в конец существующего файла (или создаёт его). false: файл не открылся
    bool open(const std::string& path);
    void close();
    // Стирает содержимое всех трёх файлов (текущий, .1, .prev); запись продолжается. Возвращает освобождённые байты
    int64_t clearAll();
    // Потокобезопасно; при переполнении сегмента сама меняет сегменты
    void append(const char* data, size_t len);
    void append(const std::string& s) { append(s.data(), s.size()); }
    // Для обработчика сигнала: без блокировки
    int fd() const { return fd_.load(std::memory_order_acquire); }

private:
    void rotateLocked();

    std::mutex mu_;
    std::string path_;
    std::atomic<int> fd_{-1};
    size_t bytes_ = 0;
};

}  // namespace avm
