package org.mlm.mages.ui.components.nav

import android.os.Build
import android.view.RoundedCorner
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.unit.Dp
import androidx.core.view.doOnPreDraw

@Composable
internal actual fun deviceCornerRadius(fallback: Dp): Dp {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return fallback

    val view = LocalView.current
    val containerSize = LocalWindowInfo.current.containerSize
    val density = LocalDensity.current
    var insets by remember(view, containerSize) { mutableStateOf(view.rootWindowInsets) }

    DisposableEffect(view, containerSize) {
        val listener = view.doOnPreDraw { insets = view.rootWindowInsets }
        onDispose { listener.removeListener() }
    }

    val radiusPx = insets?.getRoundedCorner(RoundedCorner.POSITION_TOP_LEFT)?.radius ?: 0
    return if (radiusPx > 0) with(density) { radiusPx.toDp() } else fallback
}
