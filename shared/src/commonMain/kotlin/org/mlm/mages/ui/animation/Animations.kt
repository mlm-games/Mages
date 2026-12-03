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
import kotlin.math.pow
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

// DefaultCrossActivityBackAnimation: the card rests at 90% under the finger, keeps
// leaning away from the swipe edge from a 75% origin, and the revealed page waits
// at 90% behind the scrim until the gesture commits.
private const val AOSP_CARD_SCALE = 0.90f
private const val AOSP_CARD_EXIT_SCALE = 0.86f
private const val AOSP_BEHIND_SCALE = 0.90f
private const val AOSP_SCRIM_ALPHA = 0.28f
/** How far the leaving screen drifts toward the swipe edge, as a fraction of width. */
private const val AOSP_DRIFT = 0.045f
private const val AOSP_RELEASE_MS = 300
private const val AOSP_RELEASE_FADE_MS = 150
private val AOSP_ORIGIN = TransformOrigin(0.75f, 0.5f)

internal val AOSP_GESTURE_EASING = Easing { t -> 1f - (1f - t).pow(2.2f) }
internal val AOSP_RELEASE_EASING = Easing { t -> 1f - (1f - t).pow(3f) }
internal val AOSP_SCRIM: Color = Color.Black.copy(alpha = AOSP_SCRIM_ALPHA)

private fun aospTween() = tween<Float>(NAV_ANIM_DURATION, easing = AOSP_GESTURE_EASING)
private fun aospColorTween() = tween<Color>(NAV_ANIM_DURATION, easing = AOSP_GESTURE_EASING)
private fun aospOffsetTween() = tween<IntOffset>(NAV_ANIM_DURATION, easing = AOSP_GESTURE_EASING)
private fun releaseTween() = tween<Float>(AOSP_RELEASE_MS, easing = AOSP_RELEASE_EASING)
private fun releaseColorTween() = tween<Color>(AOSP_RELEASE_MS, easing = AOSP_RELEASE_EASING)
private fun releaseOffsetTween() = tween<IntOffset>(AOSP_RELEASE_MS, easing = AOSP_RELEASE_EASING)
private fun releaseFadeTween() = tween<Float>(AOSP_RELEASE_FADE_MS, easing = LinearEasing)

val aospForwardTransition: (AnimatedContentTransitionScope<Scene<NavKey>>.() -> ContentTransform) =
    {
        scaleIn(initialScale = AOSP_CARD_SCALE, animationSpec = releaseTween()) +
                fadeIn(releaseTween()) togetherWith
                scaleOut(targetScale = AOSP_BEHIND_SCALE, animationSpec = releaseTween()) +
                fadeOut(releaseFadeTween())
    }

val aospPopTransition: (AnimatedContentTransitionScope<Scene<NavKey>>.() -> ContentTransform) =
    {
        ContentTransform(
            targetContentEnter = scaleIn(initialScale = AOSP_BEHIND_SCALE, animationSpec = releaseTween()) +
                unveilIn(animationSpec = releaseColorTween(), initialColor = AOSP_SCRIM),
            initialContentExit = scaleOut(targetScale = AOSP_CARD_EXIT_SCALE, transformOrigin = AOSP_ORIGIN, animationSpec = releaseTween()) +
                slideOutHorizontally(animationSpec = releaseOffsetTween()) { (it * AOSP_DRIFT).roundToInt() } +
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
            targetContentEnter = scaleIn(initialScale = AOSP_BEHIND_SCALE, animationSpec = aospTween()) +
                unveilIn(animationSpec = aospColorTween(), initialColor = AOSP_SCRIM),
            initialContentExit = scaleOut(targetScale = AOSP_CARD_SCALE, transformOrigin = AOSP_ORIGIN, animationSpec = aospTween()) +
                slideOutHorizontally(animationSpec = aospOffsetTween()) { (it * AOSP_DRIFT).roundToInt() },
            targetContentZIndex = -1f,
        )
    }
