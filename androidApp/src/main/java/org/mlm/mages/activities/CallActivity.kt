package org.mlm.mages.activities

import android.app.PictureInPictureParams
import android.content.Context
import android.os.Build
import android.os.Bundle
import android.util.Rational
import android.view.WindowManager
import androidx.activity.BackEventCompat
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.scale
import androidx.core.content.ContextCompat
import org.koin.android.ext.android.inject
import org.mlm.mages.calls.CallManager
import org.mlm.mages.ui.GlobalCallOverlay
import org.mlm.mages.ui.theme.MainTheme

class CallActivity : ComponentActivity() {

    private val callManager: CallManager by inject()

    private val backProgress = mutableFloatStateOf(0f)
    private var enteredPipForBack = false

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(ContextCompat.getContextForLanguage(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)

        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        } else {
            @Suppress("DEPRECATION")
            window.addFlags(
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                        WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON
            )
        }

        callManager.setExternalHost(true)

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackStarted(backEvent: BackEventCompat) {
                backProgress.value = backEvent.progress
                if (!enteredPipForBack) {
                    enteredPipForBack = true
                    enterCallPip()
                }
            }

            override fun handleOnBackProgressed(backEvent: BackEventCompat) {
                backProgress.value = backEvent.progress
            }

            override fun handleOnBackCancelled() {
                if (enteredPipForBack) {
                    enteredPipForBack = false
                    callManager.setMinimized(false)
                }
                backProgress.value = 0f
            }

            override fun handleOnBackPressed() {
                backProgress.value = 0f
                enteredPipForBack = false
            }
        })

        setContent {
            val call by callManager.call.collectAsState()
            val progress by backProgress
            LaunchedEffect(call) {
                if (call == null) finish()
            }
            MainTheme {
                val baseModifier = if (progress > 0f) {
                    Modifier
                        .fillMaxSize()
                        .alpha(1f - 0.35f * progress)
                        .scale(1f - 0.12f * progress)
                } else {
                    Modifier.fillMaxSize()
                }
                GlobalCallOverlay(
                    callManager,
                    baseModifier,
                    onMinimize = { enterCallPip(fallbackToBack = true) }
                )
            }
        }
    }

    private fun enterCallPip(fallbackToBack: Boolean = false) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            if (fallbackToBack) moveTaskToBack(true)
            return
        }
        callManager.setMinimized(false)
        runCatching {
            enterPictureInPictureMode(
                PictureInPictureParams.Builder()
                    .setAspectRatio(Rational(220, 140))
                    .build()
            )
        }.onFailure {
            if (fallbackToBack) moveTaskToBack(true)
        }
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (runCatching { callManager.isInCall() }.getOrDefault(false)) {
            enterCallPip()
        }
    }

    override fun onDestroy() {
        if (!isChangingConfigurations) {
            callManager.setExternalHost(false)
        }
        super.onDestroy()
    }
}
