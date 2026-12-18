// Author: @Zhenya3415 (TG)
#include "settings.h"

#include <chrono>
#include <cstdio>
#include <vector>

#include "fs.h"
#include "log.h"

namespace avm {

namespace {

struct Spec {
    const char* key;
    bool isBool;
    bool defBool;
    std::vector<std::string> values;  // для перечислений
    const char* defValue;
};

const std::vector<Spec>& schema() {
    static const std::vector<Spec> s = {
        {"setup_done", true, false, {}, ""},
        {"check_updates", true, true, {}, ""},
        // Параметры разработчика открыты (7 быстрых нажатий на версию в «О приложении»)
        {"developer_mode", true, false, {}, ""},
        // Физическое стекло (модуль glassphysics) в доке: включается пресетом графики «Максимальная»
        {"physical_glass", true, false, {}, ""},
        {"update_channel", false, false, {"RELEASES", "BETA"}, "RELEASES"},
        {"log_level", false, false, {"OFF", "INFO", "WARNING", "ERROR", "DEBUG"}, "INFO"},
        {"language", false, false, {"SYSTEM", "RU", "EN"}, "SYSTEM"},
        {"theme", false, false, {"SYSTEM", "LIGHT", "DARK"}, "SYSTEM"},
        {"blur", true, false, {}, ""},
        {"liquid_glass", true, false, {}, ""},
        {"floating_dock", true, true, {}, ""},
        // Через сколько дней напомнить об отложенном обновлении (по умолчанию 3). Интерфейс предлагает 1, 3, 7, 14, 30;
        // остальные значения прежних версий (1..30) остаются допустимыми и округляются в интерфейсе
        {"update_remind_days", false, false,
         {"1", "2", "3", "4", "5", "6", "7", "8", "9", "10", "11", "12", "13", "14", "15", "16", "17", "18",
          "19", "20", "21", "22", "23", "24", "25", "26", "27", "28", "29", "30"},
         "3"},
        // Автоудаление краш-отчётов и сохранённых логов в /sdcard/AVM: хранить столько дней, 0 — по сроку не удалять.
        // Выполняется при запуске; о том, что удалено, главный экран сообщает красной плашкой
        {"autodelete_days", false, false, {"0", "1", "3", "7", "14", "30", "90"}, "30"},
        // Прозрачность Liquid Glass (ползунок как в iOS 27): 0 — плотное матовое, 10 — максимально прозрачное
        {"glass_clarity", false, false, {"0", "1", "2", "3", "4", "5", "6", "7", "8", "9", "10"}, "5"},
    };
    return s;
}

const Spec* findSpec(const std::string& key) {
    for (const auto& s : schema()) {
        if (key == s.key) return &s;
    }
    return nullptr;
}

constexpr int kSchemaVersion = 1;

}  // namespace

void Settings::resetToDefaults() {
    root_ = Json::object();
    root_.set("schema_version", Json::number(kSchemaVersion));
    for (const auto& s : schema()) {
        root_.set(s.key, s.isBool ? Json::boolean(s.defBool) : Json::string(s.defValue));
    }
}

bool Settings::validateAll() {
    bool fixed = false;
    const Json* ver = root_.find("schema_version");
    if (!ver || !ver->isNumber()) {
        root_.set("schema_version", Json::number(kSchemaVersion));
        fixed = true;
    }
    for (const auto& s : schema()) {
        const Json* v = root_.find(s.key);
        bool valid = false;
        if (v) {
            if (s.isBool) {
                valid = v->isBool();
            } else if (v->isString()) {
                for (const auto& allowed : s.values) valid = valid || allowed == v->asString();
            }
        }
        if (!valid) {
            ALOGW("settings", "key '%s' is missing or invalid, using the default value", s.key);
            root_.set(s.key, s.isBool ? Json::boolean(s.defBool) : Json::string(s.defValue));
            fixed = true;
        }
    }
    return fixed;
}

void Settings::load(const std::string& path) {
    std::lock_guard<std::mutex> lk(mu_);
    path_ = path;
    std::string text;
    if (!readFile(path, &text, 1u << 20)) {
        ALOGI("settings", "settings file not found, creating default settings");
        resetToDefaults();
        dirty_ = true;
        return;
    }
    Json parsed;
    std::string err;
    if (!Json::parse(text, &parsed, &err) || !parsed.isObject()) {
        ALOGE("settings", "settings.json is corrupted (%s), saving a .corrupt copy and resetting settings",
              err.empty() ? "not an object" : err.c_str());
        ::rename(path.c_str(), (path + ".corrupt").c_str());
        resetToDefaults();
        dirty_ = true;
        return;
    }
    root_ = std::move(parsed);
    if (validateAll()) dirty_ = true;
}

std::string Settings::getString(const std::string& key) const {
    std::lock_guard<std::mutex> lk(mu_);
    const Json* v = root_.find(key);
    return v && v->isString() ? v->asString() : std::string();
}

bool Settings::getBool(const std::string& key) const {
    std::lock_guard<std::mutex> lk(mu_);
    const Json* v = root_.find(key);
    if (v && v->isBool()) return v->asBool();
    const Spec* s = findSpec(key);
    return s ? s->defBool : false;
}

bool Settings::setString(const std::string& key, const std::string& value) {
    const Spec* s = findSpec(key);
    if (!s || s->isBool) return false;
    bool allowed = false;
    for (const auto& v : s->values) allowed = allowed || v == value;
    if (!allowed) return false;
    std::function<void(const std::string&)> notify;
    {
        std::lock_guard<std::mutex> lk(mu_);
        const Json* cur = root_.find(key);
        if (cur && cur->isString() && cur->asString() == value) return true;
        root_.set(key, Json::string(value));
        dirty_ = true;
        notify = listener_;
    }
    cv_.notify_all();
    if (notify) notify(key);
    return true;
}

bool Settings::setBool(const std::string& key, bool value) {
    const Spec* s = findSpec(key);
    if (!s || !s->isBool) return false;
    std::function<void(const std::string&)> notify;
    {
        std::lock_guard<std::mutex> lk(mu_);
        const Json* cur = root_.find(key);
        if (cur && cur->isBool() && cur->asBool() == value) return true;
        root_.set(key, Json::boolean(value));
        dirty_ = true;
        notify = listener_;
    }
    cv_.notify_all();
    if (notify) notify(key);
    return true;
}

int Settings::resetToFactory(const std::vector<std::string>& keep) {
    std::vector<std::string> changed;
    std::function<void(const std::string&)> notify;
    {
        std::lock_guard<std::mutex> lk(mu_);
        for (const auto& s : schema()) {
            bool kept = false;
            for (const auto& k : keep) kept = kept || k == s.key;
            if (kept) continue;
            const Json* cur = root_.find(s.key);
            const bool same = cur && (s.isBool ? cur->isBool() && cur->asBool() == s.defBool
                                               : cur->isString() && cur->asString() == s.defValue);
            if (same) continue;
            root_.set(s.key, s.isBool ? Json::boolean(s.defBool) : Json::string(s.defValue));
            changed.emplace_back(s.key);
        }
        if (!changed.empty()) dirty_ = true;
        notify = listener_;
    }
    if (!changed.empty()) cv_.notify_all();
    if (notify) for (const auto& key : changed) notify(key);
    return static_cast<int>(changed.size());
}

bool Settings::isDirty() const {
    std::lock_guard<std::mutex> lk(mu_);
    return dirty_;
}

bool Settings::waitDirty(int ms) {
    std::unique_lock<std::mutex> lk(mu_);
    cv_.wait_for(lk, std::chrono::milliseconds(ms), [this] { return dirty_; });
    return dirty_;
}

bool Settings::writeIfDirty(int lockTimeoutMs) {
    // Если предыдущая запись зависла на диске, не копим новые зависшие потоки
    std::unique_lock<std::timed_mutex> wl(writeMu_, std::defer_lock);
    if (!wl.try_lock_for(std::chrono::milliseconds(lockTimeoutMs))) {
        ALOGE("settings", "settings write lock busy for more than %d ms", lockTimeoutMs);
        return false;
    }
    std::string text;
    {
        std::lock_guard<std::mutex> lk(mu_);
        if (!dirty_) return true;
        text = root_.dump(2);
        dirty_ = false;
    }
    if (path_.empty() || !writeFileAtomic(path_, text)) {
        ALOGE("settings", "failed to write %s", path_.c_str());
        std::lock_guard<std::mutex> lk(mu_);
        dirty_ = true;
        return false;
    }
    ALOGD("settings", "settings.json saved (%zu bytes)", text.size());
    return true;
}

std::string Settings::snapshotJson() const {
    std::lock_guard<std::mutex> lk(mu_);
    return root_.dump(2);
}

void Settings::setChangeListener(std::function<void(const std::string&)> fn) {
    std::lock_guard<std::mutex> lk(mu_);
    listener_ = std::move(fn);
}

}  // namespace avm
