package org.mlm.mages.ui.components.core

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import coil3.compose.AsyncImage
import coil3.compose.LocalPlatformContext
import coil3.request.ImageRequest
import coil3.request.crossfade
import com.github.panpf.sketch.AsyncImage as SketchAsyncImage
import io.github.mlmgames.settings.core.annotations.SettingPlatform
import io.github.mlmgames.settings.core.platform.currentPlatform
import org.mlm.mages.ui.util.isAnimatedImagePath

/**
 * Renders a local image path, keeping GIF/WebP animations alive off Android:
 * Coil has no animated decoder there, Sketch does.
 */
@Composable
fun AnimatedImage(
    path: String,
    contentDescription: String?,
    modifier: Modifier = Modifier,
    contentScale: ContentScale = ContentScale.Fit,
) {
    if (isAnimatedImagePath(path) && currentPlatform != SettingPlatform.ANDROID) {
        SketchAsyncImage(
            uri = path,
            contentDescription = contentDescription,
            contentScale = contentScale,
            modifier = modifier,
        )
    } else {
        AsyncImage(
            model = ImageRequest.Builder(LocalPlatformContext.current)
                .data(path)
                .crossfade(true)
                .build(),
            contentDescription = contentDescription,
            contentScale = contentScale,
            modifier = modifier,
        )
    }
}
