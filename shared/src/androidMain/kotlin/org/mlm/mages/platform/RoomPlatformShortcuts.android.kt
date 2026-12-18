package org.mlm.mages.platform

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import androidx.compose.ui.graphics.toArgb
import androidx.core.content.ContextCompat
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.graphics.createBitmap
import androidx.core.graphics.drawable.IconCompat
import androidx.core.net.toUri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.math.min
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject
import org.mlm.mages.MatrixService
import org.mlm.mages.push.NotificationAvatarHelper
import org.mlm.mages.push.Notifier
import org.mlm.mages.shared.R
import org.mlm.mages.ui.components.core.extractInitials
import org.mlm.mages.ui.theme.avatarColorsFor

private const val SHORTCUT_ICON_PX = 512
private const val MIN_AVATAR_PX = 8

actual object RoomPlatformShortcuts : KoinComponent {

    private val context: Context by inject()
    private val service: MatrixService by inject()

    actual fun support(): RoomPlatformShortcutSupport {
        val homeSupported = ShortcutManagerCompat.isRequestPinShortcutSupported(context)

        return RoomPlatformShortcutSupport(
            homeScreenShortcut = homeSupported,
            bubbleShortcut = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R,
        )
    }

    actual suspend fun addHomeScreenShortcut(
        roomId: String,
        roomName: String?,
    ): Result<Unit> = runCatching {
        check(ShortcutManagerCompat.isRequestPinShortcutSupported(context)) {
            context.getString(R.string.shortcuts_unsupported)
        }

        val shortcutId = buildPinnedShortcutId(roomId)

        val mainActivityClass = Class.forName("org.mlm.mages.MainActivity")

        val intent = Intent(
            Intent.ACTION_VIEW,
            "mages://room?id=${Uri.encode(roomId)}".toUri(),
            context,
            mainActivityClass
        ).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }

        val label = (roomName ?: roomId).ifBlank { roomId }
        val avatarPath = withContext(Dispatchers.IO) {
            withTimeoutOrNull(2_000) {
                service.initFromDisk()
                val avatarUrl = service.portOrNull?.roomProfile(roomId)?.avatarUrl
                    ?: return@withTimeoutOrNull null
                service.avatars.resolve(avatarUrl, px = 256, crop = true)
            }
        }

        val shortcut = ShortcutInfoCompat.Builder(context, shortcutId)
            .setShortLabel(label.take(32))
            .setLongLabel(label)
            .setIcon(roomShortcutIcon(roomId, label, avatarPath))
            .setIntent(intent)
            .build()

        // A shortcut with this id may already be pinned; refresh it first,
        // since a pin request for an existing id leaves its icon untouched.
        runCatching { ShortcutManagerCompat.updateShortcuts(context, listOf(shortcut)) }
        val requested = ShortcutManagerCompat.requestPinShortcut(context, shortcut, null)
        check(requested) { "Launcher rejected pin request" }
    }

    actual fun openInBubble(
        roomId: String,
        roomName: String?,
    ): Result<Unit> = runCatching {
        val label = (roomName ?: roomId).ifBlank { roomId }
        val avatarUrl = runBlocking {
            withTimeoutOrNull(2_000) {
                service.initFromDisk()
                service.portOrNull?.roomProfile(roomId)?.avatarUrl
            }
        }
        val avatar = runBlocking {
            NotificationAvatarHelper.resolve(
                context = context,
                service = service,
                avatarUrl = avatarUrl,
                displayName = label,
                userId = roomId,
                fallbackRes = R.drawable.ic_notif_status_bar,
            )
        }
        val posted = runBlocking {
            Notifier.showManualBubble(context, roomId, label, avatar)
        }
        check(posted) { context.getString(R.string.bubble_unavailable) }
    }

    /**
     * The room picture as the icon, or the room's generated initials avatar
     * when it has none; the launcher mask shapes the result.
     */
    private fun roomShortcutIcon(roomId: String, label: String, avatarPath: String?): IconCompat {
        val avatar = avatarPath
            ?.takeUnless { it.startsWith("mxc://") || it.startsWith("data:") }
            ?.let(::decodeAvatar)

        val size = SHORTCUT_ICON_PX
        val output = createBitmap(size, size)
        val canvas = Canvas(output)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)

        if (avatar != null) {
            val side = min(avatar.width, avatar.height)
            val src = Rect(
                (avatar.width - side) / 2,
                (avatar.height - side) / 2,
                (avatar.width + side) / 2,
                (avatar.height + side) / 2,
            )
            canvas.drawBitmap(avatar, src, Rect(0, 0, size, size), paint)
        } else {
            val colors = avatarColorsFor(roomId)
            paint.color = colors.container.toArgb()
            canvas.drawRect(0f, 0f, size.toFloat(), size.toFloat(), paint)

            paint.color = colors.content.toArgb()
            paint.textAlign = Paint.Align.CENTER
            paint.textSize = size * 0.4f
            paint.typeface = Typeface.DEFAULT_BOLD
            canvas.drawText(
                extractInitials(label),
                size / 2f,
                size / 2f - (paint.descent() + paint.ascent()) / 2f,
                paint,
            )
        }

        return IconCompat.createWithAdaptiveBitmap(output)
    }

    /** Samples the decode down to icon size so a huge avatar cannot exhaust memory. */
    private fun decodeAvatar(path: String): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        runCatching { BitmapFactory.decodeFile(path, bounds) }
        if (bounds.outWidth < MIN_AVATAR_PX || bounds.outHeight < MIN_AVATAR_PX) return null

        var sample = 1
        while (bounds.outWidth / (sample * 2) >= SHORTCUT_ICON_PX) sample *= 2
        return runCatching {
            BitmapFactory.decodeFile(path, BitmapFactory.Options().apply { inSampleSize = sample })
        }.getOrNull()
    }

    private fun buildPinnedShortcutId(roomId: String): String {
        return "room_home_$roomId"
    }
}
