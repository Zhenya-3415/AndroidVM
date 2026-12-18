// Author: @Zhenya3415 (TG)
#pragma once
#include <string>

#include "paths.h"

namespace avm {

// Краш-отчёт: /sdcard/AVM/crash-reports/crash-гггг-мм-дд-чч-мм.tar.gz (при повторе в ту же минуту суффикс -2, -3), внутри:
//   latest.log                         — журнал программы за этот запуск
//   modules.log                        — ВСЕ записи модулей на уровне Debug (кольцевой буфер), независимо от настройки
//   session/…                          — снимок телефона и записи logcat из tmp/
//   settings.json
//   containers/<id>/settings.json
//   machines/<id>/settings.json
namespace crash {

// Собирает архив. Возвращает путь или "" при неудаче (например, нет доступа к /sdcard).
// latestLog — готовый текст latest.log (nullptr: прочитать текущий файл)
std::string writeArchive(const Paths& paths, const std::string& modulesLog, const std::string& settingsFallback,
                         time_t when, const std::string* latestLog = nullptr);

// Обработчики SIGSEGV/SIGABRT/SIGBUS/SIGFPE/SIGILL. В самом обработчике только async-signal-safe вызовы:
// он дописывает причину в latest.log и сбрасывает буфер модулей в crash-pending/, а архив собирается
// при следующем запуске (recoverPending), потому что сжатие в обработчике сигнала небезопасно
// и писать на /sdcard из него нельзя.
void installSignalHandlers(const Paths& paths);

// Подбирает дамп прошлого аварийного завершения. Вызывать ДО открытия новых логов.
// Если архив записать не удалось, дамп остаётся в crash-pending/ до следующего запуска
std::string recoverPending(const Paths& paths);

}  // namespace crash
}  // namespace avm
