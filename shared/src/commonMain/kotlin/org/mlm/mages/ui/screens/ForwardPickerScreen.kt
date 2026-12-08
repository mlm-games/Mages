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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.vinceglb.filekit.dialogs.FileKitMode
import io.github.vinceglb.filekit.dialogs.FileKitType
import io.github.vinceglb.filekit.dialogs.compose.rememberFilePickerLauncher
import io.github.vinceglb.filekit.name
import kotlinx.coroutines.launch
import org.mlm.mages.platform.rememberCameraPickerLauncher
import org.mlm.mages.platform.rememberClipboardAttachmentHandler
import org.mlm.mages.platform.toTransferItem
import org.mlm.mages.ui.components.AttachmentSourceKind
import org.mlm.mages.ui.components.attachment.AttachmentPicker
import org.mlm.mages.ui.components.toMagesAttachment
import org.koin.compose.koinInject
import org.mlm.mages.ui.components.composer.MessageComposer
import org.mlm.mages.ui.ForwardableRoom
import org.mlm.mages.ui.components.snackbar.SnackbarManager
import org.mlm.mages.ui.components.snackbar.rememberErrorPoster
import org.mlm.mages.ui.components.snackbar.snackbarHost
import org.mlm.mages.ui.theme.Spacing
import org.mlm.mages.ui.viewmodel.*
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
    val scope = rememberCoroutineScope()
    var showAttachmentPicker by remember { mutableStateOf(false) }
    val clipboardHandler = rememberClipboardAttachmentHandler()
    var clipboardHasAttachment by remember { mutableStateOf(false) }

    LaunchedEffect(showAttachmentPicker) {
        if (showAttachmentPicker) {
            clipboardHasAttachment = clipboardHandler.hasAttachment()
        }
    }

    val imagePicker = rememberFilePickerLauncher(
        mode = FileKitMode.Multiple(),
        type = FileKitType.Image
    ) { files ->
        scope.launch {
            viewModel.addAttachments(
                files?.map { it.toTransferItem().toMagesAttachment(AttachmentSourceKind.LocalPath) }.orEmpty()
            )
        }
        showAttachmentPicker = false
    }
    val videoPicker = rememberFilePickerLauncher(
        mode = FileKitMode.Multiple(),
        type = FileKitType.Video
    ) { files ->
        scope.launch {
            viewModel.addAttachments(
                files?.map { it.toTransferItem().toMagesAttachment(AttachmentSourceKind.LocalPath) }.orEmpty()
            )
        }
        showAttachmentPicker = false
    }
    val filePicker = rememberFilePickerLauncher(
        mode = FileKitMode.Multiple(),
        type = FileKitType.File()
    ) { files ->
        scope.launch {
            viewModel.addAttachments(
                files?.map { it.toTransferItem().toMagesAttachment(AttachmentSourceKind.LocalPath) }.orEmpty()
            )
        }
        showAttachmentPicker = false
    }
    val stickerPicker = rememberFilePickerLauncher(
        mode = FileKitMode.Multiple(),
        type = FileKitType.File("tgs", "png", "apng", "jpg", "jpeg", "gif", "webp", "avif")
    ) { files ->
        scope.launch {
            viewModel.addAttachments(
                files?.map { file ->
                    val attachment = file.toTransferItem().toMagesAttachment(AttachmentSourceKind.LocalPath)
                    if (file.name.endsWith(".tgs", ignoreCase = true)) {
                        attachment.copy(mimeType = "application/x-tgsticker")
                    } else {
                        attachment
                    }
                }.orEmpty()
            )
        }
        showAttachmentPicker = false
    }
    val cameraPicker = rememberCameraPickerLauncher { file ->
        scope.launch {
            file?.let {
                viewModel.addAttachments(
                    listOf(it.toTransferItem().toMagesAttachment(AttachmentSourceKind.LocalPath))
                )
            }
        }
        showAttachmentPicker = false
    }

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
            Column {
                state.progress?.let { progress ->
                    Surface(shadowElevation = 8.dp) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(Spacing.md),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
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
                }
                MessageComposer(
                    value = state.comment,
                    enabled = !state.isSubmitting && !state.isLoading && state.selectedRoomIds.isNotEmpty(),
                    isOffline = false,
                    replyingTo = null,
                    editing = null,
                    attachments = state.previewAttachments,
                    isUploadingAttachment = false,
                    onValueChange = viewModel::setComment,
                    onSend = viewModel::submitForward,
                    onCancelReply = {},
                    onCancelEdit = {},
                    onAttach = { showAttachmentPicker = true },
                    onRemoveAttachment = viewModel::removePreviewAttachment,
                    clipboardHandler = clipboardHandler,
                    onAttachmentPasted = { viewModel.addAttachments(listOf(it)) },
                    enableSlashCommands = false,
                )
            }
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

    if (showAttachmentPicker) {
        AttachmentPicker(
            onPickImage = { imagePicker.launch() },
            onPickSticker = { stickerPicker.launch() },
            onPickVideo = { videoPicker.launch() },
            onPickFile = { filePicker.launch() },
            onPasteFromClipboard = if (clipboardHasAttachment) {
                {
                    scope.launch {
                        clipboardHandler.getAttachments().forEach { item ->
                            viewModel.addAttachments(
                                listOf(item.toMagesAttachment(AttachmentSourceKind.LocalPath))
                            )
                        }
                    }
                    showAttachmentPicker = false
                }
            } else {
                null
            },
            onCamera = { cameraPicker?.launch() },
            onDismiss = { showAttachmentPicker = false },
        )
    }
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
