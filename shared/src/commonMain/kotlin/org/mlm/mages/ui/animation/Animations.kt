package org.mlm.mages.ui.animation

import androidx.compose.animation.*
import androidx.compose.animation.core.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.unit.IntOffset
import kotlin.math.roundToInt
import androidx.navigation3.runtime.NavKey
import androidx.navigation3.scene.Scene
import org.mlm.mages.nav.NAV_ANIM_DURATION
import org.mlm.mages.ui.theme.Durations

object AnimationSpecs {
    val fadeIn = fadeIn(tween(Durations.medium))
    val fadeOut = fadeOut(tween(Durations.medium))

    fun contentTransform(): ContentTransform =
        fadeIn(tween(Durations.medium)) togetherWith
                fadeOut(tween(Durations.medium))
}

val LocalReduceMotion = staticCompositionLocalOf { false }

fun Modifier.shimmer(): Modifier = composed {
    if (LocalReduceMotion.current) {
        this.alpha(0.5f)
    } else {
        val transition = rememberInfiniteTransition(label = "shimmer")
        val alpha by transition.animateFloat(
            initialValue = 0.3f,
            targetValue = 0.7f,
            animationSpec = infiniteRepeatable(
                animation = tween(1000),
                repeatMode = RepeatMode.Reverse
            ),
            label = "shimmerAlpha"
        )
        this.alpha(alpha)
    }
}

@Composable
fun rememberPulseAlpha(index: Int): Float {
    if (LocalReduceMotion.current) return 1f
    val transition = rememberInfiniteTransition(label = "pulse")
    val alpha by transition.animateFloat(
        initialValue = 0.3f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(600, easing = LinearEasing),
            repeatMode = RepeatMode.Reverse,
            initialStartOffset = StartOffset(index * 100)
        ),
        label = "pulseAlpha$index"
    )
    return alpha
}

val forwardTransition: (AnimatedContentTransitionScope<Scene<NavKey>>.() -> ContentTransform) =
    {
        slideInHorizontally(initialOffsetX = { it }, animationSpec = tween(NAV_ANIM_DURATION)) +
                fadeIn(tween(NAV_ANIM_DURATION)) togetherWith
                slideOutHorizontally(targetOffsetX = { -it / 3 }, animationSpec = tween(NAV_ANIM_DURATION)) +
                fadeOut(tween(NAV_ANIM_DURATION))
    }
val popTransition: (AnimatedContentTransitionScope<Scene<NavKey>>.() -> ContentTransform) =
    {
        slideInHorizontally(initialOffsetX = { -it }, animationSpec = tween(NAV_ANIM_DURATION)) +
                fadeIn(tween(NAV_ANIM_DURATION)) togetherWith
                slideOutHorizontally(targetOffsetX = { it }, animationSpec = tween(NAV_ANIM_DURATION)) +
                fadeOut(tween(NAV_ANIM_DURATION))
    }

val fadeTransition: (AnimatedContentTransitionScope<Scene<NavKey>>.() -> ContentTransform) =
    {
        fadeIn(tween(Durations.short)) togetherWith fadeOut(tween(Durations.short))
    }

val instantTransition: (AnimatedContentTransitionScope<Scene<NavKey>>.() -> ContentTransform) =
    {
        ContentTransform(EnterTransition.None, ExitTransition.None)
    }

// Values read from the framework's DefaultCrossActivityBackAnimation
// (WindowManager Shell), not from the design docs: the closing card reaches
// MAX_SCALE under the finger, the entering page waits at INITIAL_ENTERING_SCALE
// behind the scrim, and once the gesture commits the entering page slides in from
// the 96dp offset while the card flings to a rect offset by its own left plus that
// offset and is gone within a fifth of the release.
private const val AOSP_CARD_SCALE = 0.85f
private const val AOSP_BEHIND_SCALE = 0.95f
private const val AOSP_RELEASE_MS = 450
private const val AOSP_RELEASE_FADE_MS = 90
private const val AOSP_DRIFT = 0.045f
private const val AOSP_RELEASE_FLING = 0.42f
private val AOSP_ORIGIN = TransformOrigin(0.75f, 0.5f)
internal val AOSP_SCRIM: Color = Color.Black.copy(alpha = 0.28f)

/** `Interpolators.EMPHASIZED` from the shell: fast out, extra slow in. */
private fun cubicComponent(p0: Float, p1: Float, p2: Float, p3: Float, t: Float): Float {
    val u = 1f - t
    return u * u * u * p0 + 3f * u * u * t * p1 + 3f * u * t * t * p2 + t * t * t * p3
}

private fun emphasizedInterpolate(x: Float): Float {
    if (x <= 0f) return 0f
    if (x >= 1f) return 1f
    // The interpolator is a two-segment cubic path; find the segment's parameter
    // whose x reaches the requested time, then read that parameter's y.
    val first = x <= 0.166666f
    var lo = 0f
    var hi = 1f
    var t = 0.5f
    var iteration = 0
    while (iteration < 30) {
        val cx = if (first) {
            cubicComponent(0f, 0.05f, 0.133333f, 0.166666f, t)
        } else {
            cubicComponent(0.166666f, 0.208333f, 0.25f, 1f, t)
        }
        if (kotlin.math.abs(cx - x) < 1e-4f) break
        if (cx < x) lo = t else hi = t
        t = (lo + hi) / 2f
        iteration += 1
    }
    return if (first) cubicComponent(0f, 0f, 0.06f, 0.4f, t)
    else cubicComponent(0.166666f, 0.82f, 1f, 1f, t)
}

internal val AOSP_RELEASE_EASING = Easing { x -> emphasizedInterpolate(x) }

private fun gestureTween() = tween<Float>(NAV_ANIM_DURATION, easing = LinearEasing)
private fun gestureColorTween() = tween<Color>(NAV_ANIM_DURATION, easing = LinearEasing)
private fun gestureOffsetTween() = tween<IntOffset>(NAV_ANIM_DURATION, easing = LinearEasing)
private fun releaseTween() = tween<Float>(AOSP_RELEASE_MS, easing = AOSP_RELEASE_EASING)
private fun releaseColorTween() = tween<Color>(AOSP_RELEASE_MS, easing = AOSP_RELEASE_EASING)
private fun releaseOffsetTween() = tween<IntOffset>(AOSP_RELEASE_MS, easing = AOSP_RELEASE_EASING)
private fun releaseFadeTween() = tween<Float>(AOSP_RELEASE_FADE_MS, easing = LinearEasing)

val aospForwardTransition: (AnimatedContentTransitionScope<Scene<NavKey>>.() -> ContentTransform) =
    {
        scaleIn(initialScale = AOSP_BEHIND_SCALE, animationSpec = releaseTween()) +
                fadeIn(releaseTween()) togetherWith
                scaleOut(targetScale = 1f, animationSpec = releaseTween()) +
                fadeOut(releaseFadeTween())
    }

val aospPopTransition: (AnimatedContentTransitionScope<Scene<NavKey>>.() -> ContentTransform) =
    {
        ContentTransform(
            targetContentEnter = slideInHorizontally(animationSpec = releaseOffsetTween()) { -it } +
                scaleIn(initialScale = AOSP_BEHIND_SCALE, animationSpec = releaseTween()) +
                unveilIn(animationSpec = releaseColorTween(), initialColor = AOSP_SCRIM),
            initialContentExit = slideOutHorizontally(animationSpec = releaseOffsetTween()) { (it * AOSP_RELEASE_FLING).roundToInt() } +
                scaleOut(targetScale = 1f, transformOrigin = AOSP_ORIGIN, animationSpec = releaseTween()) +
                fadeOut(releaseFadeTween()),
            targetContentZIndex = -1f,
        )
    }

// Navigation3 seeks this transform with the live back-gesture progress, so the page
// shrinks and dims under the finger instead of animating after the release. The
// scrim rides on the entering scene and the card is kept on top by the negative
// z-index, so the veil darkens the page being revealed rather than the card.
val aospPopPredictiveTransition:
    (AnimatedContentTransitionScope<Scene<NavKey>>.() -> ContentTransform) = {
        ContentTransform(
            targetContentEnter = scaleIn(initialScale = AOSP_BEHIND_SCALE, animationSpec = gestureTween()) +
                unveilIn(animationSpec = gestureColorTween(), initialColor = AOSP_SCRIM),
            initialContentExit = scaleOut(targetScale = AOSP_CARD_SCALE, transformOrigin = AOSP_ORIGIN, animationSpec = gestureTween()) +
                slideOutHorizontally(animationSpec = gestureOffsetTween()) { (it * AOSP_DRIFT).roundToInt() },
            targetContentZIndex = -1f,
        )
    }