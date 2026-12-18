// Author: @Zhenya3415 (TG)
#pragma once
#include <atomic>
#include <functional>
#include <memory>
#include <mutex>
#include <string>
#include <vector>

#include "json.h"
#include "paths.h"
#include "settings.h"
#include "supervisor.h"

namespace avm {

// Ядро AVM: пути, журналы, настройки, супервайзер модулей, аварийное завершение.
//
// Модули:
//   storage  (критичный)        каталоги данных доступны для записи
//   settings (критичная служба) фоновая запись settings.json
//   device, security, virt, support  — информация для «Главной» (некритичные)
class Core {
public:
    static Core& get();

    // Подготовка: каталоги, подбор краша прошлого запуска, журналы, настройки, обработчики сигналов
    // externalDir — /sdcard/AVM (сохранённые логи и краш-отчёты); в тестах подставляется временный каталог
    bool init(const std::string& dataDir, const std::string& externalDir = Paths::kDefaultExternalDir);
    // Запуск модулей
    void start();

    Settings& settings() { return settings_; }
    Supervisor& supervisor() { return *supervisor_; }
    const Paths& paths() const { return paths_; }
    bool initialized() const { return initialized_; }

    // Аварийное завершение. Вызывается при исчерпании попыток критичного модуля
    // и из Java при необработанном исключении. Сохраняет критичное, пишет краш-отчёт, просит выйти
    std::string crash(const std::string& reason, bool requestExit);

    // Что выполнить перед аварийным выходом (сохранение критичных данных). Каждый вызов с таймаутом
    void addFatalHook(const std::string& name, std::function<void()> fn);
    // Как завершить программу. По умолчанию _exit. JNI подменяет на «показать сообщение и убить процесс»
    void setExitHandler(std::function<void(const std::string& archivePath)> fn);

    void flush();  // сбросить настройки на диск прямо сейчас

    // Заводские настройки: все ключи, включая setup_done (после этого приложение снова проведёт через первоначальную
    // настройку). Число изменённых ключей
    int resetSettings();
    // Очистка журналов и временных файлов: журналы и их .1/.prev, записи logcat, снимок, краш-архивы,
    // дамп аварии, улики. Скачанное обновление и настройки не трогаются. Возвращает освобождённые байты
    int64_t clearCache();

    // Автоудаление краш-отчётов и сохранённых логов по сроку хранения из настройки autodelete_days
    // (краш-отчётов при этом остаётся не больше kMaxCrashReports — защита от падений в цикле).
    // Вызывается при запуске. Возвращает, сколько файлов удалено
    int autoCleanup();
    // Сколько файлов автоудаление стёрло с прошлого вызова (для сообщения на главном экране); обнуляет счётчик
    int takeAutoDeleted() { return autoDeleted_.exchange(0); }
    static constexpr size_t kMaxCrashReports = 100;

    // Куда пересылать события модулей дальше (JNI → Kotlin). Внутренний слушатель ядра стоит всегда:
    // он пополняет снимок, поднимает системный логгер при root и пишет отчёт о сбое при сбое модуля
    void setEventForwarder(std::function<void(const Event&)> fn);

    // Только для тестов
    void resetForTest();

private:
    Core() = default;
    void registerModules();
    void onFatal(const std::string& module, const std::string& reason);

    Paths paths_;
    Settings settings_;
    std::unique_ptr<Supervisor> supervisor_;
    bool initialized_ = false;
    bool started_ = false;
    std::atomic<int> autoDeleted_{0};
    std::mutex mu_;
    std::vector<std::pair<std::string, std::function<void()>>> hooks_;
    std::function<void(const std::string&)> exitHandler_;
    std::mutex fwMu_;
    std::function<void(const Event&)> forwarder_;
};

// Выполняет fn в отдельном потоке и ждёт не дольше timeoutMs. false — не уложилась (поток брошен)
bool runWithTimeout(int timeoutMs, std::function<void()> fn);

// Состояние модулей и результаты в JSON (для JNI)
Json modulesToJson(const std::vector<ModuleInfo>& list);
Json infoToJson(const ModuleInfo& info);
Json resultToJson(const std::map<std::string, std::string>& result);

}  // namespace avm
