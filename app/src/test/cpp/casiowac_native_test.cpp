#include "../../main/cpp/apps/casiowac/casiowac_resolver.h"

#include <assert.h>
#include <elf.h>
#include <stdint.h>
#include <stdio.h>
#include <string.h>
#include <string>
#include <vector>

using namespace unihook::casiowac;
using namespace unihook::native::elf;

namespace {

uint32_t EncodeB(uintptr_t pc, uintptr_t target, bool link) {
    const int64_t diff = static_cast<int64_t>(target) - static_cast<int64_t>(pc);
    assert((diff % 4) == 0);
    const uint32_t imm26 = static_cast<uint32_t>((diff / 4) & 0x3ffffff);
    return (link ? 0x94000000u : 0x14000000u) | imm26;
}

uint32_t EncodeBCond(uintptr_t pc, uintptr_t target, uint32_t cond) {
    const int64_t diff = static_cast<int64_t>(target) - static_cast<int64_t>(pc);
    assert((diff % 4) == 0);
    const uint32_t imm19 = static_cast<uint32_t>((diff / 4) & 0x7ffffu);
    return 0x54000000u | (imm19 << 5) | (cond & 0xfu);
}

uint32_t EncodeTbzW0Bit4(uintptr_t pc, uintptr_t target) {
    const int64_t diff = static_cast<int64_t>(target) - static_cast<int64_t>(pc);
    assert((diff % 4) == 0);
    const uint32_t imm14 = static_cast<uint32_t>((diff / 4) & 0x3fffu);
    return 0x36200000u | (imm14 << 5);
}

uint32_t EncodeTbnzW0Bit4(uintptr_t pc, uintptr_t target) {
    const int64_t diff = static_cast<int64_t>(target) - static_cast<int64_t>(pc);
    assert((diff % 4) == 0);
    const uint32_t imm14 = static_cast<uint32_t>((diff / 4) & 0x3fffu);
    return 0x37200000u | (imm14 << 5);
}

uint32_t EncodeCbzW(uintptr_t pc, uintptr_t target, unsigned reg) {
    const int64_t diff = static_cast<int64_t>(target) - static_cast<int64_t>(pc);
    assert((diff % 4) == 0);
    const uint32_t imm19 = static_cast<uint32_t>((diff / 4) & 0x7ffffu);
    return 0x34000000u | (imm19 << 5) | (reg & 31u);
}

uint32_t EncodeUnscaled(uint32_t opcode, unsigned rt, unsigned rn, int imm9) {
    return opcode | ((static_cast<uint32_t>(imm9) & 0x1ffu) << 12) | ((rn & 31u) << 5) | (rt & 31u);
}

constexpr uint32_t kNop = 0xd503201fu;
constexpr uint32_t kRet = 0xd65f03c0u;

struct SyntheticLayout {
    static constexpr uintptr_t kRoBase = 0x1000;
    static constexpr size_t kRoSize = 0x1000;
    static constexpr uintptr_t kTextBase = 0x2000;
    static constexpr size_t kTextSize = 0x2000;

    static constexpr uintptr_t kGetInstanceRva = kTextBase + 0x0100;
    static constexpr uintptr_t kGetFromHiveRva = kTextBase + 0x0140;
    static constexpr uintptr_t kIsGuestRva = kTextBase + 0x0200;
    static constexpr uintptr_t kNavOfRva = kTextBase + 0x0300;
    static constexpr uintptr_t kNavPushRva = kTextBase + 0x0340;
    static constexpr uintptr_t kLoginDialogRva = kTextBase + 0x0380;
    static constexpr uintptr_t kTrackActionRva = kTextBase + 0x03c0;
    static constexpr uintptr_t kAllocViewStubRva = kTextBase + 0x0400;
    static constexpr uintptr_t kAllocTransStubRva = kTextBase + 0x0420;
    static constexpr uintptr_t kPageTransCtorRva = kTextBase + 0x0440;
    static constexpr uintptr_t kAllocCtxStubRva = kTextBase + 0x0460;
    static constexpr uintptr_t kIsSportsWatchRva = kTextBase + 0x0480;
    static constexpr uintptr_t kMoveInRva = kTextBase + 0x0500;
    static constexpr uintptr_t kIsConnectingRva = kTextBase + 0x0580;

    static constexpr uintptr_t kNoWatchSiteBase = kTextBase + 0x0800;
    static constexpr uintptr_t kNoWatchReturnRva = kNoWatchSiteBase + 0x40;

    static constexpr uintptr_t kPlusIconSiteBase = kTextBase + 0x0a00;
    static constexpr uintptr_t kPlusIconReturnRva = kPlusIconSiteBase + 0x44;

    static constexpr uintptr_t kTabBarInitBase = kTextBase + 0x0b00;
    static constexpr uintptr_t kTabBarInitReturnRva = kTabBarInitBase + 0x40;

    static constexpr uintptr_t kDecoySiteBase = kTextBase + 0x0c00;
    static constexpr uintptr_t kDecoyReturnRva = kDecoySiteBase + 0x40;

    static constexpr uintptr_t kConnectLabelSiteBase = kTextBase + 0x1500;
    static constexpr uintptr_t kConnectLabelReturnRva = kConnectLabelSiteBase + 0x2c;
    static constexpr uintptr_t kConnectLabelUserOff = 0x13;
};

struct SyntheticOptions {
    bool use_unified_snapshot_symbol = true;
    bool include_snapshot_magic = true;
    uint32_t is_guest_false_insn = 0x9100c2c0u; // add x0, x22, #0x30
    uint32_t is_connecting_false_insn = 0x9100c2c0u;
    bool include_no_watch_site = true;
    bool include_plus_icon_site = true;
    bool include_tab_bar_init_site = true;
    bool include_duplicate_tab_bar_init = false;
    bool include_connect_label_site = true;
    bool include_duplicate_connect_label = false;
    bool include_duplicate_pair = false;
};

void WriteU32(std::vector<uint8_t> &buf, size_t off, uint32_t val) {
    assert(off + 4 <= buf.size());
    memcpy(buf.data() + off, &val, sizeof(val));
}

void EmitIsGuest(std::vector<uint8_t> &img, uintptr_t fn_rva, uint32_t false_insn) {
    const uint32_t body[23] = {
        0xa9bf79fdu,                                           // stp fp, lr, [x15, #-0x10]!
        0xaa0f03fdu,                                           // mov fp, x15
        0xf9402750u,                                           // ldr x16, [x26, #0x48]
        0xeb1001ffu,                                           // cmp x15, x16
        EncodeBCond(fn_rva + 16, fn_rva + 84, /*ls=*/9),       // b.ls overflow
        EncodeUnscaled(0xb8400000u, 0, 1, 0x2f),               // ldur w0, [x1, #0x2f]
        0x8b1c8000u,                                           // add x0, x0, x28, lsl #32
        0x6b16001fu,                                           // cmp w0, w22
        EncodeBCond(fn_rva + 32, fn_rva + 88, /*eq=*/0),       // b.eq null_err
        0xaa0003e1u,                                           // mov x1, x0
        EncodeB(fn_rva + 40, SyntheticLayout::kGetFromHiveRva, true),
        0x6b16001fu,                                           // cmp w0, w22
        0x540000a1u,                                           // b.ne +0x14
        0x910082c0u,                                           // add x0, x22, #0x20 (true)
        0xaa1d03efu,                                           // mov x15, fp
        0xa8c179fdu,                                           // ldp fp, lr, [x15], #0x10
        kRet,                                                  // ret
        false_insn,                                            // add x0, x22, #0x30 (false)
        0xaa1d03efu,                                           // mov x15, fp
        0xa8c179fdu,                                           // ldp fp, lr, [x15], #0x10
        kRet,                                                  // ret
        kNop,                                                  // overflow target (+84)
        kNop,                                                  // null_err target (+88)
    };
    for (size_t i = 0; i < 23; ++i) {
        WriteU32(img, fn_rva + i * 4, body[i]);
    }
}

void EmitMoveIn(std::vector<uint8_t> &img, uintptr_t fn_rva) {
    const uint32_t body[23] = {
        0xa9bf79fdu,                                           // stp fp, lr, [x15, #-0x10]!
        0xaa0f03fdu,                                           // mov fp, x15
        0xd10021efu,                                           // sub x15, x15, #8
        0xf9402750u,                                           // ldr x16, [x26, #0x48]
        0xeb1001ffu,                                           // cmp x15, x16
        EncodeBCond(fn_rva + 20, fn_rva + 84, /*ls=*/9),       // b.ls overflow
        EncodeB(fn_rva + 24, SyntheticLayout::kAllocViewStubRva, true),
        0xaa1603e1u,                                           // mov x1, x22 (NULL)
        EncodeUnscaled(0xf8000000u, 0, 29, -8),                // stur x0, [fp, #-8]
        EncodeB(fn_rva + 36, SyntheticLayout::kAllocTransStubRva, true),
        kNop, kNop, kNop, kNop, kNop, kNop,
        EncodeB(fn_rva + 64, SyntheticLayout::kPageTransCtorRva, true),
        EncodeUnscaled(0xf8400000u, 0, 29, -8),                // ldur x0, [fp, #-8]
        0xaa1d03efu,                                           // mov x15, fp
        0xa8c179fdu,                                           // ldp fp, lr, [x15], #0x10
        kRet,
        kNop,
        kNop,
    };
    for (size_t i = 0; i < 23; ++i) {
        WriteU32(img, fn_rva + i * 4, body[i]);
    }
}

void EmitGetInstancePrefix(std::vector<uint8_t> &img, uintptr_t base, uintptr_t get_instance_rva,
                           uintptr_t is_guest_rva) {
    WriteU32(img, base + 0x00, EncodeB(base + 0x00, get_instance_rva, true));
    WriteU32(img, base + 0x04, 0xaa0003e3u); // mov x3, x0
    WriteU32(img, base + 0x08, kNop);
    WriteU32(img, base + 0x0c, kNop);
    WriteU32(img, base + 0x10, kNop);
    WriteU32(img, base + 0x14, 0xf85ff004u); // ldur x4, [x0, #-1]
    WriteU32(img, base + 0x18, 0xd34c7c84u); // ubfx x4, x4, #12, #20
    for (size_t off = 0x1c; off < 0x3c; off += 4) WriteU32(img, base + off, kNop);
    WriteU32(img, base + 0x3c, EncodeB(base + 0x3c, is_guest_rva, true));
}

void EmitNoWatchSite(std::vector<uint8_t> &img, uintptr_t base, uintptr_t is_guest_rva,
                     uintptr_t move_in_rva, uintptr_t track_action_rva) {
    EmitGetInstancePrefix(img, base, SyntheticLayout::kGetInstanceRva, is_guest_rva);
    const uintptr_t tbz_pc = base + 0x40;
    const uintptr_t dialog_pc = tbz_pc + 0x70;
    const uintptr_t after_pc = dialog_pc + 0x08;

    WriteU32(img, tbz_pc, EncodeTbzW0Bit4(tbz_pc, dialog_pc));
    for (uintptr_t p = tbz_pc + 4; p < dialog_pc; p += 4) WriteU32(img, p, kNop);
    WriteU32(img, tbz_pc + 0x40, EncodeB(tbz_pc + 0x40, track_action_rva, true));
    WriteU32(img, tbz_pc + 0x4c, EncodeB(tbz_pc + 0x4c, SyntheticLayout::kNavOfRva, true));
    WriteU32(img, tbz_pc + 0x50, EncodeUnscaled(0xf8000000u, 0, 29, -0x10));
    WriteU32(img, tbz_pc + 0x54, EncodeB(tbz_pc + 0x54, move_in_rva, true));
    WriteU32(img, dialog_pc - 8, EncodeB(dialog_pc - 8, SyntheticLayout::kNavPushRva, true));
    WriteU32(img, dialog_pc - 4, EncodeB(dialog_pc - 4, after_pc, false));
    WriteU32(img, dialog_pc + 0, kNop);
    WriteU32(img, dialog_pc + 4, EncodeB(dialog_pc + 4, SyntheticLayout::kLoginDialogRva, true));
    WriteU32(img, after_pc, kRet);
}

void EmitPlusIconSite(std::vector<uint8_t> &img, uintptr_t base, uintptr_t is_guest_rva,
                      uintptr_t move_in_rva, uintptr_t track_action_rva) {
    WriteU32(img, base + 0x00, EncodeB(base + 0x00, track_action_rva, true));
    EmitGetInstancePrefix(img, base + 0x04, SyntheticLayout::kGetInstanceRva, is_guest_rva);
    const uintptr_t tbz_pc = base + 0x44;
    const uintptr_t dialog_pc = tbz_pc + 0x3c;
    const uintptr_t after_pc = dialog_pc + 0x10;

    WriteU32(img, tbz_pc, EncodeTbzW0Bit4(tbz_pc, dialog_pc));
    for (uintptr_t p = tbz_pc + 4; p < dialog_pc; p += 4) WriteU32(img, p, kNop);
    WriteU32(img, tbz_pc + 0x14, EncodeB(tbz_pc + 0x14, SyntheticLayout::kNavOfRva, true));
    WriteU32(img, tbz_pc + 0x18, EncodeUnscaled(0xf8000000u, 0, 29, -0x18));
    WriteU32(img, tbz_pc + 0x1c, EncodeB(tbz_pc + 0x1c, move_in_rva, true));
    WriteU32(img, dialog_pc - 8, EncodeB(dialog_pc - 8, SyntheticLayout::kNavPushRva, true));
    WriteU32(img, dialog_pc - 4, EncodeB(dialog_pc - 4, after_pc, false));
    WriteU32(img, dialog_pc + 0x00, kNop);
    WriteU32(img, dialog_pc + 0x04, kNop);
    WriteU32(img, dialog_pc + 0x08, kNop);
    WriteU32(img, dialog_pc + 0x0c,
             EncodeB(dialog_pc + 0x0c, SyntheticLayout::kLoginDialogRva, true));
    WriteU32(img, after_pc, kRet);
}

void EmitTabBarInitSite(std::vector<uint8_t> &img, uintptr_t base, uintptr_t is_guest_rva) {
    EmitGetInstancePrefix(img, base, SyntheticLayout::kGetInstanceRva, is_guest_rva);
    const uintptr_t pc = base + 0x40;
    WriteU32(img, pc + 0, 0xaa0003e1u);                         // mov x1, x0
    WriteU32(img, pc + 4, EncodeUnscaled(0xf8400000u, 0, 29, -8)); // ldur x0, [fp, #-8]
    WriteU32(img, pc + 8, EncodeUnscaled(0xb8000000u, 1, 0, 0x1f)); // stur w1, [x0, #0x1f]
    WriteU32(img, pc + 12, 0xf9403f41u);                        // ldr x1, [x26, #0x78]
    WriteU32(img, pc + 16, 0xf944dc21u);                        // ldr x1, [x1, #0x9b8]
    WriteU32(img, pc + 20, 0x6b16003fu);                        // cmp w1, w22
    WriteU32(img, pc + 24, EncodeBCond(pc + 24, pc + 64, /*eq=*/0)); // b.eq null_err
    WriteU32(img, pc + 28, EncodeUnscaled(0xb8400000u, 2, 1, 0xf3)); // ldur w2, [x1, #0xf3]
    WriteU32(img, pc + 32, 0x8b1c8042u);                        // add x2, x2, x28, lsl #32
}

void EmitIsConnecting(std::vector<uint8_t> &img, uintptr_t fn_rva, uint32_t false_insn) {
    const uint32_t body[23] = {
        0xa9bf79fdu,                                           // stp fp, lr, [x15, #-0x10]!
        0xaa0f03fdu,                                           // mov fp, x15
        0xd10041efu,                                           // sub x15, x15, #0x10
        EncodeUnscaled(0xf8000000u, 1, 29, -8),                // stur x1, [fp, #-8]
        0xf9402750u,                                           // ldr x16, [x26, #0x48]
        0xeb1001ffu,                                           // cmp x15, x16
        EncodeBCond(fn_rva + 24, fn_rva + 88, /*ls=*/9),       // b.ls overflow
        0xd2800021u,                                           // movz x1, #0x1
        EncodeB(fn_rva + 32, SyntheticLayout::kAllocCtxStubRva, true),
        0xaa0003e1u,                                           // mov x1, x0
        EncodeUnscaled(0xf8400000u, 0, 29, -8),                // ldur x0, [fp, #-8]
        EncodeUnscaled(0xf8000000u, 1, 29, -16),               // stur x1, [fp, #-0x10]
        EncodeUnscaled(0xb8000000u, 0, 1, 0xf),                // stur w0, [x1, #0xf]
        EncodeUnscaled(0xb8400000u, 2, 0, 0x9b),               // ldur w2, [x0, #0x9b]
        0x8b1c8042u,                                           // add x2, x2, x28, lsl #32
        0x6b16005fu,                                           // cmp w2, w22
        EncodeBCond(fn_rva + 64, fn_rva + 84, /*ne=*/1),       // b.ne +0x14
        false_insn,                                            // add x0, x22, #0x30 (false)
        0xaa1d03efu,                                           // mov x15, fp
        0xa8c179fdu,                                           // ldp fp, lr, [x15], #0x10
        kRet,                                                  // ret
        kNop,                                                  // ne target (+84)
        kNop,                                                  // overflow target (+88)
    };
    for (size_t i = 0; i < 23; ++i) {
        WriteU32(img, fn_rva + i * 4, body[i]);
    }
}

void EmitConnectStateLabelSite(std::vector<uint8_t> &img, uintptr_t base,
                               uintptr_t is_connecting_rva) {
    const uintptr_t pc = base + 0x2c;
    const uintptr_t skip_target = pc + 0x14c;
    const uintptr_t null_err1 = skip_target + 0x40;
    const uintptr_t null_err2 = skip_target + 0x44;

    WriteU32(img, pc - 0x2c, EncodeUnscaled(0xf8400000u, 3, 29, -8));  // ldur x3, [fp, #-8]
    WriteU32(img, pc - 0x28, EncodeUnscaled(0xb8400000u, 0, 3, 0xf));  // ldur w0, [x3, #0xf]
    WriteU32(img, pc - 0x24, 0x8b1c8000u);                             // add x0, x0, x28, lsl #32
    WriteU32(img, pc - 0x20, EncodeUnscaled(0xb8400000u, 1, 0, 0xb));  // ldur w1, [x0, #0xb]
    WriteU32(img, pc - 0x1c, 0x8b1c8021u);                             // add x1, x1, x28, lsl #32
    WriteU32(img, pc - 0x18, 0x6b16003fu);                             // cmp w1, w22
    WriteU32(img, pc - 0x14, EncodeBCond(pc - 0x14, null_err1, /*eq=*/0));
    WriteU32(img, pc - 0x10, EncodeUnscaled(0xb8400000u, 0, 1, 0xb));  // ldur w0, [x1, #0xb]
    WriteU32(img, pc - 0x0c, 0x8b1c8000u);                             // add x0, x0, x28, lsl #32
    WriteU32(img, pc - 0x08, 0xaa0003e1u);                             // mov x1, x0
    WriteU32(img, pc - 0x04, EncodeB(pc - 0x04, is_connecting_rva, true));
    WriteU32(img, pc + 0x00, EncodeTbnzW0Bit4(pc, skip_target));
    WriteU32(img, pc + 0x04, EncodeUnscaled(0xf8400000u, 3, 29, -8));  // ldur x3, [fp, #-8]
    WriteU32(img, pc + 0x08, EncodeUnscaled(0xb8400000u, 0, 3, 0xf));  // ldur w0, [x3, #0xf]
    WriteU32(img, pc + 0x0c, 0x8b1c8000u);                             // add x0, x0, x28, lsl #32
    WriteU32(img, pc + 0x10, EncodeUnscaled(0xb8400000u, 1, 0, 0x8f)); // ldur w1, [x0, #0x8f]
    WriteU32(img, pc + 0x14, 0x8b1c8021u);                             // add x1, x1, x28, lsl #32
    WriteU32(img, pc + 0x18, 0x6b16003fu);                             // cmp w1, w22
    WriteU32(img, pc + 0x1c, EncodeBCond(pc + 0x1c, skip_target - 8, /*eq=*/0));
    WriteU32(img, pc + 0x20,
             EncodeUnscaled(0xb8400000u, 0, 3,
                            static_cast<int>(SyntheticLayout::kConnectLabelUserOff)));
    WriteU32(img, pc + 0x24, 0x8b1c8000u); // add x0, x0, x28, lsl #32
    WriteU32(img, pc + 0x28, 0x6b16001fu); // cmp w0, w22
    WriteU32(img, pc + 0x2c, EncodeBCond(pc + 0x2c, null_err2, /*eq=*/0));
    WriteU32(img, pc + 0x30, EncodeUnscaled(0xb8400000u, 2, 0, 0xa3)); // ldur w2, [x0, #0xa3]
    WriteU32(img, pc + 0x34, 0x8b1c8042u);                             // add x2, x2, x28, lsl #32
    WriteU32(img, pc + 0x38, EncodeCbzW(pc + 0x38, skip_target - 16, 2));
    WriteU32(img, pc + 0x3c, EncodeB(pc + 0x3c, SyntheticLayout::kIsSportsWatchRva, true));
    WriteU32(img, pc + 0x40, EncodeTbzW0Bit4(pc + 0x40, pc + 0x68));
}

std::vector<uint8_t> BuildSyntheticLibApp(const SyntheticOptions &opts) {
    constexpr size_t kTotalSize = 0x5000;
    std::vector<uint8_t> img(kTotalSize, 0);

    // Populate RO snapshot header at 0x1000.
    if (opts.include_snapshot_magic) {
        WriteU32(img, SyntheticLayout::kRoBase, 0xdcdcf5f5u);
    }
    const char features[] = "product no-dwarf_stack_traces_mode arm64 android compressed-pointers";
    memcpy(img.data() + SyntheticLayout::kRoBase + 52, features, sizeof(features));

    // Populate .text code at 0x2000.
    EmitIsGuest(img, SyntheticLayout::kIsGuestRva, opts.is_guest_false_insn);
    EmitMoveIn(img, SyntheticLayout::kMoveInRva);
    EmitIsConnecting(img, SyntheticLayout::kIsConnectingRva, opts.is_connecting_false_insn);
    if (opts.include_no_watch_site) {
        EmitNoWatchSite(img, SyntheticLayout::kNoWatchSiteBase, SyntheticLayout::kIsGuestRva,
                        SyntheticLayout::kMoveInRva, SyntheticLayout::kTrackActionRva);
    }
    if (opts.include_plus_icon_site) {
        EmitPlusIconSite(img, SyntheticLayout::kPlusIconSiteBase, SyntheticLayout::kIsGuestRva,
                         SyntheticLayout::kMoveInRva, SyntheticLayout::kTrackActionRva);
    }
    if (opts.include_tab_bar_init_site) {
        EmitTabBarInitSite(img, SyntheticLayout::kTabBarInitBase, SyntheticLayout::kIsGuestRva);
    }
    if (opts.include_duplicate_tab_bar_init) {
        EmitTabBarInitSite(img, SyntheticLayout::kTextBase + 0x0e00, SyntheticLayout::kIsGuestRva);
    }
    if (opts.include_connect_label_site) {
        EmitConnectStateLabelSite(img, SyntheticLayout::kConnectLabelSiteBase,
                                  SyntheticLayout::kIsConnectingRva);
    }
    if (opts.include_duplicate_connect_label) {
        EmitConnectStateLabelSite(img, SyntheticLayout::kTextBase + 0x1700,
                                  SyntheticLayout::kIsConnectingRva);
    }

    // Decoy unrelated isGuest() caller (e.g., profile page) that must never match.
    EmitGetInstancePrefix(img, SyntheticLayout::kDecoySiteBase, SyntheticLayout::kGetInstanceRva,
                          SyntheticLayout::kIsGuestRva);
    WriteU32(img, SyntheticLayout::kDecoyReturnRva,
             EncodeTbzW0Bit4(SyntheticLayout::kDecoyReturnRva,
                             SyntheticLayout::kDecoyReturnRva + 0x10));

    if (opts.include_duplicate_pair) {
        constexpr uintptr_t kAltMoveIn = SyntheticLayout::kTextBase + 0x0600;
        EmitMoveIn(img, kAltMoveIn);
        EmitNoWatchSite(img, SyntheticLayout::kTextBase + 0x1000, SyntheticLayout::kIsGuestRva,
                        kAltMoveIn, SyntheticLayout::kTrackActionRva);
        EmitPlusIconSite(img, SyntheticLayout::kTextBase + 0x1200, SyntheticLayout::kIsGuestRva,
                         kAltMoveIn, SyntheticLayout::kTrackActionRva);
    }

    // String tables and dynsym at 0x4000.
    constexpr size_t kDynStrOff = 0x4000;
    const char *sym_name =
        opts.use_unified_snapshot_symbol ? "_kDartSnapshotData" : "_kDartVmSnapshotData";
    const size_t dynstr_size = strlen(sym_name) + 2;
    img[kDynStrOff] = '\0';
    memcpy(img.data() + kDynStrOff + 1, sym_name, strlen(sym_name) + 1);

    constexpr size_t kDynSymOff = 0x4100;
    Elf64_Sym syms[2]{};
    syms[1].st_name = 1;
    syms[1].st_info = ELF64_ST_INFO(STB_GLOBAL, STT_OBJECT);
    syms[1].st_shndx = 1;
    syms[1].st_value = SyntheticLayout::kRoBase;
    syms[1].st_size = 256;
    memcpy(img.data() + kDynSymOff, syms, sizeof(syms));

    constexpr size_t kShStrOff = 0x4200;
    const char shstr[] = "\0.rodata\0.text\0.dynsym\0.dynstr\0.shstrtab\0";
    memcpy(img.data() + kShStrOff, shstr, sizeof(shstr));

    constexpr size_t kPhOff = 0x40;
    Elf64_Phdr phdrs[2]{};
    phdrs[0].p_type = PT_LOAD;
    phdrs[0].p_flags = PF_R;
    phdrs[0].p_offset = SyntheticLayout::kRoBase;
    phdrs[0].p_vaddr = SyntheticLayout::kRoBase;
    phdrs[0].p_paddr = SyntheticLayout::kRoBase;
    phdrs[0].p_filesz = SyntheticLayout::kRoSize;
    phdrs[0].p_memsz = SyntheticLayout::kRoSize;
    phdrs[0].p_align = 0x1000;

    phdrs[1].p_type = PT_LOAD;
    phdrs[1].p_flags = PF_R | PF_X;
    phdrs[1].p_offset = SyntheticLayout::kTextBase;
    phdrs[1].p_vaddr = SyntheticLayout::kTextBase;
    phdrs[1].p_paddr = SyntheticLayout::kTextBase;
    phdrs[1].p_filesz = SyntheticLayout::kTextSize;
    phdrs[1].p_memsz = SyntheticLayout::kTextSize;
    phdrs[1].p_align = 0x1000;
    memcpy(img.data() + kPhOff, phdrs, sizeof(phdrs));

    constexpr size_t kShOff = 0x4300;
    Elf64_Shdr shdrs[6]{};
    shdrs[1].sh_name = 1; // .rodata
    shdrs[1].sh_type = SHT_PROGBITS;
    shdrs[1].sh_flags = SHF_ALLOC;
    shdrs[1].sh_addr = SyntheticLayout::kRoBase;
    shdrs[1].sh_offset = SyntheticLayout::kRoBase;
    shdrs[1].sh_size = SyntheticLayout::kRoSize;

    shdrs[2].sh_name = 9; // .text
    shdrs[2].sh_type = SHT_PROGBITS;
    shdrs[2].sh_flags = SHF_ALLOC | SHF_EXECINSTR;
    shdrs[2].sh_addr = SyntheticLayout::kTextBase;
    shdrs[2].sh_offset = SyntheticLayout::kTextBase;
    shdrs[2].sh_size = SyntheticLayout::kTextSize;

    shdrs[3].sh_name = 15; // .dynsym
    shdrs[3].sh_type = SHT_DYNSYM;
    shdrs[3].sh_offset = kDynSymOff;
    shdrs[3].sh_size = sizeof(syms);
    shdrs[3].sh_link = 4;
    shdrs[3].sh_entsize = sizeof(Elf64_Sym);

    shdrs[4].sh_name = 23; // .dynstr
    shdrs[4].sh_type = SHT_STRTAB;
    shdrs[4].sh_offset = kDynStrOff;
    shdrs[4].sh_size = dynstr_size;

    shdrs[5].sh_name = 31; // .shstrtab
    shdrs[5].sh_type = SHT_STRTAB;
    shdrs[5].sh_offset = kShStrOff;
    shdrs[5].sh_size = sizeof(shstr);
    memcpy(img.data() + kShOff, shdrs, sizeof(shdrs));

    Elf64_Ehdr ehdr{};
    memcpy(ehdr.e_ident, "\177ELF\2\1\1", 7);
    ehdr.e_type = ET_DYN;
    ehdr.e_machine = EM_AARCH64;
    ehdr.e_version = EV_CURRENT;
    ehdr.e_phoff = kPhOff;
    ehdr.e_shoff = kShOff;
    ehdr.e_ehsize = sizeof(Elf64_Ehdr);
    ehdr.e_phentsize = sizeof(Elf64_Phdr);
    ehdr.e_phnum = 2;
    ehdr.e_shentsize = sizeof(Elf64_Shdr);
    ehdr.e_shnum = 6;
    ehdr.e_shstrndx = 5;
    memcpy(img.data(), &ehdr, sizeof(ehdr));

    return img;
}

void TestSyntheticHappyPathAndLoadedValidation() {
    auto img = BuildSyntheticLibApp({});
    CasioWacProfile profile{};
    Error error{};
    if (!ResolveCasioWacProfileFromBytes({img.data(), img.size()}, profile, error)) {
        fprintf(stderr, "ResolveCasioWacProfileFromBytes failed: %s\n", error.message);
        assert(false);
    }
    assert(profile.is_guest.rva == SyntheticLayout::kIsGuestRva);
    assert(profile.is_connecting.rva == SyntheticLayout::kIsConnectingRva);
    assert(profile.sites[0].return_rva == SyntheticLayout::kNoWatchReturnRva);
    assert(profile.sites[1].return_rva == SyntheticLayout::kPlusIconReturnRva);
    assert(profile.tab_bar_init.return_rva == SyntheticLayout::kTabBarInitReturnRva);
    assert(profile.connect_state_label.return_rva == SyntheticLayout::kConnectLabelReturnRva);
    assert(profile.connect_state_label.user_field_off == SyntheticLayout::kConnectLabelUserOff);
    assert(profile.move_in_rva == SyntheticLayout::kMoveInRva);
    assert(profile.login_dialog_rva == SyntheticLayout::kLoginDialogRva);
    assert(profile.track_action_rva == SyntheticLayout::kTrackActionRva);

    const uintptr_t fake_base = reinterpret_cast<uintptr_t>(img.data());
    assert(MatchesAddWatchReturnAddress(profile, fake_base,
                                        fake_base + SyntheticLayout::kNoWatchReturnRva));
    assert(MatchesAddWatchReturnAddress(profile, fake_base,
                                        fake_base + SyntheticLayout::kPlusIconReturnRva));
    assert(MatchesAddWatchReturnAddress(profile, fake_base,
                                        fake_base + SyntheticLayout::kTabBarInitReturnRva));
    assert(!MatchesAddWatchReturnAddress(profile, fake_base,
                                         fake_base + SyntheticLayout::kDecoyReturnRva));
    assert(!MatchesAddWatchReturnAddress(profile, fake_base, 0));

    // Validate against live mapped buffer.
    const auto *phdrs = reinterpret_cast<const Elf64_Phdr *>(img.data() + 0x40);
    const LoadedImage loaded{fake_base, phdrs, 2};
    error = {};
    assert(ValidateLoadedCasioWacProfile(profile, loaded, error));

    // Mutate TabNavigationBar::initState return word -> must fail closed.
    const uint32_t saved_tab_word = profile.tab_bar_init.first_word;
    WriteU32(img, SyntheticLayout::kTabBarInitReturnRva, kNop);
    error = {};
    assert(!ValidateLoadedCasioWacProfile(profile, loaded, error));
    WriteU32(img, SyntheticLayout::kTabBarInitReturnRva, saved_tab_word);

    // Mutate detail_connect_state tbnz word -> must fail closed.
    const uint32_t saved_connect_word = profile.connect_state_label.tbnz_word;
    WriteU32(img, SyntheticLayout::kConnectLabelReturnRva, kNop);
    error = {};
    assert(!ValidateLoadedCasioWacProfile(profile, loaded, error));
    WriteU32(img, SyntheticLayout::kConnectLabelReturnRva, saved_connect_word);

    // Mutate one tbz instruction in memory -> must fail closed.
    WriteU32(img, SyntheticLayout::kPlusIconReturnRva, kNop);
    error = {};
    assert(!ValidateLoadedCasioWacProfile(profile, loaded, error));

    // Legacy Dart 3.x _kDartVmSnapshotData symbol also resolves cleanly.
    SyntheticOptions legacy_opts{};
    legacy_opts.use_unified_snapshot_symbol = false;
    auto legacy_img = BuildSyntheticLibApp(legacy_opts);
    CasioWacProfile legacy_profile{};
    error = {};
    assert(ResolveCasioWacProfileFromBytes({legacy_img.data(), legacy_img.size()}, legacy_profile,
                                           error));
    assert(legacy_profile.is_guest.rva == SyntheticLayout::kIsGuestRva);
}

void TestSyntheticFailClosedCases() {
    // 1. Bad Dart snapshot magic -> rejected.
    {
        SyntheticOptions opts{};
        opts.include_snapshot_magic = false;
        auto img = BuildSyntheticLibApp(opts);
        CasioWacProfile profile{};
        Error error{};
        assert(!ResolveCasioWacProfileFromBytes({img.data(), img.size()}, profile, error));
    }

    // 2. Changed Dart `false` offset (#0x38 instead of #0x30) -> rejected.
    {
        SyntheticOptions opts{};
        opts.is_guest_false_insn = 0x9100e2c0u; // add x0, x22, #0x38
        auto img = BuildSyntheticLibApp(opts);
        CasioWacProfile profile{};
        Error error{};
        assert(!ResolveCasioWacProfileFromBytes({img.data(), img.size()}, profile, error));
    }

    // 3. Only one add-watch site present -> rejected.
    {
        SyntheticOptions opts{};
        opts.include_plus_icon_site = false;
        auto img = BuildSyntheticLibApp(opts);
        CasioWacProfile profile{};
        Error error{};
        assert(!ResolveCasioWacProfileFromBytes({img.data(), img.size()}, profile, error));
    }

    // 4. Ambiguous duplicate add-watch pair -> rejected.
    {
        SyntheticOptions opts{};
        opts.include_duplicate_pair = true;
        auto img = BuildSyntheticLibApp(opts);
        CasioWacProfile profile{};
        Error error{};
        assert(!ResolveCasioWacProfileFromBytes({img.data(), img.size()}, profile, error));
    }

    // 5. Missing TabNavigationBar::initState site -> rejected.
    {
        SyntheticOptions opts{};
        opts.include_tab_bar_init_site = false;
        auto img = BuildSyntheticLibApp(opts);
        CasioWacProfile profile{};
        Error error{};
        assert(!ResolveCasioWacProfileFromBytes({img.data(), img.size()}, profile, error));
    }

    // 6. Duplicate TabNavigationBar::initState site -> rejected.
    {
        SyntheticOptions opts{};
        opts.include_duplicate_tab_bar_init = true;
        auto img = BuildSyntheticLibApp(opts);
        CasioWacProfile profile{};
        Error error{};
        assert(!ResolveCasioWacProfileFromBytes({img.data(), img.size()}, profile, error));
    }

    // 7. Missing detail_connect_state isConnecting site -> rejected.
    {
        SyntheticOptions opts{};
        opts.include_connect_label_site = false;
        auto img = BuildSyntheticLibApp(opts);
        CasioWacProfile profile{};
        Error error{};
        assert(!ResolveCasioWacProfileFromBytes({img.data(), img.size()}, profile, error));
    }

    // 8. Duplicate detail_connect_state isConnecting site -> rejected.
    {
        SyntheticOptions opts{};
        opts.include_duplicate_connect_label = true;
        auto img = BuildSyntheticLibApp(opts);
        CasioWacProfile profile{};
        Error error{};
        assert(!ResolveCasioWacProfileFromBytes({img.data(), img.size()}, profile, error));
    }

    // 9. Changed DeviceExtension.isConnecting `false` offset -> rejected.
    {
        SyntheticOptions opts{};
        opts.is_connecting_false_insn = 0x9100e2c0u;
        auto img = BuildSyntheticLibApp(opts);
        CasioWacProfile profile{};
        Error error{};
        assert(!ResolveCasioWacProfileFromBytes({img.data(), img.size()}, profile, error));
    }
}

void TestRealImageResolution(const char *path) {
    CasioWacProfile profile{};
    Error error{};
    if (!ResolveCasioWacProfile(path, profile, error)) {
        fprintf(stderr, "ResolveCasioWacProfile(%s) failed: %s\n", path, error.message);
        assert(false);
    }
    printf("Resolved %s cleanly: isGuest=%#lx ret0=%#lx (tbz=%#x) ret1=%#lx (tbz=%#x) tabBar=%#lx "
           "isConnecting=%#lx connectRet=%#lx (tbnz=%#x userOff=%#lx) moveIn=%#lx "
           "loginDialog=%#lx trackAction=%#lx\n",
           path, static_cast<unsigned long>(profile.is_guest.rva),
           static_cast<unsigned long>(profile.sites[0].return_rva), profile.sites[0].tbz_word,
           static_cast<unsigned long>(profile.sites[1].return_rva), profile.sites[1].tbz_word,
           static_cast<unsigned long>(profile.tab_bar_init.return_rva),
           static_cast<unsigned long>(profile.is_connecting.rva),
           static_cast<unsigned long>(profile.connect_state_label.return_rva),
           profile.connect_state_label.tbnz_word,
           static_cast<unsigned long>(profile.connect_state_label.user_field_off),
           static_cast<unsigned long>(profile.move_in_rva),
           static_cast<unsigned long>(profile.login_dialog_rva),
           static_cast<unsigned long>(profile.track_action_rva));
}

} // namespace

int main(int argc, char **argv) {
    TestSyntheticHappyPathAndLoadedValidation();
    TestSyntheticFailClosedCases();
    for (int i = 1; i < argc; ++i) {
        TestRealImageResolution(argv[i]);
    }
    printf("All native casiowac tests passed.\n");
    return 0;
}
