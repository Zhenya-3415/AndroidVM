// Author: @Zhenya3415 (TG)
#include "logstore.h"

#include <fcntl.h>
#include <sys/stat.h>
#include <unistd.h>

#include <cerrno>

#include "fs.h"

namespace avm {

namespace logstore {
namespace {
std::atomic<size_t> gSegment{kDefaultSegment};
}

void setSegmentBytes(size_t bytes) {
    if (bytes < kMinSegment) bytes = kMinSegment;
    if (bytes > kMaxSegment) bytes = kMaxSegment;
    gSegment.store(bytes, std::memory_order_relaxed);
}

size_t segmentBytes() { return gSegment.load(std::memory_order_relaxed); }

void startNewRun(const std::string& path) {
    struct stat st;
    if (::stat(path.c_str(), &st) == 0 && st.st_size > 0) {
        ::rename(path.c_str(), (path + ".prev").c_str());
    }
    ::unlink((path + ".1").c_str());
}
}  // namespace logstore

namespace {
constexpr int kFlags = O_WRONLY | O_CREAT | O_APPEND | O_CLOEXEC;

bool writeAll(int fd, const char* data, size_t len, size_t* written) {
    *written = 0;
    while (len > 0) {
        ssize_t n = ::write(fd, data, len);
        if (n < 0) {
            if (errno == EINTR) continue;
            return false;
        }
        data += n;
        len -= static_cast<size_t>(n);
        *written += static_cast<size_t>(n);
    }
    return true;
}
}  // namespace

bool RotatingFile::open(const std::string& path) {
    std::lock_guard<std::mutex> lk(mu_);
    const int old = fd_.exchange(-1);
    if (old >= 0) ::close(old);
    path_ = path;
    const int fd = ::open(path.c_str(), kFlags, 0600);
    if (fd < 0) return false;
    struct stat st;
    bytes_ = ::fstat(fd, &st) == 0 ? static_cast<size_t>(st.st_size) : 0;
    fd_.store(fd, std::memory_order_release);
    return true;
}

void RotatingFile::close() {
    std::lock_guard<std::mutex> lk(mu_);
    const int old = fd_.exchange(-1);
    if (old >= 0) ::close(old);
}

int64_t RotatingFile::clearAll() {
    std::lock_guard<std::mutex> lk(mu_);
    if (path_.empty()) return 0;
    int64_t freed = fileSizeBytes(path_ + ".1") + fileSizeBytes(path_ + ".prev");
    ::unlink((path_ + ".1").c_str());
    ::unlink((path_ + ".prev").c_str());
    const int fd = fd_.load();
    if (fd >= 0) {
        freed += fileSizeBytes(path_);
        if (::ftruncate(fd, 0) == 0) bytes_ = 0;   // дескриптор остаётся: запись продолжается в тот же файл
    } else {
        freed += fileSizeBytes(path_);
        ::unlink(path_.c_str());
        bytes_ = 0;
    }
    return freed;
}

void RotatingFile::rotateLocked() {
    const int cur = fd_.load();
    const std::string prev = path_ + ".1";
    if (::rename(path_.c_str(), prev.c_str()) == 0) {
        const int fresh = ::open(path_.c_str(), kFlags, 0600);
        if (fresh >= 0) {
            fd_.store(fresh, std::memory_order_release);
            ::close(cur);
            bytes_ = 0;
            return;
        }
        ::rename(prev.c_str(), path_.c_str());  // новый файл не создался: возвращаем всё как было
    }
    // Запасной путь, если сегменты поменять не вышло: как раньше, начинаем текущий файл заново
    if (::ftruncate(cur, 0) == 0) bytes_ = 0;
}

void RotatingFile::append(const char* data, size_t len) {
    std::lock_guard<std::mutex> lk(mu_);
    const int fd = fd_.load();
    if (fd < 0 || len == 0) return;
    if (bytes_ > 0 && bytes_ + len > logstore::segmentBytes()) rotateLocked();
    size_t written = 0;
    writeAll(fd_.load(), data, len, &written);
    bytes_ += written;
}

}  // namespace avm
