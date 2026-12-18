// Author: @Zhenya3415 (TG)
#include "platform.h"

#include <cstdint>
#include <map>
#include <mutex>

#ifdef __ANDROID__
#include <sys/system_properties.h>
#endif

namespace avm {

namespace {
std::mutex gMu;
std::map<std::string, std::string>& hints() {
    static std::map<std::string, std::string> m;
    return m;
}
#ifndef __ANDROID__
std::map<std::string, std::string>& fakeProps() {
    static std::map<std::string, std::string> m;
    return m;
}
#endif
}  // namespace

std::string getProp(const std::string& key) {
#ifdef __ANDROID__
    const prop_info* pi = __system_property_find(key.c_str());
    if (!pi) return std::string();
    std::string value;
    __system_property_read_callback(
        pi,
        [](void* cookie, const char*, const char* v, uint32_t) { static_cast<std::string*>(cookie)->assign(v); },
        &value);
    return value;
#else
    std::lock_guard<std::mutex> lk(gMu);
    auto it = fakeProps().find(key);
    return it == fakeProps().end() ? std::string() : it->second;
#endif
}

void setHint(const std::string& key, const std::string& value) {
    std::lock_guard<std::mutex> lk(gMu);
    hints()[key] = value;
}

std::string getHint(const std::string& key, const std::string& def) {
    std::lock_guard<std::mutex> lk(gMu);
    auto it = hints().find(key);
    return it == hints().end() ? def : it->second;
}

bool hasHint(const std::string& key) {
    std::lock_guard<std::mutex> lk(gMu);
    return hints().count(key) > 0;
}

#ifdef AVM_HOST
void setFakeProp(const std::string& key, const std::string& value) {
    std::lock_guard<std::mutex> lk(gMu);
    fakeProps()[key] = value;
}
void clearFakeProps() {
    std::lock_guard<std::mutex> lk(gMu);
    fakeProps().clear();
}
#endif

}  // namespace avm
