package org.mlm.mages.ui.screens

import org.jetbrains.compose.resources.painterResource
import androidx.compose.animation.*
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import androidx.navigationevent.NavigationEventInfo
import androidx.navigationevent.compose.NavigationBackHandler
import androidx.navigationevent.compose.rememberNavigationEventState
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import org.mlm.mages.AttachmentKind
import org.mlm.mages.MatrixService
import org.mlm.mages.MessageEvent
import org.mlm.mages.ReplyPreviewKind
import org.mlm.mages.thumbKey
import org.mlm.mages.matrix.SendState
import org.mlm.mages.matrix.SeenByEntry
import org.mlm.mages.matrix.allowsMediaPreviews
import org.mlm.mages.platform.*
import org.mlm.mages.ui.components.AttachmentData
import org.mlm.mages.ui.components.AttachmentSourceKind
import org.mlm.mages.ui.components.toMagesAttachment
import androidx.compose.runtime.rememberCoroutineScope
import org.mlm.mages.ui.components.RoomUpgradeBanner
import org.mlm.mages.ui.components.attachment.AttachmentPicker
import org.mlm.mages.ui.components.attachment.AttachmentProgress
import org.mlm.mages.ui.components.composer.ActionBanner
import org.mlm.mages.ui.components.composer.ScheduleMessageSheet
import org.mlm.mages.ui.components.composer.EmoteSuggestion
import org.mlm.mages.ui.components.composer.MessageComposer
import org.mlm.mages.ui.components.core.*
import org.mlm.mages.ui.components.dialogs.ReportContentDialog
import org.mlm.mages.ui.components.location.TimelineLocationItem
import org.mlm.mages.ui.components.location.parseGeoUri
import org.mlm.mages.ui.components.message.MessageBubble
import org.mlm.mages.ui.components.message.MessageStatusLine
import org.jetbrains.compose.resources.pluralStringResource
import org.jetbrains.compose.resources.stringResource
import org.mlm.mages.ui.components.message.SystemMessageItem
import org.mlm.mages.ui.components.message.ReadReceiptAvatars
import org.mlm.mages.ui.components.core.FloatingTimelineDateChip
import org.mlm.mages.ui.components.location.*
import org.mlm.mages.ui.components.sheets.MemberActionsSheet
import org.mlm.mages.ui.ActionAvailabilityUi
import org.mlm.mages.ui.ScheduledMessage
import org.mlm.mages.ui.ActionPresentationUi
import org.mlm.mages.ui.MentionProfileUi
import org.koin.compose.koinInject
import org.mlm.mages.ui.components.snackbar.SnackbarManager
import org.mlm.mages.ui.components.sheets.*
import org.mlm.mages.ui.components.voice.VoicePreviewDialog
import org.mlm.mages.bookmarks.BookmarksStore
import org.mlm.mages.ui.components.wallpaper.WallpaperBackground
import org.mlm.mages.ui.displayPreview
import org.mlm.mages.ui.theme.Spacing
import org.mlm.mages.ui.theme.AppColors
import org.mlm.mages.ui.util.dragToScrollIfEnabled
import org.mlm.mages.ui.util.formatDate
import org.mlm.mages.ui.util.formatTime
import org.mlm.mages.ui.util.formatTimelineDate
import org.mlm.mages.ui.util.formatTypingText
import org.mlm.mages.ui.util.isSameMessageGroup
import org.mlm.mages.ui.util.rememberTopVisibleRoomEventTimestamp
import org.mlm.mages.ui.util.nearBottom
import org.mlm.mages.ui.util.showJumpButton
import org.mlm.mages.ui.util.nowMs
import org.mlm.mages.verification.VerificationCoordinator
import org.mlm.mages.wallpaper.WallpaperStore
import org.mlm.mages.ui.util.secondaryClick
import org.mlm.mages.ui.viewmodel.RoomViewModel
import mages.shared.generated.resources.*
import org.mlm.mages.ui.components.snackbar.snackbarHost
import org.mlm.mages.ui.components.snackbar.rememberErrorPoster
import io.github.mlmgames.settings.core.SettingsRepository
import io.github.vinceglb.filekit.dialogs.FileKitMode
import io.github.vinceglb.filekit.dialogs.FileKitType
import io.github.vinceglb.filekit.dialogs.compose.rememberFilePickerLauncher
import io.github.vinceglb.filekit.name
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.Instant
import kotlinx.datetime.TimeZone
import kotlinx.datetime.atStartOfDayIn
import kotlinx.datetime.plus
import kotlinx.datetime.toLocalDateTime
import org.mlm.mages.settings.AppSettings
import org.mlm.mages.settings.AutoMarkReadTrigger
import org.mlm.mages.settings.MessageDoubleTapAction
import org.mlm.mages.settings.MessageRightClickAction
import org.mlm.mages.settings.MessageSwipeAction
import org.mlm.mages.settings.ThreadUnreadIndicator
import org.mlm.mages.settings.parseMessageMenuOrder
import org.mlm.mages.settings.parseQuickReactions
import org.mlm.mages.ui.AttachmentUploadStage
import org.mlm.mages.ui.isEditableBy
import org.mlm.mages.ui.PinnedMessageUi
import org.mlm.mages.ui.RoomUiState
import org.mlm.mages.ui.components.message.MessageBubbleRenderContext
import org.mlm.mages.ui.components.message.MessageBubbleVariant
import org.mlm.mages.ui.components.message.toBubbleModel
import org.mlm.mages.ui.components.timeline.TimelineContent
import org.mlm.mages.ui.components.timeline.TimelineEventItem
import org.mlm.mages.ui.components.timeline.firstUnreadMessageIndex
import org.mlm.mages.ui.components.timeline.toTimelineContent
import org.mlm.mages.ui.components.viewer.AvatarViewerHost
import org.mlm.mages.ui.components.viewer.ImageViewerOverlay
import org.mlm.mages.ui.components.viewer.ImageViewerItem
import org.mlm.mages.ui.components.viewer.imageViewerItems
import org.mlm.mages.ui.components.viewer.isViewableImage
import org.mlm.mages.ui.components.viewer.loadImageForViewing
import org.mlm.mages.ui.components.viewer.rememberAvatarViewerState
import org.jetbrains.compose.resources.getString
import kotlin.math.abs

private enum class InitialRoomPosition { Pending, SeekingUnread, Positioned }

private data class ReturnPosition(val itemId: String, val index: Int, val offset: Int)

private val returnPositionSaver = listSaver<ReturnPosition?, Any>(
    save = { position -> position?.let { listOf(it.itemId, it.index, it.offset) }.orEmpty() },
    restore = { ReturnPosition(it[0] as String, it[1] as Int, it[2] as Int) },
)

@Suppress("NewApi")
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RoomScreen(
    viewModel: RoomViewModel,
    initialScrollToEventId: String? = null,
    onBack: () -> Unit,
    onRoomUnavailable: (String) -> Unit,
    onOpenInfo: () -> Unit,
    onNavigateToRoom: (roomId: String, name: String) -> Unit,
    onNavigateToThread: (roomId: String, eventId: String, roomName: String, focusedEventId: String?) -> Unit,
    onOpenDeveloperTools: () -> Unit,
    onCrashApp: () -> Unit,
    onRequestLocationPermissions: ((() -> Unit) -> Unit)? = null,
    onStartCall: () -> Unit,
    onStartVoiceCall: () -> Unit,
    onJoinCall: (isAudio: Boolean) -> Unit,
    onOpenForwardPicker: (sourceRoomId: String, eventIds: List<String>) -> Unit,
    isBubbleMode: Boolean = false,
) {
    val state by viewModel.state.collectAsState()
    val scope = rememberCoroutineScope()
    val selectionBackState = rememberNavigationEventState<NavigationEventInfo>(NavigationEventInfo.None)
    NavigationBackHandler(
        state = selectionBackState,
        isBackEnabled = state.isSelectionMode,
        onBackCompleted = viewModel::clearSelection,
    )
    val shareHandler = rememberShareHandler()
    var progressText by remember { mutableStateOf<String?>(null) }
    val snackbarManager: SnackbarManager = koinInject()
    val postError = rememberErrorPoster(snackbarManager)
    val copiedLabel = stringResource(Res.string.copied_to_clipboard)
    val shareFailedLabel = stringResource(Res.string.share_failed)
    val downloadFailedLabel = stringResource(Res.string.download_failed)
    val listState = rememberLazyListState()
    val settingsRepository: SettingsRepository<AppSettings> = koinInject()
    var persistedSettings by remember { mutableStateOf<AppSettings?>(null) }
    LaunchedEffect(settingsRepository) {
        settingsRepository.flow.collect { persistedSettings = it }
    }
    val settings = persistedSettings ?: AppSettings()
    val bookmarksStore: BookmarksStore = koinInject()
    val bookmarks by bookmarksStore.bookmarks.collectAsState()
    val wallpaperStore: WallpaperStore = koinInject()
    val globalWallpaper by wallpaperStore.wallpaper.collectAsState()
    val roomWallpapers by wallpaperStore.roomWallpapers.collectAsState()
    val wallpaper = roomWallpapers[state.roomId] ?: globalWallpaper

    val verification: VerificationCoordinator = koinInject()
    val verState by verification.state.collectAsState()

    LaunchedEffect(verState.sasFlowId, verState.sasPhase) {
        viewModel.refreshAllUsersVerified()
    }

    LaunchedEffect(state.roomId) {
        wallpaperStore.refresh()
    }

    val hasEditableLatest = remember(state.allEvents, state.myUserId) {
        state.allEvents.any { it.isEditableBy(state.myUserId) }
    }

    LaunchedEffect(Unit) { viewModel.refreshImagePacks() }

    var pendingJumpEventId by rememberSaveable(initialScrollToEventId) {
        mutableStateOf(initialScrollToEventId)
    }

    var initialPosition by rememberSaveable { mutableStateOf(InitialRoomPosition.Pending) }
    val seekingUnread = initialPosition == InitialRoomPosition.SeekingUnread
    val didInitialScroll = initialPosition == InitialRoomPosition.Positioned
    var seekUnreadAttempts by remember { mutableIntStateOf(0) }
    val openExternal = rememberFileOpener()
    val avatarViewer = rememberAvatarViewerState()

    val imagePicker = rememberFilePickerLauncher(
        mode = FileKitMode.Multiple(),
        type = FileKitType.Image
    ) { files ->
        scope.launch {
            files?.forEach {
                viewModel.attachFile(
                    it.toTransferItem().toMagesAttachment(AttachmentSourceKind.LocalPath)
                )
            }
        }
        viewModel.hideAttachmentPicker()
    }

    val videoPicker = rememberFilePickerLauncher(
        mode = FileKitMode.Multiple(),
        type = FileKitType.Video
    ) { files ->
        scope.launch {
            files?.forEach {
                viewModel.attachFile(
                    it.toTransferItem().toMagesAttachment(AttachmentSourceKind.LocalPath)
                )
            }
        }
        viewModel.hideAttachmentPicker()
    }

    val filePicker = rememberFilePickerLauncher(
        mode = FileKitMode.Multiple(),
        type = FileKitType.File()
    ) { files ->
        scope.launch {
            files?.forEach {
                viewModel.attachFile(
                    it.toTransferItem().toMagesAttachment(AttachmentSourceKind.LocalPath)
                )
            }
        }
        viewModel.hideAttachmentPicker()
    }

    val cameraPicker = rememberCameraPickerLauncher { file ->
        scope.launch {
            file?.let { viewModel.attachFile(it.toTransferItem().toMagesAttachment(AttachmentSourceKind.LocalPath)) }
        }
        viewModel.hideAttachmentPicker()
    }

    val stickerPicker = rememberFilePickerLauncher(
        mode = FileKitMode.Multiple(),
        type = FileKitType.File("tgs", "png", "apng", "jpg", "jpeg", "gif", "webp", "avif")
    ) { files ->
        scope.launch {
            files?.forEach { file ->
                val attachment = file.toTransferItem().toMagesAttachment(AttachmentSourceKind.LocalPath)
                val isTgs = file.name.endsWith(".tgs", ignoreCase = true)
                viewModel.attachSticker(
                    if (isTgs) attachment.copy(mimeType = "application/x-tgsticker") else attachment
                )
            }
        }
        viewModel.hideAttachmentPicker()
    }

    val clipboardHandler = rememberClipboardAttachmentHandler()

    // Check when picker opens (not constantly)
    var clipboardHasAttachment by remember { mutableStateOf(false) }

    LaunchedEffect(state.showAttachmentPicker) {
        if (state.showAttachmentPicker) {
            clipboardHasAttachment = clipboardHandler.hasAttachment()
        }
    }

    val autoPaginateRef = rememberUpdatedState(settings.autoBackPagination)
    val hasSnapshotRef = rememberUpdatedState(state.hasTimelineSnapshot)
    val eventsSizeRef = rememberUpdatedState(state.events.size)
    val hitStartRef = rememberUpdatedState(state.hitStart)
    val isPaginatingRef = rememberUpdatedState(state.isPaginatingBack)
    LaunchedEffect(listState) {
        snapshotFlow {
            val visible = listState.layoutInfo.visibleItemsInfo
            val topmost = visible.maxOfOrNull { it.index } ?: 0
            val total = listState.layoutInfo.totalItemsCount
            topmost to total
        }
            .distinctUntilChanged()
            .collect { (topmostIndex, total) ->
                val size = eventsSizeRef.value

                if (
                    autoPaginateRef.value &&
                    hasSnapshotRef.value &&
                    size > 0 &&
                    total > 0 &&
                    !hitStartRef.value &&
                    !isPaginatingRef.value &&
                    topmostIndex >= total - 1 - 5
                ) {
                    viewModel.paginateBack()
                }
            }
    }

    var isDragging by remember { mutableStateOf(false) }
    var scheduleExpanded by remember { mutableStateOf(true) }
    var pendingSchedule by remember { mutableStateOf<((Long, Boolean) -> Unit)?>(null) }
    var sheetEvent by remember { mutableStateOf<MessageEvent?>(null) }
    var openedImageKey by remember { mutableStateOf<String?>(null) }
    var openedImageItems by remember { mutableStateOf<List<ImageViewerItem>?>(null) }
    var jumpPickerDateMs by remember { mutableStateOf<Long?>(null) }

    var returnPosition by rememberSaveable(stateSaver = returnPositionSaver) {
        mutableStateOf<ReturnPosition?>(null)
    }


    val events = state.events
    val showCallTile = state.hasActiveCallForRoom && !state.isLocalCallActiveForRoom
    val roomScheduled = remember(state.scheduledMessages, state.roomId) {
        state.scheduledMessages.filter { it.roomId == state.roomId }
    }
    val timelineStartIndex = (if (showCallTile) 1 else 0) + (if (roomScheduled.isNotEmpty()) 1 else 0)

    val service: MatrixService = koinInject()
    val liveViewerItems = remember(state.allEvents, state.thumbByEvent) {
        imageViewerItems(state.allEvents) { event -> event.thumbKey?.let { state.thumbByEvent[it] } }
    }
    val viewerItems = openedImageItems ?: liveViewerItems
    val viewerStartIndex = viewerItems.indexOfFirst { it.event.itemId == openedImageKey }

    val todayLabel = stringResource(Res.string.timeline_date_today)
    val yesterdayLabel = stringResource(Res.string.timeline_date_yesterday)

    val topVisibleEventTimestamp = rememberTopVisibleRoomEventTimestamp(
        listState = listState,
        events = events,
        timelineStartIndex = timelineStartIndex,
    )

    val topVisibleDateLabel by remember(topVisibleEventTimestamp, todayLabel, yesterdayLabel) {
        derivedStateOf {
            topVisibleEventTimestamp?.let {
                formatTimelineDate(
                    timestampMs = it,
                    todayLabel = todayLabel,
                    yesterdayLabel = yesterdayLabel,
                )
            }
        }
    }

    var scrollDateLabel by remember { mutableStateOf<String?>(null) }
    var showScrollDateChip by remember { mutableStateOf(false) }

    LaunchedEffect(state.hasTimelineSnapshot, events.size) {
        if (!state.hasTimelineSnapshot || events.isEmpty()) {
            scrollDateLabel = null
            showScrollDateChip = false
        }
    }

    LaunchedEffect(topVisibleDateLabel) {
        if (topVisibleDateLabel != null) {
            scrollDateLabel = topVisibleDateLabel
        }
    }

    LaunchedEffect(
        listState.isScrollInProgress,
        topVisibleDateLabel,
        state.hasTimelineSnapshot,
        events.size,
        seekingUnread,
    ) {
        if (
            listState.isScrollInProgress &&
            !seekingUnread &&
            state.hasTimelineSnapshot &&
            events.isNotEmpty() &&
            topVisibleDateLabel != null
        ) {
            showScrollDateChip = true
        } else {
            delay(750)
            showScrollDateChip = false
        }
    }

    val eventsRef = rememberUpdatedState(events)
    val timelineStartIndexRef = rememberUpdatedState(timelineStartIndex)

    fun listIndexForEventIndex(eventIndex: Int): Int {
        val last = eventsRef.value.lastIndex
        if (last < 0) return 0
        return (last - eventIndex).coerceIn(0, last) + timelineStartIndexRef.value
    }
    fun lastListIndex(): Int = 0

    fun atNewest(): Boolean =
        listState.firstVisibleItemIndex < timelineStartIndex ||
            (listState.firstVisibleItemIndex == timelineStartIndex && listState.firstVisibleItemScrollOffset == 0)

    val showJumpButton by remember(listState, timelineStartIndex) {
        derivedStateOf { listState.showJumpButton(timelineStartIndex) }
    }

    val density = LocalDensity.current
    val nearBottomOffset = remember(density) { with(density) { 8.dp.roundToPx() } }

    val isNearBottom by remember(listState, events, nearBottomOffset, timelineStartIndex) {
        derivedStateOf {
            events.isNotEmpty() && listState.layoutInfo.visibleItemsInfo.isNotEmpty() &&
                listState.nearBottom(timelineStartIndex, nearBottomOffset)
        }
    }
    val pinnedEventIdSet = remember(state.pinnedEventIds) { state.pinnedEventIds.toSet() }

    val lastOutgoingIndex = remember(events, state.myUserId) {
        if (state.myUserId == null) -1
        else events.indexOfLast { it.sender == state.myUserId && it.toTimelineContent() is TimelineContent.Bubble }
    }

    val readBoundary = remember(state.allEvents, state.lastReadEventId) {
        state.lastReadEventId?.let { id -> state.allEvents.indexOfLast { it.eventId == id } } ?: -1
    }
    val firstUnreadIndex = remember(events, state.allEvents, readBoundary, state.lastReadTs, state.myUserId) {
        firstUnreadMessageIndex(events, state.allEvents, readBoundary, state.lastReadTs, state.myUserId)
    }
    val firstUnreadEventId = firstUnreadIndex?.let { events[it].eventId }
    var retainedUnreadEventId by remember(viewModel) { mutableStateOf<String?>(null) }
    val dividerEventId = remember(events, firstUnreadEventId, retainedUnreadEventId) {
        retainedUnreadEventId?.takeIf { id -> events.any { it.eventId == id } } ?: firstUnreadEventId
    }
    val dividerEventIdRef = rememberUpdatedState(dividerEventId)
    var manualReadCount by remember(viewModel) { mutableIntStateOf(0) }

    val openAtUnread = settings.openAtUnread
    val hasReadMarker = state.lastReadEventId != null || state.lastReadTs != null
    val firstTimestamp = events.firstOrNull()?.timestampMs
    val readTimestamp = state.lastReadTs
    val needsUnreadSeek = readBoundary < 0 && !state.hitStart &&
        firstTimestamp != null && readTimestamp != null && firstTimestamp > readTimestamp

    LaunchedEffect(
        state.hasTimelineSnapshot, events.size, pendingJumpEventId, state.hasLoadedLastRead,
        openAtUnread, hasReadMarker, firstUnreadIndex, needsUnreadSeek, initialPosition,
        state.isPaginatingBack, persistedSettings != null, state.identityKnown,
    ) {
        if (initialPosition == InitialRoomPosition.Positioned) return@LaunchedEffect
        if (!state.hasTimelineSnapshot || !state.identityKnown || events.isEmpty() || persistedSettings == null) {
            return@LaunchedEffect
        }
        if (!state.hasLoadedLastRead) return@LaunchedEffect
        if (pendingJumpEventId != null) {
            if (seekingUnread) initialPosition = InitialRoomPosition.Positioned
            return@LaunchedEffect
        }
        if (!openAtUnread || !atNewest() || !hasReadMarker) {
            initialPosition = InitialRoomPosition.Positioned
            return@LaunchedEffect
        }
        if (needsUnreadSeek && seekUnreadAttempts < 30) {
            initialPosition = InitialRoomPosition.SeekingUnread
            if (!state.isPaginatingBack) {
                seekUnreadAttempts++
                viewModel.paginateBack()
            }
            return@LaunchedEffect
        }
        val target = if (needsUnreadSeek) 0 else firstUnreadIndex
        if (target != null) listState.scrollToItem(listIndexForEventIndex(target))
        initialPosition = InitialRoomPosition.Positioned
    }
    LaunchedEffect(Unit) {
        viewModel.events.collect { event ->
            when (event) {
                is RoomViewModel.Event.ShowError -> {
                    progressText = null
                    postError(event.message)
                }

                is RoomViewModel.Event.ShowSuccess -> {
                    progressText = null
                    snackbarManager.show(event.message)
                }

                is RoomViewModel.Event.NavigateToThread -> {
                    onNavigateToThread(event.roomId, event.eventId, event.roomName, event.focusedEventId)
                }

                is RoomViewModel.Event.NavigateToRoom -> {
                    onNavigateToRoom(event.roomId, event.name)
                }

                is RoomViewModel.Event.NavigateBack -> {
                    onBack()
                }

                is RoomViewModel.Event.NavigateToDeveloperTools -> {
                    onOpenDeveloperTools()
                }

                is RoomViewModel.Event.CrashApp -> {
                    onCrashApp()
                }

                is RoomViewModel.Event.RoomUnavailable -> {
                    onRoomUnavailable(event.roomId)
                }

                is RoomViewModel.Event.ShareMessage -> {
                    when (shareHandler(
                        ShareContent(
                            text = event.text,
                            filePath = event.filePath,
                            mimeType = event.mimeType
                        )
                    )) {
                        ShareOutcome.Shared -> Unit
                        ShareOutcome.Copied -> snackbarManager.show(copiedLabel)
                        ShareOutcome.Failed -> snackbarManager.showError(shareFailedLabel)
                    }
                }

                is RoomViewModel.Event.JumpToEvent -> {
                    pendingJumpEventId = event.eventId
                }

                is RoomViewModel.Event.JumpToEventScrolled -> {
                    listState.scrollToItem(listIndexForEventIndex(event.eventIndex))
                    initialPosition = InitialRoomPosition.Positioned
                }

                RoomViewModel.Event.JumpSeekEnded -> {
                    pendingJumpEventId = null
                }

                is RoomViewModel.Event.ShareContentEvent -> {
                    progressText = null
                    when (shareHandler(event.content)) {
                        ShareOutcome.Shared -> Unit
                        ShareOutcome.Copied -> snackbarManager.show(copiedLabel)
                        ShareOutcome.Failed -> snackbarManager.showError(shareFailedLabel)
                    }
                }

                is RoomViewModel.Event.OpenForwardPicker -> {
                    onOpenForwardPicker(event.sourceRoomId, event.eventIds)
                }

                is RoomViewModel.Event.ShowProgress -> {
                    progressText = "${event.label} ${event.current}/${event.total}"
                }
            }
        }
    }

    val seekingJump = state.seekingEventId != null || state.seekingDate
    val markReadTrigger = settings.autoMarkReadTrigger
    val lifecycleOwner = LocalLifecycleOwner.current
    val lifecycleState by lifecycleOwner.lifecycle.currentStateAsState()
    val windowFocused = LocalWindowInfo.current.isWindowFocused
    val canAutoMarkRead = windowFocused && lifecycleState == Lifecycle.State.RESUMED
    LaunchedEffect(
        viewModel, listState, initialPosition, canAutoMarkRead, markReadTrigger, pendingJumpEventId, seekingJump,
    ) {
        if (markReadTrigger != AutoMarkReadTrigger.WhileOpen || !canAutoMarkRead ||
            initialPosition != InitialRoomPosition.Positioned || seekingJump || pendingJumpEventId != null
        ) return@LaunchedEffect
        snapshotFlow {
            val latest = eventsRef.value.lastOrNull() ?: return@snapshotFlow null
            if (listState.isScrollInProgress || listState.canScrollBackward ||
                listState.layoutInfo.visibleItemsInfo.none { it.key == latest.itemId }
            ) return@snapshotFlow null
            latest.eventId.takeIf { it.isNotBlank() }
        }.collectLatest { eventId ->
            if (eventId == null) return@collectLatest
            val beforeDelay = manualReadCount
            delay(150)
            if (manualReadCount != beforeDelay) return@collectLatest
            retainedUnreadEventId = dividerEventIdRef.value
            viewModel.markRoomSeen()
        }
    }

    DisposableEffect(lifecycleOwner, state.roomId) {
        var reported = false
        fun report(visible: Boolean) {
            if (reported == visible) return
            reported = visible
            Notifier.setRoomVisible(state.roomId, visible)
        }
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> report(true)
                Lifecycle.Event.ON_STOP, Lifecycle.Event.ON_DESTROY -> report(false)
                else -> Unit
            }
        }
        report(lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED))
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            report(false)
        }
    }
    LaunchedEffect(viewModel, lifecycleState) {
        if (lifecycleState == Lifecycle.State.RESUMED) viewModel.onRoomOpened()
    }

    if (markReadTrigger == AutoMarkReadTrigger.OnRoomClose) {
        LifecycleStartEffect(viewModel) {
            onStopOrDispose { viewModel.markRoomSeen() }
        }
    }

    val shouldFollowNewest = didInitialScroll && isNearBottom && events.isNotEmpty() &&
        !seekingUnread && !seekingJump
    LaunchedEffect(events.size, events.lastOrNull()?.itemId, seekingJump) {
        if (shouldFollowNewest) listState.requestScrollToItem(lastListIndex())
    }

    LaunchedEffect(pendingJumpEventId) {
        val target = pendingJumpEventId ?: return@LaunchedEffect
        viewModel.seekEvent(target)
    }

    val headerNames = remember(state.allEvents) {
        state.allEvents.asReversed()
            .associate { event -> event.sender to (event.senderDisplayName ?: event.sender) }
    }
    val roomLabel = stringResource(Res.string.room)

    Scaffold(
        containerColor = MaterialTheme.colorScheme.surfaceContainer,
        contentWindowInsets = WindowInsets.safeDrawing.only(WindowInsetsSides.Top),
        topBar = {
            Column {
                when {
                    state.isSelectionMode -> SelectionTopBar(
                        selectedCount = state.selectedEventIds.size,
                        onClearSelection = viewModel::clearSelection,
                        onSelectAll = viewModel::selectAllVisible
                    )

                    isBubbleMode -> BubbleTopBar(
                        roomName = state.roomName,
                        avatarUrl = state.roomAvatarUrl,
                        isVerified = state.allUsersVerified,
                        isSyncing = state.isCatchingUp && state.hasTimelineSnapshot,
                        onBack = onBack,
                    )

                    else -> RoomTopBar(
                        roomName = state.roomName,
                        roomId = state.roomId,
                        avatarUrl = state.roomAvatarUrl,
                        isVerified = state.allUsersVerified,
                        typingNames = state.typingNames,
                        isSyncing = state.isCatchingUp && state.hasTimelineSnapshot,
                        hasActiveCall = state.hasActiveCallForRoom,
                        activeCallIsAudio = state.activeCallIsAudioForRoom,
                        isDm = state.isDm,
                        memberCount = state.memberCount,
                        voiceCallAction = state.voiceCallAction,
                        videoCallAction = state.videoCallAction,
                        onBack = onBack,
                        onOpenInfo = onOpenInfo,
                        onOpenSearch = viewModel::showRoomSearch,
                        onStartCall = onStartCall,
                        onStartVoiceCall = onStartVoiceCall,
                        onJoinCall = onJoinCall,
                    )
                }

                if (state.pinnedMessages.isNotEmpty()) {
                    PinnedMessageBanner(
                        pinnedMessages = state.pinnedMessages,
                        onViewAll = viewModel::showPinnedMessagesSheet,
                        onEventClick = { eventId -> viewModel.jumpToEvent(eventId) },
                    )
                }

                AnimatedVisibility(visible = state.isOffline) {
                    Surface(
                        color = MaterialTheme.colorScheme.errorContainer,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            stringResource(Res.string.offline_queued),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onErrorContainer,
                            modifier = Modifier.padding(vertical = 4.dp, horizontal = Spacing.lg)
                        )
                    }
                }

                RoomUpgradeBanner(
                    successor = state.successor,
                    predecessor = state.predecessor,
                    onNavigateToRoom = { id -> onNavigateToRoom(id, roomLabel) }
                )

                if (state.liveLocationShares.values.any { it.isLive }) {
                    LiveLocationBanner(
                        shares = state.liveLocationShares,
                        avatarPathByUserId = state.avatarByUserId,
                        displayNameByUserId = headerNames,
                        myUserId = state.myUserId,
                        onViewAll = viewModel::showLiveLocationMap,
                        onStopSharing = if (viewModel.isCurrentlySharingLocation) viewModel::stopLiveLocation else null,
                    )
                }
            }
        },
        bottomBar = {
            Column {
                if (progressText != null) {
                    Surface(color = MaterialTheme.colorScheme.surfaceContainer) {
                        Text(
                            text = progressText!!,
                            modifier = Modifier.padding(12.dp),
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                }

                if (state.isSelectionMode) {
                    SelectionBottomBar(
                        onShare = viewModel::shareSelected,
                        onForward = viewModel::forwardSelected,
                        onDelete = viewModel::deleteSelected,
                    )
                } else {
                    RoomBottomBar(
                        state = state,
                        onSetInput = viewModel::setInput,
                        onSend = {
                            when {
                                state.editing != null -> viewModel.confirmEdit()
                                state.editingScheduled != null -> viewModel.confirmScheduledEdit()
                                else -> viewModel.send()
                            }
                        },
                        onSendLater = viewModel::sendDelayed,
                        canOpenSendLater = viewModel::checkSendLaterSupport,
                        onCancelReply = viewModel::cancelReply,
                        onCancelEdit = viewModel::cancelEdit,
                        onAttach = viewModel::showAttachmentPicker,
                        onCancelUpload = viewModel::cancelAttachmentUpload,
                        onRemoveAttachment = viewModel::removeAttachment,
                        clipboardHandler = clipboardHandler,
                        onAttachmentPasted = { viewModel.attachFile(it) },
                        enterSendsMessage = settings.enterSendsMessage,
                        enableSlashCommands = settings.enableSlashCommands,
                        developerMode = settings.developerMode,
                        composerMaxLines = settings.composerMaxLines,
                        composerMaxLinesUnfocused = settings.composerMaxLinesUnfocused,
                        canEditLatest = settings.editLatestWithUpArrow && state.editing == null && hasEditableLatest,
                        showSendLaterButton = settings.showSendLaterButton,
                        onEditLatest = viewModel::startEditLatestEditable,
                        onStartVoiceRecording = viewModel::startVoiceRecording,
                        onCancelVoiceRecording = viewModel::cancelVoiceRecording,
                        onVoiceRecordingComplete = viewModel::onVoiceRecordingComplete,
                        emoteSuggestions = viewModel.emoteSuggestions,
                        resolveEmotePreview = { thumbnail, mxc, mime, full ->
                            viewModel.packImagePreview(thumbnail, mxc, mime, full)
                        },
                    )
                }
            }
        },
        floatingActionButton = {
            AnimatedVisibility(
                visible = events.isNotEmpty() && showJumpButton,
                enter = scaleIn() + fadeIn(),
                exit = scaleOut() + fadeOut()
            ) {
                val position = returnPosition
                val isReturnMode = position != null

                Column(
                    horizontalAlignment = Alignment.End,
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    if (!isReturnMode && firstUnreadIndex != null) {
                        val unreadListIndex = listIndexForEventIndex(firstUnreadIndex)
                        val firstVisible = listState.firstVisibleItemIndex
                        val isAtUnread = firstVisible in (unreadListIndex - 2)..(unreadListIndex + 2)

                        if (!isAtUnread) {
                            SmallFloatingActionButton(
                                onClick = {
                                    scope.launch {
                                        listState.animateScrollToItem(
                                            index = unreadListIndex,
                                            scrollOffset = -80
                                        )
                                    }
                                },
                                containerColor = MaterialTheme.colorScheme.secondaryContainer,
                                contentColor = MaterialTheme.colorScheme.onSecondaryContainer
                            ) {
                                Icon(
                                    painterResource(Res.drawable.ic_mark_chat_unread),
                                    contentDescription = stringResource(Res.string.jump_to_unread)
                                )
                            }
                        }
                    }

                    ExtendedFloatingActionButton(
                        onClick = {
                            scope.launch {
                                if (position != null) {
                                    val index = eventsRef.value.indexOfLast { it.itemId == position.itemId }
                                    val target = if (index >= 0) listIndexForEventIndex(index)
                                    else position.index.coerceAtMost((listState.layoutInfo.totalItemsCount - 1).coerceAtLeast(0))
                                    listState.animateScrollToItem(target, position.offset)
                                    returnPosition = null
                                } else {
                                    listState.animateScrollToItem(lastListIndex().coerceAtLeast(0))
                                }
                            }
                        },
                        containerColor = MaterialTheme.colorScheme.primaryContainer,
                        contentColor = MaterialTheme.colorScheme.onPrimaryContainer
                    ) {
                        Icon(
                            if (isReturnMode) painterResource(Res.drawable.ic_keyboard_arrow_up) else painterResource(Res.drawable.ic_keyboard_arrow_down),
                            stringResource(if (isReturnMode) Res.string.return_to_position else Res.string.scroll_to_bottom)
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(stringResource(if (isReturnMode) Res.string.return_to_position else Res.string.jump_to_bottom))
                    }
                }
            }
        },
    ) { innerPadding ->

        // File Drop Zone
        Box(
            modifier = Modifier
                .fillMaxSize()
                .screenContentSurface(innerPadding, ScreenCardShape)
                .consumeWindowInsets(innerPadding)
                .fileDrop(
                    enabled = true,
                    onDragEnter = { isDragging = true },
                    onDragExit = {
                        isDragging = false
                    },
                    onDrop = { items ->
                        isDragging = false
                        items.firstOrNull()?.let { item ->
                            try {
                                viewModel.attachFile(item.toMagesAttachment(AttachmentSourceKind.LocalPath))
                            } catch (e: Exception) {
                                e.printStackTrace()
                            }
                        }
                    }
                )
        ) {
            Column(
                modifier = Modifier.fillMaxSize()
            ) {
                // Message list. Gated on identity + persisted settings as well
                // as the timeline snapshot so sender names/avatars never paint
                // with default isDm/visibility flags while those load.
                Box(modifier = Modifier.weight(1f)) {
                    WallpaperBackground(wallpaper)
                    val listSettings = persistedSettings
                    if (!state.hasTimelineSnapshot || !state.identityKnown || listSettings == null) {
                        Box(
                            modifier = Modifier.fillMaxSize(),
                            contentAlignment = Alignment.Center
                        ) {
                            CircularWavyProgressIndicator()
                        }
                    } else {
                        LazyColumn(
                            state = listState,
                            modifier = Modifier
                                .fillMaxSize()
                                .dragToScrollIfEnabled(listState, reverse = true),
                            contentPadding = PaddingValues(vertical = 8.dp),
                            reverseLayout = true
                        ) {
                            if (showCallTile) {
                                item(key = "active_call_tile") {
                                    ActiveCallTile(
                                        participantCount = state.callParticipantsForRoom.size,
                                        onJoin = { onJoinCall(state.activeCallIsAudioForRoom == true) }
                                    )
                                }
                            }

                            if (roomScheduled.isNotEmpty()) {
                                item(key = "send_later_section") {
                                    Column(
                                        modifier = Modifier.fillMaxWidth().animateContentSize(),
                                        horizontalAlignment = Alignment.CenterHorizontally,
                                    ) {
                                        val arrowRotation by animateFloatAsState(
                                            targetValue = if (scheduleExpanded) 180f else 0f,
                                            animationSpec = tween(250),
                                        )
                                        Button(
                                            onClick = { scheduleExpanded = !scheduleExpanded },
                                            shape = RoundedCornerShape(50),
                                            colors = ButtonDefaults.buttonColors(
                                                containerColor = MaterialTheme.colorScheme.secondaryContainer,
                                                contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                                            ),
                                            contentPadding = PaddingValues(horizontal = Spacing.lg, vertical = Spacing.sm),
                                        ) {
                                            Text(stringResource(Res.string.send_later))
                                            Spacer(Modifier.width(Spacing.sm))
                                            Icon(
                                                painterResource(Res.drawable.ic_keyboard_arrow_down),
                                                contentDescription = null,
                                                modifier = Modifier.size(18.dp).rotate(arrowRotation),
                                            )
                                        }
                                        AnimatedVisibility(visible = scheduleExpanded) {
                                            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                                roomScheduled.forEach { scheduled ->
                                                    key(scheduled.delayId) {
                                                        ScheduledMessageBubble(
                                                            scheduled = scheduled,
                                                            onSendNow = { viewModel.sendScheduledNow(scheduled) },
                                                            onEdit = { viewModel.editScheduled(scheduled) },
                                                            onDelete = { viewModel.cancelScheduled(scheduled.delayId) },
                                                            onReschedule = { delayMs, cancelOnReply ->
                                                                viewModel.rescheduleScheduled(scheduled, delayMs, cancelOnReply)
                                                            },
                                                        )
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }
                            }

                            if (events.isEmpty()) {
                                item(key = "empty_state") {
                                    Box(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(vertical = 64.dp),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        EmptyState(
                                            icon = painterResource(Res.drawable.ic_chat_bubble),
                                            title = stringResource(Res.string.no_messages_yet),
                                            subtitle = stringResource(Res.string.send_message_to_start)
                                        )
                                    }
                                }
                            } else {
                                items(
                                    count = events.size,
                                    key = { i -> events[events.lastIndex - i].itemId }
                                ) { dslIndex ->
                                    val eventIndex = events.lastIndex - dslIndex
                                    val event = events[eventIndex]
                                    val isUnreadBoundary = event.eventId == dividerEventId
                                    val content = event.toTimelineContent()
                                    if (isUnreadBoundary && content is TimelineContent.Location) UnreadDivider()
                                    TimelineEventItem(
                                        item = content,
                                        bubble = { bubbleItem ->
                                            MessageItem(
                                                event = bubbleItem.event,
                                                index = eventIndex,
                                                events = events,
                                                state = state,
                                                pinnedEventIdSet = pinnedEventIdSet,
                                                isLastOutgoing = eventIndex == lastOutgoingIndex,
                                                isUnreadBoundary = isUnreadBoundary,
                                                onLongPress = {
                                                    sheetEvent = bubbleItem.event
                                                    viewModel.showMessageActions(bubbleItem.event)
                                                },
                                                onDateClick = { jumpPickerDateMs = bubbleItem.event.timestampMs },
                                                onReply = { viewModel.startReply(bubbleItem.event) },
                                                onOpenActions = {
                                                    sheetEvent = bubbleItem.event
                                                    viewModel.showMessageActions(bubbleItem.event)
                                                },
                                                onReact = { emoji ->
                                                    if (state.sendReactionAction.isEnabled) {
                                                        viewModel.react(bubbleItem.event, emoji)
                                                    }
                                                },
                                                onScheduleVote = { optionId ->
                                                    pendingSchedule = { delayMs, cancelOnReply ->
                                                        viewModel.schedulePollVote(
                                                            bubbleItem.event.eventId,
                                                            optionId,
                                                            delayMs,
                                                            cancelOnReply,
                                                        )
                                                    }
                                                },
                                                onScheduleEndPoll = {
                                                    pendingSchedule = { delayMs, cancelOnReply ->
                                                        viewModel.schedulePollEnd(
                                                            bubbleItem.event.eventId,
                                                            delayMs,
                                                            cancelOnReply,
                                                        )
                                                    }
                                                },
                                                onOpenAttachment = {
                                                    val event = bubbleItem.event
                                                    if (state.isSelectionMode) {
                                                        viewModel.toggleSelected(event.eventId)
                                                    } else if (event.isViewableImage()) {
                                                        openedImageItems = imageViewerItems(state.allEvents) { e -> e.thumbKey?.let { state.thumbByEvent[it] } }
                                                        openedImageKey = event.itemId
                                                    } else {
                                                        viewModel.openAttachment(event) { path, mime ->
                                                            openExternal(path, mime)
                                                        }
                                                    }
                                                },
                                                onOpenThread = { viewModel.openThread(bubbleItem.event) },
                                                onSaveReturnPosition = {
                                                    val index = listState.firstVisibleItemIndex
                                                    val item = listState.layoutInfo.visibleItemsInfo.firstOrNull { it.index == index }
                                                    returnPosition = ReturnPosition(
                                                        item?.key as? String ?: "",
                                                        index,
                                                        listState.firstVisibleItemScrollOffset,
                                                    )
                                                },
                                                previewBlocked = !settings.mediaPreviews.allowsMediaPreviews(state.isDm),
                                                highlightedEventId = state.highlightedEventId,
                                                viewModel = viewModel,
                                                showMessageAvatars = listSettings.showMessageAvatars,
                                                showUsernameInDms = listSettings.showUsernameInDms,
                                                showSenderRole = listSettings.showSenderRole,
                                                showReadReceiptAvatars = listSettings.showReadReceiptAvatars,
                                                enableBubbleAnimations = listSettings.bubbleAnimations && !settings.reduceMotion,
                                                showReactionAvatars = listSettings.showReactionAvatars,
                                                showThreadReplyCount = listSettings.showThreadReplyCount,
                                                threadUnreadIndicator = listSettings.threadUnreadIndicator,
                                                swipeRightAction = listSettings.messageSwipeRightAction,
                                                swipeLeftAction = listSettings.messageSwipeLeftAction,
                                                doubleTapAction = listSettings.messageDoubleTapAction,
                                                doubleTapReaction = listSettings.messageDoubleTapReaction,
                                                rightClickAction = listSettings.messageRightClickAction
                                            )
                                        },
                                        staticLocation = { locItem ->
                                            val coords = locItem.event.liveLocation?.geoUri?.let { parseGeoUri(it) }
                                            LaunchedEffect(locItem.event.reactions) {
                                                viewModel.ensureReactionImages(locItem.event.reactions)
                                            }
                                            TimelineLocationItem(
                                                item = locItem,
                                                onClick = {
                                                    if (state.isSelectionMode) {
                                                        viewModel.toggleSelected(locItem.event.eventId)
                                                    } else {
                                                        coords?.let { (lat, lon) ->
                                                            viewModel.showStaticLocationViewer(lat, lon)
                                                        }
                                                    }
                                                },
                                                onLongClick = {
                                                    if (state.isSelectionMode) {
                                                        viewModel.toggleSelected(locItem.event.eventId)
                                                    } else {
                                                        sheetEvent = locItem.event
                                                        viewModel.showMessageActions(locItem.event)
                                                    }
                                                },
                                                senderDisplayName = locItem.event.senderDisplayName,
                                                senderAvatarPath = state.avatarByUserId[locItem.event.sender],
                                                avatarPathsByUserId = state.avatarByUserId,
                                                imagePaths = state.reactionImagePathByMxc,
                                                shortcodes = viewModel.reactionShortcodes,
                                                showAvatars = listSettings.showReactionAvatars,
                                                onReact = { emoji ->
                                                    if (state.sendReactionAction.isEnabled) {
                                                        viewModel.react(locItem.event, emoji)
                                                    }
                                                },
                                            )
                                        },
                                        liveLocation = { locItem ->
                                            LaunchedEffect(locItem.event.reactions) {
                                                viewModel.ensureReactionImages(locItem.event.reactions)
                                            }
                                            val activeShare = state.liveLocationShares[locItem.event.sender]
                                            val belongsToActiveSession = locItem.event.liveLocation?.beaconInfoEventId?.let { beaconId ->
                                                beaconId.isNotEmpty() && beaconId == activeShare?.beaconInfoEventId
                                            } == true
                                            TimelineLocationItem(
                                                item = locItem,
                                                isLive = belongsToActiveSession && activeShare?.isLive == true,
                                                isOwnActiveShare = locItem.event.sender == state.myUserId && belongsToActiveSession && activeShare?.isLive == true,
                                                onClick = {
                                                    if (state.isSelectionMode) {
                                                        viewModel.toggleSelected(locItem.event.eventId)
                                                    } else {
                                                        viewModel.showLiveLocationMap()
                                                    }
                                                },
                                                onLongClick = {
                                                    if (state.isSelectionMode) {
                                                        viewModel.toggleSelected(locItem.event.eventId)
                                                    } else {
                                                        sheetEvent = locItem.event
                                                        viewModel.showMessageActions(locItem.event)
                                                    }
                                                },
                                                onStopLiveLocation = if (locItem.event.sender == state.myUserId) viewModel::stopLiveLocation else null,
                                                senderDisplayName = locItem.event.senderDisplayName,
                                                senderAvatarPath = state.avatarByUserId[locItem.event.sender],
                                                avatarPathsByUserId = state.avatarByUserId,
                                                imagePaths = state.reactionImagePathByMxc,
                                                shortcodes = viewModel.reactionShortcodes,
                                                showAvatars = listSettings.showReactionAvatars,
                                                onReact = { emoji ->
                                                    if (state.sendReactionAction.isEnabled) {
                                                        viewModel.react(locItem.event, emoji)
                                                    }
                                                },
                                            )
                                        },
                                    )
                                }
                            }

                            if (!state.hitStart) {
                                item(key = "load_earlier") {
                                    LoadEarlierButton(
                                        isLoading = state.isPaginatingBack,
                                        onClick = viewModel::paginateBack
                                    )
                                }
                            } else {
                                item(key = "start_of_conversation") {
                                    StartOfConversationChip()
                                }
                            }
                        }

                        if (seekingUnread || state.seekingEventId != null || state.seekingDate) {
                            Surface(
                                modifier = Modifier
                                    .align(Alignment.TopStart)
                                    .padding(top = 12.dp, start = 12.dp),
                                shape = RoundedCornerShape(999.dp),
                                tonalElevation = 3.dp,
                                shadowElevation = 2.dp
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    CircularWavyProgressIndicator(
                                        modifier = Modifier.size(16.dp),
                                    )
                                    Text(
                                        text = stringResource(
                                            when {
                                                seekingUnread -> Res.string.loading_unread
                                                state.seekingDate -> Res.string.loading_jump_to_date
                                                else -> Res.string.loading_pinned
                                            }
                                        ),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                        }

                        FloatingTimelineDateChip(
                            text = scrollDateLabel.orEmpty(),
                            visible = settings.floatingDate && showScrollDateChip && scrollDateLabel != null,
                            modifier = Modifier
                                .align(Alignment.TopCenter)
                                .padding(top = 12.dp),
                            onClick = { jumpPickerDateMs = topVisibleEventTimestamp ?: nowMs() },
                        )
                    }
                }
            }

            // Drag overlay
            if (isDragging) {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.primaryContainer
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Surface(
                            color = MaterialTheme.colorScheme.primaryContainer,
                            shape = RoundedCornerShape(16.dp)
                        ) {
                            Text(
                                text = stringResource(Res.string.drop_file_to_send),
                                modifier = Modifier.padding(24.dp),
                                style = MaterialTheme.typography.titleMedium,
                                color = MaterialTheme.colorScheme.onPrimaryContainer
                            )
                        }
                    }
                }
            }
        }
    }

    //  Sheets & Dialogs

    if (state.showAttachmentPicker) {
        AttachmentPicker(
            onPickImage = { imagePicker.launch() },
            onPickVideo = { videoPicker.launch() },
            onPickFile = { filePicker.launch() },
            onCamera = { cameraPicker?.launch() },
            onPasteFromClipboard = if (clipboardHasAttachment) {
                {
                    scope.launch {
                        clipboardHandler.getAttachments().forEach { item ->
                            viewModel.attachFile(item.toMagesAttachment(AttachmentSourceKind.LocalPath))
                        }
                    }
                }
            } else null,
            onDismiss = viewModel::hideAttachmentPicker,
            onCreatePoll = viewModel::showPollCreator,
            onShareLocation = viewModel::showLiveLocation,
            onShareStaticLocation = viewModel::showShareLocation,
            onPickSticker = { stickerPicker.launch() },
            onPickStickerPack = viewModel::showStickerPicker
        )
    }

    if (state.showStickerPicker) {
        StickerPickerSheet(
            packs = state.imagePacks,
            isLoading = state.isLoadingImagePacks,
            isEncryptedRoom = state.isRoomEncrypted,
            packIdsBeingUpdated = state.packIdsBeingUpdated,
            discoveredPacks = state.discoveredPacks,
            isDiscoveringPacks = state.isDiscoveringPacks,
            requestPreview = { thumbnail, mxc, mime, full ->
                viewModel.packImagePreview(thumbnail, mxc, mime, full)
            },
            onSelect = viewModel::sendPackSticker,
            onSetPackEnabled = viewModel::setPackEnabled,
            onDiscover = viewModel::discoverPacks,
            onRefreshDiscovery = viewModel::refreshDiscoveredPacks,
            onDismiss = viewModel::hideStickerPicker
        )
    }

    if (state.showPollCreator) {
        val editingPoll = state.editingPoll?.pollData
        PollCreatorSheet(
            onCreatePoll = viewModel::sendPoll,
            onSchedulePoll = viewModel::schedulePoll,
            onDismiss = viewModel::hidePollCreator,
            isEditing = editingPoll != null,
            initialQuestion = editingPoll?.question ?: "",
            initialAnswers = editingPoll?.options?.map { it.text } ?: emptyList(),
            initialMaxSelections = editingPoll?.maxSelections?.toInt() ?: 1,
        )
    }

    if (state.showLiveLocation) {
        LiveLocationSheet(
            isCurrentlySharing = viewModel.isCurrentlySharingLocation,
            isLoading = state.isLiveLocationLoading,
            errorMessage = state.liveLocationError,
            onStartSharing = { durationMinutes ->
                onRequestLocationPermissions?.invoke {
                    viewModel.startLiveLocation(durationMinutes)
                } ?: viewModel.startLiveLocation(durationMinutes)
            },
            onStopSharing = viewModel::stopLiveLocation,
            onDismiss = viewModel::hideLiveLocation
        )
    }

    if (state.showShareLocation) {
        LiveLocationMapViewer(
            shares = state.liveLocationShares,
            avatarPathByUserId = state.avatarByUserId,
            displayNameByUserId = state.allEvents.asReversed()
                .associate { it.sender to (it.senderDisplayName ?: it.sender) },
            onDismiss = viewModel::hideShareLocation,
            mode = LocationViewerMode.PickStatic,
            onSendPickedLocation = { lat, lon -> viewModel.sendStaticLocation(lat, lon) },
            onSchedulePickedLocation = { lat, lon ->
                pendingSchedule = { delayMs, cancelOnReply ->
                    viewModel.scheduleLocation("geo:$lat,$lon", "Location", delayMs, cancelOnReply)
                }
            },
            isSending = state.isSendingShareLocation,
            initialLat = state.shareLocationInitialLat,
            initialLon = state.shareLocationInitialLon,
        )
    }

    if (state.showLiveLocationMap) {
        LiveLocationMapViewer(
            shares = state.liveLocationShares,
            avatarPathByUserId = state.avatarByUserId,
            displayNameByUserId = state.allEvents.asReversed()
                .associate { it.sender to (it.senderDisplayName ?: it.sender) },
            onDismiss = viewModel::hideLiveLocationMap,
            isCurrentlySharing = viewModel.isCurrentlySharingLocation,
            onStopSharing = if (viewModel.isCurrentlySharingLocation) viewModel::stopLiveLocation else null,
        )
    }

    if (state.showStaticLocationViewer) {
        LiveLocationMapViewer(
            shares = state.liveLocationShares,
            avatarPathByUserId = state.avatarByUserId,
            displayNameByUserId = state.allEvents.asReversed()
                .associate { it.sender to (it.senderDisplayName ?: it.sender) },
            onDismiss = viewModel::hideStaticLocationViewer,
            isCurrentlySharing = viewModel.isCurrentlySharingLocation,
            onStopSharing = if (viewModel.isCurrentlySharingLocation) viewModel::stopLiveLocation else null,
            mode = LocationViewerMode.ViewStatic(
                lat = state.staticLocationViewerLat,
                lon = state.staticLocationViewerLon,
            ),
        )
    }

    if (state.showNotificationSettings) {
        RoomNotificationSheet(
            currentMode = state.notificationMode,
            isLoading = state.isLoadingNotificationMode,
            onModeChange = viewModel::setNotificationMode,
            onDismiss = viewModel::hideNotificationSettings,
            inheritanceLabel = state.notificationInheritedFrom
        )
    }

    val messageInfoEvent = state.messageInfoEvent
    if (state.showMessageInfo && messageInfoEvent != null) {
        MessageInfoSheet(
            event = messageInfoEvent,
            readers = state.messageInfoEntries,
            isLoadingReaders = state.isLoadingMessageInfo,
            readersError = state.messageInfoError,
            readersTruncated = state.messageInfoReadersTruncated,
            onRetryReaders = viewModel::retryMessageInfo,
            onDismiss = viewModel::hideMessageInfo,
            reactions = state.messageInfoReactions,
            isLoadingReactions = state.isLoadingMessageInfoReactions,
            reactionsError = state.messageInfoReactionsError,
            reactionImagePaths = state.reactionImagePathByMxc,
            reactionShortcodes = viewModel.reactionShortcodes,
            onRetryReactions = viewModel::retryMessageInfo
        )
    }

    sheetEvent?.let { event ->
        val isMine = event.sender == state.myUserId
        val isPinned = event.eventId in state.pinnedEventIds
        val isBookmarked = bookmarks.any { it.roomId == state.roomId && it.eventId == event.eventId }
        val bookmarkPreview = event.displayPreview()
        val msgActions = state.selectedMessageActions
        MessageActionSheet(
            event = event,
            isMine = isMine,
            canDeleteOthers = msgActions?.delete?.isEnabled ?: state.redactOthersAction.isEnabled,
            canPin = msgActions?.pin?.isEnabled ?: state.pinAction.isEnabled,
            isPinned = isPinned,
            isBookmarked = isBookmarked,
            menuOrder = parseMessageMenuOrder(settings.messageMenuOrder),
            quickReactions = parseQuickReactions(settings.quickReactions),
            onDismiss = { sheetEvent = null; viewModel.clearSelectedMessageActions() },
            onReply = { viewModel.startReply(event); sheetEvent = null },
            onEdit = { viewModel.startEdit(event); sheetEvent = null },
            onEditCaption = { viewModel.startEditCaption(event); sheetEvent = null },
            onRemoveCaption = { viewModel.startRemoveCaption(event); sheetEvent = null },
            onEditPoll = {
                viewModel.startEditPoll(event)
                viewModel.showPollCreator()
                sheetEvent = null
            },
            onDelete = { viewModel.delete(event); sheetEvent = null },
            onPin = { if (state.pinAction.isEnabled) viewModel.pinEvent(event) },
            onUnpin = { if (state.pinAction.isEnabled) viewModel.unpinEvent(event.eventId) },
            onBookmark = {
                val adding = !bookmarksStore.isBookmarked(state.roomId, event.eventId)
                scope.launch {
                    val successMessage = getString(
                        if (adding) Res.string.bookmark_added else Res.string.bookmark_removed
                    )
                    val failureMessage = getString(Res.string.failed_to_update_bookmark)
                    bookmarksStore.toggle(
                        roomId = state.roomId,
                        roomName = state.roomName,
                        eventId = event.eventId,
                        sender = event.senderDisplayName ?: event.sender,
                        preview = bookmarkPreview,
                        timestampMs = event.timestampMs,
                    ).onSuccess {
                        snackbarManager.show(successMessage)
                    }.onFailure { error ->
                        postError(error.message ?: failureMessage)
                    }
                }
            },
            onReport = { viewModel.showReportDialog(event) },
            onShowMessageInfo = { viewModel.showMessageInfo(event) },
            onScheduleReaction = { emoji ->
                pendingSchedule = { delayMs, cancelOnReply ->
                    viewModel.scheduleReaction(emoji, event.eventId, delayMs, cancelOnReply)
                }
            },
            onReact = { emoji ->
                if (state.sendReactionAction.isEnabled) {
                    viewModel.react(event, emoji)
                }
            },
            onMarkReadHere = {
                manualReadCount++
                retainedUnreadEventId = null
                viewModel.markReadHere(event)
                sheetEvent = null
            },
            onReplyInThread = { viewModel.openThread(event); sheetEvent = null },
            onRetry = {
                viewModel.retry(event)
                sheetEvent = null
            },
            onCancelSend = {
                viewModel.cancelSend(event)
                sheetEvent = null
            },
            onShare = { viewModel.shareMessage(event) },
            onForward = {
                sheetEvent = null
                event.eventId
                    .takeIf { it.isNotBlank() }
                    ?.let { onOpenForwardPicker(state.roomId, listOf(it)) }
            },
            onSelect = { viewModel.enterSelectionMode(event.eventId) },
            reactionImagePacks = state.imagePacks,
            isEncryptedRoom = state.isRoomEncrypted,
            resolveReactionPreview = { thumbnail, mxc, mime, full ->
                viewModel.packImagePreview(thumbnail, mxc, mime, full)
            },
        )
    }

    if (state.showRoomSearch) {
        RoomSearchSheet(
            query = state.roomSearchQuery,
            isSearching = state.isRoomSearching,
            results = state.roomSearchResults,
            hasSearched = state.hasRoomSearched,
            onQueryChange = viewModel::setRoomSearchQuery,
            onSearch = { viewModel.performRoomSearch(reset = true) },
            onResultClick = { hit -> viewModel.jumpToSearchResult(hit) },
            onLoadMore = viewModel::loadMoreRoomSearchResults,
            hasMore = state.roomSearchNextOffset != null,
            onDismiss = viewModel::hideRoomSearch
        )
    }

    if (state.showPinnedMessagesSheet) {
        PinnedMessagesSheet(
            pinnedMessages = state.pinnedMessages,
            canUnpin = state.pinAction.isEnabled,
            reactionImagePaths = state.reactionImagePathByMxc,
            reactionShortcodes = viewModel.reactionShortcodes,
            onEventClick = { eventId ->
                viewModel.jumpToEvent(eventId)
                viewModel.hidePinnedMessagesSheet()
            },
            onUnpin = viewModel::unpinEvent,
            onReact = { eventId, emoji ->
                state.pinnedMessages.firstOrNull { it.eventId == eventId }?.event
                    ?.let { viewModel.react(it, emoji) }
            },
            onForward = { eventId ->
                viewModel.hidePinnedMessagesSheet()
                onOpenForwardPicker(state.roomId, listOf(eventId))
            },
            onDismiss = viewModel::hidePinnedMessagesSheet
        )
    }

    pendingSchedule?.let { action ->
        ScheduleMessageSheet(
            onSchedule = { delayMs, cancelOnReply ->
                pendingSchedule = null
                action(delayMs, cancelOnReply)
            },
            onDismiss = { pendingSchedule = null },
        )
    }

    if (state.showReportDialog && state.reportingEvent != null) {
        ReportContentDialog(
            event = state.reportingEvent!!,
            onReport = { reason, blockUser ->
                viewModel.reportContent(state.reportingEvent!!, reason, blockUser)
            },
            onDismiss = viewModel::hideReportDialog
        )
    }

    if (state.showReadReceiptsSheet) {
        ReadReceiptsSheet(
            entries = state.readReceiptsForEvent,
            onDismiss = viewModel::hideReadReceiptsSheet,
            onUserClick = viewModel::selectMemberFromReceipt,
        )
    }

    state.selectedMemberForAction?.let { member ->
        MemberActionsSheet(
            member = member.copy(avatarUrl = state.avatarByUserId[member.userId] ?: member.avatarUrl),
            onDismiss = viewModel::clearSelectedMember,
            dmAction = state.selectedMemberDmAction,
            kickAction = state.selectedMemberKickAction,
            banAction = state.selectedMemberBanAction,
            unbanAction = state.selectedMemberUnbanAction,
            onStartDm = { viewModel.startDmWith(member.userId) },
            onKick = { reason -> viewModel.kickUser(member.userId, reason) },
            onBan = { reason -> viewModel.banUser(member.userId, reason) },
            onUnban = { reason -> viewModel.unbanUser(member.userId, reason) },
            onIgnore = { viewModel.ignoreUser(member.userId) },
            onAvatarClick = {
                viewModel.openAvatarExternally(member) { path, _ ->
                    avatarViewer.show(path, member.displayName ?: member.userId)
                }
            },
            isBanned = member.membership == "ban"
        )
    }

    if (state.showVoicePreview && state.voiceRecordingPath != null) {
        VoicePreviewDialog(
            filePath = state.voiceRecordingPath!!,
            durationMs = state.voiceRecordingDurationMs,
            waveformData = state.voiceRecordingWaveform,
            onSend = viewModel::sendVoiceRecording,
            onReRecord = viewModel::reRecordVoice,
            onCancel = viewModel::cancelVoicePreview
        )
    }

    jumpPickerDateMs?.let { timestamp ->
        val pickerZone = remember { TimeZone.currentSystemDefault() }
        val initialDay = Instant.fromEpochMilliseconds(timestamp).toLocalDateTime(pickerZone).date
        val datePickerState = rememberDatePickerState(
            initialSelectedDateMillis = initialDay.atStartOfDayIn(TimeZone.UTC).toEpochMilliseconds(),
        )
        DatePickerDialog(
            onDismissRequest = { jumpPickerDateMs = null },
            confirmButton = {
                TextButton(
                    onClick = {
                        val selected = datePickerState.selectedDateMillis
                        jumpPickerDateMs = null
                        if (selected != null) {
                            val date = Instant.fromEpochMilliseconds(selected)
                                .toLocalDateTime(TimeZone.UTC)
                                .date
                            val dayStart = date.atStartOfDayIn(pickerZone).toEpochMilliseconds()
                            val dayEnd = date.plus(1, DateTimeUnit.DAY)
                                .atStartOfDayIn(pickerZone)
                                .toEpochMilliseconds()
                            viewModel.jumpToDate(dayStart, dayEnd)
                        }
                    }
                ) {
                    Text(stringResource(Res.string.jump_to_date))
                }
            },
            dismissButton = {
                TextButton(onClick = { jumpPickerDateMs = null }) {
                    Text(stringResource(Res.string.cancel))
                }
            },
        ) {
            DatePicker(state = datePickerState)
        }
    }

    val openedImage = openedImageKey
    if (openedImage != null) {
        ImageViewerOverlay(
            items = viewerItems,
            startKey = openedImage,
            startIndex = viewerStartIndex.coerceAtLeast(0),
            onDismiss = {
                openedImageKey = null
                openedImageItems = null
            },
            loadFullMedia = { event -> service.loadImageForViewing(event) },
            onOpenMedia = { path, mime -> openExternal(path, mime) },
            onShareMedia = { path, mime ->
                scope.launch {
                    when (shareHandler(ShareContent(filePaths = listOf(path), mimeTypes = listOf(mime)))) {
                        ShareOutcome.Shared -> Unit
                        ShareOutcome.Copied -> snackbarManager.show(copiedLabel)
                        ShareOutcome.Failed -> snackbarManager.showError(shareFailedLabel)
                    }
                }
            },
            onLoadFailed = { postError(downloadFailedLabel) },
        )
    }

    AvatarViewerHost(avatarViewer)
}

@Composable
private fun VerifiedBadge() {
    Icon(
        painterResource(Res.drawable.ic_verified_filled),
        contentDescription = stringResource(Res.string.verified),
        tint = AppColors.Verified,
        modifier = Modifier.size(16.dp)
    )
}

@Composable
private fun RoomTopBar(
    roomName: String,
    roomId: String,
    avatarUrl: String?,
    isVerified: Boolean,
    typingNames: List<String>,
    isSyncing: Boolean,
    hasActiveCall: Boolean,
    activeCallIsAudio: Boolean?,
    isDm: Boolean,
    memberCount: Long,
    voiceCallAction: ActionAvailabilityUi,
    videoCallAction: ActionAvailabilityUi,
    onBack: () -> Unit,
    onOpenInfo: () -> Unit,
    onOpenSearch: () -> Unit,
    onStartCall: () -> Unit,
    onStartVoiceCall: () -> Unit,
    onJoinCall: (isAudio: Boolean) -> Unit,
) {
    Surface(color = MaterialTheme.colorScheme.surfaceContainer, shadowElevation = 0.dp) {
        Column {
            TopAppBar(
                title = {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(Spacing.sm))
                            .clickable(
                                role = Role.Button,
                                onClickLabel = stringResource(Res.string.room_info_short),
                                onClick = onOpenInfo,
                            )
                            .padding(vertical = Spacing.xs)
                    ) {
                        Box(
                            modifier = Modifier.size(40.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Surface(
                                color = MaterialTheme.colorScheme.primaryContainer,
                                shape = CircleShape,
                                modifier = Modifier.fillMaxSize()
                            ) {
                                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                                    Avatar(
                                        name = roomName,
                                        avatarPath = avatarUrl,
                                        size = 40.dp
                                    )
                                }
                            }
                            // Not needed / test-only for notifs incase the issue still exists
//                            if (isSyncing) {
//                                CircularProgressIndicator(
//                                    modifier = Modifier.fillMaxSize(),
//                                    strokeWidth = 2.5.dp,
//                                    color = MaterialTheme.colorScheme.primary,
//                                    trackColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.4f)
//                                )
//                            }
                        }
                        Spacer(Modifier.width(12.dp))
                        Column {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                if (isVerified) {
                                    VerifiedBadge()
                                    Spacer(Modifier.width(4.dp))
                                }
                                Text(
                                    roomName,
                                    style = MaterialTheme.typography.titleMedium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            AnimatedVisibility(
                                visible = typingNames.isNotEmpty(),
                                enter = fadeIn(),
                                exit = fadeOut(),
                                label = "typing"
                            ) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    TypingDots()
                                    Spacer(Modifier.width(4.dp))
                                    Text(
                                        formatTypingText(typingNames),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.primary,
                                        overflow = TextOverflow.Ellipsis,
                                        maxLines = 1,
                                    )
                                }
                            }
                        }
                    }
                },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(painterResource(Res.drawable.ic_arrow_back), stringResource(Res.string.back))
                    }
                },
                actions = {
                    if (hasActiveCall) {
                        IconButton(onClick = { onJoinCall(activeCallIsAudio == true) }) {
                            Icon(
                                painterResource(Res.drawable.ic_call_merge),
                                contentDescription = stringResource(Res.string.join_call)
                            )
                        }
                    } else {
                        val canVoice = isDm && memberCount > 1 &&
                            voiceCallAction.presentation != ActionPresentationUi.Hidden
                        val canVideo = !isDm || memberCount > 1
                        if (canVoice && canVideo) {
                            var callMenuOpen by remember { mutableStateOf(false) }
                            Box {
                                IconButton(onClick = { callMenuOpen = true }) {
                                    Icon(
                                        painterResource(Res.drawable.ic_call),
                                        contentDescription = stringResource(Res.string.call)
                                    )
                                }
                                DropdownMenu(
                                    expanded = callMenuOpen,
                                    onDismissRequest = { callMenuOpen = false }
                                ) {
                                    DropdownMenuItem(
                                        text = { Text(stringResource(Res.string.voice_call)) },
                                        leadingIcon = {
                                            Icon(painterResource(Res.drawable.ic_call), null)
                                        },
                                        enabled = voiceCallAction.isEnabled,
                                        onClick = {
                                            callMenuOpen = false
                                            onStartVoiceCall()
                                        }
                                    )
                                    DropdownMenuItem(
                                        text = { Text(stringResource(Res.string.video_call)) },
                                        leadingIcon = {
                                            Icon(painterResource(Res.drawable.ic_videocam), null)
                                        },
                                        onClick = {
                                            callMenuOpen = false
                                            onStartCall()
                                        }
                                    )
                                }
                            }
                        } else if (canVoice) {
                            IconButton(
                                onClick = onStartVoiceCall,
                                enabled = voiceCallAction.isEnabled,
                            ) {
                                Icon(
                                    painterResource(Res.drawable.ic_call),
                                    contentDescription = stringResource(Res.string.voice_call)
                                )
                            }
                        } else if (canVideo) {
                            IconButton(onClick = onStartCall) {
                                Icon(
                                    painterResource(Res.drawable.ic_videocam),
                                    contentDescription = stringResource(Res.string.video_call)
                                )
                            }
                        }
                    }

                    IconButton(onClick = onOpenSearch) {
                        Icon(painterResource(Res.drawable.ic_search), stringResource(Res.string.search_room))
                    }
                },
                colors = screenAppBarColors()
            )

        }
    }
}

@Composable
private fun BubbleTopBar(
    roomName: String,
    avatarUrl: String?,
    isVerified: Boolean,
    isSyncing: Boolean = false,
    onBack: () -> Unit,
) {
    Surface(color = MaterialTheme.colorScheme.surfaceContainerLow, shadowElevation = 2.dp) {
        TopAppBar(
            navigationIcon = {
                IconButton(onClick = onBack) {
                    Icon(
                        painterResource(Res.drawable.ic_arrow_back),
                        stringResource(Res.string.back)
                    )
                }
            },
            title = {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        modifier = Modifier.size(32.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Surface(
                            color = MaterialTheme.colorScheme.primaryContainer,
                            shape = CircleShape,
                            modifier = Modifier.fillMaxSize()
                        ) {
                            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                                Avatar(
                                    name = roomName,
                                    avatarPath = avatarUrl,
                                    size = 32.dp
                                )
                            }
                        }
                        // same as above
//                        if (isSyncing) {
//                            CircularProgressIndicator(
//                                modifier = Modifier.fillMaxSize(),
//                                strokeWidth = 2.dp,
//                                color = MaterialTheme.colorScheme.primary,
//                                trackColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.4f)
//                            )
//                        }
                    }
                    Spacer(Modifier.width(8.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        if (isVerified) {
                            VerifiedBadge()
                            Spacer(Modifier.width(4.dp))
                        }
                        Text(
                            roomName,
                            style = MaterialTheme.typography.titleMedium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            },
            colors = TopAppBarDefaults.topAppBarColors(
                containerColor = MaterialTheme.colorScheme.surfaceContainerLow
            )
        )
    }
}

@Composable
private fun RoomBottomBar(
    state: RoomUiState,
    onSetInput: (String) -> Unit,
    onSend: () -> Unit,
    onSendLater: (Long, Boolean) -> Unit,
    canOpenSendLater: suspend () -> Boolean,
    onCancelReply: () -> Unit,
    onCancelEdit: () -> Unit,
    onAttach: () -> Unit,
    onCancelUpload: () -> Unit,
    onRemoveAttachment: (Int) -> Unit,
    clipboardHandler: ClipboardAttachmentHandler? = null,
    onAttachmentPasted: ((AttachmentData) -> Unit)? = null,
    enterSendsMessage: Boolean = false,
    enableSlashCommands: Boolean = true,
    developerMode: Boolean = false,
    canEditLatest: Boolean = false,
    showSendLaterButton: Boolean = false,
    onEditLatest: () -> Unit = {},
    composerMaxLines: Int = 5,
    composerMaxLinesUnfocused: Int = 5,
    onStartVoiceRecording: () -> Unit = {},
    onCancelVoiceRecording: () -> Unit = {},
    onVoiceRecordingComplete: (filePath: String, durationMs: Long, waveform: List<Float>) -> Unit = { _, _, _ -> },
    emoteSuggestions: List<EmoteSuggestion> = emptyList(),
    resolveEmotePreview: suspend (thumbnailMxcUri: String?, mxcUrl: String, mime: String?, full: Boolean) -> String? = { _, _, _, _ -> null },
) {
    Column(modifier = Modifier.navigationBarsPadding().imePadding()) {
        ActionBanner(
            replyingTo = state.replyingTo,
            editing = state.editing,
            onCancelReply = onCancelReply,
            onCancelEdit = onCancelEdit,
            resolvedPreviewPath = (state.editing ?: state.replyingTo)?.thumbKey?.let { state.thumbByEvent[it] },
        )

        if (state.isUploadingAttachment) {
            AttachmentProgress(
                fileName = state.uploadingFileName ?: stringResource(Res.string.uploading),
                progress = state.attachmentProgress,
                stage = state.attachmentUploadStage ?: AttachmentUploadStage.Preparing,
                onCancel = onCancelUpload
            )
        }

        MessageComposer(
            maxLines = composerMaxLines,
            maxLinesUnfocused = composerMaxLinesUnfocused,
            value = state.input,
            enabled = state.sendMessageAction.isEnabled,
            isOffline = state.isOffline,
            replyingTo = state.replyingTo,
            editing = state.editing,
            isConfirmingEdit = state.editingScheduled != null,
            attachments = state.attachments,
            isUploadingAttachment = state.isUploadingAttachment,
            onValueChange = onSetInput,
            onSend = onSend,
            onSendLater = onSendLater,
            canOpenSendLater = canOpenSendLater,
            onCancelReply = onCancelReply,
            onCancelEdit = onCancelEdit,
            onAttach = onAttach,
            onCancelUpload = onCancelUpload,
            onRemoveAttachment = onRemoveAttachment,
            clipboardHandler = clipboardHandler,
            onAttachmentPasted = onAttachmentPasted,
            enterSendsMessage = enterSendsMessage,
            enableSlashCommands = enableSlashCommands,
            developerMode = developerMode,
            isInThread = false,
            canEditLatest = canEditLatest,
            onEditLatest = onEditLatest,
            roomMembers = state.roomMembers,
            avatarPathByUserId = state.avatarByUserId,
            isRecordingVoice = state.isRecordingVoice,
            onStartVoiceRecording = onStartVoiceRecording,
            onCancelVoiceRecording = onCancelVoiceRecording,
            onVoiceRecordingComplete = onVoiceRecordingComplete,
            emoteSuggestions = emoteSuggestions,
            resolveEmotePreview = resolveEmotePreview,
            isEncryptedRoom = state.isRoomEncrypted,
            canMentionRoom = state.canMentionRoom == true,
            barColor = MaterialTheme.colorScheme.surfaceContainer,
            showSendLaterButton = showSendLaterButton,
            roomAvatarPath = state.roomAvatarUrl,
        )
    }
}

@Composable
private fun ActiveCallTile(
    participantCount: Int,
    onJoin: () -> Unit,
) {
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = Spacing.lg, vertical = Spacing.sm),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        shape = MaterialTheme.shapes.large,
        tonalElevation = 3.dp
    ) {
        Row(
            modifier = Modifier.padding(horizontal = Spacing.md, vertical = Spacing.sm),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Surface(
                color = MaterialTheme.colorScheme.primaryContainer,
                shape = CircleShape,
                modifier = Modifier.size(40.dp)
            ) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Icon(
                        painterResource(Res.drawable.ic_call),
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onPrimaryContainer,
                        modifier = Modifier.size(20.dp)
                    )
                }
            }
            Spacer(Modifier.width(Spacing.md))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    stringResource(Res.string.ongoing_call),
                    style = MaterialTheme.typography.titleSmall
                )
                if (participantCount > 0) {
                    Text(
                        pluralStringResource(
                            Res.plurals.call_participant_count,
                            participantCount,
                            participantCount
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
            Button(onClick = onJoin) {
                Text(stringResource(Res.string.join_call))
            }
        }
    }
}

@Composable
private fun LoadEarlierButton(isLoading: Boolean, onClick: () -> Unit) {
    Box(
        Modifier
            .fillMaxWidth()
            .padding(Spacing.lg),
        contentAlignment = Alignment.Center
    ) {
        if (isLoading) {
            CircularWavyProgressIndicator(modifier = Modifier.size(24.dp))
        } else {
            OutlinedButton(onClick = onClick) {
                Text(stringResource(Res.string.load_earlier_messages))
            }
        }
    }
}

@Composable
private fun StartOfConversationChip() {
    Box(
        Modifier
            .fillMaxWidth()
            .padding(vertical = 8.dp),
        contentAlignment = Alignment.Center
    ) {
        AssistChip(
            onClick = {},
            enabled = false,
            label = { Text(stringResource(Res.string.beginning_of_conversation)) }
        )
    }
}

/** The mention pills a message can draw, limited to the ones already resolved. */
internal fun mentionsOf(
    event: MessageEvent,
    profiles: Map<String, MentionProfileUi>,
): Map<String, MentionRef> {
    if (event.mentionedUserIds.isEmpty()) return emptyMap()
    val out = LinkedHashMap<String, MentionRef>()
    event.mentionedUserIds.forEach { userId ->
        val profile = profiles[userId] ?: return@forEach
        out[userId] = MentionRef(userId, profile.displayName, profile.avatarPath)
    }
    return out
}

@Composable
private fun MessageItem(
    event: MessageEvent,
    index: Int,
    events: List<MessageEvent>,
    state: RoomUiState,
    pinnedEventIdSet: Set<String>,
    isLastOutgoing: Boolean,
    isUnreadBoundary: Boolean,
    onLongPress: () -> Unit,
    onReply: () -> Unit,
    onOpenActions: () -> Unit,
    onReact: (String) -> Unit,
    onScheduleVote: ((String) -> Unit)? = null,
    onScheduleEndPoll: (() -> Unit)? = null,
    onOpenAttachment: () -> Unit,
    onOpenThread: () -> Unit,
    onSaveReturnPosition: () -> Unit,
    onDateClick: () -> Unit = {},
    highlightedEventId: String? = null,
    previewBlocked: Boolean = false,
    viewModel: RoomViewModel,
    showMessageAvatars: Boolean,
    showUsernameInDms: Boolean,
    showSenderRole: Boolean = false,
    showReadReceiptAvatars: Boolean = true,
    enableBubbleAnimations: Boolean = true,
    showReactionAvatars: Boolean = true,
    showThreadReplyCount: Boolean = false,
    threadUnreadIndicator: ThreadUnreadIndicator = ThreadUnreadIndicator.Off,
    swipeRightAction: MessageSwipeAction = MessageSwipeAction.Reply,
    swipeLeftAction: MessageSwipeAction = MessageSwipeAction.Nothing,
    doubleTapAction: MessageDoubleTapAction = MessageDoubleTapAction.React,
    doubleTapReaction: String = "👍",
    rightClickAction: MessageRightClickAction = MessageRightClickAction.Menu,
) {
    Column {
        val timestamp = event.timestampMs

        val eventDate = formatDate(timestamp)
        val prevDate = events.getOrNull(index - 1)?.let { formatDate(it.timestampMs) }

        // Date header
        if (prevDate != eventDate) {
            DateHeader(eventDate, onDateClick)
        }

        if (isUnreadBoundary) UnreadDivider()

        // Message bubble
        val chips = event.reactions
        LaunchedEffect(chips) { viewModel.ensureReactionImages(chips) }
        val allUserIdsFromReactions = chips.flatMap { it.userIds }.distinct()
        val reactionAvatarMap = allUserIdsFromReactions.associateWith { userId ->
            state.avatarByUserId[userId]
        }.filterValues { it != null }.mapValues { it.value!! }
        val prevEvent = events.getOrNull(index - 1)
        val shouldGroup = prevEvent != null && isSameMessageGroup(prevEvent, event)
        val nextEvent = events.getOrNull(index + 1)

        val isMine = event.sender == state.myUserId

        val receiptEntries = remember(event.readReceipts, state.roomMembers, state.avatarByUserId, state.isDm, showReadReceiptAvatars) {
            if (state.isDm || !showReadReceiptAvatars) {
                emptyList()
            } else {
                val members = state.roomMembers.associateBy { it.userId }
                event.readReceipts.map { receipt ->
                    val member = members[receipt.userId]
                    SeenByEntry(
                        userId = receipt.userId,
                        displayName = member?.displayName,
                        avatarUrl = state.avatarByUserId[receipt.userId] ?: member?.avatarUrl,
                        tsMs = receipt.tsMs?.toULong(),
                    )
                }
            }
        }

        val isSelected = state.isSelectionMode && event.eventId in state.selectedEventIds

        LaunchedEffect(event.eventId, state.emotePathByMxc.size) {
            viewModel.ensureEmotes(event)
        }

        LaunchedEffect(
            event.eventId,
            event.thumbKey?.let { state.thumbByEvent[it] },
            event.replyToEventId?.let { state.replyThumbByEvent[it] ?: state.thumbByEvent[it] },
        ) {
            val hasThumb = event.thumbKey?.let { state.thumbByEvent.containsKey(it) } == true
            val hasReplyThumb = event.replyToEventId?.let {
                state.replyThumbByEvent.containsKey(it) || state.thumbByEvent.containsKey(it)
            } ?: true
            val hasReplyMedia = when (event.replyPreview?.kind) {
                ReplyPreviewKind.Image,
                ReplyPreviewKind.Video,
                ReplyPreviewKind.Sticker -> true
                else -> false
            }
            val needsThumb = (!hasThumb || (hasReplyMedia && !hasReplyThumb)) && (
                event.attachment?.let { it.kind == AttachmentKind.Image || it.kind == AttachmentKind.Video } == true ||
                    event.sticker != null ||
                    hasReplyMedia
                )
            if (needsThumb) viewModel.ensureThumbnail(event)
            viewModel.ensureLinkPreview(event)
        }

        val swipeEnabled = swipeRightAction != MessageSwipeAction.Nothing ||
                swipeLeftAction != MessageSwipeAction.Nothing
        var swipeOffsetPx by remember { mutableFloatStateOf(0f) }
        val animatedSwipeOffsetPx by animateFloatAsState(
            targetValue = swipeOffsetPx,
            animationSpec = tween(durationMillis = 180, easing = LinearOutSlowInEasing),
            label = "replySwipeOffset"
        )
        val density = LocalDensity.current
        val swipeThresholdPx = remember(density) { with(density) { 72.dp.toPx() } }
        var hapticTriggered by remember { mutableStateOf(false) }
        val haptics = LocalHapticFeedback.current
        val copyToClipboard = rememberClipboardCopy()

        val onRowLongPress: () -> Unit = {
            if (state.isSelectionMode) viewModel.toggleSelected(event.eventId)
            else onLongPress()
        }

        val onRowSecondaryClick: () -> Unit = {
            if (state.isSelectionMode) {
                viewModel.toggleSelected(event.eventId)
            } else {
                when (rightClickAction) {
                    MessageRightClickAction.Menu -> onLongPress()
                    MessageRightClickAction.Copy ->
                        copyToClipboard(event.body, false)
                    MessageRightClickAction.Reply -> onReply()
                    MessageRightClickAction.Pin ->
                        if (event.eventId in pinnedEventIdSet) viewModel.unpinEvent(event.eventId)
                        else viewModel.pinEvent(event)
                    MessageRightClickAction.Nothing -> Unit
                }
            }
        }

        // The bubble consumes taps before the row's clickable sees them, so the double tap
        // action is wired into the bubble as well for it to work on the message itself.
        val onDoubleTapAction: (() -> Unit)? = if (doubleTapAction == MessageDoubleTapAction.Nothing) {
            null
        } else {
            {
                if (!state.isSelectionMode) {
                    when (doubleTapAction) {
                        MessageDoubleTapAction.React ->
                            if (state.sendReactionAction.isEnabled) {
                                viewModel.react(event, doubleTapReaction)
                            }
                        MessageDoubleTapAction.Reply -> onReply()
                        MessageDoubleTapAction.Pin ->
                            if (event.eventId in pinnedEventIdSet) viewModel.unpinEvent(event.eventId)
                            else viewModel.pinEvent(event)
                        MessageDoubleTapAction.Copy ->
                            copyToClipboard(event.body, false)
                        MessageDoubleTapAction.Nothing -> Unit
                    }
                }
            }
        }

        Box(
            modifier = Modifier
                .then(if (enableBubbleAnimations) Modifier.animateContentSize() else Modifier)
                .fillMaxWidth()
                .combinedClickable(
                    onClick = {
                        if (state.isSelectionMode) {
                            viewModel.toggleSelected(event.eventId)
                        }
                    },
                    onLongClick = onRowLongPress,
                    onDoubleClick = onDoubleTapAction
                )
                .secondaryClick(onRowSecondaryClick)
                .then(
                    if (isSelected) Modifier.background(MaterialTheme.colorScheme.primary.copy(alpha = 0.08f))
                    else Modifier
                )
                .pointerInput(state.isSelectionMode, swipeRightAction, swipeLeftAction, isMine, density) {
                    if (state.isSelectionMode || !swipeEnabled) return@pointerInput
                    val rightAction = if (isMine) swipeLeftAction else swipeRightAction
                    val leftAction = if (isMine) swipeRightAction else swipeLeftAction
                    detectHorizontalDragGestures(
                        onDragEnd = {
                            val committed = swipeOffsetPx
                            swipeOffsetPx = 0f
                            hapticTriggered = false
                            if (abs(committed) >= swipeThresholdPx) {
                                val action = if (committed > 0f) rightAction else leftAction
                                when (action) {
                                    MessageSwipeAction.Reply -> onReply()
                                    MessageSwipeAction.React -> onOpenActions()
                                    MessageSwipeAction.Pin ->
                                        if (event.eventId in pinnedEventIdSet) viewModel.unpinEvent(event.eventId)
                                        else viewModel.pinEvent(event)
                                    MessageSwipeAction.Copy ->
                                        copyToClipboard(event.body, false)
                                    MessageSwipeAction.Nothing -> Unit
                                }
                            }
                        },
                        onDragCancel = {
                            swipeOffsetPx = 0f
                            hapticTriggered = false
                        },
                        onHorizontalDrag = { _, dragAmount ->
                            val allowsRight = rightAction != MessageSwipeAction.Nothing
                            val allowsLeft = leftAction != MessageSwipeAction.Nothing
                            val minOffset = if (allowsLeft) -swipeThresholdPx * 1.2f else 0f
                            val maxOffset = if (allowsRight) swipeThresholdPx * 1.2f else 0f
                            swipeOffsetPx = (swipeOffsetPx + dragAmount).coerceIn(minOffset, maxOffset)

                            if (abs(swipeOffsetPx) >= swipeThresholdPx && !hapticTriggered) {
                                haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                hapticTriggered = true
                            } else if (abs(swipeOffsetPx) < swipeThresholdPx && hapticTriggered) {
                                hapticTriggered = false
                            }
                        }
                    )
                }
        ) {
            val revealedAction = when {
                animatedSwipeOffsetPx > 0f -> if (isMine) swipeLeftAction else swipeRightAction
                animatedSwipeOffsetPx < 0f -> if (isMine) swipeRightAction else swipeLeftAction
                else -> MessageSwipeAction.Nothing
            }
            val revealedIcon = messageSwipeIcon(revealedAction)
            val iconAlpha = (abs(animatedSwipeOffsetPx) / swipeThresholdPx).coerceIn(0f, 1f)

            if (revealedIcon != null && iconAlpha > 0.05f) {
                Box(
                    modifier = Modifier
                        .align(
                            if (animatedSwipeOffsetPx > 0f) Alignment.CenterStart
                            else Alignment.CenterEnd
                        )
                        .padding(horizontal = Spacing.lg),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        painter = revealedIcon,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary.copy(alpha = iconAlpha),
                        modifier = Modifier.size(24.dp)
                    )
                }
            }

            val bubbleOffset = animatedSwipeOffsetPx

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .graphicsLayer { translationX = bubbleOffset }
            ) {
                val isHighlighted = highlightedEventId == event.eventId

                val highlightAlpha by animateFloatAsState(
                    targetValue = if (isHighlighted) 1f else 0f,
                    animationSpec = tween(durationMillis = 900, easing = LinearOutSlowInEasing),
                    label = "highlight"
                )

                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(
                            MaterialTheme.colorScheme.primary.copy(alpha = 0.14f * highlightAlpha)
                        )
                        .then(if (enableBubbleAnimations) Modifier.animateContentSize() else Modifier)
                ) {
                    val bubbleModel = TimelineContent.Bubble(event).toBubbleModel(
                        ctx = MessageBubbleRenderContext(
                            isMine = isMine,
                            isDm = state.isDm,
                            avatarPath = state.avatarByUserId[event.sender],
                            groupedWithPrev = shouldGroup,
                            groupedWithNext = nextEvent != null && isSameMessageGroup(event, nextEvent),
                            senderRoles = state.roomMembers.associate { it.userId to it.role },
                            showMessageAvatars = showMessageAvatars,
                            showUsernameInDms = showUsernameInDms,
                            showSenderRole = showSenderRole,
                            reactions = chips,
                            reactionAvatarsByUserId = reactionAvatarMap,
                            showReactionAvatars = showReactionAvatars,
                            reactionImagePaths = state.reactionImagePathByMxc,
                            reactionShortcodes = viewModel.reactionShortcodes,
                            threadCount = state.threadCount[event.eventId],
                            showThreadReplyCount = showThreadReplyCount,
                            threadUnread = state.threadUnread[event.eventId],
                            threadUnreadIndicator = threadUnreadIndicator,
                            variant = MessageBubbleVariant.Timeline,
                            previewBlocked = previewBlocked,
                            resolvedPreviewPath = event.thumbKey?.let { state.thumbByEvent[it] },
                            resolvedReplyPreviewPath = event.replyToEventId?.let {
                                state.replyThumbByEvent[it] ?: state.thumbByEvent[it]
                            },
                            resolvedAudioPath = state.audioFileByEvent[event.eventId],
                            resolvedAudioWaveform = state.waveformByEvent[event.eventId].orEmpty(),
                            resolvedLinkPreview = state.linkPreviewByEvent[event.eventId],
                            resolvedLinkPreviewImage = state.linkPreviewImageByEvent[event.eventId],
                            resolvedMentions = mentionsOf(event, state.mentionProfilesByUserId),
                            senderVisible = true,
                            isPinned = event.eventId in pinnedEventIdSet,
                            download = event.attachment?.mxcUri?.let { state.attachmentDownloads[it] },
                        )
                    ).copy(poll = event.pollData)

                    MessageBubble(
                        model = bubbleModel,
                        onLongPress = onLongPress,
                        onSecondaryClick = onRowSecondaryClick,
                        onReact = onReact,
                        onOpenAttachment = onOpenAttachment,
                        onShowPreview = { viewModel.showMediaPreview(event) },
                        onVote = { optionId ->
                            event.pollData?.let { p -> viewModel.votePoll(event.eventId, p, optionId) }
                        },
                        onEndPoll = { viewModel.endPoll(event.eventId) },
                        onScheduleVote = onScheduleVote,
                        onScheduleEnd = onScheduleEndPoll,
                        onMentionClick = viewModel::selectMemberForAction,
                        onReplyPreviewClick = event.replyToEventId?.let { rid ->
                            {
                                onSaveReturnPosition()
                                viewModel.jumpToEvent(rid)
                            }
                        },
                        onOpenThread = onOpenThread,
                        onDoubleClick = onDoubleTapAction,
                        onSenderClick = if (!isMine && !state.isSelectionMode) {
                            { viewModel.selectMemberForAction(event.sender) }
                        } else null,
                        emotePaths = state.emotePathByMxc
                    )
                }
            }

            if (state.isSelectionMode) {
                Box(
                    Modifier
                        .matchParentSize()
                        .pointerInput(event.eventId) {
                            detectTapGestures { viewModel.toggleSelected(event.eventId) }
                        }
                )
            }
        }

        Spacer(Modifier.height(1.dp))

        if (receiptEntries.isNotEmpty()) {
            ReadReceiptAvatars(
                entries = receiptEntries,
                isMine = isMine,
                onClick = { viewModel.showReadReceiptsSheet(receiptEntries) },
            )
        }

        when {
            event.editSendState == SendState.Sending || event.editSendState == SendState.Retrying -> {
                Spacer(Modifier.height(2.dp))
                MessageStatusLine(text = stringResource(Res.string.saving_edit), isMine = true)
            }
            event.redactionSendState == SendState.Sending || event.redactionSendState == SendState.Retrying -> {
                Spacer(Modifier.height(2.dp))
                MessageStatusLine(text = stringResource(Res.string.deleting), isMine = true)
            }
            event.editSendState == SendState.Failed || event.redactionSendState == SendState.Failed -> Unit
            else -> when (event.sendState) {
                SendState.Sending, SendState.Retrying -> {
                    Spacer(Modifier.height(2.dp))
                    MessageStatusLine(text = stringResource(Res.string.sending), isMine = true)
                }
                SendState.Enqueued -> {
                    Spacer(Modifier.height(2.dp))
                    MessageStatusLine(text = stringResource(Res.string.queued), isMine = true)
                }
                SendState.Failed -> Unit
                SendState.Sent, null -> {
                    if (isLastOutgoing) {
                        when {
                            state.isDm -> {
                                Spacer(Modifier.height(2.dp))
                                if (state.lastOutgoingRead) {
                                    MessageStatusLine(
                                        text = stringResource(Res.string.seen, formatTime(event.timestampMs)),
                                        isMine = true
                                    )
                                } else {
                                    MessageStatusLine(
                                        text = stringResource(Res.string.delivered),
                                        isMine = true
                                    )
                                }
                            }
                            receiptEntries.isEmpty() -> {
                                Spacer(Modifier.height(2.dp))
                                MessageStatusLine(
                                    text = stringResource(Res.string.delivered),
                                    isMine = true
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun messageSwipeIcon(action: MessageSwipeAction): androidx.compose.ui.graphics.painter.Painter? =
    when (action) {
        MessageSwipeAction.Reply -> painterResource(Res.drawable.ic_reply)
        MessageSwipeAction.React -> painterResource(Res.drawable.ic_add_reaction)
        MessageSwipeAction.Pin -> painterResource(Res.drawable.ic_push_pin)
        MessageSwipeAction.Copy -> painterResource(Res.drawable.ic_content_copy)
        MessageSwipeAction.Nothing -> null
    }

@Composable
private fun DateHeader(date: String, onDateClick: (() -> Unit)? = null) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = Spacing.lg, horizontal = Spacing.xxl),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically
    ) {
        HorizontalDivider(
            modifier = Modifier.weight(1f),
            color = MaterialTheme.colorScheme.outlineVariant
        )
        Surface(
            color = MaterialTheme.colorScheme.surfaceContainerLow,
            shape = MaterialTheme.shapes.small,
            modifier = Modifier.padding(horizontal = Spacing.md)
        ) {
            Text(
                text = date,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier
                    .then(
                        if (onDateClick != null) Modifier.clickable(onClick = onDateClick) else Modifier
                    )
                    .padding(horizontal = Spacing.md, vertical = 4.dp)
            )
        }
        HorizontalDivider(
            modifier = Modifier.weight(1f),
            color = MaterialTheme.colorScheme.outlineVariant
        )
    }
}

@Composable
private fun SelectionBottomBar(
    onShare: () -> Unit,
    onForward: () -> Unit,
    onDelete: () -> Unit,
) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainer,
        tonalElevation = 3.dp,
        modifier = Modifier.navigationBarsPadding()
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(8.dp),
            horizontalArrangement = Arrangement.SpaceEvenly
        ) {
            TextButton(onClick = onShare) {
                Icon(painterResource(Res.drawable.ic_share), null)
                Spacer(Modifier.width(6.dp))
                Text(stringResource(Res.string.share))
            }
            TextButton(onClick = onForward) {
                Icon(painterResource(Res.drawable.ic_forward), null)
                Spacer(Modifier.width(6.dp))
                Text(stringResource(Res.string.forward))
            }
            TextButton(onClick = onDelete) {
                Icon(painterResource(Res.drawable.ic_delete), null)
                Spacer(Modifier.width(6.dp))
                Text(stringResource(Res.string.delete))
            }
        }
    }
}

@Composable
private fun ScheduledMessageBubble(
    scheduled: ScheduledMessage,
    onSendNow: () -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
    onReschedule: (Long, Boolean) -> Unit,
) {
    var showActions by remember { mutableStateOf(false) }
    var showReschedule by remember { mutableStateOf(false) }
    val time = "${formatDate(scheduled.sendAtMs)} ${formatTime(scheduled.sendAtMs)}"
    val outline = MaterialTheme.colorScheme.outline

    Box(
        modifier = Modifier.fillMaxWidth().padding(horizontal = Spacing.md, vertical = Spacing.sm),
        contentAlignment = Alignment.CenterEnd,
    ) {
        Column(
            modifier = Modifier
                .widthIn(max = 320.dp)
                .clip(RoundedCornerShape(16.dp))
                .drawBehind {
                    drawRoundRect(
                        color = outline,
                        cornerRadius = CornerRadius(16.dp.toPx()),
                        style = Stroke(
                            width = 2.dp.toPx(),
                            pathEffect = PathEffect.dashPathEffect(floatArrayOf(8.dp.toPx(), 6.dp.toPx())),
                        ),
                    )
                }
                .background(MaterialTheme.colorScheme.surfaceContainerLow.copy(alpha = 0.5f))
                .combinedClickable(
                    role = Role.Button,
                    onClick = { showReschedule = true },
                    onLongClick = { showActions = true },
                    onLongClickLabel = stringResource(Res.string.send_later),
                )
                .padding(horizontal = Spacing.md, vertical = Spacing.sm),
        ) {
            Text(scheduled.body, maxLines = 4, overflow = TextOverflow.Ellipsis)
            Text(time, style = MaterialTheme.typography.bodySmall)
        }
    }
    if (showActions) {
        ModalBottomSheet(
            onDismissRequest = { showActions = false },
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        ) {
            Column(Modifier.fillMaxWidth().padding(bottom = Spacing.xl)) {
                ListItem(
                    headlineContent = { Text(stringResource(Res.string.send_now)) },
                    leadingContent = { Icon(painterResource(Res.drawable.ic_send), contentDescription = null) },
                    modifier = Modifier.clickable { showActions = false; onSendNow() },
                )
                if (scheduled.kind == "text") {
                    ListItem(
                        headlineContent = { Text(stringResource(Res.string.edit)) },
                        leadingContent = { Icon(painterResource(Res.drawable.ic_edit), contentDescription = null) },
                        modifier = Modifier.clickable { showActions = false; onEdit() },
                    )
                }
                ListItem(
                    headlineContent = { Text(stringResource(Res.string.reschedule)) },
                    leadingContent = { Icon(painterResource(Res.drawable.ic_schedule), contentDescription = null) },
                    modifier = Modifier.clickable { showActions = false; showReschedule = true },
                )
                ListItem(
                    headlineContent = { Text(stringResource(Res.string.delete_without_sending)) },
                    leadingContent = { Icon(painterResource(Res.drawable.ic_delete), contentDescription = null) },
                    modifier = Modifier.clickable { showActions = false; onDelete() },
                )
            }
        }
    }
    if (showReschedule) {
        ScheduleMessageSheet(
            onSchedule = { delayMs, cancelOnReply -> showReschedule = false; onReschedule(delayMs, cancelOnReply) },
            onDismiss = { showReschedule = false },
        )
    }
}
