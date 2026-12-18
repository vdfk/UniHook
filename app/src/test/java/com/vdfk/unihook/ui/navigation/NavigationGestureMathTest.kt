package com.vdfk.unihook.ui.navigation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NavigationGestureMathTest {

    @Test
    fun aospPredictiveBackShrinksForegroundAndUnderlayEquallyDuringDrag() {
        val width = 1080f
        val density = 3f
        for (dragT in listOf(0.25f, 0.5f, 1.0f)) {
            val state = NavigationGestureMath.predictiveBackTransforms(
                dragProgress = dragT,
                commitProgress = 0f,
                widthPx = width,
                density = density,
                fromRightEdge = false,
            )
            val expectedScale = 1f - 0.10f * dragT
            assertEquals(expectedScale, state.foreground.scale, 1e-5f)
            assertEquals(expectedScale, state.underlay.scale, 1e-5f)
            assertEquals(1f, state.foreground.alpha, 1e-5f)
        }

        // At full pre-commit progress (1.0), closing page matches AOSP 90% scale and (width/20 - 8dp) shift.
        val fullDrag = NavigationGestureMath.predictiveBackTransforms(
            dragProgress = 1f,
            commitProgress = 0f,
            widthPx = width,
            density = density,
            fromRightEdge = false,
        )
        assertEquals(0.90f, fullDrag.foreground.scale, 1e-5f)
        assertEquals(0.90f, fullDrag.underlay.scale, 1e-5f)
        assertEquals(width * 0.05f - 8f * density, fullDrag.foreground.translationX, 1e-4f)
    }

    @Test
    fun aospPredictiveBackPostCommitFliesOutForegroundFastAndExpandsUnderlay() {
        val width = 1080f
        val density = 3f
        val atRelease = NavigationGestureMath.predictiveBackTransforms(
            dragProgress = 0.7f,
            commitProgress = 0f,
            widthPx = width,
            density = density,
            fromRightEdge = false,
        )
        val midPostCommit = NavigationGestureMath.predictiveBackTransforms(
            dragProgress = 0.7f,
            commitProgress = 0.5f,
            widthPx = width,
            density = density,
            fromRightEdge = false,
        )
        val endPostCommit = NavigationGestureMath.predictiveBackTransforms(
            dragProgress = 0.7f,
            commitProgress = 1f,
            widthPx = width,
            density = density,
            fromRightEdge = false,
        )

        // Foreground is already gone halfway through post-commit while underlay is expanding toward 1.0.
        assertEquals(0f, midPostCommit.foreground.alpha, 1e-5f)
        assertTrue(midPostCommit.foreground.translationX > atRelease.foreground.translationX + width * 0.25f)
        assertTrue(midPostCommit.underlay.scale > atRelease.underlay.scale)
        assertTrue(midPostCommit.underlay.scale < 1f)

        // At end of post-commit, underlay rests cleanly at full screen.
        assertEquals(0f, endPostCommit.foreground.alpha, 1e-5f)
        assertEquals(1f, endPostCommit.underlay.scale, 1e-5f)
        assertEquals(0f, endPostCommit.underlay.translationX, 1e-5f)
        assertEquals(0f, endPostCommit.underlay.scrimAlpha, 1e-5f)
    }

    @Test
    fun slideTransformsTrackFingerOneToOneWithNoShadowAndDeepScrim() {
        val width = 1000f
        val start = NavigationGestureMath.slideTransforms(0f, width)
        assertEquals(0f, start.foreground.translationX, 1e-5f)
        assertEquals(-250f, start.underlay.translationX, 1e-5f)
        assertEquals(NavigationGestureMath.SLIDE_MAX_SCRIM_ALPHA, start.underlay.scrimAlpha, 1e-5f)
        assertEquals(0f, start.foreground.shadowElevationDp, 1e-5f)

        val mid = NavigationGestureMath.slideTransforms(0.5f, width)
        assertEquals(500f, mid.foreground.translationX, 1e-5f)
        assertEquals(-125f, mid.underlay.translationX, 1e-5f)
        assertEquals(0f, mid.foreground.shadowElevationDp, 1e-5f)
        assertEquals(NavigationGestureMath.SLIDE_MAX_SCRIM_ALPHA * 0.5f, mid.underlay.scrimAlpha, 1e-5f)

        val end = NavigationGestureMath.slideTransforms(1f, width)
        assertEquals(1000f, end.foreground.translationX, 1e-5f)
        assertEquals(0f, end.underlay.translationX, 1e-5f)
        assertEquals(0f, end.underlay.scrimAlpha, 1e-5f)
        assertEquals(0f, end.foreground.shadowElevationDp, 1e-5f)
    }

    @Test
    fun fastShortFlickResolvesVelocityAndCommitsSwipeBack() {
        val fastShortVelocity = NavigationGestureMath.resolveSwipeVelocityPxPerSec(
            trackerVelocityPxPerSec = 0f,
            totalDxPx = 90f,
            elapsedMs = 30L,
        )
        assertEquals(3000f, fastShortVelocity, 1e-3f)
        assertTrue(
            NavigationGestureMath.shouldCommitSwipeBack(
                progress = 0.08f,
                velocityPxPerSec = fastShortVelocity,
                commitVelocityPxPerSec = 1800f,
                cancelVelocityPxPerSec = -660f,
            ),
        )

        // Leftward cancel velocity from VelocityTracker is preserved and cancels commit.
        val leftwardCancel = NavigationGestureMath.resolveSwipeVelocityPxPerSec(
            trackerVelocityPxPerSec = -900f,
            totalDxPx = 400f,
            elapsedMs = 200L,
        )
        assertEquals(-900f, leftwardCancel, 1e-3f)
        assertFalse(
            NavigationGestureMath.shouldCommitSwipeBack(
                progress = 0.45f,
                velocityPxPerSec = leftwardCancel,
                commitVelocityPxPerSec = 1800f,
                cancelVelocityPxPerSec = -660f,
            ),
        )
    }

    @Test
    fun slowSwipeWithinFortyPercentWidthBouncesBackInsteadOfPopping() {
        assertEquals(0.40f, NavigationGestureMath.SWIPE_COMMIT_PROGRESS, 1e-5f)

        // Slow drag up to and including 40% width must not commit.
        for (progress in listOf(0.10f, 0.25f, 0.39f, 0.40f)) {
            val slowVelocity = NavigationGestureMath.resolveSwipeVelocityPxPerSec(
                trackerVelocityPxPerSec = 450f,
                totalDxPx = progress * 1080f,
                elapsedMs = 420L,
            )
            assertEquals(450f, slowVelocity, 1e-3f)
            assertFalse(
                "Expected slow swipe at progress=$progress to bounce back",
                NavigationGestureMath.shouldCommitSwipeBack(
                    progress = progress,
                    velocityPxPerSec = slowVelocity,
                    commitVelocityPxPerSec = 1800f,
                    cancelVelocityPxPerSec = -660f,
                ),
            )
        }

        // Slow drag exceeding 40% width commits and pops.
        assertTrue(
            NavigationGestureMath.shouldCommitSwipeBack(
                progress = 0.41f,
                velocityPxPerSec = 120f,
                commitVelocityPxPerSec = 1800f,
                cancelVelocityPxPerSec = -660f,
            ),
        )
    }

    @Test
    fun pausingBeforeReleaseZerosVelocitySoSubThresholdDragBouncesBack() {
        val pausedVelocity = NavigationGestureMath.resolveSwipeVelocityPxPerSec(
            trackerVelocityPxPerSec = 2400f,
            totalDxPx = 320f,
            elapsedMs = 220L,
            idleBeforeReleaseMs = NavigationGestureMath.SWIPE_STOP_IDLE_MS,
        )
        assertEquals(0f, pausedVelocity, 1e-5f)
        assertFalse(
            NavigationGestureMath.shouldCommitSwipeBack(
                progress = 0.35f,
                velocityPxPerSec = pausedVelocity,
                commitVelocityPxPerSec = 1800f,
                cancelVelocityPxPerSec = -660f,
            ),
        )
    }

    @Test
    fun routeSaveKeysAreDistinctBundleSafeStrings() {
        val keys = listOf(
            UniHookRoute.Home.saveKey,
            UniHookRoute.Appearance.saveKey,
            UniHookRoute.Detail("EDGE").saveKey,
            UniHookRoute.Detail("SYSTEM_UI").saveKey,
        )
        assertEquals(keys.size, keys.toSet().size)
        assertTrue(keys.all(String::isNotBlank))
    }
}
