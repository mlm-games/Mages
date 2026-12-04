package org.mlm.mages.ui.components.composer

import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import org.mlm.mages.matrix.MemberSummary
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ComposerMentionsTest {
    private val aliceMarkdown = "[@Alice](https://matrix.to/#/@alice:example.org)"

    @Test
    fun mentionCompletionPreservesPunctuation() {
        val text = "Hi (@@alxx), next"
        val query = assertNotNull(findMentionQuery(text, TextRange(8)))
        assertEquals(MentionQuery(4, 10, "al"), query)
        val result = insertComposerMention(
            TextFieldValue(text, TextRange(8)), query.start, query.end, ComposerMention("Alice", "@alice:example.org"),
        )
        assertEquals("Hi ($aliceMarkdown), next", result.text)
        assertEquals(TextRange(query.start + aliceMarkdown.length), result.selection)
        assertNull(findMentionQuery("sam@example.org", TextRange(9)))
        assertNull(findMentionQuery("@alice", TextRange(1, 3)))
    }

    @Test
    fun exactUserIdIsNotDisplacedByPrefixMatches() {
        val matches = List(80) { MemberSummary(userId = "@alice:example.org.invalid$it", displayName = "A$it", membership = "join") }
        val alice = MemberSummary(userId = "@alice:example.org", displayName = "Z", membership = "join")
        assertEquals(alice, composerMemberSuggestions(matches + alice, "alice:example.org").first())
    }

    @Test
    fun selectingAMentionReplacesTheWholeQueryAndPreservesTheSuffix() {
        val value = TextFieldValue("hi @alxx there", TextRange(6))
        val alice = ComposerMention("Alice", "@alice:example.org")

        val result = insertComposerMention(value, 3, 8, alice)

        assertEquals("hi $aliceMarkdown there", result.text)
        assertEquals(TextRange(3 + aliceMarkdown.length + 1), result.selection)
        assertNull(findMentionQuery(result.text, result.selection))
    }

    @Test
    fun caretCrossesAMentionInBothDirectionsWithoutChangingTheDraft() {
        val text = "hi $aliceMarkdown there"
        val left = 3
        val right = left + aliceMarkdown.length
        val mentions = composerMentionLinks(text)

        for ((start, end) in listOf(left to right, right to left)) {
            val previous = TextFieldValue(text, TextRange(start))
            val inside = start + if (start < end) 1 else -1
            val proposed = previous.copy(selection = TextRange(inside))
            val crossed = previous.copy(selection = TextRange(end))
            assertEquals(crossed, adjustMentionSelection(previous, proposed, mentions))

            val selected = previous.copy(selection = TextRange(start, end))
            val partial = previous.copy(selection = TextRange(start, inside))
            assertEquals(selected, adjustMentionSelection(previous, partial, mentions))
            assertEquals(crossed, adjustMentionSelection(selected, crossed, mentions))
        }
    }

    @Test
    fun userIdWithASlashSurvivesDraftAndSendEncoding() {
        val userId = "@team/alice:example.org"
        val markdown = mentionMarkdown("Alice", userId)

        assertEquals("[@Alice](https://matrix.to/#/@team%2Falice:example.org)", markdown)
        val parsed = assertNotNull(parseComposerMarkdown(markdown, emptyList()))
        assertEquals("@Alice", composerToPlainBody(parsed))
        assertEquals(
            "<a href=\"https://matrix.to/#/@team%2Falice:example.org\">@Alice</a>",
            parsed.formattedBody,
        )
    }

    @Test
    fun aPastedMentionMarkdownIsSentAsAMention() {
        val source = "hi $aliceMarkdown and @bob"
        val parsed = assertNotNull(parseComposerMarkdown(source, emptyList()))

        assertEquals("hi @Alice and @bob", composerToPlainBody(parsed))
        assertTrue(
            parsed.formattedBody.orEmpty().contains("<a href=\"https://matrix.to/#/@alice:example.org\""),
            parsed.formattedBody,
        )
    }

    @Test
    fun aRestoredDraftKeepsItsMentionMarkdownAndCodeExamples() {
        val code = "`$aliceMarkdown $ROOM_MENTION_LINK`"
        val source = "($aliceMarkdown), $code"

        val parsed = assertNotNull(parseComposerMarkdown(source, emptyList()))

        assertFalse(parsed.formattedBody.orEmpty().contains("<a href=\"mages://"))
        assertTrue(
            parsed.formattedBody.orEmpty().contains("<code>$aliceMarkdown $ROOM_MENTION_LINK</code>"),
            parsed.formattedBody,
        )
    }
}
