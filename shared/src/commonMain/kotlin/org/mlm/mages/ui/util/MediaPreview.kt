package org.mlm.mages.ui.util

import org.mlm.mages.AttachmentInfo
import org.mlm.mages.MatrixService

const val PREVIEW_THUMBNAIL_PX = 1024

private const val MAX_ORIGINAL_PREVIEW_BYTES = 16L * 1024 * 1024

private val ANIMATED_IMAGE_MIMES = setOf("image/gif", "image/webp", "image/apng")

internal fun isAnimatedImageMime(mime: String?): Boolean {
    val normalized = mime?.substringBefore(';')?.trim()?.lowercase() ?: return false
    return normalized in ANIMATED_IMAGE_MIMES
}

/**
 * Animated sources arrive either as a file path with an animated extension or,
 * on web, as a data URI carrying the mime the Rust bridge sniffed.
 */
internal fun isAnimatedImagePath(path: String?): Boolean {
    val normalized = path
        ?.trim()
        ?.lowercase()
        ?.substringBefore(';')
        ?.substringBefore('?')
        ?.takeIf { it.isNotBlank() }
        ?: return false
    return ANIMATED_IMAGE_MIMES.any { normalized.startsWith("data:$it") } ||
        listOf(".gif", ".webp", ".apng").any { normalized.endsWith(it) }
}

fun AttachmentInfo.isAnimatedImage(): Boolean = isAnimatedImageMime(mime)

/**
 * Keeps animated pack images whole so GIF/WebP emotes keep moving; anything
 * else goes through the cheaper avatar thumbnail.
 */
suspend fun MatrixService.emoteToCache(mxc: String, px: Int): String? {
    val original = runCatching { port.mxcOriginalToCache(mxc) }.getOrNull()
    return original ?: runCatching { avatars.resolve(mxc, px = px, crop = false) }.getOrNull()
}

suspend fun MatrixService.previewThumbnail(attachment: AttachmentInfo): Result<String> {
    if (attachment.isAnimatedImage()) return port.downloadAttachmentToCache(attachment)
    val thumbnail = thumbnailToCache(attachment, PREVIEW_THUMBNAIL_PX, PREVIEW_THUMBNAIL_PX, crop = false)
    if (thumbnail.isSuccess) return thumbnail
    val sizeBytes = attachment.sizeBytes ?: return thumbnail
    if (sizeBytes > MAX_ORIGINAL_PREVIEW_BYTES) return thumbnail
    return port.downloadAttachmentToCache(attachment)
}
