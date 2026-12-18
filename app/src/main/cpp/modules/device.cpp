// Author: @Zhenya3415 (TG)
#include <sys/utsname.h>

#include <cctype>

#include "../core/common.h"
#include "../core/log.h"
#include "../core/platform.h"
#include "modules.h"

namespace avm {

namespace {
// Пусто и «unknown» (как Build.UNKNOWN) — одно и то же: данных нет
std::string known(const std::string& v) {
    std::string t = trim(v);
    if (t.empty() || toLower(t) == "unknown") return std::string();
    return t;
}

std::string firstAbi() {
    std::string list = getProp("ro.product.cpu.abilist");
    size_t comma = list.find(',');
    std::string first = known(comma == std::string::npos ? list : list.substr(0, comma));
    if (!first.empty()) return first;
    first = known(getProp("ro.product.cpu.abi"));
    if (!first.empty()) return first;
    return std::string();
}
}  // namespace

bool deviceModule(ModuleContext& ctx) {
    const char* tag = ctx.name().c_str();
    ctx.beat();

    std::string manufacturer = known(getProp("ro.product.manufacturer"));
    if (!manufacturer.empty()) manufacturer[0] = static_cast<char>(std::toupper(static_cast<unsigned char>(manufacturer[0])));

    // Торговое название: у разных производителей свойство своё
    static const char* kMarketKeys[] = {
        "ro.product.marketname",       // Xiaomi, Redmi, POCO
        "ro.product.odm.marketname",
        "ro.vendor.oplus.market.name", // OPPO, OnePlus, realme
        "ro.config.marketing_name",    // Huawei, Honor
        "ro.vivo.market.name",
    };
    std::string market;
    for (const char* key : kMarketKeys) {
        market = trim(getProp(key));
        if (!market.empty()) {
            MLOGD(tag, "market name from %s = %s", key, market.c_str());
            break;
        }
    }

    std::string code = known(getProp("ro.product.model"));
    std::string release = known(getProp("ro.build.version.release"));
    std::string sdk = known(getProp("ro.build.version.sdk"));
    std::string fingerprint = known(getProp("ro.build.fingerprint"));

    struct utsname u;
    std::string kernel, cpu;
    if (uname(&u) == 0) {
        kernel = known(u.release);
        cpu = known(u.machine);
    } else {
        MLOGW(tag, "uname() failed");
    }
    std::string abi = firstAbi();

    ctx.set("manufacturer", manufacturer);
    ctx.set("market_name", market);
    ctx.set("model_code", code);
    ctx.set("android", release);
    ctx.set("sdk", sdk);
    ctx.set("kernel", kernel);
    ctx.set("cpu", cpu);
    ctx.set("abi", abi);
    ctx.set("fingerprint", fingerprint);

    MLOGI(tag, "device: %s %s (%s), Android %s (SDK %s), kernel %s, CPU %s, ABI %s", manufacturer.c_str(),
          market.c_str(), code.c_str(), release.c_str(), sdk.c_str(), kernel.c_str(), cpu.c_str(), abi.c_str());
    return true;
}

}  // namespace avm
