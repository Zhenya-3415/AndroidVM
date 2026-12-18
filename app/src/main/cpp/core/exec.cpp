// Author: @Zhenya3415 (TG)
#include "exec.h"

#include <fcntl.h>
#include <poll.h>
#include <signal.h>
#include <spawn.h>
#include <sys/wait.h>
#include <time.h>
#include <unistd.h>

#include <algorithm>
#include <cerrno>
#include <cstring>

#include "common.h"

extern char** environ;

namespace avm {

namespace {
void sleepMs(int ms) {
    timespec ts{ms / 1000, (ms % 1000) * 1000000L};
    nanosleep(&ts, nullptr);
}

void closeFd(int* fd) {
    if (*fd >= 0) {
        ::close(*fd);
        *fd = -1;
    }
}

void drain(int fd, std::string* out, size_t cap) {
    char buf[4096];
    for (;;) {
        ssize_t n = ::read(fd, buf, sizeof buf);
        if (n > 0) {
            if (out->size() < cap) out->append(buf, std::min(static_cast<size_t>(n), cap - out->size()));
            continue;
        }
        if (n < 0 && errno == EINTR) continue;
        return;  // EOF или EAGAIN
    }
}
}  // namespace

ExecResult execute(const std::vector<std::string>& argvIn, const ExecOptions& opt) {
    ExecResult res;
    if (argvIn.empty()) return res;

    std::vector<char*> argv;
    for (const auto& a : argvIn) argv.push_back(const_cast<char*>(a.c_str()));
    argv.push_back(nullptr);

    int pipefd[2] = {-1, -1};
    const bool toFile = !opt.outFile.empty();
    if (!toFile && ::pipe2(pipefd, O_CLOEXEC) != 0) return res;

    posix_spawn_file_actions_t fa;
    posix_spawn_file_actions_init(&fa);
    posix_spawn_file_actions_addopen(&fa, 0, "/dev/null", O_RDONLY, 0);
    if (toFile) {
        posix_spawn_file_actions_addopen(&fa, 1, opt.outFile.c_str(), O_WRONLY | O_CREAT | O_TRUNC, 0600);
        posix_spawn_file_actions_adddup2(&fa, 1, 2);
    } else {
        posix_spawn_file_actions_adddup2(&fa, pipefd[1], 1);
        posix_spawn_file_actions_adddup2(&fa, pipefd[1], 2);
    }

    posix_spawnattr_t attr;
    posix_spawnattr_init(&attr);
    sigset_t none;
    sigemptyset(&none);
    posix_spawnattr_setsigmask(&attr, &none);
    // POSIX_SPAWN_SETSIGDEF с полным набором сигналов тут нельзя: bionic в дочернем процессе вызывает
    // sigaction() для КАЖДОГО сигнала из набора, на SIGKILL/SIGSTOP он возвращает EINVAL, и ребёнок делает
    // _exit(127) ещё до запуска программы. Из-за этого «su -c id» всегда заканчивался кодом 127 без вывода,
    // и root определялся как «отсутствует». Обработчики сигналов bionic и так сбрасывает в SIG_DFL сам
    // (всё, что не SIG_IGN/SIG_DFL), так что флаг не нужен
    // Своя группа процессов: на таймауте убиваем и su, и всё, что он запустил
    posix_spawnattr_setpgroup(&attr, 0);
    posix_spawnattr_setflags(&attr, POSIX_SPAWN_SETSIGMASK | POSIX_SPAWN_SETPGROUP);

    pid_t pid = -1;
    int rc = posix_spawnp(&pid, argv[0], &fa, &attr, argv.data(), environ);
    posix_spawn_file_actions_destroy(&fa);
    posix_spawnattr_destroy(&attr);
    if (rc != 0) {
        closeFd(&pipefd[0]);
        closeFd(&pipefd[1]);
        return res;  // started = false
    }
    res.started = true;
    closeFd(&pipefd[1]);
    if (pipefd[0] >= 0) fcntl(pipefd[0], F_SETFL, fcntl(pipefd[0], F_GETFL) | O_NONBLOCK);

    const int64_t deadline = steadyMs() + opt.timeoutMs;
    int status = 0;
    bool exited = false;
    while (!exited) {
        if (pipefd[0] >= 0) {
            pollfd p{pipefd[0], POLLIN, 0};
            ::poll(&p, 1, 100);
            drain(pipefd[0], &res.output, opt.maxOutput);
        } else {
            sleepMs(50);
        }
        if (opt.tick) opt.tick();
        pid_t w = ::waitpid(pid, &status, WNOHANG);
        if (w == pid) {
            exited = true;
            break;
        }
        if (steadyMs() >= deadline) {
            res.timedOut = true;
            ::kill(-pid, SIGKILL);
            ::kill(pid, SIGKILL);
            for (int i = 0; i < 40 && !exited; i++) {  // до 2 секунд на уборку
                if (::waitpid(pid, &status, WNOHANG) == pid) exited = true;
                else sleepMs(50);
            }
            break;
        }
    }
    if (pipefd[0] >= 0) {
        drain(pipefd[0], &res.output, opt.maxOutput);
        closeFd(&pipefd[0]);
    }
    if (exited && !res.timedOut) {
        if (WIFEXITED(status)) res.exitCode = WEXITSTATUS(status);
        else if (WIFSIGNALED(status)) res.signal = WTERMSIG(status);
    }
    // На Android posix_spawn делает fork, и если программу запустить не удалось (нет файла, отказ в доступе),
    // ребёнок молча завершается с кодом 127, а родитель получает «успех». Такой исход = «не запустилось»
    if (res.started && !res.timedOut && res.signal == 0 && res.exitCode == 127 && res.output.empty()) {
        res.started = false;
    }
    return res;
}

}  // namespace avm
