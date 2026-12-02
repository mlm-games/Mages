package org.mlm.mages.ui.components.composer

import org.jetbrains.compose.resources.painterResource
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextRange
import androidx.compose.foundation.text.input.OutputTransformation
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import mages.shared.generated.resources.*
import org.mlm.mages.MessageEvent
import org.mlm.mages.commands.SlashCommandSuggestion
import org.mlm.mages.commands.SlashCommands
import org.mlm.mages.matrix.MEMBER_SUGGESTION_CANDIDATES
import org.mlm.mages.matrix.MEMBER_SUGGESTION_LIMIT
import org.mlm.mages.matrix.MemberSummary
import org.mlm.mages.matrix.matchesNormalizedMemberPrefix
import org.mlm.mages.matrix.matchesNormalizedMemberQuery
import org.mlm.mages.matrix.normalizeMemberQuery
import org.mlm.mages.matrix.sortedForDisplay
import org.mlm.mages.platform.ClipboardAttachmentHandler
import org.mlm.mages.platform.editLatestShortcutHandler
import org.mlm.mages.platform.pasteInterceptor
import org.mlm.mages.platform.sendShortcutHandler
import org.mlm.mages.ui.components.AttachmentData
import org.mlm.mages.ui.components.AttachmentSourceKind
import org.mlm.mages.ui.components.toMagesAttachment
import org.mlm.mages.ui.components.sheets.filterEmojiEntries
import org.mlm.mages.ui.components.voice.VoiceRecorderBar
import org.mlm.mages.ui.theme.Sizes
import org.mlm.mages.ui.theme.Spacing
import org.jetbrains.compose.resources.stringResource

@Composable
fun MessageComposer(
    value: String,
    enabled: Boolean,
    isOffline: Boolean,
    replyingTo: MessageEvent?,
    editing: MessageEvent?,
    isConfirmingEdit: Boolean = false,
    attachments: List<AttachmentData>,
    isUploadingAttachment: Boolean,
    onValueChange: (String) -> Unit,
    onSend: () -> Unit,
    onSendLater: ((Long, Boolean) -> Unit)? = null,
    canOpenSendLater: (suspend () -> Boolean)? = null,
    onCancelReply: () -> Unit,
    onCancelEdit: () -> Unit,
    modifier: Modifier = Modifier,
    onAttach: (() -> Unit)? = null,
    onCancelUpload: (() -> Unit)? = null,
    onRemoveAttachment: ((Int) -> Unit)? = null,
    clipboardHandler: ClipboardAttachmentHandler? = null,
    onAttachmentPasted: ((AttachmentData) -> Unit)? = null,
    enterSendsMessage: Boolean = false,
    enableSlashCommands: Boolean = true,
    developerMode: Boolean = false,
    isInThread: Boolean = false,
    barColor: Color = MaterialTheme.colorScheme.background,
    canMentionRoom: Boolean = false,
    showSendLaterButton: Boolean = false,
    roomAvatarPath: String? = null,
    canEditLatest: Boolean = false,
    onEditLatest: () -> Unit = {},
    roomMembers: List<MemberSummary> = emptyList(),
    avatarPathByUserId: Map<String, String> = emptyMap(),
    isRecordingVoice: Boolean = false,
    onStartVoiceRecording: (() -> Unit)? = null,
    onCancelVoiceRecording: (() -> Unit)? = null,
    onVoiceRecordingComplete: ((filePath: String, durationMs: Long, waveform: List<Float>) -> Unit)? = null,
    emoteSuggestions: List<EmoteSuggestion> = emptyList(),
    resolveEmotePreview: suspend (thumbnailMxcUri: String?, mxcUrl: String, mime: String?, full: Boolean) -> String? = { _, _, _, _ -> null },
    isEncryptedRoom: Boolean = false,
    maxLines: Int = 5,
    maxLinesUnfocused: Int = 5,
) {
    val scope = rememberCoroutineScope()
    val fieldState = remember { TextFieldState() }
    var reportedText by remember { mutableStateOf(value) }
    val mentionEntries = remember { mutableStateListOf<ComposerMention>() }
    val allowSendLater = onSendLater != null && canOpenSendLater != null &&
        editing == null && !isConfirmingEdit

    fun currentFieldValue(): TextFieldValue =
        TextFieldValue(fieldState.text.toString(), fieldState.selection)

    /**
     * What the parent stores. The field itself holds plain text, so the caret can
     * move anywhere a mention is; this is where the mention markdown is rebuilt.
     */
    fun publishableText(): String =
        composerTextWithMentionMarkdown(
            fieldState.text.toString(),
            composerMentionRanges(fieldState, mentionEntries),
        )

    fun publishText() {
        val published = publishableText()
        if (published != reportedText) {
            reportedText = published
            onValueChange(published)
        }
    }

    fun applyFieldValue(updated: TextFieldValue) {
        fieldState.edit {
            replace(0, length, updated.text)
            selection = updated.selection
        }
        publishText()
    }

    LaunchedEffect(Unit) {
        snapshotFlow { fieldState.text.toString() }
            .distinctUntilChanged()
            .collect { publishText() }
    }

    LaunchedEffect(value) {
        if (value == reportedText || value == publishableText()) return@LaunchedEffect
        val draft = composerPlainWithMentions(value)
        mentionEntries.clear()
        mentionEntries.addAll(draft.mentions)
        fieldState.edit {
            replace(0, length, draft.text)
            selection = TextRange(draft.text.length)
            for (range in draft.ranges) {
                addStyle(MENTION_STYLE, range.start, range.end)
            }
        }
        reportedText = value
    }

    val fieldValue = currentFieldValue()

    val mentionQuery = remember(fieldValue) { findMentionQueryInternal(fieldValue) }
    val mentionSuggestions = remember(mentionQuery, roomMembers) {
        if (mentionQuery == null) emptyList() else filterMentionSuggestionsInternal(roomMembers, mentionQuery.query)
    }
    val showRoomMention = canMentionRoom && mentionQuery != null &&
        "room".startsWith(mentionQuery.query, ignoreCase = true)
    val insertQuery = mentionQuery
    val insertValue = fieldValue

    val emoteQuery = remember(fieldValue) { findEmoteQueryInternal(fieldValue) }
    val visibleEmotes = remember(emoteQuery, emoteSuggestions) {
        if (emoteQuery == null) emptyList()
        else if (emoteQuery.query.isEmpty()) emoteSuggestions
        else filterEmoteSuggestionsInternal(emoteSuggestions, emoteQuery.query)
    }
    val visibleEmoji = remember(emoteQuery) {
        if (emoteQuery == null || emoteQuery.query.isEmpty()) emptyList()
        else filterEmojiEntries(emoteQuery.query)
    }
    val emotePickerVisible = emoteQuery != null &&
        (emoteQuery.query.isEmpty() || visibleEmotes.isNotEmpty() || visibleEmoji.isNotEmpty())

    val slashQuery = remember(fieldValue, enableSlashCommands) {
        if (enableSlashCommands) findSlashQueryInternal(fieldValue) else null
    }
    val slashSuggestions = remember(slashQuery, isInThread, developerMode) {
        if (slashQuery == null) {
            emptyList()
        } else {
            SlashCommands.suggestionsFor(slashQuery.query, isInThread, developerMode)
        }
    }

    fun applySlashSuggestion(suggestion: SlashCommandSuggestion) {
        val query = slashQuery ?: return
        val updated = insertSlashCommandInternal(fieldValue, suggestion, query)
        applyFieldValue(updated)
    }

    val slashPopupVisible = mentionQuery == null && emoteQuery == null &&
        slashQuery != null && slashSuggestions.isNotEmpty()
    val acceptSlashSuggestion = if (slashPopupVisible) {
        { applySlashSuggestion(slashSuggestions.first()) }
    } else null

    val outputTransformation = remember { ComposerOutputTransformation() }

    if (isRecordingVoice && onStartVoiceRecording != null && onCancelVoiceRecording != null && onVoiceRecordingComplete != null) {
        VoiceRecorderBar(
            onSend = onVoiceRecordingComplete,
            onCancel = onCancelVoiceRecording,
            modifier = modifier
        )
        return
    }

    Surface(
        color = barColor,
        modifier = modifier.fillMaxWidth()
    ) {
        Column {
            AnimatedVisibility(
                visible = attachments.isNotEmpty() && !isUploadingAttachment,
            ) {
                ComposerAttachmentTray(
                    attachments = attachments,
                    onRemoveAttachment = onRemoveAttachment,
                )
            }

            AnimatedVisibility(visible = mentionQuery != null && (showRoomMention || mentionSuggestions.isNotEmpty())) {
                ComposerMentionPopup(
                    members = mentionSuggestions,
                    avatarPathByUserId = avatarPathByUserId,
                    showRoomMention = showRoomMention,
                    roomAvatarPath = roomAvatarPath,
                    onRoomMentionSelected = {
                        val query = insertQuery
                        if (query != null) {
                            fieldState.insertComposerMention(
                                start = query.start,
                                insertText = mentionInsertText("@room"),
                                label = "@room",
                                userId = ROOM_MENTION_MARKER,
                            )
                            mentionEntries += ComposerMention("@room", ROOM_MENTION_MARKER)
                            publishText()
                        }
                    },
                    onMemberSelected = { member ->
                        val query = insertQuery
                        if (query != null) {
                            val label = memberMentionLabel(member)
                            fieldState.insertComposerMention(
                                start = query.start,
                                insertText = mentionInsertText(label),
                                label = label,
                                userId = member.userId,
                            )
                            mentionEntries += ComposerMention(label, member.userId)
                            publishText()
                        }
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = Spacing.lg)
                        .padding(top = Spacing.xs)
                )
            }

            AnimatedVisibility(visible = slashPopupVisible) {
                ComposerSlashPopup(
                    suggestions = slashSuggestions,
                    onSuggestionSelected = { applySlashSuggestion(it) },
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = Spacing.lg)
                        .padding(top = Spacing.xs)
                )
            }

            AnimatedVisibility(visible = emotePickerVisible) {
                ComposerEmotePopup(
                    query = emoteQuery?.query.orEmpty(),
                    emotes = visibleEmotes,
                    emoji = visibleEmoji,
                    resolvePreview = resolveEmotePreview,
                    showUnencryptedNotice = isEncryptedRoom,
                    onEmoteSelected = { suggestion ->
                        val query = emoteQuery ?: return@ComposerEmotePopup
                        val updated = insertEmoteInternal(fieldValue, suggestion, query)
                        applyFieldValue(updated)
                    },
                    onEmojiSelected = { emoji ->
                        val query = emoteQuery ?: return@ComposerEmotePopup
                        val updated = insertEmojiInternal(fieldValue, emoji, query)
                        applyFieldValue(updated)
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = Spacing.lg)
                        .padding(top = Spacing.xs)
                )
            }

            ComposerInputRow(
                fieldState = fieldState,
                enabled = enabled,
                isUploadingAttachment = isUploadingAttachment,
                attachments = attachments,
                onAttach = onAttach,
                onEdit = ::applyFieldValue,
                onClearText = {
                    applyFieldValue(TextFieldValue(""))
                },
                onSend = onSend,
                onSendLater = onSendLater,
                canOpenSendLater = canOpenSendLater,
                allowSendLater = allowSendLater,
                showSendLaterButton = showSendLaterButton,
                enterSendsMessage = enterSendsMessage,
                onAcceptSuggestion = acceptSlashSuggestion,
                canEditLatest = canEditLatest,
                onEditLatest = onEditLatest,
                clipboardHandler = clipboardHandler,
                onAttachmentPasted = onAttachmentPasted,
                scope = scope,
                isOffline = isOffline,
                editing = editing,
                isConfirmingEdit = isConfirmingEdit,
                replyingTo = replyingTo,
                onStartVoiceRecording = onStartVoiceRecording,
                outputTransformation = outputTransformation,
                maxLines = maxLines,
                maxLinesUnfocused = maxLinesUnfocused,
            )
        }
    }
}

@Composable
private fun ComposerInputRow(
    fieldState: TextFieldState,
    enabled: Boolean,
    isUploadingAttachment: Boolean,
    attachments: List<AttachmentData>,
    onAttach: (() -> Unit)?,
    onEdit: (TextFieldValue) -> Unit,
    onClearText: () -> Unit,
    onSend: () -> Unit,
    onSendLater: ((Long, Boolean) -> Unit)?,
    canOpenSendLater: (suspend () -> Boolean)?,
    allowSendLater: Boolean,
    showSendLaterButton: Boolean,
    enterSendsMessage: Boolean,
    onAcceptSuggestion: (() -> Unit)? = null,
    canEditLatest: Boolean,
    onEditLatest: () -> Unit,
    clipboardHandler: ClipboardAttachmentHandler?,
    onAttachmentPasted: ((AttachmentData) -> Unit)?,
    scope: CoroutineScope,
    isOffline: Boolean,
    editing: MessageEvent?,
    isConfirmingEdit: Boolean,
    replyingTo: MessageEvent?,
    onStartVoiceRecording: (() -> Unit)?,
    outputTransformation: OutputTransformation,
    maxLines: Int,
    maxLinesUnfocused: Int,
) {
    var fieldFocused by remember { mutableStateOf(false) }
    var sendLaterExpanded by remember { mutableStateOf(false) }
    var sendLaterRequested by remember { mutableStateOf(false) }
    val fieldValue = TextFieldValue(fieldState.text.toString(), fieldState.selection)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(Spacing.sm),
        verticalAlignment = Alignment.CenterVertically
    ) {
        AnimatedVisibility(visible = onAttach != null && !isUploadingAttachment) {
            IconButton(onClick = { onAttach?.invoke() }) {
                Icon(
                    painterResource(Res.drawable.ic_attach_file),
                    stringResource(Res.string.attach),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        val editLatestShortcutEnabled = canEditLatest &&
            enabled && !isUploadingAttachment &&
            editing == null && replyingTo == null &&
            fieldValue.text.isEmpty() && attachments.isEmpty()

        val canSend = enabled && (fieldValue.text.isNotBlank() || attachments.isNotEmpty()) && !isUploadingAttachment
        val canRecordVoice = enabled && !isUploadingAttachment && fieldValue.text.isBlank() && attachments.isEmpty() && onStartVoiceRecording != null

        // The field keeps its own buffer, so a sent caption is cleared here too.
        val submit: () -> Unit = {
            if (canSend) {
                onSend()
                if (editing == null) onClearText()
            }
        }

        val textFieldModifier = Modifier
            .weight(1f)
            .then(
                if (clipboardHandler != null && onAttachmentPasted != null) {
                    Modifier.pasteInterceptor {
                        if (clipboardHandler.hasAttachment()) {
                            scope.launch {
                                clipboardHandler.getAttachments().forEach { item ->
                                    onAttachmentPasted(item.toMagesAttachment(AttachmentSourceKind.LocalPath))
                                }
                            }
                            true
                        } else false
                    }
                } else Modifier
            )
            .sendShortcutHandler(
                enabled = enabled && !isUploadingAttachment,
                enterSendsMessage = enterSendsMessage,
                onAcceptSuggestion = onAcceptSuggestion,
                onInsertNewline = {
                    val newValue = insertNewlineInternal(fieldValue)
                    onEdit(newValue)
                },
                onSend = submit
            )
            .editLatestShortcutHandler(
                enabled = editLatestShortcutEnabled,
                onEditLatest = onEditLatest
            )
            .onFocusChanged { fieldFocused = it.isFocused }

        OutlinedTextField(
            state = fieldState,
            outputTransformation = outputTransformation,
            modifier = textFieldModifier,
            // Disabling a focused field lets the IME commit a caption that was just cleared.
            enabled = enabled,
            placeholder = {
                ComposerPlaceholder(isUploadingAttachment, isOffline, editing, replyingTo)
            },
            colors = OutlinedTextFieldDefaults.colors(
                focusedBorderColor = MaterialTheme.colorScheme.primary,
                unfocusedBorderColor = MaterialTheme.colorScheme.outline.copy(alpha = 0.5f),
                focusedContainerColor = MaterialTheme.colorScheme.surface,
                unfocusedContainerColor = MaterialTheme.colorScheme.surface
            ),
            shape = RoundedCornerShape(24.dp),
            lineLimits = TextFieldLineLimits.MultiLine(
                maxHeightInLines = if (fieldFocused) maxLines else maxLinesUnfocused
            ),
            keyboardOptions = KeyboardOptions(
                capitalization = KeyboardCapitalization.Sentences,
                imeAction = if (enterSendsMessage && !isUploadingAttachment) ImeAction.Send else ImeAction.Default
            ),
            onKeyboardAction = { submit() }
        )

        Spacer(Modifier.width(Spacing.sm))

        val canSchedule = allowSendLater && canSend
        LaunchedEffect(sendLaterRequested, canSchedule) {
            if (!canSchedule) {
                sendLaterExpanded = false
            } else if (sendLaterRequested && canOpenSendLater?.invoke() == true) {
                sendLaterExpanded = true
            }
            sendLaterRequested = false
        }
        if (showSendLaterButton && canSchedule) {
            IconButton(onClick = { sendLaterRequested = true }) {
                Icon(
                    painterResource(Res.drawable.ic_schedule),
                    stringResource(Res.string.send_later),
                )
            }
        }
        if (canSchedule && sendLaterExpanded && onSendLater != null) {
            ScheduleMessageSheet(
                onSchedule = { delayMs, cancelOnReply ->
                    sendLaterExpanded = false
                    onSendLater(delayMs, cancelOnReply)
                },
                onDismiss = { sendLaterExpanded = false },
            )
        }

        if (canSchedule) {
            Surface(
                modifier = Modifier.minimumInteractiveComponentSize().combinedClickable(
                    role = Role.Button,
                    onClick = { submit() },
                    onLongClickLabel = stringResource(Res.string.send_later),
                    onLongClick = { sendLaterRequested = true },
                ),
                shape = CircleShape,
                color = MaterialTheme.colorScheme.primary,
                contentColor = MaterialTheme.colorScheme.onPrimary,
            ) {
                Box(Modifier.size(40.dp), contentAlignment = Alignment.Center) {
                    Icon(painterResource(Res.drawable.ic_send_filled), stringResource(Res.string.send))
                }
            }
            return@Row
        }

        FilledIconButton(
            onClick = {
                if (canSend) {
                    submit()
                } else if (canRecordVoice) {
                    onStartVoiceRecording()
                }
            },
            enabled = canSend || canRecordVoice,
            colors = IconButtonDefaults.filledIconButtonColors(
                containerColor = if (canSend) MaterialTheme.colorScheme.primary else Color.Transparent,
                contentColor = if (canSend) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurface,
                disabledContainerColor = Color.Transparent,
                disabledContentColor = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f)
            )
        ) {
            if (isUploadingAttachment) {
                CircularWavyProgressIndicator(
                    modifier = Modifier.size(Sizes.iconMedium),
                    color = MaterialTheme.colorScheme.onPrimary
                )
            } else if (canSend) {
                if (editing != null || isConfirmingEdit) {
                    Icon(painterResource(Res.drawable.ic_check), stringResource(Res.string.confirm))
                } else {
                    Icon(painterResource(Res.drawable.ic_send_filled), stringResource(Res.string.send))
                }
            } else {
                Icon(painterResource(Res.drawable.ic_mic), stringResource(Res.string.record_voice))
            }
        }
    }
}

@Composable
private fun ComposerPlaceholder(isUploading: Boolean, isOffline: Boolean, editing: MessageEvent?, replyingTo: MessageEvent?) {
    Text(
        text = when {
            isUploading -> stringResource(Res.string.uploading)
            isOffline -> stringResource(Res.string.offline_messages_queued)
            editing?.attachment != null -> stringResource(Res.string.edit_caption)
            editing != null -> stringResource(Res.string.edit_message)
            replyingTo != null -> stringResource(Res.string.type_reply)
            else -> stringResource(Res.string.type_a_message)
        }
    )
}

private data class MentionQueryInternal(
    val start: Int,
    val end: Int,
    val query: String,
)

private fun insertNewlineInternal(value: TextFieldValue): TextFieldValue {
    val selection = value.selection
    val start = selection.start.coerceAtLeast(0)
    val end = selection.end.coerceAtLeast(0)
    val text = value.text
    val newText = buildString(text.length + 1) {
        append(text, 0, start)
        append('\n')
        append(text, end, text.length)
    }
    val newCursor = start + 1
    return TextFieldValue(newText, selection = TextRange(newCursor))
}

private fun findMentionQueryInternal(value: TextFieldValue): MentionQueryInternal? {
    val text = value.text
    val cursor = value.selection.start
    if (cursor < 1 || cursor > text.length) return null

    var start = cursor
    while (start > 0 && !text[start - 1].isWhitespace()) {
        start--
    }
    if (start >= text.length || text[start] != '@') return null
    if (start >= cursor) return null

    var end = cursor
    while (end < text.length && !text[end].isWhitespace()) {
        end++
    }

    return MentionQueryInternal(start = start, end = end, query = text.substring(start + 1, cursor))
}

private fun filterMentionSuggestionsInternal(members: List<MemberSummary>, query: String): List<MemberSummary> {
    val needle = normalizeMemberQuery(query)
    if (needle.isEmpty()) {
        return members
            .filter { it.membership.equals("join", ignoreCase = true) }
            .sortedForDisplay()
            .take(MEMBER_SUGGESTION_LIMIT)
    }
    val prefix = ArrayList<MemberSummary>()
    val contains = ArrayList<MemberSummary>()
    for (member in members) {
        if (!member.membership.equals("join", ignoreCase = true)) continue
        if (member.matchesNormalizedMemberPrefix(needle)) {
            if (prefix.size < MEMBER_SUGGESTION_CANDIDATES) prefix += member
        } else if (member.matchesNormalizedMemberQuery(needle)) {
            if (contains.size < MEMBER_SUGGESTION_CANDIDATES) contains += member
        }
        if (prefix.size >= MEMBER_SUGGESTION_CANDIDATES &&
            contains.size >= MEMBER_SUGGESTION_CANDIDATES
        ) {
            break
        }
    }
    return (prefix.sortedForDisplay() + contains.sortedForDisplay())
        .take(MEMBER_SUGGESTION_LIMIT)
}

internal data class EmoteQueryInternal(
    val start: Int,
    val end: Int,
    val query: String,
)

/**
 * Shortcodes may only contain the characters the spec's grammar allows, so a
 * query is bounded by anything outside `ALPHA / DIGIT / "-" / "_"`. The colon
 * must start a word, which is what keeps a time such as `12:30` or a URL from
 * opening the picker.
 */
internal fun findEmoteQueryInternal(value: TextFieldValue): EmoteQueryInternal? {
    val text = value.text
    val cursor = value.selection.start
    if (cursor < 1 || cursor > text.length) return null

    var start = cursor
    while (start > 0 && (isShortcodeChar(text[start - 1]) || text[start - 1] == ':')) {
        start--
    }
    if (start >= text.length || text[start] != ':') return null
    if (start > 0 && !text[start - 1].isWhitespace()) return null
    if (start >= cursor) return null

    var end = start + 1
    while (end < text.length && (isShortcodeChar(text[end]) || text[end] == ':')) {
        end++
    }

    return EmoteQueryInternal(start = start, end = end, query = text.substring(start + 1, cursor))
}

private fun isShortcodeChar(c: Char): Boolean = c.isLetterOrDigit() || c == '-' || c == '_'

internal fun filterEmoteSuggestionsInternal(
    suggestions: List<EmoteSuggestion>,
    query: String
): List<EmoteSuggestion> {
    val normalized = query.trim(':').lowercase()
    return suggestions
        .asSequence()
        .filter {
            normalized.isEmpty() || it.shortcode.trim(':').lowercase().startsWith(normalized)
        }
        .take(24)
        .toList()
}

internal fun insertEmoteInternal(
    current: TextFieldValue,
    suggestion: EmoteSuggestion,
    query: EmoteQueryInternal
): TextFieldValue {
    val emoteText = suggestion.markdown + " "
    val newText = buildString {
        append(current.text.substring(0, query.start))
        append(emoteText)
        append(current.text.substring(query.end))
    }
    val newCursor = query.start + emoteText.length
    return TextFieldValue(newText, selection = TextRange(newCursor))
}

internal fun insertEmojiInternal(
    current: TextFieldValue,
    emoji: String,
    query: EmoteQueryInternal
): TextFieldValue {
    val emojiText = "$emoji "
    val newText = buildString {
        append(current.text.substring(0, query.start))
        append(emojiText)
        append(current.text.substring(query.end))
    }
    val newCursor = query.start + emojiText.length
    return TextFieldValue(newText, selection = TextRange(newCursor))
}

private data class SlashQueryInternal(
    val start: Int,
    val end: Int,
    val query: String,
)

private fun findSlashQueryInternal(value: TextFieldValue): SlashQueryInternal? {
    val text = value.text
    val cursor = value.selection.start
    if (!text.startsWith('/') || cursor < 1 || cursor > text.length) return null

    val commandEnd = text.indexOfFirst { it.isWhitespace() }.let { if (it == -1) text.length else it }
    if (cursor > commandEnd) return null

    return SlashQueryInternal(
        start = 0,
        end = commandEnd,
        query = text.substring(1, commandEnd),
    )
}

private fun insertSlashCommandInternal(
    current: TextFieldValue,
    suggestion: SlashCommandSuggestion,
    slashQuery: SlashQueryInternal,
): TextFieldValue {
    val suffix = current.text.substring(slashQuery.end).trimStart()
    val replacement = suggestion.command + " "
    val newText = if (suffix.isEmpty()) replacement else replacement + suffix
    return TextFieldValue(newText, selection = TextRange(replacement.length))
}
