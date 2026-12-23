package com.vdfk.unihook.config

import android.content.Context
import android.os.Bundle
import android.os.Process
import com.vdfk.unihook.core.HookFeature
import com.vdfk.unihook.core.SafeModePolicy
import java.util.concurrent.CopyOnWriteArraySet

data class SafeModeTripInfo(
    val packageName: String,
    val displayName: String,
    val trippedAtMs: Long,
    val reason: String,
)

data class SafeModeStatus(
    val enabled: Boolean = SafeModePolicy.DEFAULT_SAFE_MODE_ENABLED,
    val trippedTargets: List<SafeModeTripInfo> = emptyList(),
)

/**
 * Device-protected mirror of RemotePreferences and Safe Mode state for native HYOS hooks
 * (API 102 cannot read libxposed RemotePreferences directly from a DEX-less native process)
 * and zero-root Safe Mode reporting/reset coordination.
 */
internal object NativeConfigStore {
    const val AUTHORITY = "com.vdfk.unihook.native_config"
    const val METHOD_GET_FEATURES = "get_features"
    const val METHOD_REPORT_SAFE_MODE = "report_safe_mode"
    const val METHOD_REPORT_SAFE_MODE_MIUI_HOME = "report_safe_mode_miui_home"
    const val EXTRA_REASON = "reason"
    const val EXTRA_RESET_EPOCH = "reset_epoch"
    const val RESULT_RECORDED = "recorded"
    const val RESULT_STALE = "stale"
    private const val PREFS_NAME = "native_features"
    private const val MAX_REASON_LENGTH = 512

    enum class TripRecordOutcome {
        RECORDED,
        STALE,
        FAILED,
    }

    private val ALLOWED_CALLER_PACKAGES = setOf(
        SafeModePolicy.MIUI_HOME_PACKAGE,
        SafeModePolicy.SYSTEM_UI_PACKAGE,
    )
    private val stateLock = Any()
    private val changeListeners = CopyOnWriteArraySet<() -> Unit>()

    fun addChangeListener(listener: () -> Unit) {
        changeListeners.add(listener)
    }

    private fun notifyChanged() {
        for (listener in changeListeners) {
            runCatching { listener() }
        }
    }

    private fun prefs(context: Context) = context.applicationContext
        .createDeviceProtectedStorageContext()
        .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun sync(
        context: Context,
        features: Map<String, Boolean>,
        safeModeEnabled: Boolean? = null,
        resetEpochs: Map<String, Int>? = null,
    ): Boolean = synchronized(stateLock) {
        val store = prefs(context)
        val editor = store.edit()
        for (feature in HookFeature.entries) {
            editor.putBoolean(feature.key, features[feature.key] == true)
        }
        if (safeModeEnabled != null) {
            editor.putBoolean(SafeModePolicy.KEY_SAFE_MODE_ENABLED, safeModeEnabled)
            if (!safeModeEnabled) {
                clearAllTripped(editor)
            }
        }
        if (resetEpochs != null) {
            for ((pkg, epoch) in resetEpochs) {
                editor.putInt(SafeModePolicy.resetEpochKeyFor(pkg), epoch and SafeModePolicy.EPOCH_MASK)
            }
        }
        editor.commit()
    }

    fun isSafeModeEnabled(context: Context): Boolean =
        prefs(context).getBoolean(
            SafeModePolicy.KEY_SAFE_MODE_ENABLED,
            SafeModePolicy.DEFAULT_SAFE_MODE_ENABLED,
        )

    fun setSafeModeEnabled(context: Context, enabled: Boolean): Boolean {
        val committed = synchronized(stateLock) {
            val editor = prefs(context).edit()
                .putBoolean(SafeModePolicy.KEY_SAFE_MODE_ENABLED, enabled)
            if (!enabled) {
                clearAllTripped(editor)
            }
            editor.commit()
        }
        if (committed) notifyChanged()
        return committed
    }

    fun getResetEpoch(context: Context, packageName: String): Int =
        prefs(context).getInt(SafeModePolicy.resetEpochKeyFor(packageName), 0) and SafeModePolicy.EPOCH_MASK

    fun clearTrippedWithEpoch(context: Context, packageName: String, epoch: Int): Boolean {
        val masked = epoch and SafeModePolicy.EPOCH_MASK
        val committed = synchronized(stateLock) {
            val editor = prefs(context).edit()
                .putInt(SafeModePolicy.resetEpochKeyFor(packageName), masked)
            clearTrippedTarget(editor, packageName)
            editor.commit()
        }
        if (committed) notifyChanged()
        return committed
    }

    fun shouldAcceptTripReport(
        safeModeEnabled: Boolean,
        currentEpoch: Int,
        reportedEpoch: Int?,
    ): Boolean {
        if (!safeModeEnabled) return false
        if (reportedEpoch != null &&
            (reportedEpoch and SafeModePolicy.EPOCH_MASK) != (currentEpoch and SafeModePolicy.EPOCH_MASK)
        ) {
            return false
        }
        return true
    }

    fun recordSafeModeTripped(
        context: Context,
        packageName: String,
        reason: String?,
        reportedEpoch: Int? = null,
        timestampMs: Long = System.currentTimeMillis(),
    ): TripRecordOutcome {
        if (!SafeModePolicy.isProtected(packageName)) return TripRecordOutcome.STALE
        val sanitized = reason?.trim()?.take(MAX_REASON_LENGTH).orEmpty()
        val moduleFp = resolvePackageApkFingerprint(context, context.packageName)
        val targetFp = resolvePackageApkFingerprint(context, packageName)
        val outcome = synchronized(stateLock) {
            val store = prefs(context)
            val enabled = store.getBoolean(
                SafeModePolicy.KEY_SAFE_MODE_ENABLED,
                SafeModePolicy.DEFAULT_SAFE_MODE_ENABLED,
            )
            val currentEpoch = store.getInt(SafeModePolicy.resetEpochKeyFor(packageName), 0)
            if (!shouldAcceptTripReport(enabled, currentEpoch, reportedEpoch)) {
                return@synchronized TripRecordOutcome.STALE
            }
            val committed = store.edit()
                .putBoolean(SafeModePolicy.trippedKeyFor(packageName), true)
                .putLong(SafeModePolicy.trippedAtKeyFor(packageName), timestampMs)
                .putString(SafeModePolicy.trippedReasonKeyFor(packageName), sanitized)
                .putLong(SafeModePolicy.trippedModuleVersionKeyFor(packageName), moduleFp)
                .putLong(SafeModePolicy.trippedTargetVersionKeyFor(packageName), targetFp)
                .commit()
            if (committed) TripRecordOutcome.RECORDED else TripRecordOutcome.FAILED
        }
        if (outcome == TripRecordOutcome.RECORDED) notifyChanged()
        return outcome
    }

    /** Pure SharedPreferences read with no PackageManager queries or disk writes. */
    fun readSafeModeStatus(context: Context): SafeModeStatus {
        val store = prefs(context)
        val enabled = store.getBoolean(
            SafeModePolicy.KEY_SAFE_MODE_ENABLED,
            SafeModePolicy.DEFAULT_SAFE_MODE_ENABLED,
        )
        if (!enabled) {
            return SafeModeStatus(enabled = false, trippedTargets = emptyList())
        }
        val tripped = SafeModePolicy.activeTargets.mapNotNull { target ->
            if (!store.getBoolean(target.trippedKey(), false)) return@mapNotNull null
            SafeModeTripInfo(
                packageName = target.packageName,
                displayName = target.displayName,
                trippedAtMs = store.getLong(target.trippedAtKey(), 0L),
                reason = store.getString(target.trippedReasonKey(), "").orEmpty(),
            )
        }
        return SafeModeStatus(enabled = enabled, trippedTargets = tripped)
    }

    /**
     * Clears tripped UI markers whose recorded module or target APK fingerprint no longer matches
     * the installed packages (or when Safe Mode is disabled). Call from an IO thread.
     */
    fun pruneStaleTrippedTargets(context: Context): Boolean {
        val changed = synchronized(stateLock) {
            val store = prefs(context)
            val enabled = store.getBoolean(
                SafeModePolicy.KEY_SAFE_MODE_ENABLED,
                SafeModePolicy.DEFAULT_SAFE_MODE_ENABLED,
            )
            if (!enabled) {
                val hasAnyTripped = SafeModePolicy.activeTargets.any { store.getBoolean(it.trippedKey(), false) }
                if (!hasAnyTripped) return@synchronized false
                val editor = store.edit()
                clearAllTripped(editor)
                return@synchronized editor.commit()
            }
            val trippedTargets = SafeModePolicy.activeTargets.filter { store.getBoolean(it.trippedKey(), false) }
            if (trippedTargets.isEmpty()) return@synchronized false

            val currentModuleFp = resolvePackageApkFingerprint(context, context.packageName)
            var editor: android.content.SharedPreferences.Editor? = null
            for (target in trippedTargets) {
                val recordedModuleFp = store.getLong(target.trippedModuleVersionKey(), 0L)
                val recordedTargetFp = store.getLong(target.trippedTargetVersionKey(), 0L)
                val currentTargetFp = resolvePackageApkFingerprint(context, target.packageName)
                val staleByModule = recordedModuleFp != 0L && currentModuleFp != 0L && recordedModuleFp != currentModuleFp
                val staleByTarget = recordedTargetFp != 0L && currentTargetFp != 0L && recordedTargetFp != currentTargetFp
                if (staleByModule || staleByTarget) {
                    val edit = editor ?: store.edit().also { editor = it }
                    clearTrippedTarget(edit, target.packageName)
                }
            }
            val pending = editor ?: return@synchronized false
            pending.commit()
        }
        if (changed) notifyChanged()
        return changed
    }

    fun readBundle(context: Context): Bundle {
        val store = prefs(context)
        val safeModeEnabled = store.getBoolean(
            SafeModePolicy.KEY_SAFE_MODE_ENABLED,
            SafeModePolicy.DEFAULT_SAFE_MODE_ENABLED,
        )
        val miuiHomeEpoch = store.getInt(
            SafeModePolicy.resetEpochKeyFor(SafeModePolicy.MIUI_HOME_PACKAGE),
            0,
        )
        return Bundle().apply {
            for (feature in HookFeature.entries) {
                putBoolean(feature.key, store.getBoolean(feature.key, false))
            }
            putBoolean(SafeModePolicy.KEY_SAFE_MODE_ENABLED, safeModeEnabled)
            SafeModePolicy.encodeEpochBits(miuiHomeEpoch) { key, bitValue ->
                putBoolean(key, bitValue)
            }
        }
    }

    fun isAllowedCaller(
        callingUid: Int,
        packagesForUid: Array<String>?,
        myUid: Int = Process.myUid(),
    ): Boolean {
        if (callingUid == Process.SYSTEM_UID || callingUid == myUid) return true
        return packagesForUid?.any { it in ALLOWED_CALLER_PACKAGES } == true
    }

    /**
     * Validates that a caller reporting a Safe Mode trip is either the target package itself,
     * `system_server` (`SYSTEM_UID`, reserved for future watchdog reporting), or UniHook itself.
     */
    fun canReportSafeModeFor(
        callingUid: Int,
        packagesForUid: Array<String>?,
        reportedPackage: String,
        myUid: Int = Process.myUid(),
    ): Boolean {
        if (!SafeModePolicy.isProtected(reportedPackage)) return false
        if (callingUid == Process.SYSTEM_UID || callingUid == myUid) return true
        return packagesForUid?.any { it == reportedPackage } == true
    }

    private fun clearAllTripped(editor: android.content.SharedPreferences.Editor) {
        for (target in SafeModePolicy.activeTargets) {
            clearTrippedTarget(editor, target.packageName)
        }
    }

    private fun clearTrippedTarget(
        editor: android.content.SharedPreferences.Editor,
        packageName: String,
    ) {
        editor.putBoolean(SafeModePolicy.trippedKeyFor(packageName), false)
            .remove(SafeModePolicy.trippedAtKeyFor(packageName))
            .remove(SafeModePolicy.trippedReasonKeyFor(packageName))
            .remove(SafeModePolicy.trippedModuleVersionKeyFor(packageName))
            .remove(SafeModePolicy.trippedTargetVersionKeyFor(packageName))
    }

    private fun resolvePackageApkFingerprint(context: Context, packageName: String): Long {
        return runCatching {
            val info = context.packageManager.getApplicationInfo(packageName, 0)
            SafeModePolicy.computeApkFingerprint(info)
        }.getOrDefault(0L)
    }
}
