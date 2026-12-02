package org.mlm.mages.ui.components.composer

import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextRange
import org.mlm.mages.matrix.MemberSummary

/**
 * A mention the user inserted, kept because a styled range carries no user id.
 * [label] is what the range reads so the entry can be matched back to it after
 * the tracked range has been moved by an edit.
 */
data class ComposerMention(val label: String, val userId: String)

data class ComposerMentionRange(val start: Int, val end: Int, val userId: String)

internal val MENTION_STYLE = SpanStyle(background = Color.Transparent)

internal fun mentionInsertText(label: String): String =
    mentionPlainText(label, separator = true)

/** The plain text a mention shows as, adding the trailing space only when the
 * markdown it came from does not already have one. */
internal fun mentionPlainText(label: String, separator: Boolean): String =
    (if (label.startsWith("@")) label else "@$label").let {
        if (separator) "$it " else it
    }

fun TextFieldState.insertComposerMention(
    start: Int,
    insertText: String,
    label: String,
    userId: String,
) {
    edit {
        replace(start, start, insertText)
        addStyle(MENTION_STYLE, start, start + insertText.trimEnd().length)
        selection = TextRange(start + insertText.length)
    }
}

/**
 * The mention ranges that currently exist, with their user ids. Compose keeps the
 * styled ranges in sync with every edit, so positions never need manual repair;
 * only the id has to be matched back through [entries]. Pure: [entries] is only read.
 */
internal fun composerMentionRanges(
    state: TextFieldState,
    entries: List<ComposerMention>,
): List<ComposerMentionRange> {
    val text = state.text.toString()
    if (text.isEmpty() || entries.isEmpty()) return emptyList()

    val unmatched = entries.toMutableList()
    return state.textStyles
        .getSpanStyles(TextRange(0, text.length))
        .filter { it.item == MENTION_STYLE }
        .sortedBy { it.start }
        .mapNotNull { range ->
            val label = text
                .substring(range.start, range.end.coerceAtMost(text.length))
                .removePrefix("@")
                .trim()
            val match = unmatched.firstOrNull { it.label.removePrefix("@").trim() == label }
                ?: return@mapNotNull null
            unmatched.remove(match)
            ComposerMentionRange(range.start, range.end, match.userId)
        }
}

internal fun memberMentionLabel(member: MemberSummary): String =
    member.displayName?.takeIf { it.isNotBlank() }
        ?: member.userId.substringAfter("@").substringBefore(":")

/** Turns the composer text back into the markdown the send pipeline expects. */
internal fun composerTextWithMentionMarkdown(
    text: String,
    ranges: List<ComposerMentionRange>,
): String {
    if (ranges.isEmpty()) return text
    return buildString {
        var cursor = 0
        for (range in ranges.sortedBy { it.start }) {
            if (range.start < cursor || range.end > text.length) continue
            append(text, cursor, range.start)
            append(mentionMarkdown(text.substring(range.start, range.end).trim(), range.userId))
            cursor = range.end
        }
        append(text, cursor, text.length)
    }
}

/**
 * A composer draft decoded from markdown: the plain text to show, the mentions to
 * keep ids for, and the ranges those mentions occupy so they can be re-styled.
 */
internal data class ComposerDraft(
    val text: String,
    val mentions: List<ComposerMention>,
    val ranges: List<ComposerMentionRange>,
)

/**
 * Markdown the composer was handed, as plain text plus the mentions to track.
 * Idempotent: text that already is plain comes back unchanged.
 */
internal fun composerPlainWithMentions(markdown: String): ComposerDraft {
    val mentions = mutableListOf<ComposerMention>()
    val ranges = mutableListOf<ComposerMentionRange>()
    val replacements = buildList<MentionDraftPart> {
        for (match in MENTION_MARKDOWN.findAll(markdown)) {
            add(
                MentionDraftPart(
                    source = match.range,
                    link = match.groupValues[2],
                    label = unescapeMarkdown(match.groupValues[1]),
                )
            )
        }
        for (match in ROOM_MENTION_MARKDOWN.findAll(markdown)) {
            add(MentionDraftPart(match.range, ROOM_MENTION_MARKER, "@room"))
        }
    }.sortedBy { it.source.first }

    val text = buildString {
        var cursor = 0
        for (part in replacements) {
            if (part.source.first < cursor || part.source.last >= markdown.length) continue
            append(markdown, cursor, part.source.first)
            val followedBySpace = markdown.getOrNull(part.source.last + 1)
                ?.isWhitespace() == true
            val insert = mentionPlainText(part.label, separator = !followedBySpace)
            val start = length
            append(insert)
            mentions += ComposerMention(part.label, part.link)
            ranges += ComposerMentionRange(start, start + insert.trimEnd().length, part.link)
            cursor = part.source.last + 1
        }
        append(markdown, cursor, markdown.length)
    }
    return ComposerDraft(text, mentions, ranges)
}

private data class MentionDraftPart(val source: IntRange, val link: String, val label: String)