// Author: @Zhenya3415 (TG)
#include "../core/common.h"
#include "../core/log.h"
#include "modules.h"

namespace avm {

Arch classifyArch(const std::string& value) {
    std::string v = toLower(trim(value));
    if (v.empty()) return Arch::Unknown;
    if (v.find("aarch64") != std::string::npos || v.find("arm64") != std::string::npos) return Arch::Arm64;
    return Arch::Other;
}

std::string computeSupport(const std::string& hvNode, const std::string& avf, Arch cpu, Arch system) {
    // AVF официально только на arm64: другая архитектура — проверенное «нет»
    if (cpu == Arch::Other || system == Arch::Other) return "none";
    // С root проверен /dev целиком и узла гипервизора нет: ВМ запускать нечем
    if (hvNode == "false") return "none";

    std::string b;
    if (avf == "full") b = "full";
    else if (avf == "partial") b = "partial";
    else if (avf == "unverified") b = "unverified";
    else if (avf == "none") b = hvNode == "true" ? "partial" : "none";  // железо есть, программной части нет
    else b = hvNode == "true" ? "partial" : "unknown";

    // Архитектуру не определили: «полная» без неё не утверждается
    if ((cpu == Arch::Unknown || system == Arch::Unknown) && b == "full") return "unverified";
    return b;
}

bool supportModule(ModuleContext& ctx) {
    const char* tag = ctx.name().c_str();
    ctx.beat();
    // Если зависимость мертва, её данных нет: работаем с «неизвестно» (деградированный режим)
    auto device = ctx.dep("device");
    auto virt = ctx.dep("virt");
    std::string hvNode = virt.count("hv_node") ? virt["hv_node"] : "unknown";
    std::string avf = virt.count("avf") ? virt["avf"] : "unknown";
    Arch cpu = classifyArch(device.count("cpu") ? device["cpu"] : "");
    Arch sys = classifyArch(device.count("abi") ? device["abi"] : "");

    std::string status = computeSupport(hvNode, avf, cpu, sys);
    ctx.set("status", status);
    MLOGI(tag, "result: %s (node=%s, avf=%s, cpu=%d, abi=%d)", status.c_str(), hvNode.c_str(), avf.c_str(),
          static_cast<int>(cpu), static_cast<int>(sys));
    return true;
}

}  // namespace avm
