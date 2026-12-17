#include "../../main/cpp/miuihome/menu_hold_state.h"
#include "../../main/cpp/miuihome/miuihome_resolver.h"

#include <assert.h>
#include <stdio.h>
#include <string.h>
#include <string>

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
    printf("Resolved %s cleanly: motion=%#lx down=%#lx up=%#lx click=%#lx menu_cid=%u str_cid=%u\n",
           apk_path, static_cast<unsigned long>(profile.dispatch_motion.rva),
           static_cast<unsigned long>(profile.dart_hooks[kDartSlotMenuDown].rva),
           static_cast<unsigned long>(profile.dart_hooks[kDartSlotMenuUp].rva),
           static_cast<unsigned long>(profile.dart_hooks[kDartSlotMenuClick].rva),
           profile.dart_layout.menu_state_cid, profile.dart_abi.one_byte_string_cid);
}

} // namespace

int main(int argc, char **argv) {
    TestMotionMoveGuard();
    TestMenuUiHoldState();
    for (int i = 1; i < argc; ++i) {
        TestApkResolution(argv[i]);
    }
    printf("All native miuihome tests passed.\n");
    return 0;
}
