package org.mlm.mages.activities

import android.content.Context
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.LoadingIndicator
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.core.content.ContextCompat
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import io.github.mlmgames.settings.core.SettingsRepository
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.koin.android.ext.android.inject
import org.koin.compose.koinInject
import org.koin.compose.viewmodel.koinViewModel
import org.koin.core.parameter.parametersOf
import org.mlm.mages.MatrixService
import org.mlm.mages.platform.SessionBootstrapper
import org.mlm.mages.push.BubbleActivityTracker
import org.mlm.mages.push.ConversationShortcutPublisher
import org.mlm.mages.push.enqueueNotificationReconciliation
import org.mlm.mages.settings.AppSettings
import org.mlm.mages.settings.ThemeMode
import org.mlm.mages.ui.screens.RoomScreen
import org.mlm.mages.ui.theme.MainTheme
import org.mlm.mages.ui.theme.appFontFamily
import org.mlm.mages.ui.util.crashApp
import org.mlm.mages.ui.viewmodel.RoomViewModel

private const val SESSION_READY_ATTEMPTS = 10
private const val SESSION_READY_RETRY_MS = 500L

class BubbleConversationActivity : ComponentActivity() {
    private val service: MatrixService by inject()
    private var bubbleSlotHeld = false

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(ContextCompat.getContextForLanguage(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val roomId = intent.getStringExtra(ConversationShortcutPublisher.EXTRA_ROOM_ID)
        if (roomId.isNullOrBlank()) {
            finish()
            return
        }

        lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onStart(owner: LifecycleOwner) {
                BubbleActivityTracker.onBubbleOpened(roomId)
                lifecycleScope.launch {
                    SessionBootstrapper.ensureSessionReady(service)
                    service.portOrNull?.resumeActiveUi()
                    if (!bubbleSlotHeld && service.portOrNull != null && service.isLoggedIn()) {
                        runCatching { service.portOrNull?.enterForeground() }
                        bubbleSlotHeld = true
                    }
                    enqueueNotificationReconciliation(this@BubbleConversationActivity)
                }
            }

            override fun onStop(owner: LifecycleOwner) {
                BubbleActivityTracker.onBubbleClosed(roomId)
                enqueueNotificationReconciliation(this@BubbleConversationActivity)
            }

            override fun onResume(owner: LifecycleOwner) {
                lifecycleScope.launch {
                    service.portOrNull?.resumeActiveUi()
                }
            }

            override fun onDestroy(owner: LifecycleOwner) {
                if (bubbleSlotHeld) {
                    runCatching { service.portOrNull?.enterBackground() }
                    bubbleSlotHeld = false
                }
                enqueueNotificationReconciliation(this@BubbleConversationActivity)
            }
        })

        setContent {
            var ready by remember { mutableStateOf(false) }

            LaunchedEffect(roomId) {
                var attempts = 0
                while (true) {
                    SessionBootstrapper.ensureSessionReady(service)
                    if (service.isLoggedIn() && service.portOrNull != null) break
                    if (service.isReady.value || ++attempts >= SESSION_READY_ATTEMPTS) {
                        finish()
                        return@LaunchedEffect
                    }
                    delay(SESSION_READY_RETRY_MS)
                }
                if (!bubbleSlotHeld) {
                    runCatching { service.portOrNull?.enterForeground() }
                    bubbleSlotHeld = true
                }
                runCatching { service.startSupervisedSync() }
                ready = true
            }

            val settingsRepository: SettingsRepository<AppSettings> = koinInject()

            val settings by settingsRepository.flow.collectAsState(initial = AppSettings())

            val isDark = when (settings.themeMode) {
                ThemeMode.System -> isSystemInDarkTheme()
                ThemeMode.Dark -> true
                ThemeMode.Light -> false
            }

            MainTheme(
                darkTheme = isDark,
                dynamicColors = settings.dynamicColors,
                oledBlack = settings.oledBlack,
                fontFamily = appFontFamily(settings.appFont, settings.appFontWidth, settings.appFontRoundness),
                reduceMotion = settings.reduceMotion,
            ) {
                if (!ready) {
                    Box(
                        modifier = Modifier.fillMaxSize(),
                        contentAlignment = Alignment.Center,
                    ) {
                        LoadingIndicator()
                    }
                } else {
                    val vm: RoomViewModel = koinViewModel { parametersOf(roomId, "") }
                    RoomScreen(
                        viewModel = vm,
                        onBack = { finishAndRemoveTask() },
                        onRoomUnavailable = { finish() },
                        onOpenInfo = { },
                        onNavigateToRoom = { _, _ -> },
                        onNavigateToThread = { _, _, _, _ -> },
                        onOpenDeveloperTools = { },
                        onCrashApp = ::crashApp,
                        onStartCall = { },
                        onStartVoiceCall = { },
                        onJoinCall = { },
                        onOpenForwardPicker = { _, _ -> },
                        isBubbleMode = true,
                    )
                }
            }
        }
    }
}
