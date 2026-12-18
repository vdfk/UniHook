#pragma once

#include "native_api.h"
#include <elf.h>
#include <stddef.h>
#include <stdint.h>

namespace unihook::native {

struct InlineHookSpec {
    void *target = nullptr;
    void *replacement = nullptr;
    void **original = nullptr;
};

struct LoadedLibraryInfo {
    uintptr_t base = 0;
    const Elf64_Phdr *phdr = nullptr;
    size_t phnum = 0;
    char path[768]{};
};

// Reusable native hook backend wrapping LSPosed NativeAPIEntries with:
// - atomic group install + rollback (matching HookInstaller.installGroup)
// - GOT/PLT madvise(MADV_DONTNEED) guard for patched pages (16KB page safe)
// - loaded image lookup via dl_iterate_phdr
class NativeHookBackend {
  public:
    static bool Initialize(const NativeAPIEntries *entries);
    static bool EnsureMadviseGuard(const char *runtime_name = "libhyper_os_flutter.so");
    static bool InstallInline(void *target, void *replacement, void **original,
                              const char *madvise_runtime = "libhyper_os_flutter.so",
                              bool require_madvise_guard = true);
    static bool RemoveInline(void *target);
    static bool InstallGroup(const InlineHookSpec *specs, size_t count,
                             const char *madvise_runtime = "libhyper_os_flutter.so",
                             bool require_madvise_guard = true);
    static bool InstallPlt(void *base, const char *symbol, void *replacement, void **original);
    static bool FindLoadedLibrary(const char *basename_or_path, LoadedLibraryInfo &out);
};

} // namespace unihook::native
