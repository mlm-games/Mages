
package org.mlm.mages

import kotlinx.serialization.Serializable
import org.mlm.mages.matrix.EventType
import org.mlm.mages.matrix.PollData
import org.mlm.mages.matrix.ReactionSummary
import org.mlm.mages.matrix.SendState

@Serializable
data class ReadReceiptUser(
    var userId: String,
    var tsMs: Long? = null,
)

@Serializable
data class MessageEvent(
    var itemId: String,
    var eventId: String,
    var roomId: String,
    var sender: String,
    var senderDisplayName: String? = null,
    var senderAvatarUrl: String? = null,
    var body: String,
    var formattedBody: String? = null,
    var mentionedUserIds: List<String> = emptyList(),
    var mentionsRoom: Boolean = false,
    var timestampMs: Long,
    var sendState: SendState? = null,
    var editSendState: SendState? = null,
    var redactionSendState: SendState? = null,
    var txnId: String? = null,
    var replyToEventId: String? = null,
    var replyToSender: String? = null,
    var replyToSenderDisplayName: String? = null,
    var replyToBody: String? = null,
    var replyPreview: ReplyPreview? = null,
    var attachment: AttachmentInfo? = null,
    var sticker: StickerInfo? = null,
    var threadRootEventId: String? = null,
    var threadReplyCount: Int? = null,
    var threadReplyIsFallback: Boolean = false,
    var isEdited: Boolean = false,
    var pollData: PollData? = null,
    var reactions: List<ReactionSummary> = emptyList(),
    var eventType: EventType = EventType.Message,
    var isRedacted: Boolean = false,
    var redactedAtMs: Long? = null,
    var stateEventType: String? = null,
    var callType: String? = null,
    var callDeclined: Boolean = false,
    var liveLocation: LiveLocationEvent? = null,
    var rawJson: String? = null,
    var delayId: String? = null,
    var shield: MessageShield? = null,
    var sendFailure: SendFailureReason? = null,
    var utd: UtdInfo? = null,
    var readReceipts: List<ReadReceiptUser> = emptyList(),
)

val MessageEvent.thumbKey: String?
    get() {
        val pending = txnId ?: itemId
        return when {
            eventId.isNotBlank() -> eventId
            pending.isNotBlank() -> "pending:$pending"
            else -> null
        }
    }

fun thumbToBridge(event: MessageEvent, thumbs: Map<String, String>): String? {
    val txn = event.txnId ?: return null
    if (event.eventId.isBlank() || event.eventId in thumbs) return null
    return thumbs["pending:$txn"]
}

fun MessageEvent.withBridgedThumb(thumbs: Map<String, String>): Map<String, String>? {
    val path = thumbToBridge(this, thumbs) ?: return null
    val pendingKey = txnId?.let { "pending:$it" }
    val bridged = thumbs + (eventId to path)
    return if (pendingKey != null) bridged - pendingKey else bridged
}

@Serializable
enum class ReplyPreviewKind {
    Text,
    Image,
    Video,
    Audio,
    Voice,
    File,
    Sticker,
    Poll,
    Call,
    VoiceCall,
    VideoCall,
    Location,
    LiveLocation,
    Redacted,
    Encrypted,
    Unsupported,
}

@Serializable
data class ReplyPreview(
    val kind: ReplyPreviewKind,
    val text: String? = null,
    val attachment: AttachmentInfo? = null,
    val sticker: StickerInfo? = null,
)

/** OpenGraph data for a link; [imageMxcUri] is an MXC URI, not an HTTP URL. */
@Serializable
data class LinkPreview(
    val url: String,
    val title: String? = null,
    val description: String? = null,
    val siteName: String? = null,
    val imageMxcUri: String? = null,
    val imageMimeType: String? = null,
    val imageAlt: String? = null,
    val imageWidth: Int? = null,
    val imageHeight: Int? = null,
    val imageSizeBytes: Long? = null,
)

@Serializable
enum class ShieldLevel { Red, Grey }

@Serializable
enum class ShieldCode {
    AuthenticityNotGuaranteed, UnknownDevice, UnsignedDevice, UnverifiedIdentity,
    VerificationViolation, MismatchedSender, SentInClear
}

@Serializable
data class MessageShield(val level: ShieldLevel, val code: ShieldCode)

@Serializable
enum class SendFailureReason {
    UnknownDevice, UnverifiedDevice, UserIdentityMismatch, UnableToDecrypt, TooLarge, Unknown
}

@Serializable
data class UtdInfo(val algorithmKnown: Boolean, val isMegolm: Boolean)

@Serializable
data class RoomSummary(
    val id: String,
    val name: String,
    val avatarUrl: String? = null,
    val isDm: Boolean = false,
    val isEncrypted: Boolean = false,
)

@Serializable
data class LiveLocationEvent(
    val userId: String,
    val geoUri: String,
    val tsMs: Long,
    val isLive: Boolean,
    val beaconInfoEventId: String = "",
)

@Serializable
enum class AttachmentKind { Image, Video, Audio, File }

@Serializable
data class EncFile(
    val url: String,
    val json: String
)

@Serializable
data class AttachmentInfo(
    val kind: AttachmentKind,
    val mxcUri: String,
    val fileName: String? = null,
    val mime: String? = null,
    val sizeBytes: Long? = null,
    val width: Int? = null,
    val height: Int? = null,
    val durationMs: Long? = null,
    val thumbnailMxcUri: String? = null,
    val encrypted: EncFile? = null,
    val thumbnailEncrypted: EncFile? = null,
    val waveform: List<Float>? = null,
    val isVoice: Boolean? = null,
    val blurhash: String? = null,
)

/**
 * MSC2530 leaves the event `body` holding the filename when no caption was typed,
 * so the filename is not a caption. Used by both the room bubble and notifications
 * so the two never disagree about whether there is a caption.
 */
fun AttachmentInfo.captionOr(body: String): String? {
    val text = body.trim()
    val name = fileName?.trim()
    return text.takeIf { it.isNotEmpty() && name != null && it != name }
}

@Serializable
data class StickerInfo(
    val mxcUri: String,
    val mime: String? = null,
    val sizeBytes: Long? = null,
    val width: Int? = null,
    val height: Int? = null,
    val thumbnailMxcUri: String? = null,
    val encrypted: EncFile? = null,
    val thumbnailEncrypted: EncFile? = null,
    val isAnimated: Boolean? = null,
    val blurhash: String? = null,
)
