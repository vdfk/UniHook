package com.vdfk.unihook.hook.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class NativeFeatureBridgeTest {
    @Test fun signalSocketNameFormatsFeatureKeyAndPidDeterministically() {
        assertEquals(
            "com.vdfk.unihook.native.casio_wac_guest_add_watch.12345",
            NativeFeatureBridge.signalSocketName("casio_wac_guest_add_watch", 12345),
        )
    }

    @Test fun signalSocketNameRejectsInvalidInputs() {
        assertThrows(IllegalArgumentException::class.java) {
            NativeFeatureBridge.signalSocketName("", 12345)
        }
        assertThrows(IllegalArgumentException::class.java) {
            NativeFeatureBridge.signalSocketName("bad.key", 12345)
        }
        assertThrows(IllegalArgumentException::class.java) {
            NativeFeatureBridge.signalSocketName("casio_wac_guest_add_watch", 0)
        }
        assertThrows(IllegalArgumentException::class.java) {
            NativeFeatureBridge.signalSocketName("casio_wac_guest_add_watch", -7)
        }
    }
}
