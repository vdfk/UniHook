package com.vdfk.unihook.config

import android.os.Process
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NativeConfigStoreTest {
    @Test fun allowsMiuiHomeSystemAndSelfCallersOnly() {
        assertTrue(NativeConfigStore.isAllowedCaller(10123, arrayOf("com.miui.home"), myUid = 10999))
        assertTrue(NativeConfigStore.isAllowedCaller(Process.SYSTEM_UID, null, myUid = 10999))
        assertTrue(NativeConfigStore.isAllowedCaller(10999, arrayOf("com.vdfk.unihook"), myUid = 10999))
    }

    @Test fun rejectsUntrustedOrUnknownCallers() {
        assertFalse(NativeConfigStore.isAllowedCaller(10200, arrayOf("com.example.other"), myUid = 10999))
        assertFalse(NativeConfigStore.isAllowedCaller(10200, emptyArray(), myUid = 10999))
        assertFalse(NativeConfigStore.isAllowedCaller(10200, null, myUid = 10999))
    }
}
