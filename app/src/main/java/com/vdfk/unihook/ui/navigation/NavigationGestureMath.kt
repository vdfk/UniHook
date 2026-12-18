package com.vdfk.unihook.ui.navigation

internal data class LayerTransform(
    val translationX: Float = 0f,
    val scale: Float = 1f,
    val alpha: Float = 1f,
    val cornerRadiusDp: Float = 0f,
    val shadowElevationDp: Float = 0f,
)

internal data class UnderlayTransform(
    val translationX: Float = 0f,
    val scale: Float = 1f,
    val scrimAlpha: Float = 0f,
    val cornerFraction: Float = 0f,
)

internal data class TransitionTransforms(
    val foreground: LayerTransform,
    val underlay: UnderlayTransform,
)

internal object NavigationGestureMath {
    const val SWIPE_COMMIT_PROGRESS = 0.40f
    const val FAST_FLICK_MAX_DURATION_MS = 120L
    const val SWIPE_STOP_IDLE_MS = 80L
    const val SWIPE_UNDERLAY_PARALLAX = 0.25f
    const val SLIDE_MAX_SCRIM_ALPHA = 0.36f

    // Aligned with AOSP DefaultCrossActivityBackAnimation / Android predictive back design guidance:
    // - Pre-commit: both closing & entering surfaces shrink by the exact same 10% (1.0 -> 0.9),
    //   closing shifts by (width / 20 - 8dp) leaving an 8dp gap to the opposite screen edge.
    // - Post-commit: closing surface flies out rapidly during the first ~50% of post-commit,
    //   while entering surface expands smoothly back to full screen (0.9 -> 1.0).
    const val AOSP_PRE_COMMIT_MIN_SCALE = 0.90f
    const val AOSP_EDGE_MARGIN_DP = 8f
    const val AOSP_ENTERING_PEEK_OFFSET_DP = 28f
    const val AOSP_PREDICTIVE_MAX_SCRIM_ALPHA = 0.22f
    const val AOSP_POST_COMMIT_DURATION_MS = 260
    private const val AOSP_CLOSING_EXIT_PHASE = 0.50f
    private const val AOSP_CLOSING_FLY_OUT_SHIFT_RATIO = 0.34f
    private const val AOSP_CLOSING_FLY_OUT_EXTRA_SCALE = 0.94f

    /**
     * Resolves rightward swipe velocity while guarding against 1-2 frame fast flicks where
     * [VelocityTracker] can under-report. Slow drags and pauses before release rely on
     * instantaneous tracker velocity so they do not accidentally commit below the distance threshold.
     * Negative (leftward cancel) readings are preserved.
     */
    fun resolveSwipeVelocityPxPerSec(
        trackerVelocityPxPerSec: Float,
        totalDxPx: Float,
        elapsedMs: Long,
        idleBeforeReleaseMs: Long = 0L,
    ): Float {
        if (idleBeforeReleaseMs >= SWIPE_STOP_IDLE_MS) return 0f
        if (trackerVelocityPxPerSec < 0f) return trackerVelocityPxPerSec
        if (elapsedMs in 1L..FAST_FLICK_MAX_DURATION_MS && totalDxPx > 0f) {
            val averageVelocity = totalDxPx * 1000f / elapsedMs.toFloat()
            return maxOf(trackerVelocityPxPerSec, averageVelocity)
        }
        return trackerVelocityPxPerSec
    }

    /**
     * Evaluates whether an interactive rightward swipe-back gesture should commit on release.
     * Actively flicking back toward the left cancels even past the distance threshold.
     * Slow drags that do not exceed [SWIPE_COMMIT_PROGRESS] bounce back instead of popping.
     */
    fun shouldCommitSwipeBack(
        progress: Float,
        velocityPxPerSec: Float,
        commitVelocityPxPerSec: Float,
        cancelVelocityPxPerSec: Float,
    ): Boolean {
        if (velocityPxPerSec <= cancelVelocityPxPerSec) return false
        return progress > SWIPE_COMMIT_PROGRESS || velocityPxPerSec >= commitVelocityPxPerSec
    }

    /**
     * Transforms for horizontal slide transitions (push, programmatic pop, and iOS swipe-back).
     * [dismissProgress] = 0f means foreground fully visible; 1f means foreground fully off-screen right.
     */
    fun slideTransforms(
        dismissProgress: Float,
        widthPx: Float,
    ): TransitionTransforms {
        val t = dismissProgress.coerceIn(0f, 1f)
        val remaining = 1f - t
        return TransitionTransforms(
            foreground = LayerTransform(
                translationX = widthPx * t,
                scale = 1f,
                alpha = 1f,
                cornerRadiusDp = 0f,
                shadowElevationDp = 0f,
            ),
            underlay = UnderlayTransform(
                translationX = -widthPx * SWIPE_UNDERLAY_PARALLAX * remaining,
                scale = 1f,
                scrimAlpha = SLIDE_MAX_SCRIM_ALPHA * remaining,
                cornerFraction = 0f,
            ),
        )
    }

    /**
     * AOSP-aligned Predictive Back transforms across both pre-commit drag ([commitProgress] = 0f)
     * and post-commit release ([commitProgress] in 0f..1f).
     *
     * - Pre-commit: foreground and underlay share the exact same scale (1.0 -> 0.90).
     * - Release continuity: at [commitProgress] == 0f, values match drag state at [dragProgress].
     * - Post-commit: foreground flies out fast (gone by [AOSP_CLOSING_EXIT_PHASE]) while underlay
     *   scales smoothly from its shrunk release scale back up to 1.0f full screen.
     */
    fun predictiveBackTransforms(
        dragProgress: Float,
        commitProgress: Float,
        widthPx: Float,
        density: Float,
        fromRightEdge: Boolean,
    ): TransitionTransforms {
        val p = dragProgress.coerceIn(0f, 1f)
        val c = commitProgress.coerceIn(0f, 1f)
        val direction = if (fromRightEdge) -1f else 1f

        val sharedScale = lerp(1f, AOSP_PRE_COMMIT_MIN_SCALE, p)
        val edgeMarginPx = AOSP_EDGE_MARGIN_DP * density
        val maxClosingShiftPx = (widthPx * 0.05f - edgeMarginPx).coerceAtLeast(0f)
        val baseFgTx = direction * maxClosingShiftPx * p

        val enteringPeekPx = AOSP_ENTERING_PEEK_OFFSET_DP * density
        val baseUlTx = -direction * enteringPeekPx * p
        val baseScrim = AOSP_PREDICTIVE_MAX_SCRIM_ALPHA * (1f - 0.35f * p)

        // Post-commit closing page: fast accelerated fly-out and fade within the first half.
        val exitPhase = (c / AOSP_CLOSING_EXIT_PHASE).coerceIn(0f, 1f)
        val acceleratedExit = exitPhase * exitPhase
        val fgTx = baseFgTx + direction * widthPx * AOSP_CLOSING_FLY_OUT_SHIFT_RATIO * acceleratedExit
        val fgScale = lerp(sharedScale, sharedScale * AOSP_CLOSING_FLY_OUT_EXTRA_SCALE, acceleratedExit)
        val fgAlpha = (1f - acceleratedExit).coerceIn(0f, 1f)

        // Post-commit entering page: smoothly expands from shrunk sharedScale back to full screen.
        val ulScale = lerp(sharedScale, 1f, c)
        val ulTx = lerp(baseUlTx, 0f, c)
        val ulScrim = lerp(baseScrim, 0f, c)
        val ulCornerFraction = if (p > 0f) (1f - c).coerceIn(0f, 1f) else 0f

        return TransitionTransforms(
            foreground = LayerTransform(
                translationX = fgTx,
                scale = fgScale,
                alpha = fgAlpha,
                cornerRadiusDp = if (p > 0f || c > 0f) 24f else 0f,
                shadowElevationDp = 0f,
            ),
            underlay = UnderlayTransform(
                translationX = ulTx,
                scale = ulScale,
                scrimAlpha = ulScrim,
                cornerFraction = ulCornerFraction,
            ),
        )
    }

    private fun lerp(start: Float, end: Float, fraction: Float): Float =
        start + (end - start) * fraction
}
