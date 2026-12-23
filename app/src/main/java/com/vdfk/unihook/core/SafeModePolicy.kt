package com.vdfk.unihook.core

import android.content.pm.ApplicationInfo
import java.io.File

/**
 * Shared Safe Mode contract for Java hooks, native HYOS hooks, and the UniHook settings UI.
 *
 * Current active protection covers only SystemUI and MiuiHome. [SafeModeTarget.SYSTEM_SERVER] is
 * declared ahead of time so future `system_server` hooks and RescueParty/AppErrors integration can
 * plug into the same keys, guard protocol, and IPC boundary without migrating stored state.
 */
object SafeModePolicy {
    const val KEY_SAFE_MODE_ENABLED = "safe_mode_enabled"
    const val DEFAULT_SAFE_MODE_ENABLED = true

    const val SYSTEM_SERVER_PACKAGE = "android"
    const val SYSTEM_UI_PACKAGE = "com.android.systemui"
    const val MIUI_HOME_PACKAGE = "com.miui.home"

    /** Shared 48-byte little-endian binary guard record header constants (Java + Native C++). */
    const val GUARD_MAGIC = 0x55484744 // "UHGD" (1430800196)
    const val GUARD_FORMAT_VERSION = 1
    const val GUARD_FLAG_SAFE_MODE_ACTIVE = 1
    const val GUARD_FLAG_EPOCH_ANCHORED = 2
    const val GUARD_RECORD_BYTES = 48

    /** Fixed time window starting from the first unconfirmed boot for counting consecutive crashes. */
    const val CRASH_WINDOW_MS = 45_000L

    /**
     * Number of consecutive unconfirmed starts within [CRASH_WINDOW_MS] before the next start
     * trips Safe Mode (i.e. 2 crashes -> 3rd start skips all hooks). Chosen to trip ahead of
     * platform RescueParty escalations.
     */
    const val TRIP_THRESHOLD = 2

    /** Time a protected process must stay alive after installing hooks to clear the crash counter. */
    const val HEALTHY_STABLE_DELAY_MS = 15_000L

    /** File name written inside the target process's device-protected cache directory. */
    const val GUARD_FILE_NAME = ".unihook_guard"

    /** Optional Java crash summary written beside [GUARD_FILE_NAME] for user diagnostics. */
    const val CRASH_TRACE_FILE_NAME = ".unihook_last_crash"

    /**
     * Bit-encoded 16-bit reset epoch keys read by native HYOS hooks via verified
     * `bundle_get_boolean_` ABI (avoids probing unverified integer Bundle getters).
     */
    const val MIUI_HOME_EPOCH_BIT_PREFIX = "safe_mode_miui_home_epoch_b"
    const val EPOCH_BIT_COUNT = 16
    const val EPOCH_MASK = (1 shl EPOCH_BIT_COUNT) - 1

    enum class SafeModeTarget(
        val packageName: String,
        val displayName: String,
        val active: Boolean,
        val isSystemServer: Boolean = false,
    ) {
        SYSTEM_UI(
            packageName = SYSTEM_UI_PACKAGE,
            displayName = "系统界面",
            active = true,
        ),
        MIUI_HOME(
            packageName = MIUI_HOME_PACKAGE,
            displayName = "系统桌面",
            active = true,
        ),

        /**
         * Reserved for future `system_server` hook support. Kept inactive until `android` is
         * actually added to scope so current protection remains strictly SystemUI + MiuiHome.
         */
        SYSTEM_SERVER(
            packageName = SYSTEM_SERVER_PACKAGE,
            displayName = "系统框架",
            active = false,
            isSystemServer = true,
        );

        fun resetEpochKey(): String = resetEpochKeyFor(packageName)
        fun trippedKey(): String = trippedKeyFor(packageName)
        fun trippedAtKey(): String = trippedAtKeyFor(packageName)
        fun trippedReasonKey(): String = trippedReasonKeyFor(packageName)
        fun trippedModuleVersionKey(): String = trippedModuleVersionKeyFor(packageName)
        fun trippedTargetVersionKey(): String = trippedTargetVersionKeyFor(packageName)
    }

    val activeTargets: List<SafeModeTarget> = SafeModeTarget.entries.filter { it.active }
    val activePackages: Set<String> = activeTargets.mapTo(linkedSetOf()) { it.packageName }

    fun isProtected(packageName: String): Boolean = packageName in activePackages

    fun resetEpochKeyFor(packageName: String): String =
        "safe_mode_reset_epoch_${sanitizeKey(packageName)}"

    fun trippedKeyFor(packageName: String): String =
        "safe_mode_tripped_${sanitizeKey(packageName)}"

    fun trippedAtKeyFor(packageName: String): String =
        "safe_mode_tripped_at_${sanitizeKey(packageName)}"

    fun trippedReasonKeyFor(packageName: String): String =
        "safe_mode_tripped_reason_${sanitizeKey(packageName)}"

    fun trippedModuleVersionKeyFor(packageName: String): String =
        "safe_mode_tripped_modver_${sanitizeKey(packageName)}"

    fun trippedTargetVersionKeyFor(packageName: String): String =
        "safe_mode_tripped_tgtver_${sanitizeKey(packageName)}"

    fun miuiHomeEpochBitKey(bit: Int): String {
        require(bit in 0 until EPOCH_BIT_COUNT) { "Epoch bit out of range: $bit" }
        return "$MIUI_HOME_EPOCH_BIT_PREFIX$bit"
    }

    fun nextEpoch(current: Int): Int = (current + 1) and EPOCH_MASK

    fun encodeEpochBits(epoch: Int, putBit: (key: String, value: Boolean) -> Unit) {
        val masked = epoch and EPOCH_MASK
        for (bit in 0 until EPOCH_BIT_COUNT) {
            putBit(miuiHomeEpochBitKey(bit), ((masked ushr bit) and 1) != 0)
        }
    }

    /**
     * Computes a deterministic fingerprint from an APK path, size, and last-modified time so any
     * module or target reinstall/update (even with the same versionCode) resets stale Safe Mode.
     */
    fun computeApkFingerprint(appInfo: ApplicationInfo?): Long =
        computeApkFingerprint(appInfo?.sourceDir)

    fun computeApkFingerprint(sourceDir: String?): Long {
        val path = sourceDir?.takeIf { it.isNotBlank() } ?: return 0L
        return runCatching {
            val apk = File(path)
            val size = apk.length()
            val mtime = apk.lastModified()
            val mixed = (mtime shl 20) xor (size * -7046029254386353131L) xor path.hashCode().toLong()
            if (mixed == 0L) 1L else mixed
        }.getOrDefault(path.hashCode().toLong())
    }

    private fun sanitizeKey(packageName: String): String = packageName.replace('.', '_')
}
