#include "../../main/cpp/hyperos/miuihome/gesture_line_xiaoai.h"
#include "../../main/cpp/hyperos/miuihome/header_tap_expander.h"
#include "../../main/cpp/hyperos/miuihome/menu_hold_state.h"
#include "../../main/cpp/hyperos/miuihome/miuihome_resolver.h"

#include <assert.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <string>
#include <sys/mman.h>

using namespace unihook::miuihome;
using namespace unihook::native::elf;

namespace {

MenuTaskInfo MakeTask(const char *pkg, int32_t id = 100, int32_t user = 0) {
    MenuTaskInfo t{};
    snprintf(t.package_name, sizeof(t.package_name), "%s", pkg);
    t.task_id = id;
    t.user_id = user;
    return t;
}

void TestMotionMoveGuard() {
    MotionMoveGuard guard;

    // Stationary hold >= 400ms does NOT cancel on UP.
    auto r = guard.onMotionEvent(MotionMoveGuard::kActionDown, 1, 1000, 1000, 500.0f, 800.0f);
    assert(r.started_new_touch && !r.cancelled_current && r.epoch == 1);
    r = guard.onMotionEvent(MotionMoveGuard::kActionMove, 1, 1000, 1250, 508.0f, 805.0f);
    assert(!r.cancelled_current && r.epoch == 1);
    r = guard.onMotionEvent(MotionMoveGuard::kActionUp, 1, 1000, 1420, 510.0f, 808.0f);
    assert(!r.cancelled_current && r.epoch == 1);

    // Short tap (< 400ms) cancels on UP.
    r = guard.onMotionEvent(MotionMoveGuard::kActionDown, 1, 2000, 2000, 500.0f, 800.0f);
    assert(r.started_new_touch && r.epoch == 2);
    r = guard.onMotionEvent(MotionMoveGuard::kActionUp, 1, 2000, 2350, 500.0f, 800.0f);
    assert(r.cancelled_current && r.epoch == 2);

    // Sliding > 64px cancels immediately during MOVE.
    r = guard.onMotionEvent(MotionMoveGuard::kActionDown, 1, 3000, 3000, 500.0f, 800.0f);
    assert(r.started_new_touch && r.epoch == 3);
    r = guard.onMotionEvent(MotionMoveGuard::kActionMove, 1, 3000, 3300, 500.0f, 900.0f);
    assert(r.cancelled_current && r.epoch == 3);

    // Multi-touch cancels immediately.
    r = guard.onMotionEvent(MotionMoveGuard::kActionDown, 1, 4000, 4000, 500.0f, 800.0f);
    assert(r.started_new_touch && r.epoch == 4);
    r = guard.onMotionEvent(MotionMoveGuard::kActionPointerDown, 2, 4000, 4200, 500.0f, 800.0f);
    assert(r.cancelled_current && r.epoch == 4);

    // ACTION_CANCEL cancels immediately.
    r = guard.onMotionEvent(MotionMoveGuard::kActionDown, 1, 5000, 5000, 500.0f, 800.0f);
    assert(r.started_new_touch && r.epoch == 5);
    r = guard.onMotionEvent(MotionMoveGuard::kActionCancel, 1, 5000, 5200, 500.0f, 800.0f);
    assert(r.cancelled_current && r.epoch == 5);
}

void TestMenuUiHoldState() {
    MenuUiHoldState hold;
    const auto tg = MakeTask("org.telegram.messenger.web", 6910, 0);
    const auto other = MakeTask("com.android.settings", 6916, 0);

    // 1. Worker already fired at 500ms while holding -> MenuClick MUST be consumed without re-firing.
    hold.begin(tg, /*gen=*/1, /*touch_epoch=*/10, /*now_ms=*/1000);
    hold.finish(1700);
    bool needs_fire = true;
    assert(hold.matchesClickForConsume(tg, /*fired=*/1, /*enabled=*/1, /*cancelled=*/0, 1705,
                                       needs_fire));
    assert(!needs_fire);
    // Different task never matches.
    assert(!hold.matchesClickForConsume(other, 1, 1, 0, 1705, needs_fire));

    // 2. Short tap (< 400ms) -> never consumed.
    hold.begin(tg, /*gen=*/2, /*touch_epoch=*/11, /*now_ms=*/2000);
    hold.finish(2350);
    assert(!hold.matchesClickForConsume(tg, /*fired=*/1, /*enabled=*/2, /*cancelled=*/11, 2355,
                                        needs_fire));

    // 3. Edge case: released right at 405ms before worker poll woke up -> consume AND trigger FireNow.
    hold.begin(tg, /*gen=*/3, /*touch_epoch=*/12, /*now_ms=*/3000);
    hold.finish(3405);
    assert(hold.matchesClickForConsume(tg, /*fired=*/1, /*enabled=*/3, /*cancelled=*/0, 3406,
                                       needs_fire));
    assert(needs_fire);

    // 4. Feature disabled (enabled_gen != gen) -> never consumed even after 600ms.
    hold.begin(tg, /*gen=*/4, /*touch_epoch=*/13, /*now_ms=*/4000);
    hold.finish(4650);
    assert(!hold.matchesClickForConsume(tg, /*fired=*/1, /*enabled=*/3, /*cancelled=*/0, 4655,
                                        needs_fire));

    // 5. Touch cancelled by movement (>64px) -> never consumed.
    hold.begin(tg, /*gen=*/5, /*touch_epoch=*/14, /*now_ms=*/5000);
    hold.finish(5700);
    assert(!hold.matchesClickForConsume(tg, /*fired=*/1, /*enabled=*/5, /*cancelled=*/14, 5705,
                                        needs_fire));
}

void TestHeaderTapExpander() {
    using unihook::native::dart::DartHeapReader;
    using unihook::native::dart::DartVmAbi;

    // Allocate a small buffer above 4GB if possible, else map at a high hint so isObject() holds.
    void *mem = mmap(reinterpret_cast<void *>(0x200000000ull), 4096, PROT_READ | PROT_WRITE,
                     MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
    assert(mem != MAP_FAILED);
    auto *base = static_cast<uint8_t *>(mem);
    const uintptr_t base_addr = reinterpret_cast<uintptr_t>(base);
    // Ensure heap_base matches upper 32 bits of base_addr.
    const uintptr_t heap_base = base_addr & ~uintptr_t{0xffffffffull};
    if (heap_base == 0) {
        munmap(mem, 4096);
        return; // Skip on 32-bit or low-VA test hosts where tagged pointers <= 0x100000000
    }

    auto make_obj = [&](size_t off, uint32_t cid, uint8_t gc_byte = 0x01) -> uintptr_t {
        uint64_t hdr = (static_cast<uint64_t>(cid) << 12) | gc_byte;
        memcpy(base + off, &hdr, sizeof(hdr));
        return base_addr + off + 1; // Dart tagged heap pointer
    };
    auto write_u32 = [&](uintptr_t obj, uint32_t field_off, uint32_t val) {
        memcpy(reinterpret_cast<void *>(obj + field_off), &val, sizeof(val));
    };

    const uintptr_t null_obj = make_obj(0x000, 1);
    const uintptr_t outer_list = make_obj(0x040, 100);
    const uintptr_t outer_data = make_obj(0x080, 101);
    const uintptr_t flexible = make_obj(0x0c0, 8472);
    const uintptr_t inner_row = make_obj(0x100, 8295);
    const uintptr_t inner_list = make_obj(0x140, 100);
    const uintptr_t inner_data = make_obj(0x180, 101);
    const uintptr_t semantics = make_obj(0x1c0, 8418);
    const uintptr_t listener = make_obj(0x200, 8416);
    const uintptr_t badge_icon = make_obj(0x240, 9000);
    const uintptr_t spacer = make_obj(0x280, 9001);
    const uintptr_t title_flex = make_obj(0x2c0, 8472);

    // Wire original tree: outer_list[0]=flexible -> inner_row([semantics->listener->badge_icon, spacer, title_flex])
    write_u32(outer_list, 0x0b, 2); // SMI len = 1
    write_u32(outer_list, 0x0f, static_cast<uint32_t>(outer_data));
    write_u32(outer_data, 0x0f, static_cast<uint32_t>(flexible));
    write_u32(flexible, 0x0b, static_cast<uint32_t>(inner_row));
    write_u32(inner_row, 0x0b, static_cast<uint32_t>(inner_list));
    write_u32(inner_list, 0x0b, 6); // SMI len = 3
    write_u32(inner_list, 0x0f, static_cast<uint32_t>(inner_data));
    write_u32(inner_data, 0x0f, static_cast<uint32_t>(semantics));
    write_u32(inner_data, 0x13, static_cast<uint32_t>(spacer));
    write_u32(inner_data, 0x17, static_cast<uint32_t>(title_flex));
    write_u32(semantics, 0x0b, static_cast<uint32_t>(listener));
    write_u32(listener, 0x0b, static_cast<uint32_t>(badge_icon));

    uintptr_t fake_stack[16]{};
    fake_stack[10] = outer_list;
    const uintptr_t fake_fp = reinterpret_cast<uintptr_t>(&fake_stack[10]) + 0x48;

    HeaderExpandLayout layout{};
    layout.row_cid = 8295;
    layout.flexible_cid = 8472;
    layout.semantics_cid = 8418;
    layout.listener_cid = 8416;
    layout.list_stack_offset = -0x48;

    DartVmAbi abi{94, 7, 15, 0x1f};
    DartHeapReader reader{heap_base, null_obj, abi};

    // 1. If a write barrier would be triggered (old parent bit + new child bit), must skip cleanly.
    const uint64_t barrier_mask = 0x04;
    base[0x0c0] = 0x10; // parent old bit -> (0x10 >> 2) == 0x04
    base[0x200] = 0x04; // child new bit
    assert(!TryExpandTaskHeaderListener(reader, fake_fp, barrier_mask, layout));
    assert(reader.readCompressedField(flexible, 0x0b) == inner_row);

    // 2. Young-gen objects (no barrier needed) -> rewires cleanly!
    base[0x0c0] = 0x01;
    base[0x200] = 0x01;
    assert(TryExpandTaskHeaderListener(reader, fake_fp, barrier_mask, layout));
    assert(reader.readCompressedField(flexible, 0x0b) == listener);
    assert(reader.readCompressedField(listener, 0x0b) == inner_row);
    assert(reader.readCompressedField(semantics, 0x0b) == badge_icon);

    // 3. Re-running on already-rewired tree is a safe no-op (flexible.child is listener, not row).
    assert(!TryExpandTaskHeaderListener(reader, fake_fp, barrier_mask, layout));

    munmap(mem, 4096);
}

void TestGestureLineXiaoAiMutual() {
    using unihook::native::dart::DartHeapReader;
    using unihook::native::dart::DartVmAbi;

    void *mem = mmap(reinterpret_cast<void *>(0x200000000ull), 8192, PROT_READ | PROT_WRITE,
                     MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
    assert(mem != MAP_FAILED);
    auto *base = static_cast<uint8_t *>(mem);
    const uintptr_t base_addr = reinterpret_cast<uintptr_t>(base);
    const uintptr_t heap_base = base_addr & ~uintptr_t{0xffffffffull};
    if (heap_base == 0) {
        munmap(mem, 8192);
        return;
    }

    size_t cursor = 0;
    auto alloc_obj = [&](size_t size, uint32_t cid) -> uintptr_t {
        cursor = (cursor + 15u) & ~size_t{15u};
        const size_t off = cursor;
        cursor += size;
        assert(cursor <= 8192);
        uint64_t hdr = (static_cast<uint64_t>(cid) << 12) | 0x01u;
        memcpy(base + off, &hdr, sizeof(hdr));
        return base_addr + off + 1;
    };
    auto make_str = [&](const char *text) -> uintptr_t {
        const size_t len = strlen(text);
        const uintptr_t ptr = alloc_obj(16 + len + 8, 94);
        const uint32_t smi_len = static_cast<uint32_t>(len << 1);
        memcpy(reinterpret_cast<void *>(ptr + 7), &smi_len, sizeof(smi_len));
        if (len) memcpy(reinterpret_cast<void *>(ptr + 15), text, len);
        return ptr;
    };
    auto make_cfg = [&](uintptr_t entity_str, int64_t trigger_mask) -> uintptr_t {
        const uintptr_t ptr = alloc_obj(64, 4007);
        const uint32_t comp = static_cast<uint32_t>(entity_str);
        memcpy(reinterpret_cast<void *>(ptr + 7), &comp, sizeof(comp));
        memcpy(reinterpret_cast<void *>(ptr + 11), &trigger_mask, sizeof(trigger_mask));
        return ptr;
    };

    const uintptr_t null_obj = alloc_obj(16, 1);
    const uintptr_t s_va = make_str("VoiceAssistant");
    const uintptr_t s_sr = make_str("VoiceAssistantScreenRecognizer");
    const uintptr_t s_vi = make_str("VoiceAssistantVoiceInput");
    const uintptr_t s_ib = make_str("VoiceAssistantIntentBall");
    const uintptr_t s_cts = make_str("launch_google_search");
    const uintptr_t s_lp = make_str("NavLongPress");
    const uintptr_t s_dc = make_str("NavDoubleClick");
    const uintptr_t s_ssh = make_str("SideSlideHold");
    const uintptr_t s_lp_from = make_str("long_press_fullscreen_gesture_line");
    const uintptr_t s_dc_from = make_str("double_click_full_screen_gesture_line");
    const uintptr_t s_wake = make_str("wake_up_voice_assist");
    const uintptr_t s_recog = make_str("start_screen_recognition");
    const uintptr_t s_empty = make_str("");

    DartVmAbi abi{94, 7, 15, 0x1f};
    DartHeapReader reader{heap_base, null_obj, abi};

    GestureLineXiaoAiLayout layout{};
    layout.config_item_cid = 4007;
    layout.config_entity_type_offset = 7;
    layout.config_trigger_type_offset = 11;
    layout.launch_setting_stack_offset = -0x98;
    layout.pp_double_click_start_from = 0x20;
    layout.pp_empty_string = 0x10;

    // 1. ConfigItem unlock: ScreenRecognizer (0x2), VoiceAssistant (0x4), VoiceInput (0x2) -> 0x6.
    const uintptr_t cfg_sr = make_cfg(s_sr, kTriggerNavLongPress);
    const uintptr_t cfg_va = make_cfg(s_va, kTriggerNavDoubleClick);
    const uintptr_t cfg_vi = make_cfg(s_vi, kTriggerNavLongPress);
    const uintptr_t cfg_ib = make_cfg(s_ib, 0x40);
    const uintptr_t cfg_cts = make_cfg(s_cts, kTriggerNavLongPress);

    assert(TryUnlockXiaoAiConfigItem(reader, cfg_sr, layout));
    assert(reader.readInt64Field(cfg_sr, 11) == kTriggerGestureLineMask);
    assert(!TryUnlockXiaoAiConfigItem(reader, cfg_sr, layout)); // idempotent

    assert(TryUnlockXiaoAiConfigItem(reader, cfg_va, layout));
    assert(reader.readInt64Field(cfg_va, 11) == kTriggerGestureLineMask);

    assert(TryUnlockXiaoAiConfigItem(reader, cfg_vi, layout));
    assert(reader.readInt64Field(cfg_vi, 11) == kTriggerGestureLineMask);

    // Non-mutual entities (IntentBall, Circle to Search) stay untouched.
    assert(!TryUnlockXiaoAiConfigItem(reader, cfg_ib, layout));
    assert(reader.readInt64Field(cfg_ib, 11) == 0x40);
    assert(!TryUnlockXiaoAiConfigItem(reader, cfg_cts, layout));
    assert(reader.readInt64Field(cfg_cts, 11) == kTriggerNavLongPress);

    // 2. Conflict suppression: only NavLongPress/NavDoubleClick with the 3 mutual XiaoAi entities.
    assert(ShouldSuppressGestureLineConflict(reader, s_dc, s_sr));
    assert(ShouldSuppressGestureLineConflict(reader, s_lp, s_va));
    assert(ShouldSuppressGestureLineConflict(reader, s_dc, s_vi));
    assert(!ShouldSuppressGestureLineConflict(reader, s_ssh, s_ib));
    assert(!ShouldSuppressGestureLineConflict(reader, s_dc, s_cts));

    // 3. Runtime VoiceService launch rewrite:
    uint64_t fake_pp[8]{};
    fake_pp[0x10 / 8] = s_empty;
    fake_pp[0x20 / 8] = s_dc_from;
    uint64_t fake_stack[32]{};
    const uintptr_t fake_fp = reinterpret_cast<uintptr_t>(&fake_stack[28]);

    // 3a. NavLongPress + VoiceAssistant (text input) -> rewrite startFrom to double_click_...
    uint64_t regs[31]{};
    regs[1] = s_lp;
    regs[2] = s_lp_from;
    regs[3] = s_wake;
    regs[27] = reinterpret_cast<uintptr_t>(fake_pp);
    regs[29] = fake_fp;
    memcpy(reinterpret_cast<void *>(fake_fp - 0x98), &s_va, sizeof(s_va));
    assert(TryRewriteXiaoAiVoiceLaunch(reader, regs, layout));
    assert(regs[2] == s_dc_from);
    assert(regs[3] == s_wake);

    // 3b. NavDoubleClick + VoiceAssistantVoiceInput (voice input) -> clear startFrom & functionKey.
    regs[1] = s_dc;
    regs[2] = s_dc_from;
    regs[3] = s_wake;
    memcpy(reinterpret_cast<void *>(fake_fp - 0x98), &s_vi, sizeof(s_vi));
    assert(TryRewriteXiaoAiVoiceLaunch(reader, regs, layout));
    assert(regs[2] == s_empty);
    assert(regs[3] == s_empty);

    // 3c. NavDoubleClick + VoiceAssistantScreenRecognizer -> untouched (native works as-is).
    regs[1] = s_dc;
    regs[2] = s_dc_from;
    regs[3] = s_recog;
    memcpy(reinterpret_cast<void *>(fake_fp - 0x98), &s_sr, sizeof(s_sr));
    assert(!TryRewriteXiaoAiVoiceLaunch(reader, regs, layout));
    assert(regs[2] == s_dc_from);
    assert(regs[3] == s_recog);

    // 3d. NavDoubleClick + VoiceAssistant (native text input) -> untouched.
    regs[1] = s_dc;
    regs[2] = s_dc_from;
    regs[3] = s_wake;
    memcpy(reinterpret_cast<void *>(fake_fp - 0x98), &s_va, sizeof(s_va));
    assert(!TryRewriteXiaoAiVoiceLaunch(reader, regs, layout));
    assert(regs[2] == s_dc_from);
    assert(regs[3] == s_wake);

    munmap(mem, 8192);
}

void TestApkResolution(const char *apk_path) {
    const std::string launcher_entry = std::string(apk_path) + "!/lib/arm64-v8a/libapp_launcher.so";
    const std::string dart_entry = std::string(apk_path) + "!/lib/arm64-v8a/libapp.so";
    MiuiHomeProfile profile{};
    Error error{};
    if (!ResolveMiuiHomeProfile(launcher_entry.c_str(), dart_entry.c_str(), profile, error)) {
        fprintf(stderr, "ResolveMiuiHomeProfile(%s) failed: %s\n", apk_path, error.message);
        assert(false);
    }
    assert(profile.runtime.runtime_slot_rva != 0);
    assert(profile.runtime.runtime_state_rva == profile.runtime.runtime_slot_rva + 8);
    assert(profile.runtime.string_vtable_rva != 0);
    assert(profile.dispatch_motion.rva != 0);
    assert(profile.read_nav_long_press_va.rva != 0);
    assert(profile.dart_abi.one_byte_string_cid == 94);
    assert(profile.dart_abi.string_length_offset == 7);
    assert(profile.dart_abi.string_data_offset == 15);
    assert(profile.dart_abi.closure_entry_offset == 0x1f);
    assert(profile.dart_layout.menu_state_cid != 0);
    assert(profile.dart_hooks[kDartSlotMenuDown].rva != 0);
    assert(profile.dart_hooks[kDartSlotMenuUp].rva != 0);
    assert(profile.dart_hooks[kDartSlotMenuClick].rva != 0);
    assert(profile.dart_hooks[kDartSlotHeaderLayout].rva != 0);
    assert(profile.dart_hooks[kDartSlotConfigItemDecode].rva != 0);
    assert(profile.dart_hooks[kDartSlotShortcutConflict].rva != 0);
    assert(profile.dart_hooks[kDartSlotStartXiaoAiService].rva != 0);
    assert(profile.header_expand.row_cid != 0);
    assert(profile.header_expand.flexible_cid != 0);
    assert(profile.header_expand.semantics_cid != 0);
    assert(profile.header_expand.listener_cid != 0);
    assert(profile.header_expand.list_stack_offset < 0);
    assert(profile.gesture_line.config_item_cid != 0);
    assert(profile.gesture_line.config_entity_type_offset == 7);
    assert(profile.gesture_line.config_trigger_type_offset == 11);
    assert(profile.gesture_line.launch_setting_stack_offset < 0);
    assert(profile.gesture_line.pp_double_click_start_from != 0);
    assert(profile.gesture_line.pp_empty_string == 0xf8);
    printf("Resolved %s cleanly: motion=%#lx nav_lp=%#lx down=%#lx up=%#lx click=%#lx hdr=%#lx "
           "cfg=%#lx conflict=%#lx start_va=%#lx cfg_cid=%u pp=(%#x,%#x) slot=%d\n",
           apk_path, static_cast<unsigned long>(profile.dispatch_motion.rva),
           static_cast<unsigned long>(profile.read_nav_long_press_va.rva),
           static_cast<unsigned long>(profile.dart_hooks[kDartSlotMenuDown].rva),
           static_cast<unsigned long>(profile.dart_hooks[kDartSlotMenuUp].rva),
           static_cast<unsigned long>(profile.dart_hooks[kDartSlotMenuClick].rva),
           static_cast<unsigned long>(profile.dart_hooks[kDartSlotHeaderLayout].rva),
           static_cast<unsigned long>(profile.dart_hooks[kDartSlotConfigItemDecode].rva),
           static_cast<unsigned long>(profile.dart_hooks[kDartSlotShortcutConflict].rva),
           static_cast<unsigned long>(profile.dart_hooks[kDartSlotStartXiaoAiService].rva),
           profile.gesture_line.config_item_cid, profile.gesture_line.pp_double_click_start_from,
           profile.gesture_line.pp_empty_string, profile.gesture_line.launch_setting_stack_offset);
}

} // namespace

int main(int argc, char **argv) {
    TestMotionMoveGuard();
    TestMenuUiHoldState();
    TestHeaderTapExpander();
    TestGestureLineXiaoAiMutual();
    for (int i = 1; i < argc; ++i) {
        TestApkResolution(argv[i]);
    }
    printf("All native miuihome tests passed.\n");
    return 0;
}
