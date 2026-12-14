package org.mlm.mages.push

import android.app.NotificationManager
import android.app.PendingIntent
import android.app.RemoteInput
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.workDataOf
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject
import io.github.mlmgames.settings.core.SettingsRepository
import org.mlm.mages.MatrixService
import org.mlm.mages.settings.AppSettings
import org.mlm.mages.settings.readReceiptsForRoom
import org.mlm.mages.shared.R
import java.util.concurrent.TimeUnit

class NotificationActionReceiver : BroadcastReceiver(), KoinComponent {

    private val service: MatrixService by inject()
    private val settingsRepo: SettingsRepository<AppSettings> by inject()

    override fun onReceive(context: Context, intent: Intent) {
        AppNotificationChannels.ensureCreated(context)

        val pending = goAsync()

        CoroutineScope(Dispatchers.IO).launch {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            var raisedForeground = false

            val roomId = intent.getStringExtra(EXTRA_ROOM_ID)
            val eventId = intent.getStringExtra(EXTRA_EVENT_ID)
            val threadId = intent.getStringExtra(EXTRA_THREAD_ID)?.takeIf { it.isNotBlank() }
            val notifId = intent.getIntExtra(EXTRA_NOTIF_ID, 0)

            try {
                when (intent.action) {
                    ACTION_DISMISSED -> {
                        if (roomId != null) {
                            if (threadId != null) {
                                AndroidNotificationHelper.cancelThreadNotification(context, roomId, threadId)
                            } else {
                                BubbleActivityTracker.clear(roomId)
                                Notifier.updateSummaryNotification(context)
                            }
                        }
                    }

                    ACTION_DECLINE_CALL -> {
                        if (roomId != null && eventId != null) {
                            runCatching { service.initFromDisk() }
                            val port = service.portOrNull
                            if (port != null && service.isLoggedIn()) {
                                runCatching { port.declineCall(roomId, eventId) }
                            }
                            AndroidNotificationHelper.dismissCallUi(
                                context, roomId, eventId, silent = true
                            )
                        }
                    }

                    ACTION_DISMISS_CALL -> {
                        if (roomId != null) {
                            if (eventId != null) {
                                runCatching { service.initFromDisk() }
                                val port = service.portOrNull
                                if (port != null && service.isLoggedIn()) {
                                    runCatching { port.declineCall(roomId, eventId) }
                                }
                            }
                            AndroidNotificationHelper.dismissCallUi(
                                context, roomId, silent = true
                            )
                            val callerName = intent.getStringExtra(EXTRA_CALLER_NAME) ?: return@launch
                            val roomName = intent.getStringExtra(EXTRA_ROOM_NAME) ?: ""
                            val isVoiceOnly = intent.getBooleanExtra(EXTRA_IS_VOICE_ONLY, false)
                            AndroidNotificationHelper.showMissedCallNotification(
                                context, roomId, callerName, roomName, isVoiceOnly
                            )
                        }
                    }

                    ACTION_ACCEPT_INVITE -> {
                        if (roomId != null) {
                            runCatching { service.initFromDisk() }
                            val port = service.portOrNull
                            if (port != null && service.isLoggedIn()) {
                                runCatching { port.acceptInvite(roomId) }
                                runCatching { port.enterForeground() }
                                raisedForeground = true
                            }
                            if (notifId != 0) {
                                nm.cancel(notifId)
                            }
                        }
                    }

                    ACTION_DECLINE_INVITE -> {
                        if (roomId != null) {
                            if (notifId != 0) {
                                nm.cancel(notifId)
                            }
                            val request = OneTimeWorkRequestBuilder<DeclineInviteWorker>()
                                .setConstraints(
                                    Constraints.Builder()
                                        .setRequiredNetworkType(NetworkType.CONNECTED)
                                        .build()
                                )
                                .setBackoffCriteria(
                                    BackoffPolicy.EXPONENTIAL,
                                    10,
                                    TimeUnit.SECONDS
                                )
                                .setInputData(workDataOf(DeclineInviteWorker.KEY_ROOM_ID to roomId))
                                .addTag(DeclineInviteWorker.uniqueName(roomId))
                                .build()
                            WorkManager.getInstance(context).enqueueUniqueWork(
                                DeclineInviteWorker.uniqueName(roomId),
                                ExistingWorkPolicy.REPLACE,
                                request
                            )
                        }
                    }

                    ACTION_MARK_READ -> {
                        if (roomId == null || eventId == null) return@launch

                        runCatching { service.initFromDisk() }
                        val port = service.portOrNull

                        if (port != null && service.isLoggedIn()) {
                            val sendReceipt = settingsRepo.flow.first().readReceiptsForRoom(roomId)
                            if (threadId != null) {
                                port.markThreadReadAt(
                                    roomId,
                                    threadId,
                                    eventId,
                                    sendReceipt
                                )
                            } else {
                                port.markFullyReadAt(
                                    roomId,
                                    eventId,
                                    sendReceipt
                                )
                            }
                        }
                        if (threadId != null) {
                            AndroidNotificationHelper.cancelThreadNotification(context, roomId, threadId)
                        } else if (notifId != 0) {
                            AndroidNotificationHelper.cancelRoomNotification(context, roomId, force = false)
                        }
                    }

                    ACTION_REPLY -> {
                        if (roomId == null || eventId == null) return@launch

                        runCatching { service.initFromDisk() }
                        val port = service.portOrNull
                        if (port == null || !service.isLoggedIn()) return@launch

                        val text = RemoteInput.getResultsFromIntent(intent)
                            ?.getCharSequence(KEY_TEXT_REPLY)
                            ?.toString()
                            ?.trim()
                            .orEmpty()

                        if (text.isBlank()) return@launch

                        runCatching { port.enterForeground() }
                        raisedForeground = true

                        val ok = if (threadId != null) {
                            port.sendThreadText(roomId, threadId, text).isSuccess
                        } else {
                            port.reply(roomId, eventId, text)
                                .recoverCatching { port.send(roomId, text).getOrThrow() }
                                .isSuccess
                        }

                        if (!ok) return@launch

                        val sendReceipt = settingsRepo.flow.first().readReceiptsForRoom(roomId)
                        if (threadId != null) {
                            port.markThreadReadAt(
                                roomId,
                                threadId,
                                eventId,
                                sendReceipt
                            )
                        } else {
                            port.markFullyReadAt(
                                roomId,
                                eventId,
                                sendReceipt
                            )
                        }

                        val roomName = intent.getStringExtra(EXTRA_ROOM_NAME) ?: ""
                        val contactName = intent.getStringExtra(EXTRA_SENDER_NAME) ?: ""
                        val contactUserId = intent.getStringExtra(EXTRA_SENDER_USER_ID)
                        val lastMessageFromMe = intent.getBooleanExtra(EXTRA_LAST_MESSAGE_FROM_ME, false)

                        val myUserId = port.whoami() ?: ""
                        val myProfile = runCatching { port.getUserProfile(myUserId) }.getOrNull()
                        val myUserName = myProfile?.displayName
                            ?: myUserId.substringAfter(":").substringBefore(":")
                            .ifEmpty { myUserId }

                        val myAvatar = NotificationAvatarHelper.resolve(
                            context = context,
                            service = service,
                            avatarUrl = runCatching { port.getUserProfile(myUserId)?.avatarUrl }.getOrNull(),
                            displayName = myUserName,
                            userId = myUserId,
                            fallbackRes = R.drawable.ic_notif_status_bar,
                        )

                        val contactAvatar = NotificationAvatarHelper.resolve(
                            context = context,
                            service = service,
                            avatarUrl = null,
                            displayName = contactName.ifEmpty { "Unknown" },
                            userId = "",
                            fallbackRes = R.drawable.ic_notif_status_bar,
                        )

                        val roomAvatar = NotificationAvatarHelper.resolve(
                            context = context,
                            service = service,
                            avatarUrl = runCatching { port.roomProfile(roomId)?.avatarUrl }.getOrNull(),
                            displayName = roomName,
                            userId = roomId,
                            fallbackRes = R.drawable.ic_notif_status_bar,
                        )

                        val bubbleActivityClass = try {
                            Class.forName("org.mlm.mages.activities.BubbleConversationActivity")
                        } catch (_: ClassNotFoundException) {
                            Class.forName("org.mlm.mages.MainActivity")
                        }

                        val fullOpenIntent = PendingIntent.getActivity(
                            context,
                            notifId,
                            Intent(Intent.ACTION_VIEW,
                                Uri.Builder().scheme("mages").authority("room")
                                    .appendQueryParameter("id", roomId)
                                    .appendQueryParameter("event", eventId)
                                    .apply {
                                        threadId?.let { appendQueryParameter("thread", it) }
                                    }
                                    .build()
                            ).setPackage(context.packageName)
                                .setFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
                            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                        )

                        val isDm = intent.getBooleanExtra(EXTRA_IS_DM, false)

                        val existingNotification = if (notifId != 0) {
                            nm.activeNotifications?.find { it.id == notifId }?.notification
                        } else null

                        val originalMessage = if (lastMessageFromMe) "" else intent.getStringExtra(EXTRA_MESSAGE_BODY) ?: ""

                        Notifier.showQuickReplyNotification(
                            context = context,
                            roomId = roomId,
                            roomName = roomName,
                            eventId = eventId,
                            notificationId = notifId,
                            contactName = contactName,
                            contactUserId = contactUserId,
                            contactAvatar = contactAvatar,
                            originalMessage = originalMessage,
                            replyText = text,
                            myUserId = myUserId,
                            myUserName = myUserName,
                            myAvatar = myAvatar,
                            bubbleActivityClass = bubbleActivityClass,
                            fullOpenIntent = fullOpenIntent,
                            isDm = isDm,
                            threadId = threadId,
                            roomAvatar = roomAvatar,
                        )
                    }
                }
            } finally {
                if (raisedForeground) {
                    runCatching { service.portOrNull?.enterBackground() }
                }
                pending.finish()
            }
        }
    }

    companion object {
        const val ACTION_MARK_READ = "org.mlm.mages.ACTION_MARK_READ"
        const val ACTION_DISMISSED = "org.mlm.mages.ACTION_DISMISSED"
        const val ACTION_REPLY = "org.mlm.mages.ACTION_REPLY"
        const val ACTION_DECLINE_CALL = "org.mlm.mages.ACTION_DECLINE_CALL"
        const val ACTION_DISMISS_CALL = "org.mlm.mages.ACTION_DISMISS_CALL"
        const val ACTION_ACCEPT_INVITE = "org.mlm.mages.ACTION_ACCEPT_INVITE"
        const val ACTION_DECLINE_INVITE = "org.mlm.mages.ACTION_DECLINE_INVITE"

        const val EXTRA_ROOM_ID = "roomId"
        const val EXTRA_EVENT_ID = "eventId"
        const val EXTRA_THREAD_ID = "threadId"
        const val EXTRA_IS_DM = "isDm"
        const val EXTRA_NOTIF_ID = "notifId"
        const val EXTRA_ROOM_NAME = "roomName"
        const val EXTRA_CALLER_NAME = "callerName"
        const val EXTRA_IS_VOICE_ONLY = "isVoiceOnly"
        const val EXTRA_SENDER_NAME = "senderName"
        const val EXTRA_SENDER_USER_ID = "senderUserId"
        const val EXTRA_MESSAGE_BODY = "messageBody"
        const val EXTRA_LAST_MESSAGE_FROM_ME = "lastMessageFromMe"

        const val KEY_TEXT_REPLY = "key_text_reply"
    }
}