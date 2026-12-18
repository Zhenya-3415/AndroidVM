// Author: @Zhenya3415 (TG)
#pragma once
#include <cstdarg>
#include <cstdint>
#include <string>
#include <vector>

namespace avm {

int64_t steadyMs();  // монотонное время, для таймаутов и heartbeat
int64_t wallMs();    // время по часам

std::string vformat(const char* fmt, va_list ap);
std::string format(const char* fmt, ...) __attribute__((format(printf, 1, 2)));

std::string trim(const std::string& s);
std::string toLower(std::string s);
bool containsIgnoreCase(const std::string& haystack, const std::string& needle);
std::vector<std::string> splitLines(const std::string& s);

}  // namespace avm
