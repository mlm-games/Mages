package org.mlm.mages.ui.components.location

import org.jetbrains.compose.resources.painterResource
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.mlmgames.settings.core.SettingsRepository
import mages.shared.generated.resources.*
import org.koin.compose.koinInject
import org.mlm.mages.ui.components.message.ReactionChipsRow
import org.mlm.mages.ui.components.timeline.TimelineContent
import org.mlm.mages.settings.AppSettings
import org.mlm.mages.settings.ThemeMode
import org.mlm.mages.ui.components.core.Avatar
import org.mlm.mages.ui.theme.Spacing
import org.mlm.mages.ui.util.formatTime
import org.mlm.mages.ui.util.secondaryClick
import org.jetbrains.compose.resources.stringResource
import mages.shared.generated.resources.timeline_shared_live_location
import mages.shared.generated.resources.timeline_shared_location

internal fun parseGeoUri(geoUri: String?): Pair<Double, Double>? {
    if (geoUri.isNullOrBlank()) return null
    val cleaned = geoUri.removePrefix("geo:").substringBefore("?").substringBefore(";")
    val parts = cleaned.split(",")
    if (parts.size != 2) return null
    val lat = parts[0].toDoubleOrNull() ?: return null
    val lon = parts[1].toDoubleOrNull() ?: return null
    return lat to lon
}

private fun formatCoords(lat: Double, lon: Double): String {
    val latDir = if (lat >= 0) "N" else "S"
    val lonDir = if (lon >= 0) "E" else "W"
    fun Double.fixed(digits: Int): String {
        val factor = (1..digits).fold(1L) { acc, _ -> acc * 10L }
        val rounded = kotlin.math.round(kotlin.math.abs(this) * factor).toLong()
        val whole = rounded / factor
        val frac = rounded % factor
        return "$whole.${frac.toString().padStart(digits, '0')}"
    }
    return "${lat.fixed(4)}°$latDir, ${lon.fixed(4)}°$lonDir"
}

@Composable
internal fun TimelineLocationItem(
    item: TimelineContent.Location,
    isOwnActiveShare: Boolean = false,
    isLive: Boolean = item.event.liveLocation?.isLive == true,
    onClick: () -> Unit,
    onLongClick: (() -> Unit)? = null,
    onStopLiveLocation: (() -> Unit)? = null,
    senderDisplayName: String? = null,
    senderAvatarPath: String? = null,
    modifier: Modifier = Modifier,
    avatarPathsByUserId: Map<String, String> = emptyMap(),
    imagePaths: Map<String, String> = emptyMap(),
    shortcodes: Map<String, String> = emptyMap(),
    showAvatars: Boolean = false,
    onReact: ((String) -> Unit)? = null,
) {
    val event = item.event
    val geoUri = event.liveLocation?.geoUri
    val coords = parseGeoUri(geoUri)
    val coordText = coords?.let { formatCoords(it.first, it.second) }
    val body = event.body
    val isBodyGeo = body.startsWith("geo:") || body.startsWith("https://maps") || body.startsWith("http://maps")
    val settingsRepository: SettingsRepository<AppSettings> = koinInject()
    val appSettings by settingsRepository.flow.collectAsState(initial = AppSettings())
    val isDark = when (appSettings.themeMode) {
        ThemeMode.System -> isSystemInDarkTheme()
        ThemeMode.Dark -> true
        ThemeMode.Light -> false
    }

    val clickModifier = if (onLongClick != null) {
        Modifier
            .combinedClickable(onClick = onClick, onLongClick = onLongClick)
            .secondaryClick(onLongClick)
    } else {
        Modifier.clickable(onClick = onClick)
    }

    Column(modifier = modifier) {
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHighest.copy(alpha = 0.6f),
        modifier = Modifier
            .padding(horizontal = Spacing.md, vertical = Spacing.xs)
            .fillMaxWidth()
            .then(clickModifier),
    ) {
        Column {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = Spacing.md, vertical = Spacing.sm)
                    .padding(top = 4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                val displayName = senderDisplayName ?: event.senderDisplayName ?: event.sender.substringAfter("@").substringBefore(":")
                Avatar(
                    name = displayName,
                    avatarPath = senderAvatarPath,
                    size = 24.dp,
                    colorKey = event.sender
                )
                Spacer(Modifier.width(Spacing.sm))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = displayName,
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = stringResource(if (isLive) Res.string.timeline_shared_live_location else Res.string.timeline_shared_location),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.outline
                    )
                }
                Text(
                    text = formatTime(event.timestampMs),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.outline
                )
                if (isOwnActiveShare && onStopLiveLocation != null) {
                    Spacer(Modifier.width(Spacing.sm))
                    IconButton(
                        onClick = onStopLiveLocation,
                        colors = IconButtonDefaults.iconButtonColors(
                            containerColor = MaterialTheme.colorScheme.errorContainer,
                            contentColor = MaterialTheme.colorScheme.onErrorContainer,
                        ),
                        modifier = Modifier.size(32.dp),
                    ) {
                        Icon(
                            painterResource(Res.drawable.ic_close),
                            contentDescription = stringResource(Res.string.stop_sharing),
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }
            }
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 120.dp, max = 188.dp),
            ) {
                TimelineLocationMapView(
                    lat = coords?.first,
                    lon = coords?.second,
                    isDark = isDark,
                    modifier = Modifier.matchParentSize(),
                )

                Box(
                    modifier = Modifier
                        .matchParentSize()
                        .then(clickModifier),
                )

                if (isLive) {
                    Surface(
                        shape = RoundedCornerShape(4.dp),
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier
                            .align(Alignment.TopEnd)
                            .padding(8.dp),
                    ) {
                        Text(
                            text = stringResource(Res.string.live),
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.onError,
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                        )
                    }
                }
            }
        }
    }
    if (event.reactions.isNotEmpty()) {
        ReactionChipsRow(
            chips = event.reactions,
            avatarPathsByUserId = avatarPathsByUserId,
            imagePaths = imagePaths,
            shortcodes = shortcodes,
            showAvatars = showAvatars,
            onClick = onReact,
            modifier = Modifier.offset(y = (-10).dp).padding(horizontal = Spacing.xs),
        )
    }
    }
}
