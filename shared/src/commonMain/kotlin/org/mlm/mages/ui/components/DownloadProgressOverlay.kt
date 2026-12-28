package org.mlm.mages.ui.components

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import org.mlm.mages.ui.AttachmentDownloadUi
import kotlin.math.roundToInt

@Composable
fun DownloadProgressOverlay(
    download: AttachmentDownloadUi,
    modifier: Modifier = Modifier,
    compact: Boolean = false,
) {
    val progress = download.progress
    val animatedProgress = animateFloatAsState(
        targetValue = (progress ?: 0f).coerceIn(0f, 1f),
        animationSpec = tween(durationMillis = 180),
        label = "attachmentDownloadProgress",
    )
    val indicatorSize = if (compact) 24.dp else 32.dp
    val strokeWidth = if (compact) 2.5.dp else 3.dp

    Box(
        modifier = modifier.background(Color.Black.copy(alpha = 0.55f)),
        contentAlignment = Alignment.Center,
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            if (progress != null) {
                CircularProgressIndicator(
                    progress = { animatedProgress.value },
                    modifier = Modifier.size(indicatorSize),
                    strokeWidth = strokeWidth,
                    color = Color.White,
                    trackColor = Color.White.copy(alpha = 0.3f),
                )
            } else {
                CircularProgressIndicator(
                    modifier = Modifier.size(indicatorSize),
                    strokeWidth = strokeWidth,
                    color = Color.White,
                    trackColor = Color.White.copy(alpha = 0.3f),
                )
            }
            if (progress != null) {
                Spacer(Modifier.height(2.dp))
                Text(
                    text = "${(progress * 100f).roundToInt()}%",
                    style = MaterialTheme.typography.labelSmall,
                    color = Color.White,
                    maxLines = 1,
                )
            }
        }
    }
}
