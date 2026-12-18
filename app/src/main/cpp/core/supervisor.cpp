// Author: @Zhenya3415 (TG)
#include "supervisor.h"

#include <algorithm>
#include <atomic>
#include <condition_variable>
#include <deque>
#include <exception>
#include <mutex>
#include <thread>

#include "common.h"
#include "log.h"

namespace avm {

const char* stateName(ModState s) {
    switch (s) {
        case ModState::Pending: return "pending";
        case ModState::Starting: return "starting";
        case ModState::Ready: return "ready";
        case ModState::Done: return "done";
        case ModState::Restarting: return "restarting";
        case ModState::Dead: return "dead";
    }
    return "?";
}

namespace detail {

struct Entry {
    ModuleSpec spec;
    ModState state = ModState::Pending;
    std::atomic<int> gen{0};
    std::atomic<int64_t> lastBeat{0};
    int failures = 0;
    int abandoned = 0;
    int64_t restartAt = 0;
    int64_t readyAt = 0;
    bool rerunQueued = false;  // повторный запуск запрошен, пока модуль работал
    std::string error;
    std::map<std::string, std::string> result;
};

struct State {
    Supervisor::Config cfg;
    std::mutex mu;
    std::condition_variable cv;
    std::map<std::string, std::unique_ptr<Entry>> entries;
    std::vector<std::string> order;
    bool started = false;
    bool stopping = false;
    bool fatalFired = false;
    std::deque<Event> events;
    std::deque<std::pair<std::string, std::string>> fatals;
    std::function<void(const Event&)> listener;
    std::function<void(const std::string&, const std::string&)> fatalHandler;
    std::thread loop;
};

namespace {

ModuleInfo infoOf(const Entry& e) {
    ModuleInfo i;
    i.name = e.spec.name;
    i.state = e.state;
    i.critical = e.spec.critical;
    i.service = e.spec.service;
    i.restarts = e.failures > e.spec.maxRestarts ? e.spec.maxRestarts : e.failures;
    i.abandoned = e.abandoned;
    i.error = e.error;
    return i;
}

// Все вызовы ниже — под st.mu
void pushEvent(State& st, const Entry& e) {
    st.events.push_back(Event{infoOf(e)});
    st.cv.notify_all();
}

void handleFailure(State& st, Entry& e, const std::string& reason) {
    e.error = reason;
    e.failures++;
    if (e.failures <= e.spec.maxRestarts) {
        e.state = ModState::Restarting;
        e.restartAt = steadyMs() + static_cast<int64_t>(st.cfg.restartBackoffMs) * e.failures;
        MLOGW(e.spec.name.c_str(), "failure: %s. Restart %d of %d", reason.c_str(), e.failures,
              e.spec.maxRestarts);
    } else {
        e.state = ModState::Dead;
        MLOGE(e.spec.name.c_str(), "failure: %s. Attempts exhausted (%d), module disabled", reason.c_str(),
              e.spec.maxRestarts);
        ALOGE("supervisor", "module '%s' disabled: %s", e.spec.name.c_str(), reason.c_str());
        if (e.spec.critical) st.fatals.emplace_back(e.spec.name, reason);
    }
    pushEvent(st, e);
}

void runInstance(std::shared_ptr<State> stp, Entry* e, int gen) {
    State& st = *stp;
    ModuleContext ctx(stp, e, gen);
    bool ok = false;
    std::string err;
    try {
        ok = e->spec.run(ctx);
        if (!ok) err = ctx.failReason().empty() ? "module returned an error" : ctx.failReason();
    } catch (const std::exception& ex) {
        err = std::string("exception: ") + ex.what();
    } catch (...) {
        err = "unknown exception";
    }

    std::lock_guard<std::mutex> lk(st.mu);
    if (e->gen.load() != gen) {
        MLOGD(e->spec.name.c_str(), "abandoned instance finished late, result ignored");
        return;
    }
    if (st.stopping) return;
    if (ok && !e->spec.service) {
        e->error.clear();
        MLOGI(e->spec.name.c_str(), "done");
        if (e->rerunQueued) {
            // Пока модуль работал, данные успели устареть: сразу запускаем ещё раз
            e->rerunQueued = false;
            e->state = ModState::Pending;
            MLOGD(e->spec.name.c_str(), "rerun requested, starting again");
        } else {
            e->state = ModState::Done;
        }
        pushEvent(st, *e);
    } else if (ok && e->spec.service) {
        handleFailure(st, *e, "service exited on its own");
    } else {
        handleFailure(st, *e, err);
    }
}

// под st.mu
void launch(const std::shared_ptr<State>& stp, Entry& e) {
    State& st = *stp;
    int gen = e.gen.fetch_add(1) + 1;
    e.lastBeat.store(steadyMs());
    e.state = ModState::Starting;
    MLOGD(e.spec.name.c_str(), "start (generation %d)", gen);
    pushEvent(st, e);
    try {
        Entry* ep = &e;
        std::thread([stp, ep, gen] { runInstance(stp, ep, gen); }).detach();
    } catch (const std::exception& ex) {
        handleFailure(st, e, std::string("failed to create thread: ") + ex.what());
    }
}

bool depsSatisfied(State& st, const Entry& e) {
    for (const auto& d : e.spec.deps) {
        auto it = st.entries.find(d);
        if (it == st.entries.end()) continue;
        ModState s = it->second->state;
        // Мёртвая зависимость не блокирует запуск: модуль работает в деградированном режиме
        if (s != ModState::Done && s != ModState::Ready && s != ModState::Dead) return false;
    }
    return true;
}

void loopMain(std::shared_ptr<State> stp) {
    State& st = *stp;
    std::unique_lock<std::mutex> lk(st.mu);
    while (!st.stopping) {
        const int64_t now = steadyMs();
        if (!st.fatalFired) {
            for (const auto& name : st.order) {
                Entry& e = *st.entries[name];
                switch (e.state) {
                    case ModState::Pending:
                        if (depsSatisfied(st, e)) launch(stp, e);
                        break;
                    case ModState::Restarting:
                        if (now >= e.restartAt) launch(stp, e);
                        break;
                    case ModState::Starting:
                    case ModState::Ready: {
                        // Служба стабильно работает: прошлые сбои больше не считаются
                        if (e.state == ModState::Ready && e.failures > 0 && now - e.readyAt > 300000) e.failures = 0;
                        int64_t silent = now - e.lastBeat.load();
                        if (silent > e.spec.heartbeatTimeoutMs) {
                            // Поток убить нельзя: бросаем его (поколение меняется) и поднимаем модуль заново
                            e.gen.fetch_add(1);
                            e.abandoned++;
                            MLOGE(name.c_str(), "hung: no heartbeat for %lld ms, thread abandoned",
                                  static_cast<long long>(silent));
                            handleFailure(st, e, format("hung: no heartbeat for %lld ms", static_cast<long long>(silent)));
                        }
                        break;
                    }
                    default: break;
                }
            }
        }

        // События и фатальные ошибки обрабатываются вне блокировки
        std::deque<Event> events;
        events.swap(st.events);
        std::deque<std::pair<std::string, std::string>> fatals;
        fatals.swap(st.fatals);
        auto listener = st.listener;
        auto fatalHandler = st.fatalHandler;
        lk.unlock();
        if (listener) {
            for (const auto& ev : events) {
                try { listener(ev); } catch (...) {}
            }
        }
        for (const auto& f : fatals) {
            bool first;
            {
                std::lock_guard<std::mutex> g(st.mu);
                first = !st.fatalFired;
                st.fatalFired = true;
            }
            if (first) {
                ALOGE("supervisor", "critical module '%s' failed to start: %s", f.first.c_str(), f.second.c_str());
                if (fatalHandler) {
                    try { fatalHandler(f.first, f.second); } catch (...) {}
                }
            }
        }
        lk.lock();
        if (st.stopping) break;
        if (st.events.empty() && st.fatals.empty()) {
            st.cv.wait_for(lk, std::chrono::milliseconds(st.cfg.tickMs));
        }
    }
}

}  // namespace
}  // namespace detail

// ---- ModuleContext ----

ModuleContext::ModuleContext(std::shared_ptr<detail::State> st, detail::Entry* e, int gen)
    : st_(std::move(st)), e_(e), gen_(gen) {}

const std::string& ModuleContext::name() const { return e_->spec.name; }

void ModuleContext::beat() {
    if (e_->gen.load() == gen_) e_->lastBeat.store(steadyMs());
}

bool ModuleContext::cancelled() const {
    if (e_->gen.load() != gen_) return true;
    std::lock_guard<std::mutex> lk(st_->mu);
    return st_->stopping;
}

void ModuleContext::ready() {
    std::lock_guard<std::mutex> lk(st_->mu);
    if (e_->gen.load() != gen_) return;
    e_->lastBeat.store(steadyMs());
    e_->readyAt = steadyMs();
    e_->state = ModState::Ready;
    e_->error.clear();
    MLOGI(e_->spec.name.c_str(), "service started");
    detail::pushEvent(*st_, *e_);
}

void ModuleContext::set(const std::string& key, const std::string& value) {
    std::lock_guard<std::mutex> lk(st_->mu);
    if (e_->gen.load() != gen_) return;
    e_->result[key] = value;
}

std::map<std::string, std::string> ModuleContext::dep(const std::string& module) const {
    std::lock_guard<std::mutex> lk(st_->mu);
    auto it = st_->entries.find(module);
    if (it == st_->entries.end() || it->second->state == ModState::Dead) return {};
    return it->second->result;
}

bool ModuleContext::depAvailable(const std::string& module) const {
    std::lock_guard<std::mutex> lk(st_->mu);
    auto it = st_->entries.find(module);
    if (it == st_->entries.end()) return false;
    return it->second->state == ModState::Done || it->second->state == ModState::Ready;
}

bool ModuleContext::sleepMs(int ms) {
    int64_t end = steadyMs() + ms;
    while (steadyMs() < end) {
        if (cancelled()) return false;
        beat();
        int64_t left = end - steadyMs();
        std::this_thread::sleep_for(std::chrono::milliseconds(left > 50 ? 50 : (left > 0 ? left : 0)));
    }
    return !cancelled();
}

// ---- Supervisor ----

Supervisor::Supervisor(Config cfg) : st_(std::make_shared<detail::State>()) { st_->cfg = cfg; }

Supervisor::~Supervisor() { stop(); }

void Supervisor::add(ModuleSpec spec) {
    std::lock_guard<std::mutex> lk(st_->mu);
    if (st_->started || spec.name.empty() || st_->entries.count(spec.name)) return;
    auto e = std::make_unique<detail::Entry>();
    std::string name = spec.name;
    e->spec = std::move(spec);
    st_->order.push_back(name);
    st_->entries[name] = std::move(e);
}

void Supervisor::start() {
    {
        std::lock_guard<std::mutex> lk(st_->mu);
        if (st_->started) return;
        st_->started = true;
        for (const auto& n : st_->order) detail::pushEvent(*st_, *st_->entries[n]);
    }
    auto st = st_;
    st_->loop = std::thread([st] { detail::loopMain(st); });
}

void Supervisor::stop() {
    std::thread t;
    {
        std::lock_guard<std::mutex> lk(st_->mu);
        if (st_->stopping) return;
        st_->stopping = true;
        t = std::move(st_->loop);
    }
    st_->cv.notify_all();
    if (t.joinable()) {
        if (t.get_id() == std::this_thread::get_id()) t.detach();  // stop() из обработчика фатальной ошибки
        else t.join();
    }
}

bool Supervisor::waitFor(const std::string& name, int timeoutMs) {
    std::unique_lock<std::mutex> lk(st_->mu);
    auto it = st_->entries.find(name);
    if (it == st_->entries.end()) return false;
    detail::Entry* e = it->second.get();
    return st_->cv.wait_for(lk, std::chrono::milliseconds(timeoutMs), [e] {
        return e->state == ModState::Ready || e->state == ModState::Done || e->state == ModState::Dead;
    });
}

bool Supervisor::rerun(const std::string& name) {
    std::lock_guard<std::mutex> lk(st_->mu);
    if (!st_->started || st_->stopping) return false;
    auto it = st_->entries.find(name);
    if (it == st_->entries.end() || it->second->spec.service) return false;

    // Сам модуль и все, кто от него зависит напрямую или через других
    std::vector<std::string> targets{name};
    for (bool grew = true; grew;) {
        grew = false;
        for (const auto& n : st_->order) {
            if (std::find(targets.begin(), targets.end(), n) != targets.end()) continue;
            for (const auto& d : st_->entries[n]->spec.deps) {
                if (std::find(targets.begin(), targets.end(), d) != targets.end()) {
                    targets.push_back(n);
                    grew = true;
                    break;
                }
            }
        }
    }
    for (const auto& n : st_->order) {
        if (std::find(targets.begin(), targets.end(), n) == targets.end()) continue;
        detail::Entry& e = *st_->entries[n];
        if (e.spec.service || e.spec.critical) continue;
        switch (e.state) {
            case ModState::Done:
            case ModState::Dead:
                e.failures = 0;
                e.error.clear();
                e.state = ModState::Pending;
                MLOGD(n.c_str(), "recheck");
                detail::pushEvent(*st_, e);
                break;
            case ModState::Starting:
                e.rerunQueued = true;  // уже работает: перезапустится сразу после завершения
                break;
            default:
                break;  // Pending/Restarting и так скоро запустятся заново
        }
    }
    return true;
}

bool Supervisor::info(const std::string& name, ModuleInfo* out) const {
    std::lock_guard<std::mutex> lk(st_->mu);
    auto it = st_->entries.find(name);
    if (it == st_->entries.end()) return false;
    *out = detail::infoOf(*it->second);
    return true;
}

std::vector<ModuleInfo> Supervisor::list() const {
    std::lock_guard<std::mutex> lk(st_->mu);
    std::vector<ModuleInfo> out;
    for (const auto& n : st_->order) out.push_back(detail::infoOf(*st_->entries.at(n)));
    return out;
}

std::map<std::string, std::string> Supervisor::result(const std::string& name) const {
    std::lock_guard<std::mutex> lk(st_->mu);
    auto it = st_->entries.find(name);
    if (it == st_->entries.end()) return {};
    return it->second->result;
}

void Supervisor::setListener(std::function<void(const Event&)> fn) {
    std::lock_guard<std::mutex> lk(st_->mu);
    st_->listener = std::move(fn);
}

void Supervisor::setFatalHandler(std::function<void(const std::string&, const std::string&)> fn) {
    std::lock_guard<std::mutex> lk(st_->mu);
    st_->fatalHandler = std::move(fn);
}

}  // namespace avm
