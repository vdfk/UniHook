package com.vdfk.unihook.config

import android.os.Process
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NativeConfigStoreTest {
    @Test fun allowsMiuiHomeSystemUiSystemAndSelfCallersOnly() {
        assertTrue(NativeConfigStore.isAllowedCaller(10123, arrayOf("com.miui.home"), myUid = 10999))
        assertTrue(NativeConfigStore.isAllowedCaller(10124, arrayOf("com.android.systemui"), myUid = 10999))
        assertTrue(NativeConfigStore.isAllowedCaller(Process.SYSTEM_UID, null, myUid = 10999))
        assertTrue(NativeConfigStore.isAllowedCaller(10999, arrayOf("com.vdfk.unihook"), myUid = 10999))
    }

    @Test fun rejectsUntrustedOrUnknownCallers() {
        assertFalse(NativeConfigStore.isAllowedCaller(10200, arrayOf("com.example.other"), myUid = 10999))
        assertFalse(NativeConfigStore.isAllowedCaller(10200, arrayOf("com.android.settings"), myUid = 10999))
        assertFalse(NativeConfigStore.isAllowedCaller(10200, emptyArray(), myUid = 10999))
        assertFalse(NativeConfigStore.isAllowedCaller(10200, null, myUid = 10999))
    }

    @Test fun validatesSafeModeTripReporters() {
        assertTrue(
            NativeConfigStore.canReportSafeModeFor(
                10124,
                arrayOf("com.android.systemui"),
                "com.android.systemui",
                myUid = 10999,
            ),
        )
        assertTrue(
            NativeConfigStore.canReportSafeModeFor(
                10123,
                arrayOf("com.miui.home"),
                "com.miui.home",
                myUid = 10999,
            ),
        )
        // Future system_server watchdog is trusted to report for protected targets.
        assertTrue(
            NativeConfigStore.canReportSafeModeFor(
                Process.SYSTEM_UID,
                null,
                "com.android.systemui",
                myUid = 10999,
            ),
        )
        // Cross-package spoofing or unprotected packages are rejected.
        assertFalse(
            NativeConfigStore.canReportSafeModeFor(
                10123,
                arrayOf("com.miui.home"),
                "com.android.systemui",
                myUid = 10999,
            ),
        )
        assertFalse(
            NativeConfigStore.canReportSafeModeFor(
                10125,
                arrayOf("com.android.settings"),
                "com.android.settings",
                myUid = 10999,
            ),
        )
    }

    @Test fun rejectsStaleOrDisabledSafeModeTripReports() {
        assertTrue(NativeConfigStore.shouldAcceptTripReport(safeModeEnabled = true, currentEpoch = 3, reportedEpoch = 3))
        assertTrue(NativeConfigStore.shouldAcceptTripReport(safeModeEnabled = true, currentEpoch = 3, reportedEpoch = null))
        assertFalse(NativeConfigStore.shouldAcceptTripReport(safeModeEnabled = false, currentEpoch = 3, reportedEpoch = 3))
        assertFalse(NativeConfigStore.shouldAcceptTripReport(safeModeEnabled = false, currentEpoch = 3, reportedEpoch = null))
        assertFalse(NativeConfigStore.shouldAcceptTripReport(safeModeEnabled = true, currentEpoch = 4, reportedEpoch = 3))
    }
}
