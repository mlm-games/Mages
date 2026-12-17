package org.mlm.mages.ui.components.core

import org.jetbrains.compose.resources.painterResource
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.CircularWavyProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import coil3.compose.AsyncImage
import coil3.compose.LocalPlatformContext
import coil3.request.ImageRequest
import coil3.request.crossfade
import com.github.panpf.sketch.AsyncImage as SketchAsyncImage
import io.github.mlmgames.settings.core.annotations.SettingPlatform
import io.github.mlmgames.settings.core.platform.currentPlatform
import mages.shared.generated.resources.Res
import mages.shared.generated.resources.profile_change_photo
import mages.shared.generated.resources.profile_view_photo
import mages.shared.generated.resources.ic_photo_camera
import org.jetbrains.compose.resources.stringResource
import org.koin.compose.koinInject
import org.mlm.mages.MatrixService
import org.mlm.mages.ui.animation.LocalReduceMotion
import org.mlm.mages.ui.theme.Sizes
import org.mlm.mages.ui.theme.avatarColorsFor
import org.mlm.mages.ui.util.isAnimatedImagePath

private const val AVATAR_RETRY_MS = 5_000L

private const val FAILED_PATH_RETRY_MS = 15_000L

private const val InitialsFontSizeRatio = 0.45f
private const val InitialsLineHeightRatio = 0.55f


@Composable
fun Avatar(
    name: String,
    modifier: Modifier = Modifier,
    avatarPath: String?,
    size: Dp = Sizes.avatarSmall,
    shape: Shape = CircleShape,
    colorKey: String? = null,
    containerColor: Color? = null,
    contentColor: Color? = null,
    onClick: (() -> Unit)? = null,
    onClickLabel: String? = null,
) {
    val initials = rememberSaveable(name) { extractInitials(name) }
    val usePalette = containerColor == null && contentColor == null
    val palette = remember(colorKey, usePalette) {
        if (usePalette) {
            colorKey?.takeIf { it.isNotBlank() }?.let(::avatarColorsFor)
        } else {
            null
        }
    }
    val resolvedContainerColor = containerColor
        ?: palette?.container
        ?: MaterialTheme.colorScheme.primaryContainer
    val resolvedContentColor = contentColor
        ?: palette?.content
        ?: MaterialTheme.colorScheme.onPrimaryContainer
    val ctx = LocalPlatformContext.current
    val reduceMotion = LocalReduceMotion.current
    var failedPath by remember(avatarPath) { mutableStateOf<String?>(null) }
    val path = avatarPath?.takeUnless { it.startsWith("mxc://") }

    LaunchedEffect(failedPath) {
        if (failedPath != null) {
            delay(FAILED_PATH_RETRY_MS)
            failedPath = null
        }
    }

    Surface(
        color = resolvedContainerColor,
        shape = shape,
        modifier = modifier.size(size)
    ) {
        Box(
            modifier = if (onClick == null) {
                Modifier.fillMaxSize()
            } else {
                Modifier
                    .fillMaxSize()
                    .clickable(onClickLabel = onClickLabel) { onClick?.invoke() }
            },
            contentAlignment = Alignment.Center
        ) {
            if (!path.isNullOrBlank() && failedPath != path) {
                if (!reduceMotion && isAnimatedImagePath(path) &&
                    currentPlatform != SettingPlatform.ANDROID
                ) {
                    SketchAsyncImage(
                        uri = path,
                        contentDescription = null,
                        contentScale = ContentScale.Crop,
                        modifier = modifier.fillMaxSize(),
                    )
                } else {
                    AsyncImage(
                        model = ImageRequest.Builder(ctx)
                            .data(path)
                            .crossfade(true)
                            .build(),
                        contentDescription = null,
                        contentScale = ContentScale.Crop,
                        modifier = modifier.fillMaxSize(),
                        onError = { error ->
                            if (error.result.request.data == path) failedPath = path
                        },
                    )
                }
            } else {
                val style: TextStyle = when {
                    size >= Sizes.avatarLarge -> MaterialTheme.typography.titleLarge
                    size >= Sizes.avatarMedium -> MaterialTheme.typography.titleMedium
                    size >= Sizes.avatarSmall -> MaterialTheme.typography.labelLarge
                    else -> with(LocalDensity.current) {
                        MaterialTheme.typography.labelLarge.copy(
                            fontSize = (size * InitialsFontSizeRatio).toSp(),
                            lineHeight = (size * InitialsLineHeightRatio).toSp(),
                            letterSpacing = 0.sp
                        )
                    }
                }
                Text(
                    text = initials,
                    style = style,
                    fontWeight = FontWeight.Bold,
                    color = resolvedContentColor,
                    maxLines = 1
                )
            }
        }
    }
}

@Composable
fun EditableAvatar(
    name: String,
    avatarPath: String?,
    size: Dp,
    shape: Shape = CircleShape,
    colorKey: String? = null,
    isSaving: Boolean = false,
    onAvatarClick: (() -> Unit)? = null,
    onEditClick: (() -> Unit)? = null,
) {
    val changePhotoLabel = stringResource(Res.string.profile_change_photo)
    val viewPhotoLabel = stringResource(Res.string.profile_view_photo)
    Box {
        Avatar(
            name = name,
            avatarPath = avatarPath,
            size = size,
            shape = shape,
            colorKey = colorKey,
            onClick = onAvatarClick,
            onClickLabel = viewPhotoLabel,
        )
        if (isSaving) {
            Box(
                modifier = Modifier
                    .matchParentSize()
                    .background(Color.Black.copy(alpha = 0.35f), shape),
                contentAlignment = Alignment.Center
            ) {
                CircularWavyProgressIndicator(
                    modifier = Modifier.size(size * 0.35f),
                    color = Color.White
                )
            }
        } else if (onEditClick != null) {
            val badgeSize = (size * 0.32f).coerceIn(20.dp, 40.dp)
            Surface(
                shape = CircleShape,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .size(badgeSize)
                    .clickable(onClickLabel = changePhotoLabel) { onEditClick() }
            ) {
                Icon(
                    painterResource(Res.drawable.ic_photo_camera),
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onPrimary,
                    modifier = Modifier.padding(badgeSize * 0.2f)
                )
            }
        }
    }
}

/**
 * Extracts initials from a name or Matrix ID.
 * @user:server.com -> U
 * Display Name -> DN
 * single -> S
 */
fun extractInitials(name: String): String {
    val clean = name.trim()

    // Handle Matrix IDs
    if (clean.startsWith("@")) {
        val localpart = clean.substringAfter("@").substringBefore(":")
        return localpart.take(2).uppercase()
    }

    // Handle display names
    val words = clean.split(" ").filter { it.isNotBlank() }
    return when {
        words.isEmpty() -> "?"
        words.size == 1 -> words[0].take(2).uppercase()
        else -> "${words[0].first()}${words[1].first()}".uppercase()
    }
}

/**
 * Formats a Matrix ID to a display name.
 * @user:server.com -> user
 */
fun formatDisplayName(mxid: String): String {
    return mxid.substringAfter("@").substringBefore(":")
        .replaceFirstChar { if (it.isLowerCase()) it.titlecase() else it.toString() }
}

@Composable
fun rememberResolvedAvatar(
    avatarUrl: String?,
    px: Int,
    crop: Boolean = true,
): String? {
    val service: MatrixService = koinInject()
    val accountId by service.activeAccount.collectAsState()
    var path by remember(accountId, avatarUrl, px, crop) {
        mutableStateOf(avatarUrl?.takeIf { !it.startsWith("mxc://") })
    }

    LaunchedEffect(accountId, avatarUrl, px, crop) {
        val source = avatarUrl?.takeIf { it.startsWith("mxc://") } ?: return@LaunchedEffect
        while (isActive) {
            val resolved = try {
                service.avatars.resolve(source, px = px, crop = crop)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                null
            }
            if (resolved != null) {
                path = resolved
                break
            }
            delay(AVATAR_RETRY_MS)
        }
    }

    return path
}
