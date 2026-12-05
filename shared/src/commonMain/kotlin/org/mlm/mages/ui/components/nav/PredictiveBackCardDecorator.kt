package org.mlm.mages.ui.components.nav

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.navigation3.runtime.NavEntryDecorator
import androidx.navigation3.ui.LocalNavAnimatedContentScope
import org.mlm.mages.ui.animation.predictiveBackPage

@Composable
internal fun <T : Any> rememberPredictiveBackCardDecorator(
    topContentKey: Any?,
    useCardMotion: Boolean,
    fallbackCornerRadius: Dp = 0.dp,
): NavEntryDecorator<T> {
    val cornerRadius = deviceCornerRadius(fallbackCornerRadius)
    val currentTopContentKey by rememberUpdatedState(topContentKey)
    val currentUseCardMotion by rememberUpdatedState(useCardMotion)

    return remember(cornerRadius) {
        val shape = RoundedCornerShape(cornerRadius)
        NavEntryDecorator(onPop = {}) { entry ->
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .predictiveBackPage(
                        transition = LocalNavAnimatedContentScope.current.transition,
                        isTopEntry = entry.contentKey == currentTopContentKey,
                        enabled = currentUseCardMotion,
                    )
                    .clip(shape),
            ) {
                entry.Content()
            }
        }
    }
}
