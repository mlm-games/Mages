package org.mlm.mages.push

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Context.NOTIFICATION_SERVICE
import android.content.Intent
import android.content.res.Resources
import android.media.AudioManager
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.graphics.drawable.IconCompat
import androidx.core.app.Person
import androidx.core.app.RemoteInput
import androidx.core.content.FileProvider
import androidx.core.net.toUri
import io.github.mlmgames.settings.core.SettingsRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject
import org.mlm.mages.settings.AppSettings
import org.mlm.mages.shared.R
import org.mlm.mages.calls.INCOMING_CALL_TIMEOUT_MS
import java.io.File

object AndroidNotificationHelper : KoinComponent {

    data class NotificationText(val title: String, val body: String)

    private fun callNotificationId(roomId: String): Int =
        ("call_$roomId").hashCode()

    private fun callScreenRequestCode(roomId: String, eventId: String?): Int =
        ("call_${roomId}_${eventId.orEmpty()}").hashCode()

    private fun callAnswerRequestCode(roomId: String, eventId: String?): Int =
        ("call_answer_${roomId}_${eventId.orEmpty()}").hashCode()

    private fun callRingRequestCode(roomId: String, eventId: String?): Int =
        ("call_ring_${roomId}_${eventId.orEmpty()}").hashCode()

    fun showIncomingCall(
        ctx: Context,
        roomId: String,
        eventId: String,
        callerName: String,
        roomName: String,
        callerAvatarPath: String? = null,
        isVoiceOnly: Boolean = false,
        isDm: Boolean = false,
        callerUserId: String? = null,
        expiresAtMs: Long? = null,
    ) {
        AppNotificationChannels.ensureCreated(ctx)
        val mgr = ctx.getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        val notifId = callNotificationId(roomId)
        val screenRequestCode = callScreenRequestCode(roomId, eventId)

        val incomingScreenIntent = createFullScreenCallIntent(
            ctx = ctx,
            roomId = roomId,
            roomName = roomName,
            callerName = callerName,
            eventId = eventId,
            callerAvatarPath = callerAvatarPath,
            requestCode = screenRequestCode,
            isVoiceOnly = isVoiceOnly,
            isDm = isDm,
            expiresAtMs = expiresAtMs,
            callerUserId = callerUserId,
        )

        val joinIntent = createCallJoinIntent(ctx, roomId, eventId, notifId, isVoiceOnly)
        val ringScreenIntent = createRingScreenIntent(
            ctx = ctx,
            roomId = roomId,
            roomName = roomName,
            callerName = callerName,
            eventId = eventId,
            callerAvatarPath = callerAvatarPath,
            requestCode = callRingRequestCode(roomId, eventId),
            isVoiceOnly = isVoiceOnly,
            isDm = isDm,
            expiresAtMs = expiresAtMs,
            callerUserId = callerUserId,
        )
        val answerIntent = createAnswerCallIntent(
            ctx = ctx,
            roomId = roomId,
            roomName = roomName,
            callerName = callerName,
            eventId = eventId,
            callerAvatarPath = callerAvatarPath,
            requestCode = callAnswerRequestCode(roomId, eventId),
            isVoiceOnly = isVoiceOnly,
            isDm = isDm,
            expiresAtMs = expiresAtMs,
            callerUserId = callerUserId,
        ) ?: joinIntent
        val declineIntent = createCallDeclineIntent(ctx, roomId, eventId, notifId)
        val deleteIntent = createCallDeleteIntent(ctx, roomId, notifId, eventId, callerName, roomName, isVoiceOnly)

        val callerIcon = callerAvatarPath?.let { path ->
            runCatching {
                val file = File(path)
                if (file.exists()) BitmapFactory.decodeFile(path) else null
            }.getOrNull()
        }

        val caller = Person.Builder()
            .setName(truncateNotificationName(callerName))
            .setKey(callerUserId ?: roomId)
            .apply { callerIcon?.let { setIcon(IconCompat.createWithBitmap(it)) } }
            .build()

        val style = NotificationCompat.CallStyle.forIncomingCall(
            caller,
            declineIntent,
            answerIntent
        ).setIsVideo(!isVoiceOnly)

        val builder = NotificationCompat.Builder(ctx, AppNotificationChannels.CHANNEL_CALLS)
            .setSmallIcon(R.drawable.ic_notif_status_bar)
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setOngoing(true)
            .setAutoCancel(true)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setStyle(style)
            .setContentIntent(incomingScreenIntent ?: ringScreenIntent ?: joinIntent)
            .setDeleteIntent(deleteIntent)
            .setTimeoutAfter(INCOMING_CALL_TIMEOUT_MS)
            .setSound(Settings.System.DEFAULT_RINGTONE_URI, AudioManager.STREAM_RING)
            .addPerson(caller)
            .setShowWhen(false)
            .setGroup(Notifier.groupKey(ctx))
            .apply { callerIcon?.let { setLargeIcon(it) } }
            .setFullScreenIntent(incomingScreenIntent, true) // TODO: precall it when the setting is enabled
            .addExtras(
                Bundle().apply {
                    putString(NotificationReconcileWorker.EXTRA_MATRIX_ROOM_ID, roomId)
                    putString(NotificationReconcileWorker.EXTRA_MATRIX_EVENT_ID, eventId)
                }
            )

        mgr.notify(notifId, builder.build().apply {
            flags = flags or Notification.FLAG_INSISTENT
        })
        runCatching {
            CallTelecomBridge.onIncomingRinging?.invoke(roomId, eventId, roomName, !isVoiceOnly)
        }
        Notifier.updateSummaryNotification(ctx)
    }

    fun cancelCallNotification(ctx: Context, roomId: String, retireTelecom: Boolean = true) {
        val mgr = ctx.getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        mgr.cancel(callNotificationId(roomId))
        if (retireTelecom) {
            runCatching { CallTelecomBridge.onIncomingGone?.invoke(roomId) }
        }
        Notifier.updateSummaryNotification(ctx)
    }

    fun dismissCallUi(
        ctx: Context,
        roomId: String,
        eventId: String? = null,
        silent: Boolean = false,
        retireTelecom: Boolean = true,
    ) {
        cancelCallNotification(ctx, roomId, retireTelecom)
        CallTelecomBridge.sendCallDismissed(ctx, roomId, eventId, silent)
    }

    private fun isFlaggedBubble(notification: Notification): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
            (notification.flags and Notification.FLAG_BUBBLE) != 0

    private fun hasBubbleMetadata(notification: Notification): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && notification.bubbleMetadata != null

    // Room receipts exclude threads, so a room-level clear must keep them by default.
    fun cancelRoomNotification(
        ctx: Context,
        roomId: String,
        force: Boolean = false,
        includeThreads: Boolean = false,
    ) {
        val mgr = ctx.getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        val conversationNotifications = mgr.activeNotifications
            .filter {
                it.notification.extras
                    .getString(NotificationReconcileWorker.EXTRA_MATRIX_ROOM_ID) == roomId &&
                    (it.notification.channelId == AppNotificationChannels.CHANNEL_MESSAGES ||
                        it.notification.channelId == AppNotificationChannels.CHANNEL_MESSAGES_SILENT) &&
                    (includeThreads || it.notification.extras
                        .getString(NotificationReconcileWorker.EXTRA_MATRIX_THREAD_ID) == null)
            }
        val bubbleOpen = BubbleActivityTracker.isBubbleOpen(roomId)
        val bubbledIds = conversationNotifications
            .filter { entry ->
                val notification = entry.notification
                isSuppressibleBubble(notification) && (
                    isFlaggedBubble(notification) ||
                        (bubbleOpen && hasBubbleMetadata(notification)) ||
                        (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
                            notification.bubbleMetadata?.isNotificationSuppressed == true &&
                            notification.extras.containsKey(NotificationReconcileWorker.EXTRA_MATRIX_TS))
                    )
            }
            .map { it.id }
            .toSet()
        val keepIds = if (force) emptySet() else bubbledIds
        if (force && bubbledIds.isNotEmpty()) {
            BubbleActivityTracker.clear(roomId)
        }
        val messageIds = conversationNotifications.map { it.id }.toMutableSet()
        messageIds.removeAll(keepIds)
        keepIds.forEach { keepId ->
            if (!suppressBubbledNotification(ctx, mgr, keepId)) {
                messageIds.add(keepId)
            }
        }

        messageIds.forEach { mgr.cancel(it) }
        if (includeThreads) {
            if (force) {
                runCatching { ConversationShortcutPublisher.remove(ctx, roomId) }
            }
            conversationNotifications
                .mapNotNull {
                    it.notification.extras
                        .getString(NotificationReconcileWorker.EXTRA_MATRIX_THREAD_ID)
                }
                .forEach { runCatching { ConversationShortcutPublisher.remove(ctx, roomId, it) } }
        }
        Notifier.updateSummaryNotification(ctx)
    }

    fun cancelThreadNotification(ctx: Context, roomId: String, threadId: String) {
        val mgr = ctx.getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        mgr.activeNotifications
            .filter {
                it.notification.extras
                    .getString(NotificationReconcileWorker.EXTRA_MATRIX_ROOM_ID) == roomId &&
                    it.notification.extras
                        .getString(NotificationReconcileWorker.EXTRA_MATRIX_THREAD_ID) == threadId
            }
            .forEach { mgr.cancel(it.id) }
        runCatching { ConversationShortcutPublisher.remove(ctx, roomId, threadId) }
        Notifier.updateSummaryNotification(ctx)
    }

    private fun isSuppressibleBubble(notification: Notification): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return false
        val meta = notification.bubbleMetadata ?: return false
        return meta.intent != null && meta.icon != null
    }

    fun cancelAllMessageNotifications(ctx: Context) {
        val mgr = ctx.getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        mgr.activeNotifications
            .filter {
                it.notification.channelId == AppNotificationChannels.CHANNEL_MESSAGES ||
                    it.notification.channelId == AppNotificationChannels.CHANNEL_MESSAGES_SILENT
            }
            .forEach { mgr.cancel(it.tag, it.id) }
        Notifier.updateSummaryNotification(ctx)
    }

    private fun suppressBubbledNotification(
        ctx: Context,
        mgr: NotificationManager,
        id: Int,
    ): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return false
        val existing = mgr.activeNotifications.find { it.id == id }?.notification ?: return true
        val meta = existing.bubbleMetadata ?: return false
        if (meta.isNotificationSuppressed) return true
        val intent = meta.intent ?: return false
        val icon = meta.icon ?: return false
        val bubble = Notification.BubbleMetadata.Builder(intent, icon)
            .setSuppressNotification(true)
        if (meta.desiredHeightResId != 0) {
            bubble.setDesiredHeightResId(meta.desiredHeightResId)
        } else if (meta.desiredHeight > 0) {
            bubble.setDesiredHeight(meta.desiredHeight)
        }
        meta.deleteIntent?.let { bubble.setDeleteIntent(it) }
        if (meta.autoExpandBubble) bubble.setAutoExpandBubble(true)
        val updated = runCatching {
            Notification.Builder.recoverBuilder(ctx, existing)
                .setBubbleMetadata(bubble.build())
                .setOnlyAlertOnce(true)
                .build()
        }.getOrNull() ?: return false
        mgr.notify(id, updated)
        return true
    }

    fun showInviteNotification(
        ctx: Context,
        roomId: String,
        eventId: String,
        inviterName: String,
        roomName: String
    ) {
        AppNotificationChannels.ensureCreated(ctx)
        val mgr = ctx.getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        val notifId = ("invite_$roomId").hashCode()
        val shownInviterName = truncateNotificationName(inviterName)
        val shownRoomName = truncateNotificationName(roomName)

        val notification = NotificationCompat.Builder(ctx, AppNotificationChannels.CHANNEL_INVITES)
            .setSmallIcon(R.drawable.ic_notif_status_bar)
            .setContentTitle(ctx.getString(R.string.notif_invite_title))
            .setContentText(ctx.getString(R.string.notif_invite_body, shownInviterName, shownRoomName))
            .setStyle(NotificationCompat.BigTextStyle()
                .bigText(ctx.getString(R.string.notif_invite_body, shownInviterName, shownRoomName)))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_REMINDER)
            .setAutoCancel(true)
            .setContentIntent(createOpenIntent(ctx, roomId, eventId, notifId))
            .addAction(R.drawable.ic_notif_status_bar, ctx.getString(R.string.notif_decline),
                createDeclineInviteIntent(ctx, roomId, notifId))
            .addAction(R.drawable.ic_notif_status_bar, ctx.getString(R.string.notif_accept),
                createAcceptInviteIntent(ctx, roomId, notifId))
            .build()

        mgr.notify(notifId, notification)
    }

    private fun createFullScreenCallIntent(
        ctx: Context,
        roomId: String,
        roomName: String,
        callerName: String,
        eventId: String?,
        callerAvatarPath: String? = null,
        requestCode: Int,
        isVoiceOnly: Boolean = false,
        isDm: Boolean = false,
        expiresAtMs: Long? = null,
        callerUserId: String? = null,
    ): PendingIntent? {
        val settingsRepo: SettingsRepository<AppSettings> by inject()

        val showCallScreen = runBlocking(Dispatchers.IO) { settingsRepo.flow.first().showIncomingCallScreen }
        if (!showCallScreen) return null

        // Do not kick the user into system settings during an incoming call.
        // If FSI is unavailable, we still return the PendingIntent so notification taps
        // open the native incoming-call screen consistently.
        val intent = createIncomingCallScreenIntent(
            ctx = ctx,
            roomId = roomId,
            roomName = roomName,
            callerName = callerName,
            eventId = eventId,
            callerAvatarPath = callerAvatarPath,
            isVoiceOnly = isVoiceOnly,
            isDm = isDm,
            expiresAtMs = expiresAtMs,
            answerImmediately = false,
            callerUserId = callerUserId,
        ) ?: createCallJoinIntentRaw(ctx, roomId, eventId, isVoiceOnly)

        return PendingIntent.getActivity(
            ctx,
            requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun createAnswerCallIntent(
        ctx: Context,
        roomId: String,
        roomName: String,
        callerName: String,
        eventId: String?,
        callerAvatarPath: String? = null,
        requestCode: Int,
        isVoiceOnly: Boolean = false,
        isDm: Boolean = false,
        expiresAtMs: Long? = null,
        callerUserId: String? = null,
    ): PendingIntent? {
        val intent = createIncomingCallScreenIntent(
            ctx = ctx,
            roomId = roomId,
            roomName = roomName,
            callerName = callerName,
            eventId = eventId,
            callerAvatarPath = callerAvatarPath,
            isVoiceOnly = isVoiceOnly,
            isDm = isDm,
            expiresAtMs = expiresAtMs,
            answerImmediately = true,
            callerUserId = callerUserId,
        ) ?: return null

        return PendingIntent.getActivity(
            ctx,
            requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun createRingScreenIntent(
        ctx: Context,
        roomId: String,
        roomName: String,
        callerName: String,
        eventId: String?,
        callerAvatarPath: String? = null,
        requestCode: Int,
        isVoiceOnly: Boolean = false,
        isDm: Boolean = false,
        expiresAtMs: Long? = null,
        callerUserId: String? = null,
    ): PendingIntent? {
        val intent = createIncomingCallScreenIntent(
            ctx = ctx,
            roomId = roomId,
            roomName = roomName,
            callerName = callerName,
            eventId = eventId,
            callerAvatarPath = callerAvatarPath,
            isVoiceOnly = isVoiceOnly,
            isDm = isDm,
            expiresAtMs = expiresAtMs,
            answerImmediately = false,
            callerUserId = callerUserId,
        ) ?: return null

        return PendingIntent.getActivity(
            ctx,
            requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun createIncomingCallScreenIntent(
        ctx: Context,
        roomId: String,
        roomName: String,
        callerName: String,
        eventId: String?,
        callerAvatarPath: String?,
        isVoiceOnly: Boolean,
        isDm: Boolean,
        expiresAtMs: Long?,
        answerImmediately: Boolean,
        callerUserId: String? = null,
    ): Intent? = try {
        val activityClass = Class.forName("org.mlm.mages.activities.IncomingCallActivity")
        Intent(ctx, activityClass).apply {
            putExtra("room_id", roomId)
            putExtra("room_name", roomName)
            putExtra("caller_name", callerName)
            putExtra("event_id", eventId)
            putExtra("caller_avatar_path", callerAvatarPath)
            putExtra("is_voice_only", isVoiceOnly)
            putExtra("is_dm", isDm)
            putExtra("answer_immediately", answerImmediately)
            callerUserId?.let { putExtra("caller_user_id", it) }
            expiresAtMs?.let { putExtra("expires_at_ms", it) }
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP or
                    Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS or
                    Intent.FLAG_ACTIVITY_NO_USER_ACTION
        }
    } catch (e: ClassNotFoundException) {
        e.printStackTrace()
        null
    }

    private fun createOpenIntent(
        ctx: Context,
        roomId: String,
        eventId: String,
        requestCode: Int
    ): PendingIntent {
        val uriBuilder = Uri.Builder()
            .scheme("mages")
            .authority("room")
            .appendQueryParameter("id", roomId)
        if (eventId.isNotBlank()) {
            uriBuilder.appendQueryParameter("event", eventId)
        }
        val uri = uriBuilder.build()

        val intent = Intent(Intent.ACTION_VIEW, uri).apply {
            setPackage(ctx.packageName)
            // LAUNCH_ADJACENT lets the notification open into the free pane of an existing
            // split screen instead of taking over full screen.
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or
                Intent.FLAG_ACTIVITY_LAUNCH_ADJACENT
        }

        return PendingIntent.getActivity(
            ctx, requestCode, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun createCallJoinIntentRaw(
        ctx: Context,
        roomId: String,
        eventId: String?,
        isVoiceOnly: Boolean
    ): Intent {
        val uriBuilder = Uri.Builder()
            .scheme("mages")
            .authority("room")
            .appendQueryParameter("id", roomId)
            .appendQueryParameter("join_call", "1")
            .appendQueryParameter("incoming", "1")
            .appendQueryParameter("voice_only", if (isVoiceOnly) "1" else "0")

        eventId?.let { uriBuilder.appendQueryParameter("event", it) }

        return Intent(Intent.ACTION_VIEW, uriBuilder.build()).apply {
            setPackage(ctx.packageName)
            // LAUNCH_ADJACENT lets the notification open into the free pane of an existing
            // split screen instead of taking over full screen.
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or
                Intent.FLAG_ACTIVITY_LAUNCH_ADJACENT
        }
    }

    private fun createCallJoinIntent(
        ctx: Context,
        roomId: String,
        eventId: String?,
        requestCode: Int,
        isVoiceOnly: Boolean
    ): PendingIntent {
        val uri = Uri.Builder()
            .scheme("mages")
            .authority("room")
            .appendQueryParameter("id", roomId)
            .appendQueryParameter("join_call", "1")
            .appendQueryParameter("incoming", "1")
            .appendQueryParameter("voice_only", if (isVoiceOnly) "1" else "0")
            .apply { eventId?.let { appendQueryParameter("event", it) } }
            .build()

        val intent = Intent(Intent.ACTION_VIEW, uri).apply {
            setPackage(ctx.packageName)
            // LAUNCH_ADJACENT lets the notification open into the free pane of an existing
            // split screen instead of taking over full screen.
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or
                Intent.FLAG_ACTIVITY_LAUNCH_ADJACENT
        }

        return PendingIntent.getActivity(
            ctx, requestCode, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun createCallDeclineIntent(
        ctx: Context,
        roomId: String,
        eventId: String,
        requestCode: Int
    ): PendingIntent {
        val intent = Intent(ctx, NotificationActionReceiver::class.java).apply {
            action = NotificationActionReceiver.ACTION_DECLINE_CALL
            putExtra(NotificationActionReceiver.EXTRA_ROOM_ID, roomId)
            putExtra(NotificationActionReceiver.EXTRA_EVENT_ID, eventId)
            putExtra(NotificationActionReceiver.EXTRA_NOTIF_ID, requestCode)
        }
        return PendingIntent.getBroadcast(
            ctx, requestCode + 3, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun createCallDeleteIntent(
        ctx: Context,
        roomId: String,
        requestCode: Int,
        eventId: String,
        callerName: String,
        roomName: String,
        isVoiceOnly: Boolean = false
    ): PendingIntent {
        val intent = Intent(ctx, NotificationActionReceiver::class.java).apply {
            action = NotificationActionReceiver.ACTION_DISMISS_CALL
            putExtra(NotificationActionReceiver.EXTRA_ROOM_ID, roomId)
            putExtra(NotificationActionReceiver.EXTRA_EVENT_ID, eventId)
            putExtra(NotificationActionReceiver.EXTRA_NOTIF_ID, requestCode)
            putExtra(NotificationActionReceiver.EXTRA_CALLER_NAME, callerName)
            putExtra(NotificationActionReceiver.EXTRA_ROOM_NAME, roomName)
            putExtra(NotificationActionReceiver.EXTRA_IS_VOICE_ONLY, isVoiceOnly)
        }
        return PendingIntent.getBroadcast(
            ctx, requestCode + 4, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    fun showMissedCallNotification(
        ctx: Context,
        roomId: String,
        callerName: String,
        roomName: String,
        isVoiceOnly: Boolean = false
    ) {
        AppNotificationChannels.ensureCreated(ctx)
        val mgr = ctx.getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        val notifId = ("missed_call_$roomId").hashCode()

        val title = ctx.getString(
            if (isVoiceOnly) R.string.notif_missed_voice else R.string.notif_missed_call
        )
        val shownCallerName = truncateNotificationName(callerName)
        val shownRoomName = truncateNotificationName(roomName)
        val body = if (callerName == roomName) {
            ctx.getString(R.string.notif_from_caller, shownCallerName)
        } else {
            ctx.getString(R.string.notif_from_caller_in_room, shownCallerName, shownRoomName)
        }

        val notification = NotificationCompat.Builder(ctx, AppNotificationChannels.CHANNEL_CALLS_SILENT)
            .setSmallIcon(R.drawable.ic_notif_status_bar)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .apply {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    setCategory(Notification.CATEGORY_MISSED_CALL)
                } else {
                    setCategory(NotificationCompat.CATEGORY_EVENT)
                }
            }
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setAutoCancel(true)
            .setContentIntent(createOpenIntent(ctx, roomId, "", notifId))
            .addAction(
                R.drawable.ic_notif_status_bar,
                ctx.getString(R.string.notif_call_back),
                createCallJoinIntent(ctx, roomId, null, notifId + 20, isVoiceOnly)
            )
            .setGroup(Notifier.groupKey(ctx))
            .build()

        mgr.notify(notifId, notification)
        Notifier.updateSummaryNotification(ctx)
    }

    private fun createAcceptInviteIntent(
        ctx: Context,
        roomId: String,
        notifId: Int
    ): PendingIntent {
        val intent = Intent(ctx, NotificationActionReceiver::class.java).apply {
            action = NotificationActionReceiver.ACTION_ACCEPT_INVITE
            putExtra(NotificationActionReceiver.EXTRA_ROOM_ID, roomId)
            putExtra(NotificationActionReceiver.EXTRA_NOTIF_ID, notifId)
        }
        return PendingIntent.getBroadcast(
            ctx, notifId + 10, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun createDeclineInviteIntent(
        ctx: Context,
        roomId: String,
        notifId: Int
    ): PendingIntent {
        val intent = Intent(ctx, NotificationActionReceiver::class.java).apply {
            action = NotificationActionReceiver.ACTION_DECLINE_INVITE
            putExtra(NotificationActionReceiver.EXTRA_ROOM_ID, roomId)
            putExtra(NotificationActionReceiver.EXTRA_NOTIF_ID, notifId)
        }
        return PendingIntent.getBroadcast(
            ctx, notifId + 11, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun createMarkReadAction(
        ctx: Context,
        roomId: String,
        eventId: String,
        notifId: Int
    ): NotificationCompat.Action {
        val intent = Intent(ctx, NotificationActionReceiver::class.java).apply {
            action = NotificationActionReceiver.ACTION_MARK_READ
            putExtra(NotificationActionReceiver.EXTRA_ROOM_ID, roomId)
            putExtra(NotificationActionReceiver.EXTRA_EVENT_ID, eventId)
            putExtra(NotificationActionReceiver.EXTRA_NOTIF_ID, notifId)
        }
        return NotificationCompat.Action.Builder(
            R.drawable.ic_notif_status_bar, ctx.getString(R.string.notif_mark_read),
            PendingIntent.getBroadcast(
                ctx, notifId + 1, intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        ).build()
    }

    private fun createReplyAction(
        ctx: Context,
        roomId: String,
        eventId: String,
        notifId: Int
    ): NotificationCompat.Action {
        val intent = Intent(ctx, NotificationActionReceiver::class.java).apply {
            action = NotificationActionReceiver.ACTION_REPLY
            putExtra(NotificationActionReceiver.EXTRA_ROOM_ID, roomId)
            putExtra(NotificationActionReceiver.EXTRA_EVENT_ID, eventId)
            putExtra(NotificationActionReceiver.EXTRA_NOTIF_ID, notifId)
        }

        val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0

        return NotificationCompat.Action.Builder(
            R.drawable.ic_notif_status_bar, ctx.getString(R.string.notif_reply),
            PendingIntent.getBroadcast(ctx, notifId + 2, intent, flags)
        )
            .addRemoteInput(
                RemoteInput.Builder(NotificationActionReceiver.KEY_TEXT_REPLY)
                    .setLabel(ctx.getString(R.string.notif_reply))
                    .build()
            )
            .setAllowGeneratedReplies(true)
            .build()
    }

    private fun requestFullScreenNotificationPermission(ctx: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            runCatching {
                ctx.startActivity(
                    Intent(Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT).apply {
                        data = "package:${ctx.packageName}".toUri()
                        flags = Intent.FLAG_ACTIVITY_NEW_TASK
                    }
                )
            }
        }
    }
}

object Notifier {

    internal fun groupKey(context: Context) = "${context.packageName}.NOTIFICATIONS"
    private val SUMMARY_NOTIFICATION_ID = "org.mlm.mages.NOTIFICATIONS.summary".hashCode()

    fun messageNotificationId(roomId: String, threadId: String? = null): Int =
        if (threadId == null) roomId.hashCode() else "$roomId:$threadId".hashCode()

    private const val REQUEST_BUBBLE = 2000
    private const val REQUEST_CONTENT = 3000
    private const val REQUEST_REPLY = 4000
    private const val REQUEST_READ = 5000
    private const val REQUEST_DISMISS = 6000
    private const val KEY_TEXT_REPLY = "key_text_reply"

    fun showConversationNotification(
        context: Context,
        roomId: String,
        roomName: String,
        eventId: String,
        senderName: String,
        senderUserId: String,
        messageBody: String,
        timestamp: Long,
        notificationId: Int,
        bubbleActivityClass: Class<*>?,
        fullOpenIntent: PendingIntent,
        senderAvatar: AvatarResult,
        roomAvatar: AvatarResult,
        isDm: Boolean = false,
        threadId: String? = null,
        playSound: Boolean = true,
        mediaPath: String? = null,
        caption: String = "",
    ) {
        val isThread = !threadId.isNullOrBlank()
        val shownSenderName = truncateNotificationName(senderName)
        val shownRoomName = truncateNotificationName(roomName)
        val channelId = if (playSound) {
            AppNotificationChannels.CHANNEL_MESSAGES
        } else {
            AppNotificationChannels.CHANNEL_MESSAGES_SILENT
        }
        val conversationId = ConversationShortcutPublisher.shortcutId(roomId, threadId)
        val shortcutIntent = when {
            !threadId.isNullOrBlank() -> threadShortcutIntent(context, roomId, threadId)
            bubbleActivityClass != null -> Intent(context, bubbleActivityClass)
                .setAction(Intent.ACTION_VIEW)
                .putExtra(ConversationShortcutPublisher.EXTRA_ROOM_ID, roomId)
            else -> null
        }
        val conversationShortcutReady = shortcutIntent != null &&
            ConversationShortcutPublisher.publishOrUpdate(
                context = context,
                id = conversationId,
                label = if (isThread) {
                    context.getString(R.string.notif_thread_title, shownRoomName)
                } else {
                    shownRoomName
                },
                personName = if (isThread) shownRoomName else shownSenderName,
                personKey = conversationId,
                icon = roomAvatar.icon,
                intent = shortcutIntent,
            )

        val sender = Person.Builder()
            .setName(shownSenderName)
            .setKey(senderUserId)
            .setIcon(senderAvatar.icon)
            .build()

        val nm = NotificationManagerCompat.from(context)
        val existingStyle = nm.activeNotifications
            .find { it.id == notificationId }
            ?.notification
            ?.let { runCatching { NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(it) }.getOrNull() }

        // SystemUI is a separate uid and cannot read a file:// path into app
        // private storage, so a preview handed over that way silently never
        // renders. FileProvider is the only way SystemUI can open it.
        val previewUri = mediaPath?.let { path ->
            runCatching {
                File(path).takeIf { it.exists() }?.let {
                    FileProvider.getUriForFile(context, "${context.packageName}.provider", it)
                }
            }.getOrNull()
        }

        val style = existingStyle ?: NotificationCompat.MessagingStyle(sender)
            .setConversationTitle(
                when {
                    isThread -> context.getString(R.string.notif_thread_title, shownRoomName)
                    isDm -> null
                    else -> shownRoomName
                }
            )
            .setGroupConversation(!isDm || isThread)

        // An image message must carry non-empty text or SystemUI drops the image, and
        // that text is not rendered once the image shows, so a caption rides along as
        // its own message. Element X Android does the same.
        if (previewUri != null) {
            val imageMessage = NotificationCompat.MessagingStyle.Message(messageBody, timestamp, sender)
                .setData("image/*", previewUri)
            style.addMessage(imageMessage)
            if (caption.isNotBlank() && caption != messageBody) {
                style.addMessage(NotificationCompat.MessagingStyle.Message(caption, timestamp, sender))
            }
        } else {
            style.addMessage(
                NotificationCompat.MessagingStyle.Message(caption.ifBlank { messageBody }, timestamp, sender)
            )
        }

        val remoteInput = RemoteInput.Builder(KEY_TEXT_REPLY)
            .setLabel("Reply")
            .build()
        val replyIntent = PendingIntent.getBroadcast(
            context,
            REQUEST_REPLY + notificationId,
            Intent(context, NotificationActionReceiver::class.java)
                .setAction(NotificationActionReceiver.ACTION_REPLY)
                .putExtra(NotificationActionReceiver.EXTRA_ROOM_ID, roomId)
                .putExtra(NotificationActionReceiver.EXTRA_EVENT_ID, eventId)
                .putExtra(NotificationActionReceiver.EXTRA_NOTIF_ID, notificationId)
                .putExtra(NotificationActionReceiver.EXTRA_ROOM_NAME, shownRoomName)
                .putExtra(NotificationActionReceiver.EXTRA_SENDER_NAME, shownSenderName)
                .putExtra(NotificationActionReceiver.EXTRA_SENDER_USER_ID, senderUserId)
                .putExtra(NotificationActionReceiver.EXTRA_MESSAGE_BODY, messageBody)
                .apply { if (!threadId.isNullOrBlank()) putExtra(NotificationActionReceiver.EXTRA_THREAD_ID, threadId) },
            PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val replyAction = NotificationCompat.Action.Builder(
            R.drawable.ic_notif_status_bar, "Reply", replyIntent
        ).addRemoteInput(remoteInput).build()

        val markReadIntent = PendingIntent.getBroadcast(
            context,
            REQUEST_READ + notificationId,
            Intent(context, NotificationActionReceiver::class.java)
                .setAction(NotificationActionReceiver.ACTION_MARK_READ)
                .putExtra(NotificationActionReceiver.EXTRA_ROOM_ID, roomId)
                .putExtra(NotificationActionReceiver.EXTRA_EVENT_ID, eventId)
                .putExtra(NotificationActionReceiver.EXTRA_NOTIF_ID, notificationId)
                .putExtra(NotificationActionReceiver.EXTRA_ROOM_NAME, shownRoomName)
                .putExtra(NotificationActionReceiver.EXTRA_SENDER_NAME, shownSenderName)
                .putExtra(NotificationActionReceiver.EXTRA_MESSAGE_BODY, messageBody)
                .apply { if (!threadId.isNullOrBlank()) putExtra(NotificationActionReceiver.EXTRA_THREAD_ID, threadId) },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val markReadAction = NotificationCompat.Action.Builder(
            R.drawable.ic_notif_status_bar, context.getString(R.string.notif_mark_read), markReadIntent
        ).build()

        val dismissIntent = PendingIntent.getBroadcast(
            context,
            REQUEST_DISMISS + notificationId,
            Intent(context, NotificationActionReceiver::class.java)
                .setAction(NotificationActionReceiver.ACTION_DISMISSED)
                .putExtra(NotificationActionReceiver.EXTRA_ROOM_ID, roomId)
                .apply { if (!threadId.isNullOrBlank()) putExtra(NotificationActionReceiver.EXTRA_THREAD_ID, threadId) },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val builder = NotificationCompat.Builder(context, channelId)
            .setSmallIcon(R.drawable.ic_notif_status_bar)
            .setStyle(style)
            .setContentIntent(fullOpenIntent)
            .addAction(replyAction)
            .addAction(markReadAction)
            .setAutoCancel(true)
            .setDeleteIntent(dismissIntent)
            .setOnlyAlertOnce(false)
            .setCategory(Notification.CATEGORY_MESSAGE)
            .setGroupSummary(false)
            .apply { if (conversationShortcutReady) setShortcutId(conversationId) }

        val largeIconBitmap = if (isDm) senderAvatar.bitmap else roomAvatar.bitmap
        builder.setLargeIcon(largeIconBitmap)

        if (bubbleActivityClass != null && !isThread && BubbleEligibilityEvaluator.canBubble(context, roomId)) {
            val bubblePendingIntent = PendingIntent.getActivity(
                context,
                REQUEST_BUBBLE + notificationId,
                Intent(context, bubbleActivityClass)
                    .putExtra(ConversationShortcutPublisher.EXTRA_ROOM_ID, roomId),
                PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            val bubbleMetadata = NotificationCompat.BubbleMetadata.Builder(
                bubblePendingIntent, roomAvatar.icon
            )
                .setDesiredHeight((Resources.getSystem().displayMetrics.density * 480).toInt())
                .setSuppressNotification(false)
                .build()
            builder.setBubbleMetadata(bubbleMetadata)
        } else {
            builder.setGroup(groupKey(context))
        }

        builder.addExtras(
            Bundle().apply {
                putString(NotificationReconcileWorker.EXTRA_MATRIX_ROOM_ID, roomId)
                putString(NotificationReconcileWorker.EXTRA_MATRIX_EVENT_ID, eventId)
                putLong(NotificationReconcileWorker.EXTRA_MATRIX_TS, timestamp)
                putBoolean(NotificationActionReceiver.EXTRA_IS_DM, isDm)
                threadId?.let {
                    putString(NotificationReconcileWorker.EXTRA_MATRIX_THREAD_ID, it)
                }
            }
        )

        if (nm.areNotificationsEnabled()) {
            nm.notify(notificationId, builder.build())
        }

        updateSummaryNotification(context)
    }

    fun showManualBubble(
        context: Context,
        roomId: String,
        roomName: String,
        roomAvatar: AvatarResult,
    ): Boolean {
        if (!BubbleEligibilityEvaluator.canBubble(context, roomId)) return false
        val bubbleActivityClass = try {
            Class.forName("org.mlm.mages.activities.BubbleConversationActivity")
        } catch (_: ClassNotFoundException) {
            return false
        }

        val conversationId = ConversationShortcutPublisher.shortcutId(roomId)
        val shortcutIntent = Intent(context, bubbleActivityClass)
            .setAction(Intent.ACTION_VIEW)
            .putExtra(ConversationShortcutPublisher.EXTRA_ROOM_ID, roomId)
        val conversationShortcutReady = ConversationShortcutPublisher.publishOrUpdate(
            context = context,
            id = conversationId,
            label = roomName,
            personName = roomName,
            personKey = conversationId,
            icon = roomAvatar.icon,
            intent = shortcutIntent,
        )
        if (!conversationShortcutReady) return false

        val notificationId = roomId.hashCode()
        val bubblePendingIntent = PendingIntent.getActivity(
            context,
            REQUEST_BUBBLE + notificationId,
            Intent(context, bubbleActivityClass)
                .putExtra(ConversationShortcutPublisher.EXTRA_ROOM_ID, roomId),
            PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val bubbleMetadata = NotificationCompat.BubbleMetadata.Builder(
            bubblePendingIntent, roomAvatar.icon
        )
            .setDesiredHeight((Resources.getSystem().displayMetrics.density * 480).toInt())
            .setSuppressNotification(false)
            .build()

        val sender = Person.Builder()
            .setName(roomName)
            .setKey(conversationId)
            .setIcon(roomAvatar.icon)
            .build()
        val style = NotificationCompat.MessagingStyle(sender)
            .setConversationTitle(roomName)
            .setGroupConversation(true)

        val discardIntent = PendingIntent.getBroadcast(
            context,
            REQUEST_DISMISS + notificationId,
            Intent(context, NotificationActionReceiver::class.java)
                .setAction(NotificationActionReceiver.ACTION_DISMISSED)
                .putExtra(NotificationActionReceiver.EXTRA_ROOM_ID, roomId),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val builder = NotificationCompat.Builder(context, AppNotificationChannels.CHANNEL_MESSAGES_SILENT)
            .setSmallIcon(R.drawable.ic_notif_status_bar)
            .setStyle(style)
            .setLargeIcon(roomAvatar.bitmap)
            .setCategory(Notification.CATEGORY_MESSAGE)
            .setAutoCancel(true)
            .setDeleteIntent(discardIntent)
            .setOnlyAlertOnce(true)
            .setShortcutId(conversationId)
            .setBubbleMetadata(bubbleMetadata)
            .addExtras(
                Bundle().apply {
                    putString(NotificationReconcileWorker.EXTRA_MATRIX_ROOM_ID, roomId)
                }
            )

        val nm = NotificationManagerCompat.from(context)
        if (!nm.areNotificationsEnabled()) return false
        nm.notify(notificationId, builder.build())
        updateSummaryNotification(context)
        return true
    }

    private fun isSuppressedBubble(notification: Notification): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return false
        return notification.bubbleMetadata?.isNotificationSuppressed == true
    }

    fun updateSummaryNotification(context: Context) {
        WidgetRefresh.request(context)
        val nm = NotificationManagerCompat.from(context)
        val group = groupKey(context)
        val grouped = nm.activeNotifications.filter { it.notification.group == group }
        val hasSummary = grouped.any {
            it.id == SUMMARY_NOTIFICATION_ID && it.tag == null &&
                (it.notification.flags and Notification.FLAG_GROUP_SUMMARY) != 0
        }
        val children = grouped.filter {
            (it.notification.flags and Notification.FLAG_GROUP_SUMMARY) == 0 &&
                !isSuppressedBubble(it.notification)
        }
        if (children.isEmpty()) {
            if (hasSummary) nm.cancel(SUMMARY_NOTIFICATION_ID)
            return
        }

        val summaryCount = children.asSequence()
            .filterNot { isSuppressedBubble(it.notification) }
            .map {
                val extras = it.notification.extras
                val roomId = extras.getString(NotificationReconcileWorker.EXTRA_MATRIX_ROOM_ID)
                    ?: it.id.toString()
                val threadId = extras.getString(NotificationReconcileWorker.EXTRA_MATRIX_THREAD_ID)
                    ?.takeIf { id -> id.isNotBlank() }
                roomId to threadId
            }
            .distinct()
            .count()

        if (summaryCount == 0 || (summaryCount == 1 && !hasSummary)) return

        val summaryText = context.resources.getQuantityString(
            R.plurals.notif_conversations, summaryCount, summaryCount
        )
        val summaryIntent = (context.packageManager.getLaunchIntentForPackage(context.packageName)
            ?: Intent(Intent.ACTION_MAIN).apply {
                addCategory(Intent.CATEGORY_LAUNCHER)
                setPackage(context.packageName)
            }).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val summaryPendingIntent = PendingIntent.getActivity(
            context, SUMMARY_NOTIFICATION_ID, summaryIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val summary = NotificationCompat.Builder(context, AppNotificationChannels.CHANNEL_MESSAGES_SILENT)
            .setSmallIcon(R.drawable.ic_notif_status_bar)
            .setContentTitle(summaryText)
            .setContentText(summaryText)
            .setContentIntent(summaryPendingIntent)
            .setGroup(group)
            .setGroupSummary(true)
            .setAutoCancel(true)
            .setSilent(true)
            .build()

        nm.notify(SUMMARY_NOTIFICATION_ID, summary)
    }

    fun showQuickReplyNotification(
        context: Context,
        roomId: String,
        roomName: String,
        eventId: String,
        notificationId: Int,
        contactName: String,
        contactUserId: String? = null,
        contactAvatar: AvatarResult,
        originalMessage: String,
        replyText: String,
        myUserId: String,
        myUserName: String,
        myAvatar: AvatarResult,
        bubbleActivityClass: Class<*>?,
        fullOpenIntent: PendingIntent,
        isDm: Boolean,
        threadId: String? = null,
        roomAvatar: AvatarResult? = null,
    ) {
        val isThread = !threadId.isNullOrBlank()
        val channelId = AppNotificationChannels.CHANNEL_MESSAGES_SILENT
        val shownRoomName = truncateNotificationName(roomName)
        val shownContactName = truncateNotificationName(contactName)
        val shownMyName = truncateNotificationName(myUserName)
        val bubbleIcon = if (isDm) myAvatar.icon else contactAvatar.icon
        val conversationId = ConversationShortcutPublisher.shortcutId(roomId, threadId)
        val shortcutIntent = when {
            !threadId.isNullOrBlank() -> threadShortcutIntent(context, roomId, threadId)
            bubbleActivityClass != null -> Intent(context, bubbleActivityClass)
                .setAction(Intent.ACTION_VIEW)
                .putExtra(ConversationShortcutPublisher.EXTRA_ROOM_ID, roomId)
            else -> null
        }
        val conversationShortcutReady = shortcutIntent != null &&
            ConversationShortcutPublisher.publishOrUpdate(
                context = context,
                id = conversationId,
                label = if (isThread) {
                    context.getString(R.string.notif_thread_title, shownRoomName)
                } else {
                    shownRoomName
                },
                personName = if (isThread) shownRoomName else shownContactName,
                personKey = conversationId,
                icon = roomAvatar?.icon ?: bubbleIcon,
                intent = shortcutIntent,
            )

        val me = Person.Builder()
            .setName(shownMyName)
            .setKey(myUserId)
            .setIcon(myAvatar.icon)
            .build()

        val contact = Person.Builder()
            .setName(shownContactName)
            .setKey(contactUserId ?: contactName)
            .setIcon(contactAvatar.icon)
            .build()

        val nm = NotificationManagerCompat.from(context)
        val existing = nm.activeNotifications.find { it.id == notificationId }?.notification
        val existingStyle = existing
            ?.let { runCatching { NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(it) }.getOrNull() }

        val style = (existingStyle ?: NotificationCompat.MessagingStyle(me)
            .setConversationTitle(
                when {
                    isThread -> context.getString(R.string.notif_thread_title, shownRoomName)
                    isDm -> null
                    else -> shownRoomName
                }
            )
            .setGroupConversation(!isDm || isThread))

        if (originalMessage.isNotEmpty() && existingStyle == null) {
            style.addMessage(originalMessage, System.currentTimeMillis() - 2000, contact)
        }

        style.addMessage(replyText, System.currentTimeMillis(), me)

        val remoteInput = RemoteInput.Builder(KEY_TEXT_REPLY)
            .setLabel("Reply")
            .build()
        val replyIntent = PendingIntent.getBroadcast(
            context,
            REQUEST_REPLY + notificationId,
            Intent(context, NotificationActionReceiver::class.java)
                .setAction(NotificationActionReceiver.ACTION_REPLY)
                .putExtra(NotificationActionReceiver.EXTRA_ROOM_ID, roomId)
                .putExtra(NotificationActionReceiver.EXTRA_EVENT_ID, eventId)
                .putExtra(NotificationActionReceiver.EXTRA_NOTIF_ID, notificationId)
                .putExtra(NotificationActionReceiver.EXTRA_ROOM_NAME, shownRoomName)
                .putExtra(NotificationActionReceiver.EXTRA_SENDER_NAME, shownContactName)
                .putExtra(NotificationActionReceiver.EXTRA_MESSAGE_BODY, replyText)
                .putExtra(NotificationActionReceiver.EXTRA_LAST_MESSAGE_FROM_ME, true)
                .apply { if (!threadId.isNullOrBlank()) putExtra(NotificationActionReceiver.EXTRA_THREAD_ID, threadId) },
            PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val replyAction = NotificationCompat.Action.Builder(
            R.drawable.ic_notif_status_bar, "Reply", replyIntent
        ).addRemoteInput(remoteInput).build()

        val markReadIntent = PendingIntent.getBroadcast(
            context,
            REQUEST_READ + notificationId,
            Intent(context, NotificationActionReceiver::class.java)
                .setAction(NotificationActionReceiver.ACTION_MARK_READ)
                .putExtra(NotificationActionReceiver.EXTRA_ROOM_ID, roomId)
                .putExtra(NotificationActionReceiver.EXTRA_EVENT_ID, eventId)
                .putExtra(NotificationActionReceiver.EXTRA_NOTIF_ID, notificationId)
                .apply { if (!threadId.isNullOrBlank()) putExtra(NotificationActionReceiver.EXTRA_THREAD_ID, threadId) },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val markReadAction = NotificationCompat.Action.Builder(
            R.drawable.ic_notif_status_bar, context.getString(R.string.notif_mark_read), markReadIntent
        ).build()

        val dismissIntent = PendingIntent.getBroadcast(
            context,
            REQUEST_DISMISS + notificationId,
            Intent(context, NotificationActionReceiver::class.java)
                .setAction(NotificationActionReceiver.ACTION_DISMISSED)
                .putExtra(NotificationActionReceiver.EXTRA_ROOM_ID, roomId)
                .apply { if (!threadId.isNullOrBlank()) putExtra(NotificationActionReceiver.EXTRA_THREAD_ID, threadId) },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val builder = NotificationCompat.Builder(context, channelId)
            .setSmallIcon(R.drawable.ic_notif_status_bar)
            .setStyle(style)
            .setContentIntent(fullOpenIntent)
            .addAction(replyAction)
            .addAction(markReadAction)
            .setAutoCancel(true)
            .setDeleteIntent(dismissIntent)
            .setOnlyAlertOnce(false)
            .setCategory(Notification.CATEGORY_MESSAGE)
            .setGroupSummary(false)
            .apply { if (conversationShortcutReady) setShortcutId(conversationId) }

        if (isDm) {
            builder.setLargeIcon(myAvatar.bitmap)
        } else {
            builder.setLargeIcon(contactAvatar.bitmap)
        }

        if (bubbleActivityClass != null && !isThread && BubbleEligibilityEvaluator.canBubble(context, roomId)) {
            val bubblePendingIntent = PendingIntent.getActivity(
                context,
                REQUEST_BUBBLE + notificationId,
                Intent(context, bubbleActivityClass)
                    .putExtra(ConversationShortcutPublisher.EXTRA_ROOM_ID, roomId),
                PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            val bubbleMetadata = NotificationCompat.BubbleMetadata.Builder(
                bubblePendingIntent, bubbleIcon
            )
                .setDesiredHeight((Resources.getSystem().displayMetrics.density * 480).toInt())
                .setSuppressNotification(existing?.let(::isSuppressedBubble) ?: false)
                .build()
            builder.setBubbleMetadata(bubbleMetadata)
        } else {
            builder.setGroup(groupKey(context))
        }

        builder.addExtras(
            Bundle().apply {
                putString(NotificationReconcileWorker.EXTRA_MATRIX_ROOM_ID, roomId)
                putString(NotificationReconcileWorker.EXTRA_MATRIX_EVENT_ID, eventId)
                putBoolean(NotificationActionReceiver.EXTRA_IS_DM, isDm)
                threadId?.let {
                    putString(NotificationReconcileWorker.EXTRA_MATRIX_THREAD_ID, it)
                }
            }
        )

        if (nm.areNotificationsEnabled()) {
            nm.notify(notificationId, builder.build())
        }

        updateSummaryNotification(context)
    }
}

private fun threadShortcutIntent(context: Context, roomId: String, threadId: String): Intent {
    val uri = Uri.Builder()
        .scheme("mages")
        .authority("room")
        .appendQueryParameter("id", roomId)
        .appendQueryParameter("thread", threadId)
        .build()
    return Intent(Intent.ACTION_VIEW, uri).apply {
        setPackage(context.packageName)
        // LAUNCH_ADJACENT lets the notification open into the free pane of an existing
            // split screen instead of taking over full screen.
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or
                Intent.FLAG_ACTIVITY_LAUNCH_ADJACENT
    }
}
