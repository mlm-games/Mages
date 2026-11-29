package org.mlm.mages.ui.screens

import org.jetbrains.compose.resources.painterResource
import androidx.compose.animation.*
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import coil3.compose.AsyncImage
import coil3.compose.LocalPlatformContext
import coil3.request.ImageRequest
import coil3.request.crossfade
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import org.mlm.mages.matrix.SpaceInfo
import org.mlm.mages.matrix.isMatrixUserId
import org.mlm.mages.ui.UnreadBadgeUi
import org.mlm.mages.ui.components.core.SectionHeader
import org.mlm.mages.ui.components.core.EmptyState
import org.mlm.mages.ui.components.core.ShimmerList
import org.mlm.mages.ui.components.core.TopicText
import org.mlm.mages.ui.components.core.UnreadBadge
import org.koin.compose.koinInject
import org.mlm.mages.ui.util.dragToScrollIfEnabled
import org.mlm.mages.ui.components.snackbar.SnackbarManager
import org.mlm.mages.settings.AppSettings
import io.github.mlmgames.settings.core.SettingsRepository
import org.mlm.mages.ui.theme.Spacing
import org.mlm.mages.ui.viewmodel.SpacesViewModel
import org.jetbrains.compose.resources.stringResource
import mages.shared.generated.resources.*
import org.mlm.mages.ui.components.snackbar.snackbarHost

@Composable
fun SpacesScreen(
    viewModel: SpacesViewModel,
    onBack: () -> Unit,
    onOpenSendLater: () -> Unit,
) {
    val state by viewModel.state.collectAsState()
    val settingsRepository: SettingsRepository<AppSettings> = koinInject()
    val settings by settingsRepository.flow.collectAsState(initial = AppSettings())
    val snackbarManager: SnackbarManager = koinInject()
    val listState = rememberLazyListState()

    LaunchedEffect(Unit) { viewModel.refresh() }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(Res.string.spaces), fontWeight = FontWeight.SemiBold) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(painterResource(Res.drawable.ic_arrow_back), stringResource(Res.string.back))
                    }
                },
                actions = {
                    IconButton(onClick = viewModel::refresh, enabled = !state.isLoading) {
                        Icon(painterResource(Res.drawable.ic_refresh), stringResource(Res.string.refresh))
                    }
                }
            )
        },
        floatingActionButton = {
            ExtendedFloatingActionButton(
                onClick = viewModel::showCreateSpace,
                containerColor = MaterialTheme.colorScheme.primaryContainer,
                contentColor = MaterialTheme.colorScheme.onPrimaryContainer
            ) {
                Icon(painterResource(Res.drawable.ic_add), null)
                Spacer(Modifier.width(Spacing.sm))
                Text(stringResource(Res.string.create_space))
            }
        },
        snackbarHost = { snackbarManager.snackbarHost() }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(onClick = onOpenSendLater)
                    .padding(horizontal = Spacing.lg, vertical = Spacing.md),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    painterResource(Res.drawable.ic_schedule),
                    stringResource(Res.string.send_later),
                )
                Spacer(Modifier.width(Spacing.md))
                Text(stringResource(Res.string.send_later))
            }
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

            // Search bar
            OutlinedTextField(
                value = state.searchQuery,
                onValueChange = viewModel::setSearchQuery,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = Spacing.lg, vertical = Spacing.sm),
                placeholder = { Text(stringResource(Res.string.search_spaces)) },
                leadingIcon = { Icon(painterResource(Res.drawable.ic_search), null) },
                trailingIcon = {
                    if (state.searchQuery.isNotEmpty()) {
                        IconButton(onClick = { viewModel.setSearchQuery("") }) {
                            Icon(painterResource(Res.drawable.ic_close), stringResource(Res.string.clear))
                        }
                    }
                },
                singleLine = true,
                shape = MaterialTheme.shapes.large
            )

            when {
                state.isLoading && state.spaces.isEmpty() -> {
                    ShimmerList(modifier = Modifier.fillMaxSize())
                }

                state.filteredSpaces.isEmpty() && state.invitedSpaces.isEmpty() -> {
                    EmptyState(
                        icon = painterResource(Res.drawable.ic_workspaces),
                        title = if (state.searchQuery.isBlank()) stringResource(Res.string.no_spaces_yet)
                        else stringResource(Res.string.no_spaces_found),
                        subtitle = if (state.searchQuery.isBlank())
                            stringResource(Res.string.create_space_subtitle)
                        else
                            stringResource(Res.string.try_different_search)
                    )
                }

                else -> {
                    LazyColumn(
                        state = listState,
                        modifier = Modifier
                            .fillMaxSize()
                            .dragToScrollIfEnabled(listState),
                        contentPadding = PaddingValues(Spacing.lg),
                        verticalArrangement = Arrangement.spacedBy(Spacing.md)
                    ) {
                        val query = state.searchQuery.trim()
                        val visibleInvited = state.invitedSpaces.filter { space ->
                            query.isBlank() ||
                                space.name.contains(query, ignoreCase = true) ||
                                space.roomId.contains(query, ignoreCase = true)
                        }
                        if (visibleInvited.isNotEmpty()) {
                            item(key = "header_invited_spaces") {
                                SectionHeader(
                                    title = stringResource(Res.string.invites),
                                    count = visibleInvited.size,
                                    icon = painterResource(Res.drawable.ic_mail)
                                )
                            }
                            items(visibleInvited, key = { "invited_${it.roomId}" }) { space ->
                                SpaceCard(
                                    space = space,
                                    avatarPath = state.avatarPathByRoomId[space.roomId],
                                    unread = null,
                                    showSilentCount = settings.showSilentUnreadCount,
                                    onClick = { viewModel.openInvitedSpace(space) }
                                )
                            }
                        }

                        items(state.filteredSpaces, key = { it.roomId }) { space ->
                            SpaceCard(
                                space = space,
                                avatarPath = state.avatarPathByRoomId[space.roomId],
                                unread = state.unreadBySpaceId[space.roomId],
                                showSilentCount = settings.showSilentUnreadCount,
                                onClick = { viewModel.openSpace(space) }
                            )
                        }
                    }
                }
            }
        }
    }

    // Create Space Sheet
    if (state.showCreateSpace) {
        CreateSpaceSheet(
            name = state.createName,
            topic = state.createTopic,
            isPublic = state.createIsPublic,
            invitees = state.createInvitees,
            isCreating = state.isCreating,
            onNameChange = viewModel::setCreateName,
            onTopicChange = viewModel::setCreateTopic,
            onPublicChange = viewModel::setCreateIsPublic,
            onAddInvitee = viewModel::addCreateInvitee,
            onRemoveInvitee = viewModel::removeCreateInvitee,
            onCreate = viewModel::createSpace,
            onDismiss = viewModel::hideCreateSpace
        )
    }
}

@Composable
private fun SpaceCard(
    space: SpaceInfo,
    avatarPath: String?,
    unread: UnreadBadgeUi?,
    showSilentCount: Boolean,
    onClick: () -> Unit
) {
    Card(
        onClick = onClick,
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.surfaceContainerLow
        )
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(Spacing.lg),
            verticalAlignment = Alignment.CenterVertically
        ) {
            // Space icon
            Box {
                if (avatarPath != null) {
                    val ctx = LocalPlatformContext.current
                    AsyncImage(
                        model = ImageRequest.Builder(ctx)
                            .data(avatarPath)
                            .crossfade(true)
                            .build(),
                        contentDescription = null,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier
                            .size(56.dp)
                            .clip(MaterialTheme.shapes.medium)
                    )
                } else {
                    Surface(
                        color = MaterialTheme.colorScheme.primaryContainer,
                        shape = MaterialTheme.shapes.medium,
                        modifier = Modifier.size(56.dp)
                    ) {
                        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                            Icon(
                                painterResource(Res.drawable.ic_workspaces),
                                null,
                                tint = MaterialTheme.colorScheme.onPrimaryContainer,
                                modifier = Modifier.size(28.dp)
                            )
                        }
                    }
                }

                UnreadBadge(
                    unread = unread,
                    showSilentCount = showSilentCount,
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .offset(x = 4.dp, y = (-4).dp)
                )
            }

            Spacer(Modifier.width(Spacing.lg))

            Column(modifier = Modifier.weight(1f)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(Spacing.sm)
                ) {
                    Text(
                        space.name,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = if (unread?.hasUnread == true) FontWeight.Bold else FontWeight.Medium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false)
                    )
                    if (space.isEncrypted) {
                        Icon(
                            painterResource(Res.drawable.ic_lock_filled),
                            stringResource(Res.string.encrypted),
                            modifier = Modifier.size(16.dp),
                            tint = MaterialTheme.colorScheme.primary
                        )
                    }
                    if (space.isPublic) {
                        Icon(
                            painterResource(Res.drawable.ic_public),
                            stringResource(Res.string.public),
                            modifier = Modifier.size(16.dp),
                            tint = MaterialTheme.colorScheme.tertiary
                        )
                    }
                }

                if (space.topic?.isNotBlank() == true || space.topicHtml?.isNotBlank() == true) {
                    TopicText(
                        topic = space.topic,
                        topicHtml = space.topicHtml,
                        style = MaterialTheme.typography.bodySmall,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                Spacer(Modifier.height(Spacing.xs))

                Text(
                    stringResource(Res.string.members, space.memberCount),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            Icon(
                painterResource(Res.drawable.ic_chevron_right),
                null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
private fun CreateSpaceSheet(
    name: String,
    topic: String,
    isPublic: Boolean,
    invitees: List<String>,
    isCreating: Boolean,
    onNameChange: (String) -> Unit,
    onTopicChange: (String) -> Unit,
    onPublicChange: (Boolean) -> Unit,
    onAddInvitee: (String) -> Unit,
    onRemoveInvitee: (String) -> Unit,
    onCreate: () -> Unit,
    onDismiss: () -> Unit
) {
    var inviteeInput by remember { mutableStateOf("") }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(Spacing.lg)
                .padding(bottom = Spacing.xxl),
            verticalArrangement = Arrangement.spacedBy(Spacing.lg)
        ) {
            Text(
                stringResource(Res.string.create_space),
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold
            )

            // Space preview icon
            Surface(
                color = MaterialTheme.colorScheme.primaryContainer,
                shape = MaterialTheme.shapes.large,
                modifier = Modifier
                    .size(80.dp)
                    .align(Alignment.CenterHorizontally)
            ) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Icon(
                        painterResource(Res.drawable.ic_workspaces),
                        null,
                        tint = MaterialTheme.colorScheme.onPrimaryContainer,
                        modifier = Modifier.size(40.dp)
                    )
                }
            }

            OutlinedTextField(
                value = name,
                onValueChange = onNameChange,
                label = { Text(stringResource(Res.string.space_name)) },
                placeholder = { Text(stringResource(Res.string.space_name_placeholder)) },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
                enabled = !isCreating
            )

            OutlinedTextField(
                value = topic,
                onValueChange = onTopicChange,
                label = { Text(stringResource(Res.string.topic_optional)) },
                placeholder = { Text(stringResource(Res.string.topic_placeholder)) },
                modifier = Modifier.fillMaxWidth(),
                minLines = 2,
                maxLines = 4,
                enabled = !isCreating
            )

            // Public/Private toggle
            Card(
                colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerLow
                )
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(Spacing.lg),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        if (isPublic) painterResource(Res.drawable.ic_public) else painterResource(Res.drawable.ic_lock_filled),
                        null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(Modifier.width(Spacing.md))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            if (isPublic) stringResource(Res.string.public_space) else stringResource(Res.string.private_space),
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Medium
                        )
                        Text(
                            if (isPublic) stringResource(Res.string.anyone_can_find_and_join)
                            else stringResource(Res.string.only_invited_users_can_join),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Switch(
                        checked = isPublic,
                        onCheckedChange = onPublicChange,
                        enabled = !isCreating
                    )
                }
            }

            // Invitees
            Text(
                stringResource(Res.string.invite_users_optional),
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.Medium
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(Spacing.sm),
                verticalAlignment = Alignment.CenterVertically
            ) {
                OutlinedTextField(
                    value = inviteeInput,
                    onValueChange = { inviteeInput = it },
                    label = { Text(stringResource(Res.string.user_placeholder)) },
                    modifier = Modifier.weight(1f),
                    singleLine = true,
                    enabled = !isCreating,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(
                        onDone = {
                            if (isMatrixUserId(inviteeInput)) {
                                onAddInvitee(inviteeInput)
                                inviteeInput = ""
                            }
                        }
                    )
                )
                IconButton(
                    onClick = {
                        onAddInvitee(inviteeInput)
                        inviteeInput = ""
                    },
                    enabled = isMatrixUserId(inviteeInput) && !isCreating
                ) {
                    Icon(painterResource(Res.drawable.ic_add), stringResource(Res.string.add))
                }
            }

            if (invitees.isNotEmpty()) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(Spacing.sm),
                    verticalArrangement = Arrangement.spacedBy(Spacing.sm)
                ) {
                    invitees.forEach { mxid ->
                        InputChip(
                            selected = false,
                            onClick = {},
                            label = { Text(mxid) },
                            trailingIcon = {
                                IconButton(
                                    onClick = { onRemoveInvitee(mxid) },
                                    modifier = Modifier.size(18.dp),
                                    enabled = !isCreating
                                ) {
                                    Icon(painterResource(Res.drawable.ic_close), stringResource(Res.string.remove), Modifier.size(14.dp))
                                }
                            }
                        )
                    }
                }
            }

            Spacer(Modifier.weight(1f))

            Button(
                onClick = onCreate,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(56.dp),
                enabled = name.isNotBlank() && !isCreating,
                shape = MaterialTheme.shapes.large
            ) {
                if (isCreating) {
                    CircularWavyProgressIndicator(
                        modifier = Modifier.size(24.dp),
                        color = MaterialTheme.colorScheme.onPrimary
                    )
                } else {
                    Icon(painterResource(Res.drawable.ic_add), null)
                    Spacer(Modifier.width(Spacing.sm))
                    Text(stringResource(Res.string.create_space), fontWeight = FontWeight.Medium)
                }
            }
        }
    }
}
