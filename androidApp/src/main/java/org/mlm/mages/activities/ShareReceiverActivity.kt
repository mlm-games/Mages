package org.mlm.mages.activities

import mages.shared.generated.resources.Res
import mages.shared.generated.resources.ic_attach_file
import mages.shared.generated.resources.ic_audio_file
import mages.shared.generated.resources.ic_close
import mages.shared.generated.resources.ic_folder
import mages.shared.generated.resources.ic_image
import mages.shared.generated.resources.ic_text_fields
import mages.shared.generated.resources.ic_videocam
import org.jetbrains.compose.resources.painterResource
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import org.mlm.mages.R
import androidx.compose.ui.res.stringResource
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.CircularWavyProgressIndicator
import androidx.compose.material3.Checkbox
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
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.koin.android.ext.android.inject
import org.mlm.mages.MatrixService
import org.mlm.mages.matrix.MatrixPort
import org.mlm.mages.ui.ForwardableRoom
import org.mlm.mages.ui.loadForwardableRooms
import org.mlm.mages.ui.theme.MainTheme
import org.mlm.mages.ui.theme.Spacing
import org.mlm.mages.ui.components.AttachmentData
import org.mlm.mages.ui.components.composer.MessageComposer
import org.mlm.mages.ui.components.sheets.RoomSelectionList
import org.mlm.mages.ui.components.sheets.SelectedRoomsRow
import java.io.File
import java.io.FileOutputStream
import java.util.UUID

class ShareReceiverActivity : ComponentActivity() {

    private val service: MatrixService by inject()

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(ContextCompat.getContextForLanguage(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val sharedContent = parseIntent(intent)
        if (sharedContent == null) {
            finish()
            return
        }

        lifecycleScope.launch {
            runCatching { service.initFromDisk() }

            if (!service.isLoggedIn() || service.portOrNull == null) {
                finish()
                return@launch
            }

            setContent {
                MainTheme {
                    ShareReceiverScreen(
                        sharedContent = sharedContent,
                        service = service,
                        onDismiss = { finish() },
                        onCompleted = { summary ->
                            Toast.makeText(
                                applicationContext,
                                summary.toastMessage(this@ShareReceiverActivity),
                                if (summary.failureCount > 0) Toast.LENGTH_LONG else Toast.LENGTH_SHORT
                            ).show()

                            if (summary.successCount > 0) {
                                finish()
                            }
                        }
                    )
                }
            }
        }
    }

    private fun parseIntent(intent: Intent): SharedContent? {
        return when (intent.action) {
            Intent.ACTION_SEND -> {
                val mimeType = intent.type ?: "text/plain"
                when {
                    mimeType.startsWith("text/") -> {
                        val text = intent.getStringExtra(Intent.EXTRA_TEXT)
                        val subject = intent.getStringExtra(Intent.EXTRA_SUBJECT)
                        if (text != null) {
                            SharedContent.Text(
                                text = if (subject != null) "$subject\n\n$text" else text
                            )
                        } else {
                            null
                        }
                    }

                    else -> {
                        val uri = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                            intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
                        } else {
                            @Suppress("DEPRECATION")
                            intent.getParcelableExtra(Intent.EXTRA_STREAM)
                        }

                        if (uri != null) {
                            SharedContent.SingleFile(
                                uri = uri,
                                mimeType = mimeType,
                                fileName = getFileName(uri),
                                caption = intent.getStringExtra(Intent.EXTRA_TEXT)
                            )
                        } else {
                            null
                        }
                    }
                }
            }

            Intent.ACTION_SEND_MULTIPLE -> {
                val mimeType = intent.type ?: "*/*"
                val uris = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM)
                }

                if (!uris.isNullOrEmpty()) {
                    SharedContent.MultipleFiles(
                        files = uris.map { uri ->
                            SharedFile(
                                uri = uri,
                                mimeType = contentResolver.getType(uri) ?: mimeType,
                                fileName = getFileName(uri)
                            )
                        },
                        caption = intent.getStringExtra(Intent.EXTRA_TEXT)
                    )
                } else {
                    null
                }
            }

            else -> null
        }
    }

    private fun getFileName(uri: Uri): String {
        var name = "shared_file"
        contentResolver.query(uri, null, null, null, null)?.use { cursor ->
            val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (cursor.moveToFirst() && nameIndex >= 0) {
                name = cursor.getString(nameIndex)
            }
        }
        return name
    }
}

sealed class SharedContent {
    data class Text(val text: String) : SharedContent()
    data class SingleFile(
        val uri: Uri,
        val mimeType: String,
        val fileName: String,
        val caption: String?
    ) : SharedContent()

    data class MultipleFiles(val files: List<SharedFile>, val caption: String? = null) : SharedContent()
}

data class SharedFile(
    val uri: Uri,
    val mimeType: String,
    val fileName: String
)

private sealed class PreparedSharedContent {
    data class Text(val text: String) : PreparedSharedContent()

    data class SingleFile(
        val file: File,
        val mimeType: String,
        val fileName: String,
        val caption: String?
    ) : PreparedSharedContent()

    data class MultipleFiles(
        val files: List<PreparedSharedFile>,
        val comment: String? = null
    ) : PreparedSharedContent()
}

private data class PreparedSharedFile(
    val file: File,
    val mimeType: String,
    val fileName: String
)

private data class ShareBatchProgress(
    val currentRoomIndex: Int,
    val totalRooms: Int,
    val currentRoomName: String
)

private data class ShareRoomResult(
    val roomId: String,
    val roomName: String,
    val success: Boolean
)

private data class ShareBatchSummary(
    val results: List<ShareRoomResult>
) {
    val totalCount: Int get() = results.size
    val successCount: Int get() = results.count { it.success }
    val failureCount: Int get() = totalCount - successCount

    fun toastMessage(context: Context): String {
        return when {
            totalCount == 0 -> context.getString(R.string.share_nothing_sent)
            successCount == totalCount && totalCount == 1 ->
                context.getString(R.string.share_sent_to_room, results.first().roomName)

            successCount == totalCount ->
                context.getString(R.string.share_sent_to_rooms, successCount)

            successCount > 0 ->
                context.getString(R.string.share_sent_partial, successCount, totalCount)

            else ->
                context.getString(R.string.share_failed)
        }
    }
}

@Composable
private fun ShareReceiverScreen(
    sharedContent: SharedContent,
    service: MatrixService,
    onDismiss: () -> Unit,
    onCompleted: (ShareBatchSummary) -> Unit
) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current.applicationContext

    var rooms by remember { mutableStateOf<List<ForwardableRoom>>(emptyList()) }
    var isLoading by remember { mutableStateOf(true) }
    var isSending by remember { mutableStateOf(false) }
    var searchQuery by remember { mutableStateOf("") }
    var selectedRoomIds by remember { mutableStateOf<Set<String>>(emptySet()) }
    var progress by remember { mutableStateOf<ShareBatchProgress?>(null) }
    var transientMessage by remember { mutableStateOf<String?>(null) }
    var composerText by remember {
        mutableStateOf(
            when (sharedContent) {
                is SharedContent.Text -> sharedContent.text
                is SharedContent.SingleFile -> sharedContent.caption.orEmpty()
                is SharedContent.MultipleFiles -> sharedContent.caption.orEmpty()
            }
        )
    }

    LaunchedEffect(Unit) {
        rooms = loadForwardableRooms(service).sortedBy { it.name.lowercase() }
        isLoading = false
    }

    LaunchedEffect(transientMessage) {
        transientMessage?.let { message ->
            Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
            transientMessage = null
        }
    }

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

    var shareFiles by remember {
        mutableStateOf(
            when (sharedContent) {
                is SharedContent.Text -> emptyList()
                is SharedContent.SingleFile -> listOf(
                    SharedFile(sharedContent.uri, sharedContent.mimeType, sharedContent.fileName)
                )
                is SharedContent.MultipleFiles -> sharedContent.files
            }
        )
    }

    val previewAttachments = remember(shareFiles) {
        shareFiles.map { file ->
            AttachmentData(
                path = file.uri.toString(),
                mimeType = file.mimeType,
                fileName = file.fileName,
                sizeBytes = 0,
            )
        }
    }

    fun sendShare() {
        if (selectedRooms.isEmpty() || isSending) return
        if (sharedContent !is SharedContent.Text && shareFiles.isEmpty()) return

        scope.launch {
            isSending = true

            val effective = when (sharedContent) {
                is SharedContent.MultipleFiles -> sharedContent.copy(files = shareFiles)
                else -> sharedContent
            }
            val prepared = try {
                prepareSharedContent(context, effective, composerText)
            } catch (_: Exception) {
                null
            }

            if (prepared == null) {
                isSending = false
                transientMessage = context.getString(R.string.share_could_not_read)
                return@launch
            }

            try {
                val results = mutableListOf<ShareRoomResult>()

                selectedRooms.forEachIndexed { index, room ->
                    progress = ShareBatchProgress(
                        currentRoomIndex = index + 1,
                        totalRooms = selectedRooms.size,
                        currentRoomName = room.name
                    )

                    val success = sendPreparedSharedContent(
                        service = service,
                        roomId = room.roomId,
                        content = prepared
                    )

                    results += ShareRoomResult(
                        roomId = room.roomId,
                        roomName = room.name,
                        success = success
                    )
                }

                onCompleted(ShareBatchSummary(results))
            } finally {
                progress = null
                isSending = false
                prepared.cleanup()
            }
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.share_title)) },
                navigationIcon = {
                    IconButton(
                        onClick = onDismiss,
                        enabled = !isSending
                    ) {
                        Icon(painterResource(Res.drawable.ic_close), contentDescription = stringResource(R.string.share_cancel))
                    }
                }
            )
        },
        bottomBar = {
            Column {
                progress?.let { currentProgress ->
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
                    value = composerText,
                    enabled = !isSending && selectedRooms.isNotEmpty() &&
                        (sharedContent is SharedContent.Text || shareFiles.isNotEmpty()),
                    isOffline = false,
                    replyingTo = null,
                    editing = null,
                    attachments = previewAttachments,
                    isUploadingAttachment = false,
                    onValueChange = { composerText = it },
                    onSend = { sendShare() },
                    onCancelReply = {},
                    onCancelEdit = {},
                    onRemoveAttachment = { index ->
                        shareFiles = shareFiles.filterIndexed { i, _ -> i != index }
                    },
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
            if (selectedRooms.isNotEmpty()) {
                SelectedRoomsRow(
                    rooms = selectedRooms,
                    enabled = !isSending,
                    onRemove = { roomId ->
                        selectedRoomIds = selectedRoomIds - roomId
                    }
                )
            }

            RoomSelectionList(
                rooms = filteredRooms,
                selectedRoomIds = selectedRoomIds,
                searchQuery = searchQuery,
                onSearchChange = { searchQuery = it },
                onRoomToggle = { roomId ->
                    selectedRoomIds = if (roomId in selectedRoomIds) {
                        selectedRoomIds - roomId
                    } else {
                        selectedRoomIds + roomId
                    }
                },
                isLoading = isLoading,
                enabled = !isSending,
                modifier = Modifier.weight(1f)
            )
        }
    }
}

private suspend fun prepareSharedContent(
    context: Context,
    content: SharedContent,
    composerText: String
): PreparedSharedContent = withContext(Dispatchers.IO) {
    when (content) {
        is SharedContent.Text -> {
            PreparedSharedContent.Text(composerText)
        }

        is SharedContent.SingleFile -> {
            val tempFile = copyUriToTempFile(context, content.uri, content.fileName)
            PreparedSharedContent.SingleFile(
                file = tempFile,
                mimeType = content.mimeType,
                fileName = content.fileName,
                caption = composerText.ifBlank { null }
            )
        }

        is SharedContent.MultipleFiles -> {
            PreparedSharedContent.MultipleFiles(
                files = content.files.map { file ->
                    PreparedSharedFile(
                        file = copyUriToTempFile(context, file.uri, file.fileName),
                        mimeType = file.mimeType,
                        fileName = file.fileName
                    )
                },
                comment = composerText.ifBlank { null }
            )
        }
    }
}

private fun PreparedSharedContent.cleanup() {
    when (this) {
        is PreparedSharedContent.Text -> Unit
        is PreparedSharedContent.SingleFile -> file.delete()
        is PreparedSharedContent.MultipleFiles -> files.forEach { it.file.delete() }
    }
}

private suspend fun sendPreparedSharedContent(
    service: MatrixService,
    roomId: String,
    content: PreparedSharedContent
): Boolean = withContext(Dispatchers.IO) {
    val port: MatrixPort = service.portOrNull ?: return@withContext false
    if (!service.isLoggedIn()) return@withContext false

    try {
        when (content) {
            is PreparedSharedContent.Text -> {
                port.send(roomId, content.text).isSuccess
            }

            is PreparedSharedContent.SingleFile -> {
                val success = port.sendAttachmentFromPath(
                    roomId = roomId,
                    path = content.file.absolutePath,
                    mime = content.mimeType,
                    filename = content.fileName,
                    caption = content.caption,
                    formattedCaption = null,
                    replyToEventId = null,
                    onProgress = null
                )

                success
            }

            is PreparedSharedContent.MultipleFiles -> {
                var allSuccess = true

                if (!content.comment.isNullOrBlank()) {
                    if (port.send(roomId, content.comment).isSuccess.not()) allSuccess = false
                }

                for (file in content.files) {
                    val success = port.sendAttachmentFromPath(
                        roomId = roomId,
                        path = file.file.absolutePath,
                        mime = file.mimeType,
                        filename = file.fileName,
                        onProgress = null
                    )
                    if (!success) allSuccess = false
                }

                allSuccess
            }
        }
    } catch (_: Exception) {
        false
    }
}

private fun copyUriToTempFile(
    context: Context,
    uri: Uri,
    fileName: String
): File {
    val tempDir = File(context.cacheDir, "share_temp").apply { mkdirs() }
    val safeName = "${UUID.randomUUID()}_$fileName"
    val tempFile = File(tempDir, safeName)

    context.contentResolver.openInputStream(uri)?.use { input ->
        FileOutputStream(tempFile).use { output ->
            input.copyTo(output)
        }
    } ?: error("Could not open shared content")

    return tempFile
}
