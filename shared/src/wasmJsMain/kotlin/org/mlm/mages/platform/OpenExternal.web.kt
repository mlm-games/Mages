package org.mlm.mages.platform

import androidx.compose.runtime.Composable
import kotlinx.browser.document
import kotlinx.browser.window
import org.w3c.dom.HTMLAnchorElement

@Composable
actual fun rememberFileOpener(): (String, String?) -> Boolean {
    return { url, _ -> openUrl(url) }
}

fun openUrl(url: String): Boolean {
    val trimmed = url.trim()
    if (trimmed.startsWith("javascript:", ignoreCase = true)) return false

    return try {
        val resolved = openableUrl(trimmed) ?: return false
        val a = document.createElement("a") as HTMLAnchorElement
        a.href = resolved
        a.rel = "noopener noreferrer"
        a.target = when {
            resolved.startsWith("http://") || resolved.startsWith("https://") ||
            resolved.startsWith("blob:") || resolved.startsWith("data:") -> "_blank"
            else -> "_self"
        }
        document.body?.appendChild(a)
        a.click()
        a.remove()
        if (resolved.startsWith("blob:") && trimmed.startsWith("data:", ignoreCase = true)) {
            revokeBlobUrlLater(resolved, 60_000)
        }
        true
    } catch (_: Throwable) {
        false
    }
}

fun downloadUrl(url: String, filename: String): Boolean {
    return try {
        val resolved = openableUrl(url) ?: return false
        val anchor = document.createElement("a") as HTMLAnchorElement
        anchor.href = resolved
        anchor.download = filename
        anchor.setAttribute("style", "display:none")
        document.body?.appendChild(anchor)
        anchor.click()
        document.body?.removeChild(anchor)
        if (resolved.startsWith("blob:") && url.startsWith("data:", ignoreCase = true)) {
            revokeBlobUrlLater(resolved, 60_000)
        }
        true
    } catch (_: Throwable) {
        false
    }
}

private fun openableUrl(url: String): String? {
    if (!url.startsWith("data:", ignoreCase = true)) return url
    val marker = ";base64,"
    val markerIndex = url.indexOf(marker, ignoreCase = true)
    if (markerIndex <= 5) return null
    val mime = url.substring(5, markerIndex).trim().ifBlank { "application/octet-stream" }
    val payload = url.substring(markerIndex + marker.length).filterNot { it.isWhitespace() }
    if (payload.isEmpty()) return null
    return createBlobUrlFromBase64(payload, mime)
}

@JsFun("""(base64, mime) => {
  try {
    const bin = atob(base64);
    const bytes = new Uint8Array(bin.length);
    for (let i = 0; i < bin.length; i++) bytes[i] = bin.charCodeAt(i);
    const blob = new Blob([bytes], { type: mime || 'application/octet-stream' });
    return URL.createObjectURL(blob);
  } catch (_) {
    return null;
  }
}""")
private external fun createBlobUrlFromBase64(base64: String, mime: String): String?

@JsFun("""(url, ms) => {
  setTimeout(() => { try { URL.revokeObjectURL(url); } catch (_) {} }, ms);
}""")
private external fun revokeBlobUrlLater(url: String, ms: Int)
