// Author: @Zhenya3415 (TG)
#pragma once
#include <functional>
#include <string>

namespace avm {

// Улики вокруг сбоя проверки. Собираются в момент события и только за короткое окно, поэтому быстро
// на любом телефоне и не зависят от размера системного журнала. Нужен root: без него системные журналы
// недоступны, и функция честно пишет в файл только заголовок.
struct EvidenceRequest {
    std::string dir;          // каталог улик (Paths::evidenceDir); пустой — ничего не делаем
    std::string name;         // короткое имя события, например "vm-info"
    std::string su;           // su, которым подтверждён root; пустой — без root
    std::string header;       // что именно случилось (команда, код выхода, вывод)
    std::string since;        // начало окна для logcat -T («MM-DD HH:MM:SS.mmm»), см. logcatSince()
    int timeoutMs = 8000;     // общий потолок на сбор
    int keepFiles = 5;        // сколько последних файлов улик держать
    std::function<void()> tick;
};

// Время «сейчас минус secondsBack» в формате, который понимает logcat -T
std::string logcatSince(int secondsBack);

// Возвращает путь созданного файла или пустую строку
std::string captureEvidence(const EvidenceRequest& req);

}  // namespace avm
