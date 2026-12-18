// Author: @Zhenya3415 (TG)
#pragma once
#include <string>
#include <vector>

namespace avm {

bool readFile(const std::string& path, std::string* out, size_t maxBytes = 32u << 20);
// Последние maxBytes байт файла; обрезанную первую строку отбрасывает. false: файл не открылся
bool readFileTail(const std::string& path, std::string* out, size_t maxBytes);
// tmp + fsync + rename: файл либо старый, либо новый целиком
bool writeFileAtomic(const std::string& path, const std::string& data);
bool makeDirs(const std::string& path);
bool pathExists(const std::string& path);
bool isDirectory(const std::string& path);
// Честная проверка наличия: «нет» только если системе действительно ответила ENOENT/ENOTDIR.
// Отказ в доступе (SELinux) и прочие ошибки — «неизвестно», а не «нет»
enum class Tri { Yes, No, Unknown };
Tri dirState(const std::string& path);
bool removePath(const std::string& path);
// Размер обычного файла (0, если его нет)
int64_t fileSizeBytes(const std::string& path);
// Удаляет обычные файлы каталога (вложенные каталоги не трогает). Возвращает освобождённые байты
int64_t removeFilesIn(const std::string& dir);
std::vector<std::string> listDir(const std::string& path);  // имена без . и ..
std::string joinPath(const std::string& a, const std::string& b);
std::string parentDir(const std::string& path);
bool probeWritable(const std::string& dir);

}  // namespace avm
