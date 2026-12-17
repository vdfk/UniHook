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
    }
}
