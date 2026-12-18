// Author: @Zhenya3415 (TG)
#pragma once
#include <string>

#include "fs.h"

namespace avm {

// Раскладка каталога /data/data/<пакет>/ (предрелизная, без миграции старых папок)
//   settings.json
//   updater/latest_apk.apk, latest_apk.apk.part (недокачанный), meta-data.json
//   containers/<id>/settings.json    (<id> — имя, введённое пользователем; пока заготовка)
//   machines/<id>/settings.json      (то же для ВМ)
//   logs/latest.log, logs/modules.log
//   evidence/<событие>-yyyymmdd-hhmmss.txt  (улики вокруг сбоев проверок)
//   tmp/                                    (сессионные файлы: снимок телефона, записи logcat)
//   crash-pending/                          (аварийный дамп из обработчика сигнала)
//
// Раскладка /sdcard/AVM/ (нужен доступ ко всем файлам, без него приложение дальше настройки не пускает)
//   logs/logs-yyyy-mm-dd-hh-mm.tar.gz               сохранённые пользователем логи
//   crash-reports/crash-yyyy-mm-dd-hh-mm.tar.gz     краш-отчёты (и отчёты о сбоях запуска)
// Если имя занято, добавляется суффикс -2, -3 и т.д.
struct Paths {
    std::string dataDir;
    std::string settingsFile;
    std::string logsDir;
    std::string latestLog;
    std::string modulesLog;
    std::string evidenceDir;
    std::string tmpDir;
    std::string updaterDir;
    std::string containersDir;
    std::string machinesDir;
    std::string pendingDir;

    std::string externalDir;       // /sdcard/AVM
    std::string savedLogsDir;      // /sdcard/AVM/logs
    std::string crashReportsDir;   // /sdcard/AVM/crash-reports

    static constexpr const char* kDefaultExternalDir = "/sdcard/AVM";

    static Paths forDataDir(const std::string& dir, const std::string& external = kDefaultExternalDir) {
        Paths p;
        p.dataDir = dir;
        p.settingsFile = joinPath(dir, "settings.json");
        p.logsDir = joinPath(dir, "logs");
        p.latestLog = joinPath(p.logsDir, "latest.log");
        p.modulesLog = joinPath(p.logsDir, "modules.log");
        p.evidenceDir = joinPath(dir, "evidence");
        p.tmpDir = joinPath(dir, "tmp");
        p.updaterDir = joinPath(dir, "updater");
        p.containersDir = joinPath(dir, "containers");
        p.machinesDir = joinPath(dir, "machines");
        p.pendingDir = joinPath(dir, "crash-pending");
        p.externalDir = external;
        p.savedLogsDir = joinPath(external, "logs");
        p.crashReportsDir = joinPath(external, "crash-reports");
        return p;
    }
};

}  // namespace avm
