package org.mlm.mages.activities

import android.content.Context
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearWavyProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import io.github.vinceglb.filekit.PlatformFile
import io.github.vinceglb.filekit.dialogs.FileKitMode
import io.github.vinceglb.filekit.dialogs.FileKitType
import io.github.vinceglb.filekit.dialogs.compose.rememberFilePickerLauncher
import io.github.vinceglb.filekit.name
import mages.shared.generated.resources.Res
import mages.shared.generated.resources.ic_close
import org.jetbrains.compose.resources.painterResource
import org.koin.android.ext.android.inject
import org.mlm.mages.MatrixService
import org.mlm.mages.R
import org.mlm.mages.platform.rememberCameraPickerLauncher
import org.mlm.mages.platform.rememberClipboardAttachmentHandler
import org.mlm.mages.platform.toTransferItem
import org.mlm.mages.ui.components.AttachmentSourceKind
import org.mlm.mages.ui.components.attachment.AttachmentPicker
import org.mlm.mages.ui.components.composer.MessageComposer
import org.mlm.mages.ui.components.sheets.RoomSelectionList
import org.mlm.mages.ui.components.sheets.SelectedRoomsRow
import org.mlm.mages.ui.components.toMagesAttachment
import org.mlm.mages.ui.theme.MainTheme
import org.mlm.mages.ui.theme.Spacing

class ShareReceiverActivity : ComponentActivity() {

    private val service: MatrixService by inject()
    private val model by viewModels<ShareReceiverViewModel> {
        viewModelFactory {
            initializer { ShareReceiverViewModel(applicationContext, service, intent) }
        }
    }

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(ContextCompat.getContextForLanguage(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        setContent {
            val notice = model.notice
            LaunchedEffect(notice) {
                if (notice == null) return@LaunchedEffect
                notice.message?.let { Toast.makeText(applicationContext, it, Toast.LENGTH_LONG).show() }
                if (notice.close) finish() else model.notice = null
            }
            MainTheme {
                ShareReceiverScreen(model, onDismiss = { finish() })
            }
        }
    }
}

@Composable
private fun ShareReceiverScreen(
    model: ShareReceiverViewModel,
    onDismiss: () -> Unit,
) {
    val rooms = model.rooms
    val selectedRoomIds = model.selectedRoomIds
    val editable = !model.busy && !model.loading
    var searchQuery by rememberSaveable { mutableStateOf("") }

    val filteredRooms = remember(rooms, searchQuery) {
        if (searchQuery.isBlank()) {
            rooms
        } else {
            rooms.filter { it.name.contains(searchQuery, ignoreCase = true) }
        }
    }

    val selectedRooms = remember(rooms, selectedRoomIds) {
        rooms.filter { it.roomId in selectedRoomIds }
    }

    var showAttachmentPicker by remember { mutableStateOf(false) }
    val clipboardHandler = rememberClipboardAttachmentHandler()
    var clipboardHasAttachment by remember { mutableStateOf(false) }

    LaunchedEffect(showAttachmentPicker) {
        if (showAttachmentPicker) {
            clipboardHasAttachment = clipboardHandler.hasAttachment()
        }
    }

    fun picked(files: List<PlatformFile>?, stickers: Boolean = false) {
        showAttachmentPicker = false
        if (files.isNullOrEmpty()) return
        model.addFiles {
            files.map { file ->
                val attachment = file.toTransferItem().toMagesAttachment(AttachmentSourceKind.LocalPath)
                if (stickers && file.name.endsWith(".tgs", ignoreCase = true)) {
                    attachment.copy(mimeType = "application/x-tgsticker")
                } else attachment
            }
        }
    }

    val imagePicker = rememberFilePickerLauncher(
        mode = FileKitMode.Multiple(),
        type = FileKitType.Image
    ) { picked(it) }
    val videoPicker = rememberFilePickerLauncher(
        mode = FileKitMode.Multiple(),
        type = FileKitType.Video
    ) { picked(it) }
    val filePicker = rememberFilePickerLauncher(
        mode = FileKitMode.Multiple(),
        type = FileKitType.File()
    ) { picked(it) }
    val stickerPicker = rememberFilePickerLauncher(
        mode = FileKitMode.Multiple(),
        type = FileKitType.File("tgs", "png", "apng", "jpg", "jpeg", "gif", "webp", "avif")
    ) { picked(it, stickers = true) }
    val cameraPicker = rememberCameraPickerLauncher { picked(listOfNotNull(it)) }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.share_title)) },
                navigationIcon = {
                    IconButton(
                        onClick = onDismiss,
                        enabled = !model.busy
                    ) {
                        Icon(painterResource(Res.drawable.ic_close), contentDescription = stringResource(R.string.share_cancel))
                    }
                }
            )
        },
        bottomBar = {
            Column {
                model.progress?.let { currentProgress ->
                    Surface(shadowElevation = 8.dp) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(Spacing.md),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Text(
                                text = stringResource(
                                    R.string.share_sending_to,
                                    currentProgress.currentRoomName,
                                    currentProgress.currentRoomIndex,
                                    currentProgress.totalRooms
                                ),
                                style = MaterialTheme.typography.bodyMedium
                            )
                            LinearWavyProgressIndicator(
                                progress = {
                                    currentProgress.currentRoomIndex.toFloat() / currentProgress.totalRooms
                                },
                                modifier = Modifier.fillMaxWidth()
                            )
                        }
                    }
                }
                MessageComposer(
                    value = model.draft.text,
                    enabled = editable && selectedRooms.isNotEmpty(),
                    isOffline = false,
                    replyingTo = null,
                    editing = null,
                    attachments = model.draft.attachments,
                    isUploadingAttachment = false,
                    onValueChange = model::editText,
                    onSend = model::submit,
                    onCancelReply = {},
                    onCancelEdit = {},
                    onAttach = if (editable) { { showAttachmentPicker = true } } else null,
                    onRemoveAttachment = model::removeAttachment,
                    clipboardHandler = if (editable) clipboardHandler else null,
                    onAttachmentPasted = { file -> model.addFiles { listOf(file) } },
                    enableSlashCommands = false,
                    clearOnSend = false,
                )
            }
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
        ) {
            if (selectedRooms.isNotEmpty()) {
                SelectedRoomsRow(
                    rooms = selectedRooms,
                    enabled = editable,
                    onRemove = model::toggleRoom
                )
            }

            RoomSelectionList(
                rooms = filteredRooms,
                selectedRoomIds = selectedRoomIds,
                searchQuery = searchQuery,
                onSearchChange = { searchQuery = it },
                onRoomToggle = model::toggleRoom,
                isLoading = model.loading,
                enabled = editable,
                modifier = Modifier.weight(1f)
            )
        }
    }

    if (showAttachmentPicker && editable) {
        AttachmentPicker(
            onPickImage = { imagePicker.launch() },
            onPickSticker = { stickerPicker.launch() },
            onPickVideo = { videoPicker.launch() },
            onPickFile = { filePicker.launch() },
            onPasteFromClipboard = if (clipboardHasAttachment) {
                {
                    showAttachmentPicker = false
                    model.addFiles {
                        clipboardHandler.getAttachments().map { item ->
                            item.toMagesAttachment(AttachmentSourceKind.LocalPath)
                        }
                    }
                }
            } else {
                null
            },
            onCamera = { cameraPicker?.launch() },
            onDismiss = { showAttachmentPicker = false },
        )
    }
}
