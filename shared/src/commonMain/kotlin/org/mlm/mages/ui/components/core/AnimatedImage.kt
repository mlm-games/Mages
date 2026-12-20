package org.mlm.mages.ui.components.core

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import coil3.compose.AsyncImage
import coil3.compose.LocalPlatformContext
import coil3.request.ImageRequest
import coil3.request.crossfade
import com.github.panpf.sketch.AsyncImage as SketchAsyncImage
import org.mlm.mages.platform.isTgsSticker
import org.mlm.mages.ui.components.sticker.TgsSticker
import org.mlm.mages.ui.util.isAnimatedImagePath

/**
 * Renders a local image path, keeping GIF/WebP animations alive: Coil has no
 * animated decoder off Android, so animated sources go through Sketch - the
 * same split the sticker pack and the media viewer use.
 */
@Composable
fun AnimatedImage(
    path: String,
    contentDescription: String?,
    modifier: Modifier = Modifier,
    contentScale: ContentScale = ContentScale.Fit,
) {
    if (isTgsSticker(null, path)) {
        TgsSticker(
            source = path,
            modifier = modifier,
            contentDescription = contentDescription,
            animate = true,
            contentScale = contentScale,
        )
    } else if (isAnimatedImagePath(path)) {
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
