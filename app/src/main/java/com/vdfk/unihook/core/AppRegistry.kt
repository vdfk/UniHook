package com.vdfk.unihook.core

enum class HookFeature(
    val key: String,
    val title: String,
    val description: String? = null,
    val warningBadge: String? = null,
) {
    EDGE_CRX(
        key = "edge_crx",
        title = "修复 CRX 侧载",
        description = "修复被破坏的侧载流程并在浏览器设置页添加入口",
    ),
    BITWARDEN_PREMIUM(
        key = "bitwarden_premium",
        title = "解锁订阅功能",
        warningBadge = "风险自负",
    ),
    SETTINGS_WIFI_DISCONNECT(
        key = "settings_wifi_disconnect",
        title = "允许断开 Wi-Fi 连接",
        description = "在已连接 Wi-Fi 的详情页添加断开连接按钮",
    ),
    SYSTEM_UI_WIFI_DISCONNECT(
        key = "system_ui_wifi_disconnect",
        title = "允许在控制中心断开 Wi-Fi",
        description = "在控制中心快捷弹窗中点击已连接 Wi-Fi 以断开连接",
    ),
    SYSTEM_UI_FOCUS_NOTIFICATION_CLEARABLE(
        key = "system_ui_focus_notification_clearable",
        title = "允许清除焦点通知",
        description = "为焦点通知附加可清除属性，在清除所有消息时同步清除",
    ),
    MIUI_HOME_OPEN_AOSP_SETTINGS(
        key = "miui_home_open_aosp_settings",
        title = "打开原生应用详情",
        description = "长按最近任务卡片展开菜单的设置按钮打开原生应用详情",
    ),
    MIUI_HOME_EXPAND_HEADER_SETTINGS_TAP(
        key = "miui_home_expand_header_settings_tap",
        title = "点击应用名打开设置",
        description = "点击最近任务卡片上方的应用名进入应用详情",
    ),
    MIUI_HOME_GESTURE_LINE_XIAOAI_MUTUAL(
        key = "miui_home_gesture_line_xiaoai_mutual",
        title = "解锁手势提示线快捷功能",
        description = "解除长按和双击手势中仅能分别设置为识屏和对话的限制",
    ),
    CASIO_WAC_GUEST_ADD_WATCH(
        key = "casio_wac_guest_add_watch",
        title = "强制使用游客模式",
        description = "允许在不登录账号的情况下添加手表",
    ),
}

enum class AppQuickAction(val title: String) {
    INSTALL_CRX("安装 CRX 扩展"),
}

enum class HookApp(
    val defaultName: String,
    val packages: List<String>,
    val features: List<HookFeature>,
    val quickActions: List<AppQuickAction> = emptyList(),
) {
    EDGE(
        defaultName = "Microsoft Edge",
        packages = listOf("com.microsoft.emmx", "com.microsoft.emmx.beta", "com.microsoft.emmx.dev"),
        features = listOf(HookFeature.EDGE_CRX),
        quickActions = listOf(AppQuickAction.INSTALL_CRX),
    ),
    BITWARDEN(
        defaultName = "Bitwarden",
        packages = listOf("com.x8bit.bitwarden"),
        features = listOf(HookFeature.BITWARDEN_PREMIUM),
    ),
    SETTINGS(
        defaultName = "设置",
        packages = listOf("com.android.settings"),
        features = listOf(HookFeature.SETTINGS_WIFI_DISCONNECT),
    ),
    SYSTEM_UI(
        defaultName = "系统界面",
        packages = listOf("com.android.systemui"),
        features = listOf(
            HookFeature.SYSTEM_UI_WIFI_DISCONNECT,
            HookFeature.SYSTEM_UI_FOCUS_NOTIFICATION_CLEARABLE,
        ),
    ),
    MIUI_HOME(
        defaultName = "系统桌面",
        packages = listOf("com.miui.home"),
        features = listOf(
            HookFeature.MIUI_HOME_OPEN_AOSP_SETTINGS,
            HookFeature.MIUI_HOME_EXPAND_HEADER_SETTINGS_TAP,
            HookFeature.MIUI_HOME_GESTURE_LINE_XIAOAI_MUTUAL,
        ),
    ),
    CASIO_WATCHES(
        defaultName = "CASIO WATCHES",
        packages = listOf("com.casio.wac_app"),
        features = listOf(HookFeature.CASIO_WAC_GUEST_ADD_WATCH),
    );

    fun scopedPackages(installed: Set<String>, scope: Set<String>): List<String> =
        packages.filter { it in installed && it in scope }

    fun representative(installed: Set<String>, scope: Set<String>): String? =
        scopedPackages(installed, scope).firstOrNull()

    companion object {
        const val PREFERENCES = "features"
        const val CRX_ACTIVITY = "com.microsoft.edge.extensions.developer.ExtensionInstallByCrxActivity"
        val supportedPackages = entries.flatMap { it.packages }.toSet()
        fun forPackage(name: String) = entries.firstOrNull { name in it.packages }
        fun channelLabel(packageName: String): String? = when (packageName) {
            "com.microsoft.emmx" -> "Stable"
            "com.microsoft.emmx.beta" -> "Beta"
            "com.microsoft.emmx.dev" -> "Dev"
            else -> null
        }
    }
}
