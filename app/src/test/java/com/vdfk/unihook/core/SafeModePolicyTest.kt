package com.vdfk.unihook.core

import com.vdfk.unihook.hook.HookRegistry
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SafeModePolicyTest {
    @get:Rule val temp = TemporaryFolder()
    @Test fun defaultsEnabledAndProtectsOnlySystemUiAndMiuiHome() {
        assertTrue(SafeModePolicy.DEFAULT_SAFE_MODE_ENABLED)
        assertEquals(
            setOf("com.android.systemui", "com.miui.home"),
            SafeModePolicy.activePackages,
        )
        assertTrue(SafeModePolicy.isProtected("com.android.systemui"))
        assertTrue(SafeModePolicy.isProtected("com.miui.home"))
        assertFalse(SafeModePolicy.isProtected("com.android.settings"))
        assertFalse(SafeModePolicy.isProtected("com.casio.wac_app"))
        assertFalse(SafeModePolicy.isProtected("com.microsoft.emmx"))
        assertFalse(SafeModePolicy.isProtected("com.x8bit.bitwarden"))
        // Reserved for future system_server support, inactive today.
        assertFalse(SafeModePolicy.isProtected("android"))
        assertTrue(
            SafeModePolicy.SafeModeTarget.entries.any {
                it == SafeModePolicy.SafeModeTarget.SYSTEM_SERVER && !it.active
            },
        )
    }

    @Test fun pureNativeMiuiHomeFeaturesBypassJavaGuard() {
        for (feature in HookApp.MIUI_HOME.features) {
            assertFalse(HookRegistry.isJavaHandled(feature))
        }
        for (feature in HookApp.SYSTEM_UI.features) {
            assertTrue(HookRegistry.isJavaHandled(feature))
        }
    }

    @Test fun epochBitEncodingRoundTripsAndWrapsAt16Bits() {
        for (sample in listOf(0, 1, 2, 42, 255, 4096, 32768, 65535)) {
            val bits = mutableMapOf<String, Boolean>()
            SafeModePolicy.encodeEpochBits(sample) { k, v -> bits[k] = v }
            assertEquals(SafeModePolicy.EPOCH_BIT_COUNT, bits.size)
            var decoded = 0
            for (bit in 0 until SafeModePolicy.EPOCH_BIT_COUNT) {
                if (bits[SafeModePolicy.miuiHomeEpochBitKey(bit)] == true) {
                    decoded = decoded or (1 shl bit)
                }
            }
            assertEquals(sample, decoded)
        }
        assertEquals(0, SafeModePolicy.nextEpoch(SafeModePolicy.EPOCH_MASK))
        assertEquals(1, SafeModePolicy.nextEpoch(0))
    }

    @Test fun apkFingerprintIsDeterministicAndChangesOnFileUpdate() {
        assertEquals(0L, SafeModePolicy.computeApkFingerprint(null as String?))
        assertEquals(0L, SafeModePolicy.computeApkFingerprint(""))

        val apk = File(temp.root, "base.apk")
        apk.writeBytes(byteArrayOf(1, 2, 3, 4))
        val first = SafeModePolicy.computeApkFingerprint(apk.absolutePath)
        assertNotEquals(0L, first)
        assertEquals(first, SafeModePolicy.computeApkFingerprint(apk.absolutePath))

        apk.writeBytes(byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8))
        val updated = SafeModePolicy.computeApkFingerprint(apk.absolutePath)
        assertNotEquals(first, updated)
    }
}
