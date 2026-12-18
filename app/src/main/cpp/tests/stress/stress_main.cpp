// Стресс-тесты ядра на компьютере (отказоустойчивость, стойкость, утечки).
// cmake -S . -B build -DAVM_BUILD_TESTS=ON && cmake --build build && ./build/avm_stress [быстрый|полный]
#include <dirent.h>
#include <signal.h>
#include <sys/resource.h>
#include <sys/stat.h>
#include <sys/wait.h>
#include <unistd.h>

#include <atomic>
#include <chrono>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <random>
#include <string>
#include <thread>
#include <vector>

#include "../../core/archive.h"
#include "../../core/exec.h"
#include "../../core/fs.h"
#include "../../core/json.h"
#include "../../core/log.h"
#include "../../core/logstore.h"
#include "../../core/session.h"
#include "../../core/settings.h"

using namespace avm;
using Clock = std::chrono::steady_clock;

static std::atomic<int> gFail{0};
static std::atomic<int> gChecks{0};
#define CHECK(c)                                                          \
    do {                                                                  \
        gChecks++;                                                        \
        if (!(c)) {                                                       \
            fprintf(stderr, "FAIL %s:%d: %s\n", __FILE__, __LINE__, #c);  \
            gFail++;                                                      \
        }                                                                 \
    } while (0)

static bool gFull = false;
static std::string tmpDir() {
    char t[] = "/tmp/avmstressXXXXXX";
    return mkdtemp(t);
}
static int openFds() {
    int n = 0;
    if (DIR* d = opendir("/proc/self/fd")) {
        while (readdir(d)) n++;
        closedir(d);
    }
    return n - 3;  // ., .. и сам дескриптор каталога
}
static long rssKb() {
    FILE* f = fopen("/proc/self/statm", "r");
    long a = 0, b = 0;
    if (f) { if (fscanf(f, "%ld %ld", &a, &b) != 2) b = 0; fclose(f); }
    return b * (sysconf(_SC_PAGESIZE) / 1024);
}
static size_t fileSizeOf(const std::string& p) {
    struct stat st;
    return stat(p.c_str(), &st) == 0 ? static_cast<size_t>(st.st_size) : 0;
}
static void removeDir(const std::string& d) { int rc = system(("rm -rf '" + d + "'").c_str()); (void)rc; }
static double secs(Clock::time_point t) { return std::chrono::duration<double>(Clock::now() - t).count(); }
static bool validSettingsFile(const std::string& path) {
    std::string text, err;
    Json j;
    return readFile(path, &text) && Json::parse(text, &j, &err) && j.isObject();
}

// Есть ли живой процесс с точно такой командной строкой (pgrep -f находит и собственную оболочку system())
static bool procWithArgs(const std::vector<std::string>& want) {
    std::string expect;
    for (const auto& w : want) { expect += w; expect.push_back('\0'); }
    bool found = false;
    if (DIR* d = opendir("/proc")) {
        while (dirent* e = readdir(d)) {
            if (e->d_name[0] < '0' || e->d_name[0] > '9') continue;
            std::string cmd;
            if (!readFile(std::string("/proc/") + e->d_name + "/cmdline", &cmd, 4096)) continue;
            if (cmd == expect) {
                // зомби не считаем: такой процесс уже мёртв и ждёт родителя
                std::string st;
                if (readFile(std::string("/proc/") + e->d_name + "/stat", &st, 4096) && st.find(") Z ") != std::string::npos) continue;
                found = true;
            }
        }
        closedir(d);
    }
    return found;
}
static int countTmp(const std::string& dir) {
    int n = 0;
    for (const auto& name : listDir(dir)) if (name.find(".tmp") != std::string::npos) n++;
    return n;
}
#define PHASE(name) auto phaseStart = Clock::now(); printf("[ %s ]\n", name); fflush(stdout)
#define DONE() printf("    %.1f c\n", secs(phaseStart))

// 1. Убиваем процесс SIGKILL в случайный момент записи настроек: файл всегда целый
static void testSettingsCrashKill() {
    PHASE("настройки: SIGKILL посреди записи");
    const std::string dir = tmpDir();
    const std::string path = dir + "/settings.json";
    { Settings s; s.load(path); s.flushNow(); }
    std::mt19937 rng(12345);
    const int rounds = gFull ? 600 : 200;
    int broken = 0;
    for (int i = 0; i < rounds; i++) {
        pid_t pid = fork();
        if (pid == 0) {
            Settings s;
            s.load(path);
            for (bool v = false;; v = !v) {
                s.setBool("blur", v);
                s.setString("glass_clarity", std::to_string(rng() % 11));
                s.flushNow();
            }
            _exit(0);
        }
        usleep(2000 + rng() % 40000);
        kill(pid, SIGKILL);
        waitpid(pid, nullptr, 0);
        if (!validSettingsFile(path)) { broken++; fprintf(stderr, "битый settings.json после раунда %d\n", i); }
        Settings s2;
        s2.load(path);   // загрузка после аварии не должна падать, значения валидны
        CHECK(s2.getString("glass_clarity").size() >= 1);
    }
    CHECK(broken == 0);
    CHECK(countTmp(dir) <= 1);   // максимум один недописанный .tmp за всё время
    removeDir(dir);
    DONE();
}

// 2. Поток настроек из многих потоков
static void testSettingsThreads() {
    PHASE("настройки: 8 потоков одновременно");
    const std::string dir = tmpDir();
    const std::string path = dir + "/settings.json";
    Settings s;
    s.load(path);
    std::atomic<bool> stop{false};
    std::atomic<int> notified{0};
    s.setChangeListener([&](const std::string&) { notified++; });
    std::vector<std::thread> ts;
    for (int t = 0; t < 8; t++) {
        ts.emplace_back([&, t] {
            std::mt19937 rng(t);
            while (!stop) {
                s.setBool("blur", rng() & 1);
                s.setString("theme", (rng() & 1) ? "DARK" : "LIGHT");
                s.setString("language", "RU");
                (void)s.getString("theme");
                (void)s.snapshotJson();
                s.flushNow();
            }
        });
    }
    std::this_thread::sleep_for(std::chrono::seconds(gFull ? 10 : 3));
    stop = true;
    for (auto& t : ts) t.join();
    s.flushNow();
    CHECK(validSettingsFile(path));
    Settings back;
    back.load(path);
    CHECK(back.getString("theme") == s.getString("theme"));
    CHECK(back.getBool("blur") == s.getBool("blur"));
    CHECK(countTmp(dir) == 0);
    removeDir(dir);
    DONE();
}

// 3. Гонка двух писателей в один путь (writeFileAtomic использует фиксированное имя path.tmp)
static void testAtomicWriteSameTarget() {
    PHASE("writeFileAtomic: писатели в один и тот же файл");
    const std::string dir = tmpDir();
    const std::string path = dir + "/target.bin";
    const size_t size = 256 * 1024;
    std::atomic<bool> stop{false};
    std::vector<std::thread> ts;
    for (int t = 0; t < 6; t++) {
        ts.emplace_back([&, t] {
            const std::string data(size, static_cast<char>('A' + t));
            while (!stop) writeFileAtomic(path, data);
        });
    }
    int mixed = 0, reads = 0;
    auto end = Clock::now() + std::chrono::seconds(gFull ? 8 : 3);
    while (Clock::now() < end) {
        std::string got;
        if (!readFile(path, &got)) continue;
        reads++;
        bool uniform = got.size() == size;
        for (size_t i = 1; uniform && i < got.size(); i++) uniform = got[i] == got[0];
        if (!uniform) mixed++;
    }
    stop = true;
    for (auto& t : ts) t.join();
    printf("    прочитано %d раз, смешанных/неполных: %d\n", reads, mixed);
    CHECK(reads > 0);
    CHECK(mixed == 0);
    removeDir(dir);
    DONE();
}

// 4. execute: шторм параллельных запусков, утечки дескрипторов и зомби
static void testExecStorm() {
    PHASE("exec: шторм параллельных запусков");
    const int fdBefore = openFds();
    std::atomic<int> bad{0};
    std::vector<std::thread> ts;
    const int perThread = gFull ? 120 : 40;
    for (int t = 0; t < 16; t++) {
        ts.emplace_back([&, t] {
            for (int i = 0; i < perThread; i++) {
                ExecOptions o;
                o.timeoutMs = 5000;
                ExecResult r = execute({"sh", "-c", "echo " + std::to_string(t * 1000 + i)}, o);
                if (!r.ok() || r.output != std::to_string(t * 1000 + i) + "\n") bad++;
            }
        });
    }
    for (auto& t : ts) t.join();
    CHECK(bad == 0);
    CHECK(waitpid(-1, nullptr, WNOHANG) == -1 && errno == ECHILD);   // ни зомби, ни забытых детей
    CHECK(openFds() <= fdBefore + 1);
    // несуществующие программы и отказ в доступе
    for (int i = 0; i < 200; i++) {
        CHECK(!execute({"/nonexistent/program" + std::to_string(i)}, {}).started);
    }
    CHECK(!execute({"/etc/passwd"}, {}).ok());
    CHECK(waitpid(-1, nullptr, WNOHANG) == -1 && errno == ECHILD);
    CHECK(openFds() <= fdBefore + 1);
    DONE();
}

// 5. Бесконечный вывод: память ограничена, процесс убивается по таймауту
static void testExecFlood() {
    PHASE("exec: бесконечный вывод и таймауты");
    const long rss0 = rssKb();
    ExecOptions o;
    o.timeoutMs = 1500;
    o.maxOutput = 64 * 1024;
    auto t0 = Clock::now();
    ExecResult r = execute({"yes", "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"}, o);
    CHECK(r.timedOut);
    CHECK(r.output.size() <= 64 * 1024);
    // Таймаут 1,5 с: запас большой, потому что на загруженном раннере CI под ASan завершение идёт заметно дольше.
    // Проверяется, что вывод не вешает процесс, а не точное время
    CHECK(secs(t0) < 10.0);
    CHECK(rssKb() - rss0 < 20 * 1024);
    // файл вместо памяти: вывод идёт на диск, не в RAM
    const std::string dir = tmpDir();
    ExecOptions f;
    f.timeoutMs = 1000;
    f.outFile = dir + "/out.txt";
    ExecResult rf = execute({"yes"}, f);
    CHECK(rf.timedOut);
    struct stat st{};
    CHECK(stat(f.outFile.c_str(), &st) == 0 && st.st_size > 0);
    printf("    файл вывода за 1 c: %.0f МБ\n", st.st_size / 1048576.0);
    removeDir(dir);
    // таймаут должен убить и внуков, иначе su оставит живой процесс
    ExecOptions g;
    g.timeoutMs = 500;
    ExecResult rg = execute({"sh", "-c", "sleep 30737 & sleep 30737 & wait"}, g);
    CHECK(rg.timedOut);
    usleep(200 * 1000);
    CHECK(!procWithArgs({"sleep", "30737"}));
    CHECK(waitpid(-1, nullptr, WNOHANG) == -1 && errno == ECHILD);
    DONE();
}

// 6. Процесс завершился нормально, но оставил фоновых потомков
static void testExecOrphans() {
    PHASE("exec: потомки после нормального выхода");
    ExecResult r = execute({"sh", "-c", "sleep 30738 & echo done"}, {});
    CHECK(r.ok());
    usleep(200 * 1000);
    const bool leaked = procWithArgs({"sleep", "30738"});
    // Не дефект: на таймауте убивается вся группа, а при нормальном выходе потомки не трогаются (ни одна
    // команда приложения ничего не запускает в фоне). Фиксируем поведение, чтобы заметить его изменение
    printf("    фоновый потомок остался жить: %s (ожидаемо: да)\n", leaked ? "да" : "нет");
    CHECK(leaked);
    if (leaked) { int rc = system("pkill -x sleep"); (void)rc; }
    DONE();
}

// 7. Логгер: гонка писателей, смена сегментов, сверхдлинные строки
static void testLoggerThreads() {
    PHASE("логгер: 8 потоков, смена сегментов, длинные строки");
    const std::string dir = tmpDir();
    const size_t seg = 1024 * 1024;
    logstore::setSegmentBytes(seg);
    Logger& L = Logger::get();
    CHECK(L.open(dir + "/app.log", dir + "/mod.log", LogSetting::Debug));
    std::vector<std::thread> ts;
    const int n = gFull ? 120000 : 40000;
    const std::string huge(20000, 'x');
    for (int t = 0; t < 8; t++) {
        ts.emplace_back([&, t] {
            for (int i = 0; i < n; i++) {
                if (i % 5000 == 0) L.writeRaw(Source::App, Level::Info, "stress", huge);
                if (t & 1) ALOGI("stress", "thread %d message %d %%s %%n", t, i);
                else MLOGD("stress", "thread %d message %d", t, i);
            }
        });
    }
    for (auto& t : ts) t.join();
    (void)L.modulesRingText();
    L.close();
    for (const char* name : {"/app.log", "/mod.log"}) {
        const size_t cur = fileSizeOf(dir + name), prev = fileSizeOf(dir + name + std::string(".1"));
        printf("    %s: текущий %.2f МБ, предыдущий %.2f МБ\n", name + 1, cur / 1048576.0, prev / 1048576.0);
        CHECK(cur > 0 && cur <= seg + 32 * 1024);     // текущий не обнуляется и не раздувается
        CHECK(prev > 0 && prev <= seg + 32 * 1024);   // история хранится в предыдущем сегменте
    }
    logstore::setSegmentBytes(logstore::kDefaultSegment);
    removeDir(dir);
    DONE();
}

// 7б. Убиваем процесс посреди смены сегментов: потом файлы читаются, а запись возобновляется
static void testRotationCrashKill() {
    PHASE("сегменты: SIGKILL посреди ротации");
    const std::string dir = tmpDir();
    const std::string path = dir + "/r.log";
    logstore::setSegmentBytes(logstore::kMinSegment);
    std::mt19937 rng(99);
    const int rounds = gFull ? 300 : 100;
    for (int i = 0; i < rounds; i++) {
        pid_t pid = fork();
        if (pid == 0) {
            RotatingFile f;
            f.open(path);
            const std::string line(500, 'q');
            for (;;) f.append(line + "\n");
            _exit(0);
        }
        usleep(3000 + rng() % 30000);
        kill(pid, SIGKILL);
        waitpid(pid, nullptr, 0);
        RotatingFile f;
        CHECK(f.open(path));                 // после аварии открывается всегда
        f.append("alive-after-kill\n");
        std::string cur;
        CHECK(readFile(path, &cur) && cur.find("alive-after-kill") != std::string::npos);
        CHECK(fileSizeOf(path) <= logstore::kMinSegment + 1024);
    }
    logstore::setSegmentBytes(logstore::kDefaultSegment);
    removeDir(dir);
    DONE();
}

// 7в. Запись logcat переживает долгую работу и сама перезапускается, если оборвалась
static void testRecorderRestart() {
    PHASE("запись logcat: перезапуск после долгой работы");
    const std::string dir = tmpDir();
    const std::string bin = dir + "/bin";
    makeDirs(bin);
    // Работает чуть дольше порога (10 c), пишет, потом падает
    const std::string script = "#!/bin/sh\nn=0\nwhile [ $n -lt 110 ]; do echo \"tick-$n\"; n=$((n+1)); sleep 0.1; done\nexit 1\n";
    FILE* f = fopen((bin + "/logcat").c_str(), "w");
    if (f) { fputs(script.c_str(), f); fclose(f); chmod((bin + "/logcat").c_str(), 0755); }
    const char* old = getenv("PATH");
    const std::string saved = old ? old : "";
    setenv("PATH", (bin + ":" + saved).c_str(), 1);
    session::init(Paths::forDataDir(dir + "/data", dir + "/AVM"));
    CHECK(session::startRecorder("r", ""));
    std::this_thread::sleep_for(std::chrono::seconds(16));
    const std::string st = session::recordersStatus();
    printf("    %s", st.c_str());
    CHECK(st.find("restarts=1") != std::string::npos);
    std::string text;
    readFile(dir + "/data/tmp/r-logcat.log", &text);
    size_t starts = 0;
    for (size_t p = text.find("# recorder 'r' started"); p != std::string::npos; p = text.find("# recorder 'r' started", p + 1)) starts++;
    CHECK(starts >= 2);                                   // обе сессии в одном файле, история не стёрта
    CHECK(text.find("tick-0") != std::string::npos && text.find("tick-109") != std::string::npos);
    session::stopRecorders();
    std::this_thread::sleep_for(std::chrono::milliseconds(300));
    CHECK(session::recordersStatus().find("r: stopped") != std::string::npos);
    setenv("PATH", saved.c_str(), 1);
    removeDir(dir);
    DONE();
}

// 8. Архив логов: большие данные, пустые и «неудобные» имена
static void testArchiveLarge() {
    PHASE("tar.gz: большие и странные данные");
    std::mt19937_64 rng(7);
    std::string big(48u << 20, '\0');
    for (size_t i = 0; i < big.size(); i += 8) { uint64_t v = rng(); memcpy(&big[i], &v, 8); }
    TarBuilder t;
    CHECK(t.add("big.bin", big, 1700000000));
    CHECK(t.add("", "empty-name", 0));
    t.add(std::string(300, 'n'), "long-name", 0);                  // длиннее поля имени tar (100): отказ допустим, падение нет
    CHECK(t.add("с кириллицей/файл.txt", "данные", 0));
    CHECK(t.add("../../etc/passwd", "traversal", 0));
    std::string tar = t.finish();
    CHECK(tar.size() % 512 == 0);
    std::string gz;
    auto t0 = Clock::now();
    CHECK(gzipCompress(tar, &gz));
    printf("    %.0f МБ → %.0f МБ за %.1f c\n", tar.size() / 1048576.0, gz.size() / 1048576.0, secs(t0));
    CHECK(!gz.empty());
    DONE();
}

// 9. Каталог логов, которого нет / недоступен / очень много файлов
static void testFsEdge() {
    PHASE("fs: пограничные случаи");
    const std::string dir = tmpDir();
    CHECK(!writeFileAtomic("/nonexistent-dir/x", "data"));
    CHECK(!writeFileAtomic("", "data"));
    CHECK(writeFileAtomic(dir + "/ok", ""));
    for (int i = 0; i < 5000; i++) writeFileAtomic(dir + "/f" + std::to_string(i), "x");
    CHECK(listDir(dir).size() >= 5000);
    std::string big(1 << 20, 'z');
    std::string back;
    CHECK(writeFileAtomic(dir + "/big", big) && readFile(dir + "/big", &back) && back == big);
    CHECK(!readFile(dir + "/big", &back, 1024) || back.size() <= 1024);   // лимит чтения соблюдается
    CHECK(system(("rm -rf '" + dir + "'").c_str()) == 0);   // removePath = unlink, каталоги не удаляет
    DONE();
}

int main(int argc, char** argv) {
    gFull = argc > 1 && (!strcmp(argv[1], "полный") || !strcmp(argv[1], "full"));
    signal(SIGPIPE, SIG_IGN);
    testSettingsCrashKill();
    testAtomicWriteSameTarget();
    testSettingsThreads();
    testExecStorm();
    testExecFlood();
    testExecOrphans();
    testLoggerThreads();
    testRotationCrashKill();
    testRecorderRestart();
    testArchiveLarge();
    testFsEdge();
    printf("\n%d проверок, провалено: %d\n", gChecks.load(), gFail.load());
    return gFail ? 1 : 0;
}
