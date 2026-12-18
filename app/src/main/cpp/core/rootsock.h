// Author: @Zhenya3415 (TG)
// Абстрактный unix-сокет, по которому helper под su подключается к приложению
#pragma once
#include <sys/socket.h>
#include <sys/un.h>

#include <algorithm>
#include <cstddef>
#include <cstring>
#include <string>

namespace avm {

inline socklen_t abstractAddress(const std::string& name, sockaddr_un* addr) {
    *addr = {};
    addr->sun_family = AF_UNIX;
    const size_t len = std::min(name.size(), sizeof(addr->sun_path) - 1);
    std::memcpy(addr->sun_path + 1, name.data(), len);  // sun_path[0] == 0: имя не в файловой системе
    return static_cast<socklen_t>(offsetof(sockaddr_un, sun_path) + 1 + len);
}

}  // namespace avm
