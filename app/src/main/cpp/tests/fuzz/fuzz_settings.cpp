// Фаззинг загрузки настроек из произвольного (повреждённого) файла и установки значений
#include <cstdint>
#include <cstdio>
#include <string>
#include <unistd.h>
#include "../../core/settings.h"
extern "C" int LLVMFuzzerTestOneInput(const uint8_t* d, size_t n) {
    static const std::string path = "/tmp/avm_fuzz_settings_" + std::to_string(getpid()) + ".json";
    FILE* f = fopen(path.c_str(), "wb");
    if (!f) return 0;
    if (n) fwrite(d, 1, n, f);
    fclose(f);
    avm::Settings s;
    s.load(path);
    (void)s.snapshotJson();
    size_t half = n / 2;
    std::string k(reinterpret_cast<const char*>(d), half), v(reinterpret_cast<const char*>(d) + half, n - half);
    s.setString(k, v);
    s.setBool(k, n & 1);
    (void)s.getString(k);
    (void)s.getBool(k);
    s.flushNow();
    avm::Settings s2;
    s2.load(path);           // после записи файл обязан читаться
    (void)s2.snapshotJson();
    unlink(path.c_str());
    return 0;
}
