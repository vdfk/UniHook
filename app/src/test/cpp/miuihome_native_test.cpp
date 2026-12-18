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
    assert(profile.dart_abi.one_byte_string_cid == 94);
    assert(profile.dart_abi.string_length_offset == 7);
    assert(profile.dart_abi.string_data_offset == 15);
    assert(profile.dart_abi.closure_entry_offset == 0x1f);
    assert(profile.dart_layout.menu_state_cid != 0);
    assert(profile.dart_hooks[kDartSlotMenuDown].rva != 0);
    assert(profile.dart_hooks[kDartSlotMenuUp].rva != 0);
    assert(profile.dart_hooks[kDartSlotMenuClick].rva != 0);
    assert(profile.dart_hooks[kDartSlotHeaderLayout].rva != 0);
    assert(profile.header_expand.row_cid != 0);
    assert(profile.header_expand.flexible_cid != 0);
    assert(profile.header_expand.semantics_cid != 0);
    assert(profile.header_expand.listener_cid != 0);
    assert(profile.header_expand.list_stack_offset < 0);
    printf("Resolved %s cleanly: motion=%#lx down=%#lx up=%#lx click=%#lx hdr=%#lx menu_cid=%u hdr_cids=(%u,%u,%u,%u) slot=%d\n",
           apk_path, static_cast<unsigned long>(profile.dispatch_motion.rva),
           static_cast<unsigned long>(profile.dart_hooks[kDartSlotMenuDown].rva),
           static_cast<unsigned long>(profile.dart_hooks[kDartSlotMenuUp].rva),
           static_cast<unsigned long>(profile.dart_hooks[kDartSlotMenuClick].rva),
           static_cast<unsigned long>(profile.dart_hooks[kDartSlotHeaderLayout].rva),
           profile.dart_layout.menu_state_cid, profile.header_expand.row_cid,
           profile.header_expand.flexible_cid, profile.header_expand.semantics_cid,
           profile.header_expand.listener_cid, profile.header_expand.list_stack_offset);
}

} // namespace

int main(int argc, char **argv) {
    TestMotionMoveGuard();
    TestMenuUiHoldState();
    TestHeaderTapExpander();
    for (int i = 1; i < argc; ++i) {
        TestApkResolution(argv[i]);
    }
    printf("All native miuihome tests passed.\n");
    return 0;
}
