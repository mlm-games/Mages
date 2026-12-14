package org.mlm.mages.platform

import android.app.Activity
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.os.Build
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.core.app.NotificationCompat
import androidx.core.content.getSystemService
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.compose.LocalLifecycleOwner
import java.util.concurrent.atomic.AtomicBoolean
import io.github.mlmgames.settings.core.SettingsRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import org.koin.core.context.GlobalContext
import org.mlm.mages.MatrixService
import org.mlm.mages.matrix.MatrixPort
import org.mlm.mages.matrix.RoomListEntry
import org.mlm.mages.push.AndroidNotificationHelper
import org.mlm.mages.push.PREF_INSTANCE
import org.mlm.mages.push.PusherReconciler
import org.mlm.mages.settings.AppSettings
import org.mlm.mages.settings.autoDownloadRules
import org.mlm.mages.shared.R

private val uiInForeground = AtomicBoolean(false)

fun setUiInForeground(value: Boolean) { uiInForeground.set(value) }

fun isUiInForeground(): Boolean = uiInForeground.get()

private fun parseNotifiedRooms(json: String): Set<String> {
    if (json.isBlank()) return emptySet()
    return runCatching { Json.decodeFromString<Set<String>>(json) }.getOrElse { emptySet() }
}

actual object Notifier {
    private const val CHANNEL_ID = "messages"
    private val visibleRooms = RoomVisibilityTracker()
    private val visibleThreads = ThreadVisibilityTracker()

    private fun appContextOrNull(): Context? =
        runCatching { GlobalContext.get().get<Context>() }.getOrNull()

    actual fun notifyRoom(title: String, body: String, icon: String?) {
        val ctx = appContextOrNull() ?: return
        val mgr = ctx.getSystemService<NotificationManager>() ?: return

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            if (mgr.getNotificationChannel(CHANNEL_ID) == null) {
                mgr.createNotificationChannel(
                    NotificationChannel(CHANNEL_ID, "Messages", NotificationManager.IMPORTANCE_HIGH)
                )
            }
        }

        val activeCount = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            mgr.activeNotifications.count { it.notification.channelId == CHANNEL_ID }
        } else 0

        val n = NotificationCompat.Builder(ctx, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_monochrome)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setNumber(activeCount + 1)
            .setAutoCancel(true)
            .build()

        mgr.notify((System.currentTimeMillis() % Int.MAX_VALUE).toInt(), n)
    }

    actual fun onRoomOpened(roomId: String, clearNotifications: Boolean) {
        val ctx = appContextOrNull() ?: return
        if (clearNotifications) {
            AndroidNotificationHelper.cancelRoomNotification(
                ctx,
                roomId,
                force = false,
                includeThreads = false,
            )
        }
        CoroutineScope(Dispatchers.IO).launch {
            val settingsRepo = SettingsProvider.get(ctx)
            val settings = settingsRepo.flow.first()
            val notifiedRooms = parseNotifiedRooms(settings.notifiedRoomsJson)
            if (notifiedRooms.contains(roomId)) {
                val updated = notifiedRooms - roomId
                settingsRepo.update { it.copy(notifiedRoomsJson = Json.encodeToString(updated)) }
            }
        }
    }

    actual fun setRoomVisible(roomId: String, visible: Boolean) =
        visibleRooms.set(roomId, visible)

    actual fun setThreadVisible(roomId: String, threadId: String, visible: Boolean) =
        visibleThreads.set(roomId, threadId, visible)

    actual fun setWindowFocused(focused: Boolean) = Unit

    internal fun isRoomVisible(roomId: String): Boolean = visibleRooms.isVisible(roomId)

    internal fun isThreadVisible(roomId: String, threadId: String): Boolean =
        visibleThreads.isVisible(roomId, threadId)

    actual fun shouldNotify(roomId: String, threadId: String?, senderIsMe: Boolean): Boolean {
        if (senderIsMe) return false
        if (isRoomVisible(roomId)) return false
        if (threadId != null && isThreadVisible(roomId, threadId)) return false
        return true
    }

    actual fun clearThreadNotification(roomId: String, threadId: String) {
        val ctx = appContextOrNull() ?: return
        AndroidNotificationHelper.cancelThreadNotification(ctx, roomId, threadId)
    }
}

@Composable
actual fun BindLifecycle(service: MatrixService, resetSyncState: Boolean) {
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()

    DisposableEffect(lifecycleOwner, service) {
        val obs = object : DefaultLifecycleObserver {

            override fun onStart(owner: LifecycleOwner) {
                setUiInForeground(true)
                scope.launch {
                    SessionBootstrapper.ensureSessionReady(service)

                    if (service.isLoggedIn() && service.portOrNull != null) {
                        runCatching { service.portOrNull?.enterForeground() }
                        if (resetSyncState) {
                            runCatching { service.resetSyncState() }
                            runCatching { service.startSupervisedSync() }
                        }

                        val ctx = runCatching { GlobalContext.get().get<Context>() }.getOrNull()
                        if (ctx != null) {
                            runCatching { PusherReconciler.ensureServerPusherRegistered(ctx, PREF_INSTANCE) }
                            runCatching {
                                org.mlm.mages.push.enqueueNotificationReconciliation(ctx)
                            }
                        }
                    }
                }
            }

            override fun onStop(owner: LifecycleOwner) {
                setUiInForeground(false)
                scope.launch {
                    val port = service.portOrNull ?: return@launch
                    runCatching { port.enterBackground() }
                }
            }
        }

        lifecycleOwner.lifecycle.addObserver(obs)
        onDispose { lifecycleOwner.lifecycle.removeObserver(obs) }
    }
}

@Composable
actual fun rememberQuitApp(): () -> Unit {
    val context = LocalContext.current
    return { (context as? Activity)?.finishAffinity() }
}

@Composable
actual fun BindNotifications(
    service: MatrixService,
    settingsRepository: SettingsRepository<AppSettings>
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val activeAccount by service.activeAccount.collectAsState()
    var previousAccountId by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(activeAccount?.id) {
        val currentId = activeAccount?.id
        val previousId = previousAccountId
        previousAccountId = currentId
        if (previousId != null && previousId != currentId) {
            AndroidNotificationHelper.cancelAllMessageNotifications(context)
        }
    }

    DisposableEffect(service) {
        val previousUnreadState = mutableMapOf<String, Boolean>()
        var observerToken: ULong? = null

        scope.launch {
            runCatching { service.initFromDisk() }
            val port = service.portOrNull ?: return@launch
            if (!service.isLoggedIn()) return@launch

            observerToken = port.observeRoomList(object : MatrixPort.RoomListObserver {
                override fun onReset(items: List<RoomListEntry>) {
                    val current = items.associate {
                        it.roomId to (it.notifications != 0UL || it.mentions != 0UL)
                    }
                    for ((roomId, hasUnread) in current) {
                        if (previousUnreadState[roomId] == true && !hasUnread &&
                            !Notifier.isRoomVisible(roomId)
                        ) {
                            org.mlm.mages.push.enqueueNotificationReconciliation(context)
                        }
                    }
                    previousUnreadState.clear()
                    previousUnreadState.putAll(current)
                }

                override fun onUpdate(item: RoomListEntry) {
                    val hasUnread = item.notifications != 0UL || item.mentions != 0UL
                    val prevHadUnread = previousUnreadState.put(item.roomId, hasUnread)

                    // Only cancel on a real non-zero -> zero transition, and never for the
                    // room on screen: that one was settled when it opened.
                    if (prevHadUnread == true && !hasUnread && !Notifier.isRoomVisible(item.roomId)) {
                        AndroidNotificationHelper.cancelRoomNotification(context, item.roomId)
                    }
                }
            })
        }

        onDispose {
            observerToken?.let { token ->
                runCatching { service.portOrNull?.unobserveRoomList(token) }
            }
        }
    }
}

@Composable
actual fun BindAutoDownload(
    service: MatrixService,
    settingsRepository: SettingsRepository<AppSettings>,
) {
    val context = LocalContext.current
    val settings by settingsRepository.flow.collectAsState(initial = AppSettings())
    val account by service.activeAccount.collectAsState()
    val ready by service.isReady.collectAsState()

    LaunchedEffect(
        settings.autoDownloadPhotos,
        settings.autoDownloadAudio,
        settings.autoDownloadVideo,
        settings.autoDownloadDocuments,
        account?.id,
        ready,
    ) {
        if (!ready) return@LaunchedEffect
        val port = service.portOrNull ?: return@LaunchedEffect
        port.setAutoDownloadRules(settings.autoDownloadRules())
        val (metered, roaming) = currentNetworkMetering(context)
        port.setAutoDownloadNetwork(metered, roaming)
    }
}
