package com.vdfk.unihook.ui.navigation

import android.view.RoundedCorner
import android.view.View
import androidx.activity.BackEventCompat
import androidx.activity.compose.BackHandler
import androidx.activity.compose.PredictiveBackHandler
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.changedToUpIgnoreConsumed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.LocalViewConfiguration
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.math.abs

sealed interface UniHookRoute {
    val saveKey: String

    data object Home : UniHookRoute {
        override val saveKey: String = "home"
    }

    data class Detail(val appName: String) : UniHookRoute {
        override val saveKey: String get() = "detail:$appName"
    }

    data object Appearance : UniHookRoute {
        override val saveKey: String = "appearance"
    }
}

internal enum class NavTransitionType {
    NONE,
    PUSH,
    POP,
}

@Stable
class UniHookNavigator(initial: List<UniHookRoute>) {
    private val stack = mutableStateListOf<UniHookRoute>().apply {
        addAll(initial.ifEmpty { listOf(UniHookRoute.Home) })
    }

    internal var lastTransition by mutableStateOf(NavTransitionType.NONE)
        private set

    internal var transitionId by mutableIntStateOf(0)
        private set

    internal var popRequestId by mutableIntStateOf(0)
        private set

    val current: UniHookRoute get() = stack.last()
    val previous: UniHookRoute? get() = stack.getOrNull(stack.lastIndex - 1)
    val canPop: Boolean get() = stack.size > 1
    val snapshot: List<UniHookRoute> get() = stack.toList()

    fun push(route: UniHookRoute) {
        if (current == route) return
        lastTransition = NavTransitionType.PUSH
        transitionId += 1
        stack.add(route)
    }

    /** Triggers a smooth animated pop inside [UniHookNavHost]. */
    fun requestPop() {
        if (!canPop) return
        popRequestId += 1
    }

    /** Removes the top destination immediately without waiting for an animation. */
    fun pop(): Boolean {
        if (stack.size <= 1) return false
        lastTransition = NavTransitionType.POP
        transitionId += 1
        stack.removeAt(stack.lastIndex)
        return true
    }

    companion object {
        val Saver = listSaver<UniHookNavigator, String>(
            save = { nav -> nav.snapshot.map(UniHookRoute::saveKey) },
            restore = { saved ->
                val routes = saved.mapNotNull { token ->
                    when {
                        token == "home" -> UniHookRoute.Home
                        token == "appearance" -> UniHookRoute.Appearance
                        token.startsWith("detail:") -> UniHookRoute.Detail(token.removePrefix("detail:"))
                        else -> null
                    }
                }
                UniHookNavigator(routes)
            },
        )
    }
}

@Composable
fun rememberUniHookNavigator(): UniHookNavigator =
    rememberSaveable(saver = UniHookNavigator.Saver) {
        UniHookNavigator(listOf(UniHookRoute.Home))
    }

private enum class ActiveTransitionMode {
    IDLE,
    SLIDE,
    SWIPE_BACK,
    PREDICTIVE_BACK,
}

private data class DisplayCornerRadii(
    val topLeftPx: Float = 0f,
    val topRightPx: Float = 0f,
    val bottomRightPx: Float = 0f,
    val bottomLeftPx: Float = 0f,
) {
    val hasRoundedCorners: Boolean
        get() = topLeftPx > 0.5f || topRightPx > 0.5f || bottomRightPx > 0.5f || bottomLeftPx > 0.5f
}

private fun readDisplayCornerRadii(view: View): DisplayCornerRadii {
    val insets = view.rootWindowInsets ?: return DisplayCornerRadii()
    return DisplayCornerRadii(
        topLeftPx = insets.getRoundedCorner(RoundedCorner.POSITION_TOP_LEFT)?.radius?.toFloat() ?: 0f,
        topRightPx = insets.getRoundedCorner(RoundedCorner.POSITION_TOP_RIGHT)?.radius?.toFloat() ?: 0f,
        bottomRightPx = insets.getRoundedCorner(RoundedCorner.POSITION_BOTTOM_RIGHT)?.radius?.toFloat() ?: 0f,
        bottomLeftPx = insets.getRoundedCorner(RoundedCorner.POSITION_BOTTOM_LEFT)?.radius?.toFloat() ?: 0f,
    )
}

private fun VelocityTracker.recordMoveSamples(change: PointerInputChange) {
    change.historical.forEach { sample ->
        addPosition(sample.uptimeMillis, sample.position)
    }
    addPosition(change.uptimeMillis, change.position)
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun UniHookNavHost(
    navigator: UniHookNavigator,
    predictiveBackEnabled: Boolean,
    swipeBackEnabled: Boolean,
    modifier: Modifier = Modifier,
    content: @Composable (UniHookRoute) -> Unit,
) {
    val scope = rememberCoroutineScope()
    val density = LocalDensity.current
    val view = LocalView.current
    val viewConfig = LocalViewConfiguration.current
    val saveableStateHolder = rememberSaveableStateHolder()
    val spatialSpec = MaterialTheme.motionScheme.defaultSpatialSpec<Float>()

    val slideProgress = remember { Animatable(0f) }
    val predictiveDragProgress = remember { Animatable(0f) }
    val predictiveCommitProgress = remember { Animatable(0f) }

    var activeMode by remember { mutableStateOf(ActiveTransitionMode.IDLE) }
    var swipeEdge by remember { mutableIntStateOf(BackEventCompat.EDGE_LEFT) }
    var isCommitting by remember { mutableStateOf(false) }
    var containerWidthPx by remember { mutableIntStateOf(0) }
    var displayCorners by remember(view) { mutableStateOf(readDisplayCornerRadii(view)) }
    var consumedTransitionId by remember { mutableIntStateOf(navigator.transitionId) }
    var settleJob by remember { mutableStateOf<Job?>(null) }

    val screenCornerShape = remember(displayCorners) {
        RoundedCornerShape(
            topStart = displayCorners.topLeftPx,
            topEnd = displayCorners.topRightPx,
            bottomEnd = displayCorners.bottomRightPx,
            bottomStart = displayCorners.bottomLeftPx,
        )
    }
    val fallbackCardShape = remember { RoundedCornerShape(24.dp) }

    val settleSpring = remember {
        spring<Float>(
            dampingRatio = Spring.DampingRatioNoBouncy,
            stiffness = Spring.StiffnessMediumLow,
        )
    }
    val swipeSettleSpring = remember {
        spring<Float>(
            dampingRatio = Spring.DampingRatioNoBouncy,
            stiffness = 320f,
            visibilityThreshold = 0.001f,
        )
    }
    val densityValue = density.density
    val commitVelocityPx = with(density) { 600.dp.toPx() }
    val cancelVelocityPx = with(density) { -220.dp.toPx() }

    fun finishPop(expectedTop: UniHookRoute) {
        if (navigator.current == expectedTop && navigator.pop()) {
            saveableStateHolder.removeState(expectedTop.saveKey)
        }
    }

    // Handle programmatic push transitions smoothly without a 1-frame flash.
    LaunchedEffect(navigator.transitionId) {
        if (navigator.lastTransition == NavTransitionType.PUSH && consumedTransitionId != navigator.transitionId) {
            settleJob?.cancel()
            isCommitting = false
            predictiveDragProgress.snapTo(0f)
            predictiveCommitProgress.snapTo(0f)
            slideProgress.snapTo(1f)
            activeMode = ActiveTransitionMode.SLIDE
            consumedTransitionId = navigator.transitionId
            try {
                slideProgress.animateTo(0f, spatialSpec)
            } finally {
                if (activeMode == ActiveTransitionMode.SLIDE && !isCommitting) {
                    activeMode = ActiveTransitionMode.IDLE
                }
            }
        } else {
            consumedTransitionId = navigator.transitionId
        }
    }

    // Handle programmatic pop requests (TopAppBar Back arrow & non-predictive system back).
    LaunchedEffect(navigator.popRequestId) {
        if (navigator.popRequestId == 0 || !navigator.canPop || isCommitting) return@LaunchedEffect
        val startRoute = navigator.current
        settleJob?.cancel()
        isCommitting = true
        activeMode = ActiveTransitionMode.SLIDE
        try {
            slideProgress.animateTo(1f, spatialSpec)
            finishPop(startRoute)
        } finally {
            slideProgress.snapTo(0f)
            if (activeMode == ActiveTransitionMode.SLIDE) {
                activeMode = ActiveTransitionMode.IDLE
            }
            isCommitting = false
        }
    }

    // Clean up predictive state if the user toggles predictive back off on AppearanceScreen.
    LaunchedEffect(predictiveBackEnabled) {
        if (!predictiveBackEnabled && !isCommitting && activeMode == ActiveTransitionMode.PREDICTIVE_BACK) {
            predictiveDragProgress.snapTo(0f)
            predictiveCommitProgress.snapTo(0f)
            activeMode = ActiveTransitionMode.IDLE
        }
    }

    // Clean up swipe-back state if the user toggles swipe back off on AppearanceScreen.
    LaunchedEffect(swipeBackEnabled) {
        if (!swipeBackEnabled && !isCommitting && activeMode == ActiveTransitionMode.SWIPE_BACK) {
            slideProgress.snapTo(0f)
            activeMode = ActiveTransitionMode.IDLE
        }
    }

    if (predictiveBackEnabled) {
        PredictiveBackHandler(enabled = navigator.canPop) { progress ->
            val startRoute = navigator.current
            if (isCommitting) return@PredictiveBackHandler
            settleJob?.cancel()
            var committed = false
            try {
                progress.collect { event ->
                    if (isCommitting) return@collect
                    if (activeMode == ActiveTransitionMode.SWIPE_BACK) {
                        slideProgress.snapTo(0f)
                    }
                    activeMode = ActiveTransitionMode.PREDICTIVE_BACK
                    swipeEdge = event.swipeEdge
                    predictiveCommitProgress.snapTo(0f)
                    predictiveDragProgress.snapTo(event.progress.coerceIn(0f, 1f))
                }
                committed = true
                if (!isCommitting && navigator.current == startRoute) {
                    isCommitting = true
                    settleJob = scope.launch {
                        try {
                            predictiveCommitProgress.snapTo(0f)
                            predictiveCommitProgress.animateTo(
                                targetValue = 1f,
                                animationSpec = tween(
                                    durationMillis = NavigationGestureMath.AOSP_POST_COMMIT_DURATION_MS,
                                    easing = FastOutSlowInEasing,
                                ),
                            )
                            finishPop(startRoute)
                        } finally {
                            predictiveDragProgress.snapTo(0f)
                            predictiveCommitProgress.snapTo(0f)
                            activeMode = ActiveTransitionMode.IDLE
                            isCommitting = false
                        }
                    }
                }
            } catch (cancelled: CancellationException) {
                if (!committed && !isCommitting && activeMode == ActiveTransitionMode.PREDICTIVE_BACK) {
                    settleJob = scope.launch {
                        try {
                            predictiveDragProgress.animateTo(0f, settleSpring)
                        } finally {
                            if (!isCommitting && activeMode == ActiveTransitionMode.PREDICTIVE_BACK) {
                                activeMode = ActiveTransitionMode.IDLE
                            }
                        }
                    }
                }
                throw cancelled
            }
        }
    } else {
        BackHandler(enabled = navigator.canPop) {
            navigator.requestPop()
        }
    }

    val awaitingPushStart =
        navigator.lastTransition == NavTransitionType.PUSH && consumedTransitionId != navigator.transitionId
    val visibleRoutes = remember(navigator.snapshot) { navigator.snapshot.takeLast(2) }
    val currentRoute = navigator.current
    val previousRoute = navigator.previous

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.surface)
            .onSizeChanged {
                containerWidthPx = it.width
                val updatedCorners = readDisplayCornerRadii(view)
                if (updatedCorners != displayCorners) {
                    displayCorners = updatedCorners
                }
            },
    ) {
        visibleRoutes.forEach { route ->
            val isTop = route == currentRoute
            val isUnderlay = route == previousRoute

            if (isTop && previousRoute != null) {
                // Unified full-screen scrim between underlay and foreground so the shrunk previous page
                // and the surrounding theme surface blend seamlessly with identical dimming.
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .drawBehind {
                            val active = awaitingPushStart || activeMode != ActiveTransitionMode.IDLE
                            if (!active) return@drawBehind
                            val w = size.width
                            val scrimAlpha = when {
                                awaitingPushStart -> NavigationGestureMath.slideTransforms(1f, w).underlay.scrimAlpha
                                activeMode == ActiveTransitionMode.PREDICTIVE_BACK ->
                                    NavigationGestureMath.predictiveBackTransforms(
                                        dragProgress = predictiveDragProgress.value,
                                        commitProgress = predictiveCommitProgress.value,
                                        widthPx = w,
                                        density = densityValue,
                                        fromRightEdge = swipeEdge == BackEventCompat.EDGE_RIGHT,
                                    ).underlay.scrimAlpha

                                else -> NavigationGestureMath.slideTransforms(
                                    dismissProgress = slideProgress.value,
                                    widthPx = w,
                                ).underlay.scrimAlpha
                            }
                            if (scrimAlpha > 0.001f) {
                                drawRect(Color.Black.copy(alpha = scrimAlpha))
                            }
                        },
                )
            }

            key(route) {
                val baseModifier = if (isTop) {
                    val topTouchBlocker = if (navigator.canPop) {
                        Modifier.clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                            onClick = {},
                        )
                    } else {
                        Modifier
                    }

                    val swipeBackModifier = if (navigator.canPop && swipeBackEnabled) {
                        Modifier.pointerInput(route, navigator.canPop, swipeBackEnabled) {
                            val touchSlop = viewConfig.touchSlop
                            awaitEachGesture {
                                val down = awaitFirstDown(
                                    requireUnconsumed = false,
                                    pass = PointerEventPass.Main,
                                )
                                if (isCommitting || activeMode == ActiveTransitionMode.PREDICTIVE_BACK) {
                                    return@awaitEachGesture
                                }
                                val widthPx = containerWidthPx.toFloat()
                                if (widthPx <= 0f) return@awaitEachGesture

                                val velocityTracker = VelocityTracker()
                                velocityTracker.addPosition(down.uptimeMillis, down.position)
                                val downX = down.position.x
                                val downTimeMs = down.uptimeMillis
                                var lastMoveX = downX
                                var lastMoveTimeMs = downTimeMs
                                var releaseTimeMs = downTimeMs
                                var totalDx = 0f
                                var totalDy = 0f
                                var dragOffsetPx = 0f
                                var locked = false
                                var releasedNormally = false

                                while (true) {
                                    // Before lock: Main pass lets child controls (e.g. Switch) claim first.
                                    // After lock: Initial pass consumes before LazyColumn/clickable can react.
                                    val pass = if (locked) PointerEventPass.Initial else PointerEventPass.Main
                                    val event = awaitPointerEvent(pass)
                                    val change = event.changes.firstOrNull { it.id == down.id }
                                        ?: break

                                    if (change.changedToUpIgnoreConsumed()) {
                                        releaseTimeMs = change.uptimeMillis
                                        val upDx = change.position.x - downX
                                        val upDy = change.position.y - down.position.y
                                        if (locked) {
                                            change.consume()
                                            if (change.position.x != lastMoveX) {
                                                velocityTracker.recordMoveSamples(change)
                                                lastMoveX = change.position.x
                                                lastMoveTimeMs = change.uptimeMillis
                                            }
                                            releasedNormally = true
                                        } else if (
                                            !change.isConsumed &&
                                            upDx > touchSlop * 1.4f &&
                                            upDx > abs(upDy) * 1.35f &&
                                            !isCommitting &&
                                            activeMode != ActiveTransitionMode.PREDICTIVE_BACK
                                        ) {
                                            // Support ultra-fast single-frame flicks that cross slop right before UP.
                                            val elapsedMs = (change.uptimeMillis - downTimeMs).coerceAtLeast(1L)
                                            val avgVelocity = NavigationGestureMath.resolveSwipeVelocityPxPerSec(
                                                trackerVelocityPxPerSec = 0f,
                                                totalDxPx = upDx,
                                                elapsedMs = elapsedMs,
                                            )
                                            if (avgVelocity >= commitVelocityPx) {
                                                change.consume()
                                                settleJob?.cancel()
                                                locked = true
                                                releasedNormally = true
                                                activeMode = ActiveTransitionMode.SWIPE_BACK
                                                dragOffsetPx = upDx.coerceIn(0f, widthPx)
                                                lastMoveX = change.position.x
                                                lastMoveTimeMs = change.uptimeMillis
                                                val fraction = (dragOffsetPx / widthPx).coerceIn(0f, 1f)
                                                scope.launch(start = CoroutineStart.UNDISPATCHED) {
                                                    slideProgress.snapTo(fraction)
                                                }
                                            }
                                        }
                                        break
                                    }

                                    val delta = change.positionChange()
                                    if (!locked) {
                                        if (change.isConsumed) break
                                        velocityTracker.recordMoveSamples(change)
                                        lastMoveX = change.position.x
                                        lastMoveTimeMs = change.uptimeMillis
                                        totalDx += delta.x
                                        totalDy += delta.y
                                        if (abs(totalDy) > touchSlop && abs(totalDy) >= abs(totalDx)) {
                                            break
                                        }
                                        if (totalDx < -touchSlop) {
                                            break
                                        }
                                        if (totalDx > touchSlop && totalDx > abs(totalDy) * 1.25f) {
                                            if (isCommitting || activeMode == ActiveTransitionMode.PREDICTIVE_BACK) {
                                                break
                                            }
                                            settleJob?.cancel()
                                            locked = true
                                            activeMode = ActiveTransitionMode.SWIPE_BACK
                                            dragOffsetPx = (change.position.x - downX - touchSlop * 0.5f)
                                                .coerceIn(0f, widthPx)
                                            change.consume()
                                            val fraction = (dragOffsetPx / widthPx).coerceIn(0f, 1f)
                                            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                                                slideProgress.snapTo(fraction)
                                            }
                                        }
                                    } else {
                                        if (activeMode != ActiveTransitionMode.SWIPE_BACK) {
                                            break
                                        }
                                        change.consume()
                                        if (delta != Offset.Zero) {
                                            velocityTracker.recordMoveSamples(change)
                                            lastMoveX = change.position.x
                                            lastMoveTimeMs = change.uptimeMillis
                                            dragOffsetPx = (change.position.x - downX - touchSlop * 0.5f)
                                                .coerceIn(0f, widthPx)
                                            val fraction = (dragOffsetPx / widthPx).coerceIn(0f, 1f)
                                            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                                                slideProgress.snapTo(fraction)
                                            }
                                        }
                                    }
                                }

                                if (locked && activeMode == ActiveTransitionMode.SWIPE_BACK) {
                                    val startRoute = route
                                    val currentFraction = (dragOffsetPx / widthPx).coerceIn(0f, 1f)
                                    val velocityX = if (releasedNormally) {
                                        NavigationGestureMath.resolveSwipeVelocityPxPerSec(
                                            trackerVelocityPxPerSec = velocityTracker.calculateVelocity().x,
                                            totalDxPx = lastMoveX - downX,
                                            elapsedMs = (releaseTimeMs - downTimeMs).coerceAtLeast(1L),
                                            idleBeforeReleaseMs = (releaseTimeMs - lastMoveTimeMs).coerceAtLeast(0L),
                                        )
                                    } else {
                                        0f
                                    }
                                    val shouldCommit = releasedNormally &&
                                        NavigationGestureMath.shouldCommitSwipeBack(
                                            progress = currentFraction,
                                            velocityPxPerSec = velocityX,
                                            commitVelocityPxPerSec = commitVelocityPx,
                                            cancelVelocityPxPerSec = cancelVelocityPx,
                                        )

                                    if (shouldCommit) {
                                        isCommitting = true
                                        settleJob = scope.launch {
                                            try {
                                                slideProgress.animateTo(
                                                    targetValue = 1f,
                                                    initialVelocity = (velocityX / widthPx).coerceIn(0f, 3.2f),
                                                    animationSpec = swipeSettleSpring,
                                                )
                                                finishPop(startRoute)
                                            } finally {
                                                slideProgress.snapTo(0f)
                                                activeMode = ActiveTransitionMode.IDLE
                                                isCommitting = false
                                            }
                                        }
                                    } else {
                                        settleJob = scope.launch {
                                            try {
                                                slideProgress.animateTo(
                                                    targetValue = 0f,
                                                    initialVelocity = (velocityX / widthPx).coerceIn(-3.2f, 0f),
                                                    animationSpec = swipeSettleSpring,
                                                )
                                            } finally {
                                                if (!isCommitting && activeMode == ActiveTransitionMode.SWIPE_BACK) {
                                                    activeMode = ActiveTransitionMode.IDLE
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    } else {
                        Modifier
                    }

                    // swipeBackModifier MUST come BEFORE graphicsLayer so pointer positions stay in
                    // stationary screen coordinates instead of shifting with translationX.
                    Modifier
                        .fillMaxSize()
                        .then(swipeBackModifier)
                        .graphicsLayer {
                            val w = size.width
                            val fg = when {
                                awaitingPushStart -> NavigationGestureMath.slideTransforms(1f, w).foreground
                                activeMode == ActiveTransitionMode.PREDICTIVE_BACK ->
                                    NavigationGestureMath.predictiveBackTransforms(
                                        dragProgress = predictiveDragProgress.value,
                                        commitProgress = predictiveCommitProgress.value,
                                        widthPx = w,
                                        density = densityValue,
                                        fromRightEdge = swipeEdge == BackEventCompat.EDGE_RIGHT,
                                    ).foreground

                                activeMode == ActiveTransitionMode.SLIDE ||
                                    activeMode == ActiveTransitionMode.SWIPE_BACK ->
                                    NavigationGestureMath.slideTransforms(
                                        dismissProgress = slideProgress.value,
                                        widthPx = w,
                                    ).foreground

                                else -> LayerTransform()
                            }
                            translationX = fg.translationX
                            scaleX = fg.scale
                            scaleY = fg.scale
                            alpha = fg.alpha
                            shadowElevation = fg.shadowElevationDp.dp.toPx()
                            val useDisplayCornersForSlide = displayCorners.hasRoundedCorners && (
                                awaitingPushStart ||
                                    ((activeMode == ActiveTransitionMode.SLIDE ||
                                        activeMode == ActiveTransitionMode.SWIPE_BACK) &&
                                        slideProgress.value > 0f && slideProgress.value < 1f)
                                )
                            val useCardCornersForPredictive =
                                activeMode == ActiveTransitionMode.PREDICTIVE_BACK && fg.cornerRadiusDp > 0.5f
                            when {
                                useDisplayCornersForSlide -> {
                                    shape = screenCornerShape
                                    clip = true
                                }

                                useCardCornersForPredictive -> {
                                    shape = if (displayCorners.hasRoundedCorners) screenCornerShape else fallbackCardShape
                                    clip = true
                                }

                                else -> {
                                    clip = false
                                }
                            }
                        }
                        .then(topTouchBlocker)
                } else {
                    // Underlay stays mounted with zero GPU overdraw while resting, avoiding first-frame jank.
                    // No clipping here so its theme surface melts seamlessly into the container backdrop.
                    Modifier
                        .fillMaxSize()
                        .graphicsLayer {
                            val active = isUnderlay && (awaitingPushStart || activeMode != ActiveTransitionMode.IDLE)
                            if (!active) {
                                alpha = 0f
                                translationX = 0f
                                scaleX = 1f
                                scaleY = 1f
                                return@graphicsLayer
                            }
                            val w = size.width
                            val ul = when {
                                awaitingPushStart -> NavigationGestureMath.slideTransforms(1f, w).underlay
                                activeMode == ActiveTransitionMode.PREDICTIVE_BACK ->
                                    NavigationGestureMath.predictiveBackTransforms(
                                        dragProgress = predictiveDragProgress.value,
                                        commitProgress = predictiveCommitProgress.value,
                                        widthPx = w,
                                        density = densityValue,
                                        fromRightEdge = swipeEdge == BackEventCompat.EDGE_RIGHT,
                                    ).underlay

                                else -> NavigationGestureMath.slideTransforms(
                                    dismissProgress = slideProgress.value,
                                    widthPx = w,
                                ).underlay
                            }
                            alpha = 1f
                            translationX = ul.translationX
                            scaleX = ul.scale
                            scaleY = ul.scale
                        }
                }

                Box(modifier = baseModifier) {
                    saveableStateHolder.SaveableStateProvider(route.saveKey) {
                        content(route)
                    }
                }
            }
        }
    }
}
