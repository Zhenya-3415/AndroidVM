// Author: @Zhenya3415 (TG)
#pragma once
#include <functional>
#include <string>
#include <vector>

namespace avm {

struct ExecOptions {
    int timeoutMs = 5000;
    size_t maxOutput = 64 * 1024;
    // Вызывается примерно каждые 100 мс, пока процесс жив (сюда ставят heartbeat модуля)
    std::function<void()> tick;
    // Если задан, вывод идёт прямо в файл, а не в память (большой logcat)
    std::string outFile;
};

struct ExecResult {
    bool started = false;   // false: программы нет или запустить не удалось
    bool timedOut = false;
    int exitCode = -1;
    int signal = 0;
    std::string output;     // stdout + stderr
    bool ok() const { return started && !timedOut && signal == 0 && exitCode == 0; }
};

// Запуск без shell: argv[0] ищется в PATH. На таймауте убивается вся группа процессов
ExecResult execute(const std::vector<std::string>& argv, const ExecOptions& opt);

}  // namespace avm
