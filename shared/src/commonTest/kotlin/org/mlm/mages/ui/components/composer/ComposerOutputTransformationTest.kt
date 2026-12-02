package org.mlm.mages.ui.components.composer

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ComposerOutputTransformationTest {
    private fun displayOf(source: String): String = buildString {
        var cursor = 0
        for ((range, replacement) in composerReplacements(source)) {
            append(source, cursor, range.first)
            append(replacement)
            cursor = range.last + 1
        }
        append(source, cursor, source.length)
    }

    @Test
    fun replacesEmotesForDisplay() {
        val emote = """![wave](mxc://example.org/abc "wave")"""
        val replacements = composerReplacements("hi $emote")

        assertEquals(1, replacements.size)
        assertEquals("hi :wave:", displayOf("hi $emote"))
    }

    @Test
    fun leavesMentionsUntouchedBecauseTheyArePlainText() {
        // Mentions live in the field as plain text with a tracked style, so the output
        // transform must not rewrite them: a replacement would make the styled range an
        // atomic wedge the caret cannot cross.
        val source = "hi [@Alice](https://matrix.to/#/@alice:example.org)"
        assertEquals(emptyList(), composerReplacements(source))
        assertEquals(source, displayOf(source))
    }

    @Test
    fun leavesPlainTextAlone() {
        assertEquals(emptyList(), composerReplacements("just text @Alice and @room"))
        assertEquals("just text @Alice and @room", displayOf("just text @Alice and @room"))
    }

    @Test
    fun keepsOnlyEmoteReplacementInSourceOrder() {
        val source = "![a](mxc://x/a \"a\") ![b](mxc://x/b \"b\")"
        assertTrue(displayOf(source) == ":a: :b:", displayOf(source))
    }
}