package com.vdfk.unihook.hook.core

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SafeModeGuardTest {
    @get:Rule val temp = TemporaryFolder()

    private fun guardFile(): File = File(temp.root, ".unihook_guard")

    @Test fun tripsOnThirdStartAfterTwoUnconfirmedCrashesWithinWindow() {
        val file = guardFile()
        val first = SafeModeGuard.evaluateAndArm(
            file = file,
            safeModeEnabled = true,
            remoteResetEpoch = 0,
            moduleVersion = 10L,
            targetVersion = 100L,
            nowMs = 1_000L,
        )
        assertEquals(SafeModeGuard.Decision.ProceedArmed(1), first)

        val second = SafeModeGuard.evaluateAndArm(
            file = file,
            safeModeEnabled = true,
            remoteResetEpoch = 0,
            moduleVersion = 10L,
            targetVersion = 100L,
            nowMs = 5_000L,
        )
        assertEquals(SafeModeGuard.Decision.ProceedArmed(2), second)

        val third = SafeModeGuard.evaluateAndArm(
            file = file,
            safeModeEnabled = true,
            remoteResetEpoch = 0,
            moduleVersion = 10L,
            targetVersion = 100L,
            nowMs = 9_000L,
        )
        assertEquals(
            SafeModeGuard.Decision.Tripped(newlyTripped = true, unconfirmedBoots = 2),
            third,
        )

        // Remains tripped on subsequent starts even after crash window expires.
        val fourth = SafeModeGuard.evaluateAndArm(
            file = file,
            safeModeEnabled = true,
            remoteResetEpoch = 0,
            moduleVersion = 10L,
            targetVersion = 100L,
            nowMs = 900_000L,
        )
        assertEquals(
            SafeModeGuard.Decision.Tripped(newlyTripped = false, unconfirmedBoots = 2),
            fourth,
        )
    }

    @Test fun epochMismatchBeforeTrippingDoesNotBypassThreshold() {
        val file = guardFile()
        assertEquals(
            SafeModeGuard.Decision.ProceedArmed(1),
            SafeModeGuard.evaluateAndArm(file, true, 0, 10L, 100L, nowMs = 1_000L),
        )
        assertEquals(
            SafeModeGuard.Decision.ProceedArmed(2),
            SafeModeGuard.evaluateAndArm(file, true, 0, 10L, 100L, nowMs = 2_000L),
        )
        // Even if remoteResetEpoch differs on the 3rd boot, safeModeActive wasn't anchored yet,
        // so threshold MUST still trip and anchor the new remote epoch.
        assertEquals(
            SafeModeGuard.Decision.Tripped(newlyTripped = true, unconfirmedBoots = 2),
            SafeModeGuard.evaluateAndArm(file, true, 5, 10L, 100L, nowMs = 3_000L),
        )
        // Only a subsequent bump (6 != anchored 5) exits Safe Mode.
        assertEquals(
            SafeModeGuard.Decision.ProceedArmed(1),
            SafeModeGuard.evaluateAndArm(file, true, 6, 10L, 100L, nowMs = 4_000L),
        )
    }

    @Test fun disarmClearsCounterAndPreventsFalseTrip() {
        val file = guardFile()
        SafeModeGuard.evaluateAndArm(file, true, 0, 10L, 100L, nowMs = 1_000L)
        assertTrue(SafeModeGuard.disarm(file, 0, 10L, 100L))

        val next = SafeModeGuard.evaluateAndArm(file, true, 0, 10L, 100L, nowMs = 20_000L)
        assertEquals(SafeModeGuard.Decision.ProceedArmed(1), next)
    }

    @Test fun disarmStartsFreshCrashWindowForNextBurst() {
        val file = guardFile()
        assertEquals(
            SafeModeGuard.Decision.ProceedArmed(1),
            SafeModeGuard.evaluateAndArm(file, true, 0, 10L, 100L, nowMs = 1_000L),
        )
        assertTrue(SafeModeGuard.disarm(file, 0, 10L, 100L))

        // Two crashes 3s apart starting at t=41s must trip at t=47s rather than inheriting t=1s.
        assertEquals(
            SafeModeGuard.Decision.ProceedArmed(1),
            SafeModeGuard.evaluateAndArm(file, true, 0, 10L, 100L, nowMs = 41_000L),
        )
        assertEquals(
            SafeModeGuard.Decision.ProceedArmed(2),
            SafeModeGuard.evaluateAndArm(file, true, 0, 10L, 100L, nowMs = 44_000L),
        )
        assertEquals(
            SafeModeGuard.Decision.Tripped(newlyTripped = true, unconfirmedBoots = 2),
            SafeModeGuard.evaluateAndArm(file, true, 0, 10L, 100L, nowMs = 47_000L),
        )
    }

    @Test fun disarmReturnsFalseOnWriteFailure() {
        val file = guardFile()
        val blockingTmpDir = File(file.parentFile, "${file.name}.tmp")
        assertTrue(blockingTmpDir.mkdir())
        val errors = mutableListOf<String>()
        assertFalse(SafeModeGuard.disarm(file, 0, 10L, 100L) { msg, _ -> errors += msg })
        assertTrue(errors.isNotEmpty())
    }

    @Test fun expiredWindowResetsCounter() {
        val file = guardFile()
        SafeModeGuard.evaluateAndArm(file, true, 0, 10L, 100L, nowMs = 1_000L)
        SafeModeGuard.evaluateAndArm(file, true, 0, 10L, 100L, nowMs = 5_000L)

        val afterWindow = SafeModeGuard.evaluateAndArm(file, true, 0, 10L, 100L, nowMs = 60_000L)
        assertEquals(SafeModeGuard.Decision.ProceedArmed(1), afterWindow)
    }

    @Test fun resetEpochAndVersionChangeExitSafeMode() {
        val file = guardFile()
        SafeModeGuard.evaluateAndArm(file, true, 0, 10L, 100L, nowMs = 1_000L)
        SafeModeGuard.evaluateAndArm(file, true, 0, 10L, 100L, nowMs = 2_000L)
        val tripped = SafeModeGuard.evaluateAndArm(file, true, 0, 10L, 100L, nowMs = 3_000L)
        assertTrue(tripped is SafeModeGuard.Decision.Tripped)

        // User taps "解除安全模式" -> epoch bumps to 1.
        val afterReset = SafeModeGuard.evaluateAndArm(file, true, 1, 10L, 100L, nowMs = 4_000L)
        assertEquals(SafeModeGuard.Decision.ProceedArmed(1), afterReset)

        // Trip again at epoch 1.
        SafeModeGuard.evaluateAndArm(file, true, 1, 10L, 100L, nowMs = 5_000L)
        assertTrue(SafeModeGuard.evaluateAndArm(file, true, 1, 10L, 100L, nowMs = 6_000L) is SafeModeGuard.Decision.Tripped)

        // Upgrading module version automatically exits stale Safe Mode.
        val afterUpgrade = SafeModeGuard.evaluateAndArm(file, true, 1, 11L, 100L, nowMs = 7_000L)
        assertEquals(SafeModeGuard.Decision.ProceedArmed(1), afterUpgrade)
    }

    @Test fun disablingSafeModeClearsGuardAndProceedsUnprotected() {
        val file = guardFile()
        SafeModeGuard.evaluateAndArm(file, true, 0, 10L, 100L, nowMs = 1_000L)
        assertTrue(file.exists())

        val disabled = SafeModeGuard.evaluateAndArm(file, false, 0, 10L, 100L, nowMs = 2_000L)
        assertEquals(SafeModeGuard.Decision.ProceedUnprotected, disabled)
        assertFalse(file.exists())
    }

    @Test fun corruptGuardFailsClosedEvenWithNonZeroEpochUntilReset() {
        val file = guardFile()
        file.writeBytes(byteArrayOf(1, 2, 3, 4))
        val result = SafeModeGuard.evaluateAndArm(file, true, 3, 10L, 100L, nowMs = 1_000L)
        assertEquals(
            SafeModeGuard.Decision.Tripped(newlyTripped = true, unconfirmedBoots = 2, corruptGuard = true),
            result,
        )
        // Still tripped at epoch 3.
        assertEquals(
            SafeModeGuard.Decision.Tripped(newlyTripped = false, unconfirmedBoots = 2),
            SafeModeGuard.evaluateAndArm(file, true, 3, 10L, 100L, nowMs = 2_000L),
        )
        // User bumps epoch to 4 -> recovers cleanly.
        assertEquals(
            SafeModeGuard.Decision.ProceedArmed(1),
            SafeModeGuard.evaluateAndArm(file, true, 4, 10L, 100L, nowMs = 3_000L),
        )
    }

    @Test fun corruptGuardWithWriteFailureUnlinksAndProceedsUnprotected() {
        val file = guardFile()
        file.writeBytes(byteArrayOf(1, 2, 3, 4))
        // Blocking the atomic temp file path with a directory forces tryWriteRecord to fail.
        val blockingTmpDir = File(file.parentFile, "${file.name}.tmp")
        assertTrue(blockingTmpDir.mkdir())
        val errors = mutableListOf<String>()

        val result = SafeModeGuard.evaluateAndArm(
            file = file,
            safeModeEnabled = true,
            remoteResetEpoch = 3,
            moduleVersion = 10L,
            targetVersion = 100L,
            nowMs = 1_000L,
            onIoError = { msg, _ -> errors += msg },
        )
        assertEquals(SafeModeGuard.Decision.ProceedUnprotected, result)
        assertFalse(file.exists())
        assertTrue(errors.isNotEmpty())
    }

    @Test fun writeIoFailureFailsOpenWithExplicitErrorCallback() {
        // Passing a directory as the guard file path triggers an I/O failure on read/write.
        val dirAsFile = temp.newFolder("not_a_file")
        val errors = mutableListOf<String>()
        val result = SafeModeGuard.evaluateAndArm(
            file = dirAsFile,
            safeModeEnabled = true,
            remoteResetEpoch = 0,
            moduleVersion = 10L,
            targetVersion = 100L,
            nowMs = 1_000L,
            onIoError = { msg, _ -> errors += msg },
        )
        assertEquals(SafeModeGuard.Decision.ProceedUnprotected, result)
        assertTrue(errors.isNotEmpty())
    }

    @Test fun oversizedGuardFileIsDetectedAsCorruptWithBoundedRead() {
        val file = guardFile()
        file.writeBytes(ByteArray(1024) { 0x42 })
        assertEquals(
            SafeModeGuard.Decision.Tripped(newlyTripped = true, unconfirmedBoots = 2, corruptGuard = true),
            SafeModeGuard.evaluateAndArm(file, true, 2, 10L, 100L, nowMs = 1_000L),
        )
    }

    @Test fun emptyGuardFileIsTreatedAsCorrupt() {
        val file = guardFile()
        file.writeBytes(ByteArray(0))
        assertEquals(
            SafeModeGuard.Decision.Tripped(newlyTripped = true, unconfirmedBoots = 2, corruptGuard = true),
            SafeModeGuard.evaluateAndArm(file, true, 1, 10L, 100L, nowMs = 1_000L),
        )
    }

    @Test fun exactWindowBoundaryAndClockRollbackBehavePredictably() {
        val file = guardFile()
        // Boot 1 at t=10_000, Boot 2 at t=20_000.
        assertEquals(
            SafeModeGuard.Decision.ProceedArmed(1),
            SafeModeGuard.evaluateAndArm(file, true, 0, 10L, 100L, nowMs = 10_000L),
        )
        assertEquals(
            SafeModeGuard.Decision.ProceedArmed(2),
            SafeModeGuard.evaluateAndArm(file, true, 0, 10L, 100L, nowMs = 20_000L),
        )
        // Clock rollback (nowMs < windowStartMs) starts a fresh window at count=1 rather than tripping.
        assertEquals(
            SafeModeGuard.Decision.ProceedArmed(1),
            SafeModeGuard.evaluateAndArm(file, true, 0, 10L, 100L, nowMs = 5_000L),
        )
        assertEquals(
            SafeModeGuard.Decision.ProceedArmed(2),
            SafeModeGuard.evaluateAndArm(file, true, 0, 10L, 100L, nowMs = 15_000L),
        )
        // Exactly at 45_000ms boundary (5_000 + 45_000 = 50_000) is inclusive and trips Safe Mode.
        assertEquals(
            SafeModeGuard.Decision.Tripped(newlyTripped = true, unconfirmedBoots = 2),
            SafeModeGuard.evaluateAndArm(file, true, 0, 10L, 100L, nowMs = 50_000L),
        )
    }

    @Test fun resetEpochWrapsCleanlyFrom65535ToZeroAndTargetsStayIsolated() {
        val systemUiGuard = File(temp.root, "systemui.guard")
        val miuiHomeGuard = File(temp.root, "miuihome.guard")

        // Trip SystemUI at epoch 65535.
        assertEquals(
            SafeModeGuard.Decision.ProceedArmed(1),
            SafeModeGuard.evaluateAndArm(systemUiGuard, true, 65535, 10L, 100L, nowMs = 1_000L),
        )
        assertEquals(
            SafeModeGuard.Decision.ProceedArmed(2),
            SafeModeGuard.evaluateAndArm(systemUiGuard, true, 65535, 10L, 100L, nowMs = 2_000L),
        )
        assertEquals(
            SafeModeGuard.Decision.Tripped(newlyTripped = true, unconfirmedBoots = 2),
            SafeModeGuard.evaluateAndArm(systemUiGuard, true, 65535, 10L, 100L, nowMs = 3_000L),
        )

        // Independent target guard is completely unaffected.
        assertEquals(
            SafeModeGuard.Decision.ProceedArmed(1),
            SafeModeGuard.evaluateAndArm(miuiHomeGuard, true, 0, 10L, 200L, nowMs = 3_000L),
        )

        // Epoch wraps from 65535 -> 0 and exits Safe Mode cleanly.
        val wrapped = com.vdfk.unihook.core.SafeModePolicy.nextEpoch(65535)
        assertEquals(0, wrapped)
        assertEquals(
            SafeModeGuard.Decision.ProceedArmed(1),
            SafeModeGuard.evaluateAndArm(systemUiGuard, true, wrapped, 10L, 100L, nowMs = 4_000L),
        )
    }
}
