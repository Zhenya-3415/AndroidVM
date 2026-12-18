// Author: @Zhenya3415 (TG)
#pragma once
#include <functional>
#include <map>
#include <memory>
#include <string>
#include <vector>

namespace avm {

enum class ModState {
    Pending,     // ждёт зависимости
    Starting,    // поток запущен
    Ready,       // служба работает (после ctx.ready())
    Done,        // разовая задача завершена успешно
    Restarting,  // сбой/зависание, ждёт повторного запуска
    Dead         // попытки исчерпаны, модуль отключён
};
const char* stateName(ModState s);

namespace detail {
struct Entry;
struct State;
}  // namespace detail

// Всё, что модуль знает о своём запуске. Устаревший экземпляр (после зависания и перезапуска)
// теряет право что-либо менять: cancelled() == true, set()/beat()/ready() игнорируются.
class ModuleContext {
public:
    ModuleContext(std::shared_ptr<detail::State> st, detail::Entry* e, int gen);

    const std::string& name() const;
    void beat();                     // «я жив»: сбрасывает таймер watchdog
    bool cancelled() const;          // пора выходить (отменён или остановка программы)
    void ready();                    // служба поднялась
    void set(const std::string& key, const std::string& value);
    void setBool(const std::string& key, bool value) { set(key, value ? "true" : "false"); }
    std::map<std::string, std::string> dep(const std::string& module) const;  // пусто, если модуль мёртв
    bool depAvailable(const std::string& module) const;
    bool sleepMs(int ms);            // спит с heartbeat; false, если отменён
    void fail(const std::string& why) { failReason_ = why; }
    const std::string& failReason() const { return failReason_; }

private:
    std::shared_ptr<detail::State> st_;
    detail::Entry* e_;
    int gen_;
    std::string failReason_;
};

struct ModuleSpec {
    std::string name;
    bool critical = false;         // Dead критичного модуля = корректное завершение всей программы
    bool service = false;          // долгоживущий: после ready() работает, пока не отменён
    std::vector<std::string> deps;
    int heartbeatTimeoutMs = 8000; // без beat() дольше этого — модуль считается зависшим
    int maxRestarts = 3;           // сколько раз пытаемся поднять модуль после сбоя
    std::function<bool(ModuleContext&)> run;  // true — успех. Исключение = сбой
};

struct ModuleInfo {
    std::string name;
    ModState state = ModState::Pending;
    bool critical = false;
    bool service = false;
    int restarts = 0;      // сколько перезапусков уже было назначено
    int abandoned = 0;     // сколько зависших потоков брошено
    std::string error;     // причина последнего сбоя
};

struct Event {
    ModuleInfo info;
};

struct SupervisorConfig {
    int tickMs = 100;            // период опроса watchdog и планировщика
    int restartBackoffMs = 300;  // пауза перед n-й попыткой: n * backoff
};

class Supervisor {
public:
    using Config = SupervisorConfig;

    explicit Supervisor(SupervisorConfig cfg = SupervisorConfig());
    ~Supervisor();

    void add(ModuleSpec spec);  // до start()
    void start();
    void stop();

    // Ждёт состояния Ready/Done/Dead. false: таймаут или неизвестный модуль
    bool waitFor(const std::string& name, int timeoutMs);

    // Повторный запуск разовой задачи (и всех, кто от неё зависит), когда данные могли устареть:
    // например, пользователь выдал root уже после первой проверки. Прошлые результаты остаются
    // на месте до тех пор, пока модуль не запишет новые. Службы и критичные модули не трогает.
    // false: модуль неизвестен, это служба или супервайзер не запущен
    bool rerun(const std::string& name);
    bool info(const std::string& name, ModuleInfo* out) const;
    std::vector<ModuleInfo> list() const;
    std::map<std::string, std::string> result(const std::string& name) const;

    // Вызываются из потока планировщика: должны быстро возвращаться
    void setListener(std::function<void(const Event&)> fn);
    // Критичный модуль исчерпал попытки. Вызывается один раз
    void setFatalHandler(std::function<void(const std::string& module, const std::string& reason)> fn);

private:
    std::shared_ptr<detail::State> st_;
};

}  // namespace avm
