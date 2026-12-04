package org.mlm.mages.ui.components.composer

import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import org.mlm.mages.matrix.MEMBER_SUGGESTION_LIMIT
import org.mlm.mages.matrix.MemberSummary
import org.mlm.mages.matrix.matchesNormalizedMemberPrefix
import org.mlm.mages.matrix.matchesNormalizedMemberQuery
import org.mlm.mages.matrix.normalizeMemberQuery
import org.mlm.mages.matrix.sortedForDisplay

internal class ComposerMention(val label: String, val userId: String)

internal fun mentionPlainText(label: String): String =
    if (label.startsWith('@')) label else "@$label"

private const val MENTION_OPENERS = "([{<\"“‘*"
private const val MENTION_CLOSERS = ",;!?)]}>\"”’*"

internal data class MentionQuery(val start: Int, val end: Int, val query: String)

internal fun findMentionQuery(text: String, selection: TextRange): MentionQuery? {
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

    val query = text.substring(start + 1, cursor).trimStart('@')
    if ('@' in query) return null
    return MentionQuery(start, end, query)
}

internal fun insertComposerMention(
    value: TextFieldValue,
    start: Int,
    end: Int,
    mention: ComposerMention,
): TextFieldValue {
    val link = mentionMarkdown(mention.label, mention.userId)
    val next = value.text.getOrNull(end)
    val reuseSpace = next == ' ' || next == '\t'
    val addSpace = next == null || (!next.isWhitespace() && next !in MENTION_CLOSERS && next != '.')
    val replacement = if (addSpace) "$link " else link
    val cursor = start + replacement.length + if (reuseSpace) 1 else 0
    return TextFieldValue(value.text.replaceRange(start, end, replacement), TextRange(cursor))
}

internal fun adjustMentionSelection(
    previous: TextFieldValue,
    proposed: TextFieldValue,
    mentions: List<ComposerMentionLink>,
): TextFieldValue {
    if (proposed.text != previous.text || proposed.composition != null) return proposed
    fun mentionEdge(offset: Int, forward: Boolean): Int {
        val source = mentions.firstOrNull { offset > it.source.first && offset <= it.source.last }?.source
            ?: return offset
        return if (forward) source.last + 1 else source.first
    }

    val selection = proposed.selection
    val forward = previous.selection.end < selection.end
    val adjusted = if (selection.collapsed) {
        TextRange(mentionEdge(selection.end, forward))
    } else {
        TextRange(mentionEdge(selection.start, selection.reversed), mentionEdge(selection.end, forward))
    }
    return if (adjusted == selection) proposed else proposed.copy(selection = adjusted)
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
