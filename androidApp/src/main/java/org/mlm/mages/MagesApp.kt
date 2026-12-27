package org.mlm.mages

import android.app.Activity
import android.app.Application
import android.app.Application.ActivityLifecycleCallbacks
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import co.touchlab.kermit.Logger
import io.github.mlmgames.settings.core.actions.ActionRegistry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import org.koin.android.ext.koin.androidContext
import org.koin.core.context.startKoin
import org.mlm.mages.activities.DistributorPickerActivity
import org.mlm.mages.activities.CallActivity
import org.koin.core.context.GlobalContext
import org.koin.core.qualifier.named
import org.koin.java.KoinJavaComponent
import org.mlm.mages.calls.CallEntryPoint
import org.mlm.mages.calls.CallManager
import org.mlm.mages.calls.IncomingCallTracker
import org.mlm.mages.calls.declineIncomingCall
import org.mlm.mages.di.appModules
import org.mlm.mages.platform.CurrentActivityHolder
import org.mlm.mages.platform.applyAppIcon
import org.mlm.mages.platform.MagesPaths
import org.mlm.mages.platform.observeNetworkMetering
import org.mlm.mages.platform.SettingsProvider
import org.mlm.mages.platform.LiveLocationSharingCoordinator
import org.mlm.mages.push.AppNotificationChannels
import org.mlm.mages.push.AndroidNotificationHelper
import org.mlm.mages.push.CallForegroundService
import org.mlm.mages.push.CallTelecomBridge
import org.mlm.mages.telecom.MagesTelecomCalls
import org.mlm.mages.push.LiveLocationSharingForegroundService
import org.mlm.mages.push.PREF_INSTANCE
import org.mlm.mages.push.PushManager.getEndpoint
import org.mlm.mages.push.PusherReconciler
import org.mlm.mages.settings.AppSettings
import org.mlm.mages.settings.CopyUnifiedPushEndpointAction
import org.mlm.mages.settings.OpenBubbleSettingsAction
import org.mlm.mages.settings.OpenSystemNotificationSettingsAction
import org.mlm.mages.settings.ReRegisterUnifiedPushAction
import org.mlm.mages.settings.SelectUnifiedPushDistributorAction
import org.unifiedpush.android.connector.UnifiedPush
import androidx.core.net.toUri

class MagesApp : Application() {

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private var telecomChain: Job = Job().apply { complete() }

    private fun chainTelecom(block: suspend () -> Unit) {
        val prev = telecomChain
        telecomChain = appScope.launch {
            runCatching { prev.join() }
            runCatching { block() }
        }
    }

    override fun onCreate() {
        super.onCreate()

        val settingsRepo = SettingsProvider.get(this)

        appScope.launch {
            settingsRepo.flow.collect { settings ->
                applyAppIcon(this@MagesApp, settings.appIcon)
            }
        }

        AppNotificationChannels.ensureCreated(this)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            ActionRegistry.register(OpenSystemNotificationSettingsAction::class) {
                val intent = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
                    putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                startActivity(intent)
            }
        }

        ActionRegistry.register(SelectUnifiedPushDistributorAction::class) {
            val intent = Intent(this, DistributorPickerActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            startActivity(intent)
        }

        ActionRegistry.register(ReRegisterUnifiedPushAction::class) {
            UnifiedPush.register(this, PREF_INSTANCE)
            PusherReconciler.ensureServerPusherRegistered(this, PREF_INSTANCE)
        }

        ActionRegistry.register(CopyUnifiedPushEndpointAction::class) {
            val ep = getEndpoint(this, PREF_INSTANCE) ?: "<none>"
            val cm = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText(getString(R.string.unifiedpush_endpoint_label), ep))
        }

        ActionRegistry.register(OpenBubbleSettingsAction::class) {
            val intent = when {
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> {
                    Intent(Settings.ACTION_APP_NOTIFICATION_BUBBLE_SETTINGS).apply {
                        putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                }
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.O -> {
                    Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
                        putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                }
                else -> { // didn't exist
                    Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                        data = "package:$packageName".toUri()
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                }
            }
            startActivity(intent)
        }


        startKoin {
            androidContext(this@MagesApp)
            modules(appModules(settingsRepo))
        }

        MagesPaths.init()

        MagesTelecomCalls.register(this)

        CallTelecomBridge.onIncomingGone = { roomId ->
            chainTelecom { MagesTelecomCalls.removeCallSync("in:$roomId") }
        }

        CallTelecomBridge.onIncomingRinging = { roomId, eventId, roomName, isVideo ->
            chainTelecom {
                MagesTelecomCalls.addIncomingCall(
                    appContext = this@MagesApp,
                    roomId = roomId,
                    roomName = roomName,
                    isVideo = isVideo,
                    onAnswered = { answerFromSystem(roomId, roomName, isVideo) },
                    onDeclined = {
                        appScope.launch {
                            val koin = GlobalContext.getOrNull()
                            val tracker = koin?.get<IncomingCallTracker>()
                            val port = koin?.get<MatrixService>()?.portOrNull
                            if (tracker != null) {
                                declineIncomingCall(
                                    port = port,
                                    tracker = tracker,
                                    roomId = roomId,
                                    eventId = eventId,
                                )
                            }
                        }
                    },
                )
            }
        }

        val koin = GlobalContext.getOrNull()
        if (koin != null) {
            observeNetworkMetering(this, appScope, koin.get<MatrixService>())

            @Suppress("UNCHECKED_CAST")
            val callManager = koin.get<CallManager>()
            var lastTelecomRoomId = ""
            callManager.onCallStateChanged = { state ->
                if (state != null) {
                    val roomId = state.roomId
                    val roomName = state.roomName
                    CallForegroundService.start(this, roomName, roomId)
                    callManager.setExternalHost(true)
                    runCatching {
                        startActivity(
                            Intent(this, CallActivity::class.java).apply {
                                flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                                    Intent.FLAG_ACTIVITY_SINGLE_TOP
                            }
                        )
                    }.onFailure {
                        callManager.setExternalHost(false)
                    }
                    if (roomId.isNotBlank()) {
                        lastTelecomRoomId = roomId
                        chainTelecom {
                            MagesTelecomCalls.addOngoingCallSync(
                                this, roomId, roomName,
                                isVideo = !state.isAudio,
                                isIncoming = state.incoming,
                                onRemoteDisconnect = {
                                    runCatching { callManager.endCall() }
                                }
                            )
                        }
                    }
                    runCatching {
                        AndroidNotificationHelper.dismissCallUi(this, roomId, silent = true)
                    }
                } else {
                    CallForegroundService.stop(this)
                    if (lastTelecomRoomId.isNotBlank()) {
                        val gone = lastTelecomRoomId
                        lastTelecomRoomId = ""
                        chainTelecom { MagesTelecomCalls.removeCallSync(gone) }
                    }
                }
            }
            appScope.launch {
                koin.get<IncomingCallTracker>().dismissed.collect { gone ->
                    AndroidNotificationHelper.dismissCallUi(
                        this@MagesApp,
                        roomId = gone.roomId,
                        eventId = gone.eventId,
                        silent = true,
                    )
                }
            }
            LiveLocationSharingCoordinator.onChanged = { active, count ->
                if (active) {
                    LiveLocationSharingForegroundService.start(this, count)
                } else {
                    LiveLocationSharingForegroundService.stop(this)
                }
            }
            LiveLocationSharingCoordinator.recover()
        }

        registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {
                CurrentActivityHolder.activity = activity
            }
            override fun onActivityStarted(activity: Activity) {
                CurrentActivityHolder.activity = activity
            }
            override fun onActivityResumed(activity: Activity) {
                CurrentActivityHolder.activity = activity
            }
            override fun onActivityPaused(activity: Activity) {}
            override fun onActivityStopped(activity: Activity) {}
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
            override fun onActivityDestroyed(activity: Activity) {
                if (CurrentActivityHolder.activity === activity) {
                    CurrentActivityHolder.activity = null
                }
            }
        })

        Logger.i("App initialized")

        appScope.launch {
            runCatching { PusherReconciler.ensureServerPusherRegistered(this@MagesApp) }
        }
    }

    private fun answerFromSystem(roomId: String, roomName: String, isVideo: Boolean) {
        val koin = GlobalContext.getOrNull() ?: return
        val service = koin.get<MatrixService>()
        @Suppress("UNCHECKED_CAST")
        val callManager = koin.get<CallManager>()
        appScope.launch {
            val settings = runCatching { SettingsProvider.get(this@MagesApp).flow.first() }
                .getOrDefault(AppSettings())
            val started = CallEntryPoint.start(
                context = this@MagesApp,
                service = service,
                callManager = callManager,
                settings = settings,
                roomId = roomId,
                roomName = roomName.ifBlank { null },
                isVoiceOnly = !isVideo,
                incoming = true,
            )
            if (!started) {
                MagesTelecomCalls.removeCallSync("in:$roomId")
            }
        }
    }
}
