package com.vdfk.unihook.core

import org.junit.Assert.*
import org.junit.Test

class AppRegistryTest {
    private val stable = "com.microsoft.emmx"
    private val beta = "com.microsoft.emmx.beta"
    private val dev = "com.microsoft.emmx.dev"
    @Test fun stableWinsAmongScopedInstalledChannels() {
        assertEquals(stable, HookApp.EDGE.representative(setOf(stable, beta, dev), setOf(stable, dev)))
    }
    @Test fun unscopedStableIsNeverDisplayedOrRestarted() {
        assertEquals(dev, HookApp.EDGE.representative(setOf(stable, dev), setOf(dev)))
        assertEquals(listOf(dev), HookApp.EDGE.scopedPackages(setOf(stable, dev), setOf(dev)))
    }
    @Test fun absentScopedChannelDoesNotHideInstalledFallback() {
        assertEquals(beta, HookApp.EDGE.representative(setOf(beta, dev), setOf(stable, beta, dev)))
        assertNull(HookApp.EDGE.representative(setOf(stable), setOf(dev)))
    }
    @Test fun edgeChannelLabelsAreMappedCorrectly() {
        assertEquals("Stable", HookApp.channelLabel(stable))
        assertEquals("Beta", HookApp.channelLabel(beta))
        assertEquals("Dev", HookApp.channelLabel(dev))
        assertNull(HookApp.channelLabel("com.x8bit.bitwarden"))
        assertNull(HookApp.channelLabel("com.android.settings"))
    }
    @Test fun settingsPackageResolvesToSettingsAppWithWifiDisconnectFeature() {
        assertEquals(HookApp.SETTINGS, HookApp.forPackage("com.android.settings"))
        assertEquals(listOf(HookFeature.SETTINGS_WIFI_DISCONNECT), HookApp.SETTINGS.features)
    }
    @Test fun systemUiPackageResolvesToSystemUiAppWithSystemUiFeatures() {
        assertEquals(HookApp.SYSTEM_UI, HookApp.forPackage("com.android.systemui"))
        assertEquals(
            listOf(
                HookFeature.SYSTEM_UI_WIFI_DISCONNECT,
                HookFeature.SYSTEM_UI_FOCUS_NOTIFICATION_CLEARABLE,
            ),
            HookApp.SYSTEM_UI.features,
        )
        assertEquals("允许在控制中心断开 Wi-Fi", HookFeature.SYSTEM_UI_WIFI_DISCONNECT.title)
        assertEquals("在控制中心快捷弹窗中点击已连接 Wi-Fi 以断开连接", HookFeature.SYSTEM_UI_WIFI_DISCONNECT.description)
        assertEquals("允许清除焦点通知", HookFeature.SYSTEM_UI_FOCUS_NOTIFICATION_CLEARABLE.title)
        assertEquals(
            "为焦点通知附加可清除属性，在清除所有消息时同步清除",
            HookFeature.SYSTEM_UI_FOCUS_NOTIFICATION_CLEARABLE.description,
        )
    }
    @Test fun miuiHomePackageResolvesToMiuiHomeAppWithOpenAospSettingsFeature() {
        assertEquals(HookApp.MIUI_HOME, HookApp.forPackage("com.miui.home"))
        assertEquals(
            listOf(
                HookFeature.MIUI_HOME_OPEN_AOSP_SETTINGS,
                HookFeature.MIUI_HOME_EXPAND_HEADER_SETTINGS_TAP,
                HookFeature.MIUI_HOME_GESTURE_LINE_XIAOAI_MUTUAL,
            ),
            HookApp.MIUI_HOME.features,
        )
        assertEquals("打开原生应用详情", HookFeature.MIUI_HOME_OPEN_AOSP_SETTINGS.title)
        assertEquals(
            "长按最近任务卡片展开菜单的设置按钮打开原生应用详情",
            HookFeature.MIUI_HOME_OPEN_AOSP_SETTINGS.description,
        )
        assertEquals("点击应用名打开设置", HookFeature.MIUI_HOME_EXPAND_HEADER_SETTINGS_TAP.title)
        assertEquals(
            "点击最近任务卡片上方的应用名进入应用详情",
            HookFeature.MIUI_HOME_EXPAND_HEADER_SETTINGS_TAP.description,
        )
        assertEquals("解锁手势提示线快捷功能", HookFeature.MIUI_HOME_GESTURE_LINE_XIAOAI_MUTUAL.title)
        assertEquals(
            "解除长按和双击手势中仅能分别设置为识屏和对话的限制",
            HookFeature.MIUI_HOME_GESTURE_LINE_XIAOAI_MUTUAL.description,
        )
        assertNull(HookApp.channelLabel("com.miui.home"))
    }
    @Test fun casioWatchesPackageResolvesWithGuestAddWatchFeature() {
        assertEquals(HookApp.CASIO_WATCHES, HookApp.forPackage("com.casio.wac_app"))
        assertEquals(listOf(HookFeature.CASIO_WAC_GUEST_ADD_WATCH), HookApp.CASIO_WATCHES.features)
        assertEquals("casio_wac_guest_add_watch", HookFeature.CASIO_WAC_GUEST_ADD_WATCH.key)
        assertEquals("强制使用游客模式", HookFeature.CASIO_WAC_GUEST_ADD_WATCH.title)
        assertEquals(
            "允许在不登录账号的情况下添加手表",
            HookFeature.CASIO_WAC_GUEST_ADD_WATCH.description,
        )
        assertNull(HookApp.channelLabel("com.casio.wac_app"))
    }
}
