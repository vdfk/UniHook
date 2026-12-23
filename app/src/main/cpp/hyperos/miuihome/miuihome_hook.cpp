#include "miuihome_hook.h"
#include "../../core/dart_aot.h"
#include "../../core/native_api.h"
#include "../../core/native_hook_backend.h"
#include "../../core/process_util.h"
#include "../../core/safe_mode_guard.h"
#include "../hyos_runtime.h"
#include "menu_hold_state.h"
#include "miuihome_resolver.h"

#include <android/log.h>
#include <atomic>
#include <dlfcn.h>
#include <limits.h>
#include <poll.h>
#include <pthread.h>
#include <stdint.h>
#include <stdio.h>
#include <string.h>
#include <sys/eventfd.h>
#include <sys/syscall.h>
#include <time.h>
#include <unistd.h>

extern "C" {
__attribute__((visibility("hidden"))) void *unihook_dart_originals[7]{};
void UniHookDartSlot0();
void UniHookDartSlot1();
void UniHookDartSlot2();
void UniHookDartSlot3();
void UniHookDartSlot4();
void UniHookDartSlot5();
void UniHookDartSlot6();
}

namespace unihook::miuihome {
namespace {

constexpr char kTag[] = "UniHookMiuiHome";
constexpr char kLauncherProcess[] = "com.miui.home";
constexpr char kLauncherLib[] = "libapp_launcher.so";
constexpr char kDartLib[] = "libapp.so";
constexpr char kConfigAuthority[] = "com.vdfk.unihook.native_config";
constexpr char kConfigMethod[] = "get_features";
constexpr char kReportSafeModeMethod[] = "report_safe_mode_miui_home";
constexpr char kSafeModeEnabledKey[] = "safe_mode_enabled";
constexpr char kSafeModeEpochBitPrefix[] = "safe_mode_miui_home_epoch_b";
constexpr uint32_t kSafeModeEpochBitCount = 16u;
constexpr char kOpenAospFeatureKey[] = "miui_home_open_aosp_settings";
constexpr char kHeaderExpandFeatureKey[] = "miui_home_expand_header_settings_tap";
constexpr char kGestureLineMutualFeatureKey[] = "miui_home_gesture_line_xiaoai_mutual";
constexpr int64_t kConfigRefreshDebounceMs = 1000;
constexpr char kSettingsPkg[] = "com.android.settings";
constexpr char kSubSettingsCls[] = "com.android.settings.SubSettings";
constexpr char kShowFragmentExtra[] = ":settings:show_fragment";
constexpr char kAppInfoFragment[] =
    "com.android.settings.applications.appinfo.AppInfoDashboardFragment";
constexpr uint32_t kFlagActivityNewTask = 0x10000000u;

using DispatchMotionFn = uint64_t (*)(void *engine, void *motion_event, void *arg2, void *arg3,
                                      uint32_t arg4);
using ReadNavLongPressVaFn = bool (*)();

enum class EventKind : uint32_t { MenuBegin = 1, MenuEnd = 2, FireNow = 3 };

struct WorkerEvent {
    EventKind kind{};
    MenuTaskInfo task{};
    uint64_t generation = 0;
    uint64_t touch_epoch = 0;
    int64_t time_ms = 0;
};

constexpr size_t kQueueSize = 32;

// Written once before hooks are installed; read-only afterward.
MiuiHomeProfile g_profile{};
uintptr_t g_dart_base = 0;
uintptr_t g_launcher_base = 0;

native::hyos::IntentApi g_intent_api{};
native::hyos::MotionApi g_motion_api{};
native::hyos::ContentResolverApi g_resolver_api{};
native::hyos::TaskStackApi g_task_stack_api{};
native::hyos::HapticApi g_haptic_api{};
DispatchMotionFn g_original_dispatch_motion = nullptr;
ReadNavLongPressVaFn g_original_read_nav_long_press_va = nullptr;

std::atomic<pid_t> g_worker_pid{0};
std::atomic<void *> g_launcher_handle{nullptr};
std::atomic<int> g_event_fd{-1};

// Cross-thread atomic touch, feature flag & firing state.
std::atomic<uint64_t> g_touch_epoch{0};
std::atomic<uint64_t> g_cancelled_touch_epoch{0};
std::atomic<uint64_t> g_enabled_generation{0};
std::atomic<uint64_t> g_fired_generation{0};
std::atomic<bool> g_open_aosp_enabled{false};
std::atomic<bool> g_header_expand_enabled{false};
std::atomic<bool> g_gesture_line_mutual_enabled{false};
std::atomic<bool> g_safe_mode_enabled{true};
std::atomic<uint32_t> g_safe_mode_remote_epoch{0};
std::atomic<bool> g_flags_primed{false};
std::atomic<bool> g_config_refresh_requested{true};
std::atomic<int64_t> g_last_config_refresh_ms{0};

// Safe mode guard state (accessed only on WorkerThread during startup/disarm).
char g_guard_path[512]{};
int64_t g_guard_module_fp = 0;
int64_t g_guard_target_fp = 0;
uint32_t g_guard_armed_epoch = 0;
bool g_guard_armed = false;

// Owning Dart UI thread state (only accessed on owning Dart thread).
std::atomic<uintptr_t> g_owner_thread{0};
uintptr_t g_owner_heap = 0;
MenuUiHoldState g_ui_hold{};
uint64_t g_next_generation = 0;

// Input/main thread state (only accessed in OnDispatchPointerMotionEvent).
MotionMoveGuard g_motion_guard{};

// Lock-free SPSC queue: producer = owning Dart UI thread, consumer = worker thread.
WorkerEvent g_queue[kQueueSize]{};
std::atomic<uint32_t> g_write_idx{0};
std::atomic<uint32_t> g_read_idx{0};
std::atomic<bool> g_queue_overflow{false};

int64_t NowMonotonicMs() {
    timespec ts{};
    syscall(SYS_clock_gettime, CLOCK_MONOTONIC, &ts);
    return static_cast<int64_t>(ts.tv_sec) * 1000 + static_cast<int64_t>(ts.tv_nsec) / 1000000;
}

int64_t NowWallMs() {
    timespec ts{};
    syscall(SYS_clock_gettime, CLOCK_REALTIME, &ts);
    return static_cast<int64_t>(ts.tv_sec) * 1000 + static_cast<int64_t>(ts.tv_nsec) / 1000000;
}

int64_t ComputeSelfModuleFingerprint() {
    Dl_info info{};
    if (dladdr(reinterpret_cast<const void *>(&Init), &info) == 0 || !info.dli_fname) {
        __android_log_print(ANDROID_LOG_WARN, kTag,
                            "SafeMode: dladdr failed for self module; fingerprint=0");
        return 0;
    }
    const int64_t fp = native::safemode::ComputeFileFingerprint(info.dli_fname);
    if (fp == 0) {
        __android_log_print(ANDROID_LOG_WARN, kTag,
                            "SafeMode: stat failed for module path '%s'; fingerprint=0",
                            info.dli_fname);
    }
    return fp;
}

void ReadSafeModeFromBundle(void *bundle, bool &safe_mode_enabled, uint32_t &remote_epoch) {
    bool enabled = true;
    if (g_intent_api.readBundleBoolean(bundle, kSafeModeEnabledKey, enabled)) {
        safe_mode_enabled = enabled;
    } else {
        safe_mode_enabled = true;
    }
    uint32_t epoch = 0u;
    for (uint32_t bit = 0u; bit < kSafeModeEpochBitCount; ++bit) {
        char key[48]{};
        snprintf(key, sizeof(key), "%s%u", kSafeModeEpochBitPrefix, bit);
        bool bit_val = false;
        if (g_intent_api.readBundleBoolean(bundle, key, bit_val) && bit_val) {
            epoch |= (1u << bit);
        }
    }
    remote_epoch = epoch;
}

bool QuerySafeModeConfig(bool &safe_mode_enabled, uint32_t &remote_epoch) {
    void *bundle = g_resolver_api.callBundle(kConfigAuthority, kConfigMethod);
    if (!bundle) return false;
    ReadSafeModeFromBundle(bundle, safe_mode_enabled, remote_epoch);
    g_intent_api.dropBundle(bundle);
    g_safe_mode_enabled.store(safe_mode_enabled, std::memory_order_release);
    g_safe_mode_remote_epoch.store(remote_epoch, std::memory_order_release);
    return true;
}

void ReportSafeModeTrip() {
    void *reply = g_resolver_api.callBundle(kConfigAuthority, kReportSafeModeMethod);
    if (reply) g_intent_api.dropBundle(reply);
}

void WakeWorker() {
    const int fd = g_event_fd.load(std::memory_order_relaxed);
    if (fd >= 0) {
        const uint64_t one = 1;
        syscall(SYS_write, fd, &one, sizeof(one));
    }
}

bool EnqueueEvent(const WorkerEvent &ev) {
    const uint32_t w = g_write_idx.load(std::memory_order_relaxed);
    if (w - g_read_idx.load(std::memory_order_acquire) >= kQueueSize) {
        g_queue_overflow.store(true, std::memory_order_release);
        WakeWorker();
        return false;
    }
    g_queue[w % kQueueSize] = ev;
    g_write_idx.store(w + 1, std::memory_order_release);
    WakeWorker();
    return true;
}

bool DequeueEvent(WorkerEvent &out) {
    const uint32_t r = g_read_idx.load(std::memory_order_relaxed);
    if (r == g_write_idx.load(std::memory_order_acquire)) return false;
    out = g_queue[r % kQueueSize];
    g_read_idx.store(r + 1, std::memory_order_release);
    return true;
}

bool ExtractTaskFromModel(const native::dart::DartHeapReader &reader, uintptr_t model_ptr,
                          MenuTaskInfo &out) {
    const auto &d = g_profile.dart_layout;
    const uintptr_t info = reader.readCompressedField(model_ptr, d.model_info);
    const uintptr_t key = reader.readCompressedField(info, d.info_key);
    if (!reader.isObject(key)) return false;

    const int64_t id = reader.readInt64Field(key, d.task_id);
    const int64_t user = reader.readInt64Field(key, d.user_id);
    if (id < 0 || id > INT32_MAX || user < 0 || user > 10000) return false;

    const uintptr_t intent = reader.readCompressedField(key, d.key_intent);
    const uintptr_t component = reader.readCompressedField(intent, d.intent_component);
    const uintptr_t comp_pkg = reader.readCompressedField(component, d.component_package);
    if (!reader.readPackageName(comp_pkg, out.package_name)) {
        const uintptr_t top = reader.readCompressedField(info, d.info_top_activity);
        const uintptr_t top_pkg = reader.readCompressedField(top, d.top_package);
        if (!reader.readPackageName(top_pkg, out.package_name) &&
            !reader.readPackageName(reader.readCompressedField(intent, d.intent_package),
                                    out.package_name)) {
            return false;
        }
    }
    out.task_id = static_cast<int32_t>(id);
    out.user_id = static_cast<int32_t>(user);
    return true;
}

bool ExtractMenuTask(const native::dart::DartHeapReader &reader, uintptr_t closure_ptr,
                     MenuTaskInfo &out) {
    const uintptr_t expected_entry = g_dart_base + g_profile.dart_hooks[kDartSlotMenuClick].rva;
    if (reader.readClosureEntryPoint(closure_ptr) != expected_entry) return false;

    const auto &d = g_profile.dart_layout;
    const uintptr_t ctx = reader.readCompressedField(closure_ptr, d.closure_context);
    const uintptr_t state = reader.readCompressedField(ctx, d.context_state);
    const uintptr_t controller = reader.readCompressedField(state, d.state_controller);
    const uintptr_t task_model = reader.readCompressedField(controller, d.controller_task);
    return ExtractTaskFromModel(reader, task_model, out);
}

uint64_t OnDispatchPointerMotionEvent(void *engine, void *motion_event, void *arg2, void *arg3,
                                      uint32_t arg4) {
    if (motion_event && g_motion_api.isReady()) {
        const int32_t action = g_motion_api.getActionMasked(motion_event);
        const size_t pointers = g_motion_api.getPointerCount(motion_event);
        const int64_t down_ms = g_motion_api.getDownTime(motion_event);
        const int64_t event_ms = g_motion_api.getEventTime(motion_event);
        const float x = pointers > 0 ? g_motion_api.getX(motion_event) : 0.0f;
        const float y = pointers > 0 ? g_motion_api.getY(motion_event) : 0.0f;
        const auto res = g_motion_guard.onMotionEvent(action, pointers, down_ms, event_ms, x, y);
        if (res.started_new_touch) {
            g_touch_epoch.store(res.epoch, std::memory_order_release);
            if (res.cancelled_current) {
                g_cancelled_touch_epoch.store(res.epoch, std::memory_order_release);
            }
            const int64_t now_ms = NowMonotonicMs();
            const int64_t last_ms = g_last_config_refresh_ms.load(std::memory_order_acquire);
            if (now_ms - last_ms >= kConfigRefreshDebounceMs) {
                g_config_refresh_requested.store(true, std::memory_order_release);
            }
            WakeWorker();
        } else if (res.cancelled_current) {
            g_cancelled_touch_epoch.store(res.epoch, std::memory_order_release);
            WakeWorker();
        }
    }
    return g_original_dispatch_motion(engine, motion_event, arg2, arg3, arg4);
}

void *BuildAospAppInfoIntent(const char *package_name) {
    void *intent = g_intent_api.createIntent();
    if (!intent) return nullptr;
    if (!g_intent_api.setComponent(intent, kSettingsPkg, kSubSettingsCls) ||
        !g_intent_api.setPackageDataUri(intent, package_name) ||
        !g_intent_api.setSingleStringExtra(intent, kShowFragmentExtra, kAppInfoFragment)) {
        g_intent_api.dropIntent(intent);
        return nullptr;
    }
    g_intent_api.setFlags(intent, kFlagActivityNewTask);
    return intent;
}

void FireAospAppInfo(const MenuTaskInfo &task) {
    g_haptic_api.performLongPress();
    void *intent = BuildAospAppInfoIntent(task.package_name);
    if (!intent) {
        __android_log_print(ANDROID_LOG_ERROR, kTag,
                            "failed to construct AOSP SubSettings intent for %s",
                            task.package_name);
        return;
    }
    if (g_task_stack_api.startWithParentStack(g_intent_api, intent)) {
        __android_log_print(ANDROID_LOG_INFO, kTag,
                            "opened AOSP SubSettings via long-press: pkg=%s user=%d",
                            task.package_name, task.user_id);
    } else {
        __android_log_print(ANDROID_LOG_ERROR, kTag,
                            "failed to launch AOSP SubSettings for pkg=%s user=%d",
                            task.package_name, task.user_id);
    }
}

bool RefreshFeatureFlags();

bool OnReadNavLongPressVoiceAssistant() {
    const bool orig = g_original_read_nav_long_press_va();
    if (!orig) return false;
    if (!g_flags_primed.load(std::memory_order_acquire)) {
        RefreshFeatureFlags();
    }
    if (!g_gesture_line_mutual_enabled.load(std::memory_order_acquire)) {
        return true;
    }
    char value[64]{};
    if (g_resolver_api.querySecureString("NavLongPress", value, sizeof(value)) &&
        strcmp(value, "VoiceAssistant") == 0) {
        return false;
    }
    return true;
}

bool RefreshFeatureFlags() {
    void *bundle = g_resolver_api.callBundle(kConfigAuthority, kConfigMethod);
    if (!bundle) return false;
    bool open_aosp = false;
    bool header_expand = false;
    bool gesture_line_mutual = false;
    if (g_intent_api.readBundleBoolean(bundle, kOpenAospFeatureKey, open_aosp)) {
        g_open_aosp_enabled.store(open_aosp, std::memory_order_release);
    }
    if (g_intent_api.readBundleBoolean(bundle, kHeaderExpandFeatureKey, header_expand)) {
        g_header_expand_enabled.store(header_expand, std::memory_order_release);
    }
    if (g_intent_api.readBundleBoolean(bundle, kGestureLineMutualFeatureKey, gesture_line_mutual)) {
        g_gesture_line_mutual_enabled.store(gesture_line_mutual, std::memory_order_release);
    }
    bool safe_mode_enabled = true;
    uint32_t remote_epoch = 0u;
    ReadSafeModeFromBundle(bundle, safe_mode_enabled, remote_epoch);
    g_safe_mode_enabled.store(safe_mode_enabled, std::memory_order_release);
    g_safe_mode_remote_epoch.store(remote_epoch, std::memory_order_release);
    g_intent_api.dropBundle(bundle);
    g_flags_primed.store(true, std::memory_order_release);
    g_last_config_refresh_ms.store(NowMonotonicMs(), std::memory_order_release);
    return true;
}

bool InstallHooks(const native::LoadedLibraryInfo &launcher,
                  const native::LoadedLibraryInfo &dart) {
    MiuiHomeProfile candidate{};
    native::elf::Error error{};
    if (!ResolveMiuiHomeProfile(launcher.path, dart.path, candidate, error) ||
        !ValidateLoadedMiuiHomeProfile(candidate, {launcher.base, launcher.phdr, launcher.phnum},
                                       {dart.base, dart.phdr, dart.phnum}, error)) {
        __android_log_print(ANDROID_LOG_ERROR, kTag, "profile resolution failed: %s; hooks disabled",
                            error.message);
        return false;
    }

    void *handle = g_launcher_handle.load(std::memory_order_acquire);
    if (!handle) handle = dlopen(launcher.path, RTLD_NOW | RTLD_NOLOAD);
    const void *string_vtable =
        reinterpret_cast<const void *>(launcher.base + candidate.runtime.string_vtable_rva);
    if (!handle || !g_intent_api.resolve(handle, string_vtable) || !g_motion_api.resolve(handle) ||
        !g_resolver_api.resolve(handle, launcher.base, candidate.runtime) ||
        !g_task_stack_api.resolve(handle, launcher.base, candidate.runtime)) {
        __android_log_print(ANDROID_LOG_ERROR, kTag,
                            "HyperOS C APIs unavailable; hooks disabled");
        return false;
    }
    if (!g_haptic_api.resolve(handle, launcher.base, candidate.runtime)) {
        __android_log_print(ANDROID_LOG_WARN, kTag, "HapticFeedback C API unavailable");
    }

    g_profile = candidate;
    g_launcher_base = launcher.base;
    g_dart_base = dart.base;

    // Safe Mode preflight before installing any inline hooks.
    g_guard_path[0] = '\0';
    g_guard_armed = false;
    g_guard_module_fp = ComputeSelfModuleFingerprint();
    g_guard_target_fp = native::safemode::ComputeFileFingerprint(dart.path);
    if (g_guard_target_fp == 0) {
        __android_log_print(ANDROID_LOG_WARN, kTag,
                            "SafeMode: stat failed for target path '%s'; fingerprint=0",
                            dart.path);
    }
    const bool has_guard_path = native::safemode::ResolvePackageGuardPath(
        kLauncherProcess, getuid(), g_guard_path, sizeof(g_guard_path));
    if (has_guard_path) {
        const int64_t now_wall = NowWallMs();
        const auto inspect = native::safemode::InspectGuard(
            g_guard_path, g_guard_module_fp, g_guard_target_fp, now_wall);
        bool config_ok = false;
        bool safe_mode_enabled = true;
        uint32_t remote_epoch = inspect.reset_epoch;
        if (inspect.state == native::safemode::InspectState::Unreadable) {
            __android_log_print(ANDROID_LOG_WARN, kTag,
                                "SafeMode: guard unreadable at '%s'; proceeding unprotected",
                                g_guard_path);
        } else if (inspect.state == native::safemode::InspectState::Tripped ||
                   inspect.state == native::safemode::InspectState::Corrupt) {
            // Wait briefly for HyperOS Runtime so we can check whether the user disabled Safe Mode
            // or bumped reset_epoch after Safe Mode was already anchored. Fail-closed if unreachable.
            for (unsigned attempt = 0; attempt < 100; ++attempt) {
                if (QuerySafeModeConfig(safe_mode_enabled, remote_epoch)) {
                    config_ok = true;
                    break;
                }
                timespec pause{0, 50 * 1000 * 1000};
                nanosleep(&pause, nullptr);
            }
        } else {
            config_ok = QuerySafeModeConfig(safe_mode_enabled, remote_epoch);
        }

        const auto decision = native::safemode::ResolvePreflight(
            g_guard_path, inspect, config_ok, safe_mode_enabled, remote_epoch, g_guard_module_fp,
            g_guard_target_fp, NowWallMs());
        if (decision.action == native::safemode::PreflightAction::SkipHooksTripped) {
            if (decision.config_unreachable) {
                __android_log_print(ANDROID_LOG_WARN, kTag,
                                    "SafeMode tripped and config unreachable; skipping native hooks");
            } else {
                if (decision.should_report) {
                    ReportSafeModeTrip();
                }
                __android_log_print(
                    ANDROID_LOG_ERROR, kTag,
                    "SafeMode active for %s (state=%d unconfirmed_boots=%u epoch=%u); skipping all native hooks",
                    kLauncherProcess, static_cast<int>(inspect.state), decision.unconfirmed_boots,
                    decision.armed_epoch);
            }
            return false;
        }
        if (decision.action == native::safemode::PreflightAction::ProceedArmed) {
            g_guard_armed_epoch = decision.armed_epoch;
            g_guard_armed = true;
            if (decision.reset_accepted) {
                __android_log_print(ANDROID_LOG_INFO, kTag,
                                    "SafeMode reset accepted (epoch=%u); re-arming guard",
                                    g_guard_armed_epoch);
            }
        } else {
            if (decision.cleared_disabled) {
                __android_log_print(ANDROID_LOG_INFO, kTag,
                                    "SafeMode disabled by user; clearing guard");
            } else if (decision.write_failed) {
                __android_log_print(
                    ANDROID_LOG_WARN, kTag,
                    "SafeMode: failed to persist guard at '%s'; proceeding unprotected",
                    g_guard_path);
            }
        }
    } else {
        __android_log_print(ANDROID_LOG_WARN, kTag,
                            "SafeMode: could not resolve user_de guard path for %s; proceeding unprotected",
                            kLauncherProcess);
    }

    const native::InlineHookSpec specs[9] = {
        {reinterpret_cast<void *>(launcher.base + candidate.dispatch_motion.rva),
         reinterpret_cast<void *>(OnDispatchPointerMotionEvent),
         reinterpret_cast<void **>(&g_original_dispatch_motion)},
        {reinterpret_cast<void *>(launcher.base + candidate.read_nav_long_press_va.rva),
         reinterpret_cast<void *>(OnReadNavLongPressVoiceAssistant),
         reinterpret_cast<void **>(&g_original_read_nav_long_press_va)},
        {reinterpret_cast<void *>(dart.base + candidate.dart_hooks[kDartSlotMenuDown].rva),
         reinterpret_cast<void *>(UniHookDartSlot0), &unihook_dart_originals[kDartSlotMenuDown]},
        {reinterpret_cast<void *>(dart.base + candidate.dart_hooks[kDartSlotMenuUp].rva),
         reinterpret_cast<void *>(UniHookDartSlot1), &unihook_dart_originals[kDartSlotMenuUp]},
        {reinterpret_cast<void *>(dart.base + candidate.dart_hooks[kDartSlotMenuClick].rva),
         reinterpret_cast<void *>(UniHookDartSlot2), &unihook_dart_originals[kDartSlotMenuClick]},
        {reinterpret_cast<void *>(dart.base + candidate.dart_hooks[kDartSlotHeaderLayout].rva),
         reinterpret_cast<void *>(UniHookDartSlot3),
         &unihook_dart_originals[kDartSlotHeaderLayout]},
        {reinterpret_cast<void *>(dart.base + candidate.dart_hooks[kDartSlotConfigItemDecode].rva),
         reinterpret_cast<void *>(UniHookDartSlot4),
         &unihook_dart_originals[kDartSlotConfigItemDecode]},
        {reinterpret_cast<void *>(dart.base + candidate.dart_hooks[kDartSlotShortcutConflict].rva),
         reinterpret_cast<void *>(UniHookDartSlot5),
         &unihook_dart_originals[kDartSlotShortcutConflict]},
        {reinterpret_cast<void *>(dart.base +
                                  candidate.dart_hooks[kDartSlotStartXiaoAiService].rva),
         reinterpret_cast<void *>(UniHookDartSlot6),
         &unihook_dart_originals[kDartSlotStartXiaoAiService]},
    };
    if (!native::NativeHookBackend::InstallGroup(specs, 9)) {
        if (g_guard_armed && g_guard_path[0] != '\0') {
            native::safemode::DisarmGuard(g_guard_path, g_guard_armed_epoch, g_guard_module_fp,
                                          g_guard_target_fp, NowWallMs());
            g_guard_armed = false;
        }
        __android_log_print(ANDROID_LOG_ERROR, kTag, "inline hook installation failed");
        return false;
    }

    __android_log_print(
        ANDROID_LOG_INFO, kTag,
        "MiuiHome native hooks ready: launcher=%p dart=%p menu_cid=%u str_cid=%u hdr_cids=(%u,%u,%u,%u) cfg_cid=%u",
        reinterpret_cast<void *>(launcher.base), reinterpret_cast<void *>(dart.base),
        candidate.dart_layout.menu_state_cid, candidate.dart_abi.one_byte_string_cid,
        candidate.header_expand.row_cid, candidate.header_expand.flexible_cid,
        candidate.header_expand.semantics_cid, candidate.header_expand.listener_cid,
        candidate.gesture_line.config_item_cid);
    return true;
}

void *WorkerThread(void *) {
    native::LoadedLibraryInfo launcher{};
    native::LoadedLibraryInfo dart{};
    bool installed = false;

    for (unsigned attempt = 0; attempt < 600 && !installed; ++attempt) {
        if (!native::IsProcessName(kLauncherProcess)) return nullptr;
        launcher = {};
        dart = {};
        if (native::NativeHookBackend::FindLoadedLibrary(kLauncherLib, launcher) && launcher.base &&
            native::NativeHookBackend::FindLoadedLibrary(kDartLib, dart) && dart.base) {
            installed = InstallHooks(launcher, dart);
            if (!installed) return nullptr;
        } else {
            timespec pause{0, 50 * 1000 * 1000};
            nanosleep(&pause, nullptr);
        }
    }
    if (!installed) {
        __android_log_print(ANDROID_LOG_WARN, kTag, "timed out waiting for %s / %s", kLauncherLib,
                            kDartLib);
        return nullptr;
    }

    const int fd = eventfd(0, EFD_CLOEXEC | EFD_NONBLOCK);
    if (fd < 0) return nullptr;
    g_event_fd.store(fd, std::memory_order_release);

    // Prime feature flags once HyperOS Runtime is ready so header expansion works on first Recents open.
    for (unsigned attempt = 0; attempt < 100; ++attempt) {
        if (RefreshFeatureFlags()) {
            g_config_refresh_requested.store(false, std::memory_order_release);
            break;
        }
        timespec pause{0, 50 * 1000 * 1000};
        nanosleep(&pause, nullptr);
    }

    if (g_guard_armed && !g_safe_mode_enabled.load(std::memory_order_acquire) &&
        g_guard_path[0] != '\0') {
        native::safemode::ClearGuard(g_guard_path);
        g_guard_armed = false;
    }
    const int64_t disarm_deadline_ms =
        g_guard_armed ? (NowMonotonicMs() + native::safemode::kDefaultHealthyDelayMs) : 0;

    bool hold_active = false;
    WorkerEvent pending_hold{};
    uint64_t last_fired_gen = 0;

    while (g_worker_pid.load(std::memory_order_acquire) == getpid()) {
        if (g_guard_armed && NowMonotonicMs() >= disarm_deadline_ms) {
            const uint32_t latest_epoch =
                g_flags_primed.load(std::memory_order_acquire)
                    ? g_safe_mode_remote_epoch.load(std::memory_order_acquire)
                    : g_guard_armed_epoch;
            if (!g_safe_mode_enabled.load(std::memory_order_acquire)) {
                native::safemode::ClearGuard(g_guard_path);
                __android_log_print(ANDROID_LOG_INFO, kTag,
                                    "SafeMode guard cleared after disable");
            } else if (native::safemode::DisarmGuard(g_guard_path, latest_epoch, g_guard_module_fp,
                                                     g_guard_target_fp, NowWallMs())) {
                __android_log_print(ANDROID_LOG_INFO, kTag,
                                    "SafeMode guard disarmed after healthy uptime");
            } else {
                __android_log_print(ANDROID_LOG_WARN, kTag,
                                    "SafeMode guard disarm write failed");
            }
            g_guard_armed = false;
        }

        if (g_config_refresh_requested.exchange(false, std::memory_order_acq_rel)) {
            RefreshFeatureFlags();
        }

        if (g_queue_overflow.exchange(false, std::memory_order_acq_rel)) {
            hold_active = false;
            g_read_idx.store(g_write_idx.load(std::memory_order_acquire),
                             std::memory_order_release);
        }

        WorkerEvent ev{};
        while (DequeueEvent(ev)) {
            switch (ev.kind) {
            case EventKind::MenuBegin: {
                hold_active = false;
                if (RefreshFeatureFlags() &&
                    g_open_aosp_enabled.load(std::memory_order_acquire)) {
                    g_enabled_generation.store(ev.generation, std::memory_order_release);
                    pending_hold = ev;
                    hold_active = true;
                }
                break;
            }
            case EventKind::MenuEnd:
                if (hold_active && pending_hold.generation == ev.generation) {
                    hold_active = false;
                }
                break;
            case EventKind::FireNow:
                if (ev.generation != 0 && ev.generation != last_fired_gen) {
                    last_fired_gen = ev.generation;
                    g_fired_generation.store(ev.generation, std::memory_order_release);
                    hold_active = false;
                    FireAospAppInfo(ev.task);
                }
                break;
            }
        }

        if (hold_active) {
            const uint64_t cur_touch = g_touch_epoch.load(std::memory_order_acquire);
            const uint64_t cancelled_touch = g_cancelled_touch_epoch.load(std::memory_order_acquire);
            if (cur_touch != pending_hold.touch_epoch ||
                cancelled_touch == pending_hold.touch_epoch) {
                hold_active = false;
            } else {
                const int64_t now_ms = NowMonotonicMs();
                if (now_ms >= pending_hold.time_ms &&
                    (now_ms - pending_hold.time_ms) >= MenuUiHoldState::kLongPressThresholdMs) {
                    last_fired_gen = pending_hold.generation;
                    g_fired_generation.store(pending_hold.generation, std::memory_order_release);
                    hold_active = false;
                    FireAospAppInfo(pending_hold.task);
                }
            }
        }

        int timeout_ms = hold_active ? 10 : -1;
        if (g_guard_armed && !hold_active) {
            const int64_t remaining = disarm_deadline_ms - NowMonotonicMs();
            timeout_ms = remaining <= 0 ? 0 : static_cast<int>(remaining > 60000 ? 60000 : remaining);
        }
        pollfd pfd{fd, POLLIN, 0};
        poll(&pfd, 1, timeout_ms);
        uint64_t drain = 0;
        while (read(fd, &drain, sizeof(drain)) > 0) {
        }
    }

    g_event_fd.store(-1, std::memory_order_release);
    close(fd);
    return nullptr;
}

void TryStartWorker() {
    if (!native::IsProcessName(kLauncherProcess)) return;
    pid_t expected = 0;
    const pid_t pid = getpid();
    if (!g_worker_pid.compare_exchange_strong(expected, pid, std::memory_order_acq_rel)) return;
    pthread_t thread{};
    if (pthread_create(&thread, nullptr, WorkerThread, nullptr) == 0) {
        pthread_detach(thread);
    } else {
        g_worker_pid.store(0, std::memory_order_release);
    }
}

void OnModuleLoaded(const char *name, void *handle) {
    if (!name) return;
    const char *base = strrchr(name, '/');
    base = base ? base + 1 : name;
    if (strcmp(base, kLauncherLib) == 0) {
        g_launcher_handle.store(handle, std::memory_order_release);
    }
    TryStartWorker();
}

void AfterFork() {
    g_worker_pid.store(0, std::memory_order_release);
    g_launcher_handle.store(nullptr, std::memory_order_release);
    g_owner_thread.store(0, std::memory_order_release);
    g_owner_heap = 0;
    const int fd = g_event_fd.exchange(-1, std::memory_order_acq_rel);
    if (fd >= 0) close(fd);
    g_write_idx.store(0, std::memory_order_release);
    g_read_idx.store(0, std::memory_order_release);
    g_queue_overflow.store(false, std::memory_order_release);
    g_touch_epoch.store(0, std::memory_order_release);
    g_cancelled_touch_epoch.store(0, std::memory_order_release);
    g_enabled_generation.store(0, std::memory_order_release);
    g_fired_generation.store(0, std::memory_order_release);
    g_open_aosp_enabled.store(false, std::memory_order_release);
    g_header_expand_enabled.store(false, std::memory_order_release);
    g_gesture_line_mutual_enabled.store(false, std::memory_order_release);
    g_safe_mode_enabled.store(true, std::memory_order_release);
    g_safe_mode_remote_epoch.store(0, std::memory_order_release);
    g_guard_path[0] = '\0';
    g_guard_module_fp = 0;
    g_guard_target_fp = 0;
    g_guard_armed_epoch = 0;
    g_guard_armed = false;
    g_flags_primed.store(false, std::memory_order_release);
    g_config_refresh_requested.store(true, std::memory_order_release);
    g_last_config_refresh_ms.store(0, std::memory_order_release);
    g_ui_hold.cancel();
    g_motion_guard.reset();
}

} // namespace

NativeOnModuleLoaded Init() {
    __android_log_print(ANDROID_LOG_INFO, kTag,
                        "native_init pid=%d uid=%d launcher=%d", getpid(), getuid(),
                        native::IsProcessName(kLauncherProcess));
    pthread_atfork(nullptr, nullptr, AfterFork);
    TryStartWorker();
    return OnModuleLoaded;
}

} // namespace unihook::miuihome

// Called synchronously from core/dart_observer.S with all registers preserved.
// Strict invariants: NO allocation, NO logging, NO locks, NO Binder, NO Dart/VM re-entry.
extern "C" __attribute__((visibility("hidden"))) int
UniHookObserveDart(uint64_t *regs, uint32_t slot) {
    using namespace unihook::miuihome;
    using unihook::native::dart::DartHeapReader;

    const uintptr_t thread = static_cast<uintptr_t>(regs[26]);
    const uintptr_t heap = static_cast<uintptr_t>(regs[28]) << 32;
    const uintptr_t null_obj = static_cast<uintptr_t>(regs[22]);

    if (slot == kDartSlotHeaderLayout) {
        if (!g_header_expand_enabled.load(std::memory_order_acquire)) return 0;
        const DartHeapReader reader{heap, null_obj, g_profile.dart_abi};
        const uint64_t barrier_mask = regs[28] >> 32;
        TryExpandTaskHeaderListener(reader, static_cast<uintptr_t>(regs[29]), barrier_mask,
                                    g_profile.header_expand);
        return 0;
    }

    if (slot == kDartSlotConfigItemDecode) {
        if (!g_gesture_line_mutual_enabled.load(std::memory_order_acquire)) return 0;
        const DartHeapReader reader{heap, null_obj, g_profile.dart_abi};
        TryUnlockXiaoAiConfigItem(reader, static_cast<uintptr_t>(regs[0]), g_profile.gesture_line);
        return 0;
    }

    if (slot == kDartSlotShortcutConflict) {
        if (!g_gesture_line_mutual_enabled.load(std::memory_order_acquire)) return 0;
        const DartHeapReader reader{heap, null_obj, g_profile.dart_abi};
        return ShouldSuppressGestureLineConflict(reader, static_cast<uintptr_t>(regs[2]),
                                                 static_cast<uintptr_t>(regs[3]))
                   ? 1
                   : 0;
    }

    if (slot == kDartSlotStartXiaoAiService) {
        if (!g_gesture_line_mutual_enabled.load(std::memory_order_acquire)) return 0;
        const DartHeapReader reader{heap, null_obj, g_profile.dart_abi};
        TryRewriteXiaoAiVoiceLaunch(reader, regs, g_profile.gesture_line);
        return 0;
    }

    uintptr_t owner = g_owner_thread.load(std::memory_order_acquire);
    if (owner == 0) {
        if (slot != kDartSlotMenuDown) return 0;
        const DartHeapReader probe{heap, null_obj, g_profile.dart_abi};
        const uintptr_t state = static_cast<uintptr_t>(regs[1]);
        MenuTaskInfo task{};
        if (probe.readCid(state) != g_profile.dart_layout.menu_state_cid) return 0;
        const uintptr_t widget = probe.readCompressedField(state, g_profile.dart_layout.menu_widget);
        const uintptr_t closure =
            probe.readCompressedField(widget, g_profile.dart_layout.menu_on_pressed);
        if (!ExtractMenuTask(probe, closure, task)) return 0;

        uintptr_t expected = 0;
        if (g_owner_thread.compare_exchange_strong(expected, thread, std::memory_order_acq_rel)) {
            g_owner_heap = heap;
        }
        owner = g_owner_thread.load(std::memory_order_acquire);
    }
    if (owner != thread || g_owner_heap != heap) return 0;

    const DartHeapReader reader{heap, null_obj, g_profile.dart_abi};
    const int64_t now_ms = NowMonotonicMs();

    if (slot == kDartSlotMenuDown) {
        const uintptr_t state = static_cast<uintptr_t>(regs[1]);
        if (reader.readCid(state) != g_profile.dart_layout.menu_state_cid) return 0;
        const uintptr_t widget =
            reader.readCompressedField(state, g_profile.dart_layout.menu_widget);
        const uintptr_t closure =
            reader.readCompressedField(widget, g_profile.dart_layout.menu_on_pressed);
        MenuTaskInfo task{};
        if (!ExtractMenuTask(reader, closure, task)) return 0;

        const uint64_t touch_epoch = g_touch_epoch.load(std::memory_order_acquire);
        if (touch_epoch == 0 ||
            g_cancelled_touch_epoch.load(std::memory_order_acquire) == touch_epoch) {
            return 0;
        }
        const uint64_t gen = ++g_next_generation;
        g_ui_hold.begin(task, gen, touch_epoch, now_ms);
        EnqueueEvent({EventKind::MenuBegin, task, gen, touch_epoch, now_ms});
        return 0;
    }

    if (slot == kDartSlotMenuUp) {
        if (!g_ui_hold.isTracking()) return 0;
        const uintptr_t state = static_cast<uintptr_t>(regs[1]);
        if (reader.readCid(state) != g_profile.dart_layout.menu_state_cid) return 0;
        const uintptr_t widget =
            reader.readCompressedField(state, g_profile.dart_layout.menu_widget);
        const uintptr_t closure =
            reader.readCompressedField(widget, g_profile.dart_layout.menu_on_pressed);
        MenuTaskInfo task{};
        if (!ExtractMenuTask(reader, closure, task) || !(task == g_ui_hold.task())) return 0;

        g_ui_hold.finish(now_ms);
        EnqueueEvent({EventKind::MenuEnd, {}, g_ui_hold.generation(), g_ui_hold.touchEpoch(),
                      now_ms});
        return 0;
    }

    if (slot == kDartSlotMenuClick) {
        if (!g_ui_hold.isTracking()) return 0;
        const uintptr_t closure =
            DartHeapReader::loadUnaligned<uintptr_t>(static_cast<uintptr_t>(regs[15]));
        MenuTaskInfo task{};
        if (!ExtractMenuTask(reader, closure, task)) return 0;

        bool needs_fire = false;
        const uint64_t fired_gen = g_fired_generation.load(std::memory_order_acquire);
        const uint64_t enabled_gen = g_enabled_generation.load(std::memory_order_acquire);
        const uint64_t cancelled_epoch = g_cancelled_touch_epoch.load(std::memory_order_acquire);
        if (g_ui_hold.matchesClickForConsume(task, fired_gen, enabled_gen, cancelled_epoch, now_ms,
                                             needs_fire)) {
            if (needs_fire) {
                if (!EnqueueEvent({EventKind::FireNow, task, g_ui_hold.generation(),
                                   g_ui_hold.touchEpoch(), now_ms})) {
                    return 0;
                }
            }
            g_ui_hold.cancel();
            return 1;
        }
        return 0;
    }

    return 0;
}
