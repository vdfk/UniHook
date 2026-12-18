#include "miuihome_resolver.h"

#include <set>
#include <string.h>
#include <utility>
#include <vector>

namespace unihook::miuihome {
namespace {

using namespace unihook::native::elf;
using namespace unihook::native::dart;
using namespace unihook::native::hyos;

bool ResolveUniqueValue(const std::set<uintptr_t> &values, uintptr_t &out, Error &error,
                        const char *label) {
    if (values.size() != 1) {
        return Fail(error, "%s: expected 1 candidate, found %zu", label, values.size());
    }
    out = *values.begin();
    return true;
}

bool ResolveLauncherPart(const ElfImage &elf, MiuiHomeProfile &out, Error &error) {
    MiniDebugTable debug;
    if (!debug.parse(elf, error)) return false;
    if (!ResolveRuntimeLayout(elf, debug, out.runtime, error)) return false;

    // Resolve Engine::dispatch_pointer_motion_event for slide/cancel detection.
    Symbol dispatch_sym{};
    if (!debug.findUniqueByParts(
            {"24hyper_os_flutter_backend", "6Engine29dispatch_pointer_motion_event"}, dispatch_sym,
            error, "Engine::dispatch_pointer_motion_event")) {
        return false;
    }
    if (!aarch64::FunctionCallsImport(elf, dispatch_sym, "input_MotionEvent_getActionMasked")) {
        return Fail(error, "Engine::dispatch_pointer_motion_event missing MotionEvent import call");
    }
    if (!elf.capturePrefix(dispatch_sym.rva, out.dispatch_motion, error)) return false;

    // Resolve long_press_manager::read_nav_long_press_voice_assistant so NavLongPress=VoiceAssistant
    // (text input) is routed to DefaultLongPressHandler instead of PTT voice recording.
    Symbol nav_lp_sym{};
    if (!debug.findUniqueByParts({"18long_press_manager", "35read_nav_long_press_voice_assistant"},
                                 nav_lp_sym, error,
                                 "long_press_manager::read_nav_long_press_voice_assistant")) {
        return false;
    }
    if (!elf.capturePrefix(nav_lp_sym.rva, out.read_nav_long_press_va, error)) return false;

    return elf.computeIdentity(out.launcher_identity, error);
}

bool ResolveDartPart(const ElfImage &elf, MiuiHomeProfile &out, Error &error) {
    MiniDebugTable debug;
    if (!debug.parse(elf, error)) return false;
    if (!ResolveDartVmAbi(elf, debug, out.dart_abi, error)) return false;

    MenuDartLayout &d = out.dart_layout;
    DartMethod create{elf}, info{elf}, model_key{elf}, key_hash{elf}, package_fn{elf},
        menu_build{elf};
    if (!ResolveDartMethod(elf, debug, "MenuItemButton.createState", create, error, 0, true) ||
        !ResolveDartMethod(elf, debug, "RecentsViewController.itemShowApplicationInfo", info, error,
                           0, true) ||
        !ResolveDartMethod(elf, debug, "TaskCardModel.key", model_key, error) ||
        !ResolveDartMethod(elf, debug, "TaskKey.hashCode", key_hash, error) ||
        !ResolveDartMethod(elf, debug, "getPackageName", package_fn, error) ||
        !ResolveDartMethod(elf, debug, "_MenuItemButtonState.build", menu_build, error, 0, true)) {
        return false;
    }

    // 1. Resolve _MenuItemButtonState class ID and initialized field offsets from createState().
    std::set<uintptr_t> state_cids, init_fields;
    for (size_t i = 0; i < create.count(); ++i) {
        uintptr_t target = 0;
        if (aarch64::BranchTarget(create[i], create.symbol.rva + i * 4, target)) {
            const uint32_t cid = FindAllocationCid(elf, target);
            if (cid) state_cids.insert(cid);
        }
        int field = 0;
        if (aarch64::Unscaled(create[i], kSturW, 1, 0, field) && field > 0) {
            init_fields.insert(static_cast<uintptr_t>(field));
        }
    }
    uintptr_t tmp = 0;
    if (!ResolveUniqueValue(state_cids, tmp, error, "MenuItemButton State CID")) return false;
    d.menu_state_cid = static_cast<uint32_t>(tmp);

    // 2. Disambiguate RecentsGlassPressLightMixin.glassPressLightDown / Up for MenuItemButton.
    const char *const kMenuNames[2] = {
        "RecentsGlassPressLightMixin.glassPressLightDown",
        "RecentsGlassPressLightMixin.glassPressLightUp",
    };
    uintptr_t menu_rvas[2]{};
    for (size_t role = 0; role < 2; ++role) {
        std::set<uintptr_t> methods;
        for (const auto &sym : debug.findExact(kMenuNames[role])) {
            DartMethod m{elf, sym};
            if (!m.valid() || !m.hasStandardFrame()) continue;
            for (size_t i = 2; i < m.count(); ++i) {
                int field = 0;
                if (aarch64::Unscaled(m[i], kLdurW, 0, 1, field)) {
                    if (field > 0 && init_fields.count(static_cast<uintptr_t>(field))) {
                        methods.insert(sym.rva);
                    }
                    break;
                }
            }
        }
        if (!ResolveUniqueValue(methods, menu_rvas[role], error, kMenuNames[role])) return false;
    }

    // 3. Extract _MenuItemButtonState.widget and MenuItemButton.onPressed from _MenuItemButtonState.build.
    if (!FindUniqueTaggedOffset(menu_build, kLdurW, 3, 2, d.menu_widget, error,
                                "MenuItemButton State.widget")) {
        return false;
    }
    std::set<uintptr_t> on_pressed_offsets;
    for (size_t i = 0; i + 5 <= menu_build.count(); ++i) {
        int field = 0;
        if (aarch64::Unscaled(menu_build[i], kLdurW, 2, 1, field) && field > 0 &&
            menu_build[i + 1] == 0x8b1c8042u && menu_build[i + 2] == 0xaa0203e6u &&
            (menu_build[i + 3] & 0xfc000000u) == 0x14000000u && menu_build[i + 4] == 0xaa1603e6u) {
            on_pressed_offsets.insert(static_cast<uintptr_t>(field));
        }
    }
    if (!ResolveUniqueValue(on_pressed_offsets, tmp, error, "MenuItemButton.onPressed")) {
        return false;
    }
    d.menu_on_pressed = static_cast<uint32_t>(tmp);

    // 4. Find the unique void closure invoking RecentsViewController.itemShowApplicationInfo.
    std::set<uintptr_t> closures;
    for (const auto &seg : elf.loads) {
        if (!(seg.p_flags & PF_X)) continue;
        for (size_t off = 48; off + 16 <= seg.p_filesz; off += 4) {
            const uintptr_t pc = seg.p_vaddr + off;
            uintptr_t target = 0;
            if (!aarch64::BranchTarget(elf.instruction(pc), pc, target) ||
                target != info.symbol.rva) {
                continue;
            }
            DartMethod m{elf, {{}, pc - 48, 64, STT_FUNC}};
            uint32_t stack = 0;
            int a = 0, b = 0, c = 0;
            if (m.hasStandardFrame() && aarch64::Ldr64(m[2], 0, 29, stack) && stack == 16 &&
                aarch64::Unscaled(m[3], kLdurW, 1, 0, a) && m[4] == 0x8b1c8021u &&
                aarch64::Unscaled(m[5], kLdurW, 0, 1, b) && m[6] == 0x8b1c8000u &&
                aarch64::Unscaled(m[7], kLdurW, 1, 0, c) && m[8] == 0x8b1c8021u &&
                m[15] == 0xd65f03c0u && a > 0 && b > 0 && c > 0) {
                closures.insert(m.symbol.rva);
                d.closure_context = static_cast<uint32_t>(a);
                d.context_state = static_cast<uint32_t>(b);
                d.state_controller = static_cast<uint32_t>(c);
            }
        }
    }
    uintptr_t click_rva = 0;
    if (!ResolveUniqueValue(closures, click_rva, error, "itemShowApplicationInfo void closure")) {
        return false;
    }

    // 5. Resolve controller -> TaskCardModel -> TaskInfo -> TaskKey -> packageName/userId offsets.
    std::set<uintptr_t> controller_task_offsets;
    for (size_t i = 0; i + 1 < info.count(); ++i) {
        if ((info[i] & 0xffe0001fu) == 0xd2800011u && info[i + 1] == 0xb8716820u) {
            controller_task_offsets.insert((info[i] >> 5) & 0xffffu);
        }
    }
    if (!ResolveUniqueValue(controller_task_offsets, tmp, error, "controller.task")) return false;
    d.controller_task = static_cast<uint32_t>(tmp);

    if (!FindUniqueTaggedOffset(model_key, kLdurW, 3, 1, d.model_info, error, "model.info") ||
        !FindUniqueTaggedOffset(model_key, kLdurW, 0, 1, d.info_key, error, "info.key") ||
        !FindUniqueTaggedOffset(key_hash, kLdurX, 2, 0, d.task_id, error, "task.id", 8) ||
        !FindUniqueTaggedOffset(key_hash, kLdurX, 4, 0, d.user_id, error, "task.user", 8) ||
        !FindUniqueTaggedOffset(package_fn, kLdurW, 3, 2, d.key_intent, error, "key.intent") ||
        !FindUniqueTaggedOffset(package_fn, kLdurW, 4, 2, d.component_package, error,
                                "component.package") ||
        !FindUniqueTaggedOffset(package_fn, kLdurW, 1, 4, d.top_package, error,
                                "topActivity.package") ||
        !FindUniqueTaggedOffset(package_fn, kLdurW, 4, 1, d.info_top_activity, error,
                                "info.topActivity")) {
        return false;
    }

    std::vector<std::pair<size_t, int>> intent_reads;
    for (size_t i = 0; i < package_fn.count(); ++i) {
        int val = 0;
        if (aarch64::Unscaled(package_fn[i], kLdurW, 2, 3, val)) {
            intent_reads.emplace_back(i, val);
        }
    }
    if (intent_reads.size() != 2 || package_fn[intent_reads[0].first + 2] != 0x6b16005fu ||
        intent_reads[1].first < 2 || package_fn[intent_reads[1].first - 2] != 0xaa1603e2u) {
        return Fail(error, "Intent component/package fallback chain changed");
    }
    d.intent_component = static_cast<uint32_t>(intent_reads[0].second);
    d.intent_package = static_cast<uint32_t>(intent_reads[1].second);

    const uint32_t fields[] = {
        d.menu_widget,       d.menu_on_pressed, d.closure_context,  d.context_state,
        d.state_controller,  d.controller_task, d.model_info,       d.info_key,
        d.task_id,           d.user_id,         d.key_intent,       d.intent_component,
        d.intent_package,    d.component_package, d.info_top_activity, d.top_package,
    };
    for (const uint32_t field : fields) {
        if (field > 4095 || (field % 4) != 3) {
            return Fail(error, "unsupported tagged Dart field offset: %u", field);
        }
    }

    // 6. Resolve Recents header Listener expansion layout from _TaskWidgetState._buildIcon
    // and _TaskHeaderWidgetState._buildIconLayout.
    DartMethod build_icon{elf}, build_icon_layout{elf};
    if (!ResolveDartMethod(elf, debug, "_TaskWidgetState._buildIcon", build_icon, error, 0, true) ||
        !ResolveDartMethod(elf, debug, "_TaskHeaderWidgetState._buildIconLayout", build_icon_layout,
                           error, 0, true)) {
        return false;
    }
    std::set<uintptr_t> list_add_all_rvas;
    for (const auto &sym : debug.findExact("List.addAll")) {
        list_add_all_rvas.insert(sym.rva);
    }
    if (list_add_all_rvas.empty()) {
        return Fail(error, "missing List.addAll symbol");
    }

    // _buildIcon allocates exactly 3 widgets in order: [ValueListenableBuilder, Listener, Semantics].
    std::vector<uint32_t> icon_allocs;
    for (size_t i = 0; i < build_icon.count(); ++i) {
        uintptr_t target = 0;
        if (aarch64::BranchTarget(build_icon[i], build_icon.symbol.rva + i * 4, target)) {
            const uint32_t cid = FindAllocationCid(elf, target);
            if (cid) icon_allocs.push_back(cid);
        }
    }
    if (icon_allocs.size() != 3 || icon_allocs[1] == icon_allocs[2]) {
        return Fail(error, "_TaskWidgetState._buildIcon unexpected widget alloc count: %zu",
                    icon_allocs.size());
    }
    out.header_expand.listener_cid = icon_allocs[1];
    out.header_expand.semantics_cid = icon_allocs[2];

    // Locate the unique single-task return path in _buildIconLayout:
    //   ... bl alloc(row_cid) [innerRow] ... bl alloc(flexible_cid) ... bl List.addAll
    //   ... bl alloc(row_cid) [outerRow] ; <>=4 straight-line insns> ;
    //   ldur x1, [x29, #list_slot] ; stur w1, [x0, #0xb] ; mov x15, x29 ; ldp x29, x30, [x15], #16 ; ret
    struct HeaderSite {
        uintptr_t hook_rva = 0;
        uint32_t row_cid = 0;
        uint32_t flexible_cid = 0;
        int32_t list_stack_offset = 0;
    };
    std::vector<HeaderSite> header_sites;
    for (size_t i = 24; i < build_icon_layout.count(); ++i) {
        if (build_icon_layout[i] != 0xd65f03c0u) continue; // ret
        if (build_icon_layout[i - 1] != 0xa8c179fdu || build_icon_layout[i - 2] != 0xaa1d03efu) {
            continue;
        }
        int child_off = 0, list_slot = 0;
        if (!aarch64::Unscaled(build_icon_layout[i - 3], kSturW, 1, 0, child_off) ||
            child_off != 0xb ||
            !aarch64::Unscaled(build_icon_layout[i - 4], kLdurX, 1, 29, list_slot) ||
            list_slot >= 0) {
            continue;
        }
        // Walk back to the outerRow allocation stub; require >= 4 straight-line non-branch insns.
        size_t outer_bl = 0;
        uint32_t row_cid = 0;
        bool straight_line = true;
        for (size_t j = i - 5; j + 32 > i && j > 0; --j) {
            const uint32_t w = build_icon_layout[j];
            uintptr_t tgt = 0;
            if (aarch64::BranchTarget(w, build_icon_layout.symbol.rva + j * 4, tgt)) {
                row_cid = FindAllocationCid(elf, tgt);
                if (row_cid) outer_bl = j;
                break;
            }
            // Reject conditional branches / cbz / tbz / indirect branches inside the patch window.
            if ((w & 0xfe000000u) == 0x54000000u || (w & 0x7e000000u) == 0x34000000u ||
                (w & 0x7e000000u) == 0x36000000u || (w & 0xfe000000u) == 0xd6000000u) {
                straight_line = false;
                break;
            }
        }
        if (!outer_bl || !row_cid || !straight_line || (i - 4) - (outer_bl + 1) < 4) continue;

        // Single-task branch calls List.addAll shortly before outerRow allocation.
        bool has_add_all = false;
        size_t add_all_idx = 0;
        for (size_t j = outer_bl - 1; j + 16 >= outer_bl && j > 0; --j) {
            uintptr_t tgt = 0;
            if (aarch64::BranchTarget(build_icon_layout[j], build_icon_layout.symbol.rva + j * 4,
                                      tgt) &&
                list_add_all_rvas.count(tgt)) {
                has_add_all = true;
                add_all_idx = j;
                break;
            }
        }
        if (!has_add_all) continue;

        // Verify preceding innerRow (same row_cid) followed by Flexible allocation.
        uint32_t flex_cid = 0;
        bool saw_inner_row = false;
        for (size_t j = add_all_idx; j + 120 >= add_all_idx && j > 0; --j) {
            uintptr_t tgt = 0;
            if (!aarch64::BranchTarget(build_icon_layout[j], build_icon_layout.symbol.rva + j * 4,
                                       tgt)) {
                continue;
            }
            const uint32_t cid = FindAllocationCid(elf, tgt);
            if (!cid) continue;
            if (!flex_cid && cid != row_cid) {
                // Check Flexible.flex = 1 store right after allocation (stur x?, [x0, #0x13]).
                for (size_t k = j + 1; k < std::min(j + 8, add_all_idx); ++k) {
                    int flex_off = 0;
                    if ((build_icon_layout[k] & 0xffe00fe0u) == 0xf8000000u) {
                        flex_off = static_cast<int>((build_icon_layout[k] >> 12) & 0x1ffu);
                        if (flex_off == 0x13) {
                            flex_cid = cid;
                            break;
                        }
                    }
                }
            } else if (flex_cid && cid == row_cid) {
                saw_inner_row = true;
                break;
            }
        }
        if (!flex_cid || !saw_inner_row) continue;

        header_sites.push_back({build_icon_layout.symbol.rva + (outer_bl + 1) * 4, row_cid, flex_cid,
                                static_cast<int32_t>(list_slot)});
    }
    if (header_sites.size() != 1) {
        return Fail(error, "_buildIconLayout single-task site: expected 1 candidate, found %zu",
                    header_sites.size());
    }
    out.header_expand.row_cid = header_sites[0].row_cid;
    out.header_expand.flexible_cid = header_sites[0].flexible_cid;
    out.header_expand.list_stack_offset = header_sites[0].list_stack_offset;

    // 7. Resolve gesture-line XiaoAi mutual unlock hooks & Dart layout.
    DartMethod decode_cfg{elf}, find_conflict{elf}, start_xiaoai{elf}, launch_xiaoai{elf},
        get_func_key{elf}, get_start_from{elf};
    if (!ResolveDartMethod(elf, debug, "RustLibApiImpl.sse_decode_config_item", decode_cfg, error,
                           0, true) ||
        !ResolveDartMethod(elf, debug, "_UnifiedShortcutsController.findConflict", find_conflict,
                           error, 0, true) ||
        !ResolveDartMethod(elf, debug, "GestureLineSettingsUtils._startXiaoaiVoiceService",
                           start_xiaoai, error, 0, true) ||
        !ResolveDartMethod(elf, debug, "GestureLineSettingsUtils.launchXiaoAi", launch_xiaoai,
                           error, 0, true) ||
        !ResolveDartMethod(elf, debug, "GestureLineSettingsUtils._getFunctionKey", get_func_key,
                           error, 0, true) ||
        !ResolveDartMethod(elf, debug, "GestureLineSettingsUtils._getStartFromKey", get_start_from,
                           error, 0, true)) {
        return false;
    }

    // 7a. sse_decode_config_item: locate ConfigItem alloc stub, entityType (+w) & triggerType (+x),
    // and hook 4 straight-line instructions before the epilogue (mov x15, x29; ldp; ret).
    size_t cfg_alloc_idx = 0;
    uint32_t cfg_cid = 0;
    for (size_t i = 0; i < decode_cfg.count(); ++i) {
        uintptr_t tgt = 0;
        if (aarch64::BranchTarget(decode_cfg[i], decode_cfg.symbol.rva + i * 4, tgt)) {
            const uint32_t cid = FindAllocationCid(elf, tgt);
            if (cid) {
                if (cfg_cid) {
                    return Fail(error, "sse_decode_config_item: multiple alloc stubs");
                }
                cfg_cid = cid;
                cfg_alloc_idx = i;
            }
        }
    }
    const size_t cfg_ret_idx = decode_cfg.count() - 1;
    if (!cfg_cid || decode_cfg.count() < 12 || decode_cfg[cfg_ret_idx] != 0xd65f03c0u ||
        decode_cfg[cfg_ret_idx - 1] != 0xa8c179fdu || decode_cfg[cfg_ret_idx - 2] != 0xaa1d03efu ||
        cfg_ret_idx < cfg_alloc_idx + 10) {
        return Fail(error, "sse_decode_config_item: unexpected layout/epilogue");
    }
    uint32_t entity_off = 0, trigger_off = 0;
    for (size_t i = cfg_alloc_idx + 1; i < cfg_ret_idx - 2; ++i) {
        const uint32_t w = decode_cfg[i];
        if ((w & 0xfc000000u) == 0x14000000u || (w & 0xfc000000u) == 0x94000000u ||
            (w & 0xfe000000u) == 0x54000000u || (w & 0x7e000000u) == 0x34000000u ||
            (w & 0x7e000000u) == 0x36000000u || (w & 0xfe000000u) == 0xd6000000u) {
            return Fail(error, "sse_decode_config_item: unexpected branch in init tail");
        }
        int off = 0;
        if (!entity_off && aarch64::Unscaled(w, kSturW, 1, 0, off) && off > 0 && (off % 4) == 3) {
            entity_off = static_cast<uint32_t>(off);
        } else if (entity_off && !trigger_off && aarch64::Unscaled(w, kSturX, 1, 0, off) &&
                   off > 0 && (off % 4) == 3) {
            trigger_off = static_cast<uint32_t>(off);
        }
    }
    if (!entity_off || !trigger_off) {
        return Fail(error, "sse_decode_config_item: missing entityType/triggerType stores");
    }
    const uintptr_t cfg_decode_hook_rva = decode_cfg.symbol.rva + (cfg_ret_idx - 6) * 4;
    out.gesture_line.config_item_cid = cfg_cid;
    out.gesture_line.config_entity_type_offset = entity_off;
    out.gesture_line.config_trigger_type_offset = trigger_off;

    // 7b. launchXiaoAi: locate effectiveSetting stack slot passed into _getFunctionKey
    // and verify launchXiaoAi calls _startXiaoaiVoiceService.
    std::set<int32_t> setting_slots;
    bool calls_start_service = false;
    for (size_t i = 1; i < launch_xiaoai.count(); ++i) {
        uintptr_t tgt = 0;
        if (!aarch64::BranchTarget(launch_xiaoai[i], launch_xiaoai.symbol.rva + i * 4, tgt)) {
            continue;
        }
        if (tgt == get_func_key.symbol.rva) {
            int slot = 0;
            if (aarch64::Unscaled(launch_xiaoai[i - 1], kLdurX, 1, 29, slot) && slot < 0) {
                setting_slots.insert(static_cast<int32_t>(slot));
            }
        } else if (tgt == start_xiaoai.symbol.rva) {
            calls_start_service = true;
        }
    }
    if (setting_slots.size() != 1 || !calls_start_service) {
        return Fail(error, "launchXiaoAi: failed to confirm effectiveSetting slot (%zu, svc=%d)",
                    setting_slots.size(), calls_start_service ? 1 : 0);
    }
    out.gesture_line.launch_setting_stack_offset = *setting_slots.begin();

    // 7c. _getStartFromKey: extract PP offsets for NavDoubleClick return (2nd ret) and "" (last ret).
    auto decode_pp_return = [&](size_t ret_idx, uint32_t &out_pp_off) -> bool {
        if (ret_idx < 4 || get_start_from[ret_idx - 1] != 0xa8c179fdu ||
            get_start_from[ret_idx - 2] != 0xaa1d03efu) {
            return false;
        }
        uint32_t lo = 0;
        if (aarch64::Ldr64(get_start_from[ret_idx - 3], 0, 27, lo)) {
            out_pp_off = lo;
            return true;
        }
        if (aarch64::Ldr64(get_start_from[ret_idx - 3], 0, 0, lo) &&
            (get_start_from[ret_idx - 4] & 0xffc003ffu) == 0x91400360u) {
            const uint32_t hi = ((get_start_from[ret_idx - 4] >> 10) & 0xfffu) << 12;
            out_pp_off = hi + lo;
            return true;
        }
        return false;
    };
    std::vector<uint32_t> start_from_rets;
    for (size_t i = 4; i < get_start_from.count(); ++i) {
        if (get_start_from[i] != 0xd65f03c0u) continue;
        uint32_t pp_off = 0;
        if (decode_pp_return(i, pp_off)) start_from_rets.push_back(pp_off);
    }
    if (start_from_rets.size() != 4 || !start_from_rets[1] || !start_from_rets[3]) {
        return Fail(error, "_getStartFromKey: expected 4 PP returns, found %zu",
                    start_from_rets.size());
    }
    out.gesture_line.pp_double_click_start_from = start_from_rets[1];
    out.gesture_line.pp_empty_string = start_from_rets[3];

    const uintptr_t hook_rvas[kDartHookCount] = {
        menu_rvas[0],
        menu_rvas[1],
        click_rva,
        header_sites[0].hook_rva,
        cfg_decode_hook_rva,
        find_conflict.symbol.rva,
        start_xiaoai.symbol.rva,
    };
    std::set<uintptr_t> unique_rvas;
    for (size_t i = 0; i < kDartHookCount; ++i) {
        if (!elf.capturePrefix(hook_rvas[i], out.dart_hooks[i], error)) return false;
        unique_rvas.insert(hook_rvas[i]);
    }
    if (unique_rvas.size() != kDartHookCount) {
        return Fail(error, "duplicate Dart hook target addresses");
    }

    return elf.computeIdentity(out.dart_identity, error);
}

} // namespace

bool ResolveMiuiHomeProfile(const char *launcher_path, const char *dart_path,
                            MiuiHomeProfile &out, Error &error) {
    out = {};
    if (!launcher_path || !dart_path) {
        return Fail(error, "null library path");
    }

    MappedFile launcher_file;
    ElfImage launcher_elf;
    if (!launcher_file.open(launcher_path, error) ||
        !launcher_elf.parse(launcher_file.bytes(), error) ||
        !ResolveLauncherPart(launcher_elf, out, error)) {
        return false;
    }

    MappedFile dart_file;
    ElfImage dart_elf;
    if (!dart_file.open(dart_path, error) || !dart_elf.parse(dart_file.bytes(), error) ||
        !ResolveDartPart(dart_elf, out, error)) {
        return false;
    }

    return true;
}

bool ValidateLoadedMiuiHomeProfile(const MiuiHomeProfile &profile,
                                   const LoadedImage &loaded_launcher,
                                   const LoadedImage &loaded_dart, Error &error) {
    if (!ValidateLoadedImage(profile.launcher_identity, loaded_launcher, error) ||
        !ValidateHookTarget(profile.launcher_identity, loaded_launcher.base,
                            profile.dispatch_motion, error) ||
        !ValidateHookTarget(profile.launcher_identity, loaded_launcher.base,
                            profile.read_nav_long_press_va, error) ||
        !ValidateLoadedRuntimeLayout(profile.launcher_identity, loaded_launcher.base,
                                     profile.runtime, error)) {
        return false;
    }
    if (!ValidateLoadedImage(profile.dart_identity, loaded_dart, error)) return false;
    for (size_t i = 0; i < kDartHookCount; ++i) {
        if (!ValidateHookTarget(profile.dart_identity, loaded_dart.base, profile.dart_hooks[i],
                                error)) {
            return false;
        }
    }
    return true;
}

} // namespace unihook::miuihome
