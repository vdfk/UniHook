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
        description = "为焦点通知添加可清除状态，点击清除所有消息时一并移除",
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
