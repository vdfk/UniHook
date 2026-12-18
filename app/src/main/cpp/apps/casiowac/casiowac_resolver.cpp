#include "casiowac_resolver.h"
#include "../../core/dart_aot.h"

#include <algorithm>
#include <map>
#include <string.h>
#include <tuple>
#include <unordered_map>
#include <vector>

namespace unihook::casiowac {
namespace {

using namespace unihook::native::elf;
using namespace unihook::native::dart;

constexpr uint32_t kSubSpImmMask = 0xffc003ffu;
constexpr uint32_t kSubSpImmValue = 0xd10001efu; // sub x15, x15, #imm (Dart SP)

// Verifies the exact AArch64 Dart AOT body of DBRepositoryManager::isGuest():
//   return _userRepository!.getFromHive() == null;
// Also guarantees the first 16 bytes have no PC-relative instructions or incoming branch targets,
// and confirms Dart's boolean encoding (true = x22 + 0x20, false = x22 + 0x30).
bool MatchesIsGuestBody(const ElfImage &elf, uintptr_t fn_rva) {
    constexpr size_t kBodyBytes = 21 * 4;
    if ((fn_rva % 4) != 0 || elf.at(fn_rva, kBodyBytes, PF_R | PF_X).size != kBodyBytes) {
        return false;
    }
    uint32_t w[21]{};
    for (size_t i = 0; i < 21; ++i) {
        w[i] = elf.instruction(fn_rva + i * 4);
    }
    uint32_t stack_limit_off = 0;
    int repo_off = 0;
    uintptr_t overflow_target = 0;
    uintptr_t null_err_target = 0;
    uintptr_t get_from_hive = 0;
    if (w[0] != 0xa9bf79fdu || w[1] != 0xaa0f03fdu ||
        !aarch64::Ldr64(w[2], 16, 26, stack_limit_off) || w[3] != 0xeb1001ffu ||
        !aarch64::CondBranchTarget(w[4], fn_rva + 16, /*ls=*/9, overflow_target) ||
        overflow_target < fn_rva + kBodyBytes) {
        return false;
    }
    if (!aarch64::Unscaled(w[5], kLdurW, 0, 1, repo_off) || repo_off <= 0 ||
        (repo_off % 4) != 3 || w[6] != 0x8b1c8000u || w[7] != 0x6b16001fu ||
        !aarch64::CondBranchTarget(w[8], fn_rva + 32, /*eq=*/0, null_err_target) ||
        null_err_target < fn_rva + kBodyBytes || w[9] != 0xaa0003e1u || !aarch64::IsBl(w[10]) ||
        !aarch64::BranchTarget(w[10], fn_rva + 40, get_from_hive) || w[11] != 0x6b16001fu ||
        w[12] != 0x540000a1u) {
        return false;
    }
    return w[13] == 0x910082c0u && w[14] == 0xaa1d03efu && w[15] == 0xa8c179fdu &&
           w[16] == 0xd65f03c0u && w[17] == 0x9100c2c0u && w[18] == 0xaa1d03efu &&
           w[19] == 0xa8c179fdu && w[20] == 0xd65f03c0u;
}

// Verifies the zero-arg PageTransition builder shape of WatchModelNoView::moveIn().
bool MatchesMoveInBody(const ElfImage &elf, uintptr_t fn_rva) {
    constexpr size_t kMinBytes = 21 * 4;
    if ((fn_rva % 4) != 0 || elf.at(fn_rva, kMinBytes, PF_R | PF_X).size != kMinBytes) {
        return false;
    }
    uint32_t stack_limit_off = 0;
    int saved_off = 0;
    uintptr_t overflow_target = 0;
    uintptr_t alloc_view = 0;
    uintptr_t alloc_transition = 0;
    if (elf.instruction(fn_rva + 0) != 0xa9bf79fdu ||
        elf.instruction(fn_rva + 4) != 0xaa0f03fdu ||
        (elf.instruction(fn_rva + 8) & kSubSpImmMask) != kSubSpImmValue ||
        !aarch64::Ldr64(elf.instruction(fn_rva + 12), 16, 26, stack_limit_off) ||
        elf.instruction(fn_rva + 16) != 0xeb1001ffu ||
        !aarch64::CondBranchTarget(elf.instruction(fn_rva + 20), fn_rva + 20, /*ls=*/9,
                                   overflow_target) ||
        overflow_target <= fn_rva + 40) {
        return false;
    }
    const uint32_t w6 = elf.instruction(fn_rva + 24);
    const uint32_t w7 = elf.instruction(fn_rva + 28);
    const uint32_t w8 = elf.instruction(fn_rva + 32);
    const uint32_t w9 = elf.instruction(fn_rva + 36);
    if (!aarch64::IsBl(w6) || !aarch64::BranchTarget(w6, fn_rva + 24, alloc_view) ||
        w7 != 0xaa1603e1u || !aarch64::Unscaled(w8, kSturX, 0, 29, saved_off) || saved_off >= 0 ||
        !aarch64::IsBl(w9) || !aarch64::BranchTarget(w9, fn_rva + 36, alloc_transition)) {
        return false;
    }
    for (size_t off = 44; off + 20 <= 128; off += 4) {
        if (elf.at(fn_rva + off, 20, PF_R | PF_X).size != 20) break;
        const uint32_t call_w = elf.instruction(fn_rva + off);
        int restored_off = 0;
        if (aarch64::IsBl(call_w) &&
            aarch64::Unscaled(elf.instruction(fn_rva + off + 4), kLdurX, 0, 29, restored_off) &&
            restored_off == saved_off && elf.instruction(fn_rva + off + 8) == 0xaa1d03efu &&
            elf.instruction(fn_rva + off + 12) == 0xa8c179fdu &&
            elf.instruction(fn_rva + off + 16) == 0xd65f03c0u) {
            return true;
        }
    }
    return false;
}

bool FindGetInstanceBefore(const ElfImage &elf, uintptr_t pc_tbz, uintptr_t &get_instance_rva,
                           uintptr_t &prior_track_rva) {
    get_instance_rva = 0;
    prior_track_rva = 0;
    if (pc_tbz < 0x50) return false;
    for (uintptr_t p = pc_tbz - 0x20; p >= pc_tbz - 0x50; p -= 4) {
        if (elf.at(p, 28, PF_R | PF_X).size != 28) continue;
        const uint32_t w0 = elf.instruction(p);
        uintptr_t target = 0;
        if (aarch64::IsBl(w0) && aarch64::BranchTarget(w0, p, target) &&
            elf.instruction(p + 4) == 0xaa0003e3u &&  // mov x3, x0
            elf.instruction(p + 20) == 0xf85ff004u && // ldur x4, [x0, #-1]
            elf.instruction(p + 24) == 0xd34c7c84u) { // ubfx x4, x4, #12, #20
            get_instance_rva = target;
            if (p >= 4 && elf.at(p - 4, 4, PF_R | PF_X).size == 4) {
                const uint32_t prev = elf.instruction(p - 4);
                uintptr_t prev_target = 0;
                if (aarch64::IsBl(prev) && aarch64::BranchTarget(prev, p - 4, prev_target)) {
                    prior_track_rva = prev_target;
                }
            }
            return true;
        }
        if (p == pc_tbz - 0x50) break;
    }
    return false;
}

bool MatchesTabBarInitReturnSite(const ElfImage &elf, uintptr_t pc, uintptr_t get_instance_rva) {
    constexpr size_t kWindowBytes = 9 * 4;
    if (elf.at(pc, kWindowBytes, PF_R | PF_X).size != kWindowBytes) return false;

    uintptr_t found_get_instance = 0;
    uintptr_t unused_prior = 0;
    if (!FindGetInstanceBefore(elf, pc, found_get_instance, unused_prior) ||
        found_get_instance != get_instance_rva) {
        return false;
    }

    const uint32_t w0 = elf.instruction(pc + 0);  // mov x<val>, x0
    const uint32_t w1 = elf.instruction(pc + 4);  // ldur x<obj>, [fp, #<neg>]
    const uint32_t w2 = elf.instruction(pc + 8);  // stur w<val>, [x<obj>, #<tagged_field>]
    const uint32_t w3 = elf.instruction(pc + 12); // ldr x<sreg>, [THR, #<ft_off>]
    const uint32_t w4 = elf.instruction(pc + 16); // ldr x<sreg>, [x<sreg>, #<static_off>]
    const uint32_t w5 = elf.instruction(pc + 20); // cmp w<sreg>, NULL(w22)
    const uint32_t w6 = elf.instruction(pc + 24); // b.eq <null_err>
    const uint32_t w7 = elf.instruction(pc + 28); // ldur w<lreg>, [x<sreg>, #<obs_off>]
    const uint32_t w8 = elf.instruction(pc + 32); // add x<lreg>, x<lreg>, HEAP(x28), lsl #32

    if ((w0 & 0xffffffe0u) != 0xaa0003e0u) return false;
    const unsigned val_reg = w0 & 0x1fu;
    if (val_reg == 0 || val_reg >= 16) return false;

    const unsigned obj_reg = w1 & 0x1fu;
    int frame_off = 0;
    if (obj_reg >= 16 || obj_reg == val_reg ||
        !aarch64::Unscaled(w1, kLdurX, obj_reg, 29, frame_off) || frame_off >= 0) {
        return false;
    }

    int field_off = 0;
    if (!aarch64::Unscaled(w2, kSturW, val_reg, obj_reg, field_off) || field_off <= 0 ||
        (field_off % 4) != 3) {
        return false;
    }

    const unsigned sreg = w3 & 0x1fu;
    uint32_t ft_off = 0;
    uint32_t static_off = 0;
    if (sreg >= 16 || !aarch64::Ldr64(w3, sreg, 26, ft_off) || ft_off == 0 ||
        !aarch64::Ldr64(w4, sreg, sreg, static_off)) {
        return false;
    }

    if (w5 != (0x6b16001fu | (sreg << 5))) return false;
    uintptr_t null_err_target = 0;
    if (!aarch64::CondBranchTarget(w6, pc + 24, /*eq=*/0, null_err_target) ||
        null_err_target <= pc + kWindowBytes) {
        return false;
    }

    const unsigned lreg = w7 & 0x1fu;
    int obs_off = 0;
    if (lreg >= 16 || lreg == sreg || !aarch64::Unscaled(w7, kLdurW, lreg, sreg, obs_off) ||
        obs_off <= 0 || (obs_off % 4) != 3) {
        return false;
    }

    return w8 == (0x8b1c8000u | (lreg << 5) | lreg);
}

// Verifies the AArch64 Dart AOT prefix of DeviceExtension.isConnecting(device):
//   if (device.macAddress == null) return false;
//   return BleManager.instance.connectingWatches.any(...);
// Guarantees the first 16 bytes have no PC-relative instructions or incoming branch targets,
// and confirms Dart `false` encoding (x22 + 0x30).
bool MatchesIsConnectingBody(const ElfImage &elf, uintptr_t fn_rva) {
    constexpr size_t kPrefixBytes = 21 * 4;
    if ((fn_rva % 4) != 0 || elf.at(fn_rva, kPrefixBytes, PF_R | PF_X).size != kPrefixBytes) {
        return false;
    }
    uint32_t w[21]{};
    for (size_t i = 0; i < 21; ++i) {
        w[i] = elf.instruction(fn_rva + i * 4);
    }
    int arg_off = 0;
    int reload_off = 0;
    int ctx_off = 0;
    int slot_off = 0;
    int mac_off = 0;
    uint32_t stack_limit_off = 0;
    uintptr_t overflow_target = 0;
    uintptr_t alloc_ctx_target = 0;
    uintptr_t ne_target = 0;

    if (w[0] != 0xa9bf79fdu || w[1] != 0xaa0f03fdu ||
        (w[2] & kSubSpImmMask) != kSubSpImmValue ||
        !aarch64::Unscaled(w[3], kSturX, 1, 29, arg_off) || arg_off >= 0 ||
        !aarch64::Ldr64(w[4], 16, 26, stack_limit_off) || w[5] != 0xeb1001ffu ||
        !aarch64::CondBranchTarget(w[6], fn_rva + 24, /*ls=*/9, overflow_target) ||
        overflow_target < fn_rva + kPrefixBytes) {
        return false;
    }
    if (w[7] != 0xd2800021u || !aarch64::IsBl(w[8]) ||
        !aarch64::BranchTarget(w[8], fn_rva + 32, alloc_ctx_target) || w[9] != 0xaa0003e1u ||
        !aarch64::Unscaled(w[10], kLdurX, 0, 29, reload_off) || reload_off != arg_off ||
        !aarch64::Unscaled(w[11], kSturX, 1, 29, ctx_off) || ctx_off >= 0 ||
        !aarch64::Unscaled(w[12], kSturW, 0, 1, slot_off) || slot_off <= 0 ||
        (slot_off % 4) != 3 || !aarch64::Unscaled(w[13], kLdurW, 2, 0, mac_off) ||
        mac_off <= 0 || (mac_off % 4) != 3 || w[14] != 0x8b1c8042u || w[15] != 0x6b16005fu ||
        !aarch64::CondBranchTarget(w[16], fn_rva + 64, /*ne=*/1, ne_target) ||
        ne_target != fn_rva + kPrefixBytes) {
        return false;
    }
    return w[17] == 0x9100c2c0u && w[18] == 0xaa1d03efu && w[19] == 0xa8c179fdu &&
           w[20] == 0xd65f03c0u;
}

// Verifies the exact callsite in _WatchInfoDetailConnectStateState::_connectStateLabel.<closure>
// where a connected watch checks `user!.healthInfoPolicy` to render LogImportButtonWidget:
//   if (device.isConnecting && watchNumber != null && user!.field != null && ...)
// Verifies x3 holds the closure context across `bl DeviceExtension.isConnecting` and extracts
// the closure-context field offset of `user` dynamically.
bool MatchesConnectStateLabelSite(const ElfImage &elf, uintptr_t pc, uintptr_t &is_connecting_rva,
                                  uintptr_t &user_field_off) {
    constexpr uintptr_t kPreBytes = 0x2c;
    constexpr uintptr_t kPostBytes = 0x44;
    if (pc < kPreBytes ||
        elf.at(pc - kPreBytes, kPreBytes + kPostBytes, PF_R | PF_X).size !=
            kPreBytes + kPostBytes) {
        return false;
    }

    uintptr_t skip_target = 0;
    if (!aarch64::TbnzTarget(elf.instruction(pc), pc, /*reg=*/0, /*bit=*/4, skip_target)) {
        return false;
    }
    if (skip_target <= pc + kPostBytes || skip_target > pc + 0x200) return false;

    const uint32_t w_bl = elf.instruction(pc - 4);
    uintptr_t callee = 0;
    if (!aarch64::IsBl(w_bl) || !aarch64::BranchTarget(w_bl, pc - 4, callee)) return false;

    int pre_ctx_off = 0;
    int pre_this_off = 0;
    int widget_off = 0;
    int dev_off = 0;
    uintptr_t null_err1 = 0;
    if (!aarch64::Unscaled(elf.instruction(pc - 0x2c), kLdurX, 3, 29, pre_ctx_off) ||
        pre_ctx_off >= 0 ||
        !aarch64::Unscaled(elf.instruction(pc - 0x28), kLdurW, 0, 3, pre_this_off) ||
        pre_this_off <= 0 || (pre_this_off % 4) != 3 || elf.instruction(pc - 0x24) != 0x8b1c8000u ||
        !aarch64::Unscaled(elf.instruction(pc - 0x20), kLdurW, 1, 0, widget_off) ||
        widget_off <= 0 || (widget_off % 4) != 3 || elf.instruction(pc - 0x1c) != 0x8b1c8021u ||
        elf.instruction(pc - 0x18) != 0x6b16003fu ||
        !aarch64::CondBranchTarget(elf.instruction(pc - 0x14), pc - 0x14, /*eq=*/0, null_err1) ||
        null_err1 <= skip_target ||
        !aarch64::Unscaled(elf.instruction(pc - 0x10), kLdurW, 0, 1, dev_off) || dev_off <= 0 ||
        (dev_off % 4) != 3 || elf.instruction(pc - 0x0c) != 0x8b1c8000u ||
        elf.instruction(pc - 0x08) != 0xaa0003e1u) {
        return false;
    }

    int post_ctx_off = 0;
    int post_this_off = 0;
    int watch_num_off = 0;
    int user_off = 0;
    int policy_off = 0;
    uintptr_t skip_watch_null = 0;
    uintptr_t null_err2 = 0;
    uintptr_t skip_policy = 0;
    uintptr_t is_sports_rva = 0;
    uintptr_t sports_hit = 0;

    if (!aarch64::Unscaled(elf.instruction(pc + 0x04), kLdurX, 3, 29, post_ctx_off) ||
        post_ctx_off != pre_ctx_off ||
        !aarch64::Unscaled(elf.instruction(pc + 0x08), kLdurW, 0, 3, post_this_off) ||
        post_this_off != pre_this_off || elf.instruction(pc + 0x0c) != 0x8b1c8000u ||
        !aarch64::Unscaled(elf.instruction(pc + 0x10), kLdurW, 1, 0, watch_num_off) ||
        watch_num_off <= 0 || (watch_num_off % 4) != 3 ||
        elf.instruction(pc + 0x14) != 0x8b1c8021u || elf.instruction(pc + 0x18) != 0x6b16003fu ||
        !aarch64::CondBranchTarget(elf.instruction(pc + 0x1c), pc + 0x1c, /*eq=*/0,
                                   skip_watch_null) ||
        skip_watch_null > skip_target || skip_target - skip_watch_null > 24 ||
        !aarch64::Unscaled(elf.instruction(pc + 0x20), kLdurW, 0, 3, user_off) || user_off <= 0 ||
        (user_off % 4) != 3 || user_off == pre_this_off ||
        elf.instruction(pc + 0x24) != 0x8b1c8000u || elf.instruction(pc + 0x28) != 0x6b16001fu ||
        !aarch64::CondBranchTarget(elf.instruction(pc + 0x2c), pc + 0x2c, /*eq=*/0, null_err2) ||
        null_err2 <= skip_target ||
        !aarch64::Unscaled(elf.instruction(pc + 0x30), kLdurW, 2, 0, policy_off) ||
        policy_off <= 0 || (policy_off % 4) != 3 || elf.instruction(pc + 0x34) != 0x8b1c8042u ||
        !aarch64::CbzTarget(elf.instruction(pc + 0x38), pc + 0x38, /*reg=*/2, /*is64=*/false,
                            skip_policy) ||
        skip_policy > skip_target || skip_target - skip_policy > 32 ||
        !aarch64::IsBl(elf.instruction(pc + 0x3c)) ||
        !aarch64::BranchTarget(elf.instruction(pc + 0x3c), pc + 0x3c, is_sports_rva) ||
        !aarch64::TbzTarget(elf.instruction(pc + 0x40), pc + 0x40, /*reg=*/0, /*bit=*/4,
                            sports_hit) ||
        sports_hit <= pc + 0x40 || sports_hit >= skip_target) {
        return false;
    }

    if (!MatchesIsConnectingBody(elf, callee)) return false;
    is_connecting_rva = callee;
    user_field_off = static_cast<uintptr_t>(user_off);
    return true;
}

struct CandidateSite {
    uintptr_t return_rva = 0;
    uint32_t tbz_word = 0;
    uintptr_t dialog_block_rva = 0;
    uintptr_t is_guest_rva = 0;
    uintptr_t get_instance_rva = 0;
    uintptr_t nav_of_rva = 0;
    uintptr_t move_in_rva = 0;
    uintptr_t nav_push_rva = 0;
    uintptr_t login_dialog_rva = 0;
    uintptr_t prior_track_rva = 0;
    std::vector<uintptr_t> fallthrough_calls;
};

using GroupKey = std::tuple<uintptr_t, uintptr_t, uintptr_t, uintptr_t, uintptr_t, uintptr_t>;

} // namespace

bool ResolveCasioWacProfileFromBytes(ByteSpan bytes, CasioWacProfile &out, Error &error) {
    out = {};
    ElfImage elf;
    if (!elf.parse(bytes, error)) return false;
    if (!ValidateDartSnapshotHeader(elf, error)) return false;

    std::unordered_map<uintptr_t, bool> is_guest_cache;
    std::unordered_map<uintptr_t, bool> move_in_cache;
    std::map<GroupKey, std::vector<CandidateSite>> groups;

    auto check_is_guest = [&](uintptr_t rva) -> bool {
        auto it = is_guest_cache.find(rva);
        if (it != is_guest_cache.end()) return it->second;
        const bool ok = MatchesIsGuestBody(elf, rva);
        is_guest_cache.emplace(rva, ok);
        return ok;
    };
    auto check_move_in = [&](uintptr_t rva) -> bool {
        auto it = move_in_cache.find(rva);
        if (it != move_in_cache.end()) return it->second;
        const bool ok = MatchesMoveInBody(elf, rva);
        move_in_cache.emplace(rva, ok);
        return ok;
    };

    for (const auto &seg : elf.loads) {
        if ((seg.p_flags & (PF_R | PF_X)) != (PF_R | PF_X)) continue;
        if (seg.p_filesz < 0x60) continue;
        for (size_t off = 4; off + 4 <= seg.p_filesz; off += 4) {
            const uintptr_t pc = seg.p_vaddr + off;
            const uint32_t w_tbz = elf.instruction(pc);
            uintptr_t dialog_block = 0;
            if (!aarch64::TbzTarget(w_tbz, pc, /*reg=*/0, /*bit=*/4, dialog_block)) continue;
            if (dialog_block < pc + 0x20 || dialog_block > pc + 0xc0) continue;

            const uint32_t w_bl = elf.instruction(pc - 4);
            uintptr_t is_guest_rva = 0;
            if (!aarch64::IsBl(w_bl) || !aarch64::BranchTarget(w_bl, pc - 4, is_guest_rva)) {
                continue;
            }
            if (!check_is_guest(is_guest_rva)) continue;

            if (elf.at(dialog_block - 8, 8, PF_R | PF_X).size != 8) continue;
            const uint32_t w_push = elf.instruction(dialog_block - 8);
            const uint32_t w_skip = elf.instruction(dialog_block - 4);
            uintptr_t nav_push_rva = 0;
            uintptr_t after_dialog = 0;
            if (!aarch64::IsBl(w_push) ||
                !aarch64::BranchTarget(w_push, dialog_block - 8, nav_push_rva) ||
                !aarch64::IsB(w_skip) ||
                !aarch64::BranchTarget(w_skip, dialog_block - 4, after_dialog)) {
                continue;
            }
            if (after_dialog <= dialog_block + 4 || after_dialog - dialog_block > 24) continue;
            if (elf.at(after_dialog - 4, 4, PF_R | PF_X).size != 4) continue;
            const uint32_t w_dialog = elf.instruction(after_dialog - 4);
            uintptr_t login_dialog_rva = 0;
            if (!aarch64::IsBl(w_dialog) ||
                !aarch64::BranchTarget(w_dialog, after_dialog - 4, login_dialog_rva)) {
                continue;
            }

            size_t nav_matches = 0;
            uintptr_t nav_of_pc = 0;
            uintptr_t nav_of_rva = 0;
            uintptr_t move_in_rva = 0;
            for (uintptr_t q = pc + 4; q + 12 <= dialog_block - 8; q += 4) {
                const uint32_t q0 = elf.instruction(q);
                const uint32_t q1 = elf.instruction(q + 4);
                const uint32_t q2 = elf.instruction(q + 8);
                uintptr_t cand_nav = 0;
                uintptr_t cand_move = 0;
                int save_off = 0;
                if (aarch64::IsBl(q0) && aarch64::BranchTarget(q0, q, cand_nav) &&
                    aarch64::Unscaled(q1, kSturX, 0, 29, save_off) && save_off < 0 &&
                    aarch64::IsBl(q2) && aarch64::BranchTarget(q2, q + 8, cand_move) &&
                    check_move_in(cand_move)) {
                    ++nav_matches;
                    nav_of_pc = q;
                    nav_of_rva = cand_nav;
                    move_in_rva = cand_move;
                }
            }
            if (nav_matches != 1) continue;

            uintptr_t get_instance_rva = 0;
            uintptr_t prior_track_rva = 0;
            if (!FindGetInstanceBefore(elf, pc, get_instance_rva, prior_track_rva)) continue;

            CandidateSite site{};
            site.return_rva = pc;
            site.tbz_word = w_tbz;
            site.dialog_block_rva = dialog_block;
            site.is_guest_rva = is_guest_rva;
            site.get_instance_rva = get_instance_rva;
            site.nav_of_rva = nav_of_rva;
            site.move_in_rva = move_in_rva;
            site.nav_push_rva = nav_push_rva;
            site.login_dialog_rva = login_dialog_rva;
            site.prior_track_rva = prior_track_rva;
            for (uintptr_t q = pc + 4; q < nav_of_pc; q += 4) {
                const uint32_t wq = elf.instruction(q);
                uintptr_t callee = 0;
                if (aarch64::IsBl(wq) && aarch64::BranchTarget(wq, q, callee)) {
                    site.fallthrough_calls.push_back(callee);
                }
            }
            groups[{is_guest_rva, get_instance_rva, nav_of_rva, move_in_rva, nav_push_rva,
                    login_dialog_rva}]
                .push_back(std::move(site));
        }
    }

    const std::vector<CandidateSite> *matched_group = nullptr;
    uintptr_t matched_track_action = 0;
    size_t matched_group_count = 0;

    for (const auto &[key, sites] : groups) {
        if (sites.size() != kGuestAddWatchSiteCount) continue;
        const auto has_call = [](const std::vector<uintptr_t> &calls, uintptr_t target) {
            return target != 0 && std::find(calls.begin(), calls.end(), target) != calls.end();
        };
        const bool match01 = has_call(sites[1].fallthrough_calls, sites[0].prior_track_rva);
        const bool match10 = has_call(sites[0].fallthrough_calls, sites[1].prior_track_rva);
        if (match01 == match10) continue;
        matched_group = &sites;
        matched_track_action = match01 ? sites[0].prior_track_rva : sites[1].prior_track_rva;
        ++matched_group_count;
    }

    if (matched_group_count != 1 || !matched_group) {
        return Fail(error, "add-watch isGuest pair: expected 1 unique group, found %zu",
                    matched_group_count);
    }

    std::vector<CandidateSite> ordered = *matched_group;
    std::sort(ordered.begin(), ordered.end(), [](const CandidateSite &a, const CandidateSite &b) {
        return a.return_rva < b.return_rva;
    });
    if (ordered[0].return_rva == ordered[1].return_rva) {
        return Fail(error, "duplicate add-watch return RVA");
    }

    if (!elf.capturePrefix(ordered[0].is_guest_rva, out.is_guest, error)) return false;
    if (!elf.computeIdentity(out.dart_identity, error)) return false;

    TabBarGuestSite tab_bar_site{};
    size_t tab_bar_matches = 0;
    for (const auto &seg : elf.loads) {
        if ((seg.p_flags & (PF_R | PF_X)) != (PF_R | PF_X)) continue;
        if (seg.p_filesz < 0x60) continue;
        for (size_t off = 4; off + 4 <= seg.p_filesz; off += 4) {
            const uintptr_t pc = seg.p_vaddr + off;
            const uint32_t w_bl = elf.instruction(pc - 4);
            uintptr_t callee = 0;
            if (!aarch64::IsBl(w_bl) || !aarch64::BranchTarget(w_bl, pc - 4, callee) ||
                callee != ordered[0].is_guest_rva) {
                continue;
            }
            if (!MatchesTabBarInitReturnSite(elf, pc, ordered[0].get_instance_rva)) continue;
            tab_bar_site.return_rva = pc;
            tab_bar_site.first_word = elf.instruction(pc);
            ++tab_bar_matches;
        }
    }
    if (tab_bar_matches != 1) {
        return Fail(error, "TabNavigationBar::initState isGuest site: expected 1, found %zu",
                    tab_bar_matches);
    }

    ConnectStateLabelSite connect_site{};
    uintptr_t is_connecting_rva = 0;
    size_t connect_matches = 0;
    for (const auto &seg : elf.loads) {
        if ((seg.p_flags & (PF_R | PF_X)) != (PF_R | PF_X)) continue;
        if (seg.p_filesz < 0x80) continue;
        for (size_t off = 0x2c; off + 0x44 <= seg.p_filesz; off += 4) {
            const uintptr_t pc = seg.p_vaddr + off;
            uintptr_t cand_is_connecting = 0;
            uintptr_t cand_user_off = 0;
            if (!MatchesConnectStateLabelSite(elf, pc, cand_is_connecting, cand_user_off)) {
                continue;
            }
            connect_site.return_rva = pc;
            connect_site.tbnz_word = elf.instruction(pc);
            connect_site.user_field_off = cand_user_off;
            is_connecting_rva = cand_is_connecting;
            ++connect_matches;
        }
    }
    if (connect_matches != 1 || !is_connecting_rva) {
        return Fail(error, "detail_connect_state isConnecting site: expected 1, found %zu",
                    connect_matches);
    }
    if (!elf.capturePrefix(is_connecting_rva, out.is_connecting, error)) return false;

    for (size_t i = 0; i < kGuestAddWatchSiteCount; ++i) {
        out.sites[i].return_rva = ordered[i].return_rva;
        out.sites[i].tbz_word = ordered[i].tbz_word;
        out.sites[i].dialog_block_rva = ordered[i].dialog_block_rva;
        out.sites[i].move_in_rva = ordered[i].move_in_rva;
    }
    out.tab_bar_init = tab_bar_site;
    out.connect_state_label = connect_site;
    out.get_instance_rva = ordered[0].get_instance_rva;
    out.nav_of_rva = ordered[0].nav_of_rva;
    out.move_in_rva = ordered[0].move_in_rva;
    out.nav_push_rva = ordered[0].nav_push_rva;
    out.login_dialog_rva = ordered[0].login_dialog_rva;
    out.track_action_rva = matched_track_action;
    return true;
}

bool ResolveCasioWacProfile(const char *dart_path, CasioWacProfile &out, Error &error) {
    out = {};
    if (!dart_path) return Fail(error, "null libapp.so path");
    MappedFile file;
    if (!file.open(dart_path, error)) return false;
    return ResolveCasioWacProfileFromBytes(file.bytes(), out, error);
}

bool ValidateLoadedCasioWacProfile(const CasioWacProfile &profile, const LoadedImage &loaded_dart,
                                   Error &error) {
    if (!ValidateLoadedImage(profile.dart_identity, loaded_dart, error)) return false;
    if (!ValidateHookTarget(profile.dart_identity, loaded_dart.base, profile.is_guest, error)) {
        return false;
    }
    if (!ValidateHookTarget(profile.dart_identity, loaded_dart.base, profile.is_connecting,
                            error)) {
        return false;
    }
    for (size_t i = 0; i < kGuestAddWatchSiteCount; ++i) {
        const auto &site = profile.sites[i];
        if (!RangeInIdentity(profile.dart_identity, site.return_rva, sizeof(uint32_t),
                             PF_R | PF_X)) {
            return Fail(error, "mapped add-watch callsite outside executable segment");
        }
        uint32_t actual = 0;
        memcpy(&actual, reinterpret_cast<const void *>(loaded_dart.base + site.return_rva),
               sizeof(actual));
        if (actual != site.tbz_word) {
            return Fail(error, "mapped add-watch branch instruction mismatch at %#lx",
                        static_cast<unsigned long>(site.return_rva));
        }
    }
    if (!RangeInIdentity(profile.dart_identity, profile.tab_bar_init.return_rva, sizeof(uint32_t),
                         PF_R | PF_X)) {
        return Fail(error, "mapped TabNavigationBar::initState callsite outside executable segment");
    }
    uint32_t tab_word = 0;
    memcpy(&tab_word,
           reinterpret_cast<const void *>(loaded_dart.base + profile.tab_bar_init.return_rva),
           sizeof(tab_word));
    if (tab_word != profile.tab_bar_init.first_word) {
        return Fail(error, "mapped TabNavigationBar::initState instruction mismatch at %#lx",
                    static_cast<unsigned long>(profile.tab_bar_init.return_rva));
    }
    if (!RangeInIdentity(profile.dart_identity, profile.connect_state_label.return_rva,
                         sizeof(uint32_t), PF_R | PF_X)) {
        return Fail(error, "mapped detail_connect_state callsite outside executable segment");
    }
    uint32_t connect_word = 0;
    memcpy(&connect_word,
           reinterpret_cast<const void *>(loaded_dart.base +
                                          profile.connect_state_label.return_rva),
           sizeof(connect_word));
    if (connect_word != profile.connect_state_label.tbnz_word) {
        return Fail(error, "mapped detail_connect_state instruction mismatch at %#lx",
                    static_cast<unsigned long>(profile.connect_state_label.return_rva));
    }
    return true;
}

bool MatchesAddWatchReturnAddress(const CasioWacProfile &profile, uintptr_t dart_base,
                                  uintptr_t return_addr) {
    if (!dart_base || !return_addr) return false;
    for (size_t i = 0; i < kGuestAddWatchSiteCount; ++i) {
        if (profile.sites[i].return_rva != 0 &&
            dart_base + profile.sites[i].return_rva == return_addr) {
            return true;
        }
    }
    return profile.tab_bar_init.return_rva != 0 &&
           dart_base + profile.tab_bar_init.return_rva == return_addr;
}

} // namespace unihook::casiowac
