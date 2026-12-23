#pragma once

#include <stddef.h>
#include <stdint.h>

namespace unihook::native::safemode {

constexpr uint32_t kGuardMagic = 0x55484744u; // "UHGD"
constexpr uint32_t kGuardFormatVersion = 1u;
constexpr uint32_t kFlagSafeModeActive = 1u;
constexpr uint32_t kFlagEpochAnchored = 2u;
constexpr uint32_t kEpochMask = 0xFFFFu;
constexpr int64_t kDefaultCrashWindowMs = 45000;
constexpr uint32_t kDefaultTripThreshold = 2u;
constexpr int64_t kDefaultHealthyDelayMs = 15000;

struct GuardRecord {
    uint32_t magic;
    uint32_t version;
    uint32_t reset_epoch;
    uint32_t flags;
    int64_t window_start_ms;
    uint32_t unconfirmed_boots;
    uint32_t reserved;
    int64_t module_version;
    int64_t target_version;
};

static_assert(sizeof(GuardRecord) == 48);

enum class InspectState {
    Missing,
    Unreadable,
    Clean,
    Tripped,
    Corrupt,
};

struct InspectResult {
    InspectState state = InspectState::Missing;
    uint32_t reset_epoch = 0;
    uint32_t unconfirmed_boots = 0;
    int64_t window_start_ms = 0;
    bool safe_mode_active = false;
    bool epoch_anchored = false;
    bool version_changed = false;
};

enum class PreflightAction {
    ProceedUnprotected,
    ProceedArmed,
    SkipHooksTripped,
};

struct PreflightDecision {
    PreflightAction action = PreflightAction::ProceedUnprotected;
    uint32_t armed_epoch = 0;
    uint32_t unconfirmed_boots = 0;
    bool should_report = false;
    bool cleared_disabled = false;
    bool reset_accepted = false;
    bool write_failed = false;
    bool config_unreachable = false;
};

// Reads and evaluates the guard file without mutating it.
InspectResult InspectGuard(const char *path, int64_t module_version, int64_t target_version,
                           int64_t now_ms, int64_t window_ms = kDefaultCrashWindowMs,
                           uint32_t trip_threshold = kDefaultTripThreshold);

// Applies the preflight state machine for a previously inspected guard and remote Safe Mode config,
// persisting the resulting ClearGuard / MarkTripped / ArmGuard transition on disk.
PreflightDecision ResolvePreflight(const char *path, const InspectResult &inspect, bool config_ok,
                                   bool safe_mode_enabled, uint32_t remote_epoch,
                                   int64_t module_version, int64_t target_version, int64_t now_ms,
                                   int64_t window_ms = kDefaultCrashWindowMs,
                                   uint32_t trip_threshold = kDefaultTripThreshold);

// Increments and atomically persists unconfirmed_boots before installing hooks.
// Returns the updated unconfirmed_boots count (> 0 on success, 0 on I/O failure).
uint32_t ArmGuard(const char *path, uint32_t reset_epoch, int64_t module_version,
                  int64_t target_version, int64_t now_ms,
                  int64_t window_ms = kDefaultCrashWindowMs);

// Persists safe_mode_active = 1 atomically. When anchor_epoch is false, the tripped state is
// preserved across window expiry until remote config becomes reachable and anchors reset_epoch.
bool MarkTripped(const char *path, uint32_t reset_epoch, int64_t module_version,
                 int64_t target_version, int64_t now_ms, uint32_t unconfirmed_boots,
                 bool anchor_epoch = true);

// Clears unconfirmed_boots and safe_mode_active after the process stays healthy.
bool DisarmGuard(const char *path, uint32_t reset_epoch, int64_t module_version,
                 int64_t target_version, int64_t now_ms);

// Removes the guard file (used when Safe Mode is disabled by the user).
bool ClearGuard(const char *path);

// Resolves a writable device-protected cache guard path for the given package and uid.
bool ResolvePackageGuardPath(const char *package_name, uint32_t uid, char *out_path,
                             size_t out_cap);

// Computes a fast deterministic fingerprint from a file's size and mtime (0 if unavailable).
int64_t ComputeFileFingerprint(const char *path);

} // namespace unihook::native::safemode
