// Author: @Zhenya3415 (TG)
#pragma once
#include <condition_variable>
#include <functional>
#include <mutex>
#include <string>
#include <vector>

#include "json.h"

namespace avm {

// settings.json. Все ключи проверяются по схеме: неверное значение заменяется значением по умолчанию,
// неизвестные ключи (например, от будущих версий) сохраняются как есть.
// Битый файл переименовывается в settings.json.corrupt, настройки сбрасываются.
class Settings {
public:
    void load(const std::string& path);

    std::string getString(const std::string& key) const;  // "" для неизвестного ключа
    bool getBool(const std::string& key) const;
    bool setString(const std::string& key, const std::string& value);  // false: ключ/значение недопустимы
    bool setBool(const std::string& key, bool value);

    // Запись на диск
    bool isDirty() const;
    bool waitDirty(int ms);                 // ждёт, пока появятся несохранённые изменения
    bool writeIfDirty(int lockTimeoutMs = 1000);  // false: не удалось записать
    bool flushNow() { return writeIfDirty(500); }
    std::string snapshotJson() const;       // текущее состояние в памяти (для аварийного отчёта)

    // Заводские значения для всех ключей схемы, кроме перечисленных в keep. Неизвестные ключи не трогаются.
    // Возвращает число изменённых ключей; слушатель вызывается для каждого
    int resetToFactory(const std::vector<std::string>& keep);

    void setChangeListener(std::function<void(const std::string&)> fn);
    const std::string& path() const { return path_; }

private:
    void resetToDefaults();
    bool validateAll();  // true, если что-то пришлось исправить

    mutable std::mutex mu_;
    std::condition_variable cv_;
    std::timed_mutex writeMu_;
    Json root_ = Json::object();
    std::string path_;
    bool dirty_ = false;
    std::function<void(const std::string&)> listener_;
};

}  // namespace avm
