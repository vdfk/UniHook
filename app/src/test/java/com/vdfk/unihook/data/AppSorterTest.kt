package com.vdfk.unihook.data

import android.content.pm.ApplicationInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AppSorterTest {

    private data class DummyApp(
        val id: String,
        val label: String,
        val isSystem: Boolean,
    )

    private val fullPinyinMap = mapOf(
        "设置" to "shè zhì",
        "系统界面" to "xì tǒng jiè miàn",
        "系统桌面" to "xì tǒng zhuō miàn",
        "安全中心" to "ān quán zhōng xīn",
        "哔哩哔哩" to "bì lī bì lī",
        "微信" to "wēi xìn",
        "支付宝" to "zhī fù bǎo",
        "小米桌面" to "xiǎo mǐ zhuō miàn",
        "Android 系统" to "Android xì tǒng",
    )

    private val simulatedIcuTransliterator: (String) -> String = { text ->
        fullPinyinMap[text] ?: text
    }

    @Test
    fun userAppsAlwaysSortAboveSystemApps() {
        val input = listOf(
            DummyApp("com.android.settings", "设置", isSystem = true),
            DummyApp("com.android.systemui", "系统界面", isSystem = true),
            DummyApp("com.miui.home", "系统桌面", isSystem = true),
            DummyApp("com.microsoft.emmx", "Microsoft Edge", isSystem = false),
            DummyApp("com.x8bit.bitwarden", "Bitwarden", isSystem = false),
            DummyApp("com.casio.wac_app", "CASIO WATCHES", isSystem = false),
        )

        val sorted = AppSorter.sortByHiddenGroupAndName(
            items = input,
            isSystem = { it.isSystem },
            displayName = { it.label },
            tieBreakerId = { it.id },
            transliterate = simulatedIcuTransliterator,
        )

        assertEquals(
            listOf(
                "Bitwarden",
                "CASIO WATCHES",
                "Microsoft Edge",
                "设置",
                "系统界面",
                "系统桌面",
            ),
            sorted.map { it.label },
        )
    }

    @Test
    fun chineseAndEnglishInterleaveAlphabeticallyWithinEachHiddenGroup() {
        val input = listOf(
            DummyApp("sys.z", "系统桌面", isSystem = true),
            DummyApp("sys.s", "设置", isSystem = true),
            DummyApp("sys.ui", "SystemUI", isSystem = true),
            DummyApp("sys.a", "安全中心", isSystem = true),
            DummyApp("sys.android", "Android 系统", isSystem = true),
            DummyApp("sys.j", "系统界面", isSystem = true),
            DummyApp("user.wx", "微信", isSystem = false),
            DummyApp("user.edge", "Edge", isSystem = false),
            DummyApp("user.zfb", "支付宝", isSystem = false),
            DummyApp("user.bw", "Bitwarden", isSystem = false),
            DummyApp("user.bili", "哔哩哔哩", isSystem = false),
            DummyApp("user.casio", "CASIO WATCHES", isSystem = false),
            DummyApp("user.zoom", "Zoom", isSystem = false),
        )

        val sorted = AppSorter.sortByHiddenGroupAndName(
            items = input,
            isSystem = { it.isSystem },
            displayName = { it.label },
            tieBreakerId = { it.id },
            transliterate = simulatedIcuTransliterator,
        )

        assertEquals(
            listOf(
                // User apps (hidden group 1): mixed Chinese + English alphabetical
                "哔哩哔哩",       // bi li bi li
                "Bitwarden",     // bitwarden
                "CASIO WATCHES", // casio watches
                "Edge",          // edge
                "微信",           // wei xin
                "支付宝",         // zhi fu bao
                "Zoom",          // zoom
                // System apps (hidden group 2): mixed Chinese + English alphabetical
                "安全中心",       // an quan zhong xin
                "Android 系统",   // android xi tong
                "设置",           // she zhi
                "SystemUI",      // systemui
                "系统界面",       // xi tong jie mian
                "系统桌面",       // xi tong zhuo mian
            ),
            sorted.map { it.label },
        )
    }

    @Test
    fun jvmFallbackStillInterleavesChineseAndEnglishAlphabetically() {
        val input = listOf(
            DummyApp("com.miui.home", "系统桌面", isSystem = true),
            DummyApp("com.android.settings", "设置", isSystem = true),
            DummyApp("com.android.systemui", "系统界面", isSystem = true),
            DummyApp("user.wx", "微信", isSystem = false),
            DummyApp("user.edge", "Edge", isSystem = false),
            DummyApp("user.bw", "Bitwarden", isSystem = false),
            DummyApp("user.casio", "CASIO WATCHES", isSystem = false),
            DummyApp("user.zfb", "支付宝", isSystem = false),
        )

        val sorted = AppSorter.sortByHiddenGroupAndName(
            items = input,
            isSystem = { it.isSystem },
            displayName = { it.label },
            tieBreakerId = { it.id },
        )

        assertEquals(
            listOf(
                "Bitwarden",
                "CASIO WATCHES",
                "Edge",
                "微信",
                "支付宝",
                "设置",
                "系统界面",
                "系统桌面",
            ),
            sorted.map { it.label },
        )
    }

    @Test
    fun edgeChannelsStayInStableBetaDevOrderAlphabetically() {
        val input = listOf(
            DummyApp("com.microsoft.emmx.dev", "Edge Dev", isSystem = false),
            DummyApp("com.microsoft.emmx.beta", "Edge Beta", isSystem = false),
            DummyApp("com.microsoft.emmx", "Edge", isSystem = false),
        )

        val sorted = AppSorter.sortByHiddenGroupAndName(
            items = input,
            isSystem = { it.isSystem },
            displayName = { it.label },
            tieBreakerId = { it.id },
            transliterate = simulatedIcuTransliterator,
        )

        assertEquals(
            listOf("Edge", "Edge Beta", "Edge Dev"),
            sorted.map { it.label },
        )
    }

    @Test
    fun systemAppFlagsDetectSystemAndUpdatedSystemApps() {
        assertFalse(AppCatalog.isSystemAppFlags(0))
        assertTrue(AppCatalog.isSystemAppFlags(ApplicationInfo.FLAG_SYSTEM))
        assertTrue(AppCatalog.isSystemAppFlags(ApplicationInfo.FLAG_UPDATED_SYSTEM_APP))
        assertTrue(AppCatalog.isSystemAppFlags(ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP))
    }
}
