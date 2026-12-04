package org.mlm.mages.ui.components.composer

import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.input.OffsetMapping
import androidx.compose.ui.text.input.TransformedText
import androidx.compose.ui.text.input.VisualTransformation

private val EMOTE_WITH_SHORTCODE =
    Regex("""!\[(?:\\.|[^\]\\])*]\(mxc://[^ )]+\s+"([^"]*)"\)""")

internal object ComposerVisualTransformation : VisualTransformation {
    override fun filter(text: AnnotatedString): TransformedText {
        val replacements = composerReplacements(text.text)
        if (replacements.isEmpty()) return TransformedText(text, OffsetMapping.Identity)

        val display = AnnotatedString.Builder()
        val spans = mutableListOf<ReplacementSpan>()
        var cursor = 0
        for ((source, label) in replacements) {
            display.append(text.subSequence(cursor, source.first))
            val start = display.length
            display.append(label)
            spans += ReplacementSpan(source, start until display.length)
            cursor = source.last + 1
        }
        display.append(text.subSequence(cursor, text.length))
        return TransformedText(display.toAnnotatedString(), ComposerOffsetMapping(spans))
    }
}

internal fun composerReplacements(source: String): List<Pair<IntRange, String>> {
    val found = composerMentionLinks(source).mapTo(mutableListOf()) {
        it.source to mentionPlainText(it.label)
    }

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

private data class ReplacementSpan(val source: IntRange, val display: IntRange)

private class ComposerOffsetMapping(private val spans: List<ReplacementSpan>) : OffsetMapping {
    override fun originalToTransformed(offset: Int): Int {
        var delta = 0
        for ((source, display) in spans) {
            if (offset <= source.first) break
            if (offset <= source.last) return display.first
            delta += (display.last - display.first) - (source.last - source.first)
        }
        return offset + delta
    }

    override fun transformedToOriginal(offset: Int): Int {
        var delta = 0
        for ((source, display) in spans) {
            if (offset <= display.first) break
            if (offset <= display.last) return (offset + delta).coerceAtMost(source.last)
            delta += (source.last - source.first) - (display.last - display.first)
        }
        return offset + delta
    }
}
