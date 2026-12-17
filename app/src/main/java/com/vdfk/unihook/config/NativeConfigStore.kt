package com.vdfk.unihook.config

import android.content.Context
import android.os.Bundle
import android.os.Process
import com.vdfk.unihook.core.HookFeature

/**
 * Device-protected mirror of RemotePreferences for native HYOS hooks (API 102 cannot read
 * libxposed RemotePreferences directly from a DEX-less native process).
 */
internal object NativeConfigStore {
    const val AUTHORITY = "com.vdfk.unihook.native_config"
    const val METHOD_GET_FEATURES = "get_features"
    private const val PREFS_NAME = "native_features"
    private val ALLOWED_CALLER_PACKAGES = setOf("com.miui.home")

    fun sync(context: Context, features: Map<String, Boolean>) {
        val prefs = context.applicationContext
            .createDeviceProtectedStorageContext()
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val editor = prefs.edit()
        for (feature in HookFeature.entries) {
            editor.putBoolean(feature.key, features[feature.key] == true)
        }
        editor.commit()
    }

    fun readBundle(context: Context): Bundle {
        val prefs = context.applicationContext
            .createDeviceProtectedStorageContext()
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return Bundle().apply {
            for (feature in HookFeature.entries) {
                putBoolean(feature.key, prefs.getBoolean(feature.key, false))
            }
        }
    }

    fun isAllowedCaller(callingUid: Int, packagesForUid: Array<String>?, myUid: Int = Process.myUid()): Boolean {
        if (callingUid == Process.SYSTEM_UID || callingUid == myUid) return true
        return packagesForUid?.any { it in ALLOWED_CALLER_PACKAGES } == true
    }
}
