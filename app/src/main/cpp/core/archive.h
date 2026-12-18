// Author: @Zhenya3415 (TG)
#pragma once
#include <ctime>
#include <string>

namespace avm {

// tar (ustar) в памяти
class TarBuilder {
public:
    bool add(const std::string& name, const std::string& data, time_t mtime);
    std::string finish();  // добавляет завершающие блоки
    size_t count() const { return count_; }

private:
    std::string buf_;
    size_t count_ = 0;
};

bool gzipCompress(const std::string& in, std::string* out);

// Имя архива «<prefix>-гггг-мм-дд-чч-мм.tar.gz». Если в каталоге оно занято, добавляется суффикс -2, -3 и т.д.
std::string uniqueArchiveName(const std::string& dir, const std::string& prefix, time_t when);

// Автоудаление архивов «<prefix>-*.tar.gz» в каталоге: старше days дней (days <= 0 — по сроку не удалять) и сверх
// maxCount самых свежих (maxCount == 0 — без ограничения по числу). Возвращает, сколько файлов удалено
int pruneArchives(const std::string& dir, const std::string& prefix, int days, size_t maxCount, time_t now);

// Кладёт уже сжатый архив в каталог (создаёт его) под свободным именем. Возвращает полный путь или "".
// Выбор имени и запись идут под одним замком: два отчёта в одну минуту не затрут друг друга
std::string saveArchive(const std::string& dir, const std::string& prefix, time_t when, const std::string& gz);

// Упаковывает каталог (обычные файлы, рекурсивно) в .tar.gz. Имена внутри — относительные
bool tarGzDirectory(const std::string& dir, const std::string& outPath, std::string* error);

}  // namespace avm
