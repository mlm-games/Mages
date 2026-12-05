package org.mlm.mages.ui.animation

import androidx.compose.animation.AnimatedContentTransitionScope
import androidx.compose.animation.ContentTransform
import androidx.compose.animation.EnterExitState
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.Transition
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.util.lerp
import androidx.navigation3.runtime.NavKey
import androidx.navigation3.scene.Scene
import androidx.navigationevent.NavigationEvent
import androidx.navigationevent.NavigationEventTransitionState.InProgress
import androidx.navigationevent.compose.LocalNavigationEventDispatcherOwner
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sign

private const val SLIDE_DURATION_MS = 350
private const val SLIDE_PARALLAX_DIVISOR = 4
private const val PREDICTIVE_DURATION_MS = 450
private const val CARD_SCALE = 0.85f
private const val DARK_SCRIM_ALPHA = 0.8f
private const val LIGHT_SCRIM_ALPHA = 0.2f

private val EdgeMargin = 8.dp
private val RevealOffset = 96.dp
private val GestureEasing = CubicBezierEasing(0.1f, 0.1f, 0f, 1f)

internal val androidForwardTransition: AnimatedContentTransitionScope<Scene<NavKey>>.() -> ContentTransform =
    {
        slideInHorizontally(tween(SLIDE_DURATION_MS)) { it } +
            fadeIn(tween(SLIDE_DURATION_MS)) togetherWith
            slideOutHorizontally(tween(SLIDE_DURATION_MS)) { -it / SLIDE_PARALLAX_DIVISOR } +
            fadeOut(tween(SLIDE_DURATION_MS))
    }

internal val androidPopTransition: AnimatedContentTransitionScope<Scene<NavKey>>.() -> ContentTransform =
    {
        slideInHorizontally(tween(SLIDE_DURATION_MS)) { -it / SLIDE_PARALLAX_DIVISOR } +
            fadeIn(tween(SLIDE_DURATION_MS)) togetherWith
            slideOutHorizontally(tween(SLIDE_DURATION_MS)) { it } +
            fadeOut(tween(SLIDE_DURATION_MS))
    }

@Composable
internal fun rememberPredictiveBackTransform(): (swipeEdge: Int) -> ContentTransform {
    val edgeMarginPx = with(LocalDensity.current) { EdgeMargin.roundToPx() }

    return remember(edgeMarginPx) {
        { swipeEdge ->
            val shrink = scaleOut(
                targetScale = CARD_SCALE,
                animationSpec = tween(PREDICTIVE_DURATION_MS, easing = GestureEasing),
            )
            val slide = slideOutHorizontally(
                animationSpec = tween(PREDICTIVE_DURATION_MS, easing = GestureEasing),
            ) { width ->
                if (swipeEdge == NavigationEvent.EDGE_RIGHT) {
                    0
                } else {
                    val scaleSlack = width * (1f - CARD_SCALE) / 2f
                    (scaleSlack - edgeMarginPx).roundToInt().coerceAtLeast(0)
                }
            }

            EnterTransition.None togetherWith (shrink + slide)
        }
    }
}

private enum class PredictivePageRole {
    Closing,
    Revealed,
    Other,
}

@Composable
internal fun Modifier.predictiveBackPage(
    transition: Transition<EnterExitState>,
    isTopEntry: Boolean,
    enabled: Boolean,
): Modifier {
    val gestureState = LocalNavigationEventDispatcherOwner.current
        ?.navigationEventDispatcher
        ?.transitionState
    val density = LocalDensity.current
    val edgeMarginPx = with(density) { EdgeMargin.toPx() }
    val revealOffsetPx = with(density) { RevealOffset.toPx() }
    val scrimAlpha = if (isSystemInDarkTheme()) DARK_SCRIM_ALPHA else LIGHT_SCRIM_ALPHA

    val role = remember(transition.targetState, gestureState) {
        when {
            !enabled || gestureState?.value !is InProgress -> PredictivePageRole.Other
            isTopEntry && transition.targetState == EnterExitState.PostExit -> PredictivePageRole.Closing
            !isTopEntry && transition.currentState == EnterExitState.PreEnter -> PredictivePageRole.Revealed
            else -> PredictivePageRole.Other
        }
    }
    val closingProgress by transition.animateFloat(
        transitionSpec = {
            if (role == PredictivePageRole.Closing) {
                tween(PREDICTIVE_DURATION_MS, easing = LinearEasing)
            } else {
                snap()
            }
        },
        label = "PredictiveBackProgress",
    ) { state ->
        if (role == PredictivePageRole.Closing && state == EnterExitState.PostExit) 1f else 0f
    }

    var releaseStart by remember(role) { mutableFloatStateOf(Float.NaN) }
    LaunchedEffect(role, isTopEntry) {
        if (role == PredictivePageRole.Closing && !isTopEntry) {
            releaseStart = closingProgress
        }
    }

    val revealSettle = remember(role) {
        Animatable(if (role == PredictivePageRole.Revealed) 0f else 1f)
    }
    LaunchedEffect(revealSettle, isTopEntry) {
        if (role == PredictivePageRole.Revealed && isTopEntry) {
            revealSettle.animateTo(1f, tween(PREDICTIVE_DURATION_MS, easing = FastOutSlowInEasing))
        }
    }

    val currentIsTopEntry by rememberUpdatedState(isTopEntry)
    var touchDeltaY by remember { mutableFloatStateOf(0f) }
    LaunchedEffect(gestureState) {
        var initialTouchY = Float.NaN
        gestureState?.collect { state ->
            val event = (state as? InProgress)?.latestEvent
            when {
                event == null -> initialTouchY = Float.NaN
                !currentIsTopEntry -> Unit
                initialTouchY.isNaN() -> {
                    initialTouchY = event.touchY
                    touchDeltaY = 0f
                }
                else -> touchDeltaY = event.touchY - initialTouchY
            }
        }
    }

    return this
        .drawWithContent {
            drawContent()
            val scrim = scrimAlpha * (1f - revealSettle.value)
            if (scrim > 0f) drawRect(Color.Black, alpha = scrim)
        }
        .graphicsLayer {
            translationX = -revealOffsetPx * (1f - revealSettle.value)
            if (role == PredictivePageRole.Closing) {
                val progress = closingProgress
                val scale = lerp(1f, CARD_SCALE, GestureEasing.transform(progress))
                val shift = predictiveVerticalOffset(touchDeltaY, scale, size.height, edgeMarginPx)
                translationY = shift / scale
                alpha = predictiveReleaseAlpha(progress, releaseStart)
            }
        }
}

private fun predictiveReleaseAlpha(progress: Float, releaseStart: Float): Float {
    if (releaseStart.isNaN() || progress <= releaseStart) return 1f

    val remainingProgress = ((progress - releaseStart) / (1f - releaseStart)).coerceIn(0f, 1f)
    return 1f - FastOutSlowInEasing.transform(remainingProgress)
}

private fun predictiveVerticalOffset(
    touchDeltaY: Float,
    scale: Float,
    height: Float,
    edgeMarginPx: Float,
): Float {
    val travelLimit = height * (1f - scale) / 2f - edgeMarginPx
    if (travelLimit <= 0f || height <= 0f) return 0f

    val travel = (abs(touchDeltaY) / (height / 2f)).coerceAtMost(1f)
    val deceleratedTravel = 1f - (1f - travel) * (1f - travel)
    return travelLimit * deceleratedTravel * sign(touchDeltaY)
}
