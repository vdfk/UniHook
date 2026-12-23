package com.vdfk.unihook.hook

import com.vdfk.unihook.core.HookFeature
import com.vdfk.unihook.hook.bitwarden.BitwardenFeature
import com.vdfk.unihook.hook.core.HookEnvironment
import com.vdfk.unihook.hook.core.NativeFeatureBridge
import com.vdfk.unihook.hook.edge.EdgeCrxFeature
import com.vdfk.unihook.hook.settings.SettingsWifiDisconnectFeature
import com.vdfk.unihook.hook.systemui.SystemUiFocusNotificationClearFeature
import com.vdfk.unihook.hook.systemui.SystemUiWifiDisconnectFeature

/** Feature implementations stay out of the UI's metadata registry. */
internal object HookRegistry {
    /**
     * Returns false for pure-native HYOS features whose hooks and Safe Mode guard are owned
     * exclusively by `libunihook_native.so`, preventing dual Java/native guard contention.
     */
    fun isJavaHandled(feature: HookFeature): Boolean = when (feature) {
        HookFeature.MIUI_HOME_OPEN_AOSP_SETTINGS,
        HookFeature.MIUI_HOME_EXPAND_HEADER_SETTINGS_TAP,
        HookFeature.MIUI_HOME_GESTURE_LINE_XIAOAI_MUTUAL -> false

        else -> true
    }

    fun install(feature: HookFeature, environment: HookEnvironment) {
        when (feature) {
            HookFeature.EDGE_CRX -> EdgeCrxFeature(environment).install(environment.classLoader)
            HookFeature.BITWARDEN_PREMIUM -> BitwardenFeature.install(environment.installer, environment.logger, environment.classLoader)
            HookFeature.SETTINGS_WIFI_DISCONNECT -> SettingsWifiDisconnectFeature.install(environment.installer, environment.logger, environment.classLoader)
            HookFeature.SYSTEM_UI_WIFI_DISCONNECT -> SystemUiWifiDisconnectFeature.install(environment.installer, environment.logger, environment.classLoader)
            HookFeature.SYSTEM_UI_FOCUS_NOTIFICATION_CLEARABLE -> SystemUiFocusNotificationClearFeature.install(environment.installer, environment.logger, environment.classLoader)
            HookFeature.MIUI_HOME_OPEN_AOSP_SETTINGS,
            HookFeature.MIUI_HOME_EXPAND_HEADER_SETTINGS_TAP,
            HookFeature.MIUI_HOME_GESTURE_LINE_XIAOAI_MUTUAL ->
                environment.logger.info("Handled by HYOS native entry (libunihook_native.so)")
            HookFeature.CASIO_WAC_GUEST_ADD_WATCH ->
                NativeFeatureBridge.armAndLoad(feature.key, environment.logger)
        }
    }
}
