#include "dart_aot.h"

#include <algorithm>
#include <set>
#include <string_view>
#include <vector>

namespace unihook::native::dart {
namespace {

constexpr uint32_t kDartSnapshotMagic = 0xdcdcf5f5u;

} // namespace

bool ValidateDartSnapshotHeader(const elf::ElfImage &dart_elf, elf::Error &error) {
    std::vector<elf::Symbol> snapshot_syms;
    for (const auto &sym : dart_elf.symbols) {
        if (sym.name == "_kDartSnapshotData" || sym.name == "_kDartVmSnapshotData") {
            snapshot_syms.push_back(sym);
        }
    }
    if (snapshot_syms.size() != 1) {
        return elf::Fail(error, "Dart snapshot data symbol not unique (%zu)", snapshot_syms.size());
    }
    const elf::ByteSpan vm = dart_elf.at(snapshot_syms[0].rva, 256);
    uint32_t magic = 0;
    if (!vm.read(0, magic) || magic != kDartSnapshotMagic) {
        return elf::Fail(error, "invalid Dart VM snapshot magic (%#x)", magic);
    }
    const char *features = reinterpret_cast<const char *>(vm.data + 52);
    const auto *end = static_cast<const char *>(memchr(features, 0, vm.size - 52));
    if (!end || std::string_view(features, static_cast<size_t>(end - features))
                        .find("arm64 android compressed-pointers") == std::string_view::npos) {
        return elf::Fail(error, "unsupported Dart VM snapshot features");
    }
    return true;
}

bool ResolveDartVmAbi(const elf::ElfImage &dart_elf, const elf::MiniDebugTable &debug,
                      DartVmAbi &out, elf::Error &error) {
    out = {};

    // 1. Validate Dart VM snapshot magic & arm64 compressed-pointers feature string.
    if (!ValidateDartSnapshotHeader(dart_elf, error)) {
        return false;
    }

    // 2. Dynamically extract OneByteString CID and String.length tagged offset from _StringBase.==.
    // Pattern:
    //   ldur xR, [xB, #-1]            ; header load (0xf85ff000 mask 0xfffffc00)
    //   ubfx xR, xR, #12, #20         ; CID extraction (0xd34c7c00 mask 0xfffffc00)
    //   sub  xT, xR, #kOneByteCid     ; 0xd1000000
    //   cmp  xT, #1                   ; 0xf100041f (OneByteString..TwoByteString)
    //   ...
    //   ldur w?, [x?, #len_off]       ; tagged offset (7)
    DartMethod str_eq{dart_elf};
    if (!ResolveDartMethod(dart_elf, debug, "_StringBase.==", str_eq, error)) {
        return false;
    }
    std::set<uint32_t> cid_candidates;
    std::set<uint32_t> len_candidates;
    for (size_t i = 0; i + 6 < str_eq.count(); ++i) {
        const uint32_t w0 = str_eq[i];
        const uint32_t w1 = str_eq[i + 1];
        const uint32_t w2 = str_eq[i + 2];
        const uint32_t w3 = str_eq[i + 3];
        if ((w0 & 0xfffffc00u) != 0xf85ff000u) continue;
        const unsigned hdr_reg = w0 & 31u;
        if ((w1 & 0xfffffc00u) != 0xd34c7c00u || (w1 & 31u) != hdr_reg ||
            ((w1 >> 5) & 31u) != hdr_reg) {
            continue;
        }
        if ((w2 & 0xffc00000u) != 0xd1000000u || ((w2 >> 5) & 31u) != hdr_reg) continue;
        const unsigned tmp_reg = w2 & 31u;
        const uint32_t cid = (w2 >> 10) & 0xfffu;
        if ((w3 & 0xffc0001fu) != 0xf100001fu || ((w3 >> 5) & 31u) != tmp_reg ||
            ((w3 >> 10) & 0xfffu) != 1u) {
            continue;
        }
        cid_candidates.insert(cid);
        for (size_t j = i + 4; j < std::min(str_eq.count(), i + 10); ++j) {
            const uint32_t wj = str_eq[j];
            if ((wj & 0xffe00c00u) == kLdurW) {
                int imm = static_cast<int>((wj >> 12) & 0x1ffu);
                if (imm & 0x100) imm -= 0x200;
                if (imm > 0 && (imm % 4) == 3 && imm < 64) {
                    len_candidates.insert(static_cast<uint32_t>(imm));
                }
            }
        }
    }
    if (cid_candidates.size() != 1 || len_candidates.size() != 1) {
        return elf::Fail(error, "Dart OneByteString ABI resolution failed (cids=%zu lens=%zu)",
                         cid_candidates.size(), len_candidates.size());
    }
    out.one_byte_string_cid = *cid_candidates.begin();
    out.string_length_offset = *len_candidates.begin();
    out.string_data_offset = out.string_length_offset + 8; // 8-byte aligned payload after length/hash
    out.closure_entry_offset = 0x1fu; // Dart 3.x arm64 compressed-pointers Closure::entry_point_
    return true;
}

bool ResolveDartMethod(const elf::ElfImage &dart_elf, const elf::MiniDebugTable &debug,
                       const char *name, DartMethod &out, elf::Error &error, size_t min_size,
                       bool require_standard_frame) {
    if (!debug.findUniqueExact(name, out.symbol, error, min_size) || !out.valid()) {
        return elf::Fail(error, "invalid Dart method: %s", name);
    }
    if (require_standard_frame && !out.hasStandardFrame()) {
        return elf::Fail(error, "unsupported Dart frame prologue: %s", name);
    }
    (void)dart_elf;
    return true;
}

uint32_t FindAllocationCid(const elf::ElfImage &dart_elf, uintptr_t stub_rva) {
    const uint32_t a = dart_elf.instruction(stub_rva);
    const uint32_t b = dart_elf.instruction(stub_rva + 4);
    const uint32_t c = dart_elf.instruction(stub_rva + 8);
    if ((a & 0xffe0001fu) != 0xd2800002u || (b & 0xffe0001fu) != 0xf2a00002u ||
        (c & 0xfc000000u) != 0x14000000u) {
        return 0;
    }
    const uint32_t tag = ((a >> 5) & 0xffffu) | (((b >> 5) & 0xffffu) << 16);
    return (tag >> 12) & 0xfffffu;
}

bool FindUniqueTaggedOffset(const DartMethod &method, uint32_t opcode, unsigned target_reg,
                            unsigned base_reg, uint32_t &out_offset, elf::Error &error,
                            const char *label, size_t max_instructions) {
    std::set<uint32_t> values;
    const size_t limit = std::min(method.count(), max_instructions);
    for (size_t i = 0; i < limit; ++i) {
        int value = 0;
        if (elf::aarch64::Unscaled(method[i], opcode, target_reg, base_reg, value)) {
            if (value < 0 || value > 4095 || (value % 4) != 3) {
                return elf::Fail(error, "%s: invalid tagged Dart field offset %d", label, value);
            }
            values.insert(static_cast<uint32_t>(value));
        }
    }
    if (values.size() != 1) {
        return elf::Fail(error, "%s: expected 1 tagged offset, found %zu", label, values.size());
    }
    out_offset = *values.begin();
    return true;
}

} // namespace unihook::native::dart
