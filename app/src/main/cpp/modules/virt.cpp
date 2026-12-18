// Author: @Zhenya3415 (TG)
#include <sys/stat.h>
#include <unistd.h>

#include <cerrno>

#include <map>

#include "../core/common.h"
#include "../core/core.h"
#include "../core/evidence.h"
#include "../core/exec.h"
#include "../core/fs.h"
#include "../core/log.h"
#include "../core/platform.h"
#include "modules.h"

namespace avm {

VmInfo parseVmInfo(const std::string& output) {
    VmInfo r;
    std::string t = toLower(output);
    // Только точные ответы самого AVF; произвольный текст ошибки («... not supported») ответом не считается
    if (t.find("neither protected nor non-protected") != std::string::npos) {
        r.known = true;
    } else if (t.find("both protected and non-protected") != std::string::npos) {
        r.known = r.nonProtected = r.protectedVm = true;
    } else if (t.find("only non-protected") != std::string::npos) {
        r.known = r.nonProtected = true;
    } else if (t.find("only protected") != std::string::npos) {
        r.known = r.protectedVm = true;
    }
    return r;
}

// Итог по AVF. «full» только если подтверждены и каркас AVF, и обычные ВМ. Заявленное, но непроверенное
// даёт «unverified», а не «partial»/«full». «none» — только после проверки; нет данных — «unknown»
std::string computeAvf(const AvfEvidence& e) {
    const bool framework = e.feature == Tri::Yes || e.apex == Tri::Yes || e.vmTool;
    const bool frameworkAbsent = e.feature == Tri::No && e.apex == Tri::No && !e.vmTool;
    if (e.vm == Tri::Yes) return framework ? "full" : "partial";
    if (e.vm == Tri::No) return framework ? "partial" : "none";  // каркас есть, а ВМ запускать нельзя
    if (framework || e.claimed || e.protectedVm) return "unverified";
    if (frameworkAbsent) return "none";
    return "unknown";
}

namespace {
const char* const kNodes[] = {"kvm", "gunyah", "gzvm"};

bool isTrue(const std::string& v) { return v == "1" || v == "true"; }

bool has(const std::vector<std::string>& v, const char* what) {
    for (const auto& s : v) {
        if (s == what) return true;
    }
    return false;
}

// Без root SELinux может закрыть сам узел: тогда stat даёт EACCES, а не ENOENT, и это значит «узел есть».
// Чтобы не принять за узел отказ в доступе ко всему каталогу, сначала проверяется заведомо несуществующее имя:
// оно должно честно дать ENOENT, иначе EACCES ничего не доказывает
bool devLookupHonest() {
    struct stat st;
    return ::stat("/dev/avm-probe-nonexistent", &st) != 0 && errno == ENOENT;
}

bool nodePresent(const std::string& path, bool honest) {
    struct stat st;
    if (::stat(path.c_str(), &st) == 0) return true;
    return honest && (errno == EACCES || errno == EPERM);
}

// Что видно из-под root: свойства (приложению SELinux может их скрывать) и узлы /dev
struct RootProbe {
    bool ok = false;
    std::vector<std::string> nodes;
    std::map<std::string, std::string> props;
};

RootProbe probeAsRoot(ModuleContext& ctx, const std::string& su) {
    RootProbe p;
    ExecOptions opt;
    opt.timeoutMs = 5000;
    opt.tick = [&ctx] { ctx.beat(); };
    ExecResult r = execute(
        {su, "-c",
         "for n in kvm gunyah gzvm; do [ -e /dev/$n ] && echo node:$n; done; "
         "echo vm:$(getprop ro.boot.hypervisor.vm.supported); "
         "echo pvm:$(getprop ro.boot.hypervisor.protected_vm.supported); "
         "echo ver:$(getprop ro.boot.hypervisor.version); true"},
        opt);
    if (!r.ok()) return p;
    p.ok = true;
    for (const auto& line : splitLines(r.output)) {
        std::string l = trim(line);
        if (l.rfind("node:", 0) == 0) p.nodes.push_back(l.substr(5));
        else if (l.rfind("vm:", 0) == 0) p.props["vm"] = l.substr(3);
        else if (l.rfind("pvm:", 0) == 0) p.props["pvm"] = l.substr(4);
        else if (l.rfind("ver:", 0) == 0) p.props["ver"] = l.substr(4);
    }
    return p;
}

// Поддержка AVF как системы. Точный ответ — PackageManager.hasSystemFeature (его присылает Kotlin).
// Без подсказки ищем файл с описанием функции: нашли — Yes, не нашли — Unknown (файл мог быть недоступен)
Tri avfFeature(const char* tag) {
    if (hasHint("avf_feature")) {
        bool v = isTrue(getHint("avf_feature"));
        MLOGD(tag, "AVF feature as reported by the system: %d", v);
        return v ? Tri::Yes : Tri::No;
    }
    static const char* kDirs[] = {"/system", "/system_ext", "/product", "/vendor", "/odm"};
    for (const char* d : kDirs) {
        std::string f = std::string(d) + "/etc/permissions/android.software.virtualization_framework.xml";
        if (pathExists(f)) return Tri::Yes;
    }
    return Tri::Unknown;
}
}  // namespace

bool virtModule(ModuleContext& ctx) {
    const char* tag = ctx.name().c_str();
    ctx.beat();

    auto sec = ctx.dep("security");
    const bool root = sec["root"] == "granted";
    const std::string su = sec["su"].empty() ? "su" : sec["su"];

    RootProbe probe;
    if (root) probe = probeAsRoot(ctx, su);
    if (root && !probe.ok) MLOGW(tag, "failed to query the system with root");

    // Свойства: сначала как приложение, при пустом значении — из-под root
    auto prop = [&](const char* key, const char* rootKey) {
        std::string v = toLower(trim(getProp(key)));
        if (v.empty() && probe.ok) v = toLower(trim(probe.props[rootKey]));
        return v;
    };
    std::string version = prop("ro.boot.hypervisor.version", "ver");
    std::string vm = prop("ro.boot.hypervisor.vm.supported", "vm");
    std::string pvm = prop("ro.boot.hypervisor.protected_vm.supported", "pvm");
    const bool vmProp = isTrue(vm);
    const bool pvmProp = isTrue(pvm);
    MLOGD(tag, "properties: version='%s' vm='%s' protected_vm='%s'", version.c_str(), vm.c_str(), pvm.c_str());

    // Узлы /dev. Найденный узел — факт. Отсутствие — факт только если /dev обошли с root;
    // без root access() может сказать «нет» из-за SELinux, поэтому это «неизвестно»
    std::vector<std::string> nodes;
    if (probe.ok) {
        nodes = probe.nodes;
    } else {
        const bool honest = devLookupHonest();
        for (const char* n : kNodes) {
            if (nodePresent(std::string("/dev/") + n, honest)) nodes.push_back(n);
        }
    }
    std::string nodeList;
    for (const auto& n : nodes) nodeList += n + " ";
    MLOGD(tag, "nodes in /dev: [%s] (root=%d, root probe=%d)", nodeList.c_str(), root, probe.ok);
    const char* hvNode = !nodes.empty() ? "true" : (probe.ok ? "false" : "unknown");

    // APEX: «нет» только при ENOENT, отказ в доступе — «неизвестно»
    const Tri apex = dirState("/apex/com.android.virt");

    // Утилита vm: её «vm info» — тот же ответ, что получает само AVF. Без root её не запустить
    bool vmTool = false;
    VmInfo info;
    if (root && apex != Tri::No) {
        ExecOptions opt;
        opt.timeoutMs = 6000;
        opt.tick = [&ctx] { ctx.beat(); };
        const std::string since = logcatSince(3);  // окно улик начинается чуть раньше запуска
        ExecResult r = execute({su, "-c", "/apex/com.android.virt/bin/vm info 2>&1"}, opt);
        MLOGD(tag, "vm info: started=%d exit=%d out='%s'", r.started, r.exitCode, trim(r.output).c_str());
        // Только чистый запуск: код 0 и ответ в точных формулировках AVF
        if (r.started && !r.timedOut && r.signal == 0 && r.exitCode == 0) {
            info = parseVmInfo(r.output);
            vmTool = info.known;
        }
        // Не получили ответ AVF: сразу снимаем улики за эти секунды (logcat-окно, dmesg, tombstone).
        // Ответ «vm info» в обычном случае (в том числе честное «нет») уликами не сопровождается
        if (!vmTool) {
            EvidenceRequest er;
            er.dir = Core::get().paths().evidenceDir;
            er.name = "vm-info";
            er.su = su;
            er.since = since;
            er.tick = [&ctx] { ctx.beat(); };
            er.header = "command: " + su + " -c /apex/com.android.virt/bin/vm info 2>&1\n" +
                        "started=" + std::to_string(r.started) + " timedOut=" + std::to_string(r.timedOut) +
                        " signal=" + std::to_string(r.signal) + " exit=" + std::to_string(r.exitCode) + "\n" +
                        "output:\n" + trim(r.output);
            std::string f = captureEvidence(er);
            if (!f.empty()) MLOGI(tag, "vm info gave no usable answer, evidence saved: %s", f.c_str());
        }
    }

    // Поддержка обычных ВМ. Свойства ro.boot.hypervisor.* — лишь заявление системы (их можно подделать или
    // оставить от другой прошивки), поэтому достоверно только:
    //  1) ответ «vm info» (главнее всего: и «да», и «нет»);
    //  2) корневой обход /dev не нашёл ни одного узла — ВМ запускать нечем;
    //  3) узел есть, и свойство его подтверждает.
    // Всё остальное — «заявлено» и даёт максимум «не подтверждена»
    Tri vmState = Tri::Unknown;
    if (info.known) vmState = info.nonProtected ? Tri::Yes : Tri::No;
    else if (probe.ok && nodes.empty()) vmState = Tri::No;
    else if (!nodes.empty() && vmProp) vmState = Tri::Yes;
    const bool protectedOk = info.known ? info.protectedVm : (vmState == Tri::Yes && pvmProp);

    // Гипервизор: имя по узлу — факт; по строке версии — только заявление
    std::string hypervisor;
    bool hvVerified = !nodes.empty();
    if (has(nodes, "gunyah")) hypervisor = "gunyah";
    else if (has(nodes, "gzvm")) hypervisor = "geniezone";
    else if (has(nodes, "kvm")) hypervisor = (protectedOk || version.find("protected") != std::string::npos) ? "pkvm" : "kvm";
    else if (version.find("gunyah") != std::string::npos) hypervisor = "gunyah";
    else if (version.find("geniezone") != std::string::npos || version.find("gzvm") != std::string::npos)
        hypervisor = "geniezone";
    else if (version.find("kvm") != std::string::npos) hypervisor = "kvm";
    else hypervisor = probe.ok ? "none" : "unknown";  // «отсутствует» только после обхода /dev с root

    AvfEvidence ev;
    ev.feature = avfFeature(tag);
    ev.apex = apex;
    ev.vmTool = vmTool;
    ev.vm = vmState;
    ev.claimed = vmProp && vmState != Tri::Yes && vmState != Tri::No;
    ev.protectedVm = protectedOk;
    std::string avf = computeAvf(ev);

    ctx.set("hypervisor", hypervisor);
    ctx.set("hypervisor_verified", hvVerified ? "true" : "false");
    ctx.set("hv_node", hvNode);
    ctx.set("avf", avf);
    ctx.set("avf_feature", ev.feature == Tri::Yes ? "true" : (ev.feature == Tri::No ? "false" : "unknown"));
    ctx.set("protected_vm", protectedOk ? "true" : "false");
    MLOGI(tag, "hypervisor: %s (node=%s), AVF: %s (feature=%d apex=%d vm_tool=%d vm=%d claimed=%d protected=%d)",
          hypervisor.c_str(), hvNode, avf.c_str(), static_cast<int>(ev.feature), static_cast<int>(ev.apex),
          ev.vmTool, static_cast<int>(ev.vm), ev.claimed, ev.protectedVm);
    return true;
}

}  // namespace avm
