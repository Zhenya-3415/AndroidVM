// Author: @Zhenya3415 (TG)
// Запускается через su и только подключается к сокету приложения: uid подключившегося сообщает ядро
#include <unistd.h>

#include <cerrno>
#include <cstdio>

#include "../core/rootsock.h"

int main(int argc, char** argv) {
    if (argc != 2) return 1;
    sockaddr_un addr;
    const socklen_t len = avm::abstractAddress(argv[1], &addr);
    const int fd = ::socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
    if (fd < 0 || ::connect(fd, reinterpret_cast<sockaddr*>(&addr), len) != 0) {
        std::printf("avmroot: connect errno=%d\n", errno);
        return 2;
    }
    return 0;
}
