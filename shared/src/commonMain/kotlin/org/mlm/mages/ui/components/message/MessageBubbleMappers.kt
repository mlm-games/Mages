package org.mlm.mages.ui.components.message

import mages.shared.generated.resources.*
import org.mlm.mages.AttachmentKind
import org.mlm.mages.MessageEvent
import org.mlm.mages.ReplyPreviewKind
import org.mlm.mages.captionOr
import org.mlm.mages.matrix.EventType
import org.mlm.mages.settings.ThreadUnreadIndicator
import org.mlm.mages.ui.components.timeline.TimelineContent
import org.mlm.mages.ui.util.formatBytes
import androidx.compose.runtime.Composable
import org.jetbrains.compose.resources.stringResource
import mages.shared.generated.resources.Res

private fun MessageEvent.toMediaCaption(): String? = attachment?.captionOr(body)

private fun buildAttachmentSubtitle(mime: String?, sizeBytes: Long?): String? {
    val parts = buildList {
        formatBytes(sizeBytes)?.let { add(it) }
        mime?.takeIf { it.isNotBlank() }?.let { add(it) }
    }
    return parts.takeIf { it.isNotEmpty() }?.joinToString(" • ")
}

@Composable
private fun MessageEvent.toAttachmentUi(
    resolvedPreviewPath: String?,
    previewBlocked: Boolean,
    resolvedAudioPath: String?,
    resolvedAudioWaveform: List<Float>,
): MessageAttachmentUi? {
    val info = attachment ?: return null
    val caption = toMediaCaption()
    val captionFormattedBody = formattedBody?.takeIf { it.isNotBlank() && caption != null }

    return when (val kind = info.kind) {
        AttachmentKind.File -> MessageAttachmentUi.File(
            fileName = info.fileName,
            mime = info.mime,
            sizeBytes = info.sizeBytes,
            title = info.fileName?.takeIf { it.isNotBlank() }
                ?: body.trim().ifBlank { stringResource(Res.string.file) },
            subtitle = buildAttachmentSubtitle(info.mime, info.sizeBytes),
            caption = caption,
            captionFormattedBody = captionFormattedBody,
        )
        AttachmentKind.Image -> MessageAttachmentUi.Image(
            previewPath = resolvedPreviewPath,
            width = info.width,
            height = info.height,
            caption = caption,
            captionFormattedBody = captionFormattedBody,
            blurhash = info.blurhash,
            previewBlocked = previewBlocked,
            mime = info.mime,
        )
        AttachmentKind.Video -> MessageAttachmentUi.Video(
            previewPath = resolvedPreviewPath,
            width = info.width,
            height = info.height,
            durationMs = info.durationMs,
            caption = caption,
            captionFormattedBody = captionFormattedBody,
            blurhash = info.blurhash,
            previewBlocked = previewBlocked,
        )
        AttachmentKind.Audio -> MessageAttachmentUi.Audio(
            filePath = resolvedAudioPath,
            durationMs = info.durationMs,
            waveform = resolvedAudioWaveform.ifEmpty { info.waveform.orEmpty() },
            caption = caption,
            captionFormattedBody = captionFormattedBody,
            fileName = info.fileName,
            mime = info.mime,
            sizeBytes = info.sizeBytes,
            title = info.fileName?.takeIf { it.isNotBlank() }
                ?: body.trim().ifBlank { stringResource(Res.string.audio) },
            subtitle = buildAttachmentSubtitle(info.mime, info.sizeBytes),
            // MSC3245 voice marker
            isVoice = info.isVoice == true,
        )
    }
}

@Composable
internal fun TimelineContent.Bubble.toBubbleModel(
    ctx: MessageBubbleRenderContext
): MessageBubbleModel {
    val event = event
    val stickerData = event.sticker?.let {
        MessageStickerUi(
            thumbPath = ctx.resolvedPreviewPath,
            width = it.width,
            height = it.height,
            mime = it.mime,
            blurhash = it.blurhash,
            previewBlocked = ctx.previewBlocked,
        )
    }
    val toRedactedEvent = event.replyPreview?.kind == ReplyPreviewKind.Redacted
    val deletedLabel = stringResource(Res.string.message_deleted)
    return MessageBubbleModel(
        eventId = event.eventId,
        isMine = ctx.isMine,
        // The core renders redactions with an English placeholder; the bubble
        // shows the localized label instead.
        body = when {
            event.isRedacted -> deletedLabel
            stickerData != null -> ""
            else -> event.body
        },
        formattedBody = if (event.isRedacted) null else event.formattedBody,
        sender = if (ctx.senderVisible) MessageSenderUi(
            id = event.sender,
            displayName = event.senderDisplayName,
            avatarPath = ctx.avatarPath,
            role = ctx.senderRoles[event.sender],
        ) else null,
        timestamp = event.timestampMs,
        isDm = ctx.isDm,
        showMessageAvatars = ctx.showMessageAvatars,
        showUsernameInDms = ctx.showUsernameInDms,
        showSenderRole = ctx.showSenderRole,
        grouping = MessageGroupingUi(
            groupedWithPrev = ctx.groupedWithPrev,
            groupedWithNext = ctx.groupedWithNext,
        ),
        reactions = ctx.reactions,
        reactionAvatarsByUserId = ctx.reactionAvatarsByUserId,
        showReactionAvatars = ctx.showReactionAvatars,
        reactionImagePaths = ctx.reactionImagePaths,
        reactionShortcodes = ctx.reactionShortcodes,
        reply = when {
            // MSC3440 fallback replies exist only to give unthreaded clients a
            // reply chain.
            event.threadReplyIsFallback -> null
            else -> MessageReplyUi(
                sender = event.replyToSenderDisplayName,
                // `replyToBody` carries the core's English placeholder, so the
                // localized label has to win over it.
                body = if (toRedactedEvent) deletedLabel else event.replyToBody,
                preview = event.replyPreview?.let { preview ->
                    if (toRedactedEvent) preview.copy(text = deletedLabel) else preview
                },
                previewPath = ctx.resolvedReplyPreviewPath,
            )
        },
        sendState = event.sendState,
        sendFailure = event.sendFailure,
        editSendState = event.editSendState,
        redactionSendState = event.redactionSendState,
        attachment = event.toAttachmentUi(
            resolvedPreviewPath = ctx.resolvedPreviewPath,
            previewBlocked = ctx.previewBlocked,
            resolvedAudioPath = ctx.resolvedAudioPath,
            resolvedAudioWaveform = ctx.resolvedAudioWaveform,
        ),
        sticker = stickerData,
        download = ctx.download,
        isSticker = stickerData != null,
        isEdited = event.isEdited,
        isPinned = ctx.isPinned,
        isRedacted = event.isRedacted,
        isEmote = event.eventType == EventType.Emote && !event.isRedacted,
        emoteSenderName = event.senderDisplayName?.takeIf { it.isNotBlank() } ?: event.sender,
        poll = event.pollData,
        thread = ctx.threadCount?.let { count ->
            val unread = ctx.threadUnread?.takeIf {
                ctx.threadUnreadIndicator != ThreadUnreadIndicator.Off && it.hasUnread
            }
            MessageThreadUi(
                count = count,
                showCount = ctx.showThreadReplyCount,
                unreadCount = unread?.count ?: 0,
                unreadIndicator = ctx.threadUnreadIndicator,
            )
        },
        linkPreview = if (toRedactedEvent) null else ctx.resolvedLinkPreview,
        linkPreviewImage = if (toRedactedEvent) null else ctx.resolvedLinkPreviewImage,
        variant = ctx.variant,
        mentions = ctx.resolvedMentions,
        mentionsRoom = event.mentionsRoom,
    )
}
