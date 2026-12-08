package org.mlm.mages.ui.components.message

import org.jetbrains.compose.resources.painterResource
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import coil3.compose.LocalPlatformContext
import coil3.request.ImageRequest
import coil3.request.crossfade
import com.github.panpf.sketch.AsyncImage as SketchAsyncImage
import io.github.mlmgames.settings.core.annotations.SettingPlatform
import io.github.mlmgames.settings.core.platform.currentPlatform
import mages.shared.generated.resources.*
import org.jetbrains.compose.resources.stringResource
import org.mlm.mages.ReplyPreview
import org.mlm.mages.ReplyPreviewKind
import org.mlm.mages.SendFailureReason
import org.mlm.mages.matrix.MemberRole
import org.mlm.mages.matrix.SendState
import org.mlm.mages.settings.ThreadUnreadIndicator
import org.mlm.mages.ui.theme.Limits
import org.mlm.mages.ui.components.blurHashBackground
import org.mlm.mages.ui.components.core.Avatar
import org.mlm.mages.ui.components.core.FormattedBodyText
import org.mlm.mages.ui.components.core.MentionRef
import org.mlm.mages.ui.components.core.memberRoleLabel
import org.mlm.mages.ui.components.core.formatDisplayName
import org.mlm.mages.ui.components.composer.escapeHtml
import org.mlm.mages.platform.isTgsSticker
import org.mlm.mages.ui.components.rememberBlurHashImage
import org.mlm.mages.ui.components.sticker.TgsSticker
import org.mlm.mages.ui.theme.Sizes
import org.mlm.mages.ui.components.voice.VoiceMessageBubble
import org.mlm.mages.ui.theme.Spacing
import org.mlm.mages.ui.theme.messageBubbleColors
import org.mlm.mages.ui.util.formatDuration
import org.mlm.mages.ui.util.formatTime
import org.mlm.mages.ui.util.isAnimatedImageMime
import org.mlm.mages.ui.util.secondaryClick
import kotlin.math.min
import org.jetbrains.compose.resources.pluralStringResource

@Composable
fun TimelineSenderAvatar(
    senderDisplayName: String?,
    senderAvatarUrl: String?,
    senderId: String,
    size: Dp = Sizes.iconMedium,
    onClick: (() -> Unit)? = null,
    onClickLabel: String? = null,
) {
    Avatar(
        name = senderDisplayName ?: senderId,
        avatarPath = senderAvatarUrl,
        size = size,
        colorKey = senderId,
        onClick = onClick,
        onClickLabel = onClickLabel
    )
}

@Composable
private fun SenderName(
    name: String,
    onSenderClick: (() -> Unit)?,
    modifier: Modifier = Modifier,
    senderId: String = "",
    avatarPath: String? = null,
    showAvatar: Boolean = false,
    role: MemberRole? = null,
) {
    var truncated by remember { mutableStateOf(false) }
    var showingFullName by remember { mutableStateOf(false) }
    val fullNameLabel = stringResource(Res.string.sender_name_show_full_name)
    val profileLabel = stringResource(Res.string.profile)
    val canAct = truncated || onSenderClick != null
    // A shortened name is the only thing the label can show, so a tap opens the
    // full name and the profile keeps the long press.
    val nameModifier = if (canAct) {
        Modifier.combinedClickable(
            onClickLabel = when {
                truncated -> fullNameLabel
                onSenderClick != null -> profileLabel
                else -> null
            },
            onLongClickLabel = profileLabel.takeIf { truncated && onSenderClick != null },
            role = Role.Button,
            onClick = {
                if (truncated) showingFullName = true else onSenderClick?.invoke()
            },
            onLongClick = if (truncated) onSenderClick else null
        )
    } else {
        Modifier
    }

    val label: @Composable (Modifier) -> Unit = { labelModifier ->
        Row(
            modifier = labelModifier,
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Spacing.xs)
        ) {
            Text(
                text = name,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.primary,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                onTextLayout = { truncated = it.hasVisualOverflow },
                modifier = if (showAvatar) Modifier.weight(1f, fill = false) else Modifier
            )
            if (role != null && role != MemberRole.User) {
                Text(
                    text = memberRoleLabel(role),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f),
                    maxLines = 1
                )
            }
        }
    }

    if (showingFullName) {
        AlertDialog(
            onDismissRequest = { showingFullName = false },
            confirmButton = {
                TextButton(onClick = { showingFullName = false }) {
                    Text(stringResource(Res.string.close))
                }
            },
            text = {
                SelectionContainer(
                    modifier = Modifier.verticalScroll(rememberScrollState())
                ) {
                    Text(text = name, style = MaterialTheme.typography.bodyLarge)
                }
            }
        )
    }

    if (showAvatar) {
        Row(
            modifier = modifier,
            verticalAlignment = Alignment.CenterVertically
        ) {
            TimelineSenderAvatar(
                senderDisplayName = name,
                senderAvatarUrl = avatarPath,
                senderId = senderId,
                onClick = onSenderClick,
                onClickLabel = profileLabel
            )
            Spacer(Modifier.width(Spacing.sm))
            label(Modifier.weight(1f, fill = false).then(nameModifier))
        }
    } else {
        label(nameModifier.then(modifier))
    }
}

@Composable
fun MessageBubble(
    model: MessageBubbleModel,
    modifier: Modifier = Modifier,
    onMentionClick: ((String) -> Unit)? = null,
    onClick: (() -> Unit)? = null,
    onLongPress: (() -> Unit)? = null,
    onSecondaryClick: (() -> Unit)? = onLongPress,
    onDoubleClick: (() -> Unit)? = null,
    onReact: ((String) -> Unit)? = null,
    onOpenAttachment: (() -> Unit)? = null,
    onShowPreview: (() -> Unit)? = null,
    onVote: ((String) -> Unit)? = null,
    onScheduleVote: ((String) -> Unit)? = null,
    onEndPoll: (() -> Unit)? = null,
    onScheduleEnd: (() -> Unit)? = null,
    onReplyPreviewClick: (() -> Unit)? = null,
    onOpenThread: (() -> Unit)? = null,
    onSenderClick: (() -> Unit)? = null,
    headerContent: (@Composable ColumnScope.() -> Unit)? = null,
    footerContent: (@Composable ColumnScope.() -> Unit)? = null,
    emotePaths: Map<String, String> = emptyMap(),
) {
    val isMine = model.isMine
    val isEmote = model.isEmote
    val horizontalAlignment = if (isEmote) Alignment.Start else if (isMine) Alignment.End else Alignment.Start

    if (model.isSticker) {
        StickerMessage(
            model = model,
            onClick = onClick,
            onLongPress = onLongPress,
            onSecondaryClick = onSecondaryClick,
            onDoubleClick = onDoubleClick,
            onReact = onReact,
            onOpen = onOpenAttachment,
            onShowPreview = onShowPreview,
            onReplyPreviewClick = onReplyPreviewClick,
            onSenderClick = onSenderClick,
        )
        return
    }

    val isDm = model.isDm
    val showMessageAvatars = model.showMessageAvatars
    val grouping = model.grouping

    val sender = model.sender
    val senderName = sender?.displayName?.takeIf { it.isNotBlank() }
        ?: sender?.id?.takeIf { it.isNotBlank() }?.let(::formatDisplayName)
    val showSenderInfo = !isEmote && !isMine && senderName != null && (
            if (isDm) { model.showUsernameInDms && !grouping.groupedWithPrev } else { !grouping.groupedWithPrev }
            )
    val showSenderAvatar = showSenderInfo && showMessageAvatars && !sender?.id.isNullOrBlank()

    val isRedacted = model.isRedacted
    val threadCount = model.thread?.count?.takeIf { it > 0 }
    val showThreadReplyCount = model.thread?.showCount == true
    val threadUnreadCount = model.thread?.unreadCount?.takeIf { it > 0 } ?: 0
    val threadUnreadIndicator = model.thread?.unreadIndicator ?: ThreadUnreadIndicator.Off
    val reply = model.reply?.takeIf {
        !it.body.isNullOrBlank() || it.preview != null || !it.sender.isNullOrBlank()
    }
    val hasStandaloneBody = model.attachment == null &&
        model.poll == null &&
        model.linkPreview == null &&
        !isRedacted &&
        model.body.isNotBlank() &&
        !(isMine && (
            model.sendState == SendState.Failed ||
                model.editSendState == SendState.Failed ||
                model.redactionSendState == SendState.Failed
            ))

    val bubbleColors = messageBubbleColors(isMine, isRedacted)
    val bubbleContainerColor = if (isEmote) Color.Transparent else bubbleColors.container
    val bubbleTextColor = if (isEmote) {
        MaterialTheme.colorScheme.onSurfaceVariant
    } else bubbleColors.content
    val bodyStyle = if (isEmote) {
        MaterialTheme.typography.bodyMedium.copy(fontStyle = FontStyle.Italic)
    } else {
        MaterialTheme.typography.bodyMedium
    }
    val emoteName = if (isEmote) {
        (model.emoteSenderName ?: senderName).takeUnless { it.isNullOrBlank() }
            ?.let(::formatDisplayName).orEmpty()
    } else ""
    val emoteNameHtml = if (isEmote) escapeHtml(emoteName) else ""
    val displayBody = if (isEmote) "* $emoteName ${model.body}" else model.body
    val displayFormattedBody = if (!isEmote) {
        model.formattedBody
    } else {
        model.formattedBody?.let { "* $emoteNameHtml $it" }
            ?: "<i>* $emoteNameHtml ${escapeHtml(model.body)}</i>"
    }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(
                horizontal = Spacing.md,
                vertical = if (grouping.groupedWithPrev) 1.dp else 3.dp
            ),
        horizontalAlignment = horizontalAlignment
    ) {
        if (showSenderInfo) {
            SenderName(
                name = senderName.orEmpty(),
                onSenderClick = onSenderClick,
                senderId = sender?.id.orEmpty(),
                avatarPath = sender?.avatarPath,
                showAvatar = showSenderAvatar,
                role = sender?.role.takeIf { model.showSenderRole },
                modifier = Modifier.padding(horizontal = Spacing.md, vertical = 2.dp)
            )
        }

        headerContent?.invoke(this)

        BubbleWidthWrapper(
            fractionOfParent = 0.9f,
            leading = {
                if (isMine && threadCount != null && onOpenThread != null) {
                    ThreadBadge(
                        count = threadCount,
                        showCount = showThreadReplyCount,
                        unreadCount = threadUnreadCount,
                        unreadIndicator = threadUnreadIndicator,
                        onClick = onOpenThread,
                        modifier = Modifier.padding(end = Spacing.xs)
                    )
                }
            },
            trailing = {
                if (!isMine && threadCount != null && onOpenThread != null) {
                    ThreadBadge(
                        count = threadCount,
                        showCount = showThreadReplyCount,
                        unreadCount = threadUnreadCount,
                        unreadIndicator = threadUnreadIndicator,
                        onClick = onOpenThread,
                        modifier = Modifier.padding(start = Spacing.xs)
                    )
                }
            }
        ) {
            Surface(
                color = bubbleContainerColor,
                contentColor = bubbleTextColor,
                shape = bubbleShape(isMine, grouping.groupedWithPrev, grouping.groupedWithNext),
                tonalElevation = if (isEmote || isRedacted) 0.dp else if (isMine) 3.dp else 1.dp,
            ) {
                val timestampContent = @Composable { textColor: Color ->
                    MessageTimeAndStatus(
                        timestamp = model.timestamp,
                        isEdited = model.isEdited,
                        textColor = textColor,
                        isPinned = model.isPinned,
                        isMine = isMine
                    )
                }

                val bodyText = @Composable {
                    TimestampLayout(
                        position = TimestampPosition.Aligned,
                        contentAlignment = horizontalAlignment,
                        timestamp = { timestampContent(bubbleTextColor) },
                    ) {
                        LongMessageBody(
                            formattedBody = displayFormattedBody,
                            fallbackBody = displayBody,
                            emotePaths = emotePaths,
                            color = bubbleTextColor,
                            containerColor = bubbleContainerColor,
                            mentionRefs = model.mentions,
                            mentionsRoom = model.mentionsRoom,
                            onMentionClick = onMentionClick,
                            style = bodyStyle,
                        )
                    }
                }

                Layout(
                    modifier = Modifier
                        .combinedClickable(
                            onClick = { onClick?.invoke() },
                            onLongClick = onLongPress,
                            onDoubleClick = onDoubleClick
                        )
                        .secondaryClick(onSecondaryClick)
                        .padding(Spacing.md),
                    content = {
                        reply?.let {
                            ReplyPreview(
                                isMine = isMine,
                                sender = it.sender,
                                body = it.body,
                                preview = it.preview,
                                previewPath = it.previewPath,
                                onClick = onReplyPreviewClick,
                            )
                        }
                        if (hasStandaloneBody) {
                            bodyText()
                        } else Column(horizontalAlignment = if (reply != null) Alignment.Start else horizontalAlignment) {
                            when (val attachment = model.attachment) {
                                is MessageAttachmentUi.File -> {
                                    FileAttachmentBubble(attachment, isMine, bubbleTextColor, onOpenAttachment, onLongPress)
                                    if (!attachment.caption.isNullOrBlank()) {
                                        Spacer(Modifier.height(Spacing.xs))
                                        if (attachment.caption.trim().startsWith("↷ Forwarded") ||
                                            attachment.captionFormattedBody?.contains("data-mx-forwarded-notice") == true) {
                                            FormattedBodyText(
                                                formattedBody = attachment.captionFormattedBody,
                                                fallbackBody = attachment.caption,
                                                color = bubbleTextColor,
                                                containerColor = bubbleContainerColor,
                                                emotePaths = emotePaths,
                                                mentionRefs = model.mentions,
                                                mentionsRoom = model.mentionsRoom,
                                                onMentionClick = onMentionClick
                                            )
                                            Spacer(Modifier.height(Spacing.xs))
                                            MessageTimeAndStatus(
                                                timestamp = model.timestamp,
                                                isEdited = model.isEdited,
                                                textColor = bubbleTextColor,
                                                isPinned = model.isPinned,
                                                isMine = isMine,
                                                modifier = Modifier.align(horizontalAlignment)
                                            )
                                        } else {
                                            TimestampLayout(
                                                position = TimestampPosition.Aligned,
                                                timestamp = { timestampContent(bubbleTextColor) },
                                            ) {
                                                FormattedBodyText(
                                                    formattedBody = attachment.captionFormattedBody,
                                                    fallbackBody = attachment.caption,
                                                    color = bubbleTextColor,
                                                    containerColor = bubbleContainerColor,
                                                    emotePaths = emotePaths,
                                                    mentionRefs = model.mentions,
                                                    mentionsRoom = model.mentionsRoom,
                                                    onMentionClick = onMentionClick
                                                )
                                            }
                                        }
                                    } else {
                                        Spacer(Modifier.height(Spacing.xs))
                                        MessageTimeAndStatus(
                                            timestamp = model.timestamp,
                                            isEdited = model.isEdited,
                                            textColor = bubbleTextColor,
                                            isPinned = model.isPinned,
                                            isMine = isMine,
                                            modifier = Modifier.align(horizontalAlignment)
                                        )
                                    }
                                }
                                is MessageAttachmentUi.Image -> {
                                    ImageAttachmentBubble(
                                        attachment = attachment,
                                        isMine = isMine,
                                        contentColor = bubbleTextColor,
                                        onOpen = onOpenAttachment,
                                        onShowPreview = onShowPreview,
                                        onLongPress = onLongPress,
                                        timestamp = timestampContent,
                                        containerColor = bubbleContainerColor,
                                        emotePaths = emotePaths,
                                        mentionRefs = model.mentions,
                                        mentionsRoom = model.mentionsRoom,
                                        onMentionClick = onMentionClick
                                    )
                                }
                                is MessageAttachmentUi.Video -> {
                                    VideoAttachmentBubble(
                                        attachment = attachment,
                                        isMine = isMine,
                                        contentColor = bubbleTextColor,
                                        onOpen = onOpenAttachment,
                                        onShowPreview = onShowPreview,
                                        onLongPress = onLongPress,
                                        timestamp = timestampContent,
                                        containerColor = bubbleContainerColor,
                                        emotePaths = emotePaths,
                                        mentionRefs = model.mentions,
                                        mentionsRoom = model.mentionsRoom,
                                        onMentionClick = onMentionClick
                                    )
                                }
                                null -> { /* no attachment */ }
                                is MessageAttachmentUi.Audio -> {
                                    VoiceMessageBubble(
                                        filePath = attachment.filePath,
                                        durationMs = attachment.durationMs ?: 0L,
                                        waveformData = attachment.waveform,
                                        isMine = isMine,
                                        title = attachment.title.takeUnless { attachment.isVoice },
                                        subtitle = attachment.subtitle.takeUnless { attachment.isVoice },
                                    )
                                    if (!attachment.caption.isNullOrBlank()) {
                                        Spacer(Modifier.height(Spacing.xs))
                                        if (attachment.caption.trim().startsWith("↷ Forwarded") ||
                                            attachment.captionFormattedBody?.contains("data-mx-forwarded-notice") == true) {
                                            FormattedBodyText(
                                                formattedBody = attachment.captionFormattedBody,
                                                fallbackBody = attachment.caption,
                                                color = bubbleTextColor,
                                                containerColor = bubbleContainerColor,
                                                emotePaths = emotePaths,
                                                mentionRefs = model.mentions,
                                                mentionsRoom = model.mentionsRoom,
                                                onMentionClick = onMentionClick
                                            )
                                            Spacer(Modifier.height(Spacing.xs))
                                            MessageTimeAndStatus(
                                                timestamp = model.timestamp,
                                                isEdited = model.isEdited,
                                                textColor = bubbleTextColor,
                                                isPinned = model.isPinned,
                                                isMine = isMine,
                                                modifier = Modifier.align(horizontalAlignment)
                                            )
                                        } else {
                                            TimestampLayout(
                                                position = TimestampPosition.Aligned,
                                                timestamp = { timestampContent(bubbleTextColor) },
                                            ) {
                                                FormattedBodyText(
                                                    formattedBody = attachment.captionFormattedBody,
                                                    fallbackBody = attachment.caption,
                                                    color = bubbleTextColor,
                                                    containerColor = bubbleContainerColor,
                                                    emotePaths = emotePaths,
                                                    mentionRefs = model.mentions,
                                                    mentionsRoom = model.mentionsRoom,
                                                    onMentionClick = onMentionClick
                                                )
                                            }
                                        }
                                    } else {
                                        Spacer(Modifier.height(Spacing.xs))
                                        MessageTimeAndStatus(
                                            timestamp = model.timestamp,
                                            isEdited = model.isEdited,
                                            textColor = bubbleTextColor,
                                            isPinned = model.isPinned,
                                            isMine = isMine,
                                            modifier = Modifier.align(horizontalAlignment)
                                        )
                                    }
                                }
                            }

                            if (model.poll != null) {
                                PollBubble(
                                    poll = model.poll,
                                    isMine = isMine,
                                    onVote = { optId -> onVote?.invoke(optId) },
                                    onScheduleVote = onScheduleVote,
                                    onEndPoll = { onEndPoll?.invoke() },
                                    onScheduleEnd = onScheduleEnd
                                )
                                Spacer(Modifier.height(Spacing.xs))
                                MessageTimeAndStatus(
                                    timestamp = model.timestamp,
                                    isEdited = model.isEdited,
                                    textColor = bubbleTextColor,
                                    isPinned = model.isPinned,
                                    isMine = isMine,
                                    modifier = Modifier.align(horizontalAlignment)
                                )
                            } else if (isRedacted) {
                                TimestampLayout(
                                    position = TimestampPosition.Aligned,
                                    timestamp = { timestampContent(bubbleTextColor) },
                                ) {
                                    RedactedBody(
                                        text = model.body,
                                        color = bubbleTextColor.copy(alpha = 0.6f),
                                    )
                                }
                            } else if (model.attachment == null && model.body.isNotBlank()) {
                                bodyText()
                            } else if (model.attachment == null && model.body.isBlank()) {
                                MessageTimeAndStatus(
                                    timestamp = model.timestamp,
                                    isEdited = model.isEdited,
                                    textColor = bubbleTextColor,
                                    isPinned = model.isPinned,
                                    isMine = isMine,
                                    modifier = Modifier.align(horizontalAlignment)
                                )
                            }

                            model.linkPreview?.let { preview ->
                                Spacer(Modifier.height(Spacing.xs))
                                LinkPreviewCard(
                                    preview = preview,
                                    imagePath = model.linkPreviewImage,
                                )
                            }

                            if (isMine) {
                                when {
                                    model.sendState == SendState.Failed -> FailedIndicator(
                                        when (model.sendFailure) {
                                            SendFailureReason.TooLarge -> stringResource(Res.string.message_too_long_short)
                                            else -> stringResource(Res.string.failed_to_send_check_your_internet)
                                        }
                                    )
                                    model.editSendState == SendState.Failed -> FailedIndicator(
                                        stringResource(Res.string.failed_to_save_edit)
                                    )
                                    model.redactionSendState == SendState.Failed -> FailedIndicator(
                                        stringResource(Res.string.failed_to_delete_message)
                                    )
                                }
                            }
                        }
                    }
                ) { measurables, constraints ->
                    val hasReply = measurables.size > 1
                    val looseConstraints = constraints.copy(minWidth = 0)

                    if (hasReply) {
                        val replyMeasurable = measurables[0]
                        val mainMeasurable = measurables.last()

                        val replyIntrinsicWidth = replyMeasurable.maxIntrinsicWidth(constraints.maxHeight)
                            .coerceAtMost(constraints.maxWidth)
                            .coerceAtLeast(0)

                        val mainPlaceable = mainMeasurable.measure(
                            looseConstraints.copy(minWidth = replyIntrinsicWidth)
                        )
                        val contentWidth = mainPlaceable.width

                        val replyPlaceable = replyMeasurable.measure(
                            looseConstraints.copy(minWidth = contentWidth, maxWidth = contentWidth)
                        )

                        val spacing = 8.dp.roundToPx()
                        val totalHeight = replyPlaceable.height + spacing + mainPlaceable.height

                        layout(contentWidth, totalHeight) {
                            replyPlaceable.place(0, 0)
                            mainPlaceable.place(
                                x = 0,
                                y = replyPlaceable.height + spacing
                            )
                        }
                    } else {
                        val mainPlaceable = measurables[0].measure(looseConstraints)
                        layout(mainPlaceable.width, mainPlaceable.height) {
                            mainPlaceable.place(0, 0)
                        }
                    }
                }
            }
        }

        footerContent?.invoke(this)

        Column(
            modifier = Modifier
                .offset(y = (-10).dp) // To show the reactions over the message
                .align(horizontalAlignment),
            horizontalAlignment = horizontalAlignment
        ) {
            if (model.reactions.isNotEmpty()) {
                ReactionChipsRow(
                    chips = model.reactions,
                    avatarPathsByUserId = model.reactionAvatarsByUserId,
                    imagePaths = model.reactionImagePaths,
                    shortcodes = model.reactionShortcodes,
                    showAvatars = model.showReactionAvatars,
                    onClick = onReact,
                    modifier = Modifier.padding(horizontal = Spacing.xs)
                )
            }
        }
    }
}

private fun bubbleShape(isMine: Boolean, groupedWithPrev: Boolean, groupedWithNext: Boolean) = RoundedCornerShape(
    topStart = if (!isMine && groupedWithPrev) 4.dp else 16.dp,
    topEnd = if (isMine && groupedWithPrev) 4.dp else 16.dp,
    bottomStart = if (!isMine && groupedWithNext) 4.dp else 16.dp,
    bottomEnd = if (isMine && groupedWithNext) 4.dp else 16.dp
)

@Composable
internal fun ReplyPreview(
    isMine: Boolean,
    sender: String?,
    body: String?,
    preview: ReplyPreview?,
    previewPath: String? = null,
    showAccent: Boolean = true,
    maxLines: Int = 2,
    onClick: (() -> Unit)? = null,
) {
    val accentHeight = if (
        preview?.kind != null && preview.kind != ReplyPreviewKind.Text
    ) 40.dp else 24.dp
    Surface(
        color = MaterialTheme.colorScheme.surface.copy(alpha = 0.5f),
        shape = RoundedCornerShape(8.dp),
    ) {
        Row(
            modifier = Modifier
                .padding(Spacing.sm)
                .then(if (onClick != null) Modifier.clickable { onClick() } else Modifier),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (showAccent) {
                Box(
                    modifier = Modifier
                        .width(3.dp)
                        .height(accentHeight)
                        .background(MaterialTheme.colorScheme.primary, RoundedCornerShape(2.dp))
                )
                Spacer(Modifier.width(Spacing.sm))
            }
            preview?.takeIf { it.kind != ReplyPreviewKind.Text }?.let {
                ReplyPreviewVisual(it, previewPath)
                Spacer(Modifier.width(Spacing.sm))
            }
            Column(Modifier.weight(1f, fill = false)) {
                if (!sender.isNullOrBlank()) {
                    Text(
                        text = sender,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                Text(
                    text = body?.takeIf { it.isNotBlank() } ?: preview?.text.orEmpty(),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = maxLines,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}

@Composable
private fun ReplyPreviewVisual(preview: ReplyPreview, resolvedPath: String?) {
    val imageSource = resolvedPath
    val icon = when (preview.kind) {
        ReplyPreviewKind.Image -> painterResource(Res.drawable.ic_image)
        ReplyPreviewKind.Video -> painterResource(Res.drawable.ic_videocam)
        ReplyPreviewKind.Audio -> painterResource(Res.drawable.ic_audio_file)
        ReplyPreviewKind.Voice -> painterResource(Res.drawable.ic_mic)
        ReplyPreviewKind.File -> painterResource(Res.drawable.ic_description)
        ReplyPreviewKind.Sticker -> painterResource(Res.drawable.ic_sentiment_satisfied)
        ReplyPreviewKind.Poll -> painterResource(Res.drawable.ic_bar_chart)
        ReplyPreviewKind.Call, ReplyPreviewKind.VoiceCall -> painterResource(Res.drawable.ic_call)
        ReplyPreviewKind.VideoCall -> painterResource(Res.drawable.ic_videocam)
        ReplyPreviewKind.Location, ReplyPreviewKind.LiveLocation -> painterResource(Res.drawable.ic_location_on)
        ReplyPreviewKind.Encrypted -> painterResource(Res.drawable.ic_lock_filled)
        ReplyPreviewKind.Redacted -> painterResource(Res.drawable.ic_delete)
        ReplyPreviewKind.Unsupported -> painterResource(Res.drawable.ic_info)
        ReplyPreviewKind.Text -> null
    }

    Box(
        modifier = Modifier
            .size(40.dp)
            .clip(RoundedCornerShape(8.dp))
            .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.10f)),
        contentAlignment = Alignment.Center,
    ) {
        if (imageSource != null) {
            if (isTgsSticker(preview.sticker?.mime, imageSource)) {
                TgsSticker(
                    source = imageSource,
                    animate = false,
                    contentScale = ContentScale.Fit,
                    modifier = Modifier.fillMaxSize(),
                )
            } else {
                AsyncImage(
                    model = ImageRequest.Builder(LocalPlatformContext.current)
                        .data(imageSource)
                        .crossfade(true)
                        .build(),
                    contentDescription = null,
                    contentScale = if (preview.kind == ReplyPreviewKind.Sticker) {
                        ContentScale.Fit
                    } else {
                        ContentScale.Crop
                    },
                    modifier = Modifier.fillMaxSize(),
                )
            }
        } else if (icon != null) {
            Icon(icon, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
        }
    }
}

@Composable
private fun FileAttachmentBubble(
    attachment: MessageAttachmentUi.File,
    isMine: Boolean,
    contentColor: Color,
    onOpen: (() -> Unit)?,
    onLongPress: (() -> Unit)?,
) {
    val accentColor = if (isMine) MaterialTheme.colorScheme.primary
    else MaterialTheme.colorScheme.secondary

    Box(
        modifier = Modifier
            .widthIn(max = 320.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(contentColor.copy(alpha = 0.08f))
            .border(1.dp, contentColor.copy(alpha = 0.2f), RoundedCornerShape(10.dp))
            .combinedClickable(
                enabled = onOpen != null,
                onClick = { onOpen?.invoke() },
                onLongClick = onLongPress,
            )
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier
                    .size(32.dp)
                    .clip(RoundedCornerShape(6.dp))
                    .background(accentColor.copy(alpha = 0.15f))
            ) {
                Icon(
                    painter = painterResource(Res.drawable.ic_description),
                    contentDescription = null,
                    tint = accentColor,
                    modifier = Modifier.size(18.dp)
                )
            }

            Spacer(Modifier.width(10.dp))

            Column(modifier = Modifier.widthIn(max = 240.dp)) {
                Text(
                    text = attachment.title,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Medium,
                    color = contentColor,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )

                attachment.subtitle?.let { subtitle ->
                    Spacer(Modifier.height(2.dp))
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.labelSmall,
                        color = contentColor.copy(alpha = 0.72f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }
    }
}

@Composable
private fun ImageAttachmentBubble(
    attachment: MessageAttachmentUi.Image,
    isMine: Boolean,
    contentColor: Color,
    onOpen: (() -> Unit)?,
    onLongPress: (() -> Unit)? = null,
    timestamp: @Composable (Color) -> Unit,
    containerColor: Color,
    emotePaths: Map<String, String> = emptyMap(),
    mentionRefs: Map<String, MentionRef> = emptyMap(),
    mentionsRoom: Boolean = false,
    onMentionClick: ((String) -> Unit)? = null,
    onShowPreview: (() -> Unit)? = null,
) {
    val horizontalAlignment = if (isMine) Alignment.End else Alignment.Start

    val previewPath = attachment.previewPath
    val hasCaption = !attachment.caption.isNullOrBlank()
    val blurhashImage = rememberBlurHashImage(attachment.blurhash)
    val previewBlocked = attachment.previewBlocked && previewPath == null

    Column(horizontalAlignment = horizontalAlignment) {
        MediaTile(
            width = attachment.width,
            height = attachment.height,
            blurhashImage = blurhashImage,
            onOpen = onOpen,
            onLongPress = onLongPress,
            modifier = Modifier.align(Alignment.CenterHorizontally),
        ) {
            Box(modifier = Modifier.matchParentSize()) {
                if (previewPath != null) {
                    if (isAnimatedImageMime(attachment.mime) &&
                        currentPlatform != SettingPlatform.ANDROID
                    ) {
                        SketchAsyncImage(
                            uri = previewPath,
                            contentDescription = null,
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.fillMaxSize()
                        )
                    } else {
                        AsyncImage(
                            model = ImageRequest.Builder(LocalPlatformContext.current)
                                .data(previewPath)
                                .crossfade(true)
                                .build(),
                            contentDescription = null,
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.fillMaxSize()
                        )
                    }
                } else if (!previewBlocked) {
                    MediaTilePlaceholder(
                        label = stringResource(Res.string.image),
                        icon = painterResource(Res.drawable.ic_image),
                        contentColor = contentColor,
                    )
                }
                if (previewBlocked) {
                    Box(
                        modifier = Modifier
                            .matchParentSize()
                            .background(Color(0xFF000000).copy(alpha = 0.55f)),
                        contentAlignment = Alignment.Center,
                    ) {
                        TextButton(onClick = { onShowPreview?.invoke() }) {
                            Icon(
                                painter = painterResource(Res.drawable.ic_visibility),
                                contentDescription = stringResource(Res.string.show),
                            )
                        }
                    }
                }
            }
            if (!hasCaption) {
                TimestampBadge(timestamp)
            }
        }
        if (hasCaption) {
            Spacer(Modifier.height(4.dp))
            val caption = attachment.caption!!
            val isForwardedCaption = caption.trim().startsWith("\u21b7 Forwarded") ||
                attachment.captionFormattedBody?.contains("data-mx-forwarded-notice") == true
            if (isForwardedCaption) {
                FormattedBodyText(
                    formattedBody = attachment.captionFormattedBody,
                    fallbackBody = caption,
                    color = contentColor,
                    containerColor = containerColor,
                    emotePaths = emotePaths,
                    mentionRefs = mentionRefs,
                    mentionsRoom = mentionsRoom,
                    onMentionClick = onMentionClick
                )
                Spacer(Modifier.height(4.dp))
                Box(Modifier.align(horizontalAlignment)) {
                    timestamp(contentColor)
                }
            } else {
                TimestampLayout(
                    position = TimestampPosition.Aligned,
                    timestamp = { timestamp(contentColor) },
                ) {
                    FormattedBodyText(
                        formattedBody = attachment.captionFormattedBody,
                        fallbackBody = caption,
                        color = contentColor,
                        containerColor = containerColor,
                        emotePaths = emotePaths,
                        mentionRefs = mentionRefs,
                        mentionsRoom = mentionsRoom,
                        onMentionClick = onMentionClick
                    )
                }
            }
        }
    }
}

private val MEDIA_MAX_WIDTH = 560.dp
private val MEDIA_MIN_HEIGHT = 100.dp
private val MEDIA_MAX_HEIGHT = 360.dp

@Composable
private fun MediaTile(
    width: Int?,
    height: Int?,
    blurhashImage: ImageBitmap?,
    onOpen: (() -> Unit)?,
    onLongPress: (() -> Unit)?,
    modifier: Modifier = Modifier,
    content: @Composable BoxScope.() -> Unit,
) {
    val aspectRatio = if ((width ?: 0) > 0 && (height ?: 0) > 0) {
        (width!!.toFloat() / height!!.toFloat()).coerceIn(0.001f, 10f)
    } else 1.33f

    Box(
        modifier = modifier
            .widthIn(max = MEDIA_MAX_WIDTH)
            .heightIn(min = MEDIA_MIN_HEIGHT, max = MEDIA_MAX_HEIGHT)
            .aspectRatio(aspectRatio, matchHeightConstraintsFirst = false)
            .clip(RoundedCornerShape(8.dp))
            .blurHashBackground(blurhashImage)
            .combinedClickable(
                enabled = onOpen != null || onLongPress != null,
                onClick = {
                    onOpen?.invoke()
                },
                onLongClick = onLongPress,
            ),
        content = content,
    )
}

@Composable
private fun BoxScope.MediaTilePlaceholder(
    label: String,
    icon: Painter,
    contentColor: Color,
) {
    Box(
        modifier = Modifier
            .matchParentSize()
            .border(1.dp, contentColor.copy(alpha = 0.2f), RoundedCornerShape(8.dp)),
        contentAlignment = Alignment.Center,
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Icon(
                painter = icon,
                contentDescription = null,
                tint = contentColor.copy(alpha = 0.7f),
                modifier = Modifier.size(24.dp),
            )
            Spacer(Modifier.height(6.dp))
            Text(
                text = label,
                style = MaterialTheme.typography.bodySmall,
                color = contentColor,
            )
        }
    }
}

@Composable
private fun BoxScope.TimestampBadge(timestamp: @Composable (Color) -> Unit) {
    Box(
        modifier = Modifier
            .align(Alignment.BottomEnd)
            .padding(4.dp)
            .background(
                MaterialTheme.colorScheme.surface.copy(alpha = 0.75f),
                RoundedCornerShape(8.dp)
            )
            .padding(horizontal = 4.dp, vertical = 2.dp)
    ) {
        timestamp(MaterialTheme.colorScheme.onSurface)
    }
}

@Composable
private fun VideoAttachmentBubble(
    attachment: MessageAttachmentUi.Video,
    isMine: Boolean,
    contentColor: Color,
    onOpen: (() -> Unit)?,
    onLongPress: (() -> Unit)? = null,
    timestamp: @Composable (Color) -> Unit,
    containerColor: Color,
    emotePaths: Map<String, String> = emptyMap(),
    mentionRefs: Map<String, MentionRef> = emptyMap(),
    mentionsRoom: Boolean = false,
    onMentionClick: ((String) -> Unit)? = null,
    onShowPreview: (() -> Unit)? = null,
) {
    val horizontalAlignment = if (isMine) Alignment.End else Alignment.Start

    val previewPath = attachment.previewPath
    val hasCaption = !attachment.caption.isNullOrBlank()
    val blurhashImage = rememberBlurHashImage(attachment.blurhash)
    val previewBlocked = attachment.previewBlocked && previewPath == null

    Column(horizontalAlignment = horizontalAlignment) {
        MediaTile(
            width = attachment.width,
            height = attachment.height,
            blurhashImage = blurhashImage,
            onOpen = onOpen,
            onLongPress = onLongPress,
            modifier = Modifier.align(Alignment.CenterHorizontally),
        ) {
            Box(modifier = Modifier.matchParentSize()) {
                if (previewPath != null) {
                    AsyncImage(
                        model = ImageRequest.Builder(LocalPlatformContext.current)
                            .data(previewPath)
                            .crossfade(true)
                            .build(),
                        contentDescription = null,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize()
                    )
                } else if (!previewBlocked) {
                    MediaTilePlaceholder(
                        label = stringResource(Res.string.video),
                        icon = painterResource(Res.drawable.ic_videocam),
                        contentColor = contentColor,
                    )
                }
                if (previewBlocked) {
                    Box(
                        modifier = Modifier
                            .matchParentSize()
                            .background(Color(0xFF000000).copy(alpha = 0.55f)),
                        contentAlignment = Alignment.Center,
                    ) {
                        TextButton(onClick = { onShowPreview?.invoke() }) {
                            Icon(
                                painter = painterResource(Res.drawable.ic_visibility),
                                contentDescription = stringResource(Res.string.show),
                            )
                        }
                    }
                }
            }

            attachment.durationMs?.let { duration ->
                DurationBadge(duration, Modifier.align(Alignment.BottomStart).padding(6.dp))
            }

            if (!hasCaption) {
                TimestampBadge(timestamp)
            }
        }
        if (hasCaption) {
            Spacer(Modifier.height(4.dp))
            val caption = attachment.caption!!
            val isForwardedCaption = caption.trim().startsWith("\u21b7 Forwarded") ||
                attachment.captionFormattedBody?.contains("data-mx-forwarded-notice") == true
            if (isForwardedCaption) {
                FormattedBodyText(
                    formattedBody = attachment.captionFormattedBody,
                    fallbackBody = caption,
                    color = contentColor,
                    containerColor = containerColor,
                    emotePaths = emotePaths,
                    mentionRefs = mentionRefs,
                    mentionsRoom = mentionsRoom,
                    onMentionClick = onMentionClick
                )
                Spacer(Modifier.height(4.dp))
                Box(Modifier.align(horizontalAlignment)) {
                    timestamp(contentColor)
                }
            } else {
                TimestampLayout(
                    position = TimestampPosition.Aligned,
                    timestamp = { timestamp(contentColor) },
                ) {
                    FormattedBodyText(
                        formattedBody = attachment.captionFormattedBody,
                        fallbackBody = caption,
                        color = contentColor,
                        containerColor = containerColor,
                        emotePaths = emotePaths,
                        mentionRefs = mentionRefs,
                        mentionsRoom = mentionsRoom,
                        onMentionClick = onMentionClick
                    )
                }
            }
        }
    }
}

@Composable
private fun StickerMessage(
    model: MessageBubbleModel,
    onClick: (() -> Unit)? = null,
    onLongPress: (() -> Unit)?,
    onSecondaryClick: (() -> Unit)? = onLongPress,
    onDoubleClick: (() -> Unit)?,
    onReact: ((String) -> Unit)?,
    onOpen: (() -> Unit)?,
    onShowPreview: (() -> Unit)?,
    onReplyPreviewClick: (() -> Unit)?,
    onSenderClick: (() -> Unit)?,
) {
    val isMine = model.isMine
    val sticker = model.sticker ?: return
    val previewBlocked = sticker.previewBlocked && sticker.thumbPath == null
    val grouping = model.grouping

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(
                start = if (isMine) 72.dp else Spacing.md,
                end = if (isMine) Spacing.md else 72.dp,
                top = if (grouping.groupedWithPrev) 2.dp else Spacing.sm,
                bottom = 2.dp,
            ),
        horizontalAlignment = if (isMine) Alignment.End else Alignment.Start,
    ) {
        if (!isMine && model.sender != null && !grouping.groupedWithPrev) {
            val sender = model.sender
            val senderName = sender.displayName?.takeIf { it.isNotBlank() }
                ?: sender.id?.takeIf { it.isNotBlank() }?.let(::formatDisplayName)
            if (senderName != null) {
                SenderName(
                    name = senderName,
                    onSenderClick = onSenderClick,
                    senderId = sender.id.orEmpty(),
                    avatarPath = sender.avatarPath,
                    role = sender.role.takeIf { model.showSenderRole },
                    modifier = Modifier.padding(bottom = 2.dp)
                )
            }
        }

        model.reply?.let { reply ->
            val replyBody = reply.body
            val replySender = reply.sender
            if (!replyBody.isNullOrBlank() || reply.preview != null || replySender != null) {
                ReplyPreview(
                    isMine = isMine,
                    sender = replySender,
                    body = replyBody,
                    preview = reply.preview,
                    previewPath = reply.previewPath,
                    onClick = onReplyPreviewClick,
                )
                Spacer(Modifier.height(4.dp))
            }
        }

        val maxStickerSize = 200.dp
        val aspectRatio = if ((sticker.width ?: 0) > 0 && (sticker.height ?: 0) > 0) {
            sticker.width!!.toFloat() / sticker.height!!.toFloat()
        } else 1f
        val blurhashImage = rememberBlurHashImage(sticker.blurhash)

        val timestampContent = @Composable {
            MessageTimeAndStatus(
                timestamp = model.timestamp,
                isEdited = model.isEdited,
                textColor = MaterialTheme.colorScheme.onSurfaceVariant,
                isPinned = model.isPinned,
                isMine = isMine
            )
        }

        TimestampLayout(
            position = TimestampPosition.Overlay,
            timestamp = timestampContent,
            timestampPadding = 2.dp
        ) {
            Box(
                modifier = Modifier
                    .widthIn(max = maxStickerSize)
                    .aspectRatio(aspectRatio, matchHeightConstraintsFirst = false)
                    .blurHashBackground(blurhashImage)
                    .combinedClickable(
                        onClick = {
                            if (onClick != null) onClick()
                            else if (previewBlocked) onShowPreview?.invoke()
                            else onOpen?.invoke()
                        },
                        onLongClick = onLongPress,
                        onDoubleClick = onDoubleClick,
                    )
                    .secondaryClick(onSecondaryClick)
            ) {
                if (sticker.thumbPath != null) {
                    val thumbPath = sticker.thumbPath
                    val mime = sticker.mime?.substringBefore(';')?.trim()?.lowercase()
                    when {
                        isTgsSticker(sticker.mime, thumbPath) -> TgsSticker(
                            source = thumbPath,
                            contentDescription = model.body.takeIf { it.isNotBlank() },
                            animate = true,
                            contentScale = ContentScale.Fit,
                            modifier = Modifier.fillMaxSize(),
                        )
                        isAnimatedImageMime(mime) -> SketchAsyncImage(
                            uri = thumbPath,
                            contentDescription = model.body.takeIf { it.isNotBlank() },
                            contentScale = ContentScale.Fit,
                            modifier = Modifier.fillMaxSize(),
                        )
                        else -> AsyncImage(
                            model = ImageRequest.Builder(LocalPlatformContext.current)
                                .data(thumbPath)
                                .crossfade(true)
                                .build(),
                            contentDescription = model.body.takeIf { it.isNotBlank() },
                            contentScale = ContentScale.Fit,
                            modifier = Modifier.fillMaxSize(),
                        )
                    }
                } else {
                    Box(
                        modifier = Modifier
                            .size(maxStickerSize)
                            .blurHashBackground(blurhashImage)
                            .background(
                                MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.3f),
                                RoundedCornerShape(8.dp)
                            ),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            painter = if (previewBlocked) {
                                painterResource(Res.drawable.ic_visibility)
                            } else {
                                painterResource(Res.drawable.ic_sentiment_satisfied)
                            },
                            contentDescription = stringResource(
                                if (previewBlocked) Res.string.show else Res.string.picker_sticker
                            ),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f),
                            modifier = Modifier.size(48.dp),
                        )
                    }
                }
            }
        }

        if (!model.reactions.isNullOrEmpty()) {
            ReactionChipsRow(
                chips = model.reactions,
                avatarPathsByUserId = model.reactionAvatarsByUserId,
                imagePaths = model.reactionImagePaths,
                shortcodes = model.reactionShortcodes,
                showAvatars = model.showReactionAvatars,
                onClick = onReact,
                modifier = Modifier.offset(y = (-10).dp).padding(horizontal = Spacing.xs)
            )
        }
    }
}

@Composable
private fun ThreadBadge(
    count: Int,
    showCount: Boolean,
    unreadCount: Int,
    unreadIndicator: ThreadUnreadIndicator,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val repliesLabel = pluralStringResource(Res.plurals.reply_count, count, count)
    val a11yLabel = if (unreadIndicator != ThreadUnreadIndicator.Off && unreadCount > 0) {
        "$repliesLabel, $unreadCount ${stringResource(Res.string.unread_only)}"
    } else {
        repliesLabel
    }
    val threadBadge = @Composable {
        Surface(
            onClick = onClick,
            color = MaterialTheme.colorScheme.secondaryContainer,
            shape = if (showCount) RoundedCornerShape(50) else CircleShape,
            modifier = Modifier.semantics { contentDescription = a11yLabel }
        ) {
            if (showCount) {
                Row(
                    modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        painter = painterResource(Res.drawable.ic_gesture),
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSecondaryContainer,
                        modifier = Modifier.size(15.dp)
                    )
                    Spacer(Modifier.width(4.dp))
                    Text(
                        text = count.toString(),
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onSecondaryContainer
                    )
                }
            } else {
                Box(
                    modifier = Modifier.size(24.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        painter = painterResource(Res.drawable.ic_gesture),
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSecondaryContainer,
                        modifier = Modifier.size(16.dp)
                    )
                }
            }
        }
    }

    if (unreadIndicator == ThreadUnreadIndicator.Off || unreadCount <= 0) {
        threadBadge()
        return
    }

    Box(modifier) {
        threadBadge()
        when (unreadIndicator) {
            ThreadUnreadIndicator.Count -> Badge(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .offset(x = 4.dp, y = (-4).dp)
                    .clearAndSetSemantics {}
            ) {
                Text(
                    text = if (unreadCount > Limits.unreadBadgeCap) "${Limits.unreadBadgeCap}+" else unreadCount.toString(),
                    style = MaterialTheme.typography.labelSmall
                )
            }

            ThreadUnreadIndicator.Dot -> Badge(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .offset(x = 4.dp, y = (-4).dp)
                    .clearAndSetSemantics {},
                containerColor = MaterialTheme.colorScheme.surfaceVariant
            ) {
                Text(
                    text = "•",
                    style = MaterialTheme.typography.labelSmall
                )
            }

            ThreadUnreadIndicator.Off -> Unit
        }
    }
}

@Composable
private fun DurationBadge(ms: Long, modifier: Modifier = Modifier) {
    Surface(
        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f),
        shape = RoundedCornerShape(6.dp),
        modifier = modifier
    ) {
        Text(
            text = formatDuration(ms),
            color = MaterialTheme.colorScheme.surface,
            style = MaterialTheme.typography.labelSmall,
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
        )
    }
}

@Composable
private fun FailedIndicator(text: String) {
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = Spacing.xs)) {
        Icon(
            painter = painterResource(Res.drawable.ic_error),
            contentDescription = stringResource(Res.string.failed),
            tint = MaterialTheme.colorScheme.error,
            modifier = Modifier.size(14.dp)
        )
        Spacer(Modifier.width(6.dp))
        Text(
            text = text,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.error
        )
    }
}

@Composable
private fun PinnedIndicator(tint: Color) {
    Icon(
        painter = painterResource(Res.drawable.ic_push_pin_filled),
        contentDescription = stringResource(Res.string.message_pinned),
        tint = tint,
        modifier = Modifier.size(12.dp)
    )
}

@Composable
fun MessageTimeAndStatus(
    timestamp: Long,
    isEdited: Boolean,
    textColor: Color,
    isPinned: Boolean = false,
    isMine: Boolean = false,
    modifier: Modifier = Modifier
) {
    Row(
        modifier = modifier,
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        if (isPinned && !isMine) PinnedIndicator(tint = textColor.copy(alpha = 0.7f))
        Text(
            text = formatTime(timestamp),
            style = MaterialTheme.typography.labelSmall,
            color = textColor.copy(alpha = 0.7f)
        )
        if (isPinned && isMine) PinnedIndicator(tint = textColor.copy(alpha = 0.7f))
        if (isEdited) {
            Text(
                text = stringResource(Res.string.message_edited_suffix),
                style = MaterialTheme.typography.labelSmall,
                color = textColor.copy(alpha = 0.6f)
            )
        }
    }
}

@Composable
private fun RedactedBody(
    text: String,
    color: Color,
) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Icon(
            painter = painterResource(Res.drawable.ic_delete),
            contentDescription = null,
            tint = color,
            modifier = Modifier.size(14.dp)
        )
        Spacer(Modifier.width(4.dp))
        Text(
            text = text,
            style = MaterialTheme.typography.bodyMedium,
            fontStyle = FontStyle.Italic,
            color = color
        )
    }
}

@Composable
fun BubbleWidthWrapper(
    modifier: Modifier = Modifier,
    fractionOfParent: Float = 0.8f,
    leading: @Composable BoxScope.() -> Unit = {},
    trailing: @Composable BoxScope.() -> Unit = {},
    content: @Composable BoxScope.() -> Unit
) {
    Layout(
        content = {
            Box(content = leading)
            Box(content = content)
            Box(content = trailing)
        },
        modifier = modifier
    ) { measurables, constraints ->
        val maxAllowed = (constraints.maxWidth * fractionOfParent).toInt()
        val leadingPlaceable = measurables[0].measure(Constraints())
        val trailingPlaceable = measurables[2].measure(Constraints())
        val sideWidth = leadingPlaceable.width + trailingPlaceable.width
        val childConstraints = constraints.copy(
            minWidth = 0,
            maxWidth = (min(maxAllowed, constraints.maxWidth) - sideWidth).coerceAtLeast(0)
        )
        val mainPlaceable = measurables[1].measure(childConstraints)
        val totalWidth = sideWidth + mainPlaceable.width
        val totalHeight = maxOf(
            mainPlaceable.height,
            leadingPlaceable.height,
            trailingPlaceable.height
        )
        layout(totalWidth, totalHeight) {
            var x = 0
            leadingPlaceable.placeRelative(x, (totalHeight - leadingPlaceable.height) / 2)
            x += leadingPlaceable.width
            mainPlaceable.placeRelative(x, 0)
            x += mainPlaceable.width
            trailingPlaceable.placeRelative(x, (totalHeight - trailingPlaceable.height) / 2)
        }
    }
}
