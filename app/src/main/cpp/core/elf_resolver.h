#pragma once

#include <elf.h>
#include <initializer_list>
#include <memory>
#include <set>
#include <stddef.h>
#include <stdint.h>
#include <string.h>
#include <string>
#include <string_view>
#include <unordered_map>
#include <vector>

namespace unihook::native::elf {

struct Error {
    char message[256]{};
};

bool Fail(Error &error, const char *format, ...);

struct ByteSpan {
    const uint8_t *data = nullptr;
    size_t size = 0;

    bool contains(uint64_t offset, uint64_t count) const {
        return data && offset <= size && count <= size - offset;
    }

    ByteSpan slice(uint64_t offset, uint64_t count) const {
        return contains(offset, count) ? ByteSpan{data + offset, static_cast<size_t>(count)}
                                       : ByteSpan{};
    }

    template <typename T> bool read(uint64_t offset, T &out) const {
        if (!contains(offset, sizeof(T))) return false;
        __builtin_memcpy(&out, data + offset, sizeof(T));
        return true;
    }
};

// Maps a standalone ELF file or an uncompressed STORED entry inside an APK ("apk_path!/lib/...").
class MappedFile {
  public:
    MappedFile() = default;
    MappedFile(const MappedFile &) = delete;
    MappedFile &operator=(const MappedFile &) = delete;
    ~MappedFile();

    bool open(const char *path, Error &error);
    ByteSpan bytes() const { return bytes_; }

  private:
    void *mapping_ = nullptr;
    size_t mapped_size_ = 0;
    ByteSpan bytes_{};
};

struct Symbol {
    std::string_view name;
    uintptr_t rva = 0;
    size_t size = 0;
    uint8_t type = 0;
};

struct HookTarget {
    uintptr_t rva = 0;
    uint8_t prefix[32]{};
};

struct ImageIdentity {
    Elf64_Phdr loads[8]{};
    unsigned count = 0;
    char ro_digest[65]{};
};

struct LoadedImage {
    uintptr_t base = 0;
    const Elf64_Phdr *phdr = nullptr;
    size_t phnum = 0;
};

class ElfImage {
  public:
    std::vector<Elf64_Phdr> loads;
    std::vector<Symbol> symbols;
    std::unordered_map<uintptr_t, uintptr_t> relocs;
    std::unordered_map<uintptr_t, std::string_view> imports;

    bool parse(ByteSpan bytes, Error &error, bool miniature = false);
    ByteSpan section(std::string_view name) const;
    ByteSpan at(uintptr_t rva, size_t size, unsigned flags = PF_R) const;
    bool contains(uintptr_t rva, size_t size, unsigned flags, unsigned forbidden = 0) const;
    bool word(uintptr_t rva, uint64_t &out) const { return at(rva, 8).read(0, out); }
    bool relative(uintptr_t rva, uintptr_t &out) const;
    uint32_t instruction(uintptr_t rva) const;
    bool computeIdentity(ImageIdentity &out, Error &error) const;
    bool capturePrefix(uintptr_t rva, HookTarget &out, Error &error) const;

  private:
    ByteSpan bytes_{};
    std::vector<Elf64_Shdr> sections_;
    ByteSpan section_names_{};
};

// Decompresses and indexes the XZ-compressed .gnu_debugdata mini-ELF symbol table.
class MiniDebugTable {
  public:
    ElfImage elf;

    bool parse(const ElfImage &source, Error &error);
    std::vector<Symbol> findExact(std::string_view name, size_t min_size = 0) const;
    bool findUniqueExact(std::string_view name, Symbol &out, Error &error,
                         size_t min_size = 0) const;
    std::vector<Symbol> findByParts(std::initializer_list<std::string_view> parts,
                                    size_t min_size = 0) const;
    bool findUniqueByParts(std::initializer_list<std::string_view> parts, Symbol &out, Error &error,
                           const char *label, size_t min_size = 0) const;

  private:
    std::unique_ptr<uint8_t[]> buffer_;
};

// Focused AArch64 instruction decoders used by dynamic resolvers.
namespace aarch64 {

inline bool IsBl(uint32_t word) { return (word & 0xfc000000u) == 0x94000000u; }
inline bool IsB(uint32_t word) { return (word & 0xfc000000u) == 0x14000000u; }
bool BranchTarget(uint32_t word, uintptr_t pc, uintptr_t &target);
bool CondBranchTarget(uint32_t word, uintptr_t pc, uint32_t cond, uintptr_t &target);
bool TbzTarget(uint32_t word, uintptr_t pc, unsigned reg, unsigned bit, uintptr_t &target);
bool TbnzTarget(uint32_t word, uintptr_t pc, unsigned reg, unsigned bit, uintptr_t &target);
bool CbzTarget(uint32_t word, uintptr_t pc, unsigned reg, bool is64, uintptr_t &target);
bool Ldr64(uint32_t word, unsigned target_reg, unsigned base_reg, uint32_t &offset);
bool Unscaled(uint32_t word, uint32_t opcode, unsigned target_reg, unsigned base_reg, int &offset);
bool AddressPair(uint32_t first, uint32_t second, uintptr_t pc, unsigned reg, uintptr_t &target);
bool ImportCall(const ElfImage &elf, uintptr_t pc, std::string_view import_name);
bool FunctionCallsImport(const ElfImage &elf, const Symbol &fn, std::string_view import_name);
std::set<uintptr_t> FindVtables(const ElfImage &elf, const std::set<uintptr_t> &functions,
                                unsigned slot_index, uint64_t header_flags);

} // namespace aarch64

// Runtime validation helpers comparing parsed file metadata against mapped memory.
bool RangeInIdentity(const ImageIdentity &identity, uintptr_t rva, size_t size, unsigned flags);
bool ValidateLoadedImage(const ImageIdentity &identity, const LoadedImage &loaded, Error &error);
bool ValidateHookTarget(const ImageIdentity &identity, uintptr_t base, const HookTarget &target,
                        Error &error);

template <size_t N>
bool ExtractVtable(const ElfImage &elf, uintptr_t address, uintptr_t (&words)[N], uint64_t flags,
                   unsigned first_fn_slot, Error &error) {
    if (address % 8 || !elf.contains(address, N * 8, PF_R, PF_X)) {
        return Fail(error, "vtable outside readable data segments");
    }
    for (unsigned i = 0; i < N; ++i) {
        if (!elf.relative(address + i * 8, words[i])) {
            return Fail(error, "vtable read failed");
        }
        if (i >= first_fn_slot &&
            (!elf.relocs.count(address + i * 8) || !elf.at(words[i], 4, PF_R | PF_X).size)) {
            return Fail(error, "vtable slot is not a relative executable pointer");
        }
    }
    if (words[0] != flags || !elf.relocs.count(address + 8) ||
        !elf.contains(words[1], 8, PF_R, PF_X)) {
        return Fail(error, "vtable metadata changed");
    }
    return true;
}

template <size_t N>
bool ValidateLoadedVtable(const ImageIdentity &identity, uintptr_t base, uintptr_t rva,
                          const uintptr_t (&expected)[N], Error &error) {
    if (!RangeInIdentity(identity, rva, N * 8, PF_R)) {
        return Fail(error, "mapped vtable outside image");
    }
    for (unsigned i = 0; i < N; ++i) {
        uintptr_t actual = 0;
        memcpy(&actual, reinterpret_cast<const void *>(base + rva + i * 8), sizeof(actual));
        if (actual != expected[i] + (i ? base : 0)) {
            return Fail(error, "mapped vtable relocation mismatch at %#lx",
                        static_cast<unsigned long>(rva + i * 8));
        }
    }
    return true;
}

} // namespace unihook::native::elf
