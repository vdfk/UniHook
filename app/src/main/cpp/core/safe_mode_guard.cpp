#include "safe_mode_guard.h"

#include <errno.h>
#include <fcntl.h>
#include <stdio.h>
#include <string.h>
#include <sys/stat.h>
#include <unistd.h>

namespace unihook::native::safemode {
namespace {

enum class ReadExactStatus {
    Ok,
    IoError,
    SizeMismatch,
};

ReadExactStatus ReadExact(int fd, void *buf, size_t size) {
    uint8_t *dst = static_cast<uint8_t *>(buf);
    size_t done = 0;
    while (done < size) {
        const ssize_t n = read(fd, dst + done, size - done);
        if (n < 0) {
            if (errno == EINTR) continue;
            return ReadExactStatus::IoError;
        }
        if (n == 0) return ReadExactStatus::SizeMismatch;
        done += static_cast<size_t>(n);
    }
    // Ensure there are no trailing garbage bytes.
    uint8_t extra = 0;
    for (;;) {
        const ssize_t tail = read(fd, &extra, 1);
        if (tail < 0) {
            if (errno == EINTR) continue;
            return ReadExactStatus::IoError;
        }
        return tail == 0 ? ReadExactStatus::Ok : ReadExactStatus::SizeMismatch;
    }
}

bool WriteExact(int fd, const void *buf, size_t size) {
    const uint8_t *src = static_cast<const uint8_t *>(buf);
    size_t done = 0;
    while (done < size) {
        const ssize_t n = write(fd, src + done, size - done);
        if (n < 0) {
            if (errno == EINTR) continue;
            return false;
        }
        if (n == 0) return false;
        done += static_cast<size_t>(n);
    }
    return true;
}

bool EnsureParentDir(const char *path) {
    if (!path) return false;
    const char *slash = strrchr(path, '/');
    if (!slash || slash == path) return true;
    const size_t dir_len = static_cast<size_t>(slash - path);
    if (dir_len >= 512) return false;
    char dir[512]{};
    memcpy(dir, path, dir_len);
    dir[dir_len] = '\0';
    struct stat st{};
    if (stat(dir, &st) == 0 && S_ISDIR(st.st_mode)) return true;
    return mkdir(dir, 0700) == 0 || errno == EEXIST;
}

bool WriteRecordAtomic(const char *path, const GuardRecord &record) {
    if (!path || path[0] == '\0') return false;
    if (!EnsureParentDir(path)) return false;

    const size_t len = strlen(path);
    if (len + 5 >= 512) return false;
    char tmp_path[512]{};
    snprintf(tmp_path, sizeof(tmp_path), "%s.tmp", path);

    const int fd = open(tmp_path, O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, 0600);
    if (fd < 0) return false;
    const bool ok = WriteExact(fd, &record, sizeof(record)) && fsync(fd) == 0;
    close(fd);
    if (!ok) {
        unlink(tmp_path);
        return false;
    }
    if (rename(tmp_path, path) != 0) {
        unlink(tmp_path);
        return false;
    }
    return true;
}

enum class RawReadStatus {
    Missing,
    Unreadable,
    Corrupt,
    Valid,
};

RawReadStatus ReadRawRecord(const char *path, GuardRecord &out) {
    if (!path || path[0] == '\0') return RawReadStatus::Missing;
    const int fd = open(path, O_RDONLY | O_CLOEXEC);
    if (fd < 0) {
        return errno == ENOENT ? RawReadStatus::Missing : RawReadStatus::Unreadable;
    }
    GuardRecord rec{};
    const ReadExactStatus read_status = ReadExact(fd, &rec, sizeof(rec));
    close(fd);
    if (read_status == ReadExactStatus::IoError) return RawReadStatus::Unreadable;
    if (read_status == ReadExactStatus::SizeMismatch) return RawReadStatus::Corrupt;
    if (rec.magic != kGuardMagic || rec.version != kGuardFormatVersion || rec.reserved != 0u) {
        return RawReadStatus::Corrupt;
    }
    out = rec;
    return RawReadStatus::Valid;
}

bool TryWritableDir(const char *dir) {
    struct stat st{};
    if (stat(dir, &st) == 0) {
        return S_ISDIR(st.st_mode) && access(dir, W_OK | X_OK) == 0;
    }
    return mkdir(dir, 0700) == 0;
}

uint64_t HashStringFnv1a(const char *str) {
    uint64_t hash = 14695981039346656037ULL;
    if (!str) return hash;
    for (const unsigned char *p = reinterpret_cast<const unsigned char *>(str); *p != '\0'; ++p) {
        hash ^= static_cast<uint64_t>(*p);
        hash *= 1099511628211ULL;
    }
    return hash;
}

} // namespace

InspectResult InspectGuard(const char *path, int64_t module_version, int64_t target_version,
                           int64_t now_ms, int64_t window_ms, uint32_t trip_threshold) {
    InspectResult result{};
    GuardRecord rec{};
    const RawReadStatus status = ReadRawRecord(path, rec);
    if (status == RawReadStatus::Missing) {
        result.state = InspectState::Missing;
        return result;
    }
    if (status == RawReadStatus::Unreadable) {
        result.state = InspectState::Unreadable;
        return result;
    }
    if (status == RawReadStatus::Corrupt) {
        result.state = InspectState::Corrupt;
        return result;
    }

    result.reset_epoch = rec.reset_epoch & kEpochMask;
    result.unconfirmed_boots = rec.unconfirmed_boots;
    result.window_start_ms = rec.window_start_ms;
    result.safe_mode_active = (rec.flags & kFlagSafeModeActive) != 0u;
    result.epoch_anchored = (rec.flags & kFlagEpochAnchored) != 0u;
    result.version_changed =
        (rec.module_version != module_version || rec.target_version != target_version);

    if (result.version_changed) {
        result.state = InspectState::Clean;
        result.safe_mode_active = false;
        result.epoch_anchored = false;
        result.unconfirmed_boots = 0;
        return result;
    }

    if (result.safe_mode_active) {
        result.state = InspectState::Tripped;
        return result;
    }

    const bool has_active_window = rec.unconfirmed_boots > 0u && rec.window_start_ms > 0;
    const int64_t elapsed = now_ms - rec.window_start_ms;
    const bool within_window = has_active_window && elapsed >= 0 && elapsed <= window_ms;
    if (within_window && rec.unconfirmed_boots >= trip_threshold) {
        result.state = InspectState::Tripped;
        return result;
    }

    result.state = InspectState::Clean;
    return result;
}

PreflightDecision ResolvePreflight(const char *path, const InspectResult &inspect, bool config_ok,
                                   bool safe_mode_enabled, uint32_t remote_epoch,
                                   int64_t module_version, int64_t target_version, int64_t now_ms,
                                   int64_t window_ms, uint32_t trip_threshold) {
    PreflightDecision decision{};
    if (inspect.state == InspectState::Unreadable) {
        decision.action = PreflightAction::ProceedUnprotected;
        return decision;
    }

    const uint32_t masked_epoch = remote_epoch & kEpochMask;
    if (inspect.state == InspectState::Tripped || inspect.state == InspectState::Corrupt) {
        const uint32_t boots =
            inspect.unconfirmed_boots > 0u ? inspect.unconfirmed_boots : trip_threshold;
        if (!config_ok) {
            if (!inspect.safe_mode_active) {
                // Persist an unanchored tripped marker so crash-window expiry cannot drop
                // protection while remote config is unavailable, without falsely accepting an
                // epoch reset before the real remote_epoch has been observed.
                const bool persisted =
                    MarkTripped(path, inspect.reset_epoch, module_version, target_version, now_ms,
                                boots, /*anchor_epoch=*/false);
                if (inspect.state == InspectState::Corrupt && !persisted) {
                    ClearGuard(path);
                    decision.action = PreflightAction::ProceedUnprotected;
                    decision.write_failed = true;
                    return decision;
                }
                decision.write_failed = !persisted;
            }
            decision.action = PreflightAction::SkipHooksTripped;
            decision.unconfirmed_boots = boots;
            decision.config_unreachable = true;
            return decision;
        }
        if (!safe_mode_enabled) {
            ClearGuard(path);
            decision.action = PreflightAction::ProceedUnprotected;
            decision.cleared_disabled = true;
            return decision;
        }

        // Only an already-anchored Safe Mode record (safe_mode_active && epoch_anchored) can be
        // exited by an epoch bump. Newly-tripped threshold records, pending unanchored trips, and
        // corrupt files must first anchor the current remote_epoch with MarkTripped so an unprimed
        // epoch=0 or damaged file can never accidentally bypass Safe Mode.
        const bool reset_requested = inspect.safe_mode_active && inspect.epoch_anchored &&
                                     (masked_epoch != inspect.reset_epoch);
        if (!reset_requested) {
            const bool anchored =
                MarkTripped(path, masked_epoch, module_version, target_version, now_ms, boots,
                            /*anchor_epoch=*/true);
            if (inspect.state == InspectState::Corrupt && !anchored) {
                ClearGuard(path);
                decision.action = PreflightAction::ProceedUnprotected;
                decision.write_failed = true;
                return decision;
            }
            decision.action = PreflightAction::SkipHooksTripped;
            decision.armed_epoch = masked_epoch;
            decision.unconfirmed_boots = boots;
            decision.should_report = true;
            decision.write_failed = !anchored;
            return decision;
        }

        const uint32_t armed_boots =
            ArmGuard(path, masked_epoch, module_version, target_version, now_ms, window_ms);
        decision.armed_epoch = masked_epoch;
        decision.reset_accepted = true;
        if (armed_boots == 0u) {
            decision.action = PreflightAction::ProceedUnprotected;
            decision.write_failed = true;
            return decision;
        }
        decision.action = PreflightAction::ProceedArmed;
        decision.unconfirmed_boots = armed_boots;
        return decision;
    }

    if (config_ok && !safe_mode_enabled) {
        ClearGuard(path);
        decision.action = PreflightAction::ProceedUnprotected;
        decision.cleared_disabled = true;
        return decision;
    }

    const uint32_t effective_epoch =
        (config_ok ? masked_epoch : (inspect.reset_epoch & kEpochMask));
    const uint32_t boots =
        ArmGuard(path, effective_epoch, module_version, target_version, now_ms, window_ms);
    decision.armed_epoch = effective_epoch;
    if (boots == 0u) {
        decision.action = PreflightAction::ProceedUnprotected;
        decision.write_failed = true;
        return decision;
    }
    decision.action = PreflightAction::ProceedArmed;
    decision.unconfirmed_boots = boots;
    return decision;
}

uint32_t ArmGuard(const char *path, uint32_t reset_epoch, int64_t module_version,
                  int64_t target_version, int64_t now_ms, int64_t window_ms) {
    const uint32_t masked_epoch = reset_epoch & kEpochMask;
    GuardRecord prev{};
    const RawReadStatus status = ReadRawRecord(path, prev);

    uint32_t next_boots = 1u;
    int64_t next_window_start = now_ms;
    if (status == RawReadStatus::Valid) {
        const bool same_version =
            (prev.module_version == module_version && prev.target_version == target_version);
        const bool was_tripped = (prev.flags & kFlagSafeModeActive) != 0u;
        const bool has_active_window = prev.unconfirmed_boots > 0u && prev.window_start_ms > 0;
        const int64_t elapsed = now_ms - prev.window_start_ms;
        const bool within_window = has_active_window && elapsed >= 0 && elapsed <= window_ms;
        // Normal (non-tripped) boot counts persist across epoch discovery (e.g. unprimed 0 ->
        // real remote epoch on boot 2); only a post-trip reset starts a fresh count at 1.
        if (!was_tripped && same_version && within_window) {
            next_boots = prev.unconfirmed_boots + 1u;
            next_window_start = prev.window_start_ms;
        }
    }

    GuardRecord armed{};
    armed.magic = kGuardMagic;
    armed.version = kGuardFormatVersion;
    armed.reset_epoch = masked_epoch;
    armed.flags = 0u;
    armed.window_start_ms = next_window_start;
    armed.unconfirmed_boots = next_boots;
    armed.reserved = 0u;
    armed.module_version = module_version;
    armed.target_version = target_version;
    return WriteRecordAtomic(path, armed) ? next_boots : 0u;
}

bool MarkTripped(const char *path, uint32_t reset_epoch, int64_t module_version,
                 int64_t target_version, int64_t now_ms, uint32_t unconfirmed_boots,
                 bool anchor_epoch) {
    GuardRecord rec{};
    rec.magic = kGuardMagic;
    rec.version = kGuardFormatVersion;
    rec.reset_epoch = reset_epoch & kEpochMask;
    rec.flags = kFlagSafeModeActive | (anchor_epoch ? kFlagEpochAnchored : 0u);
    rec.window_start_ms = now_ms;
    rec.unconfirmed_boots = unconfirmed_boots;
    rec.reserved = 0u;
    rec.module_version = module_version;
    rec.target_version = target_version;
    return WriteRecordAtomic(path, rec);
}

bool DisarmGuard(const char *path, uint32_t reset_epoch, int64_t module_version,
                 int64_t target_version, int64_t /*now_ms*/) {
    GuardRecord rec{};
    rec.magic = kGuardMagic;
    rec.version = kGuardFormatVersion;
    rec.reset_epoch = reset_epoch & kEpochMask;
    rec.flags = 0u;
    rec.window_start_ms = 0;
    rec.unconfirmed_boots = 0u;
    rec.reserved = 0u;
    rec.module_version = module_version;
    rec.target_version = target_version;
    return WriteRecordAtomic(path, rec);
}

bool ClearGuard(const char *path) {
    if (!path || path[0] == '\0') return false;
    return unlink(path) == 0 || errno == ENOENT;
}

bool ResolvePackageGuardPath(const char *package_name, uint32_t uid, char *out_path,
                             size_t out_cap) {
    if (!package_name || package_name[0] == '\0' || !out_path || out_cap == 0) return false;
    out_path[0] = '\0';
    const uint32_t user_id = uid / 100000u;

    // Stick strictly to device-protected (user_de) storage so pre-unlock Direct Boot and
    // post-unlock sessions always read and write the same single guard file.
    char dir_buf[384]{};
    for (int i = 0; i < 2; ++i) {
        const int n = (i == 0)
                          ? snprintf(dir_buf, sizeof(dir_buf), "/data/user_de/%u/%s/cache",
                                     user_id, package_name)
                          : snprintf(dir_buf, sizeof(dir_buf), "/data/user_de/%u/%s", user_id,
                                     package_name);
        if (n <= 0 || static_cast<size_t>(n) >= sizeof(dir_buf)) continue;
        if (TryWritableDir(dir_buf)) {
            const int p = snprintf(out_path, out_cap, "%s/.unihook_guard", dir_buf);
            if (p > 0 && static_cast<size_t>(p) < out_cap) return true;
        }
    }
    return false;
}

int64_t ComputeFileFingerprint(const char *path) {
    if (!path || path[0] == '\0') return 0;

    // Uncompressed native libraries loaded directly from APKs have paths like
    // "/data/app/.../base.apk!/lib/arm64-v8a/libapp.so"; stat the container APK path.
    const char *bang = strstr(path, "!/");
    char apk_buf[512]{};
    const char *stat_path = path;
    if (bang != nullptr) {
        const size_t apk_len = static_cast<size_t>(bang - path);
        if (apk_len == 0 || apk_len >= sizeof(apk_buf)) return 0;
        memcpy(apk_buf, path, apk_len);
        apk_buf[apk_len] = '\0';
        stat_path = apk_buf;
    }

    struct stat st{};
    if (stat(stat_path, &st) != 0) return 0;
    const uint64_t size_bits = static_cast<uint64_t>(st.st_size);
    const uint64_t mtime_bits = static_cast<uint64_t>(st.st_mtime);
    const uint64_t path_hash = HashStringFnv1a(path);
    const uint64_t mixed = (mtime_bits << 24) ^ (size_bits * 0x9E3779B97F4A7C15ULL) ^ path_hash;
    return static_cast<int64_t>(mixed == 0 ? 1ULL : mixed);
}

} // namespace unihook::native::safemode
