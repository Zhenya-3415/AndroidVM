// Author: @Zhenya3415 (TG)
#include "fs.h"

#include <dirent.h>
#include <fcntl.h>
#include <sys/stat.h>
#include <unistd.h>

#include <cerrno>
#include <cstdio>
#include <functional>
#include <mutex>

#include "common.h"

namespace avm {

namespace {
// Временный файл у записи один (path.tmp): два писателя в один путь портили бы друг другу файл
// (рваное содержимое после rename). Поэтому пишущие в один путь идут по очереди: полосы замков по хешу пути.
// Объекты не уничтожаются при exit(): поток может ещё писать
std::mutex& pathLock(const std::string& path) {
    static std::mutex* const stripes = new std::mutex[64];
    return stripes[std::hash<std::string>{}(path) % 64];
}
}  // namespace

bool readFile(const std::string& path, std::string* out, size_t maxBytes) {
    int fd = ::open(path.c_str(), O_RDONLY | O_CLOEXEC);
    if (fd < 0) return false;
    out->clear();
    char buf[16384];
    for (;;) {
        ssize_t n = ::read(fd, buf, sizeof buf);
        if (n < 0) {
            if (errno == EINTR) continue;
            ::close(fd);
            return false;
        }
        if (n == 0) break;
        if (out->size() + static_cast<size_t>(n) > maxBytes) {
            ::close(fd);
            return false;
        }
        out->append(buf, static_cast<size_t>(n));
    }
    ::close(fd);
    return true;
}

int64_t fileSizeBytes(const std::string& path) {
    struct stat st;
    return ::stat(path.c_str(), &st) == 0 && S_ISREG(st.st_mode) ? static_cast<int64_t>(st.st_size) : 0;
}

int64_t removeFilesIn(const std::string& dir) {
    int64_t freed = 0;
    for (const auto& name : listDir(dir)) {
        const std::string p = joinPath(dir, name);
        const int64_t size = fileSizeBytes(p);
        if (size >= 0 && ::unlink(p.c_str()) == 0) freed += size;
    }
    return freed;
}

bool readFileTail(const std::string& path, std::string* out, size_t maxBytes) {
    int fd = ::open(path.c_str(), O_RDONLY | O_CLOEXEC);
    if (fd < 0) return false;
    out->clear();
    struct stat st;
    if (::fstat(fd, &st) != 0 || st.st_size <= 0) {
        ::close(fd);
        return true;
    }
    const off_t size = st.st_size;
    const off_t start = static_cast<size_t>(size) > maxBytes ? size - static_cast<off_t>(maxBytes) : 0;
    out->resize(static_cast<size_t>(size - start));
    size_t got = 0;
    while (got < out->size()) {
        ssize_t n = ::pread(fd, &(*out)[got], out->size() - got, start + static_cast<off_t>(got));
        if (n < 0 && errno == EINTR) continue;
        if (n <= 0) break;
        got += static_cast<size_t>(n);
    }
    ::close(fd);
    out->resize(got);
    if (start > 0) {
        size_t nl = out->find('\n');
        *out = nl == std::string::npos ? std::string() : out->substr(nl + 1);
    }
    return true;
}

bool writeFileAtomic(const std::string& path, const std::string& data) {
    std::lock_guard<std::mutex> lock(pathLock(path));
    std::string tmp = path + ".tmp";
    int fd = ::open(tmp.c_str(), O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, 0600);
    if (fd < 0) return false;
    const char* p = data.data();
    size_t left = data.size();
    while (left > 0) {
        ssize_t n = ::write(fd, p, left);
        if (n < 0) {
            if (errno == EINTR) continue;
            ::close(fd);
            ::unlink(tmp.c_str());
            return false;
        }
        p += n;
        left -= static_cast<size_t>(n);
    }
    bool ok = ::fsync(fd) == 0;
    ok = (::close(fd) == 0) && ok;
    if (!ok || ::rename(tmp.c_str(), path.c_str()) != 0) {
        ::unlink(tmp.c_str());
        return false;
    }
    int dfd = ::open(parentDir(path).c_str(), O_RDONLY | O_DIRECTORY | O_CLOEXEC);
    if (dfd >= 0) {
        ::fsync(dfd);
        ::close(dfd);
    }
    return true;
}

bool makeDirs(const std::string& path) {
    if (path.empty()) return false;
    if (isDirectory(path)) return true;
    std::string parent = parentDir(path);
    if (!parent.empty() && parent != path && !isDirectory(parent)) {
        if (!makeDirs(parent)) return false;
    }
    if (::mkdir(path.c_str(), 0700) != 0 && errno != EEXIST) return false;
    return isDirectory(path);
}

bool pathExists(const std::string& path) {
    struct stat st;
    return ::stat(path.c_str(), &st) == 0;
}

bool isDirectory(const std::string& path) {
    struct stat st;
    return ::stat(path.c_str(), &st) == 0 && S_ISDIR(st.st_mode);
}

Tri dirState(const std::string& path) {
    struct stat st;
    if (::stat(path.c_str(), &st) == 0) return S_ISDIR(st.st_mode) ? Tri::Yes : Tri::No;
    return (errno == ENOENT || errno == ENOTDIR) ? Tri::No : Tri::Unknown;
}

bool removePath(const std::string& path) { return ::unlink(path.c_str()) == 0; }

std::vector<std::string> listDir(const std::string& path) {
    std::vector<std::string> out;
    DIR* d = ::opendir(path.c_str());
    if (!d) return out;
    while (dirent* e = ::readdir(d)) {
        std::string name = e->d_name;
        if (name == "." || name == "..") continue;
        out.push_back(name);
    }
    ::closedir(d);
    return out;
}

std::string joinPath(const std::string& a, const std::string& b) {
    if (a.empty()) return b;
    if (a.back() == '/') return a + b;
    return a + "/" + b;
}

std::string parentDir(const std::string& path) {
    size_t pos = path.find_last_of('/');
    if (pos == std::string::npos) return ".";
    if (pos == 0) return "/";
    return path.substr(0, pos);
}

bool probeWritable(const std::string& dir) {
    std::string probe = joinPath(dir, ".avm-probe");
    if (!writeFileAtomic(probe, "ok")) return false;
    ::unlink(probe.c_str());
    return true;
}

}  // namespace avm
