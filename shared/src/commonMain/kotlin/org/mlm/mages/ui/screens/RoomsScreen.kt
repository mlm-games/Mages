package org.mlm.mages.ui.screens

import org.jetbrains.compose.resources.painterResource
import androidx.compose.animation.*
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.mlmgames.settings.core.SettingsRepository
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.datetime.toLocalDateTime
import org.koin.compose.koinInject
import org.koin.compose.viewmodel.koinViewModel
import org.mlm.mages.settings.AppSettings
import org.mlm.mages.settings.ComposerDrafts
import org.mlm.mages.settings.RoomSwipeAction
import org.mlm.mages.matrix.allowsMediaPreviews
import org.mlm.mages.ui.util.dragToScrollIfEnabled
import org.mlm.mages.RoomSummary
import org.mlm.mages.ui.RoomTypeFilter
import org.mlm.mages.ui.components.common.RoomListItem
import org.mlm.mages.ui.components.core.EmptyState
import org.mlm.mages.ui.components.core.SectionHeader
import org.mlm.mages.ui.components.core.ShimmerList
import org.mlm.mages.ui.components.core.StatusBanner
import org.mlm.mages.ui.components.core.BannerType
import org.mlm.mages.ui.components.sheets.RoomActionsSheet
import org.mlm.mages.ui.theme.Spacing
import org.mlm.mages.ui.theme.Limits
import org.mlm.mages.ui.viewmodel.RoomsViewModel
import org.jetbrains.compose.resources.stringResource
import org.jetbrains.compose.resources.StringResource
import mages.shared.generated.resources.*
import org.mlm.mages.ui.components.common.InviteListItem
import org.mlm.mages.ui.components.common.SwipeActionRow
import org.mlm.mages.ui.components.dialogs.ConfirmationDialog

private fun formatScheduledTime(ms: Long): String =
    kotlinx.datetime.Instant.fromEpochMilliseconds(ms)
        .toLocalDateTime(kotlinx.datetime.TimeZone.currentSystemDefault())
        .toString()
        .replace('T', ' ')
        .take(16)

@Composable
fun RoomsScreen(
    viewModel: RoomsViewModel = koinViewModel(),
    onOpenSecurity: () -> Unit,
    onOpenStartChat: () -> Unit,
    onOpenSpaces: () -> Unit,
    onOpenSearch: () -> Unit,
    onOpenAccountSwitcher: () -> Unit,
    onOpenJoinPreview: (String, Boolean) -> Unit,
) {
    val state by viewModel.state.collectAsState()
    val settingsRepository: SettingsRepository<AppSettings> = koinInject()
    val settings by settingsRepository.flow.collectAsState(initial = AppSettings())
    val drafts = remember(settings.roomDraftsJson) { ComposerDrafts.previewByRoom(settings.roomDraftsJson) }
    val listState = rememberLazyListState()
    val scope = rememberCoroutineScope()

    var selectedRoom by remember { mutableStateOf<Pair<String, String>?>(null) }
    var showLeaveConfirm by remember { mutableStateOf(false) }

    val hasAnyRooms = if (state.typeFilter == RoomTypeFilter.SendLater) {
        state.scheduledMessages.isNotEmpty()
    } else {
        state.favouriteItems.isNotEmpty() ||
            state.normalItems.isNotEmpty() ||
            state.lowPriorityItems.isNotEmpty() ||
            state.inviteItems.isNotEmpty()
    }



    val isInvitesFilter = state.typeFilter == RoomTypeFilter.Invites

    val firstFavouriteId = state.favouriteItems.firstOrNull()?.roomId
    val firstNormalId = state.normalItems.firstOrNull()?.roomId


    LaunchedEffect(listState) {
        snapshotFlow {
            val visible = listState.layoutInfo.visibleItemsInfo
            if (visible.isEmpty()) IntRange.EMPTY else visible.first().index..visible.last().index
        }
            .distinctUntilChanged()
            .collect { range ->
                if (!range.isEmpty()) viewModel.updateVisibleRange(range, 60)
            }
    }

    val showScrollToTopFab by remember(listState, state) {
        derivedStateOf {
            listState.firstVisibleItemIndex > 2 &&
                    (state.favouriteItems.firstOrNull()?.let { (state.unread[it.roomId] ?: 0) > 0 } == true ||
                            state.normalItems.firstOrNull()?.let { (state.unread[it.roomId] ?: 0) > 0 } == true)
        }
    }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.surfaceContainer,
        topBar = {
            if (state.selectionMode) {
                RoomSelectionTopBar(
                    selectedCount = state.selectedRoomIds.size,
                    onClose = viewModel::clearRoomSelection,
                    onMarkRead = viewModel::bulkMarkRead,
                    onMarkUnread = viewModel::bulkMarkUnread,
                    onFavourite = { viewModel.bulkSetFavourite(true) },
                    onUnfavourite = { viewModel.bulkSetFavourite(false) },
                    onLowPriority = { viewModel.bulkSetLowPriority(true) },
                    onRemoveLowPriority = { viewModel.bulkSetLowPriority(false) },
                    onMute = { viewModel.bulkSetMuted(true) },
                    onUnmute = { viewModel.bulkSetMuted(false) },
                    onSelectAll = viewModel::selectAllVisibleRooms,
                    onLeave = { showLeaveConfirm = true },
                )
            } else {
                RoomsTopBar(
                    searchQuery = state.roomSearchQuery,
                    unreadOnly = state.unreadOnly,
                    typeFilter = state.typeFilter,
                    onSearchChange = viewModel::setSearchQuery,
                    onToggleUnreadOnly = viewModel::toggleUnreadOnly,
                    onSetTypeFilter = viewModel::setTypeFilter,
                    unreadChatCount = state.unreadChatCount,
                    unreadFavouritesCount = state.unreadFavouritesCount,
                    unreadGroupsCount = state.unreadGroupsCount,
                    unreadDmsCount = state.unreadDmsCount,
                    spacesUnreadCount = state.spacesUnreadCount,
                    totalUnreadCount = state.totalUnreadCount,
                    showTotalUnreadBadge = settings.showTotalUnreadBadge,
                    scheduledCount = state.scheduledMessages.size,
                    showSwitchAccountButton = settings.showSwitchAccountButton,
                    onOpenSpaces = onOpenSpaces,
                    onOpenSecurity = onOpenSecurity,
                    onOpenStartChat = onOpenStartChat,
                    inviteCount = state.inviteItems.size,
                    onOpenSearch = onOpenSearch,
                    onOpenAccountSwitcher = onOpenAccountSwitcher,
                )
            }
        },
        floatingActionButton = {
            AnimatedVisibility(
                visible = showScrollToTopFab,
                enter = scaleIn() + fadeIn(),
                exit = scaleOut() + fadeOut()
            ) {
                ExtendedFloatingActionButton(
                    onClick = { scope.launch { listState.animateScrollToItem(0) } },
                    containerColor = MaterialTheme.colorScheme.primaryContainer,
                    contentColor = MaterialTheme.colorScheme.onPrimaryContainer
                ) {
                    Icon(painterResource(Res.drawable.ic_keyboard_arrow_up), stringResource(Res.string.scroll_to_top))
                    Spacer(Modifier.width(8.dp))
                    Text(stringResource(Res.string.new_activity))
                }
            }
        }
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .screenContentSurface(innerPadding)
        ) {
        StatusBanner(
            message = state.offlineBanner?.let { stringResource(it) },
            type = BannerType.OFFLINE
        )
        if (state.offlineBanner == null) {
            StatusBanner(message = state.syncBanner, type = BannerType.LOADING)
        }
        AnimatedVisibility(visible = state.isLoading) {
            LinearWavyProgressIndicator(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = ScreenContentRadius),
            )
        }
        val listModifier = Modifier
            .fillMaxSize()
            .weight(1f)
        when {
            state.isLoading && state.allItems.isEmpty() -> {
                ShimmerList(modifier = listModifier)
            }

            !hasAnyRooms && state.offlineBanner != null -> {
                EmptyState(
                    icon = painterResource(Res.drawable.ic_cloud_off),
                    title = state.offlineBanner?.let { stringResource(it) } ?: stringResource(Res.string.offline),
                    subtitle = stringResource(Res.string.connect_to_internet),
                    modifier = Modifier,
                    action = {
                        Button(onClick = viewModel::refresh) {
                            Icon(painterResource(Res.drawable.ic_refresh), null)
                            Spacer(Modifier.width(Spacing.sm))
                            Text(stringResource(Res.string.retry))
                        }
                    }
                )
            }

            !hasAnyRooms && state.allItems.isNotEmpty() &&
                    state.typeFilter != RoomTypeFilter.SendLater &&
                    settings.hideSpaceRoomsInRoomList &&
                    state.roomSearchQuery.isBlank() &&
                    !state.unreadOnly &&
                    state.typeFilter == RoomTypeFilter.All -> {
                EmptyState(
                    icon = painterResource(Res.drawable.ic_workspaces),
                    title = stringResource(Res.string.rooms_hidden_in_spaces),
                    subtitle = stringResource(Res.string.rooms_hidden_in_spaces_subtitle),
                    modifier = Modifier,
                    action = {
                        Button(onClick = onOpenSpaces) {
                            Icon(painterResource(Res.drawable.ic_workspaces), null)
                            Spacer(Modifier.width(Spacing.sm))
                            Text(stringResource(Res.string.spaces))
                        }
                    }
                )
            }

            !hasAnyRooms -> {
                EmptyState(
                    icon = painterResource(Res.drawable.ic_meeting_room),
                    title = stringResource(Res.string.no_rooms_found),
                    subtitle = if (state.roomSearchQuery.isBlank())
                        stringResource(Res.string.join_a_room)
                    else
                        stringResource(Res.string.no_rooms_match, state.roomSearchQuery),
                    modifier = Modifier,
                    action = if (state.roomSearchQuery.isBlank()) {
                        {
                            Button(onClick = onOpenStartChat) {
                                Icon(painterResource(Res.drawable.ic_search), null)
                                Spacer(Modifier.width(Spacing.sm))
                                Text(stringResource(Res.string.discover_rooms))
                            }
                        }
                    } else null
                )
            }

            else -> {
                LazyColumn(
                    state = listState,
                    modifier = listModifier.dragToScrollIfEnabled(listState),
                    contentPadding = PaddingValues(vertical = 8.dp)
                ) {
                    if (state.typeFilter == RoomTypeFilter.SendLater) {
                        item(key = "header_send_later") {
                            SectionHeader(
                                title = stringResource(Res.string.send_later),
                                count = state.scheduledMessages.size,
                                icon = painterResource(Res.drawable.ic_schedule),
                            )
                        }
                        items(state.scheduledMessages, key = { it.delayId }) { scheduled ->
                            ListItem(
                                modifier = Modifier.clickable {
                                    viewModel.openScheduledRoom(
                                        scheduled.roomId,
                                        state.allItems.firstOrNull { it.roomId == scheduled.roomId }?.name.orEmpty(),
                                    )
                                },
                                headlineContent = { Text(scheduled.body, maxLines = 2) },
                                supportingContent = {
                                    Text(
                                        listOfNotNull(
                                            state.allItems.firstOrNull { it.roomId == scheduled.roomId }?.name,
                                            formatScheduledTime(scheduled.sendAtMs),
                                        ).joinToString(" · ")
                                    )
                                },
                                trailingContent = {
                                    IconButton(onClick = { viewModel.cancelScheduled(scheduled.delayId) }) {
                                        Icon(painterResource(Res.drawable.ic_close), stringResource(Res.string.cancel))
                                    }
                                },
                            )
                            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                        }
                    } else {
                    if (state.favouriteItems.isNotEmpty()) {
                        item(key = "header_favourites") {
                            SectionHeader(
                                title = stringResource(Res.string.favourites),
                                count = state.favouriteItems.size,
                                icon = painterResource(Res.drawable.ic_star)
                            )
                        }
                        itemsIndexed(
                            state.favouriteItems,
                            key = { _, item -> "fav_${item.roomId}" }
                        ) { index, item ->
                            if (index > 0) {
                                HorizontalDivider(
                                    modifier = Modifier.padding(horizontal = Spacing.lg),
                                    color = MaterialTheme.colorScheme.outlineVariant
                                )
                            }
                            val resolved = state.roomAvatarPath[item.roomId]
                            SwipeActionRow(
                                swipeRightAction = if (state.selectionMode) RoomSwipeAction.Nothing else settings.swipeRightAction,
                                swipeLeftAction = if (state.selectionMode) RoomSwipeAction.Nothing else settings.swipeLeftAction,
                                onAction = { viewModel.onListSwipeAction(it, item.roomId) }
                            ) {
                                RoomListItem(
                                    item = item.copy(avatarUrl = resolved),
                                    onClick = {
                                        if (state.selectionMode) viewModel.toggleRoomSelection(item.roomId)
                                        else viewModel.openRoom(RoomSummary(item.roomId, item.name))
                                    },
                                    onLongClick = if (state.selectionMode) {
                                        null
                                    } else {
                                        { selectedRoom = item.name to item.roomId }
                                    },
                                    selectionMode = state.selectionMode,
                                    selected = item.roomId in state.selectedRoomIds,
                                    showSilentUnreadCount = settings.showSilentUnreadCount,
                                    draft = drafts[item.roomId],
                                    allowMediaPreviews = settings.mediaPreviews.allowsMediaPreviews(item.isDm)
                                )
                            }
                        }
                    }

                    if (state.normalItems.isNotEmpty()) {
                        if (state.favouriteItems.isNotEmpty()) {
                            item(key = "header_rooms") {
                                SectionHeader(
                                    title = stringResource(Res.string.rooms),
                                    count = state.normalItems.size,
                                    icon = painterResource(Res.drawable.ic_chat_bubble)
                                )
                            }
                        }
                        itemsIndexed(
                            state.normalItems,
                            key = { _, item -> "room_${item.roomId}" }
                        ) { index, item ->
                            if (index > 0) {
                                HorizontalDivider(
                                    modifier = Modifier.padding(horizontal = Spacing.lg),
                                    color = MaterialTheme.colorScheme.outlineVariant
                                )
                            }
                            val resolved = state.roomAvatarPath[item.roomId]
                            SwipeActionRow(
                                swipeRightAction = if (state.selectionMode) RoomSwipeAction.Nothing else settings.swipeRightAction,
                                swipeLeftAction = if (state.selectionMode) RoomSwipeAction.Nothing else settings.swipeLeftAction,
                                onAction = { viewModel.onListSwipeAction(it, item.roomId) }
                            ) {
                                RoomListItem(
                                    item = item.copy(avatarUrl = resolved),
                                    onClick = {
                                        if (state.selectionMode) viewModel.toggleRoomSelection(item.roomId)
                                        else viewModel.openRoom(RoomSummary(item.roomId, item.name))
                                    },
                                    onLongClick = if (state.selectionMode) {
                                        null
                                    } else {
                                        { selectedRoom = item.name to item.roomId }
                                    },
                                    selectionMode = state.selectionMode,
                                    selected = item.roomId in state.selectedRoomIds,
                                    showSilentUnreadCount = settings.showSilentUnreadCount,
                                    draft = drafts[item.roomId],
                                    allowMediaPreviews = settings.mediaPreviews.allowsMediaPreviews(item.isDm)
                                )
                            }
                        }
                    }

                    if (state.lowPriorityItems.isNotEmpty()) {
                        item(key = "header_low_priority") {
                            SectionHeader(
                                title = stringResource(Res.string.low_priority),
                                count = state.lowPriorityItems.size,
                                icon = painterResource(Res.drawable.ic_arrow_downward)
                            )
                        }
                        itemsIndexed(
                            state.lowPriorityItems,
                            key = { _, item -> "low_${item.roomId}" }
                        ) { index, item ->
                            if (index > 0) {
                                HorizontalDivider(
                                    modifier = Modifier.padding(horizontal = Spacing.lg),
                                    color = MaterialTheme.colorScheme.outlineVariant
                                )
                            }
                            val resolved = state.roomAvatarPath[item.roomId]
                            SwipeActionRow(
                                swipeRightAction = if (state.selectionMode) RoomSwipeAction.Nothing else settings.swipeRightAction,
                                swipeLeftAction = if (state.selectionMode) RoomSwipeAction.Nothing else settings.swipeLeftAction,
                                onAction = { viewModel.onListSwipeAction(it, item.roomId) },
                                modifier = Modifier.alpha(0.6f)
                            ) {
                                RoomListItem(
                                    item = item.copy(avatarUrl = resolved),
                                    onClick = {
                                        if (state.selectionMode) viewModel.toggleRoomSelection(item.roomId)
                                        else viewModel.openRoom(RoomSummary(item.roomId, item.name))
                                    },
                                    onLongClick = if (state.selectionMode) {
                                        null
                                    } else {
                                        { selectedRoom = item.name to item.roomId }
                                    },
                                    selectionMode = state.selectionMode,
                                    selected = item.roomId in state.selectedRoomIds,
                                    showSilentUnreadCount = settings.showSilentUnreadCount,
                                    draft = drafts[item.roomId],
                                    allowMediaPreviews = settings.mediaPreviews.allowsMediaPreviews(item.isDm)
                                )
                            }
                        }
                    }

                    if (state.inviteItems.isNotEmpty()) {
                        item(key = "header_invites") {
                            SectionHeader(
                                title = stringResource(Res.string.invites),
                                count = state.inviteItems.size,
                                icon = painterResource(Res.drawable.ic_mail)
                            )
                        }
                        itemsIndexed(
                            state.inviteItems,
                            key = { _, item -> "invite_${item.roomId}" }
                        ) { index, item ->
                            if (index > 0) {
                                HorizontalDivider(
                                    modifier = Modifier.padding(horizontal = Spacing.lg),
                                    color = MaterialTheme.colorScheme.outlineVariant
                                )
                            }
                            InviteListItem(
                                item = item,
                                onClick = { onOpenJoinPreview(item.roomId, item.isSpace) }
                            )
                        }
                    }
                    }
                }
            }
        }
    }
    }

    selectedRoom?.let { (name, roomId) ->
        RoomActionsSheet(
            roomName = name,
            roomId = roomId,
            isFavourite = roomId in state.favourites,
            isLowPriority = roomId in state.lowPriority,
            onDismiss = { selectedRoom = null },
            onMarkRead = { viewModel.markRead(roomId) },
            onToggleFavourite = { viewModel.toggleFavourite(roomId, roomId in state.favourites) },
            onToggleLowPriority = { viewModel.toggleLowPriority(roomId, roomId in state.lowPriority) },
            onSelect = { viewModel.startRoomSelection(roomId) },
        )
    }

    if (showLeaveConfirm) {
        ConfirmationDialog(
            title = stringResource(Res.string.leave_rooms_confirm_title),
            message = stringResource(Res.string.leave_rooms_warning),
            confirmText = stringResource(Res.string.leave),
            isDestructive = true,
            onConfirm = {
                showLeaveConfirm = false
                viewModel.bulkLeaveRooms()
            },
            onDismiss = { showLeaveConfirm = false },
        )
    }
}

@Composable
private fun RoomSelectionTopBar(
    selectedCount: Int,
    onClose: () -> Unit,
    onMarkRead: () -> Unit,
    onMarkUnread: () -> Unit,
    onFavourite: () -> Unit,
    onUnfavourite: () -> Unit,
    onLowPriority: () -> Unit,
    onRemoveLowPriority: () -> Unit,
    onMute: () -> Unit,
    onUnmute: () -> Unit,
    onSelectAll: () -> Unit,
    onLeave: () -> Unit,
) {
    var menuExpanded by remember { mutableStateOf(false) }

    @Composable
    fun menuItem(icon: Painter, label: String, onClick: () -> Unit) {
        DropdownMenuItem(
            text = { Text(label) },
            leadingIcon = { Icon(icon, contentDescription = null) },
            onClick = {
                menuExpanded = false
                onClick()
            },
        )
    }

    TopAppBar(
        title = {
            Text(
                stringResource(Res.string.selected_count, selectedCount),
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        },
        navigationIcon = {
            IconButton(onClick = onClose) {
                Icon(painterResource(Res.drawable.ic_close), stringResource(Res.string.close))
            }
        },
        actions = {
            IconButton(onClick = onMarkRead) {
                Icon(painterResource(Res.drawable.ic_done_all), stringResource(Res.string.mark_read))
            }
            Box {
                IconButton(onClick = { menuExpanded = true }) {
                    Icon(painterResource(Res.drawable.ic_more_vert), stringResource(Res.string.more_options))
                }
                DropdownMenu(
                    expanded = menuExpanded,
                    onDismissRequest = { menuExpanded = false },
                ) {
                    menuItem(painterResource(Res.drawable.ic_mark_email_unread), stringResource(Res.string.mark_as_unread), onMarkUnread)
                    menuItem(painterResource(Res.drawable.ic_star), stringResource(Res.string.add_to_favorites), onFavourite)
                    menuItem(painterResource(Res.drawable.ic_star_filled), stringResource(Res.string.remove_from_favorites), onUnfavourite)
                    menuItem(painterResource(Res.drawable.ic_arrow_downward), stringResource(Res.string.low_priority), onLowPriority)
                    menuItem(painterResource(Res.drawable.ic_remove), stringResource(Res.string.remove_from_low_priority), onRemoveLowPriority)
                    menuItem(painterResource(Res.drawable.ic_notifications_off), stringResource(Res.string.mute), onMute)
                    menuItem(painterResource(Res.drawable.ic_notifications), stringResource(Res.string.unmute), onUnmute)
                    menuItem(painterResource(Res.drawable.ic_select_all), stringResource(Res.string.select_all), onSelectAll)
                    menuItem(painterResource(Res.drawable.ic_logout), stringResource(Res.string.leave_rooms), onLeave)
                }
            }
        },
        colors = TopAppBarDefaults.topAppBarColors(
            containerColor = MaterialTheme.colorScheme.secondaryContainer
        ),
    )
}

@Composable
private fun RoomsTopBar(
    searchQuery: String,
    unreadOnly: Boolean,
    typeFilter: RoomTypeFilter,
    inviteCount: Int,
    unreadChatCount: Int,
    unreadFavouritesCount: Int,
    unreadGroupsCount: Int,
    unreadDmsCount: Int,
    spacesUnreadCount: Int,
    totalUnreadCount: ULong,
    showTotalUnreadBadge: Boolean = false,
    scheduledCount: Int,
    showSwitchAccountButton: Boolean,
    onSearchChange: (String) -> Unit,
    onToggleUnreadOnly: () -> Unit,
    onSetTypeFilter: (RoomTypeFilter) -> Unit,
    onOpenSpaces: () -> Unit,
    onOpenSecurity: () -> Unit,
    onOpenStartChat: () -> Unit,
    onOpenSearch: () -> Unit,
    onOpenAccountSwitcher: () -> Unit
) {
    Column {
        TopAppBar(
            colors = screenAppBarColors(),
            title = {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(Res.string.rooms), fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (showTotalUnreadBadge && totalUnreadCount > 0u) {
                        Spacer(Modifier.width(6.dp))
                        Badge {
                            Text(
                                if (totalUnreadCount > Limits.unreadBadgeCap.toULong()) "${Limits.unreadBadgeCap}+" else totalUnreadCount.toString(),
                                style = MaterialTheme.typography.labelSmall,
                            )
                        }
                    }
                }
            },
            actions = {
                IconButton(onClick = onOpenSpaces) {
                    Box {
                        Icon(painterResource(Res.drawable.ic_workspaces), stringResource(Res.string.spaces))
                        if (spacesUnreadCount > 0) {
                            Badge(
                                modifier = Modifier
                                    .align(Alignment.TopEnd)
                                    .offset(x = 4.dp, y = (-4).dp)
                            ) {
                                Text(
                                    if (spacesUnreadCount > Limits.unreadBadgeCap) "${Limits.unreadBadgeCap}+" else spacesUnreadCount.toString(),
                                    style = MaterialTheme.typography.labelSmall
                                )
                            }
                        }
                    }
                }
                IconButton(onClick = onOpenSecurity) {
                    Icon(painterResource(Res.drawable.ic_settings), stringResource(Res.string.settings))
                }
                IconButton(onClick = onOpenStartChat) {
                    Icon(painterResource(Res.drawable.ic_add), stringResource(Res.string.find_users_and_public_rooms))
                }
                IconButton(onClick = onOpenSearch) {
                    Icon(painterResource(Res.drawable.ic_search), stringResource(Res.string.search_messages))
                }
                if (showSwitchAccountButton) {
                    IconButton(onClick = onOpenAccountSwitcher) {
                        Icon(painterResource(Res.drawable.ic_switch_account), stringResource(Res.string.account))
                    }
                }
            }
        )

        // Search bar
        OutlinedTextField(
            value = searchQuery,
            onValueChange = onSearchChange,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = Spacing.lg, vertical = Spacing.sm),
            placeholder = { Text(stringResource(Res.string.search_rooms)) },
            leadingIcon = { Icon(painterResource(Res.drawable.ic_search), null) },
            trailingIcon = {
                if (searchQuery.isNotEmpty()) {
                    IconButton(onClick = { onSearchChange("") }) {
                        Icon(painterResource(Res.drawable.ic_close), stringResource(Res.string.clear_search))
                    }
                }
            },
            singleLine = true,
            shape = MaterialTheme.shapes.large
        )

        // Filters
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = Spacing.lg, vertical = Spacing.xs),
            horizontalArrangement = Arrangement.spacedBy(Spacing.sm)
        ) {
            FilterChip(
                selected = unreadOnly,
                onClick = onToggleUnreadOnly,
                label = {
                    Text(
                        text = withCount(
                            stringResource(Res.string.unread_only),
                            unreadChatCount
                        )
                    )
                },
                leadingIcon = if (unreadOnly) {
                    { Icon(painterResource(Res.drawable.ic_check), null, Modifier.size(18.dp)) }
                } else null
            )
            FilterChip(
                selected = typeFilter == RoomTypeFilter.Groups,
                onClick = { onSetTypeFilter(RoomTypeFilter.Groups) },
                label = { Text(withCount(stringResource(Res.string.groups), unreadGroupsCount, unreadOnly)) },
                leadingIcon = if (typeFilter == RoomTypeFilter.Groups) {
                    { Icon(painterResource(Res.drawable.ic_check), null, Modifier.size(18.dp)) }
                } else null
            )
            FilterChip(
                selected = typeFilter == RoomTypeFilter.Dms,
                onClick = { onSetTypeFilter(RoomTypeFilter.Dms) },
                label = { Text(withCount(stringResource(Res.string.dms), unreadDmsCount, unreadOnly)) },
                leadingIcon = if (typeFilter == RoomTypeFilter.Dms) {
                    { Icon(painterResource(Res.drawable.ic_check), null, Modifier.size(18.dp)) }
                } else null
            )
            FilterChip(
                selected = typeFilter == RoomTypeFilter.Invites,
                onClick = { onSetTypeFilter(RoomTypeFilter.Invites) },
                label = {
                    Text(
                        text = if (inviteCount > 0) {
                            "${stringResource(Res.string.invites)} ($inviteCount)"
                        } else {
                            stringResource(Res.string.invites)
                        }
                    )
                },
                leadingIcon = if (typeFilter == RoomTypeFilter.Invites) {
                    { Icon(painterResource(Res.drawable.ic_check), null, Modifier.size(18.dp)) }
                } else null
            )
            FilterChip(
                selected = typeFilter == RoomTypeFilter.Favourites,
                onClick = { onSetTypeFilter(RoomTypeFilter.Favourites) },
                label = { Text(withCount(stringResource(Res.string.favourites), unreadFavouritesCount, unreadOnly)) },
                leadingIcon = if (typeFilter == RoomTypeFilter.Favourites) {
                    { Icon(painterResource(Res.drawable.ic_check), null, Modifier.size(18.dp)) }
                } else null
            )
            if (scheduledCount > 0) {
                FilterChip(
                    selected = typeFilter == RoomTypeFilter.SendLater,
                    onClick = { onSetTypeFilter(RoomTypeFilter.SendLater) },
                    label = { Text(withCount(stringResource(Res.string.send_later), scheduledCount)) },
                    leadingIcon = { Icon(painterResource(Res.drawable.ic_schedule), null, Modifier.size(18.dp)) },
                )
            }
        }
    }
}

private fun withCount(label: String, count: Int, showCount : Boolean = true): String {
    if (count <= 0 || !showCount) return label
    return "$label ($count)"
}
