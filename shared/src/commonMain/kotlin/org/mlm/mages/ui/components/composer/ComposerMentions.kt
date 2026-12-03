package org.mlm.mages.ui.components.composer

import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.ExpandPolicy
import androidx.compose.foundation.text.input.TextFieldBuffer
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextRange
import org.mlm.mages.matrix.MEMBER_SUGGESTION_LIMIT
import org.mlm.mages.matrix.MemberSummary
import org.mlm.mages.matrix.matchesNormalizedMemberPrefix
import org.mlm.mages.matrix.matchesNormalizedMemberQuery
import org.mlm.mages.matrix.normalizeMemberQuery
import org.mlm.mages.matrix.sortedForDisplay

internal class ComposerMention(val label: String, val userId: String) {
    val style = SpanStyle(background = Color.Transparent)
}

data class ComposerMentionRange(val start: Int, val end: Int, val userId: String)

internal fun mentionPlainText(label: String): String =
    if (label.startsWith('@')) label else "@$label"

private const val MENTION_OPENERS = "([{<\"“‘*"
private const val MENTION_CLOSERS = ",;!?)]}>\"”’*"

internal data class MentionQuery(val start: Int, val end: Int, val query: String)

internal fun findMentionQuery(
    text: String,
    selection: TextRange,
    mentions: List<ComposerMentionRange> = emptyList(),
): MentionQuery? {
    if (!selection.collapsed) return null
    val cursor = selection.start
    if (cursor !in 1..text.length) return null

    var start = cursor
    while (start > 0 && !text[start - 1].isWhitespace() &&
        text[start - 1] !in MENTION_OPENERS && text[start - 1] !in MENTION_CLOSERS
    ) start--
    if (text.getOrNull(start) != '@' || start == cursor) return null
    if (start > 0 && !text[start - 1].isWhitespace() && text[start - 1] !in MENTION_OPENERS) return null

    var end = cursor
    if (text.substring(start, cursor).all { it == '@' }) {
        while (text.getOrNull(end) == '@') end++
    }
    while (end < text.length && !text[end].isWhitespace() &&
        text[end] !in MENTION_OPENERS && text[end] !in MENTION_CLOSERS && text[end] != '@'
    ) end++
    while (end > cursor && text[end - 1] == '.') end--
    if (mentions.any { start < it.end && end > it.start }) return null

    val query = text.substring(start + 1, cursor).trimStart('@')
    if ('@' in query) return null
    return MentionQuery(start, end, query)
}

internal fun TextFieldState.insertComposerMention(
    start: Int,
    end: Int,
    mention: ComposerMention,
) {
    val label = mentionPlainText(mention.label)
    val nextChar = text.getOrNull(end)
    val insertText = if (nextChar == null ||
        (!nextChar.isWhitespace() && nextChar !in MENTION_CLOSERS && nextChar != '.')
    ) "$label " else label
    val advancePastExistingSeparator = if (nextChar == ' ' || nextChar == '\t') 1 else 0
    edit {
        replace(start, end, insertText)
        addComposerMentionStyle(mention, start, start + label.length)
        selection = TextRange(start + insertText.length + advancePastExistingSeparator)
    }
    if (nextChar == null || nextChar == ' ' || nextChar == '\t') return
    edit {
        replace(start + insertText.length, start + insertText.length, " ")
        selection = TextRange(start + insertText.length + 1)
    }
}

internal fun TextFieldBuffer.addComposerMentionStyle(mention: ComposerMention, start: Int, end: Int) {
    addStyle(mention.style, TextRange(start, end), ExpandPolicy.InsideOnly)
}

internal fun composerMentionRanges(
    state: TextFieldState,
    entries: List<ComposerMention>,
): List<ComposerMentionRange> {
    val text = state.text.toString()
    if (text.isEmpty() || entries.isEmpty()) return emptyList()

    return state.textStyles
        .getSpanStyles(TextRange(0, text.length))
        .sortedBy { it.start }
        .mapNotNull { range ->
            val match = entries.firstOrNull { it.style === range.item }
                ?: return@mapNotNull null
            val label = text.substring(range.start, range.end)
            if (!label.startsWith('@') || label.drop(1).isBlank()) return@mapNotNull null
            if (match.userId == ROOM_MENTION_MARKER && label != "@room") return@mapNotNull null
            ComposerMentionRange(range.start, range.end, match.userId)
        }
}

internal fun MemberSummary.toComposerMention(): ComposerMention {
    val label = displayName?.trim()?.takeIf { it.isNotEmpty() }
        ?: userId.substringAfter('@').substringBefore(':')
    return ComposerMention(label, userId)
}

internal fun composerMemberSuggestions(members: List<MemberSummary>, query: String): List<MemberSummary> {
    val needle = normalizeMemberQuery(query)
    val joined = members.filter { it.membership.equals("join", ignoreCase = true) }
    if (needle.isEmpty()) return joined.sortedForDisplay().take(MEMBER_SUGGESTION_LIMIT)

    return joined.filter { it.matchesNormalizedMemberQuery(needle) }
        .sortedWith(
            compareBy<MemberSummary> {
                when {
                    it.userId.removePrefix("@") == query -> 0
                    it.displayName?.trim()?.equals(needle, ignoreCase = true) == true -> 1
                    it.matchesNormalizedMemberPrefix(needle) -> 2
                    else -> 3
                }
            }.thenBy { (it.displayName ?: it.userId).lowercase() }.thenBy { it.userId }
        ).take(MEMBER_SUGGESTION_LIMIT)
}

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
            append(mentionMarkdown(text.substring(range.start, range.end), range.userId))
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
    val mentions: List<DraftMention>,
)

internal data class DraftMention(val mention: ComposerMention, val range: ComposerMentionRange)

/**
 * Markdown the composer was handed, as plain text plus the mentions to track.
 * Idempotent: text that already is plain comes back unchanged.
 */
internal fun composerPlainWithMentions(markdown: String): ComposerDraft {
    val mentions = mutableListOf<DraftMention>()
    val replacements = composerMentionLinks(markdown)

    val text = buildString {
        var cursor = 0
        for (part in replacements) {
            if (part.source.first < cursor || part.source.last >= markdown.length) continue
            append(markdown, cursor, part.source.first)
            val insert = mentionPlainText(part.label)
            val start = length
            append(insert)
            mentions += DraftMention(
                ComposerMention(part.label, part.userId),
                ComposerMentionRange(start, length, part.userId),
            )
            cursor = part.source.last + 1
        }
        append(markdown, cursor, markdown.length)
    }
    return ComposerDraft(text, mentions)
}
