package org.mlm.mages.ui.components.composer

import androidx.compose.ui.text.AnnotatedString
import kotlin.test.Test
import kotlin.test.assertEquals

class ComposerVisualTransformationTest {
    private fun displayOf(source: String): String =
        ComposerVisualTransformation.filter(AnnotatedString(source)).text.text

    @Test
    fun replacesEmotesForDisplay() {
        val emote = """![wave](mxc://example.org/abc "wave")"""
        val replacements = composerReplacements("hi $emote")

        assertEquals(1, replacements.size)
        assertEquals("hi :wave:", displayOf("hi $emote"))
    }

    @Test
    fun compressesMentionMarkdownToItsLabel() {
        assertEquals(
            "hi @Alice there",
            displayOf("hi [@Alice](https://matrix.to/#/@alice:example.org) there"),
        )
    }

    @Test
    fun compressesRoomMentionMarkdownToAtRoom() {
        assertEquals("Hey @room everyone", displayOf("Hey $ROOM_MENTION_LINK everyone"))
    }

    @Test
    fun compressesMentionAndEmoteInOneMessage() {
        val emote = """![wave](mxc://example.org/abc "wave")"""
        assertEquals(
            "@Alice said :wave: to @room",
            displayOf("[@Alice](https://matrix.to/#/@alice:example.org) said $emote to $ROOM_MENTION_LINK"),
        )
    }

    @Test
    fun leavesPlainTextAlone() {
        assertEquals(emptyList(), composerReplacements("just text @Alice and @room"))
        assertEquals("just text @Alice and @room", displayOf("just text @Alice and @room"))
    }

    @Test
    fun keepsOnlyReplacementsInSourceOrder() {
        val source = "![a](mxc://x/a \"a\") ![b](mxc://x/b \"b\")"
        assertEquals(":a: :b:", displayOf(source))
    }
}
