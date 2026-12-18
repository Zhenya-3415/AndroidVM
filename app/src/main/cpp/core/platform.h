// Author: @Zhenya3415 (TG)
#pragma once
#include <string>

namespace avm {

// Системное свойство без запуска getprop (через libc). Пустая строка, если свойства нет
std::string getProp(const std::string& key);

// «Подсказки» от Kotlin-части (то, что нативно узнать нельзя или ненадёжно),
// например avf_feature = PackageManager.hasSystemFeature(...)
void setHint(const std::string& key, const std::string& value);
std::string getHint(const std::string& key, const std::string& def = "");
bool hasHint(const std::string& key);

#ifdef AVM_HOST
// Для тестов на компьютере
void setFakeProp(const std::string& key, const std::string& value);
void clearFakeProps();
#endif

}  // namespace avm
