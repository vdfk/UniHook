#pragma once

namespace unihook::native {

// Returns true iff the current app process (uid >= 10000) has /proc/self/cmdline == expected.
bool IsProcessName(const char *expected);

} // namespace unihook::native
