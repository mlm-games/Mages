package org.mlm.mages.ui.components.nav

import androidx.compose.animation.EnterExitState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.navigation3.runtime.NavEntryDecorator
import androidx.navigation3.ui.LocalNavAnimatedContentScope

@Composable
internal fun <T : Any> rememberEnteringBackNavEntryDecorator(
    canPop: Boolean,
    topContentKey: Any?,
    onBack: () -> Unit,
): NavEntryDecorator<T> {
    val currentCanPop by rememberUpdatedState(canPop)
    val currentTopContentKey by rememberUpdatedState(topContentKey)
    val currentOnBack by rememberUpdatedState(onBack)

    return remember {
        NavEntryDecorator(onPop = {}) { entry ->
            val transition = LocalNavAnimatedContentScope.current.transition
            NonPredictiveBackHandler(
                enabled = currentCanPop &&
                    entry.contentKey == currentTopContentKey &&
                    transition.currentState == EnterExitState.PreEnter &&
                    transition.targetState == EnterExitState.Visible,
                onBack = currentOnBack,
            )
            entry.Content()
        }
    }
}

@Composable
internal expect fun NonPredictiveBackHandler(
    enabled: Boolean,
    onBack: () -> Unit,
)
