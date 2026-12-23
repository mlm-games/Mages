package org.mlm.mages.ui.components.sheets

import org.jetbrains.compose.resources.painterResource
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.clickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import co.touchlab.kermit.Logger
import mages.shared.generated.resources.*
import org.koin.compose.koinInject
import org.mlm.mages.MatrixService
import org.mlm.mages.matrix.DeviceSummary
import org.mlm.mages.matrix.MemberSummary
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.graphics.Brush
import androidx.compose.foundation.background
import coil3.compose.AsyncImage
import coil3.compose.LocalPlatformContext
import coil3.request.ImageRequest
import coil3.request.crossfade
import org.mlm.mages.matrix.ProfileCard
import org.mlm.mages.ui.ActionAvailabilityUi
import org.mlm.mages.ui.ActionPresentationUi
import org.mlm.mages.ui.components.core.Avatar
import org.mlm.mages.ui.animation.LocalReduceMotion
import org.mlm.mages.ui.theme.AppColors
import org.mlm.mages.ui.theme.Sizes
import org.mlm.mages.ui.theme.Spacing
import org.jetbrains.compose.resources.pluralStringResource
import org.jetbrains.compose.resources.stringResource
import kotlinx.coroutines.launch
import org.mlm.mages.nav.matrixToUserLink
import org.mlm.mages.platform.ShareContent
import org.mlm.mages.platform.ShareOutcome
import org.mlm.mages.platform.rememberShareHandler
import org.mlm.mages.ui.components.snackbar.SnackbarManager
import org.mlm.mages.ui.components.core.FormattedBodyText

@Composable
fun MemberActionsSheet(
    member: MemberSummary,
    onDismiss: () -> Unit,
    onStartDm: () -> Unit,
    onKick: (reason: String?) -> Unit,
    onBan: (reason: String?) -> Unit,
    onUnban: (reason: String?) -> Unit,
    onIgnore: () -> Unit,
    onVerify: (() -> Unit)? = null,
    onAvatarClick: (() -> Unit)? = null,
    verified: Boolean = false,
    dmAction: ActionAvailabilityUi = ActionAvailabilityUi.Enabled,
    kickAction: ActionAvailabilityUi = ActionAvailabilityUi.Enabled,
    banAction: ActionAvailabilityUi = ActionAvailabilityUi.Enabled,
    unbanAction: ActionAvailabilityUi = ActionAvailabilityUi.Enabled,
    isBanned: Boolean = false
) {
    val canModerate = kickAction.presentation != ActionPresentationUi.Hidden || 
                      banAction.presentation != ActionPresentationUi.Hidden ||
                      (isBanned && unbanAction.presentation != ActionPresentationUi.Hidden)
    
    var showKickDialog by remember { mutableStateOf(false) }
    var showBanDialog by remember { mutableStateOf(false) }
    var reason by remember { mutableStateOf("") }

    val service: MatrixService = koinInject()
    var sharedRoomCount by remember(member.userId) { mutableStateOf<Int?>(null) }
    LaunchedEffect(member.userId) {
        sharedRoomCount = runCatching {
            service.portOrNull?.mutualRooms(member.userId)?.count?.toInt()
        }.getOrNull()
    }

    var profileCard by remember(member.userId) { mutableStateOf<ProfileCard?>(null) }
    LaunchedEffect(member.userId) {
        profileCard = runCatching { service.portOrNull?.profileCard(member.userId) }
            .onFailure { Logger.w(it) { "Member profile fetch failed for ${member.userId}" } }
            .getOrNull()
    }

    var devices by remember(member.userId) { mutableStateOf<List<DeviceSummary>?>(null) }
    var devicesLoading by remember(member.userId) { mutableStateOf(false) }
    var devicesFailed by remember(member.userId) { mutableStateOf(false) }
    var showDevices by remember(member.userId) { mutableStateOf(false) }
    LaunchedEffect(showDevices, member.userId) {
        if (showDevices && devices == null && !devicesLoading) {
            devicesLoading = true
            devicesFailed = false
            runCatching { service.listDevicesOf(member.userId).getOrThrow() }
                .onSuccess { devices = it }
                .onFailure {
                    Logger.w(it) { "Device list fetch failed for ${member.userId}" }
                    devicesFailed = true
                }
            devicesLoading = false
        }
    }

    val reduceMotion = LocalReduceMotion.current
    // The sheet's Expanded anchor is the screen height minus the sheet's measured
    // height, so every content change re-anchors the sheet: while it is animating
    // open that restart shows as the sheet growing and shrinking, and afterwards it
    // snaps to the new height. The details therefore wait for the sheet to settle at
    // Expanded, and expand vertically so the sheet follows them one frame at a time
    // instead of jumping.
    val detailEnter: EnterTransition = if (reduceMotion) {
        EnterTransition.None
    } else {
        fadeIn() + expandVertically()
    }
    val detailExit: ExitTransition = if (reduceMotion) ExitTransition.None else fadeOut() + shrinkVertically()
    val sheetState = rememberBottomSheetState(
        initialValue = SheetValue.Hidden,
        enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded),
    )
    var detailsReady by remember { mutableStateOf(false) }
    LaunchedEffect(sheetState.currentValue) {
        if (sheetState.currentValue == SheetValue.Expanded) detailsReady = true
    }
    val scope = rememberCoroutineScope()
    val shareHandler = rememberShareHandler()
    val snackbarManager: SnackbarManager = koinInject()
    val copiedLabel = stringResource(Res.string.copied_to_clipboard)
    val shareFailedLabel = stringResource(Res.string.share_failed)
    val profileLink = remember(member.userId) { matrixToUserLink(member.userId) }

    // Banner: the picture fades into the sheet so the header stays readable, and
    // it takes over the top edge from the drag handle while it is shown.
    val bannerMxc = profileCard?.bannerUrl?.takeIf { it.startsWith("mxc://") }
    var bannerPath by remember(bannerMxc) { mutableStateOf<String?>(null) }
    LaunchedEffect(bannerMxc) {
        bannerPath = bannerMxc?.let {
            runCatching { service.avatars.resolve(it, px = 512, crop = false) }.getOrNull()
        }
    }
    val shownBanner = bannerPath
    val seedColor = remember(profileCard?.colorScheme?.color) {
        profileCard?.colorScheme?.color?.let(::parseHexColor)
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        dragHandle = if (shownBanner == null) {
            { BottomSheetDefaults.DragHandle() }
        } else {
            null
        },
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(bottom = Spacing.xxl)
        ) {
            AnimatedVisibility(
                visible = detailsReady && shownBanner != null,
                enter = detailEnter,
                exit = detailExit,
            ) {
                if (shownBanner != null) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(96.dp)
                    ) {
                        AsyncImage(
                            model = ImageRequest.Builder(LocalPlatformContext.current)
                                .data(shownBanner)
                                .crossfade(true)
                                .build(),
                            contentDescription = stringResource(Res.string.profile_banner),
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.fillMaxSize(),
                        )
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .background(
                                    Brush.verticalGradient(
                                        listOf(Color.Transparent, MaterialTheme.colorScheme.surfaceContainerLow)
                                    )
                                )
                        )
                        // A scrim keeps the grabber readable over any picture.
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(48.dp)
                                .background(
                                    Brush.verticalGradient(
                                        listOf(Color.Black.copy(alpha = 0.35f), Color.Transparent)
                                    )
                                )
                        )
                        Box(
                            modifier = Modifier
                                .align(Alignment.TopCenter)
                                .padding(top = 10.dp)
                                .width(36.dp)
                                .height(4.dp)
                                .background(Color.White.copy(alpha = 0.9f), CircleShape)
                        )
                    }
                }
            }

            // Member header
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .then(
                        if (seedColor != null && shownBanner == null) {
                            Modifier.background(
                                Brush.verticalGradient(
                                    listOf(
                                        seedColor.copy(alpha = 0.22f),
                                        MaterialTheme.colorScheme.surfaceContainerLow,
                                    )
                                )
                            )
                        } else {
                            Modifier
                        }
                    )
                    .padding(Spacing.lg),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Avatar(
                    name = member.displayName ?: member.userId,
                    avatarPath = member.avatarUrl,
                    size = Sizes.avatarMedium,
                    colorKey = member.userId,
                    onClick = if (member.avatarUrl.isNullOrBlank()) null else onAvatarClick
                )
                Spacer(Modifier.width(Spacing.md))
                Column(Modifier.weight(1f)) {
                    Text(
                        member.displayName ?: member.userId,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    val pronouns = profileCard?.pronouns?.takeIf { it.isNotEmpty() }
                        ?.joinToString(", ")
                        ?.takeIf { it.isNotBlank() }
                    AnimatedVisibility(
                        visible = detailsReady && pronouns != null,
                        enter = detailEnter,
                        exit = detailExit,
                    ) {
                        if (pronouns != null) {
                            Text(
                                pronouns,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                    Text(
                        member.userId,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    val statusEmoji = profileCard?.statusEmoji?.takeIf { it.isNotBlank() }
                        ?: member.statusEmoji?.takeIf { it.isNotBlank() }
                    val statusText = profileCard?.statusText?.takeIf { it.isNotBlank() }
                        ?: member.statusText?.takeIf { it.isNotBlank() }
                    val statusLine = listOfNotNull(statusEmoji, statusText).joinToString(" ")
                    AnimatedVisibility(
                        visible = detailsReady && statusLine.isNotBlank(),
                        enter = detailEnter,
                        exit = detailExit,
                    ) {
                        if (statusLine.isNotBlank()) {
                            Text(
                                statusLine,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.primary,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                    if (member.callJoinedTsMs != null) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(
                                painterResource(Res.drawable.ic_call),
                                contentDescription = null,
                                modifier = Modifier.size(14.dp),
                                tint = MaterialTheme.colorScheme.primary
                            )
                            Spacer(Modifier.width(4.dp))
                            Text(
                                stringResource(Res.string.in_call_chip),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.primary
                            )
                        }
                    }
                    val sharedCount = sharedRoomCount?.takeIf { it > 0 }
                    AnimatedVisibility(
                        visible = detailsReady && sharedCount != null,
                        enter = detailEnter,
                        exit = detailExit,
                    ) {
                        if (sharedCount != null) {
                            Text(
                                pluralStringResource(
                                    Res.plurals.shared_rooms_count,
                                    sharedCount,
                                    sharedCount,
                                ),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            }

            val bio = profileCard?.bio?.takeIf { it.isNotBlank() }
            val bioHtml = profileCard?.bioHtml?.takeIf { it.isNotBlank() }
            AnimatedVisibility(
                visible = detailsReady && bio != null,
                enter = detailEnter,
                exit = detailExit,
            ) {
                if (bio != null) {
                    Surface(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = Spacing.lg, vertical = Spacing.sm),
                        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f),
                        shape = MaterialTheme.shapes.medium,
                    ) {
                        FormattedBodyText(
                            formattedBody = bioHtml,
                            fallbackBody = bio,
                            modifier = Modifier.padding(Spacing.md),
                            style = MaterialTheme.typography.bodyMedium,
                            maxLines = 6,
                            overflow = TextOverflow.Ellipsis,
                            useMessageFontSize = false,
                        )
                    }
                }
            }


            HorizontalDivider()

            // Actions
            if (dmAction.presentation != ActionPresentationUi.Hidden) {
                ActionItem(
                    icon = painterResource(Res.drawable.ic_chat),
                    title = stringResource(Res.string.send_direct_message),
                    subtitle = if (dmAction.presentation == ActionPresentationUi.Disabled) {
                        dmAction.reason
                    } else {
                        null
                    },
                    enabled = dmAction.isEnabled,
                    onClick = { onStartDm(); onDismiss() }
                )
            }

            if (onVerify != null) {
                ActionItem(
                    icon = painterResource(Res.drawable.ic_verified_user_filled),
                    title = stringResource(Res.string.verify_user),
                    subtitle = stringResource(Res.string.start_an_emoji_verification_with_them),
                    onClick = { onVerify(); onDismiss() }
                )
            } else if (verified) {
                ListItem(
                    headlineContent = { Text(stringResource(Res.string.verified), color = AppColors.Verified) },
                    leadingContent = { Icon(painterResource(Res.drawable.ic_verified_user_filled), null, tint = AppColors.Verified) }
                )
            }

            if (profileLink != null) {
                ActionItem(
                    icon = painterResource(Res.drawable.ic_share),
                    title = stringResource(Res.string.share_profile),
                    subtitle = profileLink,
                    onClick = {
                        val link = profileLink
                        scope.launch {
                            when (shareHandler(ShareContent(text = link))) {
                                ShareOutcome.Shared -> Unit
                                ShareOutcome.Copied -> snackbarManager.show(copiedLabel)
                                ShareOutcome.Failed -> snackbarManager.showError(shareFailedLabel)
                            }
                        }
                    }
                )
            }

            ActionItem(
                icon = painterResource(Res.drawable.ic_block),
                title = stringResource(Res.string.ignore_user),
                subtitle = stringResource(Res.string.hide_their_messages_everywhere),
                onClick = { onIgnore(); onDismiss() }
            )

            AnimatedVisibility(
                visible = detailsReady && canModerate,
                enter = detailEnter,
                exit = detailExit,
            ) {
                Column {
                        HorizontalDivider(Modifier.padding(vertical = Spacing.sm))

                        Text(
                            stringResource(Res.string.moderation),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = Spacing.lg, vertical = Spacing.sm)
                        )

                        if (isBanned) {
                            ActionItem(
                                icon = painterResource(Res.drawable.ic_cancel),
                                title = stringResource(Res.string.unban_user),
                                subtitle = unbanAction.takeIf { it.presentation == ActionPresentationUi.Disabled }?.reason ?: stringResource(Res.string.allow_them_to_rejoin),
                                enabled = unbanAction.isEnabled,
                                onClick = { onUnban(null); onDismiss() }
                            )
                        } else {
                            if (kickAction.presentation != ActionPresentationUi.Hidden) {
                                ActionItem(
                                    icon = painterResource(Res.drawable.ic_exit_to_app),
                                    title = stringResource(Res.string.remove_from_room),
                                    subtitle = kickAction.takeIf { it.presentation == ActionPresentationUi.Disabled }?.reason ?: stringResource(Res.string.kick_user_from_this_room),
                                    enabled = kickAction.isEnabled,
                                    tint = MaterialTheme.colorScheme.error,
                                    onClick = { showKickDialog = true }
                                )
                            }

                            if (banAction.presentation != ActionPresentationUi.Hidden) {
                                ActionItem(
                                    icon = painterResource(Res.drawable.ic_block),
                                    title = stringResource(Res.string.ban_from_room),
                                    subtitle = banAction.takeIf { it.presentation == ActionPresentationUi.Disabled }?.reason ?: stringResource(Res.string.permanently_remove_and_prevent_rejoining),
                                    enabled = banAction.isEnabled,
                                    tint = MaterialTheme.colorScheme.error,
                                    onClick = { showBanDialog = true }
                                )
                            }
                        }
                }
            }

            HorizontalDivider(Modifier.padding(vertical = Spacing.sm))
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { showDevices = !showDevices }
                    .padding(horizontal = Spacing.lg, vertical = Spacing.md),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    painterResource(Res.drawable.ic_devices),
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(Modifier.width(Spacing.md))
                Text(
                    stringResource(Res.string.devices),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Medium,
                    modifier = Modifier.weight(1f)
                )
                val loadedDevices = devices
                if (loadedDevices != null) {
                    Text(
                        loadedDevices.size.toString(),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(Modifier.width(Spacing.sm))
                }
                if (devicesLoading) {
                    CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                    Spacer(Modifier.width(Spacing.sm))
                }
                Icon(
                    painterResource(
                        if (showDevices) Res.drawable.ic_expand_less else Res.drawable.ic_expand_more
                    ),
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            AnimatedVisibility(
                visible = showDevices && (devices != null || devicesFailed),
                enter = detailEnter,
                exit = detailExit,
            ) {
                val deviceList = devices.orEmpty()
                if (devicesFailed) {
                    Text(
                        stringResource(Res.string.device_list_failed),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.padding(horizontal = Spacing.lg, vertical = Spacing.sm)
                    )
                } else if (deviceList.isEmpty()) {
                    Text(
                        stringResource(Res.string.no_devices_found),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = Spacing.lg, vertical = Spacing.sm)
                    )
                } else {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 300.dp)
                            .verticalScroll(rememberScrollState())
                            .padding(horizontal = Spacing.lg, vertical = Spacing.sm),
                        verticalArrangement = Arrangement.spacedBy(Spacing.xs)
                    ) {
                        deviceList.forEach { device ->
                            MemberDeviceRow(device)
                        }
                    }
                }
            }
        }
    }

    // Kick confirmation dialog
    if (showKickDialog) {
        ConfirmModerationDialog(
            title = stringResource(Res.string.remove_user_named, member.displayName ?: member.userId),
            message = stringResource(Res.string.they_will_be_removed_from_this_room_but_can_rejoin_if_invited),
            reasonValue = reason,
            onReasonChange = { reason = it },
            onConfirm = {
                onKick(reason.ifBlank { null })
                onDismiss()
            },
            onDismiss = { showKickDialog = false }
        )
    }

    // Ban confirmation dialog
    if (showBanDialog) {
        ConfirmModerationDialog(
            title = stringResource(Res.string.ban_user_named, member.displayName ?: member.userId),
            message = stringResource(Res.string.they_will_be_removed_and_won_t_be_able_to_rejoin_unless_unbanned),
            reasonValue = reason,
            onReasonChange = { reason = it },
            isDestructive = true,
            onConfirm = {
                onBan(reason.ifBlank { null })
                onDismiss()
            },
            onDismiss = { showBanDialog = false }
        )
    }
}

@Composable
private fun MemberDeviceRow(device: DeviceSummary) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp)
    ) {
        Icon(
            painterResource(
                if (device.verified) Res.drawable.ic_verified_user_filled else Res.drawable.ic_smartphone
            ),
            contentDescription = null,
            tint = if (device.verified) {
                AppColors.Verified
            } else {
                MaterialTheme.colorScheme.onSurfaceVariant
            },
            modifier = Modifier.size(20.dp)
        )
        Spacer(Modifier.width(Spacing.md))
        Column(Modifier.weight(1f)) {
            Text(
                device.label,
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                device.deviceId,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            if (device.signingKeyChanged) {
                Text(
                    stringResource(Res.string.signing_key_changed),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error
                )
            }
        }
        if (device.isOwn) {
            Surface(
                color = MaterialTheme.colorScheme.primaryContainer,
                shape = MaterialTheme.shapes.small
            ) {
                Text(
                    stringResource(Res.string.this_device),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                    modifier = Modifier.padding(horizontal = 4.dp, vertical = 2.dp),
                )
            }
        }
    }
}

@Composable
private fun ActionItem(
    icon: Painter,
    title: String,
    subtitle: String? = null,
    tint: Color = MaterialTheme.colorScheme.onSurface,
    enabled: Boolean = true,
    onClick: () -> Unit
) {
    val resolvedTint =
        if (enabled) tint else MaterialTheme.colorScheme.onSurfaceVariant

    ListItem(
        headlineContent = { Text(title, color = resolvedTint) },
        supportingContent = subtitle?.let {
            {
                Text(
                    text = it,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        },
        leadingContent = { Icon(icon, null, tint = resolvedTint) },
        modifier = Modifier
            .alpha(if (enabled) 1f else 0.6f)
            .clickable(enabled = enabled) { onClick() }
    )
}

@Composable
private fun ConfirmModerationDialog(
    title: String,
    message: String,
    reasonValue: String,
    onReasonChange: (String) -> Unit,
    isDestructive: Boolean = false,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(Spacing.md)) {
                Text(message)
                OutlinedTextField(
                    value = reasonValue,
                    onValueChange = onReasonChange,
                    label = { Text(stringResource(Res.string.reason_optional)) },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true
                )
            }
        },
        confirmButton = {
            Button(
                onClick = onConfirm,
                colors = if (isDestructive)
                    ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error)
                else ButtonDefaults.buttonColors()
            ) {
                Text(stringResource(Res.string.confirm))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(Res.string.cancel))
            }
        }
    )
}

/** Parses `#rrggbb` from a profile colour field, ignoring anything malformed. */
private fun parseHexColor(raw: String): Color? {
    val hex = raw.trim().removePrefix("#")
    val value = when (hex.length) {
        3 -> hex.map { "$it$it" }.joinToString("")
        6 -> hex
        else -> return null
    }.toLongOrNull(16) ?: return null
    return Color((0xFF000000L or value).toInt())
}

