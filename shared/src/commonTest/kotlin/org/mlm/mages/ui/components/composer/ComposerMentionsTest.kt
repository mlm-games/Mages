package org.mlm.mages.ui.components.composer

import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.ui.text.TextRange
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
    fun mentionCompletionPreservesPunctuationAndDoesNotConsumeAnExistingMention() {
        val text = "Hi (@@alxx), next"
        val query = assertNotNull(findMentionQuery(text, TextRange(8)))
        assertEquals(MentionQuery(4, 10, "al"), query)
        val state = TextFieldState(text, TextRange(8))
        state.insertComposerMention(query.start, query.end, ComposerMention("Alice", "@alice:example.org"))
        assertEquals("Hi (@Alice ), next", state.text.toString())
        assertEquals(TextRange(11), state.selection)
        state.edit { replace(10, 11, "") }
        assertEquals("Hi (@Alice), next", state.text.toString())
        assertNull(findMentionQuery("sam@example.org", TextRange(9)))
        assertNull(findMentionQuery("@alice", TextRange(1, 3)))
        assertNull(findMentionQuery("@Alice", TextRange(4), listOf(ComposerMentionRange(0, 6, "@alice:example.org"))))
    }

    @Test
    fun exactUserIdIsNotDisplacedByPrefixMatches() {
        val matches = List(80) { MemberSummary(userId = "@alice:example.org.invalid$it", displayName = "A$it", membership = "join") }
        val alice = MemberSummary(userId = "@alice:example.org", displayName = "Z", membership = "join")
        assertEquals(alice, composerMemberSuggestions(matches + alice, "alice:example.org").first())
    }

    @Test
    fun restoringDraftPreservesAdjacentTextAndIgnoresCodeExamples() {
        val code = "`$aliceMarkdown $ROOM_MENTION_LINK`"
        val source = "($aliceMarkdown), $code"
        val draft = composerPlainWithMentions(source)
        assertEquals("(@Alice), $code", draft.text)
        assertEquals(source, composerTextWithMentionMarkdown(draft.text, draft.mentions.map { it.range }))
        val parsed = assertNotNull(parseComposerMarkdown(code, emptyList()))
        assertFalse(parsed.formattedBody.orEmpty().contains("<a "))
        assertEquals(code, composerToPlainBody(parsed))
    }

    @Test
    fun userIdWithASlashSurvivesDraftAndSendEncoding() {
        val userId = "@team/alice:example.org"
        val markdown = mentionMarkdown("Alice", userId)
        assertEquals("[@Alice](https://matrix.to/#/@team%2Falice:example.org)", markdown)
        assertEquals(userId, composerPlainWithMentions(markdown).mentions.single().range.userId)
        val parsed = assertNotNull(parseComposerMarkdown(markdown, emptyList()))
        assertEquals("@Alice", composerToPlainBody(parsed))
        assertEquals("<a href=\"https://matrix.to/#/@team%2Falice:example.org\">@Alice</a>", parsed.formattedBody)
    }

    @Test
    fun typingAfterAnInsertedMentionKeepsItsRecipient() {
        val state = TextFieldState("hi @alxx there", TextRange(6))
        val alice = ComposerMention("Alice", "@alice:example.org")

        state.insertComposerMention(3, 8, alice)
        state.edit { replace(selection.min, selection.max, "x") }

        assertEquals("hi @Alice xthere", state.text.toString())
        assertEquals(
            "hi $aliceMarkdown xthere",
            composerTextWithMentionMarkdown(state.text.toString(), composerMentionRanges(state, listOf(alice))),
        )
    }

    @Test
    fun selectingAMentionReplacesTheWholeQueryAndPreservesTheSuffix() {
        val state = TextFieldState("hi @alxx there", TextRange(6))
        val alice = ComposerMention("Alice", "@alice:example.org")

        state.insertComposerMention(3, 8, alice)
        assertEquals(TextRange(10), state.selection)
        state.edit { replace(9, 10, "\n") }

        assertEquals("hi @Alice\nthere", state.text.toString())
        assertEquals(
            "hi $aliceMarkdown\nthere",
            composerTextWithMentionMarkdown(state.text.toString(), composerMentionRanges(state, listOf(alice))),
        )
    }

    @Test
    fun removingOneOfTwoSameNamedMentionsKeepsTheOtherRecipientsId() {
        val state = TextFieldState("@")
        val first = ComposerMention("Alice", "@first:example.org")
        val second = ComposerMention("Alice", "@alice:example.org")
        state.insertComposerMention(0, 1, first)
        state.insertComposerMention(state.text.length, state.text.length, second)

        state.edit { replace(0, 7, "") }

        assertEquals("@Alice ", state.text.toString())
        assertEquals(second.userId, composerMentionRanges(state, listOf(first, second)).single().userId)
    }

    @Test
    fun markdownDraftBecomesPlainTextWithRanges() {
        val draft = composerPlainWithMentions("hi $aliceMarkdown and @bob")

        assertEquals("hi @Alice and @bob", draft.text)
        val (mention, range) = draft.mentions.single()
        assertEquals("@Alice", draft.text.substring(range.start, range.end))
        assertEquals("@alice:example.org", range.userId)
        assertEquals("@Alice", mention.label)
    }

    @Test
    fun roomMentionDraftBecomesPlainTextTrackedAsMention() {
        val draft = composerPlainWithMentions("Hey $ROOM_MENTION_LINK everyone")

        assertEquals("Hey @room everyone", draft.text)
        val range = draft.mentions.single().range
        assertEquals("@room", draft.text.substring(range.start, range.end))
        assertEquals(ROOM_MENTION_MARKER, range.userId)
        assertEquals("Hey $ROOM_MENTION_LINK everyone", composerTextWithMentionMarkdown(draft.text, listOf(range)))
    }

    @Test
    fun plainTextSurvivesTheRoundTripUnchanged() {
        val source = "no mentions here, just @bob typing"
        val draft = composerPlainWithMentions(source)

        assertEquals(source, draft.text)
        assertTrue(draft.mentions.isEmpty(), "${draft.mentions}")
    }

    @Test
    fun plainTextWithMentionsRebuildsTheMarkdownItCameFrom() {
        val draft = composerPlainWithMentions("hi $aliceMarkdown and @bob")

        assertEquals("hi $aliceMarkdown and @bob", composerTextWithMentionMarkdown(draft.text, draft.mentions.map { it.range }))
    }

    @Test
    fun markdownWithoutMentionsIsLeftAlone() {
        val source = "plain text [link](https://example.org)"
        assertEquals(source, composerTextWithMentionMarkdown(source, emptyList()))
    }

    @Test
    fun mentionEditedInsideTheRangeKeepsItsId() {
        val draft = composerPlainWithMentions("$aliceMarkdown hi")
        // Compose widens the tracked range when text is typed inside it, which is
        // what an edit of the display name looks like.
        val edited = draft.text.replace("Alice", "Alicia")
        val trackedRange = draft.mentions.single().range.let { it.copy(end = it.end + 1) }

        assertEquals(
            "[@Alicia](https://matrix.to/#/@alice:example.org) hi",
            composerTextWithMentionMarkdown(edited, listOf(trackedRange)),
        )
    }

    @Test
    fun rangesOutsideTheTextOrOverlappingEachOtherAreSkipped() {
        assertEquals("hi", composerTextWithMentionMarkdown("hi", listOf(ComposerMentionRange(0, 4, "@a:b"))))

        val overlapping = listOf(
            ComposerMentionRange(0, 6, "@alice:example.org"),
            ComposerMentionRange(3, 9, "@bob:example.org"),
        )
        assertEquals(
            "[@Alice](https://matrix.to/#/@alice:example.org) there",
            composerTextWithMentionMarkdown("@Alice there", overlapping),
        )
    }
}
