// Фаззинг TarBuilder + gzip: структура tar корректна, gzip разворачивается обратно
#include <cstdint>
#include <cstdlib>
#include <string>
#include <zlib.h>
#include "../../core/archive.h"
extern "C" int LLVMFuzzerTestOneInput(const uint8_t* d, size_t n) {
    if (n < 2) return 0;
    size_t cut = d[0] % n;
    std::string name(reinterpret_cast<const char*>(d) + 1, cut ? cut - 1 : 0);
    std::string data(reinterpret_cast<const char*>(d) + cut, n - cut);
    avm::TarBuilder t;
    t.add(name, data, 1700000000);
    t.add("b.txt", data, 0);
    std::string tar = t.finish();
    if (tar.size() % 512 != 0) abort();
    std::string gz;
    if (!avm::gzipCompress(tar, &gz)) return 0;
    std::string back(tar.size() + 64, '\0');
    z_stream zs{};
    if (inflateInit2(&zs, 15 + 16) != Z_OK) abort();
    zs.next_in = reinterpret_cast<Bytef*>(&gz[0]); zs.avail_in = static_cast<uInt>(gz.size());
    zs.next_out = reinterpret_cast<Bytef*>(&back[0]); zs.avail_out = static_cast<uInt>(back.size());
    int rc = inflate(&zs, Z_FINISH);
    inflateEnd(&zs);
    if (rc != Z_STREAM_END || back.substr(0, zs.total_out) != tar) abort();
    return 0;
}
