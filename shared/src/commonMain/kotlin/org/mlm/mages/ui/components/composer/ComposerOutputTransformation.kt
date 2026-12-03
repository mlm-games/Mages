package org.mlm.mages.ui.components.composer

import androidx.compose.foundation.text.input.OutputTransformation
import androidx.compose.foundation.text.input.TextFieldBuffer
import androidx.compose.ui.text.SpanStyle

private val EMOTE_WITH_SHORTCODE =
    Regex("""!\[(?:\\.|[^\]\\])*]\(mxc://[^ )]+\s+"([^"]*)"\)""")

class ComposerOutputTransformation(
    private val mentions: () -> List<ComposerMentionRange> = { emptyList() },
    private val mentionStyle: SpanStyle = SpanStyle(),
) : OutputTransformation {

    override fun TextFieldBuffer.transformOutput() {
        val mentionRanges = mentions()
        for (mention in mentionRanges) addStyle(mentionStyle, mention.start, mention.end)
        for ((range, replacement) in composerReplacements(originalText.toString()).asReversed()) {
            if (mentionRanges.any { range.first < it.end && range.last >= it.start }) continue
            replace(range.first, range.last + 1, replacement)
        }
    }
}

internal fun composerReplacements(source: String): List<Pair<IntRange, String>> {
    val found = mutableListOf<Pair<IntRange, String>>()

    for (match in EMOTE_WITH_SHORTCODE.findAll(source)) {
        val shortcode = match.groupValues[1]
        if (shortcode.isNotBlank()) found += Pair(match.range, ":$shortcode:")
    }

    var nextStart = 0
    return found.sortedBy { it.first.first }.filter { (range, _) ->
        if (range.isEmpty() || range.first < nextStart || range.last >= source.length) {
            false
        } else {
            nextStart = range.last + 1
            true
        }
    }
}
