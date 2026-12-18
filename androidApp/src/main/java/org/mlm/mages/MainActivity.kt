package org.mlm.mages

import android.Manifest
import android.app.NotificationManager
import android.app.PictureInPictureParams
import android.os.Bundle
import android.util.Rational
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.mutableStateOf
import androidx.activity.result.contract.ActivityResultContracts
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.lifecycleScope
import io.github.mlmgames.settings.core.SettingsRepository
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.koin.android.ext.android.inject
import org.mlm.mages.activities.DistributorPickerActivity
import org.mlm.mages.calls.CallManager
import org.mlm.mages.di.KoinApp
import org.mlm.mages.nav.DeepLinkAction
import org.mlm.mages.nav.MatrixLink
import org.mlm.mages.nav.PendingDeepLinks
import org.mlm.mages.nav.handleMatrixLink
import org.mlm.mages.nav.parseMatrixLink
import org.mlm.mages.platform.SettingsProvider
import org.mlm.mages.platform.AndroidBrowserAuthCoordinator
import org.mlm.mages.platform.CurrentActivityHolder
import org.mlm.mages.platform.applyAppIcon
import org.mlm.mages.platform.applyAppLocale
import org.mlm.mages.push.AndroidNotificationHelper
import org.mlm.mages.push.PREF_INSTANCE
import org.mlm.mages.push.PusherReconciler
import org.mlm.mages.push.WidgetRefresh
import org.mlm.mages.settings.AppSettings
import org.mlm.mages.settings.appLanguageTagOrNull
import org.mlm.mages.ui.components.snackbar.SnackbarManager
import org.unifiedpush.android.connector.LinkActivityHelper
import org.unifiedpush.android.connector.UnifiedPush
import androidx.core.content.edit
import co.touchlab.kermit.Logger

class MainActivity : AppCompatActivity() {

    private val deepLinkActions = Channel<DeepLinkAction>(capacity = Channel.BUFFERED)
    private val deepLinks = deepLinkActions.receiveAsFlow()
    private val service: MatrixService by inject()
    private val callManager: CallManager by inject()

    private val intentHandlingMutex = Mutex()

    private val linkHelper = LinkActivityHelper(this)

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { _ -> initUnifiedPush() }

    private val callPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
        val micGranted = grants[Manifest.permission.RECORD_AUDIO] == true
        if (micGranted) {
            pendingCallAction?.invoke()
        } else {
            val snackbarManager: SnackbarManager by inject()
            snackbarManager.showError(getString(R.string.mic_permission_required))
        }
        pendingCallAction = null
    }

    private val locationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
        val fineGranted = grants[Manifest.permission.ACCESS_FINE_LOCATION] == true
        val coarseGranted = grants[Manifest.permission.ACCESS_COARSE_LOCATION] == true
        if (fineGranted || coarseGranted) {
            pendingLocationAction?.invoke()
        } else {
            val snackbarManager: SnackbarManager by inject()
            snackbarManager.showError(getString(R.string.location_permission_required))
        }
        pendingLocationAction = null
    }

    private var pendingCallAction: (() -> Unit)? = null
    private var pendingLocationAction: (() -> Unit)? = null

    fun requestVoiceCallPermissions(onGranted: () -> Unit) =
        requestCallPermissions(needsCamera = false, onGranted)

    fun requestVideoCallPermissions(onGranted: () -> Unit) =
        requestCallPermissions(needsCamera = true, onGranted)

    fun requestLocationPermissions(onGranted: () -> Unit) {
        val needed = mutableListOf<String>()

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION)
            != PackageManager.PERMISSION_GRANTED) {
            needed.add(Manifest.permission.ACCESS_FINE_LOCATION)
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_COARSE_LOCATION)
            != PackageManager.PERMISSION_GRANTED) {
            needed.add(Manifest.permission.ACCESS_COARSE_LOCATION)
        }

        if (needed.isEmpty()) {
            onGranted()
            return
        }
        pendingLocationAction = onGranted
        showLocationProminentDisclosure(
            onAccept = { locationPermissionLauncher.launch(needed.toTypedArray()) },
            onDecline = {
                val snackbarManager: SnackbarManager by inject()
                snackbarManager.showError(getString(R.string.location_permission_denied))
                pendingLocationAction = null
            }
        )
    }

    private fun showLocationProminentDisclosure(
        onAccept: () -> Unit,
        onDecline: () -> Unit
    ) {
        AlertDialog.Builder(this)
            .setTitle(getString(R.string.location_disclosure_title))
            .setMessage(getString(R.string.location_disclosure_message))
            .setPositiveButton(getString(R.string.location_disclosure_continue)) { dialog, _ ->
                dialog.dismiss()
                onAccept()
            }
            .setNegativeButton(getString(R.string.location_disclosure_not_now)) { dialog, _ ->
                dialog.dismiss()
                onDecline()
            }
            .setCancelable(false)
            .show()
    }

    private fun requestCallPermissions(needsCamera: Boolean, onGranted: () -> Unit) {
        val needed = mutableListOf<String>()

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED) {
            needed.add(Manifest.permission.RECORD_AUDIO)
        }
        if (needsCamera && ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
            != PackageManager.PERMISSION_GRANTED) {
            needed.add(Manifest.permission.CAMERA)
        }

        if (needed.isEmpty()) onGranted()
        else {
            pendingCallAction = onGranted
            callPermissionLauncher.launch(needed.toTypedArray())
        }
    }

    override fun onResume() {
        super.onResume()
        CurrentActivityHolder.activity = this
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val hostingHere = runCatching {
            callManager.isInCall() && !callManager.externalHost.value
        }.getOrDefault(false)
        if (hostingHere) {
            runCatching {
                enterPictureInPictureMode(
                    PictureInPictureParams.Builder()
                        .setAspectRatio(Rational(220, 140))
                        .build()
                )
            }
        }
    }

    override fun onPause() {
        super.onPause()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        val splashScreen = installSplashScreen()
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        val appReady = mutableStateOf(false)
        splashScreen.setKeepOnScreenCondition { !appReady.value }
        CurrentActivityHolder.activity = this
        WidgetRefresh.request(this)

        val settingsRepository: SettingsRepository<AppSettings> =
            SettingsProvider.get(applicationContext)

        lifecycleScope.launch {
            settingsRepository.flow.collect { settings ->
                applyAppLocale(settings.appLanguageTagOrNull())
                applyAppIcon(this@MainActivity, settings.appIcon)
            }
        }

        lifecycleScope.launch { handleIntent(intent) }

        if (Build.VERSION.SDK_INT >= 33) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                == PackageManager.PERMISSION_GRANTED
            ) {
                initUnifiedPush()
            } else {
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        } else {
            initUnifiedPush()
        }

        val controller = WindowInsetsControllerCompat(window, window.decorView)
        controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE

        setContent {
            KoinApp(settingsRepository) {
                App(
                    settingsRepository,
                    deepLinks,
                    onReady = { appReady.value = true },
                    onRequestLocationPermissions = { action -> requestLocationPermissions(action) },
                    onRequestVideoCallPermissions = { action -> requestVideoCallPermissions(action) },
                    onRequestVoiceCallPermissions = { action -> requestVoiceCallPermissions(action) }
                )
            }
        }
    }

    private fun initUnifiedPush() {
        val saved = UnifiedPush.getSavedDistributor(this)
        if (saved != null) {
            Logger.i("Saved distributor: $saved -> registering")
            UnifiedPush.register(this, PREF_INSTANCE)
            lifecycleScope.launch {
                runCatching { PusherReconciler.ensureServerPusherRegistered(this@MainActivity) }
            }
            return
        }

        val distributors = UnifiedPush.getDistributors(this)
        Logger.i("No saved distributor. Available: $distributors")

        when {
            distributors.isEmpty() -> Logger.w("No UnifiedPush distributor available")
            distributors.size == 1 -> {
                Logger.i("Auto-selecting single distributor: ${distributors[0]}")
                UnifiedPush.saveDistributor(this, distributors[0])
                UnifiedPush.register(this, PREF_INSTANCE)
                lifecycleScope.launch {
                    runCatching { PusherReconciler.ensureServerPusherRegistered(this@MainActivity) }
                }
            }
            else -> {
                if (!linkHelper.startLinkActivityForResult()) {
                    showDistributorPickerOnce()
                }
            }
        }
    }

    private fun showDistributorPickerOnce() {
        val prefs = getSharedPreferences("up_mages", MODE_PRIVATE)
        if (!prefs.getBoolean("picker_shown", false)) {
            prefs.edit { putBoolean("picker_shown", true) }
            startActivity(Intent(this, DistributorPickerActivity::class.java))
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (linkHelper.onLinkActivityResult(requestCode, resultCode, data)) {
            Logger.i( "Distributor selected")
            UnifiedPush.register(this, PREF_INSTANCE)
            lifecycleScope.launch {
                runCatching { PusherReconciler.ensureServerPusherRegistered(this@MainActivity) }
            }
        } else {
            showDistributorPickerOnce()
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)

        setIntent(intent)

        lifecycleScope.launch { handleIntent(intent) }
    }

    private suspend fun handleIntent(sourceIntent: Intent) {
        intentHandlingMutex.withLock {
            val uri = sourceIntent.data ?: return@withLock

            sourceIntent.data = null
            if (intent === sourceIntent) {
                setIntent(sourceIntent)
            }

            if (AndroidBrowserAuthCoordinator.isCallback(uri)) {
                AndroidBrowserAuthCoordinator.handleCallback(uri)
                return@withLock
            }

            // A cold start can deliver the intent before App restores the
            // Matrix client from disk, so wait for that before the login
            // checks below.
            service.isReady.first { it }

            if (uri.scheme == "mages" && uri.host == "room") {
                handleRoomIntent(uri)
                return@withLock
            }

            // Handles matrix.to and matrix: links
            val link = parseMatrixLink(uri.toString())
            if (link !is MatrixLink.Unsupported) {
                if (!service.isLoggedIn() || service.portOrNull == null) {
                    // Resolved and joined by App once an account is available.
                    PendingDeepLinks.offer(uri.toString())
                    return@withLock
                }

                var resolvedAction: DeepLinkAction? = null
                handleMatrixLink(service, link) { action ->
                    resolvedAction = action
                }
                resolvedAction?.let { deepLinkActions.send(it) }
            }
        }
    }

    private suspend fun handleRoomIntent(uri: Uri) {
        val roomId = uri.getQueryParameter("id")
        val eventId = uri.getQueryParameter("event")
        val threadId = uri.getQueryParameter("thread")
        val joinCall = uri.getQueryParameter("join_call") == "1"
        val voiceOnly = uri.getQueryParameter("voice_only") == "1"
        val incoming = uri.getQueryParameter("incoming") == "1"

        if (roomId.isNullOrBlank()) return

        if (joinCall) {
            AndroidNotificationHelper.dismissCallUi(this, roomId, eventId, silent = true, retireTelecom = false)

            if (!eventId.isNullOrBlank()) {
                val notificationManager =
                    getSystemService(NOTIFICATION_SERVICE) as NotificationManager
                notificationManager.cancel((roomId + eventId).hashCode())
            }
        }

        if (!service.isLoggedIn() || service.portOrNull == null) {
            PendingDeepLinks.offer(uri.toString())
            return
        }

        deepLinkActions.send(
            DeepLinkAction(
                roomId = roomId,
                eventId = eventId,
                threadId = threadId,
                joinCall = joinCall,
                voiceOnly = voiceOnly,
                incoming = incoming,
            )
        )
    }
}
