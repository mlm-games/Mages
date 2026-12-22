package org.mlm.mages.ui.util

import org.mlm.mages.ui.components.composer.composerToPlainBody
import org.mlm.mages.ui.components.composer.parseComposerMarkdown

data class RichText(val plain: String, val html: String?)

fun richTextFromMarkdown(text: String): RichText {
    val parsed = parseComposerMarkdown(text, emptyList()) ?: return RichText(text.trim(), null)
    val plain = composerToPlainBody(parsed).trim()
    if (parsed.hasSpoilers) return RichText(plain, null)
    return RichText(plain, parsed.formattedBody)
}
