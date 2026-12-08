package org.mlm.mages.ui.components.location

import org.jetbrains.compose.resources.painterResource
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.SheetValue
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import io.github.mlmgames.settings.core.SettingsRepository
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt
import org.koin.compose.koinInject
import mages.shared.generated.resources.*
import org.jetbrains.compose.resources.getString
import org.jetbrains.compose.resources.stringResource
import org.maplibre.compose.camera.CameraAnimation
import org.maplibre.compose.camera.CameraMoveReason
import org.maplibre.compose.camera.CameraPosition
import org.maplibre.compose.expressions.dsl.Feature
import org.maplibre.compose.expressions.dsl.asNumber
import org.maplibre.compose.expressions.dsl.case
import org.maplibre.compose.expressions.dsl.const
import org.maplibre.compose.expressions.dsl.switch
import org.maplibre.compose.interaction.ClickResult
import org.maplibre.compose.layers.CircleLayer
import org.maplibre.compose.map.MaplibreMap
import org.maplibre.compose.map.rememberMapState
import org.maplibre.compose.sources.GeoJsonData
import org.maplibre.compose.sources.rememberGeoJsonSource
import org.maplibre.compose.style.BaseStyle
import org.maplibre.spatialk.geojson.BoundingBox
import org.maplibre.spatialk.geojson.FeatureCollection
import org.maplibre.spatialk.geojson.Point
import org.maplibre.spatialk.geojson.Position
import org.mlm.mages.matrix.LiveLocationShare
import org.mlm.mages.platform.LiveLocationProvider
import org.mlm.mages.platform.LocationResult
import org.mlm.mages.platform.rememberClipboardCopy
import org.mlm.mages.settings.AppSettings
import org.mlm.mages.settings.ThemeMode
import org.mlm.mages.ui.components.core.Avatar
import org.mlm.mages.ui.theme.Spacing

private const val LIVE_POINTS_LAYER_ID = "live-location-points"
private const val STATIC_PIN_LAYER_ID = "static-location-pin"
private const val DEFAULT_ZOOM = 14.0
private const val FOCUS_ZOOM = 15.0
private val FALLBACK_POSITION = Position(longitude = 133.209639, latitude = -25.947028)

private val userColors = listOf(
    Color(0xFF6750A4),
    Color(0xFF2196F3),
    Color(0xFF4CAF50),
    Color(0xFFFF9800),
    Color(0xFFE91E63),
    Color(0xFF00BCD4),
    Color(0xFF9C27B0),
    Color(0xFFFF5722),
    Color(0xFF607D8B),
    Color(0xFF795548),
)

private fun getColorForIndex(index: Int): Color {
    return userColors[index % userColors.size]
}

private enum class LiveCameraMode {
    FollowBounds,
    Free,
}

private data class CameraFocus(val position: Position, val requestId: Long)

private fun List<Position>.sphericalCenterOrNull(): Position? {
    if (isEmpty()) return null
    var x = 0.0
    var y = 0.0
    var z = 0.0
    forEach { position ->
        val lat = position.latitude * PI / 180.0
        val lon = position.longitude * PI / 180.0
        x += cos(lat) * cos(lon)
        y += cos(lat) * sin(lon)
        z += sin(lat)
    }
    val size = size.toDouble()
    x /= size
    y /= size
    z /= size
    if (x * x + y * y + z * z < 1e-12) return null
    return Position(
        longitude = atan2(y, x) * 180.0 / PI,
        latitude = atan2(z, sqrt(x * x + y * y)) * 180.0 / PI,
    )
}

private suspend fun locationErrorMessage(result: LocationResult): String = when (result) {
    LocationResult.Started -> ""
    is LocationResult.PermissionDenied -> getString(Res.string.location_permission_denied)
    LocationResult.NotSupported -> getString(Res.string.location_not_supported)
    is LocationResult.Error -> result.message.ifBlank { getString(Res.string.could_not_get_location) }
    is LocationResult.Success -> ""
}

private fun String.toGeoUriPositionOrNull(): Position? {
    val coordinates = removePrefix("geo:")
        .substringBefore(';')
        .substringBefore('?')
        .split(',')

    if (coordinates.size < 2) return null

    val latitude = coordinates[0].toDoubleOrNull() ?: return null
    val longitude = coordinates[1].toDoubleOrNull() ?: return null

    if (latitude !in -90.0..90.0 || longitude !in -180.0..180.0) return null

    return Position(longitude = longitude, latitude = latitude)
}

sealed interface LocationViewerMode {
    data object ViewLive : LocationViewerMode
    data class ViewStatic(val lat: Double, val lon: Double) : LocationViewerMode
    data object PickStatic : LocationViewerMode
}

@Composable
fun LiveLocationMapViewer(
    shares: Map<String, LiveLocationShare>,
    avatarPathByUserId: Map<String, String>,
    displayNameByUserId: Map<String, String>,
    onDismiss: () -> Unit,
    mode: LocationViewerMode = LocationViewerMode.ViewLive,
    isCurrentlySharing: Boolean = false,
    onStopSharing: (() -> Unit)? = null,
    isSending: Boolean = false,
    onSendPickedLocation: ((lat: Double, lon: Double) -> Unit)? = null,
    onSchedulePickedLocation: ((lat: Double, lon: Double) -> Unit)? = null,
    onCenterOnMyLocation: (() -> Unit)? = null,
    initialLat: Double? = null,
    initialLon: Double? = null,
    modifier: Modifier = Modifier,
) {
    val settingsRepository: SettingsRepository<AppSettings> = koinInject()
    val appSettings by settingsRepository.flow.collectAsState(initial = AppSettings())
    val isDark = when (appSettings.themeMode) {
        ThemeMode.System -> isSystemInDarkTheme()
        ThemeMode.Dark -> true
        ThemeMode.Light -> false
    }
    val mapStyleUrl = remember(isDark) {
        if (isDark) "https://tiles.openfreemap.org/styles/dark"
        else "https://tiles.openfreemap.org/styles/liberty"
    }
    val primaryColor = MaterialTheme.colorScheme.primary

    val isStatic = mode is LocationViewerMode.ViewStatic
    val isPicking = mode is LocationViewerMode.PickStatic
    val isLive = mode is LocationViewerMode.ViewLive
    val activeShares = remember(shares) { shares.values.filter { it.isLive }.toList() }

    val sharePositions = remember(activeShares) {
        activeShares.mapNotNull { share ->
            share.geoUri.toGeoUriPositionOrNull()?.let { share.userId to it }
        }.toMap()
    }

    val liveFeatures = remember(activeShares) {
        activeShares.mapIndexedNotNull { index, share ->
            val pos = sharePositions[share.userId] ?: return@mapIndexedNotNull null
            org.maplibre.spatialk.geojson.Feature(
                geometry = Point(pos),
                properties = JsonObject(
                    mapOf(
                        "userId" to JsonPrimitive(share.userId),
                        "colorIndex" to JsonPrimitive(index % userColors.size)
                    )
                )
            )
        }
    }

    val staticPosition = remember(mode) {
        if (mode is LocationViewerMode.ViewStatic) Position(longitude = mode.lon, latitude = mode.lat)
        else null
    }
    val hasAnyContent = liveFeatures.isNotEmpty() || staticPosition != null || isPicking

    if (!hasAnyContent) {
        LaunchedEffect(Unit) { onDismiss() }
        return
    }

    val userIdList = remember(activeShares) { activeShares.map { it.userId } }
    val initialPosition = remember(initialLat, initialLon) {
        if (initialLat != null && initialLon != null &&
            initialLat in -90.0..90.0 && initialLon in -180.0..180.0
        ) {
            Position(longitude = initialLon, latitude = initialLat)
        } else null
    }

    val cameraTarget = remember(sharePositions, staticPosition, isPicking, initialPosition) {
        if (isPicking) {
            initialPosition
                ?: sharePositions.values.toList().sphericalCenterOrNull()
                ?: FALLBACK_POSITION
        } else if (staticPosition != null) staticPosition
        else if (sharePositions.isNotEmpty()) {
            sharePositions.values.toList().sphericalCenterOrNull() ?: FALLBACK_POSITION
        } else {
            initialPosition ?: FALLBACK_POSITION
        }
    }

    val liveBounds = remember(sharePositions) {
        val positions = sharePositions.values.toList()
        if (positions.size < 2) null
        else {
            val lats = positions.map { it.latitude }
            val lons = positions.map { it.longitude }
            val spanLon = lons.max() - lons.min()
            if (spanLon in 0.0..180.0) {
                BoundingBox(
                    west = lons.min(), south = lats.min(),
                    east = lons.max(), north = lats.max(),
                )
            } else null
        }
    }

    val colorExpression = remember(userIdList, primaryColor) {
        if (userIdList.isEmpty()) const(primaryColor)
        else switch(
            input = Feature["colorIndex"].asNumber(),
            fallback = const(primaryColor),
            cases = userColors.mapIndexed { index, color ->
                case(index, const(color))
            },
        )
    }

    val copyToClipboard = rememberClipboardCopy()
    val snackbarHostState = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()

    var isCentering by remember { mutableStateOf(false) }
    var showBottomSheet by remember { mutableStateOf(false) }
    val sheetState = rememberBottomSheetState(
        initialValue = SheetValue.Hidden,
        enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded),
    )
    var selectedUserId by remember { mutableStateOf<String?>(null) }
    var focusRequest by remember { mutableStateOf<CameraFocus?>(null) }
    var focusRequestCounter by remember { mutableStateOf(0L) }

    val mapCameraPadding = if (isPicking) {
        PaddingValues(0.dp)
    } else {
        PaddingValues(top = 72.dp, bottom = 160.dp)
    }

    var liveCameraMode by remember(isLive) {
        mutableStateOf(if (isLive) LiveCameraMode.FollowBounds else LiveCameraMode.Free)
    }
    var boundsFitted by remember(isLive) { mutableStateOf(false) }

    val mapState = rememberMapState(
        baseStyle = BaseStyle.Uri(mapStyleUrl),
        initialCameraPosition = CameraPosition(
            center = cameraTarget,
            zoom = if (staticPosition != null) FOCUS_ZOOM else DEFAULT_ZOOM,
        ),
    ) {
        if (liveFeatures.isNotEmpty()) {
            val liveSource = rememberGeoJsonSource(
                GeoJsonData.Features(FeatureCollection(liveFeatures))
            )
            CircleLayer(
                id = LIVE_POINTS_LAYER_ID,
                source = liveSource,
                radius = const(12.dp),
                color = colorExpression,
                strokeWidth = const(3.dp),
                strokeColor = const(Color.White),
                onClick = { clickedFeatures ->
                    val userId = clickedFeatures.firstOrNull()
                        ?.properties
                        ?.get("userId")
                        ?.let { (it as? JsonPrimitive)?.content }
                    if (userId != null) {
                        selectedUserId = userId
                        sharePositions[userId]?.let { position ->
                            focusRequestCounter += 1
                            focusRequest = CameraFocus(position, focusRequestCounter)
                        }
                    }
                    ClickResult.Consume
                },
            )
        }

        if (staticPosition != null) {
            val staticFeature = remember(staticPosition) {
                FeatureCollection(
                    features = listOf(
                        org.maplibre.spatialk.geojson.Feature(
                            geometry = Point(staticPosition),
                            properties = JsonObject(emptyMap()),
                        )
                    )
                )
            }
            val staticSource = rememberGeoJsonSource(GeoJsonData.Features(staticFeature))
            CircleLayer(
                id = STATIC_PIN_LAYER_ID,
                source = staticSource,
                radius = const(10.dp),
                color = const(primaryColor),
                strokeWidth = const(4.dp),
                strokeColor = const(Color.White),
            )
        }
    }

    Box(modifier = modifier.fillMaxSize()) {
        val endFollow: () -> Unit = {
            if (isLive) liveCameraMode = LiveCameraMode.Free
        }

        val centerOnMyLocation: () -> Unit = {
            endFollow()
            if (onCenterOnMyLocation != null) {
                onCenterOnMyLocation()
            } else {
                scope.launch {
                    isCentering = true
                    val message = runCatching { LiveLocationProvider().getCurrentLocation() }.fold(
                        onSuccess = { result ->
                            if (result is LocationResult.Success) {
                                runCatching {
                                    mapState.animateCamera(
                                        CameraPosition(
                                            center = Position(
                                                longitude = result.location.longitude,
                                                latitude = result.location.latitude,
                                            ),
                                            zoom = FOCUS_ZOOM
                                        ).toCameraUpdate(),
                                        animation = CameraAnimation.Ease.Standard,
                                    )
                                }.fold(
                                    onSuccess = { null },
                                    onFailure = { getString(Res.string.could_not_move_map) },
                                )
                            } else locationErrorMessage(result)
                        },
                        onFailure = { it.message?.ifBlank { getString(Res.string.could_not_get_location) } ?: getString(Res.string.could_not_get_location) },
                    )
                    isCentering = false
                    if (message != null) snackbarHostState.showSnackbar(message)
                }
            }
        }

        val focusOn: (Position) -> Unit = { position ->
            focusRequestCounter += 1
            focusRequest = CameraFocus(position, focusRequestCounter)
        }

        val fitAll: () -> Unit = {
            val bounds = liveBounds
            if (bounds != null) {
                liveCameraMode = LiveCameraMode.FollowBounds
                boundsFitted = true
                scope.launch {
                    runCatching {
                        mapState.animateCameraToBounds(boundingBox = bounds)
                    }
                }
            }
        }

        LaunchedEffect(mapState.cameraMoveReason, mapState.isCameraMoving) {
            if (mapState.cameraMoveReason == CameraMoveReason.Gesture &&
                mapState.isCameraMoving &&
                liveCameraMode == LiveCameraMode.FollowBounds
            ) {
                liveCameraMode = LiveCameraMode.Free
            }
        }

        LaunchedEffect(focusRequest) {
            val request = focusRequest ?: return@LaunchedEffect
            endFollow()
            runCatching {
                mapState.animateCamera(
                    CameraPosition(center = request.position, zoom = FOCUS_ZOOM).toCameraUpdate(),
                    animation = CameraAnimation.Ease.Standard,
                )
            }
        }

        LaunchedEffect(mapState, liveBounds, liveCameraMode) {
            if (isLive &&
                liveCameraMode == LiveCameraMode.FollowBounds &&
                !boundsFitted &&
                liveBounds != null
            ) {
                boundsFitted = true
                runCatching {
                    mapState.animateCameraToBounds(boundingBox = liveBounds)
                }
            }
        }

        MaplibreMap(
            modifier = Modifier.fillMaxSize(),
            state = mapState,
            viewportInsets = mapCameraPadding,
        )

        if (isPicking) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .windowInsetsPadding(WindowInsets.systemBars)
            ) {
                FilledIconButton(
                    onClick = onDismiss,
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(16.dp),
                ) {
                    Icon(painterResource(Res.drawable.ic_close), contentDescription = "Close")
                }

                FilledIconButton(
                    onClick = { centerOnMyLocation() },
                    enabled = !isCentering,
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(end = 72.dp, top = 16.dp),
                ) {
                    if (isCentering) {
                        CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
                    } else {
                        Icon(painterResource(Res.drawable.ic_my_location_filled), contentDescription = stringResource(Res.string.map_center_my_location))
                    }
                }

                Icon(
                    painterResource(Res.drawable.ic_location_on),
                    contentDescription = stringResource(Res.string.map_picked_location),
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier
                        .size(48.dp)
                        .align { size, space, _ ->
                            IntOffset(
                                x = (space.width - size.width) / 2,
                                y = space.height / 2 - size.height,
                            )
                        },
                )

                Surface(
                    shape = MaterialTheme.shapes.medium,
                    color = MaterialTheme.colorScheme.primary,
                    contentColor = MaterialTheme.colorScheme.onPrimary,
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .padding(24.dp)
                        .fillMaxWidth()
                        .combinedClickable(
                            enabled = !isSending,
                            onClick = {
                                val target = mapState.cameraPosition.center
                                onSendPickedLocation?.invoke(target.latitude, target.longitude)
                            },
                            onLongClick = {
                                val target = mapState.cameraPosition.center
                                onSchedulePickedLocation?.invoke(target.latitude, target.longitude)
                            },
                            onLongClickLabel = stringResource(Res.string.send_later),
                        ),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = Spacing.lg, vertical = Spacing.md),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.Center,
                    ) {
                        if (isSending) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(20.dp),
                                strokeWidth = 2.dp,
                                color = MaterialTheme.colorScheme.onPrimary,
                            )
                            Spacer(Modifier.width(8.dp))
                            Text(stringResource(Res.string.sending))
                        } else {
                            Icon(painterResource(Res.drawable.ic_location_on), contentDescription = null)
                            Spacer(Modifier.width(8.dp))
                            Text(stringResource(Res.string.map_send_location))
                        }
                    }
                }

                SnackbarHost(
                    hostState = snackbarHostState,
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .padding(bottom = 96.dp),
                )
            }
        } else {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .windowInsetsPadding(WindowInsets.systemBars),
            ) {
                FilledIconButton(
                    onClick = onDismiss,
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(16.dp),
                ) {
                    Icon(painterResource(Res.drawable.ic_close), contentDescription = stringResource(Res.string.map_close))
                }

                FilledIconButton(
                    onClick = { centerOnMyLocation() },
                    enabled = !isCentering,
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(end = 72.dp, top = 16.dp),
                ) {
                    if (isCentering) {
                        CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
                    } else {
                        Icon(painterResource(Res.drawable.ic_my_location_filled), contentDescription = stringResource(Res.string.map_center_my_location))
                    }
                }

                if (isLive && liveBounds != null && liveCameraMode == LiveCameraMode.Free) {
                    FloatingActionButton(
                        onClick = { fitAll() },
                        modifier = Modifier
                            .align(Alignment.CenterEnd)
                            .padding(end = 16.dp, bottom = 96.dp),
                        containerColor = MaterialTheme.colorScheme.secondaryContainer,
                        contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                    ) {
                        Icon(
                            painterResource(Res.drawable.ic_fullscreen),
                            contentDescription = stringResource(Res.string.map_fit_all),
                            modifier = Modifier.size(24.dp),
                        )
                    }
                }

                if (isStatic) {
                    val staticLat = mode.lat
                    val staticLon = mode.lon
                    FloatingActionButton(
                        onClick = {
                            copyToClipboard("$staticLat, $staticLon", false)
                            scope.launch {
                                snackbarHostState.showSnackbar(getString(Res.string.map_coordinates_copied))
                            }
                        },
                        modifier = Modifier
                            .padding(32.dp)
                            .align(Alignment.BottomCenter),
                        containerColor = MaterialTheme.colorScheme.primaryContainer,
                        contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                    ) {
                        Icon(
                            painterResource(Res.drawable.ic_content_copy),
                            contentDescription = stringResource(Res.string.map_copy_coordinates),
                            modifier = Modifier.size(24.dp),
                        )
                    }
                } else if (liveFeatures.isNotEmpty()) {
                    FloatingActionButton(
                        onClick = { showBottomSheet = true },
                        modifier = Modifier
                            .align(Alignment.CenterEnd)
                            .padding(end = 16.dp),
                        containerColor = MaterialTheme.colorScheme.primaryContainer,
                        contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                    ) {
                        Box {
                            Icon(
                                painterResource(Res.drawable.ic_list),
                                contentDescription = stringResource(Res.string.map_view_all)
                            )
                            if (activeShares.size > 1) {
                                Box(
                                    modifier = Modifier
                                        .align(Alignment.TopEnd)
                                        .size(18.dp)
                                        .clip(CircleShape)
                                        .background(MaterialTheme.colorScheme.primary),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Text(
                                        text = activeShares.size.toString(),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onPrimary,
                                    )
                                }
                            }
                        }
                    }
                }

                if (isCurrentlySharing && onStopSharing != null && !showBottomSheet && !isStatic) {
                    Surface(
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            .padding(16.dp),
                        shape = MaterialTheme.shapes.large,
                        color = Color.Transparent,
                        tonalElevation = 4.dp,
                    ) {
                        Row(modifier = Modifier.padding(8.dp)) {
                            Button(
                                onClick = onStopSharing,
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = MaterialTheme.colorScheme.error
                                )
                            ) {
                                Icon(painterResource(Res.drawable.ic_stop_filled), contentDescription = null)
                                Spacer(Modifier.width(Spacing.sm))
                                Text(stringResource(Res.string.stop_sharing))
                            }
                        }
                    }
                }
            }

            SnackbarHost(
                hostState = snackbarHostState,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(bottom = 80.dp),
            )

            if (showBottomSheet && isLive) {
                ModalBottomSheet(
                    onDismissRequest = { showBottomSheet = false },
                    sheetState = sheetState,
                ) {
                    LiveLocationBottomSheetContent(
                        activeShares = activeShares,
                        userIdList = userIdList,
                        selectedUserId = selectedUserId,
                        displayNameByUserId = displayNameByUserId,
                        avatarPathByUserId = avatarPathByUserId,
                        onStopSharing = onStopSharing,
                        onSelectShare = { share ->
                            selectedUserId = share.userId
                            sharePositions[share.userId]?.let { position ->
                                focusOn(position)
                            }
                            showBottomSheet = false
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun LiveLocationBottomSheetContent(
    activeShares: List<LiveLocationShare>,
    userIdList: List<String>,
    selectedUserId: String?,
    displayNameByUserId: Map<String, String>,
    avatarPathByUserId: Map<String, String>,
    onStopSharing: (() -> Unit)?,
    onSelectShare: (LiveLocationShare) -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = Spacing.lg)
            .padding(bottom = Spacing.xxl),
    ) {
        Text(
            text = stringResource(Res.string.live_locations_title),
            style = MaterialTheme.typography.titleLarge,
            fontWeight = FontWeight.Bold,
        )

        Spacer(Modifier.height(Spacing.lg))

        LazyColumn(
            verticalArrangement = Arrangement.spacedBy(Spacing.md),
            contentPadding = PaddingValues(bottom = Spacing.md),
        ) {
            items(activeShares, key = { it.userId }) { share ->
                val color = getColorForIndex(userIdList.indexOf(share.userId))
                val displayName = displayNameByUserId[share.userId]
                    ?: share.userId.substringAfter("@").substringBefore(":")
                val avatarPath = avatarPathByUserId[share.userId]
                val isSelected = share.userId == selectedUserId

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(MaterialTheme.shapes.medium)
                        .background(
                            if (isSelected) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.5f)
                            else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f)
                        )
                        .clickable { onSelectShare(share) }
                        .padding(Spacing.md),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(
                        modifier = Modifier
                            .size(12.dp)
                            .clip(CircleShape)
                            .background(color)
                    )

                    Spacer(Modifier.width(Spacing.md))

                    Avatar(
                        name = displayName,
                        avatarPath = avatarPath,
                        size = 40.dp,
                        colorKey = share.userId,
                    )

                    Spacer(Modifier.width(Spacing.md))

                    Text(
                        text = displayName,
                        style = MaterialTheme.typography.bodyLarge,
                        modifier = Modifier.weight(1f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }

        if (onStopSharing != null) {
            Spacer(Modifier.height(Spacing.md))
            TextButton(onClick = onStopSharing) {
                Icon(painterResource(Res.drawable.ic_stop_filled), contentDescription = null)
                Spacer(Modifier.width(Spacing.sm))
                Text(stringResource(Res.string.stop_sharing))
            }
        }
    }
}
