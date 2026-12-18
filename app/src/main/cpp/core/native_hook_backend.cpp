#include "native_hook_backend.h"

#include <android/log.h>
#include <errno.h>
#include <link.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <unistd.h>

namespace unihook::native {
namespace {

constexpr char kLogTag[] = "UniHookNative";
constexpr char kDefaultRuntimeName[] = "libhyper_os_flutter.so";
constexpr size_t kMaxSegments = 16u;
constexpr size_t kMaxProtectedPages = 128u;
constexpr size_t kMaxPltSlots = 16u;
constexpr size_t kMaxSymbols = 1u << 24;
constexpr size_t kInlinePatchGuardSpan = 32u;

const NativeAPIEntries *g_api = nullptr;

using MadviseFn = int (*)(void *, size_t, int);
MadviseFn g_direct_madvise_backup = nullptr;
MadviseFn g_archive_madvise_backup = nullptr;
volatile uint32_t g_direct_guard_state = 0u;
volatile uint32_t g_archive_guard_state = 0u;
volatile uint32_t g_protected_lock = 0u;
uintptr_t g_protected_pages[kMaxProtectedPages]{};
size_t g_protected_count = 0u;

struct Segment {
    uintptr_t begin;
    uintptr_t end;
    uint32_t flags;
};

struct ImageView {
    uintptr_t base = 0;
    const ElfW(Phdr) *phdr = nullptr;
    size_t phnum = 0;
    Segment segments[kMaxSegments]{};
    size_t segment_count = 0;
    char path[768]{};
};

struct DynamicView {
    const ElfW(Sym) *symbols = nullptr;
    const char *strings = nullptr;
    size_t string_size = 0;
    size_t symbol_count = 0;
    const ElfW(Rela) *plt_rela = nullptr;
    size_t plt_rela_count = 0;
    const ElfW(Rela) *dyn_rela = nullptr;
    size_t dyn_rela_count = 0;
};

size_t PageSize() {
    static size_t value = 0u;
    if (value == 0u) {
        const long queried = sysconf(_SC_PAGESIZE);
        value = queried > 0 ? static_cast<size_t>(queried) : size_t{4096};
    }
    return value;
}

uintptr_t PageStart(uintptr_t address) {
    return address & ~(static_cast<uintptr_t>(PageSize()) - 1u);
}

const char *BaseName(const char *path) {
    if (!path) return nullptr;
    const char *slash = strrchr(path, '/');
    return slash ? slash + 1 : path;
}

bool AddProtectedPage(uintptr_t address) {
    const uintptr_t page = PageStart(address);
    while (__atomic_exchange_n(&g_protected_lock, uint32_t{1}, __ATOMIC_ACQUIRE) != 0u) {
    }
    const size_t count = __atomic_load_n(&g_protected_count, __ATOMIC_RELAXED);
    for (size_t i = 0; i < count; ++i) {
        if (g_protected_pages[i] == page) {
            __atomic_store_n(&g_protected_lock, uint32_t{0}, __ATOMIC_RELEASE);
            return true;
        }
    }
    if (count >= kMaxProtectedPages) {
        __atomic_store_n(&g_protected_lock, uint32_t{0}, __ATOMIC_RELEASE);
        return false;
    }
    g_protected_pages[count] = page;
    __atomic_store_n(&g_protected_count, count + 1u, __ATOMIC_RELEASE);
    __atomic_store_n(&g_protected_lock, uint32_t{0}, __ATOMIC_RELEASE);
    return true;
}

int GuardedMadviseWith(MadviseFn original, void *address, size_t length, int advice) {
    if (!original) {
        errno = ENOSYS;
        return -1;
    }
    if (advice != MADV_DONTNEED || length == 0u) {
        return original(address, length, advice);
    }
    const uintptr_t begin = reinterpret_cast<uintptr_t>(address);
    if (begin % PageSize() != 0u || length > UINTPTR_MAX - begin) {
        return original(address, length, advice);
    }
    const uintptr_t end = begin + length;
    uintptr_t cursor = begin;
    bool skipped_any = false;
    while (cursor < end) {
        uintptr_t next_page = end;
        const size_t count = __atomic_load_n(&g_protected_count, __ATOMIC_ACQUIRE);
        for (size_t i = 0; i < count; ++i) {
            const uintptr_t page = g_protected_pages[i];
            if (page >= cursor && page < end && page < next_page) {
                next_page = page;
            }
        }
        if (next_page == end) break;
        if (next_page > cursor &&
            original(reinterpret_cast<void *>(cursor), next_page - cursor, advice) != 0) {
            return -1;
        }
        if (next_page > UINTPTR_MAX - PageSize()) {
            errno = EINVAL;
            return -1;
        }
        cursor = next_page + PageSize();
        if (cursor > end) cursor = end;
        skipped_any = true;
    }
    if (!skipped_any) return original(address, length, advice);
    if (cursor < end &&
        original(reinterpret_cast<void *>(cursor), end - cursor, advice) != 0) {
        return -1;
    }
    return 0;
}

int GuardedMadviseDirect(void *address, size_t length, int advice) {
    return GuardedMadviseWith(__atomic_load_n(&g_direct_madvise_backup, __ATOMIC_ACQUIRE),
                              address, length, advice);
}

int GuardedMadviseArchive(void *address, size_t length, int advice) {
    return GuardedMadviseWith(__atomic_load_n(&g_archive_madvise_backup, __ATOMIC_ACQUIRE),
                              address, length, advice);
}

bool RangeInImage(const ImageView &image, uintptr_t address, size_t size,
                  uint32_t required_flags = 0u) {
    if (size > UINTPTR_MAX - address) return false;
    const uintptr_t end = address + size;
    for (size_t i = 0; i < image.segment_count; ++i) {
        const Segment &seg = image.segments[i];
        if (address >= seg.begin && end <= seg.end &&
            (seg.flags & required_flags) == required_flags) {
            return true;
        }
    }
    return false;
}

struct FindImageRequest {
    const char *path = nullptr;
    uintptr_t base = 0;
    ImageView result{};
    size_t matches = 0;
};

int FindImageCallback(dl_phdr_info *info, size_t, void *opaque) {
    auto *req = static_cast<FindImageRequest *>(opaque);
    const char *mapped_path = info->dlpi_name;
    bool match = false;
    if (req->base != 0u) {
        match = static_cast<uintptr_t>(info->dlpi_addr) == req->base;
    } else if (req->path && mapped_path) {
        if (strchr(req->path, '/') != nullptr) {
            match = strcmp(req->path, mapped_path) == 0;
        } else {
            match = strcmp(req->path, BaseName(mapped_path)) == 0;
        }
    }
    if (!match) return 0;
    ++req->matches;
    if (req->matches != 1u || info->dlpi_phnum == 0u || info->dlpi_phnum > 128u) {
        return 0;
    }
    ImageView &img = req->result;
    img.base = static_cast<uintptr_t>(info->dlpi_addr);
    img.phdr = info->dlpi_phdr;
    img.phnum = info->dlpi_phnum;
    if (mapped_path) {
        const size_t len = strlen(mapped_path);
        if (len >= sizeof(img.path)) return 0;
        memcpy(img.path, mapped_path, len + 1u);
    }
    for (size_t i = 0; i < img.phnum; ++i) {
        const ElfW(Phdr) &phdr = img.phdr[i];
        if (phdr.p_type != PT_LOAD || phdr.p_memsz == 0u || img.segment_count >= kMaxSegments ||
            phdr.p_vaddr > UINTPTR_MAX - img.base ||
            phdr.p_memsz > UINTPTR_MAX - (img.base + phdr.p_vaddr)) {
            continue;
        }
        const uintptr_t begin = img.base + phdr.p_vaddr;
        img.segments[img.segment_count++] = {begin, begin + phdr.p_memsz, phdr.p_flags};
    }
    return 0;
}

bool FindImage(const char *path, uintptr_t base, ImageView &out) {
    if (!path && base == 0u) return false;
    FindImageRequest req{path, base, {}, 0u};
    dl_iterate_phdr(FindImageCallback, &req);
    if (req.matches != 1u || req.result.segment_count == 0u) return false;
    out = req.result;
    return true;
}

uintptr_t RuntimeAddress(const ImageView &image, ElfW(Addr) value) {
    if (value == 0u) return 0u;
    const uintptr_t addr = static_cast<uintptr_t>(value);
    if (RangeInImage(image, addr, 1u)) return addr;
    if (addr > UINTPTR_MAX - image.base) return 0u;
    return image.base + addr;
}

bool ReadGnuSymbolCount(const ImageView &image, uintptr_t address, size_t *out) {
    if (!out || !RangeInImage(image, address, 16u, PF_R)) return false;
    const auto *header = reinterpret_cast<const uint32_t *>(address);
    const uint32_t bucket_count = header[0];
    const uint32_t symbol_offset = header[1];
    const uint32_t bloom_count = header[2];
    if (bucket_count == 0u || bloom_count == 0u || bucket_count > kMaxSymbols ||
        bloom_count > kMaxSymbols) {
        return false;
    }
    uintptr_t buckets_addr = address + 16u;
    const size_t bloom_bytes = static_cast<size_t>(bloom_count) * sizeof(ElfW(Addr));
    if (bloom_bytes > UINTPTR_MAX - buckets_addr) return false;
    buckets_addr += bloom_bytes;
    const size_t bucket_bytes = static_cast<size_t>(bucket_count) * sizeof(uint32_t);
    if (!RangeInImage(image, buckets_addr, bucket_bytes, PF_R) ||
        bucket_bytes > UINTPTR_MAX - buckets_addr) {
        return false;
    }
    const auto *buckets = reinterpret_cast<const uint32_t *>(buckets_addr);
    const uintptr_t chains_addr = buckets_addr + bucket_bytes;
    uint32_t maximum = symbol_offset;
    for (uint32_t i = 0; i < bucket_count; ++i) {
        uint32_t sym = buckets[i];
        if (sym < symbol_offset) continue;
        if (sym >= kMaxSymbols) return false;
        while (true) {
            const uintptr_t chain_addr =
                chains_addr + static_cast<size_t>(sym - symbol_offset) * sizeof(uint32_t);
            if (!RangeInImage(image, chain_addr, sizeof(uint32_t), PF_R)) return false;
            const uint32_t chain = *reinterpret_cast<const uint32_t *>(chain_addr);
            if (sym >= maximum) maximum = sym + 1u;
            if ((chain & 1u) != 0u) break;
            if (++sym >= kMaxSymbols) return false;
        }
    }
    *out = maximum;
    return maximum != 0u;
}

bool BuildDynamicView(const ImageView &image, DynamicView &out) {
    DynamicView view{};
    uintptr_t dynamic_addr = 0u;
    size_t dynamic_count = 0u;
    for (size_t i = 0; i < image.phnum; ++i) {
        const ElfW(Phdr) &phdr = image.phdr[i];
        if (phdr.p_type == PT_DYNAMIC && phdr.p_memsz >= sizeof(ElfW(Dyn)) &&
            phdr.p_vaddr <= UINTPTR_MAX - image.base) {
            dynamic_addr = image.base + phdr.p_vaddr;
            dynamic_count = phdr.p_memsz / sizeof(ElfW(Dyn));
            break;
        }
    }
    if (!dynamic_addr || !dynamic_count ||
        !RangeInImage(image, dynamic_addr, dynamic_count * sizeof(ElfW(Dyn)), PF_R)) {
        return false;
    }
    uintptr_t symbols = 0u, strings = 0u, sysv_hash = 0u, gnu_hash = 0u;
    uintptr_t plt_rela = 0u, dyn_rela = 0u;
    size_t plt_size = 0u, dyn_size = 0u, string_size = 0u;
    bool plt_is_rela = false;
    const auto *dyn = reinterpret_cast<const ElfW(Dyn) *>(dynamic_addr);
    for (size_t i = 0; i < dynamic_count; ++i) {
        if (dyn[i].d_tag == DT_NULL) break;
        switch (dyn[i].d_tag) {
            case DT_SYMTAB: symbols = RuntimeAddress(image, dyn[i].d_un.d_ptr); break;
            case DT_STRTAB: strings = RuntimeAddress(image, dyn[i].d_un.d_ptr); break;
            case DT_STRSZ: string_size = dyn[i].d_un.d_val; break;
            case DT_HASH: sysv_hash = RuntimeAddress(image, dyn[i].d_un.d_ptr); break;
            case DT_GNU_HASH: gnu_hash = RuntimeAddress(image, dyn[i].d_un.d_ptr); break;
            case DT_JMPREL: plt_rela = RuntimeAddress(image, dyn[i].d_un.d_ptr); break;
            case DT_PLTRELSZ: plt_size = dyn[i].d_un.d_val; break;
            case DT_PLTREL: plt_is_rela = dyn[i].d_un.d_val == DT_RELA; break;
            case DT_RELA: dyn_rela = RuntimeAddress(image, dyn[i].d_un.d_ptr); break;
            case DT_RELASZ: dyn_size = dyn[i].d_un.d_val; break;
            default: break;
        }
    }
    size_t symbol_count = 0u;
    if (sysv_hash && RangeInImage(image, sysv_hash, 8u, PF_R)) {
        symbol_count = reinterpret_cast<const uint32_t *>(sysv_hash)[1];
    } else if (gnu_hash && !ReadGnuSymbolCount(image, gnu_hash, &symbol_count)) {
        return false;
    }
    if (!symbols || !strings || !string_size || !symbol_count || symbol_count > kMaxSymbols ||
        !RangeInImage(image, symbols, symbol_count * sizeof(ElfW(Sym)), PF_R) ||
        !RangeInImage(image, strings, string_size, PF_R)) {
        return false;
    }
    view.symbols = reinterpret_cast<const ElfW(Sym) *>(symbols);
    view.strings = reinterpret_cast<const char *>(strings);
    view.string_size = string_size;
    view.symbol_count = symbol_count;
    if (plt_rela && plt_size && plt_is_rela && plt_size % sizeof(ElfW(Rela)) == 0u &&
        RangeInImage(image, plt_rela, plt_size, PF_R)) {
        view.plt_rela = reinterpret_cast<const ElfW(Rela) *>(plt_rela);
        view.plt_rela_count = plt_size / sizeof(ElfW(Rela));
    }
    if (dyn_rela && dyn_size && dyn_size % sizeof(ElfW(Rela)) == 0u &&
        RangeInImage(image, dyn_rela, dyn_size, PF_R)) {
        view.dyn_rela = reinterpret_cast<const ElfW(Rela) *>(dyn_rela);
        view.dyn_rela_count = dyn_size / sizeof(ElfW(Rela));
    }
    out = view;
    return true;
}

bool SymbolNameEquals(const DynamicView &view, uint32_t index, const char *expected) {
    if (!expected || index >= view.symbol_count) return false;
    const uint32_t offset = view.symbols[index].st_name;
    if (offset >= view.string_size) return false;
    const char *name = view.strings + offset;
    const size_t remaining = view.string_size - offset;
    const size_t length = strnlen(name, remaining);
    return length < remaining && strlen(expected) == length && memcmp(name, expected, length) == 0;
}

int ReadProtection(uintptr_t address) {
    FILE *maps = fopen("/proc/self/maps", "re");
    if (!maps) return -1;
    char line[768]{};
    int result = -1;
    while (fgets(line, sizeof(line), maps) != nullptr) {
        unsigned long long begin = 0, end = 0;
        char perms[5]{};
        if (sscanf(line, "%llx-%llx %4s", &begin, &end, perms) != 3) continue;
        if (address < begin || address >= end) continue;
        result = (perms[0] == 'r' ? PROT_READ : 0) | (perms[1] == 'w' ? PROT_WRITE : 0) |
                 (perms[2] == 'x' ? PROT_EXEC : 0);
        break;
    }
    fclose(maps);
    return result;
}

bool WritePointer(void **slot, void *value) {
    const uintptr_t page = PageStart(reinterpret_cast<uintptr_t>(slot));
    const int prot = ReadProtection(reinterpret_cast<uintptr_t>(slot));
    if (prot < 0 || mprotect(reinterpret_cast<void *>(page), PageSize(), prot | PROT_WRITE) != 0) {
        return false;
    }
    void *previous = __atomic_exchange_n(slot, value, __ATOMIC_ACQ_REL);
    if (mprotect(reinterpret_cast<void *>(page), PageSize(), prot) == 0) return true;
    __atomic_store_n(slot, previous, __ATOMIC_RELEASE);
    (void)mprotect(reinterpret_cast<void *>(page), PageSize(), prot);
    return false;
}

bool CollectRelocationSlots(const ImageView &image, const DynamicView &view,
                            const ElfW(Rela) *relas, size_t count, const char *symbol,
                            void ***slots, size_t &slot_count) {
    for (size_t i = 0; i < count; ++i) {
        const uint32_t type = ELF64_R_TYPE(relas[i].r_info);
        if (type != R_AARCH64_JUMP_SLOT && type != R_AARCH64_GLOB_DAT) continue;
        if (!SymbolNameEquals(view, ELF64_R_SYM(relas[i].r_info), symbol)) continue;
        const uintptr_t addr = RuntimeAddress(image, relas[i].r_offset);
        if (!addr || !RangeInImage(image, addr, sizeof(void *))) return false;
        if (slot_count >= kMaxPltSlots) return false;
        slots[slot_count++] = reinterpret_cast<void **>(addr);
    }
    return true;
}

bool PltHookRaw(void *base, const char *symbol, void *replacement, void **original) {
    if (!base || !symbol || !replacement || !original) return false;
    ImageView image{};
    DynamicView view{};
    if (!FindImage(nullptr, reinterpret_cast<uintptr_t>(base), image) ||
        !BuildDynamicView(image, view)) {
        return false;
    }
    void **slots[kMaxPltSlots]{};
    size_t slot_count = 0;
    if (!CollectRelocationSlots(image, view, view.plt_rela, view.plt_rela_count, symbol, slots,
                                slot_count) ||
        !CollectRelocationSlots(image, view, view.dyn_rela, view.dyn_rela_count, symbol, slots,
                                slot_count) ||
        slot_count == 0u) {
        return false;
    }
    void *expected = __atomic_load_n(slots[0], __ATOMIC_ACQUIRE);
    if (!expected || expected == replacement) return false;
    for (size_t i = 1; i < slot_count; ++i) {
        if (__atomic_load_n(slots[i], __ATOMIC_ACQUIRE) != expected) return false;
    }
    for (size_t i = 0; i < slot_count; ++i) {
        if (!AddProtectedPage(reinterpret_cast<uintptr_t>(slots[i]))) return false;
    }
    __atomic_store_n(original, expected, __ATOMIC_RELEASE);
    size_t written = 0;
    for (; written < slot_count; ++written) {
        if (!WritePointer(slots[written], replacement)) break;
    }
    if (written != slot_count) {
        while (written > 0) {
            --written;
            WritePointer(slots[written], expected);
        }
        return false;
    }
    return true;
}

bool RegisterMadviseGuard(const ImageView &image, bool log_failure = true) {
    const bool archive = strstr(image.path, "!/") != nullptr;
    auto *state = archive ? &g_archive_guard_state : &g_direct_guard_state;
    auto *backup = archive ? &g_archive_madvise_backup : &g_direct_madvise_backup;
    if (__atomic_load_n(state, __ATOMIC_ACQUIRE) == 2u) return true;
    uint32_t expected = 0u;
    if (!__atomic_compare_exchange_n(state, &expected, uint32_t{1}, false, __ATOMIC_ACQ_REL,
                                     __ATOMIC_ACQUIRE)) {
        return __atomic_load_n(state, __ATOMIC_ACQUIRE) == 2u;
    }
    void *replacement = reinterpret_cast<void *>(archive ? GuardedMadviseArchive : GuardedMadviseDirect);
    const bool ok = PltHookRaw(reinterpret_cast<void *>(image.base), "madvise", replacement,
                               reinterpret_cast<void **>(backup));
    __atomic_store_n(state, ok ? 2u : 0u, __ATOMIC_RELEASE);
    if (!ok && log_failure) {
        __android_log_print(ANDROID_LOG_ERROR, kLogTag, "failed to hook madvise in %s", image.path);
    }
    return ok;
}

} // namespace

bool NativeHookBackend::Initialize(const NativeAPIEntries *entries) {
    if (!entries || !entries->hookFunc || !entries->unhookFunc) return false;
    g_api = entries;
    return true;
}

bool NativeHookBackend::EnsureMadviseGuard(const char *runtime_name) {
    const char *requested = runtime_name ? runtime_name : kDefaultRuntimeName;
    ImageView image{};
    if (!FindImage(requested, 0u, image) &&
        (!runtime_name || !FindImage(kDefaultRuntimeName, 0u, image))) {
        __android_log_print(ANDROID_LOG_ERROR, kLogTag, "cannot find loaded runtime %s", requested);
        return false;
    }
    return RegisterMadviseGuard(image);
}

bool NativeHookBackend::InstallInline(void *target, void *replacement, void **original,
                                      const char *madvise_runtime, bool require_madvise_guard) {
    if (!g_api || !g_api->hookFunc || !target || !replacement || !original) return false;
    if (require_madvise_guard) {
        if (!EnsureMadviseGuard(madvise_runtime)) return false;
    } else if (madvise_runtime) {
        ImageView image{};
        if (FindImage(madvise_runtime, 0u, image)) {
            (void)RegisterMadviseGuard(image, /*log_failure=*/false);
        }
    }
    const uintptr_t begin = reinterpret_cast<uintptr_t>(target);
    const uintptr_t end =
        begin <= UINTPTR_MAX - (kInlinePatchGuardSpan - 1u) ? begin + kInlinePatchGuardSpan - 1u
                                                            : begin;
    if (!AddProtectedPage(begin) || !AddProtectedPage(end)) return false;
    *original = nullptr;
    if (g_api->hookFunc(target, replacement, original) != 0) return false;
    if (!*original) {
        g_api->unhookFunc(target);
        return false;
    }
    return true;
}

bool NativeHookBackend::RemoveInline(void *target) {
    if (!g_api || !g_api->unhookFunc || !target) return false;
    return g_api->unhookFunc(target) == 0;
}

bool NativeHookBackend::InstallGroup(const InlineHookSpec *specs, size_t count,
                                     const char *madvise_runtime, bool require_madvise_guard) {
    if (!specs || count == 0u) return false;
    size_t installed = 0;
    for (; installed < count; ++installed) {
        if (!InstallInline(specs[installed].target, specs[installed].replacement,
                           specs[installed].original, madvise_runtime, require_madvise_guard)) {
            break;
        }
    }
    if (installed == count) return true;
    while (installed > 0) {
        --installed;
        RemoveInline(specs[installed].target);
        if (specs[installed].original) *specs[installed].original = nullptr;
    }
    return false;
}

bool NativeHookBackend::InstallPlt(void *base, const char *symbol, void *replacement,
                                   void **original) {
    if (!EnsureMadviseGuard()) return false;
    return PltHookRaw(base, symbol, replacement, original);
}

bool NativeHookBackend::FindLoadedLibrary(const char *basename_or_path, LoadedLibraryInfo &out) {
    ImageView image{};
    if (!FindImage(basename_or_path, 0u, image)) return false;
    out.base = image.base;
    out.phdr = image.phdr;
    out.phnum = image.phnum;
    memcpy(out.path, image.path, sizeof(out.path));
    return true;
}

} // namespace unihook::native
