package com.vdfk.unihook.data

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RootActionsTest {
    @Test fun persistentSystemUiUsesKillInsteadOfForceStop() {
        val command = RootActions.buildRestartCommand("com.android.systemui", 0)
        assertTrue(command.contains("kill \$(pidof 'com.android.systemui')"))
        assertFalse(command.contains("am force-stop"))
    }

    @Test fun persistentMiuiHomeUsesKillInsteadOfForceStop() {
        val command = RootActions.buildRestartCommand("com.miui.home", 0)
        assertTrue(command.contains("kill \$(pidof 'com.miui.home')"))
        assertFalse(command.contains("am force-stop"))
    }

    @Test fun regularPackagesKeepUsingForceStop() {
        val command = RootActions.buildRestartCommand("com.android.settings", 0)
        assertTrue(command.contains("am force-stop --user 0 'com.android.settings'"))
        assertFalse(command.contains("kill \$("))
        assertFalse(command.contains(".unihook_guard"))
    }

    @Test fun plannedRestartChecksDiskGuardHeaderBeforeDeleting() {
        val cleared = RootActions.buildRestartCommand(
            "com.android.systemui",
            0,
            clearSafeModeGuard = true,
        )
        assertTrue(cleared.contains("'/data/user_de/0/com.android.systemui/cache/.unihook_guard'"))
        assertTrue(cleared.contains("'/data/user_de/0/com.android.systemui/.unihook_guard'"))
        assertTrue(cleared.contains("od -An -tu4 -N32"))
        assertTrue(cleared.contains("1430800196"))
        assertTrue(cleared.contains("\"\$4\" = \"0\""))
        assertTrue(cleared.contains("\"\$7\" -lt 2"))
        assertTrue(cleared.contains("rm -f \"\$_g\""))
        assertTrue(cleared.contains("kill \$(pidof 'com.android.systemui')"))
        // Guard cleanup must run only when the process is actually alive, and before kill.
        val pidofIdx = cleared.indexOf("if pidof 'com.android.systemui'")
        val cleanupIdx = cleared.indexOf("for _g in")
        val killIdx = cleared.indexOf("kill \$(pidof 'com.android.systemui')")
        assertTrue(pidofIdx >= 0 && cleanupIdx > pidofIdx && killIdx > cleanupIdx)

        val preserved = RootActions.buildRestartCommand(
            "com.android.systemui",
            0,
            clearSafeModeGuard = false,
        )
        assertFalse(preserved.contains(".unihook_guard"))
    }
}
