package org.mlm.mages.ui.screens

import org.jetbrains.compose.resources.painterResource
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import coil3.compose.LocalPlatformContext
import coil3.request.ImageRequest
import coil3.request.crossfade
import org.jetbrains.compose.resources.DrawableResource
import org.koin.compose.koinInject
import org.mlm.mages.ui.ForwardableRoom
import org.mlm.mages.ui.components.snackbar.SnackbarManager
import org.mlm.mages.ui.components.snackbar.rememberErrorPoster
import org.mlm.mages.ui.components.snackbar.snackbarHost
import org.mlm.mages.ui.theme.Spacing
import org.mlm.mages.ui.viewmodel.*
import org.mlm.mages.ui.components.sticker.TgsSticker
import org.mlm.mages.ui.components.sheets.RoomAvatar
import org.mlm.mages.ui.components.sheets.RoomSelectionList
import org.mlm.mages.ui.components.sheets.SelectedRoomsRow
import org.mlm.mages.ui.components.sheets.SelectableRoomItem
import mages.shared.generated.resources.*
import org.jetbrains.compose.resources.stringResource
import org.jetbrains.compose.resources.pluralStringResource

@Composable
fun ForwardPickerScreen(
    viewModel: ForwardPickerViewModel,
    onBack: () -> Unit,
    onForwardComplete: (BatchForwardSummary) -> Unit
) {
    val state by viewModel.state.collectAsState()
    val snackbarManager: SnackbarManager = koinInject()
    val postError = rememberErrorPoster(snackbarManager)

    LaunchedEffect(Unit) {
        viewModel.events.collect { event ->
            when (event) {
                is ForwardPickerViewModel.Event.BatchForwardCompleted -> {
                    onForwardComplete(event.summary)
                }

                is ForwardPickerViewModel.Event.ShowError -> {
                    postError(event.message)
                }
            }
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text(stringResource(Res.string.forward))
                        Text(
                            text = pluralStringResource(Res.plurals.forward_item_count, state.eventCount, state.eventCount),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                },
                navigationIcon = {
                    IconButton(
                        onClick = onBack,
                        enabled = !state.isSubmitting
                    ) {
                        Icon(painterResource(Res.drawable.ic_arrow_back), contentDescription = stringResource(Res.string.back))
                    }
                }
            )
        },
        snackbarHost = { snackbarManager.snackbarHost() },
        bottomBar = {
            ForwardActionBar(
                state = state,
                onSubmit = viewModel::submitForward,
                onCommentChange = viewModel::setComment
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
        ) {
            if (state.selectedRooms.isNotEmpty()) {
                SelectedRoomsRow(
                    rooms = state.selectedRooms,
                    onRemove = viewModel::toggleRoomSelection,
                    enabled = !state.isSubmitting
                )
            }

            RoomSelectionList(
                rooms = state.filteredRooms,
                selectedRoomIds = state.selectedRoomIds,
                searchQuery = state.searchQuery,
                onSearchChange = viewModel::setSearchQuery,
                onRoomToggle = viewModel::toggleRoomSelection,
                isLoading = state.isLoading,
                enabled = !state.isSubmitting,
                modifier = Modifier.weight(1f)
            )
        }
    }
}

@Composable
private fun ForwardActionBar(
    state: ForwardPickerUiState,
    onSubmit: () -> Unit,
    onCommentChange: (String) -> Unit
) {
    Surface(shadowElevation = 8.dp) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(Spacing.md),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            if (state.previewItems.isNotEmpty()) {
                ForwardPreviewStrip(items = state.previewItems)
            }

            OutlinedTextField(
                value = state.comment,
                onValueChange = onCommentChange,
                enabled = !state.isSubmitting,
                placeholder = { Text(stringResource(Res.string.forward_add_comment)) },
                maxLines = 3,
                modifier = Modifier.fillMaxWidth()
            )
            state.progress?.let { progress ->
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        text = stringResource(Res.string.forwarding_room_progress, progress.completedRooms + 1, progress.totalRooms),
                        style = MaterialTheme.typography.bodyMedium
                    )

                    val totalWork = (progress.totalRooms * maxOf(progress.totalMessages, 1)).coerceAtLeast(1)
                    val currentWork =
                        (progress.completedRooms * maxOf(progress.totalMessages, 1) + progress.currentMessage)
                            .coerceAtMost(totalWork)

                    LinearWavyProgressIndicator(
                        progress = { currentWork.toFloat() / totalWork.toFloat() },
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            }

            Button(
                onClick = onSubmit,
                enabled = state.canSubmit,
                modifier = Modifier.fillMaxWidth()
            ) {
                if (state.isSubmitting) {
                    CircularWavyProgressIndicator(
                        modifier = Modifier.size(18.dp),
                        color = MaterialTheme.colorScheme.onPrimary
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(stringResource(Res.string.forwarding))
                } else {
                    val label = when (state.selectedCount) {
                        0 -> stringResource(Res.string.select_rooms)
                        1 -> stringResource(Res.string.forward_to_1_room)
                        else -> stringResource(Res.string.forward_to_n_rooms, state.selectedCount)
                    }
                    Text(label)
                }
            }
        }
    }
}

@Composable
private fun ForwardPreviewStrip(items: List<ForwardPreviewItem>) {
    LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        items(items, key = { it.eventId }) { item ->
            Surface(
                shape = MaterialTheme.shapes.medium,
                color = MaterialTheme.colorScheme.surfaceVariant,
                modifier = Modifier.width(104.dp)
            ) {
                Column(Modifier.padding(6.dp)) {
                    Box(
                        modifier = Modifier
                            .size(48.dp)
                            .clip(MaterialTheme.shapes.small)
                            .background(MaterialTheme.colorScheme.surface),
                        contentAlignment = Alignment.Center
                    ) {
                        when {
                            item.thumbnailPath != null && item.isTgs -> TgsSticker(
                                source = item.thumbnailPath,
                                animate = false,
                                contentScale = androidx.compose.ui.layout.ContentScale.Fit,
                                modifier = Modifier.fillMaxSize()
                            )
                            item.thumbnailPath != null -> AsyncImage(
                                model = ImageRequest.Builder(LocalPlatformContext.current)
                                    .data(item.thumbnailPath)
                                    .crossfade(true)
                                    .build(),
                                contentDescription = null,
                                contentScale = androidx.compose.ui.layout.ContentScale.Crop,
                                modifier = Modifier.fillMaxSize()
                            )
                            item.kind == ForwardPreviewKind.Audio && !item.waveform.isNullOrEmpty() -> {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 4.dp),
                                    horizontalArrangement = Arrangement.spacedBy(2.dp, Alignment.CenterHorizontally),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    item.waveform.take(16).forEach { level ->
                                        Box(
                                            modifier = Modifier
                                                .width(2.dp)
                                                .height((4f + level.coerceIn(0f, 1f) * 20f).dp)
                                                .clip(MaterialTheme.shapes.extraSmall)
                                                .background(MaterialTheme.colorScheme.primary)
                                        )
                                    }
                                }
                            }
                            else -> Icon(
                                painter = painterResource(item.kind.iconRes()),
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(24.dp)
                            )
                        }
                    }
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = item.senderLabel,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    if (item.text.isNotBlank()) {
                        Text(
                            text = item.text,
                            style = MaterialTheme.typography.bodySmall,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    item.metaLabel?.let { meta ->
                        Text(
                            text = meta,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }
        }
    }
}

private fun ForwardPreviewKind.iconRes(): DrawableResource = when (this) {
    ForwardPreviewKind.Text -> Res.drawable.ic_text_fields
    ForwardPreviewKind.Image -> Res.drawable.ic_image
    ForwardPreviewKind.Video -> Res.drawable.ic_videocam
    ForwardPreviewKind.Audio -> Res.drawable.ic_audio_file
    ForwardPreviewKind.File -> Res.drawable.ic_attach_file
    ForwardPreviewKind.Sticker -> Res.drawable.ic_sentiment_satisfied
    ForwardPreviewKind.Location -> Res.drawable.ic_location_on
    ForwardPreviewKind.Poll -> Res.drawable.ic_bar_chart
    ForwardPreviewKind.Call -> Res.drawable.ic_call
    ForwardPreviewKind.Encrypted -> Res.drawable.ic_lock_filled
    ForwardPreviewKind.Redacted -> Res.drawable.ic_close
    ForwardPreviewKind.Other -> Res.drawable.ic_attach_file
}

@Composable
private fun SelectedRoomsRow(
    state: ForwardPickerUiState,
    onRemove: (String) -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(bottom = Spacing.xs)
    ) {
        Text(
            text = stringResource(Res.string.selected_rooms),
            style = MaterialTheme.typography.labelLarge,
            modifier = Modifier.padding(horizontal = Spacing.md, vertical = Spacing.xs)
        )

        LazyRow(
            contentPadding = PaddingValues(horizontal = Spacing.md),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            items(state.selectedRooms, key = { it.roomId }) { room ->
                AssistChip(
                    onClick = { onRemove(room.roomId) },
                    label = {
                        Text(
                            text = room.name,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    },
                    trailingIcon = {
                        Icon(painterResource(Res.drawable.ic_close), contentDescription = stringResource(Res.string.remove))
                    }
                )
            }
        }
    }
}

@Composable
private fun RoomForwardItem(
    room: ForwardableRoom,
    isSelected: Boolean,
    status: RoomForwardStatus?,
    enabled: Boolean,
    onClick: () -> Unit
) {
    val containerColor = if (isSelected) {
        MaterialTheme.colorScheme.secondaryContainer
    } else {
        Color.Transparent
    }

    val supportingText = when {
        status?.stage == RoomForwardStage.Sending ->
            stringResource(Res.string.sending_n_of_m, status.currentMessage, status.totalMessages)

        status?.stage == RoomForwardStage.Success ->
            stringResource(Res.string.sent)

        status?.stage == RoomForwardStage.PartialSuccess ->
            stringResource(Res.string.sent_n_of_m, status.successfulMessages, status.totalMessages)

        status?.stage == RoomForwardStage.Failed ->
            status.errorMessage ?: stringResource(Res.string.failed)

        room.isDm ->
            stringResource(Res.string.direct_message)

        else ->
            null
    }

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .background(containerColor)
            .clickable(enabled = enabled, onClick = onClick),
        color = containerColor
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = Spacing.md, vertical = Spacing.sm),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Checkbox(
                checked = isSelected,
                onCheckedChange = if (enabled) ({ onClick() }) else null
            )

            RoomAvatar(room = room, size = 48.dp)

            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = room.name,
                    style = MaterialTheme.typography.bodyLarge,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )

                supportingText?.let {
                    Text(
                        text = it,
                        style = MaterialTheme.typography.bodySmall,
                        color = when (status?.stage) {
                            RoomForwardStage.Failed -> MaterialTheme.colorScheme.error
                            RoomForwardStage.Success -> MaterialTheme.colorScheme.primary
                            RoomForwardStage.PartialSuccess -> MaterialTheme.colorScheme.tertiary
                            else -> MaterialTheme.colorScheme.onSurfaceVariant
                        }
                    )
                }
            }

            when (status?.stage) {
                RoomForwardStage.Sending -> {
                    CircularWavyProgressIndicator(
                        modifier = Modifier.size(22.dp),
                    )
                }

                RoomForwardStage.Success -> {
                    Icon(
                        painter = painterResource(Res.drawable.ic_check_circle),
                        contentDescription = stringResource(Res.string.sent),
                        tint = MaterialTheme.colorScheme.primary
                    )
                }

                RoomForwardStage.PartialSuccess -> {
                    Icon(
                        painter = painterResource(Res.drawable.ic_warning),
                        contentDescription = stringResource(Res.string.partial_success),
                        tint = MaterialTheme.colorScheme.tertiary
                    )
                }

                RoomForwardStage.Failed -> {
                    Icon(
                        painter = painterResource(Res.drawable.ic_error),
                        contentDescription = stringResource(Res.string.failed),
                        tint = MaterialTheme.colorScheme.error
                    )
                }
                else -> { }
            }
        }
    }
}
