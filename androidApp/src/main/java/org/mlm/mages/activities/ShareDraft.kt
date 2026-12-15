package org.mlm.mages.activities

import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import androidx.core.content.IntentCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.mlm.mages.matrix.MatrixPort
import org.mlm.mages.ui.components.AttachmentData
import org.mlm.mages.ui.util.guessMimeType
import java.io.File
import java.util.UUID

internal data class ShareDraft(
    val text: String,
    val attachments: List<AttachmentData> = emptyList(),
) {
    suspend fun <T> withPreparedFiles(context: Context, firstUpload: Int, send: suspend (ShareDraft) -> T): T {
        if (firstUpload >= attachments.size) return send(this)
        val temporary = mutableListOf<File>()
        try {
            val files = withContext(Dispatchers.IO) {
                val dir = File(context.cacheDir, "share_temp").apply { mkdirs() }
                attachments.mapIndexed { index, attachment ->
                    ensureActive()
                    if (index < firstUpload) return@mapIndexed attachment
                    if (!attachment.path.startsWith("content://")) {
                        val file = File(attachment.path)
                        check(file.isFile && file.canRead())
                        return@mapIndexed attachment
                    }
                    val file = File.createTempFile("share_", null, dir)
                    temporary += file
                    val input = checkNotNull(context.contentResolver.openInputStream(Uri.parse(attachment.path)))
                    input.use { source -> file.outputStream().use { source.copyTo(it) } }
                    attachment.copy(path = file.absolutePath)
                }
            }
            return send(copy(attachments = files))
        } finally {
            withContext(NonCancellable + Dispatchers.IO) {
                temporary.forEach { it.delete() }
            }
        }
    }
}

internal class RoomShare(private val roomId: String) {
    private data class PendingFile(val txnId: String, val caption: String?)

    private var sentText: String? = null
    private var nextFile = 0
    private var pending: PendingFile? = null
    val firstUpload: Int get() = if (pending == null) nextFile else nextFile + 1

    fun removeAttachment(index: Int) {
        if (index < nextFile) nextFile--
        else if (index == nextFile) pending = null
    }

    suspend fun send(port: MatrixPort, draft: ShareDraft): Boolean {
        val files = draft.attachments
        pending?.let { file ->
            if (!port.retryByTxn(roomId, file.txnId)) return false
            if (file.caption != null) sentText = file.caption
            pending = null
            nextFile++
        }
        val text = draft.text.takeIf { it.isNotBlank() && it != sentText }
        val caption = text.takeIf { files.size == 1 && nextFile == 0 }
        if (text != null && caption == null) {
            if (port.send(roomId, text).isFailure) return false
            sentText = text
        }
        while (nextFile < files.size) {
            val file = files[nextFile]
            val txn = UUID.randomUUID().toString()
            pending = PendingFile(txn, caption)
            val sent = port.sendAttachmentFromPath(
                roomId = roomId,
                path = file.path,
                mime = file.mimeType,
                filename = file.fileName,
                caption = caption,
                txnId = txn,
            )
            if (!sent) return false
            if (caption != null) sentText = caption
            pending = null
            nextFile++
        }
        return true
    }
}

internal fun ContentResolver.readShare(intent: Intent): ShareDraft? {
    val multiple = when (intent.action) {
        Intent.ACTION_SEND -> false
        Intent.ACTION_SEND_MULTIPLE -> true
        else -> return null
    }
    val streams = if (multiple) {
        IntentCompat.getParcelableArrayListExtra(intent, Intent.EXTRA_STREAM, Uri::class.java).orEmpty()
    } else {
        listOfNotNull(IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java))
    }
    val clip = intent.clipData
    val items = if (clip == null) emptyList() else List(clip.itemCount) { clip.getItemAt(it) }
    val text = intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString()?.takeIf { it.isNotBlank() }
        ?: (if (multiple) intent.getCharSequenceArrayListExtra(Intent.EXTRA_TEXT)?.filterNotNull()?.joinToString("\n") else null)
        ?: items.mapNotNull { it.text }.joinToString("\n")
    val type = intent.type
    val isText = type == null || type.startsWith("text/")
    val uris = when {
        streams.isNotEmpty() -> streams
        !multiple && isText && text.isNotBlank() -> emptyList()
        else -> items.mapNotNull { it.uri }
    }
    if (uris.isEmpty()) {
        if (!isText && type != "*/*") return null
        val subject = intent.getStringExtra(Intent.EXTRA_SUBJECT)
        val body = if (subject != null) "$subject\n\n$text" else text
        return if (body.isBlank()) null else ShareDraft(body)
    }
    val attachments = uris.map { uri ->
        if (uri.scheme != ContentResolver.SCHEME_CONTENT || uri.authority.isNullOrEmpty()) return null
        val name = displayName(uri)
        val resolved = if (multiple || type == null || '*' in type) {
            runCatching { getType(uri) }.getOrNull()
        } else null
        val mime = resolved?.takeUnless { it.isBlank() || '*' in it } ?: type?.takeUnless { it.isBlank() || '*' in it }
            ?: MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substringAfterLast('.', "").lowercase())
            ?: guessMimeType(name)
        AttachmentData(path = uri.toString(), mimeType = mime, fileName = name, sizeBytes = 0)
    }
    return ShareDraft(text, attachments)
}

private fun ContentResolver.displayName(uri: Uri): String = runCatching {
    query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
        val index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
        if (index >= 0 && cursor.moveToFirst()) cursor.getString(index) else null
    }
}.getOrNull()?.takeIf { it.isNotBlank() } ?: "shared_file"
