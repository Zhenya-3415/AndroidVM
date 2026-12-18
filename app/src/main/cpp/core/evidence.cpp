// Author: @Zhenya3415 (TG)
#include "evidence.h"

#include <time.h>

#include <algorithm>
#include <vector>

#include "common.h"
#include "exec.h"
#include "fs.h"
#include "log.h"

namespace avm {

namespace {

std::string formatLocal(time_t t, const char* fmt) {
    struct tm lt;
    localtime_r(&t, &lt);
    char buf[64];
    strftime(buf, sizeof(buf), fmt, &lt);
    return buf;
}

// Каталоги tombstone: стандартный и MIUI/HyperOS. Список коротко и намеренно без «умных» догадок:
// чего нет — просто пропускается
const char* const kScript =
    "echo '== logcat (window)'; "
    "logcat -b main,system,crash -v threadtime -d -T '%SINCE%' 2>&1 "
    "| grep -a -F -e avc: -e irtualizationService -e irtualizationservice -e virtmgr -e crosvm "
    "-e androidvm -e zhenya3415 | tail -n 200; "
    "echo '== dmesg'; "
    "dmesg 2>&1 | grep -a -F -e avc: -e irtualization -e virtmgr -e crosvm -e KernelSU | tail -n 60; "
    "echo '== tombstones'; "
    "for d in /data/tombstones /data/miuilog/stability/nativecrash/tombstones; do "
    "[ -d \"$d\" ] || continue; echo \"[$d]\"; "
    "ls -t \"$d\" 2>/dev/null | head -n 3 | while read f; do echo \"$f\"; "
    "grep -a -m1 -F 'Abort message' \"$d/$f\" 2>/dev/null; done; done; true";

void pruneOld(const std::string& dir, int keep) {
    std::vector<std::string> names = listDir(dir);
    // Имена содержат метку времени yyyymmdd-hhmmss, поэтому лексикографический порядок = хронологический
    // внутри одного события; для разных событий этого достаточно: цель — не дать каталогу расти
    std::sort(names.begin(), names.end());
    while (static_cast<int>(names.size()) > keep) {
        removePath(joinPath(dir, names.front()));
        names.erase(names.begin());
    }
}

}  // namespace

std::string logcatSince(int secondsBack) {
    return formatLocal(time(nullptr) - secondsBack, "%m-%d %H:%M:%S") + ".000";
}

std::string captureEvidence(const EvidenceRequest& req) {
    if (req.dir.empty()) return "";
    makeDirs(req.dir);

    std::string body = "event: " + req.name + "\n";
    body += "time: " + formatLocal(time(nullptr), "%Y-%m-%d %H:%M:%S") + "\n";
    body += "log window since: " + req.since + "\n\n";
    body += req.header + "\n\n";

    if (req.su.empty()) {
        body += "root is not available: system logs were not collected\n";
    } else {
        std::string script = kScript;
        const std::string mark = "%SINCE%";
        script.replace(script.find(mark), mark.size(), req.since);

        ExecOptions opt;
        opt.timeoutMs = req.timeoutMs;
        opt.maxOutput = 128 * 1024;
        opt.tick = req.tick;
        ExecResult r = execute({req.su, "-c", script}, opt);
        if (!r.started) body += "evidence command did not start\n";
        else if (r.timedOut) body += "evidence command timed out after " + std::to_string(req.timeoutMs) + " ms, output may be incomplete\n";
        body += r.output;
        if (!body.empty() && body.back() != '\n') body += '\n';
    }

    const std::string file = joinPath(req.dir, req.name + "-" + formatLocal(time(nullptr), "%Y%m%d-%H%M%S") + ".txt");
    if (!writeFileAtomic(file, body)) {
        MLOGW("evidence", "failed to write %s", file.c_str());
        return "";
    }
    pruneOld(req.dir, req.keepFiles);
    return file;
}

}  // namespace avm
