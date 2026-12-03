package org.mlm.mages.ui.components.nav

import androidx.compose.animation.EnterExitState
import androidx.compose.animation.core.animateDp
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.navigation3.runtime.NavEntryDecorator
import androidx.navigation3.ui.LocalNavAnimatedContentScope
import org.mlm.mages.nav.NAV_ANIM_DURATION
import org.mlm.mages.ui.animation.AOSP_RELEASE_EASING

private const val CARD_ELEVATION_DP = 12

/**
 * Rounds the screen that is leaving into the card the platform's predictive back
 * animation flies out. An entry is leaving once the transition's target scene no
 * longer carries it, which keeps the corners rounded through the post-commit exit
 * instead of snapping square the moment the gesture ends.
 */
@Composable
fun <T : Any> rememberPredictiveBackCardDecorator(
    fallbackCornerRadius: Dp = 32.dp,
): NavEntryDecorator<T> {
    val deviceCorner = deviceCornerRadius(fallbackCornerRadius)
    val elevation = CARD_ELEVATION_DP.dp

    return remember(deviceCorner, elevation) {
        NavEntryDecorator(onPop = {}) { entry ->
            val transition = LocalNavAnimatedContentScope.current.transition

            // PostExit is the scene being kept on screen while it flies out, which is
            // the card. It stays rounded through the post-commit exit instead of
            // snapping square the moment the gesture ends.
            val radius by transition.animateDp(
                transitionSpec = { tween(NAV_ANIM_DURATION, easing = AOSP_RELEASE_EASING) },
                label = "backCardRadius",
            ) { state -> if (state == EnterExitState.PostExit) deviceCorner else 0.dp }

            val shadow by transition.animateDp(
                transitionSpec = { tween(NAV_ANIM_DURATION, easing = AOSP_RELEASE_EASING) },
                label = "backCardElevation",
            ) { state -> if (state == EnterExitState.PostExit) elevation else 0.dp }

            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .graphicsLayer {
                        if (radius > 0.dp) {
                            clip = true
                            shape = RoundedCornerShape(radius)
                            shadowElevation = shadow.toPx()
                        }
                    }
            ) {
                entry.Content()
            }
        }
    }
}