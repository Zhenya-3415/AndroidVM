// Author: @Zhenya3415 (TG)
// Тесты ядра на компьютере: cmake -S . -B build -DAVM_BUILD_TESTS=ON && cmake --build build && ./build/avm_tests
#include <signal.h>
#include <sys/stat.h>
#include <sys/time.h>
#include <sys/wait.h>
#include <unistd.h>

#include <algorithm>
#include <atomic>
#include <chrono>
#include <cstdio>
#include <cstdlib>
#include <stdexcept>
#include <set>
#include <thread>
#include <vector>

#include "../core/archive.h"
#include "../core/core.h"
#include "../core/crash.h"
#include "../core/exec.h"
#include "../core/fs.h"
#include "../core/json.h"
#include "../core/log.h"
#include "../core/logstore.h"
#include "../core/paths.h"
#include "../core/platform.h"
#include "../core/session.h"
#include "../core/settings.h"
#include "../core/supervisor.h"
#include "../modules/modules.h"

using namespace avm;

static int gFail = 0;
static int gChecks = 0;
#define CHECK(c)                                                          \
    do {                                                                  \
        gChecks++;                                                        \
        if (!(c)) {                                                       \
            fprintf(stderr, "FAIL %s:%d: %s\n", __FILE__, __LINE__, #c);  \
            gFail++;                                                      \
        }                                                                 \
    } while (0)

// Тест подставляет свойства гипервизора, но модуль virt смотрит и в настоящий /dev хоста.
// На машинах с /dev/kvm (например, раннеры CI) честный ответ другой, поэтому такие проверки пропускаются
static bool hostHasHypervisorNode() {
    struct stat st;
    for (const char* n : {"/dev/kvm", "/dev/gunyah", "/dev/gzvm"}) {
        if (::stat(n, &st) == 0) return true;
    }
    return false;
}

static std::string tmpDir() {
    char t[] = "/tmp/avmtestXXXXXX";
    return mkdtemp(t);
}

static std::string sh(const std::string& cmd) {
    std::string out;
    FILE* p = popen(cmd.c_str(), "r");
    if (!p) return out;
    char buf[4096];
    size_t n;
    while ((n = fread(buf, 1, sizeof buf, p)) > 0) out.append(buf, n);
    pclose(p);
    return out;
}

static bool waitUntil(const std::function<bool()>& pred, int ms) {
    int64_t end = steadyMs() + ms;
    while (steadyMs() < end) {
        if (pred()) return true;
        std::this_thread::sleep_for(std::chrono::milliseconds(10));
    }
    return pred();
}

static SupervisorConfig fast() {
    SupervisorConfig c;
    c.tickMs = 10;
    c.restartBackoffMs = 10;
    return c;
}

// ---------------------------------------------------------------- JSON
static void testJson() {
    Json j;
    std::string err;
    CHECK(Json::parse(R"({"a":1,"b":[true,null,"x\u00e9\ud83d\ude00"],"c":{"d":-2.5e1}})", &j, &err));
    CHECK(j.find("a")->asNumber() == 1);
    CHECK(j.find("b")->elems().size() == 3);
    CHECK(j.find("b")->elems()[2].asString() == "x\xC3\xA9\xF0\x9F\x98\x80");
    CHECK(j.find("c")->find("d")->asNumber() == -25);
    Json round;
    CHECK(Json::parse(j.dump(2), &round, &err));
    CHECK(round.dump(-1) == j.dump(-1));
    for (const char* bad : {"{", "[1,]", "{\"a\":1} x", "\"\\ud800\"", "01", "{\"a\" 1}", "nul", ""}) {
        Json x;
        CHECK(!Json::parse(bad, &x, &err));
    }
    std::string deep(100, '[');
    Json x;
    CHECK(!Json::parse(deep, &x, &err));
    Json o = Json::object();
    o.set("k", Json::string("a\"b\n\x01"));
    CHECK(o.dump(-1) == "{\"k\":\"a\\\"b\\n\\u0001\"}");
}

// ---------------------------------------------------------------- tar.gz
static void testArchive() {
    std::string dir = tmpDir();
    TarBuilder tar;
    CHECK(tar.add("latest.log", "hello\n", 1700000000));
    CHECK(tar.add("machines/m1/settings.json", std::string(1000, 'x'), 1700000000));
    std::string gz;
    CHECK(gzipCompress(tar.finish(), &gz));
    CHECK(writeFileAtomic(dir + "/t.log.gz", gz));
    std::string list = sh("tar -tzf " + dir + "/t.log.gz 2>&1");
    CHECK(list.find("latest.log") != std::string::npos);
    CHECK(list.find("machines/m1/settings.json") != std::string::npos);
    CHECK(sh("tar -xzOf " + dir + "/t.log.gz latest.log") == "hello\n");

    // каталог целиком
    makeDirs(dir + "/src/sub");
    writeFileAtomic(dir + "/src/a.txt", "A");
    writeFileAtomic(dir + "/src/sub/b.txt", "B");
    std::string err;
    CHECK(tarGzDirectory(dir + "/src", dir + "/d.tar.gz", &err));
    CHECK(sh("tar -xzOf " + dir + "/d.tar.gz sub/b.txt") == "B");
}

// ---------------------------------------------------------------- Settings
static void testSettings() {
    std::string dir = tmpDir();
    std::string path = dir + "/settings.json";
    {
        Settings s;
        s.load(path);
        CHECK(s.getString("theme") == "SYSTEM");
        CHECK(s.getBool("floating_dock"));
        CHECK(!s.getBool("blur"));
        CHECK(s.isDirty());  // файла не было: значения по умолчанию будут записаны
        CHECK(s.setString("theme", "DARK"));
        CHECK(!s.setString("theme", "PINK"));
        CHECK(!s.setString("nope", "x"));
        CHECK(!s.setBool("theme", true));
        CHECK(s.setBool("blur", true));
        CHECK(s.writeIfDirty());
        CHECK(!s.isDirty());
    }
    {
        Settings s;
        s.load(path);
        CHECK(s.getString("theme") == "DARK");
        CHECK(s.getBool("blur"));
        CHECK(!s.isDirty());
    }
    // неверное значение и чужой ключ
    writeFileAtomic(path, R"({"theme":"PINK","blur":"yes","future_key":{"a":1}})");
    {
        Settings s;
        s.load(path);
        CHECK(s.getString("theme") == "SYSTEM");
        CHECK(!s.getBool("blur"));
        CHECK(s.writeIfDirty());
        std::string text;
        readFile(path, &text);
        CHECK(text.find("future_key") != std::string::npos);
    }
    // битый файл
    writeFileAtomic(path, "{not json");
    {
        Settings s;
        s.load(path);
        CHECK(pathExists(path + ".corrupt"));
        CHECK(s.getString("log_level") == "INFO");
    }
}

// ---------------------------------------------------------------- Logger
static void testLogger() {
    std::string dir = tmpDir();
    Logger& L = Logger::get();
    L.clearRing();
    CHECK(L.open(dir + "/latest.log", dir + "/modules.log", LogSetting::Error));
    MLOGD("t", "debug-line-1");
    MLOGE("t", "error-line-1");
    ALOGI("t", "info-app");
    ALOGE("t", "error-app");
    std::string app, mod;
    readFile(dir + "/latest.log", &app);
    readFile(dir + "/modules.log", &mod);
    CHECK(app.find("info-app") == std::string::npos);  // отфильтровано настройкой
    CHECK(app.find("error-app") != std::string::npos);
    CHECK(mod.find("debug-line-1") == std::string::npos);
    CHECK(mod.find("error-line-1") != std::string::npos);
    // кольцо хранит всё на уровне Debug независимо от настройки
    std::string ring = L.modulesRingText();
    CHECK(ring.find("debug-line-1") != std::string::npos);
    CHECK(ring.find("error-line-1") != std::string::npos);

    L.setSetting(LogSetting::Off);
    ALOGE("t", "should-not-appear");
    readFile(dir + "/latest.log", &app);
    CHECK(app.find("should-not-appear") == std::string::npos);
    L.setSetting(LogSetting::Debug);
    MLOGD("t", "now-visible");
    readFile(dir + "/modules.log", &mod);
    CHECK(mod.find("now-visible") != std::string::npos);

    // кольцо не растёт бесконечно
    for (int i = 0; i < 6000; i++) MLOGD("t", "spam-%d", i);
    std::string ring2 = L.modulesRingText();
    CHECK(ring2.find("spam-5999") != std::string::npos);
    CHECK(ring2.find("spam-0\n") == std::string::npos);
    L.close();
}

// ---------------------------------------------------------------- Exec
static void testExec() {
    int ticks = 0;
    ExecOptions o;
    o.tick = [&] { ticks++; };
    ExecResult r = execute({"echo", "hi"}, o);
    CHECK(r.ok());
    CHECK(r.output == "hi\n");

    ExecOptions t;
    t.timeoutMs = 300;
    int64_t t0 = steadyMs();
    ExecResult slow = execute({"sleep", "5"}, t);
    CHECK(slow.started && slow.timedOut);
    CHECK(steadyMs() - t0 < 2500);

    ExecResult missing = execute({"definitely-not-a-program-avm"}, ExecOptions());
    CHECK(!missing.started);

    ExecResult fail = execute({"sh", "-c", "exit 3"}, ExecOptions());
    CHECK(fail.started && fail.exitCode == 3 && !fail.ok());

    // вывод в файл
    std::string dir = tmpDir();
    ExecOptions f;
    f.outFile = dir + "/out.txt";
    CHECK(execute({"sh", "-c", "echo out; echo err 1>&2"}, f).ok());
    // Запуск с неполным/сбрасываемым набором сигналов не должен ломать exec (регрессия: на bionic ребёнок падал с 127)
    ExecResult idr = execute({"id"}, ExecOptions());
    CHECK(idr.started && idr.exitCode == 0 && idr.output.find("uid=") != std::string::npos);

    std::string text;
    readFile(dir + "/out.txt", &text);
    CHECK(text == "out\nerr\n");
}

// ---------------------------------------------------------------- Supervisor
static void testSupervisor() {
    // a) зависимости и передача результатов
    {
        Supervisor sup(fast());
        ModuleSpec a;
        a.name = "a";
        a.run = [](ModuleContext& c) { c.sleepMs(50); c.set("v", "42"); return true; };
        ModuleSpec b;
        b.name = "b";
        b.deps = {"a"};
        b.run = [](ModuleContext& c) { c.set("got", c.dep("a")["v"]); return true; };
        sup.add(b);  // порядок добавления не важен
        sup.add(a);
        sup.start();
        CHECK(sup.waitFor("b", 3000));
        CHECK(sup.result("b")["got"] == "42");
    }
    // b) нестабильный: два сбоя, потом успех
    {
        Supervisor sup(fast());
        auto runs = std::make_shared<std::atomic<int>>(0);
        ModuleSpec m;
        m.name = "flaky";
        m.run = [runs](ModuleContext&) { return ++*runs > 2; };
        sup.add(m);
        sup.start();
        CHECK(sup.waitFor("flaky", 3000));
        ModuleInfo i;
        sup.info("flaky", &i);
        CHECK(i.state == ModState::Done);
        CHECK(i.restarts == 2);
        CHECK(*runs == 3);
    }
    // c) некритичный всегда падает: 1 запуск + 3 перезапуска, остальные живут
    {
        Supervisor sup(fast());
        std::atomic<int> fatalCalls{0};
        sup.setFatalHandler([&](const std::string&, const std::string&) { fatalCalls++; });
        auto runs = std::make_shared<std::atomic<int>>(0);
        ModuleSpec bad;
        bad.name = "bad";
        bad.run = [runs](ModuleContext& c) { (*runs)++; c.fail("боком"); return false; };
        ModuleSpec good;
        good.name = "good";
        good.run = [](ModuleContext& c) { c.set("ok", "1"); return true; };
        ModuleSpec dependent;
        dependent.name = "dependent";
        dependent.deps = {"bad"};
        dependent.run = [](ModuleContext& c) { c.set("saw_bad", c.depAvailable("bad") ? "alive" : "dead"); return true; };
        sup.add(bad);
        sup.add(good);
        sup.add(dependent);
        sup.start();
        CHECK(sup.waitFor("bad", 3000));
        CHECK(sup.waitFor("dependent", 3000));
        ModuleInfo i;
        sup.info("bad", &i);
        CHECK(i.state == ModState::Dead);
        CHECK(i.restarts == 3);
        CHECK(*runs == 4);
        CHECK(i.error == "боком");
        sup.info("good", &i);
        CHECK(i.state == ModState::Done);
        CHECK(sup.result("dependent")["saw_bad"] == "dead");  // зависимость мертва, модуль работает без неё
        std::this_thread::sleep_for(std::chrono::milliseconds(100));
        CHECK(fatalCalls == 0);
    }
    // d) зависание: поток брошен, модуль поднят заново, поздний результат старого игнорируется
    {
        Supervisor sup(fast());
        auto runs = std::make_shared<std::atomic<int>>(0);
        ModuleSpec m;
        m.name = "hang";
        m.heartbeatTimeoutMs = 150;
        m.run = [runs](ModuleContext& c) {
            if (++*runs == 1) {
                while (!c.cancelled()) std::this_thread::sleep_for(std::chrono::milliseconds(5));  // без beat()
                c.set("v", "stale");  // после отмены: должно игнорироваться
                return true;
            }
            c.set("v", "fresh");
            return true;
        };
        sup.add(m);
        sup.start();
        CHECK(sup.waitFor("hang", 3000));
        std::this_thread::sleep_for(std::chrono::milliseconds(100));
        ModuleInfo i;
        sup.info("hang", &i);
        CHECK(i.state == ModState::Done);
        CHECK(i.abandoned == 1);
        CHECK(sup.result("hang")["v"] == "fresh");
    }
    // e) исключение = сбой; критичный модуль исчерпал попытки -> фатальный обработчик ровно один раз
    {
        Supervisor sup(fast());
        std::atomic<int> fatalCalls{0};
        std::string fatalModule;
        std::mutex mu;
        sup.setFatalHandler([&](const std::string& m, const std::string&) {
            std::lock_guard<std::mutex> lk(mu);
            fatalModule = m;
            fatalCalls++;
        });
        ModuleSpec crit;
        crit.name = "crit";
        crit.critical = true;
        crit.run = [](ModuleContext&) -> bool { throw std::runtime_error("бум"); };
        ModuleSpec crit2 = crit;
        crit2.name = "crit2";
        sup.add(crit);
        sup.add(crit2);
        sup.start();
        CHECK(waitUntil([&] { return fatalCalls.load() >= 1; }, 3000));
        std::this_thread::sleep_for(std::chrono::milliseconds(200));
        CHECK(fatalCalls == 1);
        ModuleInfo i;
        sup.info("crit", &i);
        CHECK(i.error.find("бум") != std::string::npos);
    }
    // f) служба: ready, heartbeat, остановка
    {
        Supervisor sup(fast());
        ModuleSpec s;
        s.name = "svc";
        s.service = true;
        s.run = [](ModuleContext& c) {
            c.ready();
            while (!c.cancelled()) c.sleepMs(20);
            return true;
        };
        sup.add(s);
        sup.start();
        CHECK(sup.waitFor("svc", 3000));
        ModuleInfo i;
        sup.info("svc", &i);
        CHECK(i.state == ModState::Ready);
        std::this_thread::sleep_for(std::chrono::milliseconds(300));
        sup.info("svc", &i);
        CHECK(i.state == ModState::Ready && i.restarts == 0);
        sup.stop();
    }
    // g) события доходят до слушателя
    {
        Supervisor sup(fast());
        std::atomic<int> done{0};
        sup.setListener([&](const Event& e) {
            if (e.info.state == ModState::Done) done++;
        });
        ModuleSpec m;
        m.name = "m";
        m.run = [](ModuleContext&) { return true; };
        sup.add(m);
        sup.start();
        CHECK(waitUntil([&] { return done.load() == 1; }, 2000));
    }
}

// ---------------------------------------------------------------- Модули Главной
static void testModules() {
    CHECK(classifyArch("aarch64") == Arch::Arm64);
    CHECK(classifyArch("arm64-v8a") == Arch::Arm64);
    CHECK(classifyArch("x86_64") == Arch::Other);
    CHECK(classifyArch("") == Arch::Unknown);
    // computeSupport(узел, avf, cpu, abi): «none» только при проверенном «нет», нет проверки — unknown/unverified
    const Arch A = Arch::Arm64;
    CHECK(computeSupport("true", "full", A, A) == "full");
    CHECK(computeSupport("unknown", "full", A, A) == "full");  // AVF подтвердил сам
    CHECK(computeSupport("true", "partial", A, A) == "partial");
    CHECK(computeSupport("true", "unverified", A, A) == "unverified");
    CHECK(computeSupport("unknown", "unverified", A, A) == "unverified");
    CHECK(computeSupport("true", "none", A, A) == "partial");
    CHECK(computeSupport("unknown", "none", A, A) == "none");
    CHECK(computeSupport("unknown", "unknown", A, A) == "unknown");  // раньше было «не поддерживается»
    CHECK(computeSupport("true", "unknown", A, A) == "partial");
    CHECK(computeSupport("false", "full", A, A) == "none");           // с root узла нет
    CHECK(computeSupport("false", "unverified", A, A) == "none");
    CHECK(computeSupport("true", "full", Arch::Other, A) == "none");
    CHECK(computeSupport("true", "full", A, Arch::Other) == "none");
    CHECK(computeSupport("true", "full", Arch::Unknown, A) == "unverified");
    CHECK(computeSupport("true", "partial", Arch::Unknown, A) == "partial");
    CHECK(computeSupport("unknown", "unknown", Arch::Unknown, A) == "unknown");

    // реальные модули на «подставных» свойствах. su недоступен (PATH пуст): root = missing
    const char* oldPath = getenv("PATH");
    std::string saved = oldPath ? oldPath : "";
    setenv("PATH", "/nonexistent", 1);
    clearFakeProps();
    setFakeProp("ro.product.manufacturer", "xiaomi");
    setFakeProp("ro.product.marketname", "Redmi 13C");
    setFakeProp("ro.product.model", "23108RN04Y");
    setFakeProp("ro.build.version.release", "14");
    setFakeProp("ro.product.cpu.abilist", "arm64-v8a,armeabi-v7a");
    setFakeProp("ro.boot.hypervisor.version", "gunyah-hyp");
    setFakeProp("ro.boot.hypervisor.vm.supported", "1");
    setFakeProp("ro.boot.hypervisor.protected_vm.supported", "1");
    setHint("avf_feature", "1");

    Supervisor sup(fast());
    for (auto spec : std::vector<ModuleSpec>{
             {"device", false, false, {}, 8000, 3, deviceModule},
             {"security", false, false, {}, 8000, 3, securityModule},
             {"virt", false, false, {"security"}, 8000, 3, virtModule},
             {"support", false, false, {"device", "virt"}, 8000, 3, supportModule},
         }) {
        sup.add(spec);
    }
    sup.start();
    CHECK(sup.waitFor("support", 10000));
    auto dev = sup.result("device");
    CHECK(dev["manufacturer"] == "Xiaomi");
    CHECK(dev["market_name"] == "Redmi 13C");
    CHECK(dev["model_code"] == "23108RN04Y");
    CHECK(dev["abi"] == "arm64-v8a");
    CHECK(!dev["kernel"].empty());
    auto sec = sup.result("security");
    CHECK(sec["root"] == "nosu");
    auto virt = sup.result("virt");
    if (hostHasHypervisorNode()) {
        std::printf("SKIP: на хосте есть узел гипервизора в /dev, проверки подставных свойств пропущены\n");
    } else {
        CHECK(virt["hypervisor"] == "gunyah");
        CHECK(virt["hypervisor_verified"] == "false");  // имя только из свойства
        // Без root поддержка лишь заявлена свойствами и не подтверждена
        CHECK(virt["avf"] == "unverified");
        CHECK(virt["hv_node"] == "unknown");
    }
    CHECK(sec["root"] == "nosu");
    ModuleInfo i;
    sup.info("support", &i);
    CHECK(i.state == ModState::Done);
    // на хосте процессор x86_64, поэтому итог «не поддерживается»
    CHECK(sup.result("support")["status"] == "none");
    sup.stop();

    // su, который только заявляет uid 0 и не запускает helper: root не засчитывается
    std::string bin = tmpDir() + "/bin";
    ::mkdir(bin.c_str(), 0755);
    std::string suPath = bin + "/su";
    auto writeSu = [&suPath](const char* body) {
        FILE* f = fopen(suPath.c_str(), "w");
        CHECK(f != nullptr);
        if (!f) return;
        fputs(body, f);
        fclose(f);
        ::chmod(suPath.c_str(), 0755);
    };
    writeSu("#!/bin/sh\nprintf 'Uid:\\t0\\t0\\t0\\t0\\n'\n");
    setenv("PATH", (bin + ":/usr/bin:/bin").c_str(), 1);
    {
        Supervisor fake(fast());
        fake.add({"security", false, false, {}, 8000, 3, securityModule});
        fake.start();
        CHECK(fake.waitFor("security", 10000));
        CHECK(fake.result("security")["root"] == "missing");
        fake.stop();
    }

    // Magisk определяется по -v/-V и без выданных прав
    writeSu("#!/bin/sh\n"
            "case \"$1\" in -v) echo '31.1:MAGISKSU';; -V) echo 31100;; *) echo 'Permission denied'; exit 1;; esac\n");
    {
        Supervisor denied(fast());
        denied.add({"security", false, false, {}, 8000, 3, securityModule});
        denied.start();
        CHECK(denied.waitFor("security", 10000));
        auto result = denied.result("security");
        CHECK(result["root"] == "denied");
        CHECK(result["root_manager"] == "magisk");
        CHECK(result["root_version"] == "31100");
        denied.stop();
    }

    // Настоящий uid 0 есть только при запуске тестов от root
    if (::geteuid() != 0) {
        setenv("PATH", saved.c_str(), 1);
        return;
    }
    writeSu("#!/bin/sh\n"
            "if [ \"$1\" = \"-v\" ]; then echo '27.0:MAGISKSU'; exit 0; fi\n"
            "case \"$2\" in\n"
            "  getenforce) echo Enforcing;;\n"
            "  *) /bin/sh -c \"$2\";;\n"
            "esac\n");
    Supervisor sup2(fast());
    for (auto spec : std::vector<ModuleSpec>{
             {"device", false, false, {}, 8000, 3, deviceModule},
             {"security", false, false, {}, 8000, 3, securityModule},
             {"virt", false, false, {"security"}, 8000, 3, virtModule},
             {"support", false, false, {"device", "virt"}, 8000, 3, supportModule},
         }) {
        sup2.add(spec);
    }
    sup2.start();
    CHECK(sup2.waitFor("support", 15000));
    auto sec2 = sup2.result("security");
    CHECK(sec2["root"] == "granted");
    CHECK(sec2["root_manager"] == "magisk");
    CHECK(sec2["selinux"] == "enforcing");
    auto virt2 = sup2.result("virt");
    if (access("/dev/kvm", F_OK) != 0 && access("/dev/gunyah", F_OK) != 0 && access("/dev/gzvm", F_OK) != 0) {
        CHECK(virt2["hv_node"] == "false");
        CHECK(virt2["avf"] == "partial" || virt2["avf"] == "none");  // ВМ запускать нечем
        CHECK(virt2["hypervisor_verified"] == "false");
    }
    sup2.stop();

    // SuperSU: root есть, но запрещён
    writeSu("#!/bin/sh\n"
            "if [ \"$1\" = \"-v\" ]; then echo '2.82:SUPERSU'; exit 0; fi\n"
            "/bin/sh -c \"$2\"\n");
    Supervisor banned(fast());
    banned.add({"security", false, false, {}, 8000, 3, securityModule});
    banned.start();
    CHECK(banned.waitFor("security", 10000));
    auto sec3 = banned.result("security");
    CHECK(sec3["root"] == "unsupported");
    CHECK(sec3["su"].empty());
    banned.stop();
    setenv("PATH", saved.c_str(), 1);
}

// ---------------------------------------------------------------- AVF и повторный запуск
static void testAvfAndRerun() {
    CHECK(parseVmInfo("Both protected and non-protected VMs are supported.\nHypervisor version: x").protectedVm);
    VmInfo np = parseVmInfo("Only non-protected VMs are supported.");
    CHECK(np.known && np.nonProtected && !np.protectedVm);
    VmInfo pr = parseVmInfo("Only protected VMs are supported.");
    CHECK(pr.known && !pr.nonProtected && pr.protectedVm);
    CHECK(!parseVmInfo("VMs are not supported.").known);  // произвольный текст ошибки — не ответ AVF
    CHECK(!parseVmInfo("vm: not found").nonProtected);
    CHECK(!parseVmInfo("").known);
    VmInfo nei = parseVmInfo("Neither protected nor non-protected VMs are supported.");
    CHECK(nei.known && !nei.nonProtected && !nei.protectedVm);
    // computeAvf: full только при подтверждении, заявленное — unverified, none — только после проверки
    AvfEvidence e;
    CHECK(computeAvf(e) == "unknown");  // ничего не знаем — не «отсутствует»
    e.feature = Tri::Yes;
    CHECK(computeAvf(e) == "unverified");  // каркас есть, ВМ не подтверждены
    e.claimed = true;
    CHECK(computeAvf(e) == "unverified");  // свойства заявляют — всё равно не подтверждено
    e.vm = Tri::Yes;  // защищённые ВМ для «полной» поддержки не нужны
    CHECK(computeAvf(e) == "full");
    AvfEvidence apexOnly;
    apexOnly.apex = Tri::Yes;
    apexOnly.vm = Tri::Yes;
    CHECK(computeAvf(apexOnly) == "full");
    AvfEvidence onlyVm;
    onlyVm.vm = Tri::Yes;
    CHECK(computeAvf(onlyVm) == "partial");  // ВМ работают, а каркас AVF не подтверждён
    AvfEvidence claimOnly;
    claimOnly.claimed = true;
    CHECK(computeAvf(claimOnly) == "unverified");
    AvfEvidence absent;
    absent.feature = Tri::No;
    absent.apex = Tri::No;
    CHECK(computeAvf(absent) == "none");  // проверено: каркаса нет
    AvfEvidence denied;
    denied.feature = Tri::No;
    denied.apex = Tri::Unknown;  // /apex мог быть недоступен — «нет» не утверждаем
    CHECK(computeAvf(denied) == "unknown");
    AvfEvidence noVm;
    noVm.feature = Tri::Yes;
    noVm.vm = Tri::No;
    CHECK(computeAvf(noVm) == "partial");  // каркас есть, ВМ запускать нельзя
    AvfEvidence noVmNoFw;
    noVmNoFw.vm = Tri::No;
    CHECK(computeAvf(noVmNoFw) == "none");

    // dirState: нет файла = No, есть = Yes
    CHECK(dirState("/tmp") == Tri::Yes);
    CHECK(dirState("/definitely/not/here") == Tri::No);

    // rerun: разовая задача и зависимая от неё перезапускаются, результат обновляется
    Supervisor sup(fast());
    std::atomic<int> runs{0};
    std::atomic<int> depRuns{0};
    ModuleSpec a;
    a.name = "a";
    a.run = [&](ModuleContext& ctx) {
        ctx.set("n", std::to_string(++runs));
        return true;
    };
    ModuleSpec b;
    b.name = "b";
    b.deps = {"a"};
    b.run = [&](ModuleContext& ctx) {
        ctx.set("seen", ctx.dep("a")["n"]);
        depRuns++;
        return true;
    };
    sup.add(a);
    sup.add(b);
    CHECK(!sup.rerun("a"));  // до start()
    sup.start();
    CHECK(sup.waitFor("b", 5000));
    CHECK(sup.result("b")["seen"] == "1");
    CHECK(sup.rerun("a"));
    for (int i = 0; i < 100 && depRuns.load() < 2; i++) usleep(50 * 1000);
    CHECK(runs.load() == 2);
    CHECK(depRuns.load() == 2);
    CHECK(sup.result("a")["n"] == "2");
    CHECK(sup.result("b")["seen"] == "2");
    CHECK(!sup.rerun("нет такого"));
    sup.stop();
}

// ---------------------------------------------------------------- Пути и имена архивов
static void testPathsAndNames() {
    Paths p = Paths::forDataDir("/data/data/x");
    CHECK(p.settingsFile == "/data/data/x/settings.json");
    CHECK(p.updaterDir == "/data/data/x/updater");
    CHECK(p.containersDir == "/data/data/x/containers");
    CHECK(p.machinesDir == "/data/data/x/machines");
    CHECK(p.savedLogsDir == "/sdcard/AVM/logs");
    CHECK(p.crashReportsDir == "/sdcard/AVM/crash-reports");
    Paths q = Paths::forDataDir("/d", "/ext");
    CHECK(q.savedLogsDir == "/ext/logs" && q.crashReportsDir == "/ext/crash-reports");

    std::string dir = tmpDir();
    time_t t = 1800000000;
    tm lt;
    localtime_r(&t, &lt);
    char stamp[32];
    strftime(stamp, sizeof stamp, "%Y-%m-%d-%H-%M", &lt);
    const std::string base = std::string("logs-") + stamp;

    CHECK(uniqueArchiveName(dir, "logs", t) == base + ".tar.gz");
    std::string p1 = saveArchive(dir + "/logs", "logs", t, "one");
    CHECK(p1 == dir + "/logs/" + base + ".tar.gz");
    std::string p2 = saveArchive(dir + "/logs", "logs", t, "two");
    CHECK(p2 == dir + "/logs/" + base + "-2.tar.gz");
    std::string p3 = saveArchive(dir + "/logs", "logs", t + 5, "three");  // та же минута (если секунды не перешли границу)
    CHECK(!p3.empty() && p3 != p1 && p3 != p2);
    std::string content;
    CHECK(readFile(p1, &content) && content == "one");
    CHECK(readFile(p2, &content) && content == "two");
    // другой префикс не пересекается с logs-
    CHECK(uniqueArchiveName(dir + "/logs", "crash", t) == std::string("crash-") + stamp + ".tar.gz");
    // каталог нельзя создать (родитель — обычный файл): пустой путь, а не падение
    writeFileAtomic(dir + "/plain", "x");
    CHECK(saveArchive(dir + "/plain/sub", "logs", t, "x").empty());

    // параллельные сохранения в одну минуту не затирают друг друга
    std::vector<std::thread> th;
    std::vector<std::string> out(8);
    for (int i = 0; i < 8; i++) th.emplace_back([&, i] { out[i] = saveArchive(dir + "/par", "crash", t, std::to_string(i)); });
    for (auto& x : th) x.join();
    std::set<std::string> uniq(out.begin(), out.end());
    CHECK(uniq.size() == 8 && uniq.count("") == 0);
    for (int i = 0; i < 8; i++) {
        std::string c;
        CHECK(readFile(out[i], &c) && c == std::to_string(i));
    }
}

// ---------------------------------------------------------------- Core: краш-отчёт, сигналы, выход
static std::vector<std::string> crashFiles(const std::string& ext) {
    std::vector<std::string> r;
    for (const auto& n : listDir(ext + "/crash-reports")) {
        if (n.rfind("crash-", 0) == 0 && n.size() > 7 && n.substr(n.size() - 7) == ".tar.gz") r.push_back(n);
    }
    std::sort(r.begin(), r.end());
    return r;
}

// Сколько архивов в crash-reports содержат указанный файл: modules.log — настоящие краш-отчёты,
// bug-report.txt — отчёты о сбоях запуска (их в тесте может добавить сама проверка запуска, поэтому считаем по содержимому)
static size_t countWith(const std::string& ext, const std::string& entry) {
    size_t n = 0;
    for (const auto& f : crashFiles(ext)) {
        if (sh("tar -tzf " + ext + "/crash-reports/" + f + " 2>/dev/null").find(entry) != std::string::npos) n++;
    }
    return n;
}

// crash-гггг-мм-дд-чч-мм.tar.gz или crash-гггг-мм-дд-чч-мм-N.tar.gz
static bool validCrashName(const std::string& n) {
    const std::string pat = "crash-dddd-dd-dd-dd-dd";
    if (n.size() < pat.size() + 7 || n.substr(n.size() - 7) != ".tar.gz") return false;
    for (size_t i = 0; i < pat.size(); i++) {
        if (pat[i] == 'd' ? !isdigit(static_cast<unsigned char>(n[i])) : n[i] != pat[i]) return false;
    }
    std::string rest = n.substr(pat.size(), n.size() - pat.size() - 7);
    if (rest.empty()) return true;
    if (rest.size() < 2 || rest[0] != '-') return false;
    for (size_t i = 1; i < rest.size(); i++) {
        if (!isdigit(static_cast<unsigned char>(rest[i]))) return false;
    }
    return true;
}

static void testCore() {
    std::string dir = tmpDir();
    std::string ext = tmpDir() + "/AVM";  // вместо /sdcard/AVM
    Core& core = Core::get();
    CHECK(core.init(dir, ext));
    CHECK(pathExists(dir + "/logs/latest.log"));
    CHECK(pathExists(dir + "/logs/modules.log"));
    CHECK(isDirectory(dir + "/updater"));
    CHECK(isDirectory(dir + "/containers"));
    CHECK(isDirectory(dir + "/machines"));
    CHECK(!pathExists(dir + "/crash-logs"));  // прежнего каталога краш-логов в данных приложения больше нет
    CHECK(isDirectory(ext + "/logs"));
    CHECK(isDirectory(ext + "/crash-reports"));

    core.start();
    CHECK(core.supervisor().waitFor("settings", 3000));
    CHECK(core.supervisor().waitFor("storage", 3000));
    CHECK(core.settings().setString("theme", "DARK"));
    // фоновая служба записывает настройки сама
    CHECK(waitUntil([&] {
        std::string t;
        return readFile(dir + "/settings.json", &t) && t.find("\"DARK\"") != std::string::npos;
    }, 3000));

    // уровень логов Error, но краш-отчёт всё равно содержит Debug модулей
    CHECK(core.settings().setString("log_level", "ERROR"));
    CHECK(Logger::get().setting() == LogSetting::Error);
    MLOGD("testmod", "секретная-debug-строка");
    makeDirs(dir + "/machines/vm1");
    writeFileAtomic(dir + "/machines/vm1/settings.json", "{\"name\":\"vm1\"}");
    makeDirs(dir + "/containers/c1");
    writeFileAtomic(dir + "/containers/c1/settings.json", "{\"name\":\"c1\"}");

    std::string exitedWith;
    core.setExitHandler([&](const std::string& a) { exitedWith = a; });
    std::string a1 = core.crash("тестовый сбой", true);
    CHECK(!a1.empty());
    CHECK(exitedWith == a1);
    CHECK(a1.find(ext + "/crash-reports/crash-") == 0);
    CHECK(a1.size() > 7 && a1.substr(a1.size() - 7) == ".tar.gz");
    CHECK(validCrashName(a1.substr(a1.rfind('/') + 1)));
    std::string list = sh("tar -tzf " + a1);
    CHECK(list.find("latest.log") != std::string::npos);
    CHECK(list.find("modules.log") != std::string::npos);
    CHECK(list.find("settings.json") != std::string::npos);
    CHECK(list.find("machines/vm1/settings.json") != std::string::npos);
    CHECK(list.find("containers/c1/settings.json") != std::string::npos);
    CHECK(list.find("machine-settings.json") == std::string::npos);
    CHECK(sh("tar -xzOf " + a1 + " modules.log").find("секретная-debug-строка") != std::string::npos);
    CHECK(sh("tar -xzOf " + a1 + " latest.log").find("тестовый сбой") != std::string::npos);
    CHECK(sh("tar -xzOf " + a1 + " settings.json").find("DARK") != std::string::npos);
    // в обычном modules.log (уровень Error) этой строки нет
    std::string modLog;
    readFile(dir + "/logs/modules.log", &modLog);
    CHECK(modLog.find("секретная-debug-строка") == std::string::npos);

    // второй отчёт не затирает первый: либо та же минута и суффикс -N, либо новая минута
    std::string a2 = core.crash("второй", false);
    CHECK(!a2.empty() && a2 != a1);
    CHECK(validCrashName(a2.substr(a2.rfind('/') + 1)));
    CHECK(countWith(ext, "modules.log") == 2);

    // отчёт о сбое запуска — тоже архив в crash-reports, внутри bug-report.txt
    std::string br = session::writeBugReport("тестовый сбой этапа");
    CHECK(br.find(ext + "/crash-reports/crash-") == 0);
    CHECK(br.size() > 7 && br.substr(br.size() - 7) == ".tar.gz");
    CHECK(sh("tar -xzOf " + br + " bug-report.txt").find("тестовый сбой этапа") != std::string::npos);
    CHECK(validCrashName(br.substr(br.rfind('/') + 1)));
    CHECK(countWith(ext, "bug-report.txt") >= 1);
    CHECK(countWith(ext, "modules.log") == 2);
    CHECK(listDir(ext).size() == 2);  // только logs/ и crash-reports/: никаких .log рядом

    // настоящий сигнал в дочернем процессе
    pid_t pid = fork();
    if (pid == 0) {
        MLOGD("child", "последняя-строка-перед-падением");
        abort();
    }
    int status = 0;
    waitpid(pid, &status, 0);
    CHECK(WIFSIGNALED(status) && WTERMSIG(status) == SIGABRT);
    CHECK(pathExists(dir + "/crash-pending/reason.txt"));
    std::string latest;
    readFile(dir + "/logs/latest.log", &latest);
    CHECK(latest.find("FATAL: native signal 6 (SIGABRT)") != std::string::npos);

    // следующий запуск подбирает дамп и переносит его в /sdcard/AVM/crash-reports
    core.resetForTest();
    CHECK(core.init(dir, ext));
    CHECK(!pathExists(dir + "/crash-pending/reason.txt"));
    CHECK(!pathExists(dir + "/crash-pending/modules.log"));
    CHECK(countWith(ext, "modules.log") == 3);
    std::string a3;
    for (const auto& n : crashFiles(ext)) {
        std::string f = ext + "/crash-reports/" + n;
        if (sh("tar -xzOf " + f + " modules.log 2>/dev/null").find("последняя-строка-перед-падением") != std::string::npos) a3 = f;
    }
    CHECK(!a3.empty());
    if (!a3.empty()) CHECK(sh("tar -xzOf " + a3 + " latest.log").find("SIGABRT") != std::string::npos);
    core.resetForTest();
}

// Нет доступа к /sdcard/AVM (разрешение не выдано): аварийный дамп не теряется, а ждёт в crash-pending/
static void testCrashWithoutStorage() {
    std::string dir = tmpDir();
    std::string good = tmpDir() + "/AVM";
    writeFileAtomic(dir + "/blocker", "x");
    std::string bad = dir + "/blocker/AVM";  // родитель — файл: создать каталог нельзя
    Core& core = Core::get();
    CHECK(core.init(dir, bad));  // приложение стартует, внешних каталогов просто нет
    CHECK(!pathExists(bad));
    pid_t pid = fork();
    if (pid == 0) {
        MLOGD("child", "строка-до-падения-без-sdcard");
        abort();
    }
    int status = 0;
    waitpid(pid, &status, 0);
    CHECK(WIFSIGNALED(status));
    CHECK(pathExists(dir + "/crash-pending/reason.txt"));

    // запуск без доступа: перенести некуда, дамп остаётся, latest.log прошлого запуска сохранён рядом
    core.resetForTest();
    CHECK(core.init(dir, bad));
    CHECK(pathExists(dir + "/crash-pending/reason.txt"));
    CHECK(pathExists(dir + "/crash-pending/modules.log"));
    std::string kept;
    CHECK(readFile(dir + "/crash-pending/latest.log", &kept));
    CHECK(kept.find("SIGABRT") != std::string::npos);
    CHECK(core.crash("при отсутствии доступа", false).empty());  // отчёт не записан, но и не падаем

    // ещё один запуск без доступа: сохранённый latest.log не затирается свежим
    core.resetForTest();
    CHECK(core.init(dir, bad));
    CHECK(readFile(dir + "/crash-pending/latest.log", &kept) && kept.find("SIGABRT") != std::string::npos);

    // доступ выдан: дамп переезжает в crash-reports вместе с latest.log того запуска
    core.resetForTest();
    CHECK(core.init(dir, good));
    CHECK(!pathExists(dir + "/crash-pending/reason.txt"));
    CHECK(!pathExists(dir + "/crash-pending/latest.log"));
    CHECK(countWith(good, "modules.log") == 1);
    for (const auto& n : crashFiles(good)) {
        std::string f = good + "/crash-reports/" + n;
        if (sh("tar -tzf " + f).find("modules.log") == std::string::npos) continue;
        CHECK(sh("tar -xzOf " + f + " modules.log").find("строка-до-падения-без-sdcard") != std::string::npos);
        CHECK(sh("tar -xzOf " + f + " latest.log").find("SIGABRT") != std::string::npos);
    }
    core.resetForTest();
}

static void testRunWithTimeout() {
    CHECK(runWithTimeout(500, [] {}));
    int64_t t0 = steadyMs();
    CHECK(!runWithTimeout(200, [] { std::this_thread::sleep_for(std::chrono::seconds(2)); }));
    CHECK(steadyMs() - t0 < 1500);
}

// ---------------------------------------------------------------- Хранилище журналов
static void writeExec(const std::string& path, const std::string& body) {
    FILE* f = fopen(path.c_str(), "w");
    if (!f) return;
    fputs(body.c_str(), f);
    fclose(f);
    chmod(path.c_str(), 0755);
}

static size_t fileSize(const std::string& path) {
    struct stat st;
    return stat(path.c_str(), &st) == 0 ? static_cast<size_t>(st.st_size) : static_cast<size_t>(-1);
}

static void testLogStorage() {
    const size_t savedSegment = logstore::segmentBytes();
    logstore::setSegmentBytes(1);  // зажимается в допустимые рамки
    CHECK(logstore::segmentBytes() == logstore::kMinSegment);
    logstore::setSegmentBytes(static_cast<size_t>(1) << 40);
    CHECK(logstore::segmentBytes() == logstore::kMaxSegment);
    logstore::setSegmentBytes(256 * 1024);

    // Два сегмента: текущий и предыдущий, строки целые, история не короче сегмента, запись не обрывается
    const std::string dir = tmpDir();
    const std::string path = dir + "/x.log";
    {
        RotatingFile f;
        CHECK(f.open(path));
        const std::string pad(1000, 'a');
        for (int i = 0; i < 1000; i++) f.append("n" + std::to_string(i) + " " + pad + "\n");
    }
    std::string cur, prev;
    CHECK(readFile(path, &cur) && readFile(path + ".1", &prev));
    CHECK(cur.size() > 0 && cur.size() <= 256 * 1024);
    CHECK(prev.size() > 0 && prev.size() <= 256 * 1024);
    CHECK(cur.size() + prev.size() >= 256 * 1024);                // история не короче одного сегмента
    CHECK(cur.find("n999 ") != std::string::npos);                // новейшее на месте
    CHECK(prev.find("n0 ") == std::string::npos && cur.find("n0 ") == std::string::npos);  // старейшее ушло
    CHECK(cur.back() == '\n' && prev.back() == '\n' && cur[0] == 'n' && prev[0] == 'n');  // строки не разорваны
    CHECK(!pathExists(path + ".2") && !pathExists(path + ".old"));

    // Повторное открытие внутри запуска дописывает в конец, а не стирает
    {
        RotatingFile f;
        CHECK(f.open(path));
        f.append("after-reopen\n");
    }
    readFile(path, &cur);
    CHECK(cur.find("n999 ") != std::string::npos && cur.find("after-reopen") != std::string::npos);

    // Новый запуск: текущий файл содержит только его, прошлый запуск лежит в .prev, хвост прошлого (.1) убран
    logstore::startNewRun(path);
    CHECK(!pathExists(path) && !pathExists(path + ".1"));
    readFile(path + ".prev", &prev);
    CHECK(prev.find("after-reopen") != std::string::npos);
    logstore::startNewRun(path);   // пустого текущего нет: .prev остаётся как был
    readFile(path + ".prev", &prev);
    CHECK(prev.find("after-reopen") != std::string::npos);

    // Логгер: latest/modules — только текущий запуск, прошлый в .prev
    Logger& L = Logger::get();
    CHECK(L.open(dir + "/a.log", dir + "/m.log", LogSetting::Info));
    ALOGI("t", "run-one");
    L.close();
    CHECK(L.open(dir + "/a.log", dir + "/m.log", LogSetting::Info));
    ALOGI("t", "run-two");
    L.close();
    std::string app, appPrev;
    readFile(dir + "/a.log", &app);
    readFile(dir + "/a.log.prev", &appPrev);
    CHECK(app.find("run-two") != std::string::npos && app.find("run-one") == std::string::npos);
    CHECK(appPrev.find("run-one") != std::string::npos && appPrev.find("run-two") == std::string::npos);
    CHECK(app.compare(0, 16, "-- session start") == 0);

    // Хвост файла: последние байты, без разорванной первой строки
    {
        std::string big;
        for (int i = 0; i < 1000; i++) big += "line" + std::to_string(i) + "\n";
        CHECK(writeFileAtomic(dir + "/tail.txt", big));
        std::string tail;
        CHECK(readFileTail(dir + "/tail.txt", &tail, 100));
        CHECK(tail.size() <= 100 && tail.size() > 50);
        CHECK(tail.compare(0, 4, "line") == 0 && tail.size() >= 8 && tail.substr(tail.size() - 8) == "line999\n");
        CHECK(readFileTail(dir + "/tail.txt", &tail, 1u << 20) && tail == big);
        CHECK(!readFileTail(dir + "/missing", &tail, 10));
    }

    // Размера журнала в настройках больше нет: лимит сегмента зафиксирован в коде (16 МБ), ключ не принимается
    {
        Settings s;
        s.load(dir + "/s.json");
        CHECK(!s.setString("log_size_mb", "8"));
        CHECK(logstore::kDefaultSegment == 16u * 1024 * 1024);
    }

    // Записи logcat: подставной logcat льёт данные без остановки
    const std::string bin = dir + "/bin";
    makeDirs(bin);
    writeExec(bin + "/logcat",
              "#!/bin/sh\ni=0\nwhile :; do echo \"line-$i ................................................\"; i=$((i+1)); done\n");
    const char* oldPath = getenv("PATH");
    const std::string savedPathStr = oldPath ? oldPath : "";
    setenv("PATH", (bin + ":" + savedPathStr).c_str(), 1);
    session::init(Paths::forDataDir(dir + "/data"));
    CHECK(session::startRecorder("t", ""));
    const std::string rec = dir + "/data/tmp/t-logcat.log";
    // Ждём не фиксированное время, а смены сегментов: под санитайзерами всё медленнее
    waitUntil([&] { return fileSize(rec + ".1") != static_cast<size_t>(-1) && fileSize(rec + ".1") > 0; }, 20000);
    CHECK(fileSize(rec) > 0 && fileSize(rec) <= 256 * 1024);
    CHECK(fileSize(rec + ".1") > 0 && fileSize(rec + ".1") <= 256 * 1024);   // сегменты сменились, запись жива
    CHECK(session::recordersStatus().find("t: running") != std::string::npos);
    std::string recText;
    readFile(rec, &recText);
    CHECK(recText.find("line-") != std::string::npos && recText.back() == '\n');
    session::stopRecorders();
    std::this_thread::sleep_for(std::chrono::milliseconds(300));
    CHECK(session::recordersStatus().find("t: stopped") != std::string::npos);
    CHECK(sh("pgrep -x logcat; true").empty());   // процесс убран

    // Быстро упавшая запись (нет logcat, отказ) не перезапускается: иначе повторялось бы окно запроса root
    writeExec(bin + "/logcat", "#!/bin/sh\nexit 3\n");
    CHECK(session::startRecorder("f", ""));
    std::this_thread::sleep_for(std::chrono::milliseconds(2500));
    const std::string st = session::recordersStatus();
    CHECK(st.find("f: stopped") != std::string::npos && st.find("not restarted") != std::string::npos);
    CHECK(st.find("f: stopped (no root: only this app's own lines are visible), restarts") == std::string::npos);

    setenv("PATH", savedPathStr.c_str(), 1);
    logstore::setSegmentBytes(savedSegment);
}

// ---------------------------------------------------------------- Данные и кэш
static void setAge(const std::string& path, int days) {
    const time_t when = time(nullptr) - static_cast<time_t>(days) * 24 * 3600;
    struct timeval tv[2] = {{when, 0}, {when, 0}};
    utimes(path.c_str(), tv);
}

static void testResetAndClear() {
    // Заводские настройки: всё, кроме setup_done; слушатель получает каждый изменённый ключ
    {
        Settings s;
        const std::string dir = tmpDir();
        s.load(dir + "/s.json");
        std::vector<std::string> notified;
        s.setChangeListener([&](const std::string& k) { notified.push_back(k); });
        s.setBool("setup_done", true);
        s.setString("theme", "DARK");
        s.setString("autodelete_days", "7");
        s.setBool("blur", true);
        s.setString("update_remind_days", "14");
        notified.clear();
        CHECK(s.resetToFactory({"setup_done"}) == 4);   // keep работает: этот ключ можно оставить
        CHECK(s.getString("theme") == "SYSTEM" && s.getString("autodelete_days") == "30");
        CHECK(!s.getBool("blur") && s.getString("update_remind_days") == "3");
        CHECK(s.getBool("setup_done"));
        CHECK(notified.size() == 4);
        CHECK(s.resetToFactory({"setup_done"}) == 0);   // уже заводские: ничего не меняется
        CHECK(s.flushNow());
        Settings back;
        back.load(dir + "/s.json");
        CHECK(back.getString("theme") == "SYSTEM" && back.getBool("setup_done") && !back.getBool("blur"));
    }

    Core& core = Core::get();
    core.resetForTest();
    const std::string dir = tmpDir();
    const std::string ext = tmpDir() + "/AVM";   // вместо /sdcard/AVM
    CHECK(core.init(dir, ext));
    ALOGI("t", "before-clear");
    MLOGD("t", "ring-before");
    makeDirs(ext + "/crash-reports");
    makeDirs(ext + "/logs");
    writeFileAtomic(ext + "/crash-reports/crash-2026-01-01-10-00.tar.gz", std::string(1000, 'x'));
    writeFileAtomic(ext + "/logs/logs-2026-01-01-10-00.tar.gz", std::string(300, 'l'));
    writeFileAtomic(dir + "/evidence/vm-info-1.txt", "e");
    writeFileAtomic(dir + "/crash-pending/reason.txt", "r");
    writeFileAtomic(dir + "/tmp/foo.txt", std::string(500, 't'));
    writeFileAtomic(dir + "/logs/latest.log.prev", "old run\n");
    makeDirs(dir + "/containers/c1");
    writeFileAtomic(dir + "/containers/c1/settings.json", "{}");
    makeDirs(dir + "/updater");
    writeFileAtomic(dir + "/updater/latest_apk.apk", "apk");
    writeFileAtomic(dir + "/updater/meta-data.json", "{}");
    CHECK(core.settings().setString("theme", "DARK"));

    const int64_t freed = core.clearCache();
    CHECK(freed >= 1000 + 300 + 500 + 8);
    // краш-отчёты и сохранённые логи на /sdcard/AVM стираются все, без остатков
    CHECK(!pathExists(ext + "/crash-reports/crash-2026-01-01-10-00.tar.gz") && !pathExists(ext + "/logs/logs-2026-01-01-10-00.tar.gz"));
    CHECK(!pathExists(dir + "/evidence/vm-info-1.txt"));
    CHECK(!pathExists(dir + "/crash-pending/reason.txt") && !pathExists(dir + "/tmp/foo.txt"));
    CHECK(!pathExists(dir + "/logs/latest.log.prev"));
    std::string latest;
    readFile(dir + "/logs/latest.log", &latest);
    CHECK(latest.find("before-clear") == std::string::npos && latest.find("cleared by the user") != std::string::npos);
    CHECK(Logger::get().modulesRingText().find("ring-before") == std::string::npos);
    ALOGI("t", "after-clear");                       // запись продолжается в тот же файл
    readFile(dir + "/logs/latest.log", &latest);
    CHECK(latest.find("after-clear") != std::string::npos);
    core.flush();
    // containers/, machines/ и updater/ очистка кэша не задевает
    CHECK(pathExists(dir + "/containers/c1/settings.json") && pathExists(dir + "/settings.json"));
    CHECK(pathExists(dir + "/updater/latest_apk.apk") && pathExists(dir + "/updater/meta-data.json"));
    CHECK(core.settings().getString("theme") == "DARK");   // очистка кэша настройки не трогает

    CHECK(core.settings().setBool("setup_done", true));
    CHECK(core.settings().setString("autodelete_days", "7"));
    // Скачанное обновление сбросом не затрагивается
    CHECK(logstore::segmentBytes() == 16u * 1024 * 1024);   // лимит сегмента зафиксирован в коде
    CHECK(core.resetSettings() >= 3);
    CHECK(core.settings().getString("theme") == "SYSTEM" && !core.settings().getBool("setup_done"));   // setup_done тоже сброшен
    CHECK(pathExists(dir + "/updater/latest_apk.apk") && pathExists(dir + "/updater/meta-data.json"));
    CHECK(core.settings().getString("autodelete_days") == "30");
    CHECK(logstore::segmentBytes() == 16u * 1024 * 1024);   // сброс настроек лимит журнала не меняет
    std::string saved;
    readFile(dir + "/settings.json", &saved);
    CHECK(saved.find("\"DARK\"") == std::string::npos);

    core.resetForTest();
}

// ---------------------------------------------------------------- Автоудаление по настройке
static size_t countPrefix(const std::string& dir, const std::string& prefix) {
    size_t n = 0;
    for (const auto& f : listDir(dir)) if (f.rfind(prefix, 0) == 0) n++;
    return n;
}

static void testAutoDelete() {
    // Настройка: по умолчанию 30 дней, допустимы 0 (по сроку не удалять), 1, 3, 7, 14, 30, 90
    {
        Settings s;
        s.load(tmpDir() + "/s.json");
        CHECK(s.getString("autodelete_days") == "30");
        for (const char* v : {"0", "1", "3", "7", "14", "30", "90"}) CHECK(s.setString("autodelete_days", v));
        CHECK(!s.setString("autodelete_days", "5") && !s.setString("autodelete_days", "-1") && !s.setString("autodelete_days", ""));
        CHECK(s.getString("autodelete_days") == "90");
        s.resetToFactory({});
        CHECK(s.getString("autodelete_days") == "30");
    }

    // pruneArchives: только свой префикс и только .tar.gz
    {
        const std::string d = tmpDir();
        const time_t now = time(nullptr);
        for (const char* n : {"crash-a.tar.gz", "crash-b.tar.gz", "logs-a.tar.gz", "crash-c.txt", "notes.tar.gz"})
            writeFileAtomic(d + "/" + n, "x");
        setAge(d + "/crash-a.tar.gz", 40);
        setAge(d + "/crash-c.txt", 400);
        setAge(d + "/notes.tar.gz", 400);
        setAge(d + "/logs-a.tar.gz", 400);
        CHECK(pruneArchives(d, "crash", 30, 0, now) == 1);
        CHECK(!pathExists(d + "/crash-a.tar.gz") && pathExists(d + "/crash-b.tar.gz"));
        CHECK(pathExists(d + "/logs-a.tar.gz") && pathExists(d + "/crash-c.txt") && pathExists(d + "/notes.tar.gz"));
        CHECK(pruneArchives(d, "crash", 0, 0, now) == 0);   // 0 дней и без лимита: ничего
        CHECK(pruneArchives(d, "crash", 30, 0, now) == 0);
    }

    const std::string dir = tmpDir();
    const std::string ext = tmpDir() + "/AVM";
    const std::string cr = ext + "/crash-reports";
    const std::string lg = ext + "/logs";
    Core& core = Core::get();
    core.setExitHandler([](const std::string&) {});
    CHECK(core.init(dir, ext));
    CHECK(core.takeAutoDeleted() == 0);

    auto put = [&](const std::string& path, int ageDays) {
        writeFileAtomic(path, "x");
        setAge(path, ageDays);
    };
    auto restart = [&](const char* days) {
        CHECK(core.settings().setString("autodelete_days", days));
        core.flush();
        core.resetForTest();
        CHECK(core.init(dir, ext));
    };

    put(cr + "/crash-2025-01-01-10-00.tar.gz", 40);
    put(cr + "/crash-2026-01-01-10-00.tar.gz", 29);
    put(lg + "/logs-2025-01-01-10-00.tar.gz", 40);
    put(lg + "/logs-2026-01-01-10-00.tar.gz", 29);
    put(lg + "/notes.txt", 400);

    // Падение само ничего не удаляет: чистка только при запуске, чтобы о ней можно было сообщить
    CHECK(!core.crash("no prune on crash", false).empty());
    CHECK(pathExists(cr + "/crash-2025-01-01-10-00.tar.gz"));

    // 30 дней (по умолчанию): старые краш-отчёт и лог удалены, свежие и чужие файлы остались
    restart("30");
    CHECK(!pathExists(cr + "/crash-2025-01-01-10-00.tar.gz") && !pathExists(lg + "/logs-2025-01-01-10-00.tar.gz"));
    CHECK(pathExists(cr + "/crash-2026-01-01-10-00.tar.gz") && pathExists(lg + "/logs-2026-01-01-10-00.tar.gz"));
    CHECK(pathExists(lg + "/notes.txt"));
    CHECK(core.takeAutoDeleted() == 2);
    CHECK(core.takeAutoDeleted() == 0);   // сообщение показывается один раз

    // Ничего просроченного: сообщать не о чем
    restart("30");
    CHECK(core.takeAutoDeleted() == 0);

    // 7 дней: удаляются и 29-дневные
    restart("7");
    CHECK(!pathExists(cr + "/crash-2026-01-01-10-00.tar.gz") && !pathExists(lg + "/logs-2026-01-01-10-00.tar.gz"));
    CHECK(core.takeAutoDeleted() == 2);

    // 0: по сроку не удаляем, но потолок краш-отчётов на падения в цикле остаётся, логи потолком не ограничены
    for (int i = 0; i < 120; i++) {
        put(cr + "/crash-2020-01-01-10-" + std::to_string(100 + i) + ".tar.gz", 1000);
        put(lg + "/logs-2020-01-01-10-" + std::to_string(100 + i) + ".tar.gz", 1000);
    }
    restart("0");
    CHECK(countPrefix(lg, "logs-") == 120);
    const size_t crashLeft = countPrefix(cr, "crash-");
    CHECK(crashLeft <= Core::kMaxCrashReports);
    CHECK(core.takeAutoDeleted() > 0);
    core.resetForTest();
}

int main() {
    testJson();
    testArchive();
    testPathsAndNames();
    testSettings();
    testLogger();
    testLogStorage();
    testExec();
    testRunWithTimeout();
    testSupervisor();
    testModules();
    testAvfAndRerun();
    testCore();
    testCrashWithoutStorage();
    testResetAndClear();
    testAutoDelete();
    printf("%d проверок, провалено: %d\n", gChecks, gFail);
    return gFail == 0 ? 0 : 1;
}
