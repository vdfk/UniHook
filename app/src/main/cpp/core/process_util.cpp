#include "process_util.h"

#include <fcntl.h>
#include <string.h>
#include <unistd.h>

namespace unihook::native {

bool IsProcessName(const char *expected) {
    if (!expected || getuid() < 10000) return false;
    char cmdline[128]{};
    const int fd = open("/proc/self/cmdline", O_RDONLY | O_CLOEXEC);
    if (fd < 0) return false;
    const ssize_t n = read(fd, cmdline, sizeof(cmdline) - 1);
    close(fd);
    return n > 0 && strcmp(cmdline, expected) == 0;
}

} // namespace unihook::native
