// Фаззинг JSON-парсера: не падать, и dump(parse(x)) должен быть стабилен
#include <cstdint>
#include <cstdlib>
#include <string>
#include "../../core/json.h"
using avm::Json;
extern "C" int LLVMFuzzerTestOneInput(const uint8_t* d, size_t n) {
    std::string text(reinterpret_cast<const char*>(d), n), err;
    Json j;
    if (!Json::parse(text, &j, &err)) return 0;
    std::string a = j.dump(2);
    Json j2;
    if (!Json::parse(a, &j2, &err)) abort();   // собственный вывод обязан разбираться
    if (j2.dump(2) != a) abort();              // и быть идемпотентным
    return 0;
}
