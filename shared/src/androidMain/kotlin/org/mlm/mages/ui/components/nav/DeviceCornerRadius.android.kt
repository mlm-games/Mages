package org.mlm.mages.ui.components.nav

import android.os.Build
import android.view.RoundedCorner
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt

@Composable
internal actual fun deviceCornerRadius(fallback: Dp): Dp {
    val view = LocalView.current
    return remember(view, fallback) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val radiusPx = runCatching {
                view.rootWindowInsets
                    ?.getRoundedCorner(RoundedCorner.POSITION_TOP_LEFT)
                    ?.radius
            }.getOrNull() ?: 0
            if (radiusPx > 0) {
                (radiusPx / view.resources.displayMetrics.density).roundToInt().dp
            } else {
                fallback
            }
        } else {
            fallback
        }
    }
}