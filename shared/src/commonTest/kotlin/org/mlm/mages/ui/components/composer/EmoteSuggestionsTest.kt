package org.mlm.mages.ui.components.composer

import org.mlm.mages.ui.components.core.EmoteRef
import kotlin.test.Test
import kotlin.test.assertEquals

class EmoteSuggestionsTest {
    private fun suggestion(shortcode: String, label: String = shortcode): EmoteSuggestion =
        EmoteSuggestion(
            shortcode = shortcode,
            ref = EmoteRef(mxcUri = "mxc://example/$shortcode", alt = label, title = shortcode),
        )

    private fun shortcodes(query: String, vararg codes: String): List<String> =
        filterEmoteSuggestionsInternal(codes.map { suggestion(it) }, query).map { it.shortcode }

    @Test
    fun suffixQueryFindsShortcode() {
        assertEquals(listOf("neofox_3c"), shortcodes("3c", "blobcat", "neofox_3c", "fox"))
        assertEquals(listOf("neofox_3c"), shortcodes(":3C:", "neofox_3c"))
        assertEquals(listOf("neofox_3c"), shortcodes("fox_3", "neofox_3c"))
    }

    @Test
    fun exactPrefixSegmentSubstringRankInOrder() {
        assertEquals(
            listOf("3c", "3cat", "neofox_3c", "a3c"),
            shortcodes("3c", "a3c", "neofox_3c", "3cat", "3c"),
        )
    }

    @Test
    fun labelTextMatchesAfterShortcode() {
        val suggestions = listOf(
            suggestion("blob_a", label = "happy fox"),
            suggestion("fox"),
        )
        assertEquals(
            listOf("fox", "blob_a"),
            filterEmoteSuggestionsInternal(suggestions, "fox").map { it.shortcode },
        )
    }

    @Test
    fun emptyQueryKeepsInputOrder() {
        assertEquals(
            listOf("zeta", "alpha"),
            shortcodes("", "zeta", "alpha"),
        )
    }
}
