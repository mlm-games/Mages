package org.mlm.mages.ui.components.composer

import org.mlm.mages.matrix.ImagePackImageEntry
import org.mlm.mages.matrix.ImagePackSummary
import org.mlm.mages.ui.components.core.EmoteRef
import org.mlm.mages.ui.components.sheets.filterImagePacks
import kotlin.test.Test
import kotlin.test.assertEquals

class EmoteSuggestionsTest {
    private fun suggestion(shortcode: String, label: String = "_none_"): EmoteSuggestion =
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
        assertEquals(listOf("neofox_3c"), shortcodes("_3c", "neofox_3c"))
    }

    @Test
    fun exactPrefixSegmentSubstringRankInOrder() {
        assertEquals(
            listOf("3c", "3cat", "neofox_3c", "a3c"),
            shortcodes("3c", "a3c", "neofox_3c", "3cat", "3c"),
        )
    }

    @Test
    fun segmentOffsetComesFromMatchingSegmentNotWholeString() {
        assertEquals(
            listOf("zz_3c", "a3c_3c"),
            shortcodes("3c", "a3c_3c", "zz_3c"),
        )
    }

    @Test
    fun uppercaseShortcodesMatchCaseInsensitively() {
        assertEquals(listOf("NeoFox_3C"), shortcodes("3c", "NeoFox_3C"))
        assertEquals(listOf("NeoFox_3C"), shortcodes("NEO", "NeoFox_3C"))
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

    @Test
    fun resultsAreCappedAtTwentyFour() {
        val codes = List(30) { "pack_item$it" }
        val matches = shortcodes("pack", *codes.toTypedArray())
        assertEquals(24, matches.size)
        assertEquals(codes.take(24), matches)
    }

    @Test
    fun imagePackFilterMatchesShortcodeAndBodyAndDropsEmptyPacks() {
        val keepShortcode = ImagePackImageEntry(shortcode = "neofox_3c", mxcUrl = "mxc://a")
        val keepBody = ImagePackImageEntry(shortcode = "blob", mxcUrl = "mxc://b", body = "a Fox Face")
        val drop = ImagePackImageEntry(shortcode = "frog", mxcUrl = "mxc://c")
        val packs = listOf(
            ImagePackSummary(packId = "p1", sourceRoom = "!r:s", images = listOf(keepShortcode, drop)),
            ImagePackSummary(packId = "p2", sourceRoom = "!r:s", images = listOf(drop)),
            ImagePackSummary(packId = "p3", sourceRoom = "!r:s", images = listOf(keepBody)),
        )

        val fox = filterImagePacks(packs, "FOX")
        assertEquals(listOf("p1", "p3"), fox.map { it.packId })
        assertEquals(listOf(keepShortcode), fox[0].images)
        assertEquals(listOf(keepBody), fox[1].images)
        assertEquals(packs, filterImagePacks(packs, "  "))
    }
}
