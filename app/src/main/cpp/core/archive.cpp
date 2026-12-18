// Author: @Zhenya3415 (TG)
#include "archive.h"

#include <sys/stat.h>
#include <zlib.h>

#include <cstdio>
#include <ctime>
#include <cstring>
#include <vector>
#include <algorithm>
#include <mutex>

#include "common.h"
#include "fs.h"

namespace avm {

namespace {
void putOctal(char* dst, size_t width, unsigned long long value) {
    // width включает завершающий NUL
    snprintf(dst, width, "%0*llo", static_cast<int>(width - 1), value);
}
}  // namespace

bool TarBuilder::add(const std::string& name, const std::string& data, time_t mtime) {
    std::string prefix, base = name;
    if (name.size() > 100) {
        // ustar: имя делится на prefix (<=155) и name (<=100) по '/'
        size_t cut = name.rfind('/', 155);
        if (cut == std::string::npos || name.size() - cut - 1 > 100 || name.size() - cut - 1 == 0) return false;
        prefix = name.substr(0, cut);
        base = name.substr(cut + 1);
    }
    char h[512];
    memset(h, 0, sizeof h);
    memcpy(h, base.data(), base.size());
    putOctal(h + 100, 8, 0644);
    putOctal(h + 108, 8, 0);
    putOctal(h + 116, 8, 0);
    putOctal(h + 124, 12, data.size());
    putOctal(h + 136, 12, static_cast<unsigned long long>(mtime < 0 ? 0 : mtime));
    memset(h + 148, ' ', 8);
    h[156] = '0';
    memcpy(h + 257, "ustar", 5);  // magic "ustar\0"
    memcpy(h + 263, "00", 2);
    memcpy(h + 345, prefix.data(), prefix.size());
    unsigned sum = 0;
    for (char c : h) sum += static_cast<unsigned char>(c);
    snprintf(h + 148, 7, "%06o", sum);
    h[154] = '\0';
    h[155] = ' ';

    buf_.append(h, sizeof h);
    buf_ += data;
    size_t pad = (512 - data.size() % 512) % 512;
    buf_.append(pad, '\0');
    count_++;
    return true;
}

std::string TarBuilder::finish() {
    buf_.append(1024, '\0');
    return std::move(buf_);
}

bool gzipCompress(const std::string& in, std::string* out) {
    z_stream zs;
    memset(&zs, 0, sizeof zs);
    // windowBits 15 + 16: формат gzip
    if (deflateInit2(&zs, Z_DEFAULT_COMPRESSION, Z_DEFLATED, 15 + 16, 8, Z_DEFAULT_STRATEGY) != Z_OK) return false;
    out->clear();
    zs.next_in = reinterpret_cast<Bytef*>(const_cast<char*>(in.data()));
    zs.avail_in = static_cast<uInt>(in.size());
    char buf[32768];
    int rc;
    do {
        zs.next_out = reinterpret_cast<Bytef*>(buf);
        zs.avail_out = sizeof buf;
        rc = deflate(&zs, Z_FINISH);
        if (rc != Z_OK && rc != Z_STREAM_END) {
            deflateEnd(&zs);
            return false;
        }
        out->append(buf, sizeof buf - zs.avail_out);
    } while (rc != Z_STREAM_END);
    deflateEnd(&zs);
    return true;
}

std::string uniqueArchiveName(const std::string& dir, const std::string& prefix, time_t when) {
    tm t;
    localtime_r(&when, &t);
    char stamp[40];
    snprintf(stamp, sizeof stamp, "%04d-%02d-%02d-%02d-%02d", t.tm_year + 1900, t.tm_mon + 1, t.tm_mday, t.tm_hour,
             t.tm_min);
    const std::string base = prefix + "-" + stamp;
    std::string name = base + ".tar.gz";
    for (int n = 2; pathExists(joinPath(dir, name)) && n < 10000; n++) {
        name = base + "-" + std::to_string(n) + ".tar.gz";
    }
    return name;
}

std::string saveArchive(const std::string& dir, const std::string& prefix, time_t when, const std::string& gz) {
    static std::mutex mu;
    std::lock_guard<std::mutex> lk(mu);
    if (!makeDirs(dir)) return std::string();
    const std::string path = joinPath(dir, uniqueArchiveName(dir, prefix, when));
    return writeFileAtomic(path, gz) ? path : std::string();
}

int pruneArchives(const std::string& dir, const std::string& prefix, int days, size_t maxCount, time_t now) {
    // Сортируем по времени изменения: номер -N в имени не дополнен нулями, -10 шло бы раньше -2
    std::vector<std::pair<time_t, std::string>> byTime;
    const std::string head = prefix + "-";
    for (const auto& n : listDir(dir)) {
        if (!(n.rfind(head, 0) == 0 && n.size() > 7 && n.substr(n.size() - 7) == ".tar.gz")) continue;
        struct stat st;
        if (::stat(joinPath(dir, n).c_str(), &st) == 0) byTime.emplace_back(st.st_mtime, n);
    }
    std::sort(byTime.begin(), byTime.end());
    const time_t keepSeconds = static_cast<time_t>(days) * 24 * 60 * 60;
    size_t alive = byTime.size();
    int removed = 0;
    for (const auto& item : byTime) {
        const bool tooOld = days > 0 && now - item.first > keepSeconds;
        const bool overCap = maxCount > 0 && alive > maxCount;
        if ((tooOld || overCap) && removePath(joinPath(dir, item.second))) {
            alive--;
            removed++;
        }
    }
    return removed;
}

namespace {
bool addDir(TarBuilder* tar, const std::string& root, const std::string& rel, std::string* error, int depth) {
    if (depth > 16) return true;
    std::string dir = rel.empty() ? root : joinPath(root, rel);
    for (const auto& name : listDir(dir)) {
        std::string relName = rel.empty() ? name : rel + "/" + name;
        std::string full = joinPath(root, relName);
        struct stat st;
        if (::lstat(full.c_str(), &st) != 0) continue;
        if (S_ISDIR(st.st_mode)) {
            if (!addDir(tar, root, relName, error, depth + 1)) return false;
        } else if (S_ISREG(st.st_mode)) {
            std::string data;
            if (!readFile(full, &data)) {
                data = "<unreadable>";
            }
            if (!tar->add(relName, data, st.st_mtime)) {
                if (error) *error = "name too long: " + relName;
                return false;
            }
        }
    }
    return true;
}
}  // namespace

bool tarGzDirectory(const std::string& dir, const std::string& outPath, std::string* error) {
    TarBuilder tar;
    if (!addDir(&tar, dir, "", error, 0)) return false;
    std::string gz;
    if (!gzipCompress(tar.finish(), &gz)) {
        if (error) *error = "gzip failed";
        return false;
    }
    if (!writeFileAtomic(outPath, gz)) {
        if (error) *error = "cannot write " + outPath;
        return false;
    }
    return true;
}

}  // namespace avm
