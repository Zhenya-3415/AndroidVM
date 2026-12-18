// Author: @Zhenya3415 (TG)
#pragma once
#include <functional>
#include <string>

#include "paths.h"
#include "supervisor.h"

namespace avm {

// Сбор сведений о сессии. Порядок запуска:
//   1. logger      — поднимается процесс-логгер (logcat → tmp/app-logcat.log), работает и без root
//   2. snapshot    — сведения о телефоне по белому списку, без идентификаторов и секретов
//   3. permissions — состояние разрешений (их сообщает Kotlin-часть через подсказки)
//   4. модули      — супервайзер; итоги root/SELinux/гипервизора дописываются в снимок,
//                    при root поднимается второй логгер для системных строк
// У каждого этапа свой таймаут. Этап не уложился или упал — сразу пишется отчёт о сбое в /sdcard/AVM/crash-reports.
namespace session {

struct Stage {
    std::string name;
    std::string status;  // ok / timeout / failed
    int64_t ms = 0;
    int timeoutMs = 0;
    std::string note;
};

void init(const Paths& paths);

// Выполняет этап с таймаутом и записывает его итог в снимок. false — этап не удался
bool runStage(const std::string& name, int timeoutMs, std::function<void()> fn);

void collectBasicSnapshot();  // модель, Android, ядро, SELinux, нужные свойства
void collectPermissions();    // подсказки perm_* от Kotlin

// Процесс-логгер: «sh -c logcat … | head -c N» в отдельной группе процессов. Пишет в tmp/<name>-logcat.log.
// su пустой — без root (видны только строки самого приложения)
bool startRecorder(const std::string& name, const std::string& su);
void stopRecorders();
int64_t clearTemp();  // стирает записи logcat и снимок; идущие записи продолжаются. Возвращает освобождённые байты
std::string recordersStatus();  // «имя: running/stopped (режим), как закончился, перезапуски»

// Итог модулей и поднятие системного логгера при root. Вызывать из слушателя супервайзера
void onModuleEvent(const Event& ev, const Supervisor& supervisor);

// Пишет архив crash-гггг-мм-дд-чч-мм.tar.gz с bug-report.txt в /sdcard/AVM/crash-reports (если нельзя — tmp/bug-report-….tar.gz).
// Возвращает путь или ""
std::string writeBugReport(const std::string& reason);

}  // namespace session
}  // namespace avm
