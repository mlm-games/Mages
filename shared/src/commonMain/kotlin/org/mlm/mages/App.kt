package org.mlm.mages

import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularWavyProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.viewmodel.compose.rememberViewModelStoreProvider
import androidx.lifecycle.viewmodel.navigation3.rememberViewModelStoreNavEntryDecorator
import androidx.navigation3.runtime.NavBackStack
import androidx.navigation3.runtime.NavKey
import androidx.navigationevent.NavigationEventInfo
import androidx.navigationevent.compose.NavigationBackHandler
import androidx.navigationevent.compose.rememberNavigationEventState
import androidx.navigation3.runtime.entryProvider
import androidx.navigation3.runtime.rememberNavBackStack
import androidx.navigation3.runtime.rememberSaveableStateHolderNavEntryDecorator
import androidx.navigation3.ui.NavDisplay
import io.github.mlmgames.settings.core.SettingsRepository
import io.github.mlmgames.settings.core.annotations.SettingPlatform
import io.github.mlmgames.settings.core.platform.currentPlatform
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import co.touchlab.kermit.Logger
import co.touchlab.kermit.Severity
import mages.shared.generated.resources.*
import org.jetbrains.compose.resources.getString
import org.koin.compose.koinInject
import org.koin.compose.viewmodel.koinViewModel
import org.koin.core.parameter.parametersOf
import org.mlm.mages.accounts.AccountStore
import org.mlm.mages.calls.CallManager
import org.mlm.mages.calls.CALL_END_GRACE_MS
import org.mlm.mages.calls.IncomingCallTracker
import org.mlm.mages.calls.answerIncomingCall
import org.mlm.mages.calls.declineIncomingCall
import org.mlm.mages.accounts.MatrixAccount
import org.mlm.mages.matrix.Presence
import org.mlm.mages.matrix.SendState
import org.mlm.mages.matrix.SessionExpiredException
import org.mlm.mages.matrix.SasPhase
import org.mlm.mages.matrix.accountDataSettingsSync
import org.mlm.mages.matrix.MatrixPort.CallDeclineObserver
import org.mlm.mages.matrix.RoomCallState
import org.mlm.mages.matrix.keepsRoomOpen
import org.mlm.mages.matrix.MatrixPort.RoomCallStateObserver
import org.mlm.mages.nav.*
import org.mlm.mages.platform.BindAppLock
import org.mlm.mages.platform.BindAutoDownload
import org.mlm.mages.platform.BindLifecycle
import org.mlm.mages.platform.BindNotifications
import org.mlm.mages.platform.BindScreenSecurity
import org.mlm.mages.platform.MagesPaths
import org.mlm.mages.platform.extractImagePackZip
import org.mlm.mages.platform.LocalAppLocale
import org.mlm.mages.platform.NavigationBarEffect
import org.mlm.mages.platform.createAppLockController
import org.jetbrains.compose.resources.stringResource
import mages.shared.generated.resources.Res
import org.mlm.mages.platform.shouldRequestLocalNetworkPermission
import org.mlm.mages.ui.components.AppLockScreen
import org.mlm.mages.ui.components.LocalNetworkPermissionDialogHost
import org.mlm.mages.ui.components.rememberLocalNetworkPermissionGate
import org.mlm.mages.platform.ProvideAppLocale
import org.mlm.mages.platform.platformEmbeddedElementCallParentUrlOrNull
import org.mlm.mages.platform.platformEmbeddedElementCallUrlOrNull
import org.mlm.mages.platform.applyTracingConfiguration
import org.mlm.mages.platform.rememberFileOpener
import org.mlm.mages.platform.rememberQuitApp
import org.mlm.mages.platform.toTransferItem
import org.mlm.mages.settings.AppSettings
import org.mlm.mages.settings.NavAnimation
import org.mlm.mages.settings.PresenceMode
import org.mlm.mages.settings.ThemeMode
import org.mlm.mages.settings.appLanguageTagOrNull
import org.mlm.mages.settings.toSeconds
import org.mlm.mages.ui.GlobalCallOverlay
import org.mlm.mages.ui.IncomingCallOverlay
import org.mlm.mages.ui.OngoingCallBanner
import org.mlm.mages.ui.animation.androidForwardTransition
import org.mlm.mages.ui.animation.androidPopTransition
import org.mlm.mages.ui.animation.fadeTransition
import org.mlm.mages.ui.animation.forwardTransition
import org.mlm.mages.ui.animation.instantTransition
import org.mlm.mages.ui.animation.popTransition
import org.mlm.mages.ui.animation.rememberPredictiveBackTransform
import org.mlm.mages.ui.components.dialogs.SasDialog
import org.mlm.mages.ui.components.nav.rememberEnteringBackNavEntryDecorator
import org.mlm.mages.ui.components.nav.rememberPredictiveBackCardDecorator
import org.mlm.mages.ui.components.sheets.AccountSwitcherSheet
import org.mlm.mages.ui.components.sheets.CreateRoomSheet
import org.mlm.mages.ui.components.sheets.StartChatSheet
import org.mlm.mages.ui.components.snackbar.LauncherSnackbarHost
import org.mlm.mages.ui.components.snackbar.SnackbarManager
import org.mlm.mages.ui.components.snackbar.rememberErrorPoster
import org.mlm.mages.ui.screens.*
import io.github.vinceglb.filekit.dialogs.FileKitMode
import io.github.vinceglb.filekit.dialogs.FileKitType
import io.github.vinceglb.filekit.dialogs.compose.rememberFilePickerLauncher
import io.github.vinceglb.filekit.mimeType
import io.github.vinceglb.filekit.name
import org.mlm.mages.ui.components.AttachmentSourceKind
import org.mlm.mages.ui.components.toMagesAttachment
import org.mlm.mages.ui.theme.MainTheme
import org.mlm.mages.ui.theme.Spacing
import org.mlm.mages.ui.theme.appFontFamily
import org.mlm.mages.ui.util.crashApp
import org.mlm.mages.ui.util.popBack
import org.mlm.mages.ui.viewmodel.*
import org.mlm.mages.verification.VerificationCoordinator
import org.mlm.mages.matrix.CallIntent

private const val SESSION_INIT_TIMEOUT_MS = 20_000L
private const val SESSION_RETRY_DELAY_MS = 750L

val LocalMessageFontSize = staticCompositionLocalOf { 16f }

@Composable
fun App(
    settingsRepository: SettingsRepository<AppSettings>,
    deepLinks: Flow<DeepLinkAction>? = null,
    onReady: () -> Unit = {},
    onRequestLocationPermissions: ((() -> Unit) -> Unit)? = null,
    onRequestVideoCallPermissions: ((() -> Unit) -> Unit)? = null,
    onRequestVoiceCallPermissions: ((() -> Unit) -> Unit)? = null
) {
    val settings by settingsRepository.flow.collectAsState(AppSettings())

    CompositionLocalProvider(
        LocalMessageFontSize provides settings.fontSize,
    ) {
        AppContent(
            deepLinks = deepLinks,
            onReady = onReady,
            onRequestLocationPermissions = onRequestLocationPermissions,
            onRequestVideoCallPermissions = onRequestVideoCallPermissions,
            onRequestVoiceCallPermissions = onRequestVoiceCallPermissions,
        )
    }
}

@Composable
private fun SessionRestoreScreen(onRetry: () -> Unit, onSignIn: () -> Unit) {
    Surface(color = MaterialTheme.colorScheme.background) {
        Column(
            modifier = Modifier.fillMaxSize().padding(24.dp),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            CircularWavyProgressIndicator()
            Spacer(Modifier.height(16.dp))
            Text(stringResource(Res.string.connecting))
            Spacer(Modifier.height(8.dp))
            Row {
                TextButton(onClick = onRetry) {
                    Text(stringResource(Res.string.retry))
                }
                TextButton(onClick = onSignIn) {
                    Text(stringResource(Res.string.sign_in))
                }
            }
        }
    }
}

@Suppress("UnusedMaterial3ScaffoldPaddingParameter")
@Composable
private fun AppContent(
    deepLinks: Flow<DeepLinkAction>?,
    onReady: () -> Unit,
    onRequestLocationPermissions: ((() -> Unit) -> Unit)? = null,
    onRequestVideoCallPermissions: ((() -> Unit) -> Unit)? = null,
    onRequestVoiceCallPermissions: ((() -> Unit) -> Unit)? = null
) {
    val service: MatrixService = koinInject()
    val accountStore: AccountStore = koinInject()
    val settingsRepository: SettingsRepository<AppSettings> = koinInject()
    val snackbarManager: SnackbarManager = koinInject()
    val snackbarHostState: SnackbarHostState = koinInject()
    val postError = rememberErrorPoster(snackbarManager)
    val callManager: CallManager = koinInject()
    val incomingCalls: IncomingCallTracker = koinInject()
    val settings by settingsRepository.flow.collectAsState(initial = AppSettings())

    if (currentPlatform == SettingPlatform.WEB || currentPlatform == SettingPlatform.ANDROID) {
        BindNotifications(service = service, settingsRepository = settingsRepository)
    } //NOTE: web notifs , causes duplicate notifs on desktop if used there too (due to it being called on DesktopAppContent already).

    BindAutoDownload(service = service, settingsRepository = settingsRepository)

    NavigationBarEffect(hide = settings.hideNavigationBar)

    var initDone by remember { mutableStateOf(false) }
    var restoreFailed by remember { mutableStateOf(false) }
    var restoreAttempt by remember { mutableStateOf(0) }
    var showLogin by remember { mutableStateOf(false) }
    LaunchedEffect(restoreAttempt) {
        initDone = false
        restoreFailed = false
        val proxyUrl = if (settings.proxyEnabled) settings.proxyUrl.takeIf { it.isNotBlank() } else null

        suspend fun restoreSession(): Boolean = try {
            service.initFromDisk(proxyUrl)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Logger.w(e) { "App: session restore failed" }
            false
        }

        var restored = withTimeoutOrNull(SESSION_INIT_TIMEOUT_MS) { restoreSession() } ?: false
        if (!restored) {
            delay(SESSION_RETRY_DELAY_MS)
            restored = withTimeoutOrNull(SESSION_INIT_TIMEOUT_MS) { restoreSession() } ?: false
        }

        val oauthCompleted = runCatching { service.port.maybeFinishOauthRedirect() }.getOrDefault(false)
        if (oauthCompleted) {
            restored = runCatching { service.initFromDisk(proxyUrl) }.getOrDefault(false) || restored
        }
        restoreFailed = !restored
        Logger.i { "App: restore=$restored, accounts=${accountStore.accounts.value.size}, accountsLoaded=${accountStore.isInitialized.value}" }
        initDone = true
        onReady()
    }

    val activeAccount by service.activeAccount.collectAsState()
    val savedAccounts by accountStore.accounts.collectAsState()
    val accountsLoaded by accountStore.isInitialized.collectAsState()
    val activeId = activeAccount?.id

    val verification: VerificationCoordinator = koinInject()
    val verState by verification.state.collectAsState()

    val isDark = when (settings.themeMode) {
        ThemeMode.System -> isSystemInDarkTheme()
        ThemeMode.Dark -> true
        ThemeMode.Light -> false
    }

    @Composable
    fun AppTheme(content: @Composable () -> Unit) {
        ProvideAppLocale(settings.appLanguageTagOrNull()) {
            MainTheme(
                darkTheme = isDark,
                dynamicColors = settings.dynamicColors,
                oledBlack = settings.oledBlack,
                    oledGreyRamp = settings.oledGreyRamp,
                    dimOledForegrounds = settings.oledDimForegrounds,
                use24HourTime = settings.use24HourTime,
                fontFamily = appFontFamily(settings.appFont, settings.appFontWidth, settings.appFontRoundness),
                reduceMotion = settings.reduceMotion,
            ) { content() }
        }
    }

    if (!initDone) {
        AppTheme {
            Surface(color = MaterialTheme.colorScheme.background) {
                Box(
                    modifier = Modifier.fillMaxSize(),
                    contentAlignment = Alignment.Center
                ) { CircularWavyProgressIndicator() }
            }
        }
        return
    }

    if (!showLogin && restoreFailed && activeAccount == null && (savedAccounts.isNotEmpty() || !accountsLoaded)) {
        AppTheme {
            SessionRestoreScreen(
                onRetry = { restoreAttempt++ },
                onSignIn = { showLogin = true }
            )
        }
        return
    }

    val initialRoute = remember(activeId) {
        if (activeId != null && service.isLoggedIn()) Route.Rooms else Route.Login
    }

    // isLoggedIn() calls in remember{} are non-suspend and safe for initialization

    val backStack: NavBackStack<NavKey> =
        rememberNavBackStack(navSavedStateConfiguration, initialRoute)

    val topRoute = backStack.lastOrNull()

    val widgetTheme = if (isDark) "dark" else "light"
    val elementCallUrl = settings.elementCallUrl.trim().ifBlank {
        runCatching { platformEmbeddedElementCallUrlOrNull() }.getOrNull()
    }
    val parentCallUrl = runCatching { platformEmbeddedElementCallParentUrlOrNull() }.getOrNull()

    // Must live outside ProvideAppLocale: its key(languageTag) disposes the subtree.
    val navEntryViewModelStore = rememberViewModelStoreProvider()
    val chatDetailStoreOwner = remember(activeId) {
        object : ViewModelStoreOwner {
            override val viewModelStore: ViewModelStore = ViewModelStore()
        }
    }
    DisposableEffect(chatDetailStoreOwner) {
        onDispose { chatDetailStoreOwner.viewModelStore.clear() }
    }

    AppTheme {
        val languageTag = LocalAppLocale.current
            val scope = rememberCoroutineScope()
            LaunchedEffect(settings.developerLogLevel, settings.developerTraceLogPacks) {
                val severity = runCatching { Severity.valueOf(settings.developerLogLevel) }.getOrDefault(Severity.Info)
                Logger.setMinSeverity(severity)
                val packs = settings.developerTraceLogPacks
                    .split(',')
                    .map { it.trim() }
                    .filter { it.isNotEmpty() }
                    .toSet()
                applyTracingConfiguration(settings.developerLogLevel, packs)
            }
            var showStartChat by remember { mutableStateOf(false) }
            var showCreateRoom by remember { mutableStateOf(false) }
            var showAccountSwitcher by remember { mutableStateOf(false) }
            var expiredAccount by remember { mutableStateOf<MatrixAccount?>(null) }
            var chatSelection by rememberSaveable(stateSaver = chatSelectionSaver) {
                mutableStateOf<ChatSelection?>(null)
            }
            var chatSelectionAccountId by rememberSaveable { mutableStateOf(activeId) }
            LaunchedEffect(activeId) {
                if (chatSelectionAccountId != activeId) {
                    chatSelectionAccountId = activeId
                    chatSelection = null
                }
            }
            val windowWidthPx = LocalWindowInfo.current.containerSize.width
            val isCompact = windowWidthPx > 0 && with(LocalDensity.current) {
                windowWidthPx.toDp() < 840.dp
            }
            val singleScreen = isCompact || !settings.splitPanes
            val latestSingleScreen by rememberUpdatedState(singleScreen)
            LaunchedEffect(topRoute) {
                if (latestSingleScreen && topRoute is Route.Room && chatSelection != null) {
                    chatSelection = null
                }
            }
            val activeChatRoomId = chatSelection?.roomId
                ?: (topRoute as? Route.Room)?.roomId
            val clearChatSelection: (Set<String>) -> Unit = { roomIds ->
                val selectedRoomId = chatSelection?.roomId
                if (selectedRoomId != null && selectedRoomId in roomIds) chatSelection = null
            }
            LaunchedEffect(chatSelection?.roomId, activeId) {
                val roomId = chatSelection?.roomId ?: return@LaunchedEffect
                if (activeId == null) return@LaunchedEffect
                val membership = try {
                    service.port.roomMembership(roomId)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    return@LaunchedEffect
                }
                if (chatSelection?.roomId != roomId) return@LaunchedEffect
                if (!membership.keepsRoomOpen()) clearChatSelection(setOf(roomId))
            }
            val accounts by accountStore.accounts.collectAsState()
            val activeAccountId by accountStore.activeAccountId.collectAsState()

            val localDeepLinks = remember {
                MutableSharedFlow<DeepLinkAction>(
                    extraBufferCapacity = 8
                )
            }
            val allDeepLinks = remember(deepLinks) {
                merge(deepLinks ?: emptyFlow(), localDeepLinks)
            }

            BindDeepLinks(
                backStack,
                allDeepLinks,
                callManager,
                service,
                widgetTheme,
                languageTag,
                elementCallUrl,
                parentCallUrl,
                onRequestVideoCallPermissions,
                onRequestVoiceCallPermissions,
            )

            BindLifecycle(service, resetSyncState = true)

            val appLockController = remember { createAppLockController() }
            val appLockTimeoutSeconds = settings.appLockTimeout.toSeconds()
            if (currentPlatform == SettingPlatform.ANDROID) {
                BindAppLock(appLockController, settings.appLockEnabled, appLockTimeoutSeconds)
                BindScreenSecurity(settings.screenSecurityEnabled)
            }
            val isAppLocked by appLockController.isLocked.collectAsState()
            var previousAppLockEnabled by remember { mutableStateOf(settings.appLockEnabled) }
            var suppressNextDisablePrompt by remember { mutableStateOf(false) }
            LaunchedEffect(settings.appLockEnabled) {
                if (settings.appLockEnabled == previousAppLockEnabled) return@LaunchedEffect
                val wasEnabled = previousAppLockEnabled
                val nowEnabled = settings.appLockEnabled
                previousAppLockEnabled = nowEnabled
                if (nowEnabled && !wasEnabled) {
                    if (!appLockController.isAvailable) {
                        snackbarManager.showError(getString(Res.string.set_a_screen_lock_in_system_settings_first))
                        suppressNextDisablePrompt = true
                        settingsRepository.update { it.copy(appLockEnabled = false) }
                    }
                } else if (!nowEnabled && wasEnabled) {
                    if (suppressNextDisablePrompt) {
                        suppressNextDisablePrompt = false
                        return@LaunchedEffect
                    }
                    appLockController.requestUnlock { success ->
                        if (!success) {
                            scope.launch {
                                snackbarManager.showError(getString(Res.string.authentication_required_to_disable_app_lock))
                                previousAppLockEnabled = true
                                settingsRepository.update { it.copy(appLockEnabled = true) }
                            }
                        }
                    }
                }
            }

            LaunchedEffect(activeId) {
                if (activeId == null || !service.isLoggedInSuspend()) {
                    backStack.clear()
                    backStack.add(Route.Login)
                    return@LaunchedEffect
                } else {
                    if (backStack.lastOrNull() == Route.Login) {
                        backStack.replaceTop(Route.Rooms)
                    }
                }
            }

            // Held until an account is available.
            LaunchedEffect(Unit) {
                PendingDeepLinks.links.collect { raw ->
                    service.activeAccount.first { it != null }

                    val action = resolveDeepLink(service, raw)
                    if (action == null) {
                        snackbarManager.showError(getString(Res.string.could_not_open_link, raw))
                    } else {
                        localDeepLinks.emit(action)
                    }
                }
            }

            // Presence is tracked and pushed on its own. applySyncPresence sets the status
            // flag to false, which is what keeps a presence change from rewriting the status
            // message below.
            LaunchedEffect(activeId) {
                if (activeId == null || !service.isLoggedInSuspend()) return@LaunchedEffect
                val port = service.portOrNull ?: return@LaunchedEffect
                settingsRepository.flow
                    .map { it.presence }
                    .distinctUntilChanged()
                    .collect { mode -> port.applySyncPresence(mode.toPresence()) }
            }

            // The CS API carries presence and status in one request, so this supplies the
            // current presence to fill that field in. Only the status decides when to send, so
            // a presence change does not rewrite the status. The status is read back once up
            // front: pushing the default empty setting before that read would clear whatever
            // the server already has.
            LaunchedEffect(activeId) {
                if (activeId == null || !service.isLoggedInSuspend()) return@LaunchedEffect
                val port = service.portOrNull ?: return@LaunchedEffect
                val current = port.whoami()?.let { port.getPresence(it) }
                if (current != null && settingsRepository.get<String>("statusMessage").isNullOrBlank()) {
                    settingsRepository.update { it.copy(statusMessage = current.second.orEmpty()) }
                }
                var sent = current?.second

                settingsRepository.flow
                    .map { it.presence to it.statusMessage }
                    .distinctUntilChanged { old, new -> old.second == new.second }
                    .collect { (mode, status) ->
                        val text = status.ifBlank { null }
                        if (text == sent) return@collect
                        if (text != null && text.encodeToByteArray().size > STATUS_MESSAGE_MAX_BYTES) {
                            Logger.w { "Status message over $STATUS_MESSAGE_MAX_BYTES bytes, not sending" }
                            return@collect
                        }
                        runCatching { port.setPresence(mode.toPresence(), text) }
                            .onSuccess { sent = text }
                    }
            }

            // MSC4278 media previews and MSC4380 invite blocking. The sync adopts the account
            // data preference if another client ever set one, then keeps account data in step
            // with the local setting. There is no account data change notification, so a change
            // made elsewhere is picked up the next time this account is opened.
            val remoteSettings = remember { accountDataSettingsSync(settingsRepository) { service.port } }
            val remoteStates by remoteSettings.states.collectAsState()
            LaunchedEffect(activeId) {
                if (activeId == null || !service.isLoggedInSuspend()) return@LaunchedEffect
                remoteSettings.attach(this)
                awaitCancellation()
            }
            DisposableEffect(activeId) {
                onDispose { remoteSettings.detach() }
            }

            LaunchedEffect(activeId) {
                if (activeId == null || !service.isLoggedInSuspend()) return@LaunchedEffect
                service.resetSyncState()
                service.startSupervisedSync()
            }

            LaunchedEffect(activeId) {
                if (activeId == null || !service.isLoggedInSuspend()) return@LaunchedEffect
                val port = service.port
                port.observeSends().collect { update ->
                    if (update.txnId.isEmpty() && update.state == SendState.Failed) {
                        snackbarManager.show(
                            message = getString(Res.string.sending_paused),
                            actionLabel = getString(Res.string.resume),
                            duration = SnackbarDuration.Indefinite,
                            onAction = {
                                if (service.activeAccount.value?.id == activeId && service.portOrNull === port) {
                                    runCatching { port.sendQueueSetEnabled(true) }
                                }
                            }
                        )
                    }
                }
            }

            val uriHandler = LocalUriHandler.current
            val openUrl: (String) -> Boolean = remember(uriHandler) {
                { url -> runCatching { uriHandler.openUri(url); true }.getOrDefault(false) }
            }
            val callState by callManager.call.collectAsState()
            val externalCallHost by callManager.externalHost.collectAsState()
            val callOverlayActive = callState?.minimized == false && !externalCallHost
            val appLocked = isAppLocked && settings.appLockEnabled
            Box(Modifier.fillMaxSize()) {
                Scaffold(
                    snackbarHost = {
                        LauncherSnackbarHost(hostState = snackbarHostState, manager = snackbarManager)
                    }
                ) { _ ->
                    // The picker lives here because it needs a coroutine to turn
                    // a picked file into a resolvable path; the editor only ever
                    // asks for it to be launched and hands over a callback.
                    val packPickScope = rememberCoroutineScope()
                    var pendingPackPick by remember {
                        mutableStateOf<((List<Pair<String, String>>) -> Unit)?>(null)
                    }
                    var pendingPackZipPick by remember {
                        mutableStateOf<((List<Pair<String, String>>) -> Unit)?>(null)
                    }
                    val packImagePicker = rememberFilePickerLauncher(
                        mode = FileKitMode.Multiple(),
                        type = FileKitType.File("tgs", "png", "apng", "jpg", "jpeg", "gif", "webp", "avif")
                    ) { files ->
                        val onPicked = pendingPackPick ?: return@rememberFilePickerLauncher
                        val picked = files.orEmpty()
                        if (picked.isEmpty()) return@rememberFilePickerLauncher
                        packPickScope.launch {
                            onPicked(
                                picked.map { file ->
                                    // On web a picked file is staged as a blob rather
                                    // than a path on disk, so resolve it here.
                                    val attachment = file.toTransferItem().toMagesAttachment(
                                        AttachmentSourceKind.LocalPath
                                    )
                                    val mime = if (file.name.endsWith(".tgs", ignoreCase = true)) {
                                        "application/x-tgsticker"
                                    } else {
                                        file.mimeType()?.toString() ?: "image/png"
                                    }
                                    attachment.path to mime
                                }
                            )
                        }
                    }

                    val packZipPicker = rememberFilePickerLauncher(
                        mode = FileKitMode.Single,
                        type = FileKitType.File("zip")
                    ) { file ->
                        val onPicked = pendingPackZipPick ?: return@rememberFilePickerLauncher
                        pendingPackZipPick = null
                        val picked = file ?: return@rememberFilePickerLauncher
                        packPickScope.launch {
                            val zipPath = picked.toTransferItem().path
                            val extracted = if (zipPath == null) {
                                null
                            } else {
                                extractImagePackZip(zipPath, MagesPaths.cacheDir())
                            }
                            when {
                                extracted == null ->
                                    snackbarManager.showError(getString(Res.string.sticker_pack_zip_unreadable))

                                extracted.isEmpty() ->
                                    snackbarManager.showError(getString(Res.string.sticker_pack_zip_failed))

                                else -> onPicked(extracted)
                            }
                        }
                    }

                    val splitPaneBackState = rememberNavigationEventState<NavigationEventInfo>(NavigationEventInfo.None)
                    NavigationBackHandler(
                        state = splitPaneBackState,
                        isBackEnabled = !singleScreen && chatSelection != null &&
                            backStack.lastOrNull() == Route.Rooms,
                        onBackCompleted = { chatSelection = null },
                    )

                    val useAndroidBackMotion = currentPlatform == SettingPlatform.ANDROID &&
                        settings.navAnimation == NavAnimation.Aosp && !settings.reduceMotion
                    val predictiveBackTransform = rememberPredictiveBackTransform()
                    val topContentKey = topRoute?.toString()
                    val onNavBack: () -> Unit = navBack@{
                        if (appLocked) return@navBack
                        val top = backStack.lastOrNull()

                        when {
                            callOverlayActive -> callManager.setMinimized(true)
                            top == Route.Login && backStack.size == 1 -> Unit
                            top == Route.Rooms -> {
                                if (!singleScreen && chatSelection != null) chatSelection = null
                            }
                            backStack.size > 1 -> backStack.removeAt(backStack.lastIndex)
                        }
                    }

                    val (navForward, navPop) = when {
                        settings.navAnimation == NavAnimation.Instant -> instantTransition to instantTransition
                        settings.reduceMotion || settings.navAnimation == NavAnimation.Fade ->
                            fadeTransition to fadeTransition
                        useAndroidBackMotion -> androidForwardTransition to androidPopTransition
                        else -> forwardTransition to popTransition
                    }

                    NavDisplay(
                    backStack = backStack,
                    modifier = Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background),
                    entryDecorators = buildList {
                        add(rememberSaveableStateHolderNavEntryDecorator())
                        add(rememberViewModelStoreNavEntryDecorator(navEntryViewModelStore))
                        if (useAndroidBackMotion) {
                            add(
                                rememberPredictiveBackCardDecorator(
                                    topContentKey = topContentKey,
                                    useCardMotion = topRoute != Route.Login,
                                )
                            )
                            add(
                                rememberEnteringBackNavEntryDecorator(
                                    canPop = backStack.size > 1,
                                    topContentKey = topContentKey,
                                    onBack = onNavBack,
                                )
                            )
                        }
                    },
                    transitionSpec = navForward,
                    popTransitionSpec = navPop,
                    predictivePopTransitionSpec = { swipeEdge ->
                        if (useAndroidBackMotion) predictiveBackTransform(swipeEdge) else navPop(this)
                    },
                    onBack = onNavBack,
                    entryProvider = entryProvider {

                        entry<Route.Login>(metadata = loginEntryFadeMetadata(settings.reduceMotion)) {
                            val viewModel: LoginViewModel = koinViewModel()
                            val isAddingAccount = backStack.size > 1

                            LaunchedEffect(Unit) {
                                viewModel.events.collect { event ->
                                    when (event) {
                                        LoginViewModel.Event.LoginSuccess -> {
                                            // activeId effect above will move auto. to Rooms
                                        }
                                    }
                                }
                            }

                            LoginScreen(
                                viewModel = viewModel,
                                onSso = { viewModel.startSso(openUrl) },
                                onOauth = { viewModel.startOauth(openUrl) },
                                isAddingAccount = isAddingAccount
                            )
                        }

                        entry<Route.Rooms> {
                            val viewModel: RoomsViewModel = koinViewModel()
                            val chatMode = !singleScreen

                            LaunchedEffect(Unit) {
                                viewModel.events.collect { event ->
                                    when (event) {
                                        is RoomsViewModel.Event.OpenRoom -> {
                                            if (!latestSingleScreen) {
                                                chatSelection = ChatSelection(event.roomId, event.name)
                                            } else {
                                                chatSelection = null
                                                backStack.add(Route.Room(event.roomId, event.name))
                                            }
                                        }

                                        is RoomsViewModel.Event.OpenSpace -> {
                                            backStack.add(Route.SpaceDetail(event.spaceId, event.name))
                                        }

                                        is RoomsViewModel.Event.RoomsLeft -> {
                                            clearChatSelection(event.roomIds)
                                        }

                                        is RoomsViewModel.Event.ShowError -> {
                                            postError(event.message)
                                        }
                                    }
                                }
                            }

                            val roomsGate = rememberLocalNetworkPermissionGate()

                            LaunchedEffect(activeAccount?.homeserver) {
                                val hs = activeAccount?.homeserver ?: return@LaunchedEffect
                                roomsGate.runWithPermission(hs) { }
                            }

                            if (chatMode) {
                                DesktopChatHost(
                                    roomsViewModel = viewModel,
                                    selection = chatSelection,
                                    onSelectionChange = { chatSelection = it },
                                    onOpenSecurity = { backStack.add(Route.Security) },
                                    onOpenStartChat = { showStartChat = true },
                                    onOpenSpaces = { backStack.add(Route.Spaces) },
                                    onOpenSearch = { backStack.add(Route.Search) },
                                    onOpenAccountSwitcher = { showAccountSwitcher = true },
                                    onOpenJoinPreview = { roomId, isSpace ->
                                        backStack.add(Route.JoinRoom(roomId, emptyList(), isSpace = isSpace))
                                    },
                                    detailViewModelStoreOwner = chatDetailStoreOwner,
                                    roomListPercent = settings.splitRoomListPercent,
                                ) { sel ->
                                    RoomEntryContent(
                                        route = Route.Room(sel.roomId, sel.name),
                                        backStack = backStack,
                                        onBack = { chatSelection = null },
                                        onRoomUnavailable = { roomId -> clearChatSelection(setOf(roomId)) },
                                        onSelectRoom = { roomId, name ->
                                            chatSelection = ChatSelection(roomId, name)
                                        },
                                        onRequestLocationPermissions = onRequestLocationPermissions,
                                        onRequestVideoCallPermissions = onRequestVideoCallPermissions,
                                        onRequestVoiceCallPermissions = onRequestVoiceCallPermissions,
                                        widgetTheme = widgetTheme,
                                        languageTag = languageTag,
                                    )
                                }
                            } else {
                                RoomsScreen(
                                    viewModel = viewModel,
                                    onOpenSecurity = { backStack.add(Route.Security) },
                                    onOpenStartChat = { showStartChat = true },
                                    onOpenSpaces = { backStack.add(Route.Spaces) },
                                    onOpenSearch = { backStack.add(Route.Search) },
                                    onOpenAccountSwitcher = { showAccountSwitcher = true },
                                    onOpenJoinPreview = { roomId, isSpace ->
                                        backStack.add(Route.JoinRoom(roomId, emptyList(), isSpace = isSpace))
                                    },
                                )
                            }

                            LocalNetworkPermissionDialogHost(roomsGate)

                            if (showStartChat) {
                                StartChatSheet(
                                    matrixPort = service.port,
                                    onDismiss = { showStartChat = false },
                                    onCreateRoom = { showCreateRoom = true },
                                    onOpenDirectory = { backStack.add(Route.Discover) }
                                )
                            }

                            if (showCreateRoom) {
                                CreateRoomSheet(
                                    matrixPort = service.port,
                                    onCreate = { name, topic, invitees, isPublic, roomAlias ->
                                        scope.launch {
                                            runCatching {
                                                service.port.createRoom(
                                                    name,
                                                    topic,
                                                    invitees,
                                                    isPublic,
                                                    roomAlias
                                                )
                                            }.onSuccess { roomId ->
                                                if (roomId == null) return@onSuccess
                                                showCreateRoom = false
                                                showStartChat = false
                                                if (chatMode) {
                                                    chatSelection = ChatSelection(roomId, name ?: roomId)
                                                } else {
                                                    backStack.add(Route.Room(roomId, name ?: roomId))
                                                }
                                            }.onFailure { e ->
                                                snackbarManager.showError(
                                                    e.message ?: getString(Res.string.failed_to_create_room)
                                                )
                                            }
                                        }
                                    },
                                    onDismiss = { showCreateRoom = false }
                                )
                            }
                        }

                        entry<Route.Room> { key ->
                            RoomEntryContent(
                                route = key,
                                backStack = backStack,
                                onBack = backStack::popBack,
                                onRoomUnavailable = { roomId ->
                                    clearChatSelection(setOf(roomId))
                                    backStack.popUntil { it is Route.Rooms }
                                },
                                onSelectRoom = { roomId, name ->
                                    backStack.add(Route.Room(roomId, name))
                                },
                                onRequestLocationPermissions = onRequestLocationPermissions,
                                onRequestVideoCallPermissions = onRequestVideoCallPermissions,
                                onRequestVoiceCallPermissions = onRequestVoiceCallPermissions,
                                widgetTheme = widgetTheme,
                                languageTag = languageTag,
                            )
                        }

                        entry<Route.JoinRoom> { key ->
                            val viewModel: JoinRoomViewModel = koinViewModel(
                                parameters = { parametersOf(key.roomIdOrAlias, key.via, key.isSpace) }
                            )

                            LaunchedEffect(Unit) {
                                viewModel.events.collect { event ->
                                    when (event) {
                                        is JoinRoomViewModel.Event.OpenJoined -> {
                                            backStack.removeAt(backStack.lastIndex)
                                            if (event.isSpace) {
                                                backStack.add(Route.SpaceDetail(event.roomId, event.name))
                                            } else {
                                                backStack.openRoom(Route.Room(event.roomId, event.name, key.eventId))
                                                if (key.threadId != null) {
                                                    backStack.add(
                                                        Route.Thread(
                                                            roomId = event.roomId,
                                                            rootEventId = key.threadId,
                                                            roomName = event.name,
                                                            focusedEventId = key.eventId,
                                                        )
                                                    )
                                                }
                                            }
                                        }

                                        is JoinRoomViewModel.Event.Declined -> {
                                            backStack.removeAt(backStack.lastIndex)
                                        }

                                        is JoinRoomViewModel.Event.ShowMessage -> {
                                            snackbarManager.show(event.message)
                                        }

                                        is JoinRoomViewModel.Event.ShowError -> {
                                            postError(event.message)
                                        }
                                    }
                                }
                            }

                            JoinRoomScreen(
                                viewModel = viewModel,
                                onBack = backStack::popBack,
                            )
                        }


                        entry<Route.Security> {
                            val quitApp = rememberQuitApp()
                            val viewModel: SecurityViewModel = koinViewModel()

                            LaunchedEffect(Unit) {
                                viewModel.events.collect { event ->
                                    when (event) {
                                        is SecurityViewModel.Event.LogoutSuccess -> {
                                            backStack.replaceTop(Route.Login)
                                            quitApp()
                                        }

                                        is SecurityViewModel.Event.ShowError -> {
                                            postError(event.message)
                                        }

                                        is SecurityViewModel.Event.ShowSuccess -> {
                                            snackbarManager.show(event.message)
                                        }

                                        SecurityViewModel.Event.NavigateToNotificationRules -> {
                                            backStack.add(Route.NotificationRules)
                                        }

                                        SecurityViewModel.Event.NavigateToMediaCache -> {
                                            backStack.add(Route.MediaCache)
                                        }

                                        SecurityViewModel.Event.NavigateToWallpaper -> {
                                            backStack.add(Route.Wallpaper)
                                        }

                                        SecurityViewModel.Event.NavigateToQuickReactions -> {
                                            backStack.add(Route.QuickReactions)
                                        }

                                        SecurityViewModel.Event.NavigateToMessageMenu -> {
                                            backStack.add(Route.MessageMenu)
                                        }

                                        SecurityViewModel.Event.NavigateToAbout -> {
                                            backStack.add(Route.About)
                                        }
                                    }
                                }
                            }

                            SecurityScreen(
                                viewModel = viewModel,
                                backStack = backStack,
                                onOpenAccountSwitcher = { showAccountSwitcher = true },
                                remoteStates = remoteStates,
                            )
                        }

                        entry<Route.Discover> {
                            val viewModel: DiscoverViewModel = koinViewModel()

                            LaunchedEffect(Unit) {
                                viewModel.events.collect { event ->
                                    when (event) {
                                        is DiscoverViewModel.Event.OpenRoom -> {
                                            backStack.add(Route.Room(event.roomId, event.name))
                                        }

                                        is DiscoverViewModel.Event.OpenJoinPreview -> {
                                            backStack.add(
                                                Route.JoinRoom(
                                                    event.roomIdOrAlias,
                                                    event.via,
                                                    isSpace = event.isSpace,
                                                )
                                            )
                                        }

                                        is DiscoverViewModel.Event.ShowError -> {
                                            postError(event.message)
                                        }

                                        is DiscoverViewModel.Event.ShowSuccess -> {
                                            snackbarManager.show(event.message)
                                        }
                                    }
                                }
                            }

                            DiscoverRoute(
                                viewModel = viewModel,
                                onClose = backStack::popBack
                            )
                        }

                        entry<Route.RoomInfo> { key ->
                            val viewModel: RoomInfoViewModel = koinViewModel(
                                parameters = { parametersOf(key.roomId) }
                            )

                            LaunchedEffect(Unit) {
                                viewModel.events.collect { event ->
                                    when (event) {
                                        is RoomInfoViewModel.Event.LeaveSuccess -> {
                                            clearChatSelection(setOf(key.roomId))
                                            backStack.popUntil { it is Route.Rooms }
                                        }

                                        is RoomInfoViewModel.Event.OpenRoom -> {
                                            localDeepLinks.tryEmit(DeepLinkAction(roomId = event.roomId))
                                        }

                                        is RoomInfoViewModel.Event.ShowError -> {
                                            postError(event.message)
                                        }

                                        is RoomInfoViewModel.Event.ShowSuccess -> {
                                            snackbarManager.show(event.message)
                                        }

                                        RoomInfoViewModel.Event.LeaveSuccess -> {
                                            backStack.popUntil { it is Route.Rooms }
                                        }
                                    }
                                }
                            }

                            RoomInfoRoute(
                                viewModel = viewModel,
                                onBack = backStack::popBack,
                                onLeaveSuccess = {
                                    clearChatSelection(setOf(key.roomId))
                                    backStack.popUntil { it is Route.Rooms }
                                },
                                onOpenMediaGallery = { backStack.add(Route.MediaGallery(key.roomId)) },
                                onOpenImagePackEditor = { backStack.add(Route.ImagePackEditor(key.roomId)) },
                                onOpenWallpaper = { backStack.add(Route.RoomWallpaper(key.roomId)) },
                                onOpenSpace = { spaceId ->
                                    val name = viewModel.state.value.parentSpaces
                                        .firstOrNull { it.spaceId == spaceId }?.name.orEmpty()
                                    backStack.add(Route.SpaceDetail(spaceId, name))
                                }
                            )
                        }

                        entry<Route.ImagePackEditor> { key ->
                            val viewModel: ImagePackEditorViewModel = koinViewModel(
                                parameters = { parametersOf(key.roomId) }
                            )

                            LaunchedEffect(Unit) {
                                viewModel.events.collect { event ->
                                    when (event) {
                                        is ImagePackEditorViewModel.Event.ShowError ->
                                            postError(event.message)

                                        is ImagePackEditorViewModel.Event.ShowSuccess ->
                                            snackbarManager.show(event.message)
                                    }
                                }
                            }

                            ImagePackEditorRoute(
                                onBack = backStack::popBack,
                                onPickImages = { onPicked ->
                                    pendingPackPick = onPicked
                                    packImagePicker.launch()
                                },
                                onPickZip = { onPicked ->
                                    pendingPackZipPick = onPicked
                                    packZipPicker.launch()
                                },
                                viewModel = viewModel
                            )
                        }

                        entry<Route.Thread> { key ->
                            val viewModel: ThreadViewModel = koinViewModel(
                                parameters = { parametersOf(key.roomId, key.rootEventId, key.focusedEventId) }
                            )

                            LaunchedEffect(Unit) {
                                viewModel.events.collect { event ->
                                    when (event) {
                                        is ThreadViewModel.Event.ShowError -> {
                                            postError(event.message)
                                        }

                                        is ThreadViewModel.Event.ShowSuccess -> {
                                            snackbarManager.show(event.message)
                                        }

                                        is ThreadViewModel.Event.NavigateToRoom -> {
                                            backStack.add(Route.Room(event.roomId, event.title))
                                        }

                                        is ThreadViewModel.Event.NavigateToDeveloperTools -> {
                                            backStack.add(Route.DeveloperTools)
                                        }

                                        is ThreadViewModel.Event.CrashApp -> {
                                            crashApp()
                                        }

                                        is ThreadViewModel.Event.OpenForwardPicker -> {
                                            backStack.add(Route.ForwardPicker(event.roomId, event.eventIds))
                                        }
                                    }
                                }
                            }

                            ThreadRoute(
                                viewModel = viewModel,
                                onBack = backStack::popBack,
                            )
                        }

                        entry<Route.Spaces> {
                            val viewModel: SpacesViewModel = koinViewModel()

                            LaunchedEffect(Unit) {
                                viewModel.events.collect { event ->
                                    when (event) {
                                        is SpacesViewModel.Event.OpenSpace -> {
                                            backStack.add(
                                                Route.SpaceDetail(
                                                    event.spaceId,
                                                    event.name
                                                )
                                            )
                                        }

                                        is SpacesViewModel.Event.OpenJoinPreview -> {
                                            backStack.add(
                                                Route.JoinRoom(
                                                    roomIdOrAlias = event.spaceId,
                                                    via = emptyList(),
                                                    isSpace = true,
                                                )
                                            )
                                        }

                                        is SpacesViewModel.Event.OpenRoom -> {
                                            backStack.add(Route.Room(event.roomId, event.name))
                                        }

                                        is SpacesViewModel.Event.ShowError -> {
                                            postError(event.message)
                                        }

                                        else -> {}
                                    }
                                }
                            }

                            SpacesScreen(
                                viewModel = viewModel,
                                onBack = backStack::popBack,
                            )
                        }

                        entry<Route.SendLater> {
                            LaunchedEffect(Unit) { backStack.remove(Route.SendLater) }
                        }

                        entry<Route.SpaceDetail> { key ->
                            val viewModel: SpaceDetailViewModel = koinViewModel(
                                parameters = { parametersOf(key.spaceId, key.spaceName) }
                            )
                            val actionsViewModel: SpaceActionsViewModel = koinViewModel(
                                parameters = { parametersOf(key.spaceId) }
                            )

                            LaunchedEffect(Unit) {
                                viewModel.events.collect { event ->
                                    when (event) {
                                        is SpaceDetailViewModel.Event.OpenSpace -> {
                                            backStack.add(
                                                Route.SpaceDetail(
                                                    event.spaceId,
                                                    event.name
                                                )
                                            )
                                        }

                                        is SpaceDetailViewModel.Event.OpenJoinPreview -> {
                                            backStack.add(
                                                Route.JoinRoom(
                                                    event.roomIdOrAlias,
                                                    event.via,
                                                    isSpace = event.isSpace,
                                                )
                                            )
                                        }

                                        is SpaceDetailViewModel.Event.OpenRoom -> {
                                            backStack.add(Route.Room(event.roomId, event.name))
                                        }

                                        is SpaceDetailViewModel.Event.ShowError -> {
                                            postError(event.message)
                                        }

                                        is SpaceDetailViewModel.Event.ShowMessage -> {
                                            snackbarManager.show(event.message)
                                        }
                                    }
                                }
                            }

                            SpaceDetailScreen(
                                viewModel = viewModel,
                                actionsViewModel = actionsViewModel,
                                onBack = backStack::popBack,
                                onOpenSettings = { backStack.add(Route.SpaceSettings(key.spaceId)) }
                            )
                        }

                        entry<Route.SpaceSettings> { key ->
                            val viewModel: SpaceSettingsViewModel = koinViewModel(
                                parameters = { parametersOf(key.spaceId) }
                            )
                            val actionsViewModel: SpaceActionsViewModel = koinViewModel(
                                parameters = { parametersOf(key.spaceId) }
                            )

                            LaunchedEffect(Unit) {
                                viewModel.events.collect { event ->
                                    when (event) {
                                        is SpaceSettingsViewModel.Event.ShowError -> {
                                            postError(event.message)
                                        }

                                        is SpaceSettingsViewModel.Event.ShowSuccess -> {
                                            snackbarManager.show(event.message)
                                        }

                                        is SpaceSettingsViewModel.Event.RoomsLeft -> {
                                            clearChatSelection(event.roomIds)
                                        }

                                        SpaceSettingsViewModel.Event.LeaveSuccess -> {
                                            backStack.popBack()
                                            backStack.popBack()
                                        }
                                    }
                                }
                            }

                            SpaceSettingsScreen(
                                viewModel = viewModel,
                                actionsViewModel = actionsViewModel,
                                onBack = backStack::popBack,
                                onLeaveSuccess = {
                                    // Pop noth SpaceSettings and SpaceDetail to return to room list
                                    backStack.popBack()
                                    backStack.popBack()
                                }
                            )
                        }

                        entry<Route.Search> {
                            val viewModel: SearchViewModel = koinViewModel(
                                parameters = { parametersOf(null, null) } // Global search
                            )

                            LaunchedEffect(Unit) {
                                viewModel.events.collect { event ->
                                    when (event) {
                                        is SearchViewModel.Event.OpenResult -> {
                                            backStack.add(
                                                Route.Room(
                                                    event.roomId,
                                                    event.roomName,
                                                    event.eventId
                                                )
                                            )
                                        }

                                        is SearchViewModel.Event.ShowError -> {
                                            postError(event.message)
                                        }
                                    }
                                }
                            }

                            SearchScreen(
                                viewModel = viewModel,
                                onBack = backStack::popBack,
                                onOpenResult = { roomId, eventId, roomName ->
                                    backStack.add(Route.Room(roomId, roomName, eventId))
                                },
                                onOpenBookmarks = { backStack.add(Route.Bookmarks) }
                            )
                        }

                        entry<Route.MediaGallery> { key ->
                            val viewModel: MediaGalleryViewModel = koinViewModel(
                                parameters = { parametersOf(key.roomId) }
                            )
                            val openExternal = rememberFileOpener()

                            MediaGalleryScreen(
                                viewModel = viewModel,
                                onBack = backStack::popBack,
                                onOpenAttachment = { event ->
                                    event.attachment?.let { att ->
                                        scope.launch {
                                            val hint = event.body.takeIf {
                                                it.contains('.') && !it.startsWith("mxc://")
                                            }
                                            service.port.downloadAttachmentToCache(att, hint)
                                                .onSuccess { path -> openExternal(path, att.mime) }
                                                .onFailure { postError(getString(Res.string.download_failed)) }
                                        }
                                    }
                                },
                                onForward = { eventIds ->
                                    backStack.add(Route.ForwardPicker(key.roomId, eventIds))
                                }
                            )
                        }

                        entry<Route.ForwardPicker> { key ->
                            val viewModel: ForwardPickerViewModel = koinViewModel(
                                parameters = { parametersOf(key.roomId, key.eventIds) }
                            )

                            ForwardPickerScreen(
                                viewModel = viewModel,
                                onBack = backStack::popBack,
                                onForwardComplete = { summary ->
                                    when {
                                        summary.totalRooms == 1 &&
                                            summary.successfulRooms == 1 &&
                                            summary.partialRooms == 0 &&
                                            summary.failedRooms == 0 -> {
                                            val room = summary.results.first()
                                            backStack.popUntil { it is Route.Rooms }
                                            backStack.add(Route.Room(room.roomId, room.roomName))
                                        }

                                        else -> {
                                            backStack.popBack()
                                            scope.launch {
                                                snackbarManager.show(summary.userMessage())
                                            }
                                        }
                                    }
                                }
                            )
                        }

                        entry<Route.NotificationRules> {
                            NotificationRulesScreen(
                                matrixPort = service.port,
                                onBack = backStack::popBack
                            )
                        }

                        entry<Route.MediaCache> {
                            MediaCacheRoute(
                                onBack = backStack::popBack
                            )
                        }

                        entry<Route.Wallpaper> {
                            WallpaperRoute(
                                onBack = backStack::popBack
                            )
                        }

                        entry<Route.MessageMenu> {
                            MessageMenuRoute(
                                onBack = backStack::popBack
                            )
                        }

                        entry<Route.QuickReactions> {
                            QuickReactionsRoute(
                                onBack = backStack::popBack
                            )
                        }

                        entry<Route.RoomWallpaper> { key ->
                            WallpaperRoute(
                                onBack = backStack::popBack,
                                roomId = key.roomId,
                            )
                        }

                        entry<Route.Bookmarks> {
                            BookmarksRoute(
                                onBack = backStack::popBack,
                                onOpenMessage = { roomId, eventId, roomName ->
                                    backStack.add(Route.Room(roomId, roomName, eventId))
                                }
                            )
                        }

                        entry<Route.About> {
                            AboutRoute(
                                onBack = backStack::popBack,
                                onOpenDeveloperTools = { backStack.add(Route.DeveloperTools) },
                            )
                        }

                        entry<Route.DeveloperTools> {
                            DeveloperToolsRoute(
                                onBack = backStack::popBack,
                            )
                        }
                    }
                    )
                }
                if (appLocked) {
                    AppLockScreen(
                        onUnlock = { appLockController.requestUnlock() }
                    )
                }
            }

            if (verState.sasPhase != null &&
                (verState.sasFlowId != null || verState.sasError != null)
            ) {
                val showAcceptRequest =
                    verState.sasIncoming && verState.sasPhase == SasPhase.Requested

                SasDialog(
                    phase = verState.sasPhase,
                    emojis = verState.sasEmojis,
                    otherUser = verState.sasOtherUser ?: "",
                    otherDevice = verState.sasOtherDevice ?: "",
                    error = verState.sasError,
                    showAcceptRequest = showAcceptRequest,
                    actionInFlight = verState.sasActionInFlight,
                    onAccept = verification::accept,
                    onConfirm = verification::confirm,
                    onCancel = verification::cancel
                )
            }
            if (!externalCallHost) {
                GlobalCallOverlay(callManager, Modifier.fillMaxSize())
            }

            Box(Modifier.fillMaxSize()) {
                val invites by incomingCalls.invites.collectAsState()
                val canShowIncomingOverlay =
                    currentPlatform == SettingPlatform.WEB || currentPlatform == SettingPlatform.JVM
            LaunchedEffect(callState?.roomId) {
                callState?.roomId?.let { incomingCalls.clearForRoom(it) }
            }
            LaunchedEffect(invites.map { it.roomId to it.eventId }) {
                val reconcilerScope = this
                val me = runCatching { service.portOrNull?.whoami() }.getOrNull()
                if (me == null) {
                    Logger.w { "Call reconciler: whoami() failed, own-decline dismissal disabled" }
                }
                val seenActive = mutableSetOf<String>()
                val lastActive = mutableMapOf<String, Boolean>()
                invites.groupBy { it.roomId }.forEach { (roomId, roomInvites) ->
                    launch {
                        val token = runCatching {
                            service.portOrNull?.observeRoomCallState(
                                roomId,
                                object : RoomCallStateObserver {
                                    override fun onUpdate(state: RoomCallState) {
                                        if (me != null && state.activeParticipants.contains(me)) {
                                            incomingCalls.clearForRoom(roomId)
                                        } else if (state.hasActiveCall) {
                                            seenActive += roomId
                                            lastActive[roomId] = true
                                        } else {
                                            seenActive += roomId
                                            lastActive[roomId] = false
                                            reconcilerScope.launch {
                                                delay(CALL_END_GRACE_MS)
                                                if (lastActive[roomId] == false && roomId in seenActive) {
                                                    seenActive -= roomId
                                                    incomingCalls.clearForRoom(roomId)
                                                }
                                            }
                                        }
                                    }
                                }
                            )
                        }.onFailure { e ->
                            Logger.w { "Call reconciler: observeRoomCallState($roomId) failed: ${e.message}" }
                        }.getOrNull()
                        try {
                            awaitCancellation()
                        } finally {
                            token?.let { service.portOrNull?.unobserveRoomCallState(it) }
                        }
                    }
                    roomInvites.forEach { invite ->
                        launch {
                            val token = runCatching {
                                service.portOrNull?.observeCallDecline(
                                    roomId,
                                    invite.eventId,
                                    object : CallDeclineObserver {
                                        override fun onDecline(declinerUserId: String) {
                                            incomingCalls.dismiss(roomId, invite.eventId)
                                        }
                                    }
                                )
                            }.onFailure { e ->
                                Logger.w { "Call reconciler: observeCallDecline($roomId) failed: ${e.message}" }
                            }.getOrNull()
                            try {
                                awaitCancellation()
                            } finally {
                                token?.let { service.portOrNull?.unobserveCallDecline(it) }
                            }
                        }
                    }
                }
            }
            val ringing = invites.firstOrNull()
            if (ringing != null && canShowIncomingOverlay && !appLocked) {
                IncomingCallOverlay(
                    call = ringing,
                    moreCount = (invites.size - 1).coerceAtLeast(0),
                    onAnswer = {
                        answerIncomingCall(incomingCalls, ringing) { action ->
                            localDeepLinks.tryEmit(action)
                        }
                    },
                    onDecline = {
                        scope.launch {
                            declineIncomingCall(service.portOrNull, incomingCalls, ringing)
                        }
                    },
                    onTimeout = {
                        incomingCalls.dismiss(ringing.roomId, ringing.eventId)
                    }
                )
            }

            val ongoing = callState
            if (ongoing != null && ongoing.minimized && !appLocked) {
                OngoingCallBanner(
                    roomName = ongoing.roomName,
                    startedAtMs = ongoing.startedAtMs,
                    onTap = {
                        callManager.setMinimized(false)
                        val top = backStack.lastOrNull()
                        if (top !is Route.Room || top.roomId != ongoing.roomId) {
                            backStack.add(Route.Room(ongoing.roomId, ongoing.roomName))
                        }
                    },
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .padding(horizontal = 12.dp, vertical = 8.dp)
                    )
                }
            }

            if (showAccountSwitcher) {
                AccountSwitcherSheet(
                    accounts = accounts,
                    activeAccountId = activeAccountId,
                    onSelectAccount = { account ->
                        if (!account.isTokenValid) {
                            showAccountSwitcher = false
                            expiredAccount = account
                        } else {
                            scope.launch {
                                val result = service.switchAccount(account)
                                if (result.isSuccess) {
                                    snackbarManager.show(getString(Res.string.switched_to_account, account.userId))
                                } else if (result.exceptionOrNull() is SessionExpiredException) {
                                    showAccountSwitcher = false
                                    expiredAccount = account
                                } else {
                                    snackbarManager.showError(result.exceptionOrNull()?.message ?: getString(Res.string.failed_to_switch_account))
                                }
                            }
                        }
                    },
                    onAddAccount = {
                        showAccountSwitcher = false
                        backStack.add(Route.Login)
                    },
                    onRemoveAccount = { account ->
                        scope.launch {
                            service.removeAccount(account.id)
                            if (!service.isLoggedInSuspend()) {
                                backStack.replaceTop(Route.Login)
                            }
                        }
                    },
                    onDismiss = { showAccountSwitcher = false }
                )
            }

            expiredAccount?.let { account ->
                AlertDialog(
                    onDismissRequest = { expiredAccount = null },
                    title = { Text(stringResource(Res.string.session_expired_title)) },
                    text = { Text(stringResource(Res.string.session_expired_body, account.userId)) },
                    confirmButton = {
                        TextButton(onClick = {
                            expiredAccount = null
                            scope.launch {
                                service.signInAgain(account.id)
                                backStack.add(Route.Login)
                            }
                        }) { Text(stringResource(Res.string.sign_in_again)) }
                    },
                    dismissButton = {
                        Row {
                            TextButton(onClick = { expiredAccount = null }) {
                                Text(stringResource(Res.string.cancel))
                            }
                            TextButton(onClick = {
                                expiredAccount = null
                                scope.launch {
                                    service.removeAccount(account.id)
                                    if (!service.isLoggedInSuspend()) {
                                        backStack.replaceTop(Route.Login)
                                    }
                                }
                            }) { Text(stringResource(Res.string.remove_account)) }
                        }
                    },
                )
            }
    }
}

private const val STATUS_MESSAGE_MAX_BYTES = 255

internal fun PresenceMode.toPresence(): Presence = when (this) {
    PresenceMode.Online -> Presence.Online
    PresenceMode.Offline -> Presence.Offline
    PresenceMode.Unavailable -> Presence.Unavailable
}

@Composable
private fun RoomEntryContent(
    route: Route.Room,
    backStack: NavBackStack<NavKey>,
    onBack: () -> Unit,
    onRoomUnavailable: (String) -> Unit,
    onSelectRoom: (roomId: String, name: String) -> Unit,
    onRequestLocationPermissions: ((() -> Unit) -> Unit)?,
    onRequestVideoCallPermissions: ((() -> Unit) -> Unit)?,
    onRequestVoiceCallPermissions: ((() -> Unit) -> Unit)?,
    widgetTheme: String,
    languageTag: String,
) {
    val viewModel: RoomViewModel = koinViewModel(
        key = route.roomId,
        parameters = { parametersOf(route.roomId, route.name) }
    )
    RoomScreen(
        viewModel = viewModel,
        initialScrollToEventId = route.eventId,
        onBack = onBack,
        onRoomUnavailable = onRoomUnavailable,
        onOpenInfo = { backStack.add(Route.RoomInfo(route.roomId)) },
        onNavigateToRoom = { roomId, name -> onSelectRoom(roomId, name) },
        onNavigateToThread = { roomId, eventId, roomName, focusedEventId ->
            backStack.add(Route.Thread(roomId, eventId, roomName, focusedEventId))
        },
        onOpenDeveloperTools = { backStack.add(Route.DeveloperTools) },
        onCrashApp = ::crashApp,
        onRequestLocationPermissions = onRequestLocationPermissions,
        onStartCall = {
            onRequestVideoCallPermissions?.invoke {
                viewModel.startCall(
                    intent = CallIntent.StartCall,
                    theme = widgetTheme,
                    languageTag = languageTag,
                )
            } ?: viewModel.startCall(
                intent = CallIntent.StartCall,
                theme = widgetTheme,
                languageTag = languageTag,
            )
        },
        onStartVoiceCall = {
            onRequestVoiceCallPermissions?.invoke {
                viewModel.startVoiceCall(
                    languageTag = languageTag,
                    theme = widgetTheme
                )
            } ?: viewModel.startVoiceCall(
                languageTag = languageTag,
                theme = widgetTheme
            )
        },
        onJoinCall = { isAudio ->
            val requestPermissions =
                if (isAudio) onRequestVoiceCallPermissions else onRequestVideoCallPermissions
            requestPermissions?.invoke {
                viewModel.joinActiveCall(
                    isAudio = isAudio,
                    languageTag = languageTag,
                    theme = widgetTheme
                )
            } ?: viewModel.joinActiveCall(
                isAudio = isAudio,
                languageTag = languageTag,
                theme = widgetTheme
            )
        },
        onOpenForwardPicker = { roomId, eventIds ->
            backStack.add(Route.ForwardPicker(roomId, eventIds))
        }
    )
}
