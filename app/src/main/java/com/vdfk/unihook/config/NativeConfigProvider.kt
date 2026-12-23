package com.vdfk.unihook.config

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import com.vdfk.unihook.core.SafeModePolicy

/**
 * Direct-boot aware provider exposing mirrored boolean feature switches and Safe Mode coordination
 * to native HYOS hooks and protected system targets (`com.android.systemui`, `com.miui.home`, and
 * future `system_server`).
 */
class NativeConfigProvider : ContentProvider() {
    override fun onCreate(): Boolean = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        val ctx = context ?: return null
        val callingUid = Binder.getCallingUid()
        val callerPackages = runCatching { ctx.packageManager.getPackagesForUid(callingUid) }.getOrNull()
        return when (method) {
            NativeConfigStore.METHOD_GET_FEATURES -> {
                if (!NativeConfigStore.isAllowedCaller(callingUid, callerPackages)) return null
                NativeConfigStore.readBundle(ctx)
            }

            NativeConfigStore.METHOD_REPORT_SAFE_MODE -> {
                val reportedPackage = arg?.trim().orEmpty()
                if (!NativeConfigStore.canReportSafeModeFor(callingUid, callerPackages, reportedPackage)) {
                    return null
                }
                val reason = extras?.getString(NativeConfigStore.EXTRA_REASON)
                val reportedEpoch = if (extras?.containsKey(NativeConfigStore.EXTRA_RESET_EPOCH) == true) {
                    extras.getInt(NativeConfigStore.EXTRA_RESET_EPOCH)
                } else {
                    null
                }
                val outcome = NativeConfigStore.recordSafeModeTripped(
                    context = ctx,
                    packageName = reportedPackage,
                    reason = reason,
                    reportedEpoch = reportedEpoch,
                )
                Bundle().apply {
                    putBoolean(
                        NativeConfigStore.RESULT_RECORDED,
                        outcome == NativeConfigStore.TripRecordOutcome.RECORDED,
                    )
                    putBoolean(
                        NativeConfigStore.RESULT_STALE,
                        outcome == NativeConfigStore.TripRecordOutcome.STALE,
                    )
                }
            }

            NativeConfigStore.METHOD_REPORT_SAFE_MODE_MIUI_HOME -> {
                val reportedPackage = SafeModePolicy.MIUI_HOME_PACKAGE
                if (!NativeConfigStore.canReportSafeModeFor(callingUid, callerPackages, reportedPackage)) {
                    return null
                }
                val outcome = NativeConfigStore.recordSafeModeTripped(
                    context = ctx,
                    packageName = reportedPackage,
                    reason = "系统桌面短时间内连续崩溃，已自动暂停 Native Hook",
                )
                Bundle().apply {
                    putBoolean(
                        NativeConfigStore.RESULT_RECORDED,
                        outcome == NativeConfigStore.TripRecordOutcome.RECORDED,
                    )
                    putBoolean(
                        NativeConfigStore.RESULT_STALE,
                        outcome == NativeConfigStore.TripRecordOutcome.STALE,
                    )
                }
            }

            else -> null
        }
    }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
    ): Cursor? = null

    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?,
    ): Int = 0
}
