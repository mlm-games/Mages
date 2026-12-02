package org.mlm.mages.ui.components.composer

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ComposerMentionsTest {
    private val aliceMarkdown = "[@Alice](https://matrix.to/#/@alice:example.org)"

    @Test
    fun markdownDraftBecomesPlainTextWithRanges() {
        val draft = composerPlainWithMentions("hi $aliceMarkdown and @bob")

        assertEquals("hi @Alice and @bob", draft.text)
        val range = draft.ranges.single()
        assertEquals("@Alice", draft.text.substring(range.start, range.end))
        assertEquals("@alice:example.org", range.userId)
        assertEquals("@Alice", draft.mentions.single().label)
    }

    @Test
    fun roomMentionDraftBecomesPlainTextTrackedAsMention() {
        val draft = composerPlainWithMentions("Hey $ROOM_MENTION_LINK everyone")

        assertEquals("Hey @room everyone", draft.text)
        val range = draft.ranges.single()
        assertEquals("@room", draft.text.substring(range.start, range.end))
        assertEquals(ROOM_MENTION_MARKER, range.userId)
    }

    @Test
    fun plainTextSurvivesTheRoundTripUnchanged() {
        val source = "no mentions here, just @bob typing"
        val draft = composerPlainWithMentions(source)

        assertEquals(source, draft.text)
        assertTrue(draft.ranges.isEmpty(), "${draft.ranges}")
        assertTrue(draft.mentions.isEmpty(), "${draft.mentions}")
    }

    @Test
    fun plainTextWithMentionsRebuildsTheMarkdownItCameFrom() {
        val draft = composerPlainWithMentions("hi $aliceMarkdown and @bob")

        assertEquals("hi $aliceMarkdown and @bob", composerTextWithMentionMarkdown(draft.text, draft.ranges))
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
        val trackedRange = draft.ranges.single().let { it.copy(end = it.end + 1) }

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