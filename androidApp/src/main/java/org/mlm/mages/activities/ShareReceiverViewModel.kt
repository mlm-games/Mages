package org.mlm.mages.activities

import android.content.Context
import android.content.Intent
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.mlm.mages.MatrixService
import org.mlm.mages.R
import org.mlm.mages.matrix.MatrixPort
import org.mlm.mages.ui.ForwardableRoom
import org.mlm.mages.ui.components.AttachmentData
import org.mlm.mages.ui.loadForwardableRooms

internal data class ShareBatchProgress(val currentRoomIndex: Int, val totalRooms: Int, val currentRoomName: String)
internal data class ShareNotice(val message: String?, val close: Boolean = false)

internal class ShareReceiverViewModel(
    private val context: Context,
    private val service: MatrixService,
    intent: Intent,
) : ViewModel() {
    private lateinit var port: MatrixPort
    private val deliveries = mutableMapOf<String, RoomShare>()

    var draft by mutableStateOf(ShareDraft(""))
        private set
    var rooms by mutableStateOf<List<ForwardableRoom>>(emptyList())
        private set
    var selectedRoomIds by mutableStateOf<Set<String>>(emptySet())
        private set
    var loading by mutableStateOf(true)
        private set
    var busy by mutableStateOf(false)
        private set
    var progress by mutableStateOf<ShareBatchProgress?>(null)
        private set
    var notice by mutableStateOf<ShareNotice?>(null)

    init {
        viewModelScope.launch {
            val incoming = withContext(Dispatchers.IO) {
                runCatching { context.contentResolver.readShare(intent) }.getOrNull()
            }
            if (incoming == null) {
                notice = ShareNotice(context.getString(R.string.share_could_not_read), close = true)
                return@launch
            }
            draft = incoming
            val client = try {
                if (service.initFromDisk() && service.isLoggedIn()) service.portOrNull else null
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
            if (client == null) {
                notice = ShareNotice(context.getString(R.string.share_failed), close = true)
                return@launch
            }
            port = client
            rooms = loadForwardableRooms(client).sortedBy { it.name.lowercase() }
            loading = false
        }
    }

    fun toggleRoom(roomId: String) {
        if (busy) return
        selectedRoomIds = if (roomId in selectedRoomIds) selectedRoomIds - roomId else selectedRoomIds + roomId
    }

    fun editText(text: String) {
        if (!busy) draft = draft.copy(text = text)
    }

    fun removeAttachment(index: Int) {
        if (busy || index !in draft.attachments.indices) return
        deliveries.values.forEach { it.removeAttachment(index) }
        draft = draft.copy(attachments = draft.attachments.filterIndexed { i, _ -> i != index })
    }

    fun addFiles(load: suspend () -> List<AttachmentData>) {
        if (loading || busy) return
        busy = true
        viewModelScope.launch {
            try {
                val files = load()
                draft = draft.copy(attachments = draft.attachments + files)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                notice = ShareNotice(context.getString(R.string.share_could_not_read))
            } finally {
                busy = false
            }
        }
    }

    fun submit() {
        if (loading || busy || notice?.close == true) return
        val destinations = rooms.filter { it.roomId in selectedRoomIds }
        val submission = draft
        if (destinations.isEmpty() || (submission.text.isBlank() && submission.attachments.isEmpty())) return
        val firstUpload = destinations.minOf { deliveries[it.roomId]?.firstUpload ?: 0 }
        busy = true
        viewModelScope.launch {
            try {
                notice = submission.withPreparedFiles(context, firstUpload) { prepared ->
                    deliver(prepared, destinations)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                notice = ShareNotice(context.getString(R.string.share_could_not_read))
            } finally {
                progress = null
                busy = false
            }
        }
    }

    private suspend fun deliver(prepared: ShareDraft, destinations: List<ForwardableRoom>): ShareNotice {
        var sent = 0
        destinations.forEachIndexed { index, room ->
            if (service.portOrNull !== port || !service.isLoggedIn()) {
                return ShareNotice(context.getString(R.string.share_failed), close = true)
            }
            if (index == 0 && prepared.attachments.isNotEmpty() && deliveries.isEmpty()) {
                if (port.sendQueueSetEnabled(true).isFailure) return ShareNotice(context.getString(R.string.share_failed))
            }
            progress = ShareBatchProgress(index + 1, destinations.size, room.name)
            val delivery = deliveries.getOrPut(room.roomId) { RoomShare(room.roomId) }
            val success = try {
                delivery.send(port, prepared)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                false
            }
            if (success) {
                sent++
                selectedRoomIds = selectedRoomIds - room.roomId
                deliveries.remove(room.roomId)
            }
        }
        return when {
            sent == 0 -> ShareNotice(context.getString(R.string.share_failed))
            sent < destinations.size -> ShareNotice(context.getString(R.string.share_sent_partial, sent, destinations.size))
            else -> ShareNotice(null, close = true)
        }
    }
}
