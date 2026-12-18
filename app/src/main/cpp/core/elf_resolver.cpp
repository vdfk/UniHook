#include "elf_resolver.h"
#include "sha256.h"

#include <algorithm>
#include <fcntl.h>
#include <mutex>
#include <stdarg.h>
#include <stdio.h>
#include <string.h>
#include <sys/mman.h>
#include <sys/stat.h>
#include <unistd.h>

extern "C" {
#include "xz/xz.h"
}

namespace unihook::native::elf {
namespace {

std::string_view StringAt(ByteSpan bytes, uint64_t offset) {
    if (offset >= bytes.size) return {};
    const char *start = reinterpret_cast<const char *>(bytes.data + offset);
    const auto *end = static_cast<const char *>(memchr(start, 0, bytes.size - offset));
    return end ? std::string_view(start, static_cast<size_t>(end - start)) : std::string_view{};
}

int64_t SignExtend(uint64_t value, unsigned bits) {
    const uint64_t sign_bit = uint64_t{1} << (bits - 1);
    return static_cast<int64_t>(value ^ sign_bit) - static_cast<int64_t>(sign_bit);
}

bool HasAllParts(std::string_view text, std::initializer_list<std::string_view> parts) {
    for (auto part : parts) {
        if (text.find(part) == std::string_view::npos) return false;
    }
    return true;
}

} // namespace

bool Fail(Error &error, const char *format, ...) {
    if (!error.message[0]) {
        va_list args;
        va_start(args, format);
        vsnprintf(error.message, sizeof(error.message), format, args);
        va_end(args);
    }
    return false;
}

MappedFile::~MappedFile() {
    if (mapping_) munmap(mapping_, mapped_size_);
}

bool MappedFile::open(const char *path, Error &error) {
    if (!path || mapping_) return Fail(error, "invalid image path");
    const std::string_view full(path);
    const size_t delimiter = full.find("!/");
    const std::string file_path(full.substr(0, delimiter));

    const int fd = ::open(file_path.c_str(), O_RDONLY | O_CLOEXEC);
    if (fd < 0) return Fail(error, "cannot open image: %s", file_path.c_str());

    struct stat st{};
    const bool valid = fstat(fd, &st) == 0 && S_ISREG(st.st_mode) && st.st_size >= 64 &&
                       st.st_size <= 512 * 1024 * 1024;
    void *mapped =
        valid ? mmap(nullptr, static_cast<size_t>(st.st_size), PROT_READ, MAP_PRIVATE, fd, 0)
              : MAP_FAILED;
    close(fd);
    if (mapped == MAP_FAILED) return Fail(error, "cannot map image");

    mapping_ = mapped;
    mapped_size_ = static_cast<size_t>(st.st_size);
    const ByteSpan all{static_cast<const uint8_t *>(mapped), mapped_size_};
    if (delimiter == std::string_view::npos) {
        bytes_ = all;
        return true;
    }

    const std::string_view wanted = full.substr(delimiter + 2);
    const size_t stop = mapped_size_ > 65557 ? mapped_size_ - 65557 : 0;
    ByteSpan directory{};
    uint16_t entry_count = 0;
    bool found_eocd = false;
    for (size_t pos = mapped_size_ - 22;; --pos) {
        uint32_t signature = 0;
        uint16_t disk = 1, cd_disk = 1, disk_entries = 0, comment_len = 0;
        uint32_t cd_size = 0, cd_offset = 0;
        if (all.read(pos, signature) && signature == 0x06054b50 &&
            all.read(pos + 20, comment_len) && pos + 22 + comment_len == mapped_size_) {
            all.read(pos + 4, disk);
            all.read(pos + 6, cd_disk);
            all.read(pos + 8, disk_entries);
            all.read(pos + 10, entry_count);
            all.read(pos + 12, cd_size);
            all.read(pos + 16, cd_offset);
            if (disk || cd_disk || disk_entries != entry_count || entry_count == 0xffff ||
                !all.contains(cd_offset, cd_size) || uint64_t(cd_offset) + cd_size > pos) {
                return Fail(error, "unsupported ZIP central directory");
            }
            directory = all.slice(cd_offset, cd_size);
            found_eocd = true;
            break;
        }
        if (pos == stop) break;
    }
    if (!found_eocd) return Fail(error, "ZIP end-of-central-directory not found");

    size_t pos = 0;
    unsigned matches = 0;
    for (unsigned i = 0; i < entry_count; ++i) {
        uint32_t sig = 0, comp = 0, uncomp = 0, local_off = 0;
        uint16_t flags = 0, method = 0, name_len = 0, extra_len = 0, comment_len = 0, disk = 0;
        if (!directory.contains(pos, 46) || !directory.read(pos, sig) || sig != 0x02014b50) {
            return Fail(error, "invalid ZIP central directory entry");
        }
        directory.read(pos + 8, flags);
        directory.read(pos + 10, method);
        directory.read(pos + 20, comp);
        directory.read(pos + 24, uncomp);
        directory.read(pos + 28, name_len);
        directory.read(pos + 30, extra_len);
        directory.read(pos + 32, comment_len);
        directory.read(pos + 34, disk);
        directory.read(pos + 42, local_off);
        const size_t entry_len = size_t{46} + name_len + extra_len + comment_len;
        if (!directory.contains(pos, entry_len)) return Fail(error, "ZIP entry out of bounds");

        const std::string_view name(reinterpret_cast<const char *>(directory.data + pos + 46),
                                    name_len);
        if (name == wanted) {
            uint32_t local_sig = 0;
            uint16_t local_flags = 0, local_method = 0, local_name = 0, local_extra = 0;
            if (disk || method != 0 || (flags & 1) || comp != uncomp || !uncomp ||
                uncomp > 128 * 1024 * 1024 || !all.contains(local_off, 30) ||
                !all.read(local_off, local_sig) || local_sig != 0x04034b50) {
                return Fail(error, "APK native library must be an unencrypted STORED entry");
            }
            all.read(uint64_t(local_off) + 6, local_flags);
            all.read(uint64_t(local_off) + 8, local_method);
            all.read(uint64_t(local_off) + 26, local_name);
            all.read(uint64_t(local_off) + 28, local_extra);
            const uint64_t data_start = uint64_t(local_off) + 30 + local_name + local_extra;
            if (local_method != method || local_flags != flags || local_name != name_len ||
                !all.contains(uint64_t(local_off) + 30, local_name) ||
                memcmp(all.data + local_off + 30, name.data(), name_len) != 0 ||
                !all.contains(data_start, uncomp)) {
                return Fail(error, "invalid APK local ZIP header");
            }
            bytes_ = all.slice(data_start, uncomp);
            ++matches;
        }
        pos += entry_len;
    }
    return (pos == directory.size && matches == 1) ||
           Fail(error, "APK native entry missing or ambiguous");
}

bool ElfImage::parse(ByteSpan bytes, Error &error, bool miniature) {
    bytes_ = bytes;
    loads.clear();
    symbols.clear();
    relocs.clear();
    imports.clear();
    sections_.clear();

    Elf64_Ehdr h{};
    if (!bytes.read(0, h) || memcmp(h.e_ident, "\177ELF\2\1\1", 7) != 0 ||
        h.e_machine != EM_AARCH64 || h.e_ehsize != sizeof(h) ||
        h.e_shentsize != sizeof(Elf64_Shdr) || !h.e_shnum || h.e_shnum > 4096 ||
        h.e_shstrndx >= h.e_shnum ||
        !bytes.contains(h.e_shoff, uint64_t(h.e_shnum) * sizeof(Elf64_Shdr)) ||
        (!miniature && h.e_type != ET_DYN) || h.e_phnum > 128 ||
        (h.e_phnum && (h.e_phentsize != sizeof(Elf64_Phdr) ||
                       !bytes.contains(h.e_phoff, uint64_t(h.e_phnum) * sizeof(Elf64_Phdr))))) {
        return Fail(error, "invalid AArch64 ELF headers");
    }

    for (unsigned i = 0; i < h.e_phnum; ++i) {
        Elf64_Phdr ph{};
        bytes.read(h.e_phoff + uint64_t(i) * sizeof(ph), ph);
        if (ph.p_type != PT_LOAD) continue;
        if (ph.p_filesz > ph.p_memsz || ph.p_vaddr > UINTPTR_MAX - ph.p_memsz ||
            !bytes.contains(ph.p_offset, ph.p_filesz)) {
            return Fail(error, "ELF PT_LOAD segment out of bounds");
        }
        loads.push_back(ph);
    }

    for (unsigned i = 0; i < h.e_shnum; ++i) {
        Elf64_Shdr sh{};
        bytes.read(h.e_shoff + uint64_t(i) * sizeof(sh), sh);
        if (sh.sh_type != SHT_NOBITS && !bytes.contains(sh.sh_offset, sh.sh_size)) {
            return Fail(error, "ELF section out of bounds");
        }
        sections_.push_back(sh);
    }

    const auto &shstr = sections_[h.e_shstrndx];
    section_names_ = bytes.slice(shstr.sh_offset, shstr.sh_size);
    if (!section_names_.size) return Fail(error, "missing ELF section string table");

    for (const auto &sh : sections_) {
        if (sh.sh_type != SHT_SYMTAB && sh.sh_type != SHT_DYNSYM && sh.sh_type != SHT_RELA) {
            continue;
        }
        if (sh.sh_link >= sections_.size()) return Fail(error, "invalid ELF section link");

        if (sh.sh_type == SHT_RELA) {
            if (sh.sh_entsize != sizeof(Elf64_Rela) || sh.sh_size % sizeof(Elf64_Rela) ||
                sh.sh_size / sizeof(Elf64_Rela) > 1000000) {
                return Fail(error, "invalid ELF relocation table");
            }
            const auto &syms = sections_[sh.sh_link];
            if (syms.sh_link >= sections_.size() || syms.sh_entsize != sizeof(Elf64_Sym)) {
                return Fail(error, "invalid relocation symbol table");
            }
            const auto &str = sections_[syms.sh_link];
            const ByteSpan strings = bytes.slice(str.sh_offset, str.sh_size);
            for (size_t off = 0; off < sh.sh_size; off += sizeof(Elf64_Rela)) {
                Elf64_Rela r{};
                bytes.read(sh.sh_offset + off, r);
                const auto type = ELF64_R_TYPE(r.r_info);
                if (type == R_AARCH64_RELATIVE) {
                    if (r.r_addend < 0 || !contains(r.r_offset, 8, PF_R) ||
                        !relocs.emplace(r.r_offset, static_cast<uintptr_t>(r.r_addend)).second) {
                        return Fail(error, "invalid or duplicate RELATIVE relocation");
                    }
                } else if (type == R_AARCH64_JUMP_SLOT) {
                    const uint64_t idx = ELF64_R_SYM(r.r_info);
                    Elf64_Sym sym{};
                    if (idx >= syms.sh_size / sizeof(sym) || !contains(r.r_offset, 8, PF_R) ||
                        !bytes.read(syms.sh_offset + idx * sizeof(sym), sym)) {
                        return Fail(error, "import relocation symbol out of bounds");
                    }
                    const auto name = StringAt(strings, sym.st_name);
                    if (name.empty() || !imports.emplace(r.r_offset, name).second) {
                        return Fail(error, "invalid or duplicate JUMP_SLOT import");
                    }
                }
            }
        } else {
            if (sh.sh_entsize != sizeof(Elf64_Sym) || sh.sh_size % sizeof(Elf64_Sym) ||
                sh.sh_size / sizeof(Elf64_Sym) > 300000) {
                return Fail(error, "invalid ELF symbol table");
            }
            const auto &str = sections_[sh.sh_link];
            const ByteSpan strings = bytes.slice(str.sh_offset, str.sh_size);
            for (size_t off = 0; off < sh.sh_size; off += sizeof(Elf64_Sym)) {
                Elf64_Sym sym{};
                bytes.read(sh.sh_offset + off, sym);
                if (!sym.st_name || sym.st_shndx == SHN_UNDEF) continue;
                const auto name = StringAt(strings, sym.st_name);
                if (name.empty()) return Fail(error, "invalid ELF symbol name");
                symbols.push_back({name, static_cast<uintptr_t>(sym.st_value),
                                   static_cast<size_t>(sym.st_size),
                                   static_cast<uint8_t>(ELF64_ST_TYPE(sym.st_info))});
            }
        }
    }
    return true;
}

ByteSpan ElfImage::section(std::string_view name) const {
    ByteSpan result{};
    unsigned matches = 0;
    for (const auto &sh : sections_) {
        if (StringAt(section_names_, sh.sh_name) == name) {
            if (sh.sh_type == SHT_NOBITS) return {};
            result = bytes_.slice(sh.sh_offset, sh.sh_size);
            ++matches;
        }
    }
    return matches == 1 ? result : ByteSpan{};
}

ByteSpan ElfImage::at(uintptr_t rva, size_t size, unsigned flags) const {
    for (const auto &ph : loads) {
        if ((ph.p_flags & flags) == flags && rva >= ph.p_vaddr &&
            rva - ph.p_vaddr <= ph.p_filesz && size <= ph.p_filesz - (rva - ph.p_vaddr)) {
            return bytes_.slice(ph.p_offset + (rva - ph.p_vaddr), size);
        }
    }
    return {};
}

bool ElfImage::contains(uintptr_t rva, size_t size, unsigned flags, unsigned forbidden) const {
    for (const auto &ph : loads) {
        if ((ph.p_flags & flags) == flags && !(ph.p_flags & forbidden) && rva >= ph.p_vaddr &&
            rva - ph.p_vaddr <= ph.p_memsz && size <= ph.p_memsz - (rva - ph.p_vaddr)) {
            return true;
        }
    }
    return false;
}

bool ElfImage::relative(uintptr_t rva, uintptr_t &out) const {
    auto it = relocs.find(rva);
    if (it != relocs.end()) {
        out = it->second;
        return true;
    }
    uint64_t raw = 0;
    if (!word(rva, raw)) return false;
    out = static_cast<uintptr_t>(raw);
    return true;
}

uint32_t ElfImage::instruction(uintptr_t rva) const {
    uint32_t insn = 0;
    at(rva, 4, PF_R | PF_X).read(0, insn);
    return insn;
}

bool ElfImage::computeIdentity(ImageIdentity &out, Error &error) const {
    out = {};
    if (loads.empty() || loads.size() > 8) return Fail(error, "unsupported PT_LOAD segment count");
    Sha256 hash;
    unsigned ro_count = 0;
    for (const auto &seg : loads) {
        out.loads[out.count++] = seg;
        // Hash pure read-only PT_LOAD segments (PF_R only) rather than PF_X so co-existing
        // inline hooks in .text (e.g. from other LSPosed modules) do not invalidate image identity.
        if ((seg.p_flags & (PF_R | PF_W | PF_X)) != PF_R) continue;
        const auto bytes = at(seg.p_vaddr, seg.p_filesz, PF_R);
        if (!bytes.size) return Fail(error, "unreadable read-only segment");
        hash.update(bytes.data, bytes.size);
        ++ro_count;
    }
    hash.finish(out.ro_digest);
    return ro_count > 0 || Fail(error, "missing read-only segment");
}

bool ElfImage::capturePrefix(uintptr_t rva, HookTarget &out, Error &error) const {
    const auto code = at(rva, sizeof(out.prefix), PF_R | PF_X);
    if (!rva || (rva % 4) != 0 || !code.size) {
        return Fail(error, "resolved hook target outside executable segment");
    }
    out.rva = rva;
    memcpy(out.prefix, code.data, sizeof(out.prefix));
    return true;
}

bool MiniDebugTable::parse(const ElfImage &source, Error &error) {
    const ByteSpan compressed = source.section(".gnu_debugdata");
    constexpr size_t kMaxOutput = 16 * 1024 * 1024;
    if (!compressed.size || compressed.size > kMaxOutput) {
        return Fail(error, "missing or oversized .gnu_debugdata");
    }
    buffer_.reset(new (std::nothrow) uint8_t[kMaxOutput]);
    if (!buffer_) return Fail(error, "out of memory allocating .gnu_debugdata buffer");

    static std::once_flag crc_once;
    std::call_once(crc_once, [] {
        xz_crc32_init();
        xz_crc64_init();
    });
    xz_dec *decoder = xz_dec_init(XZ_SINGLE, 0);
    if (!decoder) return Fail(error, "failed to initialize XZ decoder");
    xz_buf stream{compressed.data, 0, compressed.size, buffer_.get(), 0, kMaxOutput};
    const xz_ret status = xz_dec_run(decoder, &stream);
    xz_dec_end(decoder);

    const size_t trailing = compressed.size - stream.in_pos;
    if (status != XZ_STREAM_END || trailing > 3 ||
        std::any_of(compressed.data + stream.in_pos, compressed.data + compressed.size,
                    [](uint8_t byte) { return byte != 0; })) {
        return Fail(error, "invalid .gnu_debugdata XZ stream (%d)", static_cast<int>(status));
    }
    if (!elf.parse({buffer_.get(), stream.out_pos}, error, true)) return false;
    for (const auto &sym : elf.symbols) {
        if (sym.type == STT_FUNC &&
            !source.at(sym.rva, std::max(sym.size, size_t{4}), PF_R | PF_X).size) {
            return Fail(error, "mini-debug function lies outside executable segments");
        }
    }
    return true;
}

std::vector<Symbol> MiniDebugTable::findExact(std::string_view name, size_t min_size) const {
    std::vector<Symbol> out;
    for (const auto &sym : elf.symbols) {
        if (sym.type == STT_FUNC && sym.name == name && sym.size >= min_size) {
            out.push_back(sym);
        }
    }
    return out;
}

bool MiniDebugTable::findUniqueExact(std::string_view name, Symbol &out, Error &error,
                                     size_t min_size) const {
    const auto matches = findExact(name, min_size);
    if (matches.size() != 1) {
        return Fail(error, "%.*s: expected 1 symbol candidate, found %zu",
                    static_cast<int>(name.size()), name.data(), matches.size());
    }
    out = matches[0];
    return true;
}

std::vector<Symbol> MiniDebugTable::findByParts(std::initializer_list<std::string_view> parts,
                                                size_t min_size) const {
    std::vector<Symbol> out;
    for (const auto &sym : elf.symbols) {
        if (sym.type == STT_FUNC && sym.size >= min_size && HasAllParts(sym.name, parts)) {
            out.push_back(sym);
        }
    }
    return out;
}

bool MiniDebugTable::findUniqueByParts(std::initializer_list<std::string_view> parts, Symbol &out,
                                       Error &error, const char *label, size_t min_size) const {
    const auto matches = findByParts(parts, min_size);
    if (matches.size() != 1) {
        return Fail(error, "%s: expected 1 symbol candidate, found %zu", label, matches.size());
    }
    out = matches[0];
    return true;
}

namespace aarch64 {

bool BranchTarget(uint32_t word, uintptr_t pc, uintptr_t &target) {
    if (!IsBl(word) && !IsB(word)) return false;
    const int64_t dest = static_cast<int64_t>(pc) + SignExtend(word & 0x3ffffff, 26) * 4;
    if (dest < 0) return false;
    target = static_cast<uintptr_t>(dest);
    return true;
}

bool CondBranchTarget(uint32_t word, uintptr_t pc, uint32_t cond, uintptr_t &target) {
    if ((word & 0xff00001fu) != (0x54000000u | (cond & 0xfu))) return false;
    const int64_t dest = static_cast<int64_t>(pc) + SignExtend((word >> 5) & 0x7ffffu, 19) * 4;
    if (dest < 0) return false;
    target = static_cast<uintptr_t>(dest);
    return true;
}

bool TbzTarget(uint32_t word, uintptr_t pc, unsigned reg, unsigned bit, uintptr_t &target) {
    if (reg > 31u || bit > 63u) return false;
    const uint32_t b5 = (bit >> 5) & 1u;
    const uint32_t b40 = bit & 0x1fu;
    const uint32_t expected = (b5 << 31) | 0x36000000u | (b40 << 19) | (reg & 31u);
    if ((word & 0xfff8001fu) != expected) return false;
    const int64_t dest = static_cast<int64_t>(pc) + SignExtend((word >> 5) & 0x3fffu, 14) * 4;
    if (dest < 0) return false;
    target = static_cast<uintptr_t>(dest);
    return true;
}

bool TbnzTarget(uint32_t word, uintptr_t pc, unsigned reg, unsigned bit, uintptr_t &target) {
    if (reg > 31u || bit > 63u) return false;
    const uint32_t b5 = (bit >> 5) & 1u;
    const uint32_t b40 = bit & 0x1fu;
    const uint32_t expected = (b5 << 31) | 0x37000000u | (b40 << 19) | (reg & 31u);
    if ((word & 0xfff8001fu) != expected) return false;
    const int64_t dest = static_cast<int64_t>(pc) + SignExtend((word >> 5) & 0x3fffu, 14) * 4;
    if (dest < 0) return false;
    target = static_cast<uintptr_t>(dest);
    return true;
}

bool CbzTarget(uint32_t word, uintptr_t pc, unsigned reg, bool is64, uintptr_t &target) {
    if (reg > 31u) return false;
    const uint32_t expected = (is64 ? 0xb4000000u : 0x34000000u) | (reg & 31u);
    if ((word & 0xff00001fu) != expected) return false;
    const int64_t dest = static_cast<int64_t>(pc) + SignExtend((word >> 5) & 0x7ffffu, 19) * 4;
    if (dest < 0) return false;
    target = static_cast<uintptr_t>(dest);
    return true;
}

bool Ldr64(uint32_t word, unsigned target_reg, unsigned base_reg, uint32_t &offset) {
    if ((word & 0xffc003ff) != (0xf9400000u | (base_reg << 5) | target_reg)) return false;
    offset = ((word >> 10) & 0xfff) * 8;
    return true;
}

bool Unscaled(uint32_t word, uint32_t opcode, unsigned target_reg, unsigned base_reg, int &offset) {
    if ((word & 0xffe00c00u) != opcode || (word & 31u) != target_reg ||
        ((word >> 5) & 31u) != base_reg) {
        return false;
    }
    offset = static_cast<int>(SignExtend((word >> 12) & 0x1ffu, 9));
    return true;
}

bool AddressPair(uint32_t first, uint32_t second, uintptr_t pc, unsigned reg, uintptr_t &target) {
    if ((first & 0x9f00001f) != (0x90000000u | reg) ||
        (second & 0xff8003ff) != (0x91000000u | (reg << 5) | reg)) {
        return false;
    }
    const uint64_t imm21 = ((first >> 29) & 3) | (((first >> 5) & 0x7ffff) << 2);
    const int64_t page =
        static_cast<int64_t>(pc & ~uintptr_t{4095}) + SignExtend(imm21, 21) * 4096;
    if (page < 0) return false;
    const uint64_t add_imm =
        static_cast<uint64_t>((second >> 10) & 0xfff) << ((second & (1u << 22)) ? 12 : 0);
    target = static_cast<uintptr_t>(page) + add_imm;
    return true;
}

bool ImportCall(const ElfImage &elf, uintptr_t pc, std::string_view import_name) {
    uintptr_t stub = 0;
    if (!BranchTarget(elf.instruction(pc), pc, stub)) return false;
    const uint32_t w0 = elf.instruction(stub);
    const uint32_t w1 = elf.instruction(stub + 4);
    const uint32_t w2 = elf.instruction(stub + 8);
    const uint32_t w3 = elf.instruction(stub + 12);
    uint32_t disp = 0;
    uintptr_t got = 0;
    if (!AddressPair(w0, w2, stub, 16, got) || !Ldr64(w1, 17, 16, disp) ||
        disp != ((w2 >> 10) & 0xfff) || w3 != 0xd61f0220u) {
        return false;
    }
    auto it = elf.imports.find(got);
    return it != elf.imports.end() && it->second == import_name;
}

bool FunctionCallsImport(const ElfImage &elf, const Symbol &fn, std::string_view import_name) {
    if (!fn.size || (fn.size % 4) != 0 || !elf.at(fn.rva, fn.size, PF_R | PF_X).size) return false;
    for (size_t off = 0; off < fn.size; off += 4) {
        if (ImportCall(elf, fn.rva + off, import_name)) return true;
    }
    return false;
}

std::set<uintptr_t> FindVtables(const ElfImage &elf, const std::set<uintptr_t> &functions,
                                unsigned slot_index, uint64_t header_flags) {
    std::set<uintptr_t> matches;
    for (const auto &[offset, target] : elf.relocs) {
        uint64_t header = 0;
        if (offset >= slot_index * 8 && functions.count(target) &&
            elf.word(offset - slot_index * 8, header) && header == header_flags) {
            matches.insert(offset - slot_index * 8);
        }
    }
    return matches;
}

} // namespace aarch64

bool RangeInIdentity(const ImageIdentity &identity, uintptr_t rva, size_t size, unsigned flags) {
    for (unsigned i = 0; i < identity.count; ++i) {
        const auto &seg = identity.loads[i];
        if ((seg.p_flags & flags) == flags && rva >= seg.p_vaddr &&
            rva - seg.p_vaddr <= seg.p_memsz && size <= seg.p_memsz - (rva - seg.p_vaddr)) {
            return true;
        }
    }
    return false;
}

bool ValidateLoadedImage(const ImageIdentity &identity, const LoadedImage &loaded, Error &error) {
    if (!loaded.base || !loaded.phdr || !loaded.phnum || loaded.phnum > 128) {
        return Fail(error, "invalid mapped ELF image");
    }
    unsigned load_index = 0;
    for (size_t i = 0; i < loaded.phnum; ++i) {
        const auto &ph = loaded.phdr[i];
        if (ph.p_type != PT_LOAD) continue;
        if (load_index >= identity.count ||
            memcmp(&ph, &identity.loads[load_index], sizeof(ph)) != 0) {
            return Fail(error, "mapped PT_LOAD differs from file");
        }
        ++load_index;
    }
    if (load_index != identity.count) {
        return Fail(error, "mapped PT_LOAD count differs from file");
    }
    Sha256 hash;
    for (unsigned i = 0; i < identity.count; ++i) {
        const auto &seg = identity.loads[i];
        if (seg.p_vaddr > UINTPTR_MAX - loaded.base ||
            seg.p_memsz > UINTPTR_MAX - loaded.base - seg.p_vaddr) {
            return Fail(error, "mapped image address overflow");
        }
        if ((seg.p_flags & (PF_R | PF_W | PF_X)) != PF_R) continue;
        hash.update(reinterpret_cast<const void *>(loaded.base + seg.p_vaddr),
                    static_cast<size_t>(seg.p_filesz));
    }
    char digest[65];
    hash.finish(digest);
    return strcmp(digest, identity.ro_digest) == 0 ||
           Fail(error, "mapped read-only segment digest differs from file");
}

bool ValidateHookTarget(const ImageIdentity &identity, uintptr_t base, const HookTarget &target,
                        Error &error) {
    if (!RangeInIdentity(identity, target.rva, sizeof(target.prefix), PF_R | PF_X)) {
        return Fail(error, "hook target outside executable segment");
    }
    if (memcmp(reinterpret_cast<const void *>(base + target.rva), target.prefix,
               sizeof(target.prefix)) != 0) {
        return Fail(error, "mapped hook target bytes differ from parsed file");
    }
    return true;
}

} // namespace unihook::native::elf
