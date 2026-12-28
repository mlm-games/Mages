package org.mlm.mages.ui.viewmodel
import co.touchlab.kermit.Logger

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import io.github.mlmgames.settings.core.SettingsRepository
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.uuid.Uuid
import mages.shared.generated.resources.*
import org.koin.core.component.inject
import org.mlm.mages.*
import org.mlm.mages.calls.CallManager
import org.mlm.mages.commands.ParsedSlashCommand
import org.mlm.mages.commands.SlashCommand
import org.mlm.mages.commands.SlashCommands
import org.mlm.mages.commands.RainbowGenerator
import org.mlm.mages.commands.executeSendCommand
import org.mlm.mages.emoji.RecentEmojiStore
import org.mlm.mages.notifications.SpaceNotificationScopeStore
import org.mlm.mages.notifications.spaceInheritanceLabel
import org.mlm.mages.matrix.*
import org.mlm.mages.matrix.MatrixPort.RoomCallStateObserver
import org.mlm.mages.platform.Notifier
import org.mlm.mages.platform.ShareContent
import org.mlm.mages.platform.LiveLocationSession
import org.mlm.mages.platform.LiveLocationProvider
import org.mlm.mages.platform.LiveLocationSharingCoordinator
import org.mlm.mages.platform.LocationResult
import org.mlm.mages.platform.deleteDirectory
import org.mlm.mages.platform.isTgsSticker
import org.mlm.mages.platform.platformEmbeddedElementCallParentUrlOrNull
import org.mlm.mages.platform.platformEmbeddedElementCallUrlOrNull
import org.mlm.mages.platform.voiceMessageMimeType
import org.mlm.mages.platform.voiceMessageExtension
import org.mlm.mages.settings.AppSettings
import org.mlm.mages.settings.ComposerDrafts
import org.mlm.mages.settings.toRetentionMs
import org.mlm.mages.settings.AutoMarkReadTrigger
import org.mlm.mages.settings.readReceiptsForRoom
import org.mlm.mages.settings.typingIndicatorsForRoom
import org.mlm.mages.matrix.SendState
import org.mlm.mages.storage.UserProfile
import org.mlm.mages.ui.toUi
import org.mlm.mages.ui.ForwardableRoom
import org.mlm.mages.ui.loadForwardableRooms
import org.mlm.mages.ui.AttachmentUploadStage
import org.mlm.mages.ui.MessageActionStateUi
import org.mlm.mages.settings.ThreadUnreadIndicator
import org.mlm.mages.ui.ThreadUnreadUi
import org.mlm.mages.ui.MentionProfileUi
import org.mlm.mages.ui.ReactionDetail
import org.mlm.mages.ui.ReactionUser
import org.mlm.mages.ui.theme.Durations
import org.mlm.mages.ui.RoomUiState
import org.mlm.mages.ui.AttachmentDownloadUi
import org.mlm.mages.ui.ScheduledMessage
import org.mlm.mages.ui.mergeScheduledMessages
import org.mlm.mages.ui.components.AttachmentData
import org.mlm.mages.ui.isEditableBy
import org.mlm.mages.ui.canCancelSend
import org.mlm.mages.ui.components.OutgoingMediaMode
import org.mlm.mages.ui.components.composer.EmoteSuggestion
import org.mlm.mages.ui.components.composer.OutgoingText
import org.mlm.mages.ui.components.composer.SpoilerPlaceholder
import org.mlm.mages.ui.components.composer.captionEditComposerText
import org.mlm.mages.ui.components.composer.composerToPlainBody
import org.mlm.mages.ui.components.composer.editComposerText
import org.mlm.mages.ui.components.composer.isMessageTooLong
import org.mlm.mages.ui.components.composer.parseComposerMarkdown
import org.mlm.mages.ui.components.composer.emoteSuggestionsFrom
import org.mlm.mages.ui.components.core.emoteMxcUrisFrom
import org.mlm.mages.ui.components.core.firstLinkIn
import org.mlm.mages.ui.components.message.mxcReactionKeys
import org.mlm.mages.ui.components.message.reactionShortcodeFor
import org.mlm.mages.ui.components.message.reactionShortcodesFrom
import org.mlm.mages.matrix.ReactionSummary
import org.mlm.mages.matrix.ImagePackSummary
import org.mlm.mages.ui.util.previewThumbnail
import org.mlm.mages.ui.util.emoteToCache
import org.mlm.mages.ui.util.isAnimatedImageMime
import org.mlm.mages.ui.util.mimeToExtension
import org.mlm.mages.ui.util.nowMs
import org.mlm.mages.ui.viewmodel.RoomViewModel.Event.*
import org.mlm.mages.ui.util.richTextFromMarkdown
import kotlin.collections.map
import org.jetbrains.compose.resources.getString
import mages.shared.generated.resources.Res

class RoomViewModel(
    protected override val service: MatrixService,
    private val savedStateHandle: SavedStateHandle
) : MemberActionViewModel<RoomUiState> (
    RoomUiState(
        roomId = savedStateHandle.get<String>("roomId") ?: "",
        roomName = savedStateHandle.get<String>("roomName") ?: "",
        roomAvatarUrl = savedStateHandle.get<String>("roomAvatarUrl") ?: "",
    )
) {
    constructor(
        service: MatrixService,
        roomId: String,
        roomName: String
    ) : this(
        service = service,
        savedStateHandle = SavedStateHandle(mapOf("roomId" to roomId, "roomName" to roomName))
    )

    override val myUserId: String? get() = currentState.myUserId

    override val memberRoomId: String get() = currentState.roomId

    override fun memberSelectionBlocked(): Boolean = currentState.isSelectionMode

    override fun memberFallbackEvents(): List<MessageEvent> = currentState.allEvents

    override suspend fun sendError(message: String) {
        _events.send(Event.ShowError(message))
    }

    override suspend fun sendSuccess(message: String) {
        _events.send(Event.ShowSuccess(message))
    }

    override suspend fun sendNavigateToRoom(roomId: String, title: String) {
        _events.send(Event.NavigateToRoom(roomId, title))
    }

    private fun MessageActionState.toUi(): MessageActionStateUi =
        MessageActionStateUi(
            edit = edit.toUi(),
            delete = delete.toUi(),
            pin = pin.toUi(),
            unpin = unpin.toUi(),
            react = react.toUi(),
        )

    private suspend fun loadRoomIdentity() {
        val roomId = currentState.roomId
        try {
            val profile = service.port.roomProfile(roomId) ?: return
            roomClass = profile.roomClass()
            lastRoomAvatarMxc = profile.avatarUrl
            roomIsPublic = profile.isPublic
            updateState {
                copy(
                    isDm = profile.isDm,
                    memberCount = profile.memberCount,
                    roomAvatarUrl = if (profile.avatarUrl == null) null else roomAvatarUrl,
                    roomName = profile.name
                )
            }
            refreshAllUsersVerified()
            recomputeVisibleEvents()

            profile.avatarUrl?.let { url ->
                launch {
                    val path = service.avatars.resolve(url, px = 96, crop = true)
                    if (path != null && currentState.roomId == roomId) {
                        updateState { copy(roomAvatarUrl = path) }
                    }
                }
            }
        } finally {
            updateState { copy(identityKnown = true) }
        }
    }

    /** Reads every member's identity, so only private rooms are checked. */
    fun refreshAllUsersVerified() {
        if (roomIsPublic != false) return
        val roomId = currentState.roomId
        launch {
            val verified = runSafe { service.port.allUsersVerified(roomId) } ?: false
            if (currentState.roomId != roomId) return@launch
            updateState { copy(allUsersVerified = verified) }
        }
    }

    private suspend fun refreshRoomActionState() {        val actionState = runSafe { service.port.roomActionState(currentState.roomId) } ?: return
        updateState {
            copy(
                voiceCallAction = actionState.voiceCall.toUi(),
                videoCallAction = actionState.videoCall.toUi(),
                sendMessageAction = actionState.sendMessage.toUi(),
                sendReactionAction = actionState.sendReaction.toUi(),
                editNameAction = actionState.editName.toUi(),
                editTopicAction = actionState.editTopic.toUi(),
                inviteAction = actionState.invite.toUi(),
                manageSettingsAction = actionState.manageSettings.toUi(),
                redactOthersAction = actionState.redactOthers.toUi(),
                pinAction = actionState.pin.toUi(),
            )
        }
    }

    private suspend fun refreshMessageActionState(event: MessageEvent) {
        val eventId = event.eventId ?: return
        val senderId = event.sender
        val actionState = runSafe {
            service.port.messageActionState(currentState.roomId, eventId, senderId)
        } ?: return

        updateState {
            copy(
                selectedMessageActions = actionState.toUi(),
                selectedMessageActionEventId = eventId,
            )
        }
    }

    fun showMessageActions(event: MessageEvent) {
        launch { refreshMessageActionState(event) }
    }

    fun clearSelectedMessageActions() {
        updateState { copy(selectedMessageActions = null, selectedMessageActionEventId = null) }
    }

    // One-time events
    sealed class Event {
        data class ShowError(val message: String) : Event()
        data class ShowSuccess(val message: String) : Event()
        data class NavigateToThread(val roomId: String, val eventId: String, val roomName: String, val focusedEventId: String? = null) : Event()
        data class NavigateToRoom(val roomId: String, val name: String) : Event()
        data object NavigateBack : Event()
        data object NavigateToDeveloperTools : Event()
        data object CrashApp : Event()
        data class RoomUnavailable(val roomId: String) : Event()

        data class ShareMessage(
            val text: String?,
            val filePath: String?,
            val mimeType: String?
        ) : Event()

        data class JumpToEvent(val eventId: String) : Event()
        data class JumpToEventScrolled(val eventIndex: Int) : Event()
        data object JumpSeekEnded : Event()

        data class OpenForwardPicker(val sourceRoomId: String, val eventIds: List<String>) : Event()

        data class ShareContentEvent(val content: ShareContent) : Event()

        data class ShowProgress(val current: Int, val total: Int, val label: String) : Event()
    }

    private val _events = Channel<Event>(Channel.BUFFERED)
    val events = _events.receiveAsFlow()

    private var typingToken: ULong? = null
    private var ownReceiptToken: ULong? = null
    private var roomCallStateToken: ULong? = null
    private var roomStateToken: ULong? = null
    private var accountDataToken: ULong? = null
    private var retentionToken: ULong? = null
    private var roomMembershipToken: ULong? = null
    private var lastRoomAvatarMxc: String? = null
    private var localCallActiveForRoom = false
    private var remoteCallActiveForRoom = false
    private var localCallIsAudioForRoom: Boolean? = null
    private var remoteCallIsAudioForRoom: Boolean? = null
    private var remoteCallParticipants: List<String> = emptyList()
    private var dmPeer: String? = null
    private var uploadJob: Job? = null
    private var uploadTxnId: String? = null
    private var typingJob: Job? = null
    private var draftJob: Job? = null
    private var composerTouched = false
    private var pendingReadEventIds = emptyList<String>()
    private var readRefresh = 0L
    private var searchJob: Job? = null
    private var paginationRecomputeJob: Job? = null
    private var catchUpTimeoutJob: Job? = null
    private var threadUnreadJob: Job? = null

    private var roomClass: RoomClass = RoomClass.PrivateGroup

    /** Null until the profile is loaded, and unknown rooms are never scanned. */
    private var roomIsPublic: Boolean? = null

    // Track which event IDs we've checked via API for additional thread replies
    // (beyond what's visible in timeline)
    private val checkedThreadRootsViaApi = mutableSetOf<String>()

    private val settingsRepo: SettingsRepository<AppSettings> by inject()


    private val callManager: CallManager by inject()

    private val recentEmoji: RecentEmojiStore by inject()

    private val spaceNotificationScopes: SpaceNotificationScopeStore by inject()

    private val liveLocationSession = LiveLocationSession()
    private val syncedActiveBeaconIds = MutableStateFlow<Set<String>>(emptySet())
    private var liveLocationBeaconToken: ULong? = null
    private val paginateLock = Mutex()
    private val thumbnailFetchInFlight = mutableSetOf<String>()
    private val audioFetchInFlight = mutableSetOf<String>()
    private val linkPreviewFetchInFlight = mutableSetOf<String>()
    private val previewPathByMxc = mutableMapOf<String, String>()
    private val previewLock = Mutex()
    private val previewInFlight = mutableMapOf<String, CompletableDeferred<String?>>()

    init {
        LiveLocationSharingCoordinator.onLocationDispatched = { lat, lon ->
            run {
                val myUserId = currentState.myUserId ?: return@run
                updateState {
                    val existing = liveLocationShares[myUserId]
                    copy(liveLocationShares = liveLocationShares + (myUserId to LiveLocationShare(
                        userId = myUserId,
                        geoUri = "geo:$lat,$lon",
                        tsMs = nowMs(),
                        isLive = true,
                        beaconInfoEventId = existing?.beaconInfoEventId ?: "",
                        endTimestampMs = existing?.endTimestampMs ?: 0L,
                    )))
                }
            }
        }
        LiveLocationSharingCoordinator.onError = { message ->
            viewModelScope.launch {
                updateState { copy(liveLocationError = message) }
                _events.send(Event.ShowError(message))
            }
        }
    }

    private val settings = settingsRepo.flow
        .stateIn(viewModelScope, SharingStarted.Eagerly, AppSettings())

    init {
        observeScheduled(settings, currentState.roomId, {
            service.port.listDelayedEvents().getOrDefault(emptyList())
        }) { merged ->
            updateState { copy(scheduledMessages = merged) }
        }
    }

    private val deletedMessageVisibility = DeletedMessageVisibility { nowMs() }
    private var deletedMessageExpiryJob: Job? = null
    private var deletedMessageExpiryAtMs: Long? = null

    private companion object {
        const val MESSAGE_INFO_READERS_LIMIT = 100
        const val MAX_REACTION_PROFILE_FETCHES = 50
        const val MAX_REACTION_AVATARS = 100
        const val JUMP_SYNC_SETTLE_MS = 120L
        const val JUMP_SYNC_SETTLE_CYCLES = 18
        const val JUMP_MAX_PAGES = 30
        const val JUMP_SNAPSHOT_TIMEOUT_MS = 15_000L
        const val JUMP_PAGE_SETTLE_TIMEOUT_MS = 10_000L
        const val JUMP_PAGINATE_POLL_MS = 50L
        const val THREAD_UNREAD_REFRESH_MS = 15_000L

        /** Custom emotes render at 32dp, so this covers high-density screens. */
        const val EMOTE_PX = 128

        const val THUMBNAIL_FETCH_ATTEMPTS = 3
    }

    private fun effectiveDeletedRetentionMs(): Long? {
        val local = settings.value.hideDeletedMessagesAfter.toRetentionMs()
        val server = currentState.serverRetentionMs
        return when {
            server == null -> local
            local == null -> server
            else -> minOf(local, server)
        }
    }

    private fun filteredVisibleEvents(items: List<MessageEvent>): List<MessageEvent> =
        deletedMessageVisibility.visible(
            items
                .withoutThreadReplies()
                .applySystemEventVisibility(roomClass, settings.value.toSystemEventVisibilitySettings()),
            effectiveDeletedRetentionMs(),
        )

    private fun filteredDeltaEvents(items: List<MessageEvent>): List<MessageEvent> =
        deletedMessageVisibility.visible(
            items.applySystemEventVisibility(roomClass, settings.value.toSystemEventVisibilitySettings()),
            effectiveDeletedRetentionMs(),
        )

    private fun recomputeVisibleEvents() {
        updateState {
            copy(events = filteredVisibleEvents(allEvents))
        }
        recomputeDerived()
        armDeletedMessageTimer()
    }

    private fun armDeletedMessageTimer() {
        val retentionMs = effectiveDeletedRetentionMs()
        val nextHideAtMs =
            retentionMs?.let { deletedMessageVisibility.nextHideAtMs(currentState.allEvents, it) }

        if (nextHideAtMs == deletedMessageExpiryAtMs && deletedMessageExpiryJob?.isActive == true) {
            return
        }

        deletedMessageExpiryJob?.cancel()
        deletedMessageExpiryAtMs = nextHideAtMs

        if (nextHideAtMs == null) return

        deletedMessageExpiryJob = viewModelScope.launch {
            delay((nextHideAtMs - nowMs()).coerceAtLeast(1L))
            recomputeVisibleEvents()
        }
    }

    private var messageInfoRequestVersion: Long = 0L

    private fun isCurrentMessageInfoRequest(version: Long, eventId: String): Boolean {
        return version == messageInfoRequestVersion &&
                currentState.showMessageInfo &&
                currentState.messageInfoEvent?.eventId == eventId
    }

    init {
        initialize()
    }

    private fun initialize() {
        launch {
            observeTimeline()
        }
        launch {
            loadRoomEncryption()
            loadImagePacks()
        }
        launch {
            runCatching { service.portOrNull?.enterForeground() }
            service.portOrNull?.subscribeToVisibleRooms(listOf(currentState.roomId))
                ?.onFailure { Logger.w("Failed to subscribe room for full timeline: ${it.message}") }
            runCatching { service.startSupervisedSync() }
        }
        launch {
            service.syncStatus.collect { status ->
                if (status == null) return@collect
                Logger.d("Room ${currentState.roomId} sync=${status.phase} catchingUp=${currentState.isCatchingUp}")
            }
        }
        launch {
            var firstAccount = true
            service.activeAccount.collect {
                if (firstAccount) {
                    firstAccount = false
                    return@collect
                }
                updateState { copy(avatarByUserId = emptyMap(), avatarUrlByUserId = emptyMap()) }
                refreshRoomMembers()
            }
        }
        observeTyping()
        observeOwnReceipt()
        observeRoomCallState()
        observeRoomInfo()
        observeRoomStateEvents()
        observeAccountData()
        observeRoomRetention()
        observeRoomMembership()
        loadNotificationMode()
        loadUpgradeInfo()
        loadPinnedEvents()

        launch {
            settings
                .map { it.toSystemEventVisibilitySettings() }
                .distinctUntilChanged()
                .collect {
                    recomputeVisibleEvents()
                }
        }

        launch {
            val roomId = currentState.roomId

            val myUserId = service.port.whoami()
            updateState { copy(myUserId = myUserId) }
            if (LiveLocationSharingCoordinator.isSharing(roomId) && myUserId != null) {
                val beaconId = LiveLocationSharingCoordinator.beaconEventId(roomId) ?: ""
                updateState {
                    copy(liveLocationShares = liveLocationShares + (myUserId to LiveLocationShare(
                        userId = myUserId,
                        geoUri = "",
                        tsMs = nowMs(),
                        isLive = true,
                        beaconInfoEventId = beaconId,
                    )))
                }
            }
            dmPeer = service.port.dmPeerUserId(roomId)

            val subToken = service.port.observeLiveLocation(roomId) { shares ->
                updateState {
                    val oldShares = liveLocationShares
                    val myUserId = currentState.myUserId
                    val now = nowMs()
                    val merged = mutableMapOf<String, LiveLocationShare>()
                    for (share in shares) {
                        val isExpired = share.endTimestampMs > 0L && share.endTimestampMs <= now
                        val isActuallyLive = share.isLive && !isExpired
                        if (isActuallyLive) {
                            if (share.userId == myUserId) {
                                val current = oldShares[myUserId]
                                if (current != null && current.geoUri.isNotBlank() && share.geoUri.isBlank()) {
                                    merged[myUserId] = current.copy(tsMs = now, endTimestampMs = share.endTimestampMs)
                                } else {
                                    merged[myUserId] = share
                                }
                            } else {
                                merged[share.userId] = share
                            }
                        }
                    }
                    copy(liveLocationShares = merged)
                }
            }
            updateState { copy(liveLocationSubToken = subToken) }

            liveLocationBeaconToken = service.port.subscribeToOwnBeaconInfoUpdates { update ->
                if (update.roomId == roomId) {
                    syncedActiveBeaconIds.update { current ->
                        if (update.live) current + update.eventId else current - update.eventId
                    }
                    if (!update.live) {
                        val currentEventId = LiveLocationSharingCoordinator.beaconEventId(roomId)
                        if (currentEventId != null && update.eventId == currentEventId) {
                            viewModelScope.launch {
                                LiveLocationSharingCoordinator.stopShare(roomId)
                            }
                        }
                    }
                }
            }

            settingsRepo.update { it.copy(lastOpenedRoomId = roomId) }

            val savedDraft = loadDraft(roomId)
            if (!savedDraft.isNullOrBlank()) {
                updateState {
                    val pristine = !composerTouched &&
                        input.isEmpty() &&
                        editing == null &&
                        attachments.isEmpty()
                    if (pristine) copy(input = savedDraft) else this
                }
            }

            refreshRoomActionState()

            loadRoomIdentity()

            val members = runSafe { service.port.listMembers(roomId) }.orEmpty()
            if (members.isNotEmpty()) {
                updateState { copy(roomMembers = members) }
                prefetchSenderAvatars(currentState.allEvents)
            }
        }

        launch {
            callManager.call.collect { callState ->
                localCallActiveForRoom = callState?.roomId == currentState.roomId
                localCallIsAudioForRoom = callState
                    ?.takeIf { it.roomId == currentState.roomId }
                    ?.isAudio
                recomputeActiveCall()
            }
        }
    }

    private fun recomputeActiveCall() {
        val activeIsAudio = when {
            localCallActiveForRoom -> localCallIsAudioForRoom
            remoteCallActiveForRoom -> remoteCallIsAudioForRoom
            else -> null
        }
        updateState {
            copy(
                hasActiveCallForRoom = localCallActiveForRoom || remoteCallActiveForRoom,
                isLocalCallActiveForRoom = localCallActiveForRoom,
                callParticipantsForRoom = remoteCallParticipants,
                activeCallIsAudioForRoom = activeIsAudio
            )
        }
    }

    //  UI Sheet Toggles

    fun showAttachmentPicker() = updateState { copy(showAttachmentPicker = true) }
    fun hideAttachmentPicker() = updateState { copy(showAttachmentPicker = false) }

    fun showStickerPicker() {
        updateState {
            copy(
                showStickerPicker = true,
                showAttachmentPicker = false,
                isLoadingImagePacks = true
            )
        }
        launch {
            loadRoomEncryption()
            loadImagePacks()
        }
    }

    fun refreshImagePacks() {
        launch { loadImagePacks() }
    }

    private suspend fun loadRoomEncryption() {
        val encrypted = service.port.roomProfile(currentState.roomId)?.isEncrypted == true
        updateState { copy(isRoomEncrypted = encrypted) }
    }

    private suspend fun loadImagePacks() {
        val packs = service.port.listImagePacks(currentState.roomId)
        updateState {
            copy(
                imagePacks = packs,
                isLoadingImagePacks = false
            )
        }
    }

    fun setPackEnabled(pack: ImagePackSummary, enabled: Boolean) {
        val packId = pack.packId
        if (packId in currentState.packIdsBeingUpdated) return
        updateState {
            copy(
                packIdsBeingUpdated = packIdsBeingUpdated + packId,
                imagePacks = imagePacks.map {
                    if (it.packId == packId) it.copy(isGlobal = enabled) else it
                },
                discoveredPacks = discoveredPacks?.map {
                    if (it.packId == packId) it.copy(isGlobal = enabled) else it
                }
            )
        }
        launch {
            service.port.setImagePackEnabled(pack.sourceRoom, pack.stateKey, enabled)
                .onSuccess { _events.send(Event.ShowSuccess(getString(Res.string.updated))) }
                .onFailure {
                    updateState {
                        copy(
                            imagePacks = imagePacks.map {
                                if (it.packId == packId) it.copy(isGlobal = !enabled) else it
                            },
                            discoveredPacks = discoveredPacks?.map {
                                if (it.packId == packId) it.copy(isGlobal = !enabled) else it
                            }
                        )
                    }
                    _events.send(Event.ShowError(getString(Res.string.failed_to_update_sticker_pack)))
                }
            updateState { copy(packIdsBeingUpdated = packIdsBeingUpdated - packId) }
        }
    }

    fun discoverPacks() {
        if (currentState.isDiscoveringPacks) return
        if (currentState.discoveredPacks != null) {
            refreshDiscoveredPacks()
            return
        }
        launch {
            updateState { copy(isDiscoveringPacks = true) }
            val cached = runSafe { service.port.listAllImagePacks(refresh = false) }.orEmpty()
            updateState { copy(discoveredPacks = cached) }
            val fresh = runSafe { service.port.listAllImagePacks(refresh = true) }.orEmpty()
            updateState { copy(discoveredPacks = fresh, isDiscoveringPacks = false) }
        }
    }

    fun refreshDiscoveredPacks() {
        if (currentState.isDiscoveringPacks) return
        launch {
            updateState { copy(isDiscoveringPacks = true) }
            val fresh = runSafe { service.port.listAllImagePacks(refresh = true) }.orEmpty()
            updateState { copy(discoveredPacks = fresh, isDiscoveringPacks = false) }
        }
    }

    fun hideStickerPicker() = updateState { copy(showStickerPicker = false) }

    /**
     * Resolves a preview path for a pack image, preferring the thumbnail the
     * pack author declared. Paths are cached per media URI because the picker
     * re-resolves its grid every time it opens.
     */
    suspend fun packImagePreview(thumbnailMxcUri: String?, mxcUrl: String): String? =
        packImagePreview(thumbnailMxcUri, mxcUrl, null)

    suspend fun packImagePreview(
        thumbnailMxcUri: String?,
        mxcUrl: String,
        mime: String?,
        full: Boolean = false,
    ): String? {
        val original = full || isTgsSticker(mime, mxcUrl) || isAnimatedImageMime(mime)
        val source = if (original) mxcUrl else thumbnailMxcUri ?: mxcUrl
        val key = if (original) "full:$source" else source
        val request = previewLock.withLock {
            previewPathByMxc[key]?.let { return it }
            previewInFlight.getOrPut(key) {
                CompletableDeferred<String?>().also { startPreviewFetch(key, source, mime, original, it) }
            }
        }
        return request.await()
    }

    private fun startPreviewFetch(
        key: String,
        source: String,
        mime: String?,
        original: Boolean,
        request: CompletableDeferred<String?>,
    ) {
        launch {
            val path = if (original) {
                service.downloadStickerToCache(StickerInfo(mxcUri = source, mime = mime)).getOrNull()
            } else {
                service.port.packImageToCache(source, 128, 128).getOrNull()
            }
            previewLock.withLock {
                if (path != null) previewPathByMxc[key] = path
                previewInFlight.remove(key)
            }
            request.complete(path)
        }
    }

    fun sendPackSticker(image: ImagePackImageEntry, threadRootEventId: String? = null) {
        val roomId = currentState.roomId
        val body = image.body?.takeIf { it.isNotBlank() } ?: image.shortcode
        hideStickerPicker()
        launch {
            val sent = service.port.sendStickerMxc(
                roomId,
                image.mxcUrl,
                body,
                image.infoJson,
                threadRootEventId
            )
            if (!sent) {
                _events.send(Event.ShowError(getString(Res.string.failed_to_send_sticker)))
            }
        }
    }

    fun showPollCreator() = updateState { copy(showPollCreator = true, showAttachmentPicker = false) }
    fun hidePollCreator() = updateState { copy(showPollCreator = false, editingPoll = null, editing = null) }

    fun showShareLocation() {
        updateState { copy(showShareLocation = true, showAttachmentPicker = false) }
        launch {
            val locationResult = LiveLocationProvider().getCurrentLocation()
            if (locationResult is LocationResult.Success) {
                updateState {
                    copy(
                        shareLocationInitialLat = locationResult.location.latitude,
                        shareLocationInitialLon = locationResult.location.longitude,
                    )
                }
            }
        }
    }
    fun hideShareLocation() = updateState { copy(showShareLocation = false, isSendingShareLocation = false, shareLocationInitialLat = null, shareLocationInitialLon = null) }

    fun sendStaticLocation(lat: Double, lon: Double) {
        launch {
            updateState { copy(isSendingShareLocation = true) }
            val geoUri = "geo:$lat,$lon"
            val result = service.port.sendStaticLocation(currentState.roomId, geoUri)
            if (result.isSuccess) {
                _events.send(Event.ShowSuccess(getString(Res.string.location_shared)))
                updateState { copy(showShareLocation = false, isSendingShareLocation = false) }
            } else {
                val msg = result.exceptionOrNull()?.message ?: getString(Res.string.failed_to_share_location)
                _events.send(Event.ShowError(msg))
                updateState { copy(isSendingShareLocation = false) }
            }
        }
    }

    fun showLiveLocation() = updateState {
        copy(showLiveLocation = true, showAttachmentPicker = false, liveLocationError = null)
    }
    fun hideLiveLocation() = updateState {
        copy(showLiveLocation = false, isLiveLocationLoading = false, liveLocationError = null)
    }
    fun showLiveLocationMap() = updateState { copy(showLiveLocationMap = true) }
    fun hideLiveLocationMap() = updateState { copy(showLiveLocationMap = false) }

    fun showStaticLocationViewer(lat: Double, lon: Double) = updateState {
        copy(showStaticLocationViewer = true, staticLocationViewerLat = lat, staticLocationViewerLon = lon)
    }
    fun hideStaticLocationViewer() = updateState { copy(showStaticLocationViewer = false) }

    fun showNotificationSettings() = updateState { copy(showNotificationSettings = true) }
    fun hideNotificationSettings() = updateState { copy(showNotificationSettings = false) }

    fun setInput(value: String) {
        composerTouched = true
        updateState { copy(input = value) }

        // Text typed for an edit belongs to that message, never to the room draft.
        val composingEdit = currentState.editing != null || currentState.editingPoll != null
        if (!composingEdit) {
            draftJob?.cancel()
            draftJob = launch {
                delay(Durations.draftSaveDebounce)
                saveDraft(currentState.roomId, value)
            }
        }

        // only network typing notices are gated
        if (!settings.value.typingIndicatorsForRoom(currentState.roomId)) return

        typingJob?.cancel()
        typingJob = launch {
            if (value.isBlank()) {
                runSafe { service.port.setTyping(currentState.roomId, false) }
            } else {
                runSafe { service.port.setTyping(currentState.roomId, true) }
                delay(Durations.typingTimeout)
                runSafe { service.port.setTyping(currentState.roomId, false) }
            }
        }
    }

    private suspend fun rememberScheduled(
        delayId: String,
        body: String,
        delayMs: Long,
        cancelOnReply: Boolean,
        kind: String = "text",
        formattedBody: String? = null,
        attachmentJson: String? = null,
        pollQuestion: String? = null,
        pollAnswers: List<String> = emptyList(),
        pollMaxSelections: Int = 1,
        eventType: String? = null,
        contentJson: String? = null,
    ) {
        val json = kotlinx.serialization.json.Json
        settingsRepo.update { settings ->
            val existing = runCatching {
                json.decodeFromString<List<ScheduledMessage>>(settings.scheduledMessagesJson)
            }.getOrDefault(emptyList())
            val now = nowMs()
            val entry = ScheduledMessage(
                delayId = delayId,
                roomId = currentState.roomId,
                body = body,
                sendAtMs = now + delayMs,
                createdAtMs = now,
                cancelOnReply = cancelOnReply,
                kind = kind,
                formattedBody = formattedBody,
                attachmentJson = attachmentJson,
                pollQuestion = pollQuestion,
                pollAnswers = pollAnswers,
                pollMaxSelections = pollMaxSelections,
                eventType = eventType,
                contentJson = contentJson,
            )
            settings.copy(scheduledMessagesJson = json.encodeToString(existing + entry))
        }
    }

    private suspend fun scheduleEntry(
        entry: ScheduledMessage,
        delayMs: Long,
        body: String = entry.body,
    ): Result<String> = runCatchingResult {
        when (entry.kind) {
            "attachment" -> {
                val json = kotlinx.serialization.json.Json
                val attachment = json.decodeFromString<AttachmentInfo>(
                    entry.attachmentJson ?: throw IllegalStateException("missing attachment")
                )
                service.port.sendDelayedAttachment(
                    entry.roomId, attachment, body.takeIf { it.isNotBlank() }, entry.formattedBody, delayMs
                )
            }
            "poll" -> service.port.sendDelayedPoll(
                entry.roomId,
                entry.pollQuestion.orEmpty(),
                entry.pollAnswers,
                entry.pollMaxSelections,
                delayMs,
            )
            "raw" -> service.port.sendDelayedRaw(
                entry.roomId,
                entry.eventType ?: throw IllegalStateException("missing event type"),
                entry.contentJson ?: throw IllegalStateException("missing event content"),
                delayMs,
            )
            "text" -> service.port.sendDelayed(entry.roomId, body, entry.formattedBody, delayMs)
            else -> throw IllegalStateException("unknown scheduled kind: ${entry.kind}")
        }
    }

    private suspend fun forgetScheduled(delayId: String) {
        val json = kotlinx.serialization.json.Json
        settingsRepo.update { settings ->
            val existing = runCatching {
                json.decodeFromString<List<ScheduledMessage>>(settings.scheduledMessagesJson)
            }.getOrDefault(emptyList())
            settings.copy(
                scheduledMessagesJson = json.encodeToString(existing.filterNot { it.delayId == delayId })
            )
        }
    }

    fun cancelScheduled(delayId: String) {
        launch {
            if (runCatchingResult { service.port.updateDelayedEvent(delayId, "cancel") }.isSuccess) forgetScheduled(delayId)
        }
    }

    fun sendScheduledNow(entry: ScheduledMessage) {
        launch {
            if (runCatchingResult { service.port.updateDelayedEvent(entry.delayId, "send") }.isSuccess) forgetScheduled(entry.delayId)
        }
    }

    fun editScheduled(entry: ScheduledMessage) {
        launch {
            if (runCatchingResult { service.port.updateDelayedEvent(entry.delayId, "cancel") }.isSuccess) {
                forgetScheduled(entry.delayId)
                updateState { copy(input = entry.body, editingScheduled = entry) }
            }
        }
    }

    fun confirmScheduledEdit() {
        val s = currentState
        val entry = s.editingScheduled ?: return
        val text = s.input.trim()
        if (text.isBlank()) return
        val delayMs = (entry.sendAtMs - entry.createdAtMs).coerceAtLeast(60_000L)
        updateState { copy(input = "", editingScheduled = null) }
        launch {
            saveDraft(s.roomId, "")
            runCatchingResult { service.port.sendDelayed(s.roomId, text, null, delayMs) }.onSuccess { delayId ->
                rememberScheduled(delayId, text, delayMs, entry.cancelOnReply)
            }.onFailure { error ->
                updateState { copy(input = text, editingScheduled = entry) }
                saveDraft(s.roomId, text)
                _events.send(Event.ShowError(error.message ?: getString(Res.string.send_failed)))
            }
        }
    }

    fun rescheduleScheduled(entry: ScheduledMessage, delayMs: Long, cancelOnReply: Boolean) {
        launch {
            if (!service.port.updateDelayedEvent(entry.delayId, "cancel").isSuccess) return@launch
            scheduleEntry(entry, delayMs).onSuccess { delayId ->
                forgetScheduled(entry.delayId)
                rememberScheduled(
                    delayId = delayId,
                    body = entry.body,
                    delayMs = delayMs,
                    cancelOnReply = cancelOnReply,
                    kind = entry.kind,
                    formattedBody = entry.formattedBody,
                    attachmentJson = entry.attachmentJson,
                    pollQuestion = entry.pollQuestion,
                    pollAnswers = entry.pollAnswers,
                    pollMaxSelections = entry.pollMaxSelections,
                    eventType = entry.eventType,
                    contentJson = entry.contentJson,
                )
            }
        }
    }

    suspend fun checkSendLaterSupport(): Boolean {
        val port = service.portOrNull ?: return false
        val supported = runSafe { port.supportsDelayedEvents() }?.getOrNull()
        if (port !== service.portOrNull) return false
        if (supported == true) return true

        val message = if (supported == false) Res.string.send_later_unsupported else Res.string.unknown_error
        _events.send(Event.ShowError(getString(message)))
        return false
    }

    fun sendDelayed(delayMs: Long, cancelOnReply: Boolean = true) {
        val s = currentState
        val text = s.input.trim()
        val attachment = s.attachments.firstOrNull()
        if (text.isBlank() && attachment == null) return
        if (s.attachments.size > 1) {
            launch { _events.send(Event.ShowError(getString(Res.string.schedule_one_attachment))) }
            return
        }
        updateState { copy(input = "", attachments = emptyList()) }
        draftJob?.cancel()
        launch {
            saveDraft(s.roomId, "")
            val outgoing = text.takeIf { it.isNotBlank() }?.toOutgoingText()
            val result: Result<String> = runCatchingResult {
                if (attachment != null) {
                    val json = service.port.uploadAttachmentForDelayed(
                        attachment.path,
                        attachment.mimeType,
                        attachment.fileName,
                    ).getOrThrow()
                    val info = kotlinx.serialization.json.Json.decodeFromString<AttachmentInfo>(json)
                    service.port.sendDelayedAttachment(
                        s.roomId, info, outgoing?.body, outgoing?.formattedBody, delayMs
                    )
                } else {
                    service.port.sendDelayed(s.roomId, outgoing?.body.orEmpty(), outgoing?.formattedBody, delayMs)
                }
            }
            result.onSuccess { delayId ->
                rememberScheduled(
                    delayId = delayId,
                    body = outgoing?.body ?: attachment?.fileName.orEmpty(),
                    delayMs = delayMs,
                    cancelOnReply = cancelOnReply,
                    kind = if (attachment != null) "attachment" else "text",
                    formattedBody = outgoing?.formattedBody,
                )
                _events.send(Event.ShowSuccess("Scheduled message: $delayId (cancel with /latercancel $delayId)"))
            }.onFailure { error ->
                updateState { copy(input = text, attachments = s.attachments) }
                saveDraft(s.roomId, text)
                _events.send(Event.ShowError(error.message ?: getString(Res.string.send_failed)))
            }
        }
    }

    fun schedulePoll(question: String, answers: List<String>, maxSelections: Int, delayMs: Long, cancelOnReply: Boolean = true) {
        val q = question.trim()
        val opts = answers.map { it.trim() }.filter { it.isNotBlank() }
        if (q.isBlank() || opts.size < 2) return
        val limit = maxSelections.coerceIn(1, opts.size)
        val roomId = currentState.roomId
        launch {
            runCatchingResult { service.port.sendDelayedPoll(roomId, q, opts, limit, delayMs) }.onSuccess { delayId ->
                rememberScheduled(
                    delayId = delayId,
                    body = q,
                    delayMs = delayMs,
                    cancelOnReply = cancelOnReply,
                    kind = "poll",
                    pollQuestion = q,
                    pollAnswers = opts,
                    pollMaxSelections = limit,
                )
                _events.send(Event.ShowSuccess("Scheduled message: $delayId (cancel with /latercancel $delayId)"))
            }.onFailure { error ->
                _events.send(Event.ShowError(error.message ?: getString(Res.string.send_failed)))
            }
        }
    }

    private fun scheduleRawEvent(
        eventType: String,
        contentJson: String,
        body: String,
        delayMs: Long,
        cancelOnReply: Boolean,
    ) {
        val roomId = currentState.roomId
        launch {
            runCatchingResult { service.port.sendDelayedRaw(roomId, eventType, contentJson, delayMs) }.onSuccess { delayId ->
                rememberScheduled(
                    delayId = delayId,
                    body = body,
                    delayMs = delayMs,
                    cancelOnReply = cancelOnReply,
                    kind = "raw",
                    eventType = eventType,
                    contentJson = contentJson,
                )
                _events.send(Event.ShowSuccess("Scheduled event: $delayId"))
            }.onFailure { error ->
                _events.send(Event.ShowError(error.message ?: getString(Res.string.send_failed)))
            }
        }
    }

    fun scheduleReaction(emoji: String, targetEventId: String, delayMs: Long, cancelOnReply: Boolean = true) {
        val json = kotlinx.serialization.json.buildJsonObject {
            put("m.relates_to", kotlinx.serialization.json.buildJsonObject {
                put("rel_type", kotlinx.serialization.json.JsonPrimitive("m.annotation"))
                put("event_id", kotlinx.serialization.json.JsonPrimitive(targetEventId))
                put("key", kotlinx.serialization.json.JsonPrimitive(emoji))
            })
        }
        scheduleRawEvent("m.reaction", json.toString(), emoji, delayMs, cancelOnReply)
    }

    fun schedulePollVote(pollEventId: String, optionId: String, delayMs: Long, cancelOnReply: Boolean = true) {
        val json = kotlinx.serialization.json.buildJsonObject {
            put("org.matrix.msc3381.poll.response", kotlinx.serialization.json.buildJsonObject {
                put("answers", kotlinx.serialization.json.buildJsonArray {
                    add(kotlinx.serialization.json.JsonPrimitive(optionId))
                })
            })
            put("m.relates_to", kotlinx.serialization.json.buildJsonObject {
                put("rel_type", kotlinx.serialization.json.JsonPrimitive("m.reference"))
                put("event_id", kotlinx.serialization.json.JsonPrimitive(pollEventId))
            })
        }
        scheduleRawEvent("org.matrix.msc3381.poll.response", json.toString(), optionId, delayMs, cancelOnReply)
    }

    fun schedulePollEnd(pollEventId: String, delayMs: Long, cancelOnReply: Boolean = true) {
        val json = kotlinx.serialization.json.buildJsonObject {
            put("org.matrix.msc1767.text", kotlinx.serialization.json.JsonPrimitive("Poll ended"))
            put("org.matrix.msc3381.poll.end", kotlinx.serialization.json.buildJsonObject {})
            put("m.relates_to", kotlinx.serialization.json.buildJsonObject {
                put("rel_type", kotlinx.serialization.json.JsonPrimitive("m.reference"))
                put("event_id", kotlinx.serialization.json.JsonPrimitive(pollEventId))
            })
        }
        scheduleRawEvent("org.matrix.msc3381.poll.end", json.toString(), "Poll ended", delayMs, cancelOnReply)
    }

    fun scheduleLocation(geoUri: String, label: String, delayMs: Long, cancelOnReply: Boolean = true) {
        val json = kotlinx.serialization.json.buildJsonObject {
            put("msgtype", kotlinx.serialization.json.JsonPrimitive("m.location"))
            put("body", kotlinx.serialization.json.JsonPrimitive(label))
            put("geo_uri", kotlinx.serialization.json.JsonPrimitive(geoUri))
        }
        scheduleRawEvent("m.room.message", json.toString(), label, delayMs, cancelOnReply)
    }

    fun send() {
        val s = currentState
        val pending = s.attachments
        val hasText = s.input.isNotBlank()

        if (!hasText && pending.isEmpty()) return
        composerTouched = true

        if (settings.value.autoMarkReadTrigger == AutoMarkReadTrigger.OnSend) markRoomSeen()

        // If there are attachments, send them all, then send text
        if (pending.isNotEmpty() && !s.isUploadingAttachment) {
            updateState { copy(attachments = emptyList()) }
            val text = s.input.trim()

            if (hasText) {
                updateState { copy(input = "") }
                draftJob?.cancel()
                launch { saveDraft(s.roomId, "") }
            }

            val canUseCaption = hasText &&
                pending.size == 1 &&
                pending.first().mode == OutgoingMediaMode.Attachment

            val originalInput = s.input
            val replyTo = s.replyingTo

            launch {
                val outgoing = if (hasText) text.toOutgoingText() else null

                if (outgoing != null && isMessageTooLong(outgoing.body, outgoing.formattedBody, s.isRoomEncrypted)) {
                    updateState { copy(input = originalInput, attachments = pending) }
                    saveDraft(s.roomId, originalInput)
                    _events.send(Event.ShowError(getString(Res.string.message_too_long)))
                    return@launch
                }

                if (canUseCaption) {
                    sendAttachmentsInternal(
                        pending,
                        outgoing?.body,
                        outgoing?.formattedBody,
                        replyTo?.eventId
                    )
                    return@launch
                }

                sendAttachmentsInternal(pending, replyToEventId = replyTo?.eventId)
                if (outgoing == null) return@launch

                val result = if (replyTo != null) {
                    service.reply(s.roomId, replyTo.eventId, outgoing.body, outgoing.formattedBody)
                } else {
                    service.sendMessage(s.roomId, outgoing.body, outgoing.formattedBody)
                }
                if (!result.isSuccess) {
                    updateState { copy(input = originalInput) }
                    launch { saveDraft(s.roomId, originalInput) }
                    _events.send(Event.ShowError(result.toUserMessage(if (replyTo != null) getString(Res.string.reply_failed) else getString(Res.string.send_failed))))
                }
                updateState { copy(replyingTo = null, lastOutgoingRead = false) }
            }
            return
        }

        if (hasText) {
            val originalInput = s.input
            val text = s.input.trim()
            updateState { copy(input = "") }
            draftJob?.cancel()
            launch {
                saveDraft(s.roomId, "")
                val replyTo = s.replyingTo

                when (val parsed = SlashCommands.parse(
                        text,
                        settings.value.enableSlashCommands,
                        isInThread = false,
                        developerMode = settings.value.developerMode,
                    )) {
                    ParsedSlashCommand.NotACommand -> Unit
                    is ParsedSlashCommand.Error -> {
                        updateState { copy(input = originalInput) }
                        saveDraft(s.roomId, originalInput)
                        _events.send(Event.ShowError(parsed.message))
                        return@launch
                    }
                    is ParsedSlashCommand.Command -> {
                        val result = executeSlashCommand(parsed.value, replyTo?.eventId)
                        if (!result.isSuccess) {
                            updateState { copy(input = originalInput) }
                            saveDraft(s.roomId, originalInput)
                            _events.send(Event.ShowError(result.toUserMessage(getString(Res.string.send_failed))))
                        }
                        updateState { copy(replyingTo = null, lastOutgoingRead = false) }
                        return@launch
                    }
                }

                val outgoing = text.toOutgoingText()
                if (isMessageTooLong(outgoing?.body.orEmpty(), outgoing?.formattedBody, s.isRoomEncrypted)) {
                    updateState { copy(input = originalInput) }
                    saveDraft(s.roomId, originalInput)
                    _events.send(Event.ShowError(getString(Res.string.message_too_long)))
                    return@launch
                }
                val result = if (replyTo != null) {
                    service.reply(s.roomId, replyTo.eventId, outgoing?.body.orEmpty(), outgoing?.formattedBody)
                } else {
                    service.sendMessage(s.roomId, outgoing?.body.orEmpty(), outgoing?.formattedBody)
                }
                if (!result.isSuccess) {
                    updateState { copy(input = originalInput) }
                    launch { saveDraft(s.roomId, originalInput) }
                    _events.send(Event.ShowError(result.toUserMessage(if (replyTo != null) getString(Res.string.reply_failed) else getString(Res.string.send_failed))))
                }
                updateState { copy(replyingTo = null, lastOutgoingRead = false) }
            }
        }
    }


    private suspend fun executeSlashCommand(
        command: SlashCommand,
        replyToEventId: String?,
    ): Result<Unit> = when (command) {
        is SlashCommand.Send -> {
            val outgoing = if (command.asPlainText) {
                OutgoingText(command.message, null)
            } else {
                command.message.toOutgoingText()
            }
            if (isMessageTooLong(outgoing?.body.orEmpty(), outgoing?.formattedBody, currentState.isRoomEncrypted)) {
                return Result.failure(IllegalStateException(getString(Res.string.message_too_long)))
            }
            service.executeSendCommand(
                roomId = currentState.roomId,
                command = command,
                body = outgoing?.body.orEmpty(),
                formattedBody = outgoing?.formattedBody,
                replyToEventId = replyToEventId,
            )
        }

        is SlashCommand.Ban -> service.port.banUser(currentState.roomId, command.userId, command.reason)
        is SlashCommand.Unban -> service.port.unbanUser(currentState.roomId, command.userId, command.reason)
        is SlashCommand.Kick -> service.port.kickUser(currentState.roomId, command.userId, command.reason)
        is SlashCommand.Invite -> service.port.inviteUser(currentState.roomId, command.userId)
        is SlashCommand.Ignore -> service.port.ignoreUser(command.userId)
        is SlashCommand.Unignore -> service.port.unignoreUser(command.userId)
        is SlashCommand.SetRoomName -> service.port.setRoomName(currentState.roomId, command.name)
        is SlashCommand.SetRoomTopic -> {
            val topic = richTextFromMarkdown(command.topic)
            service.port.setRoomTopic(currentState.roomId, topic.plain, topic.html)
        }
        is SlashCommand.SetDisplayName -> service.port.setDisplayName(command.name)
        is SlashCommand.SetRoomDisplayName -> service.port.setRoomDisplayName(currentState.roomId, command.name)
        is SlashCommand.ShowUser -> {
            selectMemberForAction(command.userId)
            Result.success(Unit)
        }
        is SlashCommand.SendRainbow -> {
            val html = RainbowGenerator.generate(command.message)
            service.sendMessageTyped(currentState.roomId, command.message, html, MessageSendType.Text)
        }
        is SlashCommand.SendRainbowEmote -> {
            val html = RainbowGenerator.generate(command.message)
            service.sendMessageTyped(currentState.roomId, command.message, html, MessageSendType.Emote)
        }
        is SlashCommand.SendSpoiler -> executeSlashCommand(
            SlashCommand.Send("||${command.message}||"),
            replyToEventId,
        )
        is SlashCommand.SendDelayed -> {
            val result = service.port.sendDelayed(
                currentState.roomId,
                command.message,
                null,
                command.delayMs,
            )
            result.onSuccess { delayId ->
                rememberScheduled(delayId, command.message, command.delayMs, true)
                _events.send(Event.ShowSuccess("Scheduled message: $delayId (cancel with /latercancel $delayId)"))
            }
            result.map { }
        }
        is SlashCommand.CancelDelayed -> {
            val result = service.port.updateDelayedEvent(command.delayId, "cancel")
            if (result.isSuccess) forgetScheduled(command.delayId)
            result
        }
        is SlashCommand.JoinRoom -> {
            val joined = service.port.joinByIdOrAlias(command.roomIdOrAlias)
            if (joined.isSuccess) {
                val roomId = runSafe { service.port.resolveRoomId(command.roomIdOrAlias) }
                    ?: command.roomIdOrAlias
                val roomName = runSafe { service.port.roomProfile(roomId) }?.name
                    ?: command.roomIdOrAlias
                _events.send(Event.NavigateToRoom(roomId, roomName))
            }
            joined
        }

        SlashCommand.LeaveRoom -> {
            val left = service.port.leaveRoom(currentState.roomId)
            if (left.isSuccess) _events.send(Event.NavigateBack)
            left
        }

        SlashCommand.DevTools -> {
            _events.send(Event.NavigateToDeveloperTools)
            Result.success(Unit)
        }

        SlashCommand.Crash -> {
            _events.send(Event.CrashApp)
            Result.success(Unit)
        }

        is SlashCommand.SetMyAvatarFromMxc -> service.port.setAvatarFromMxc(command.mxc)

        is SlashCommand.SetRoomAvatarFromMxc ->
            service.port.setRoomAvatarFromMxc(currentState.roomId, command.mxc)

        is SlashCommand.UpgradeRoom -> {
            val result = service.port.upgradeRoom(currentState.roomId, command.version)
            if (result.isSuccess) {
                _events.send(Event.ShowSuccess("Room upgraded to ${command.version}: ${result.getOrThrow()}"))
            }
            result.map { }
        }

        is SlashCommand.DevOnly -> Result.failure(
            IllegalStateException("${command.command} is not available in Mages")
        )
    }

    fun attachFile(data: AttachmentData) {
        updateState {
            copy(
                attachments = attachments + data,
                showAttachmentPicker = false
            )
        }
    }

    fun attachSticker(data: AttachmentData) {
        attachFile(data.copy(
            mode = OutgoingMediaMode.Sticker,
            altText = data.fileName
        ))
    }

    fun removeAttachment(index: Int) {
        updateState {
            copy(attachments = attachments.toMutableList().apply { removeAt(index) })
        }
    }

    //  Reply/Edit

    fun startReply(event: MessageEvent) {
        if (event.eventId.isBlank()) return
        updateState { copy(replyingTo = event) }
    }
    fun cancelReply() = updateState { copy(replyingTo = null) }

    fun startEdit(event: MessageEvent) {
        when {
            event.pollData != null -> startEditPoll(event)
            event.attachment != null -> startEditCaption(event)
            else -> updateState {
                copy(editing = event, editingPoll = null, input = event.editComposerText())
            }
        }
    }

    fun startEditPoll(event: MessageEvent) = updateState {
        copy(editing = event, editingPoll = event, input = "")
    }

    fun startEditCaption(event: MessageEvent) = updateState {
        copy(editing = event, editingPoll = null, input = event.captionEditComposerText())
    }

    fun startRemoveCaption(event: MessageEvent) {
        updateState { copy(editing = event, editingPoll = null, input = "") }
        confirmEdit()
    }

    fun cancelEdit() = updateState {
        copy(editing = null, editingPoll = null, editingScheduled = null, input = "")
    }

    fun startEditLatestEditable() {
        val s = currentState
        val event = s.allEvents.lastOrNull { it.isEditableBy(s.myUserId) } ?: return
        when {
            event.pollData != null -> {
                startEditPoll(event)
                showPollCreator()
            }
            else -> startEdit(event)
        }
    }

    fun confirmEdit() {
        val s = currentState
        val target = s.editing ?: return
        if (s.editingPoll != null) return
        val rawInput = s.input.trim()
        val isCaptionEdit = target.attachment != null
        if (!isCaptionEdit && rawInput.isBlank()) return

        launch {
            val outgoing = rawInput.toOutgoingText()
            if (isMessageTooLong(outgoing?.body.orEmpty(), outgoing?.formattedBody, s.isRoomEncrypted)) {
                _events.send(Event.ShowError(getString(Res.string.message_too_long)))
                return@launch
            }
            val result = if (isCaptionEdit) {
                val caption = rawInput.takeIf { it.isNotBlank() }
                service.port.editCaption(
                    s.roomId,
                    target.eventId,
                    caption,
                    outgoing?.formattedBody.takeIf { caption != null }
                )
            } else {
                service.edit(
                    s.roomId,
                    target.eventId,
                    outgoing?.body.orEmpty(),
                    outgoing?.formattedBody,
                    isEmote = target.eventType == EventType.Emote,
                )
            }
            if (result.isSuccess) {
                updateState {
                    val idx = allEvents.indexOfFirst { it.eventId == target.eventId }
                    if (idx == -1) {
                        copy(editing = null, editingPoll = null, input = "")
                    } else {
                        val updated = allEvents[idx].copy(
                            body = if (isCaptionEdit) {
                                captionOrFallback(rawInput, target)
                            } else {
                                outgoing?.body.orEmpty()
                            },
                            formattedBody = outgoing?.formattedBody,
                            isEdited = true,
                        )
                        val newAll = allEvents.toMutableList().also { it[idx] = updated }
                        copy(
                            allEvents = newAll,
                            events = filteredVisibleEvents(newAll).dedupByItemId(),
                            editing = null,
                            editingPoll = null,
                            input = ""
                        )
                    }
                }
                _events.send(Event.ShowSuccess(if (isCaptionEdit) getString(Res.string.caption_saved) else getString(Res.string.message_edited)))
            } else {
                _events.send(Event.ShowError(result.toUserMessage(getString(Res.string.could_not_save_the_edit_try_again))))
            }
        }
    }

    private fun captionOrFallback(caption: String, event: MessageEvent): String =
        caption.ifBlank { event.attachment?.fileName ?: event.body }

    private suspend fun String.toOutgoingText(): OutgoingText? =
        parseComposerMarkdown(this, currentState.imagePacks.flatMap { it.images })?.let { parsed ->
            val placeholder = if (parsed.hasSpoilers) SpoilerPlaceholder.upload(service.port) else null
            OutgoingText(composerToPlainBody(parsed, placeholder), parsed.formattedBody)
        }

    private var emoteCacheKey: List<ImagePackSummary>? = null
    private var emoteCache: List<EmoteSuggestion> = emptyList()

    /**
     * Emote-servicing images from every visible pack, ordered by shortcode. The
     * pack name is kept only where the same shortcode is defined more than
     * once, which is the disambiguation the spec asks clients to provide.
     *
     * Memoised on the pack list's identity: `updateState` only replaces it when
     * the packs actually change, so this is stable across recompositions.
     */
    val emoteSuggestions: List<EmoteSuggestion>
        get() {
            val packs = currentState.imagePacks
            if (packs === emoteCacheKey) return emoteCache
            val resolved = emoteSuggestionsFrom(packs)
            emoteCacheKey = packs
            emoteCache = resolved
            return resolved
        }

    //  Reactions

    fun react(event: MessageEvent, emoji: String) {        if (event.eventId.isBlank()) return
        recentEmoji.record(emoji)
        launch {
            runSafe { service.port.react(currentState.roomId, event.eventId, emoji, reactionShortcodeFor(emoji)) }
        }
    }

    /**
     * MSC4027's shortcode for a reaction key, when the key is a known pack
     * image. `null` for ordinary emoji reactions, which carry no such field.
     */
    fun reactionShortcodeFor(key: String): String? =
        currentState.imagePacks.reactionShortcodeFor(key)

    val reactionShortcodes: Map<String, String>
        get() = reactionShortcodesFrom(currentState.imagePacks)

    private val reactionImageFetchInFlight = mutableSetOf<String>()
    private val emoteFetchInFlight = mutableSetOf<String>()

    /** Caches the images behind MSC4027 image reactions so the chips can render them. */
    fun ensureReactionImages(chips: List<ReactionSummary>) {
        if (!mediaPreviewsAllowed()) return
        val missing = mxcReactionKeys(chips)
            .filterNot { currentState.reactionImagePathByMxc.containsKey(it) }
            .filter { reactionImageFetchInFlight.add(it) }
        if (missing.isEmpty()) return

        launch {
            try {
                val resolved = missing
                    .mapNotNull { mxc ->
                        service.emoteToCache(mxc, px = 64)
                            ?.takeIf { it.isNotBlank() }
                            ?.let { mxc to it }
                    }
                    .toMap()
                if (resolved.isNotEmpty()) {
                    updateState { copy(reactionImagePathByMxc = reactionImagePathByMxc + resolved) }
                }
            } finally {
                missing.forEach { reactionImageFetchInFlight.remove(it) }
            }
        }
    }

    //  Delete/Retry

    fun cancelSend(event: MessageEvent) {
        if (!event.canCancelSend()) return
        val txnId = event.txnId ?: return
        launch {
            val result = service.cancelSend(currentState.roomId, txnId)
            if (result.isFailure) {
                _events.send(
                    Event.ShowError(result.toUserMessage(getString(Res.string.cancel_send_failed)))
                )
            }
        }
    }

    fun delete(event: MessageEvent) {
        if (event.eventId.isBlank()) {
            val txnId = event.txnId
            if (txnId.isNullOrBlank()) return
            launch {
                val result = service.cancelSend(currentState.roomId, txnId)
                if (result.isFailure) {
                    _events.send(Event.ShowError(result.toUserMessage(getString(Res.string.delete_failed))))
                }
            }
            return
        }
        launch {
            val result = service.redact(currentState.roomId, event.eventId, null)
            if (!result.isSuccess) {
                _events.send(Event.ShowError(result.toUserMessage(getString(Res.string.delete_failed))))
            }
        }
    }

    fun retry(event: MessageEvent) {
        val txnId = event.txnId
        if (txnId.isNullOrBlank()) {
            launch { _events.send(Event.ShowError(getString(Res.string.this_message_cannot_be_retried))) }
            return
        }

        launch {
            val result = service.retryByTxn(currentState.roomId, txnId)
            if (result.isFailure) {
                _events.send(Event.ShowError(result.toUserMessage(getString(Res.string.retry_failed))))
            }
        }
    }

    //  Pinned Events

    private fun loadPinnedEvents() {
        launch {
            val pinned = runSafe { service.port.getPinnedEvents(currentState.roomId) }
            if (pinned != null) onPinnedEventsChanged(pinned)
        }
    }

    private val pinnedResolveInFlight = mutableSetOf<String>()

    private fun onPinnedEventsChanged(pinned: List<String>?) {
        if (pinned == null) return
        if (pinned == currentState.pinnedEventIds) return
        val removed = currentState.pinnedEventIds - pinned.toSet()
        updateState {
            copy(
                pinnedEventIds = pinned,
                pinnedResolvedEvents = if (removed.isEmpty()) pinnedResolvedEvents else pinnedResolvedEvents - removed,
            )
        }
        resolveUnloadedPinnedEvents(pinned)
    }

    private fun resolveUnloadedPinnedEvents(pinned: List<String>) {
        val missing = pinned.filter { id ->
            id.isNotBlank() &&
                    currentState.pinnedResolvedEvents[id] == null &&
                    currentState.allEvents.none { it.eventId == id }
        }
        if (missing.isEmpty()) return
        launch {
            for (id in missing) {
                if (id in pinnedResolveInFlight) continue
                pinnedResolveInFlight.add(id)
                try {
                    val event = runSafe { service.port.eventDetails(currentState.roomId, id) } ?: continue
                    updateState { copy(pinnedResolvedEvents = pinnedResolvedEvents + (id to event)) }
                    event.threadRootEventId
                        ?.takeIf { it.isNotBlank() }
                        ?.let { rootId -> launch { fetchThreadCountFromApi(rootId) } }
                } finally {
                    pinnedResolveInFlight.remove(id)
                }
            }
        }
    }

    fun pinEvent(event: MessageEvent) {
        if (!currentState.pinAction.isEnabled) {
            launch { _events.send(Event.ShowError(getString(Res.string.no_permission_pin))) }
            return
        }
        if (event.eventId.isBlank()) return
        launch {
            val currentPinned = currentState.pinnedEventIds.toMutableList()
            if (event.eventId !in currentPinned) {
                currentPinned.add(event.eventId)
                val ok = runSafe { service.port.setPinnedEvents(currentState.roomId, currentPinned) }?.isSuccess ?: false
                if (ok) {
                    onPinnedEventsChanged(currentPinned)
                    _events.send(Event.ShowSuccess(getString(Res.string.message_pinned)))
                } else {
                    _events.send(Event.ShowError(getString(Res.string.failed_to_pin)))
                }
            }
        }
    }

    fun unpinEvent(eventId: String) {
        if (eventId.isBlank()) return
        val perEvent = currentState.selectedMessageActions
            ?.takeIf { currentState.selectedMessageActionEventId == eventId }
        val unpinAllowed = perEvent?.unpin ?: currentState.pinAction
        if (!unpinAllowed.isEnabled) {
            launch {
                _events.send(Event.ShowError(unpinAllowed.reason ?: getString(Res.string.you_don_t_have_permission_to_unpin_messages)))
            }
            return
        }

        launch {
            val currentPinned = currentState.pinnedEventIds.toMutableList()
            if (eventId in currentPinned) {
                currentPinned.remove(eventId)
                val ok = runSafe {
                    service.port.setPinnedEvents(currentState.roomId, currentPinned)
                }?.isSuccess ?: false

                if (ok) {
                    onPinnedEventsChanged(currentPinned)
                    _events.send(Event.ShowSuccess(getString(Res.string.message_unpinned)))
                } else {
                    _events.send(Event.ShowError(getString(Res.string.failed_to_unpin)))
                }
            }
        }
    }

    //  Report Content

    fun showReportDialog(event: MessageEvent) {
        updateState { copy(showReportDialog = true, reportingEvent = event) }
    }

    fun hideReportDialog() {
        updateState { copy(showReportDialog = false, reportingEvent = null) }
    }

    fun showMessageInfo(event: MessageEvent) {
        val requestVersion = ++messageInfoRequestVersion
        val canLoadReceipts = event.eventId.isNotBlank()
        val roomId = currentState.roomId
        val eventId = event.eventId

        updateState {
            copy(
                showMessageInfo = true,
                messageInfoEvent = event,
                isLoadingMessageInfo = canLoadReceipts,
                messageInfoError = null,
                messageInfoEntries = emptyList(),
                messageInfoReadersTruncated = false,
                isLoadingMessageInfoReactions = canLoadReceipts,
                messageInfoReactionsError = null,
                messageInfoReactions = emptyList(),
            )
        }

        if (!canLoadReceipts) return

        launch {
            val result = runCatching {
                service.port.seenByForEvent(roomId, eventId, MESSAGE_INFO_READERS_LIMIT)
            }

            if (!isCurrentMessageInfoRequest(requestVersion, eventId)) return@launch

            result
                .onSuccess { entries ->
                    val sorted = entries.sortedByDescending { it.tsMs?.toLong() ?: 0L }
                    updateState {
                        copy(
                            isLoadingMessageInfo = false,
                            messageInfoError = null,
                            messageInfoEntries = sorted,
                            messageInfoReadersTruncated = sorted.size >= MESSAGE_INFO_READERS_LIMIT,
                        )
                    }
                    resolveMessageInfoAvatars(sorted)
                }
                .onFailure { error ->
                    val text = error.message ?: getString(Res.string.failed_to_load_read_receipts)
                    updateState {
                        copy(
                            isLoadingMessageInfo = false,
                            messageInfoError = text,
                            messageInfoEntries = emptyList(),
                            messageInfoReadersTruncated = false,
                        )
                    }
                }
        }

        launch {
            loadMessageInfoReactions(requestVersion, roomId, eventId)
        }
    }

    fun retryMessageInfo() {
        currentState.messageInfoEvent?.let(::showMessageInfo)
    }

    fun hideMessageInfo() {
        messageInfoRequestVersion++
        updateState {
            copy(
                showMessageInfo = false,
                messageInfoEvent = null,
                isLoadingMessageInfo = false,
                messageInfoError = null,
                messageInfoEntries = emptyList(),
                messageInfoReadersTruncated = false,
                isLoadingMessageInfoReactions = false,
                messageInfoReactionsError = null,
                messageInfoReactions = emptyList(),
            )
        }
    }

    fun reportContent(event: MessageEvent, reason: String, blockUser: Boolean = false) {
        if (event.eventId.isBlank()) return
        launch {
            val result = runSafe { service.port.reportContent(currentState.roomId, event.eventId, null, reason) }
            if (result?.isSuccess == true) {
                if (blockUser) {
                    runSafe { service.port.ignoreUser(event.sender) }
                }
                _events.send(Event.ShowError(getString(Res.string.report_submitted)))
                hideReportDialog()
            } else {
                _events.send(Event.ShowError(result.toUserMessage(getString(Res.string.failed_to_submit_report))))
            }
        }
    }

    // Pinned Messages Sheet

    fun showPinnedMessagesSheet() {
        updateState { copy(showPinnedMessagesSheet = true) }
    }

    fun hidePinnedMessagesSheet() {
        updateState { copy(showPinnedMessagesSheet = false) }
    }

    // Pagination

    /**
     * Single-flight back-pagination. Returns:
     *  - true  = SDK reported start of timeline
     *  - false = more may exist
     *  - null  = skipped (already in flight) or hard failure (do NOT set hitStart)
     *
     * [useJumpHitStart] routes the "reached start" bookkeeping to a separate flag so a
     * jump is not short-circuited by a stale [RoomUiState.hitStart] set by an unrelated
     * unread seek or load-earlier, and vice versa.
     */
    private suspend fun paginateBackAwait(count: Int = 50, useJumpHitStart: Boolean = false, waitForLock: Boolean = false): Boolean? {
        val hasHitStart: () -> Boolean = {
            if (useJumpHitStart) currentState.jumpHitStart else currentState.hitStart
        }
        if (hasHitStart()) return true
        if (waitForLock) paginateLock.lock() else if (!paginateLock.tryLock()) return null
        try {
            // Re-check under lock
            if (hasHitStart()) return true
            updateState { copy(isPaginatingBack = true) }
            return try {
                val result = runCatching { service.paginateBack(currentState.roomId, count) }.getOrNull()
                val hit = result?.getOrNull() // Result<Boolean> -> Boolean?
                if (hit == true) {
                    updateState { if (useJumpHitStart) copy(jumpHitStart = true) else copy(hitStart = true) }
                }
                // null failure -> do not touch hitStart
                hit ?: false
            } finally {
                updateState { copy(isPaginatingBack = false) }
                scheduleThreadCountRecompute()
            }
        } finally {
            paginateLock.unlock()
        }
    }

    fun paginateBack() {
        launch { paginateBackAwait() }
    }

    private fun scheduleThreadCountRecompute() {
        paginationRecomputeJob?.cancel()
        paginationRecomputeJob = launch {
            delay(150)
            recomputeThreadCountsFromTimeline()
        }
    }

    //  Read Receipts

    fun markReadHere(event: MessageEvent) {
        if (event.eventId.isBlank()) return

        launch {
            val result = service.markFullyReadAt(
                event.roomId,
                event.eventId,
                settings.value.readReceiptsForRoom(event.roomId)
            )
            if (result.isSuccess) {
                recordReadMarker(event)
            }
        }
    }

    fun markRoomSeen() {
        val roomId = currentState.roomId
        currentState.allEvents.lastOrNull {
            (it.sendState == null || it.sendState == SendState.Sent) && it.eventId.isNotBlank()
        }
            ?.let(::recordReadMarker)
        service.markRoomSeenInBackground(
            roomId,
            settings.value.readReceiptsForRoom(roomId)
        )
    }

    private fun recordReadMarker(event: MessageEvent): Boolean {
        updateReadMarker(event.eventId, event.timestampMs)
        if (currentState.lastReadEventId != event.eventId) return false
        service.recordLocallyRead(event.roomId, event.eventId, event.timestampMs)
        return true
    }

    //  Attachments

    private fun sendAttachmentsInternal(
        items: List<AttachmentData>,
        caption: String? = null,
        formattedCaption: String? = null,
        replyToEventId: String? = null
    ) {
        if (currentState.isUploadingAttachment) return

        uploadJob = launch {
            val total = items.size

            for ((i, data) in items.withIndex()) {
                val isLast = i == total - 1
                val cap = if (isLast) caption else null
                val fCap = if (isLast) formattedCaption else null
                val replyId = if (isLast) replyToEventId else null

                updateState {
                    copy(
                        isUploadingAttachment = true,
                        attachmentProgress = 0f,
                        attachmentUploadStage = AttachmentUploadStage.Preparing,
                        uploadingFileName = "${data.fileName} (${i + 1}/$total)"
                    )
                }

                val result = when (data.mode) {
                    OutgoingMediaMode.Attachment -> {
                        val txn = Uuid.random().toString()
                        uploadTxnId = txn
                        if (data.mimeType.startsWith("image/")) {
                            updateState {
                                copy(thumbByEvent = thumbByEvent + ("pending:$txn" to data.path))
                            }
                        }
                        service.sendAttachmentFromPath(
                            roomId = currentState.roomId,
                            path = data.path,
                            mime = data.mimeType,
                            filename = data.fileName,
                            caption = cap,
                            formattedCaption = fCap,
                            replyToEventId = replyId,
                            txnId = txn,
                        ) { sent, totalBytes ->
                            val denom = (totalBytes ?: data.sizeBytes).coerceAtLeast(1L).toFloat()
                            val p = (sent.toFloat() / denom).coerceIn(0f, 1f)
                            val stage = when {
                                sent <= 0L || p <= 0f -> AttachmentUploadStage.Preparing
                                p >= 1f -> AttachmentUploadStage.Sending
                                else -> AttachmentUploadStage.Uploading
                            }
                            updateState {
                                copy(
                                    attachmentProgress = p,
                                    attachmentUploadStage = stage,
                                )
                            }
                        }
                    }

                    OutgoingMediaMode.Sticker -> {
                        uploadTxnId = null
                        service.sendStickerFromPath(
                            roomId = currentState.roomId,
                            path = data.path,
                            mime = data.mimeType,
                            body = data.altText.ifBlank { data.fileName },
                            filename = data.fileName
                        ) { sent, totalBytes ->
                            val denom = (totalBytes ?: data.sizeBytes).coerceAtLeast(1L).toFloat()
                            val p = (sent.toFloat() / denom).coerceIn(0f, 1f)
                            val stage = when {
                                sent <= 0L || p <= 0f -> AttachmentUploadStage.Preparing
                                p >= 1f -> AttachmentUploadStage.Sending
                                else -> AttachmentUploadStage.Uploading
                            }
                            updateState {
                                copy(
                                    attachmentProgress = p,
                                    attachmentUploadStage = stage,
                                )
                            }
                        }
                    }
                }

                if (result.isFailure) {
                    val remaining = items.drop(i + 1)
                    updateState {
                        copy(
                            isUploadingAttachment = false,
                            attachmentProgress = 0f,
                            attachmentUploadStage = null,
                            uploadingFileName = null,
                            attachments = remaining
                        )
                    }
                    uploadTxnId = null
                    _events.send(Event.ShowError(result.toUserMessage(getString(Res.string.upload_failed_named, data.fileName))))
                    return@launch
                }
            }

            updateState {
                copy(
                    isUploadingAttachment = false,
                    attachmentProgress = 0f,
                    attachmentUploadStage = null,
                    uploadingFileName = null
                )
            }
            uploadTxnId = null
        }
    }

    fun cancelAttachmentUpload() {
        val txnId = uploadTxnId
        uploadTxnId = null
        uploadJob?.cancel()
        uploadJob = null
        if (!txnId.isNullOrBlank()) {
            launch { service.cancelSend(currentState.roomId, txnId) }
        }
        updateState {
            copy(
                isUploadingAttachment = false,
                attachmentProgress = 0f,
                attachmentUploadStage = null,
                attachments = emptyList(),
                uploadingFileName = null
            )
        }
    }

    private val attachmentDownloadJobs = mutableMapOf<String, Deferred<Result<String>>>()

    private fun isAttachmentDownloading(uri: String): Boolean =
        attachmentDownloadJobs.containsKey(uri)

    private fun updateDownloadProgress(uri: String, progress: Float? = null) {
        updateState {
            copy(attachmentDownloads = attachmentDownloads + (uri to AttachmentDownloadUi(progress)))
        }
    }

    private fun clearDownloadProgress(uri: String) {
        updateState { copy(attachmentDownloads = attachmentDownloads - uri) }
    }

    private suspend fun downloadAttachmentWithProgress(
        attachment: AttachmentInfo,
        filenameHint: String?,
    ): Result<String> {
        val uri = attachment.mxcUri
        val job = attachmentDownloadJobs[uri] ?: run {
            val created = viewModelScope.async(start = CoroutineStart.LAZY) {
                updateDownloadProgress(uri)
                try {
                    var lastPercent = -1
                    service.port.downloadAttachmentToCache(attachment, filenameHint) { sent, total ->
                        val fraction = total?.takeIf { it > 0 }?.let {
                            (sent.toFloat() / it.toFloat()).coerceIn(0f, 1f)
                        }
                        if (fraction != null) {
                            val percent = (fraction * 100f).toInt()
                            if (percent != lastPercent) {
                                lastPercent = percent
                                updateDownloadProgress(uri, fraction)
                            }
                        }
                    }
                } finally {
                    attachmentDownloadJobs.remove(uri)
                    clearDownloadProgress(uri)
                }
            }
            attachmentDownloadJobs[uri] = created
            created.start()
            created
        }
        return job.await()
    }

    fun openAttachment(event: MessageEvent, onOpen: (String, String?) -> Unit) {
        launch {
            val attachment = event.attachment
            val sticker = event.sticker

            when {
                attachment != null -> {
                    if (isAttachmentDownloading(attachment.mxcUri)) return@launch
                    val nameHint = attachment.fileName?.takeIf { it.isNotBlank() }
                        ?: event.body.trim().takeIf {
                            it.isNotBlank() && !it.contains('\n') && it.length < 256
                        } ?: run {
                            val ext = mimeToExtension(attachment.mime)
                            val base = event.eventId.ifBlank { "file" }
                            "$base.$ext"
                        }

                    downloadAttachmentWithProgress(attachment, nameHint)
                        .onSuccess { path ->
                            if (path.isBlank()) {
                                _events.send(
                                    Event.ShowError(getString(Res.string.downloaded_file_missing, path))
                                )
                                return@onSuccess
                            }
                            onOpen(path, attachment.mime)
                        }
                        .onFailure { t ->
                            _events.send(
                                Event.ShowError(t.message ?: getString(Res.string.download_failed))
                            )
                        }
                }

                sticker != null -> {
                    val nameHint = event.body.takeIf { body ->
                        body.isNotBlank() &&
                                !body.startsWith("mxc://") &&
                                !body.contains('\n') &&
                                body.length < 256
                    } ?: run {
                        val ext = mimeToExtension(sticker.mime)
                        val base = event.eventId.ifBlank { "sticker" }
                        "$base.$ext"
                    }

                    service.downloadStickerToCache(sticker, nameHint)
                        .onSuccess { path ->
                            if (path.isBlank()) {
                                _events.send(
                                    Event.ShowError(getString(Res.string.downloaded_sticker_missing, path))
                                )
                                return@onSuccess
                            }
                            onOpen(path, sticker.mime)
                        }
                        .onFailure { t ->
                            _events.send(
                                Event.ShowError(t.message ?: getString(Res.string.download_failed))
                            )
                        }
                }
            }
        }
    }

    fun shareMessage(event: MessageEvent) {
        launch {
            val text = (event.liveLocation?.geoUri ?: event.body).takeIf { it.isNotBlank() }
            val attachment = event.attachment
            val sticker = event.sticker

            if (attachment == null && sticker == null) {
                _events.send(
                    Event.ShareMessage(
                        text = text,
                        filePath = null,
                        mimeType = null
                    )
                )
            } else if (attachment != null) {
                val caption = attachment.captionOr(event.body)
                val nameHint = attachment.fileName?.takeIf { it.isNotBlank() }
                    ?: event.body.trim().takeIf {
                        it.isNotBlank() && !it.contains('\n') && it.length < 256
                    } ?: run {
                        val ext = mimeToExtension(attachment.mime)
                        val base = event.eventId.ifBlank { "file" }
                        "$base.$ext"
                    }

                downloadAttachmentWithProgress(attachment, nameHint)
                    .onSuccess { path ->
                        _events.send(
                            Event.ShareMessage(
                                text = caption,
                                filePath = path,
                                mimeType = attachment.mime
                            )
                        )
                    }
                    .onFailure { t ->
                        _events.send(
                            Event.ShowError(t.message ?: getString(Res.string.failed_to_prepare_share))
                        )
                    }
            } else if (sticker != null) {
                val nameHint = event.body.takeIf { body ->
                    body.isNotBlank() &&
                            !body.startsWith("mxc://") &&
                            !body.contains('\n') &&
                            body.length < 256
                } ?: run {
                    val ext = mimeToExtension(sticker.mime)
                    val base = event.eventId.ifBlank { "sticker" }
                    "$base.$ext"
                }

                service.downloadStickerToCache(sticker, nameHint)
                    .onSuccess { path ->
                        _events.send(
                            Event.ShareMessage(
                                text = null,
                                filePath = path,
                                mimeType = sticker.mime
                            )
                        )
                    }
                    .onFailure { t ->
                        _events.send(
                            Event.ShowError(t.message ?: getString(Res.string.failed_to_prepare_share))
                        )
                    }
            }
        }
    }

    fun onVoiceRecordingComplete(filePath: String, durationMs: Long, waveform: List<Float>) {
        updateState {
            copy(
                isRecordingVoice = false,
                voiceRecordingPath = filePath,
                voiceRecordingDurationMs = durationMs,
                voiceRecordingWaveform = waveform,
                showVoicePreview = true
            )
        }
    }

    fun sendVoiceRecording() {
        val path = currentState.voiceRecordingPath ?: return
        val durationMs = currentState.voiceRecordingDurationMs.takeIf { it > 0 }
        val waveform = currentState.voiceRecordingWaveform.takeIf { it.isNotEmpty() }
        val replyTo = currentState.replyingTo

        updateState {
            copy(
                showVoicePreview = false,
                voiceRecordingPath = null,
                voiceRecordingDurationMs = 0L,
                voiceRecordingWaveform = emptyList(),
                replyingTo = null
            )
        }

        launch {
            val mime = voiceMessageMimeType
            val result = service.sendAttachmentFromPath(
                roomId = currentState.roomId,
                path = path,
                mime = mime,
                filename = "voice_message.${voiceMessageExtension}",
                replyToEventId = replyTo?.eventId,
                voiceDurationMs = durationMs,
                voiceWaveform = waveform,
                isVoice = true,
            ) { _, _ -> }

            if (result.isFailure) {
                updateState {
                    if (replyingTo == null) copy(replyingTo = replyTo) else this
                }
                _events.send(Event.ShowError(result.toUserMessage(getString(Res.string.voice_message_upload_failed))))
            }
        }
    }

    fun cancelVoicePreview() {
        currentState.voiceRecordingPath?.let {
            runCatching { deleteDirectory(it) }
        }
        updateState {
            copy(
                showVoicePreview = false,
                voiceRecordingPath = null,
                voiceRecordingDurationMs = 0L,
                voiceRecordingWaveform = emptyList()
            )
        }
    }

    fun reRecordVoice() {
        currentState.voiceRecordingPath?.let {
            runCatching { deleteDirectory(it) }
        }
        updateState {
            copy(
                showVoicePreview = false,
                voiceRecordingPath = null,
                voiceRecordingDurationMs = 0L,
                voiceRecordingWaveform = emptyList(),
                isRecordingVoice = true
            )
        }
    }

    fun startVoiceRecording() {
        updateState { copy(isRecordingVoice = true) }
    }

    fun cancelVoiceRecording() {
        updateState {
            copy(
                isRecordingVoice = false,
                voiceRecordingPath = null,
                voiceRecordingDurationMs = 0L,
                voiceRecordingWaveform = emptyList()
            )
        }
    }

    fun enterSelectionMode(eventId: String) {
        if (eventId.isBlank()) return
        updateState { copy(isSelectionMode = true, selectedEventIds = setOf(eventId)) }
    }

    fun toggleSelected(eventId: String) {
        if (eventId.isBlank()) return
        updateState {
            val next = if (eventId in selectedEventIds) selectedEventIds - eventId else selectedEventIds + eventId
            copy(
                selectedEventIds = next,
                isSelectionMode = next.isNotEmpty()
            )
        }
    }

    fun clearSelection() {
        updateState { copy(isSelectionMode = false, selectedEventIds = emptySet()) }
    }

    fun selectAllVisible() {
        val ids = currentState.events.mapNotNull { it.eventId.takeIf { id -> id.isNotBlank() } }.toSet()
        updateState {
            copy(
                isSelectionMode = ids.isNotEmpty(),
                selectedEventIds = ids
            )
        }
    }

    fun forwardSelected() {
        val ids = currentState.selectedEventIds.toList()
        if (ids.isEmpty()) return

        launch {
            _events.send(Event.OpenForwardPicker(currentState.roomId, ids))
            clearSelection()
        }
    }

    fun shareSelected() {
        val selected = currentState.allEvents
            .filter { it.eventId.isNotBlank() && it.eventId in currentState.selectedEventIds }

        if (selected.isEmpty()) return

        launch {
            val files = mutableListOf<String>()
            val mimes = mutableListOf<String?>()
            val texts = mutableListOf<String>()

            val total = selected.size
            var i = 0

            for (ev in selected) {
                i++
                _events.send(Event.ShowProgress(i, total, getString(Res.string.preparing_share)))

                val att = ev.attachment
                val sticker = ev.sticker
                if (att != null) {
                    val hint = att.fileName?.takeIf { it.isNotBlank() }
                        ?: ev.body.trim().takeIf {
                            it.isNotBlank() && !it.contains('\n') && it.length < 256
                        }
                    val path = downloadAttachmentWithProgress(att, hint).getOrNull()
                    if (path != null) {
                        files += path
                        mimes += att.mime
                    }
                    // HACK: Include caption (body) only if it differs from filename (MSC2530)
                    val body = ev.body.trim()
                    val fileName = att.fileName?.trim()
                    if (body.isNotBlank() && fileName != null && body != fileName) {
                        texts += body
                    }
                } else if (sticker != null) {
                    val hint = ev.body.takeIf { it.isNotBlank() && !it.startsWith("mxc://") }
                    val path = service.downloadStickerToCache(sticker, hint).getOrNull()
                    if (path != null) {
                        files += path
                        mimes += sticker.mime
                    }
                } else {
                    val t = ev.body.trim()
                    if (t.isNotBlank()) texts += t
                }
            }

            if (files.isEmpty() && texts.isEmpty()) {
                _events.send(Event.ShowError(getString(Res.string.nothing_to_share)))
                return@launch
            }

            val textBlock = texts.takeIf { it.isNotEmpty() }?.joinToString("\n\n")

            _events.send(
                Event.ShareContentEvent(
                    ShareContent(
                        subject = getString(Res.string.mages),
                        text = textBlock,
                        filePaths = files,
                        mimeTypes = mimes
                    )
                )
            )

            clearSelection()
        }
    }

    fun deleteSelected() {
        val selected = currentState.allEvents
            .filter { it.eventId.isNotBlank() && it.eventId in currentState.selectedEventIds }

        if (selected.isEmpty()) return

        launch {
            val total = selected.size
            var ok = 0

            selected.forEachIndexed { idx, ev ->
                _events.send(Event.ShowProgress(idx + 1, total, getString(Res.string.deleting)))
                val success = runSafe { service.port.redact(currentState.roomId, ev.eventId, null) }?.isSuccess ?: false
                if (success) ok++
            }

            clearSelection()

            if (ok == total) _events.send(Event.ShowSuccess(getString(Res.string.deleted_n_messages, ok)))
            else _events.send(Event.ShowError(getString(Res.string.deleted_n_of_m_messages, ok, total)))
        }
    }

    //  Live Location

    fun startLiveLocation(durationMinutes: Int) {
        if (currentState.isLiveLocationLoading) return
        launch {
            updateState { copy(isLiveLocationLoading = true, liveLocationError = null) }
            val result = liveLocationSession.startSharing(currentState.roomId, durationMinutes)
            if (result.isSuccess) {
                val eventId = result.getOrThrow()
                LiveLocationSharingCoordinator.confirmShare(currentState.roomId, eventId, durationMinutes)
                val myUserId = currentState.myUserId
                if (myUserId != null) {
                    val tsMs = nowMs()
                    val share = LiveLocationShare(
                        userId = myUserId,
                        geoUri = "",
                        tsMs = tsMs,
                        isLive = true,
                        beaconInfoEventId = eventId,
                        endTimestampMs = tsMs + durationMinutes * 60 * 1000L,
                    )
                    updateState {
                        copy(
                            liveLocationShares = liveLocationShares + (myUserId to share),
                            showLiveLocation = false,
                            isLiveLocationLoading = false,
                            liveLocationError = null,
                        )
                    }
                } else {
                    updateState {
                        copy(showLiveLocation = false, isLiveLocationLoading = false, liveLocationError = null)
                    }
                }
                launch {
                    withTimeoutOrNull(10_000L) {
                        syncedActiveBeaconIds.first { ids -> eventId in ids }
                    }
                }
            } else {
                val message = result.exceptionOrNull()?.message ?: getString(Res.string.failed_to_start_location_sharing)
                updateState {
                    copy(isLiveLocationLoading = false, liveLocationError = message)
                }
                _events.send(Event.ShowError(message))
            }
        }
    }

    fun stopLiveLocation() {
        launch {
            updateState { copy(isLiveLocationLoading = true) }
            val myUserId = currentState.myUserId
            val result = liveLocationSession.stopSharing(currentState.roomId)
            if (myUserId != null) {
                updateState { copy(liveLocationShares = liveLocationShares - myUserId) }
            }
            updateState {
                copy(showLiveLocation = false, isLiveLocationLoading = false, liveLocationError = null)
            }
            if (result.isSuccess) {
                _events.send(Event.ShowSuccess(getString(Res.string.location_sharing_stopped)))
            } else {
                val message = result.exceptionOrNull()?.message ?: getString(Res.string.failed_to_stop_location_sharing)
                _events.send(Event.ShowError(message))
            }
        }
    }

    val isCurrentlySharingLocation: Boolean
        get() = currentState.liveLocationShares[currentState.myUserId]?.isLive == true
            || LiveLocationSharingCoordinator.isSharing(currentState.roomId)

    //  Polls

    fun sendPoll(question: String, answers: List<String>, maxSelections: Int = 1) {
        val q = question.trim()
        val opts = answers.map { it.trim() }.filter { it.isNotBlank() }
        if (q.isBlank() || opts.size < 2) return

        launch {
            val editingPoll = currentState.editingPoll
            val result = if (editingPoll != null) {
                service.port.editPoll(
                    currentState.roomId,
                    editingPoll.eventId,
                    q,
                    opts,
                    maxSelections.coerceIn(1, opts.size),
                )
            } else {
                service.port.sendPoll(currentState.roomId, q, opts, maxSelections.coerceIn(1, opts.size))
            }
            if (result.isSuccess) {
                updateState { copy(showPollCreator = false, editingPoll = null, editing = null) }
                if (editingPoll != null) _events.send(Event.ShowSuccess(getString(Res.string.poll_edited)))
            } else {
                _events.send(
                    Event.ShowError(
                        if (editingPoll != null) getString(Res.string.could_not_save_the_poll_try_again)
                        else getString(Res.string.could_not_create_the_poll_try_again)
                    )
                )
            }
        }
    }

    //  Notification Settings

    fun setNotificationMode(mode: RoomNotificationMode) {
        launch {
            val result = service.port.setRoomNotificationMode(currentState.roomId, mode)
            if (result.isSuccess) {
                val accountId = service.activeAccount.value?.id
                val parents = runSafe { service.port.roomParentSpaces(currentState.roomId) }
                    .orEmpty()
                    .map { it.spaceId }
                spaceNotificationScopes.disown(accountId, parents, currentState.roomId)
                updateState {
                    copy(
                        notificationMode = mode,
                        notificationInheritedFrom = null,
                        showNotificationSettings = false
                    )
                }
                _events.send(Event.ShowSuccess(getString(Res.string.notification_updated)))
            } else {
                _events.send(Event.ShowError(result.toUserMessage(getString(Res.string.failed_to_update_notifications))))
            }
        }
    }

    private fun loadNotificationMode() {
        launch {
            updateState { copy(isLoadingNotificationMode = true) }
            val mode = runSafe { service.port.roomNotificationMode(currentState.roomId) }
            val parents = runSafe { service.roomParentSpaces(currentState.roomId) }.orEmpty()
            val inheritedFrom = spaceInheritanceLabel(
                store = spaceNotificationScopes,
                accountId = service.activeAccount.value?.id,
                roomId = currentState.roomId,
                mode = mode,
                parents = parents,
            )
            updateState {
                copy(
                    notificationMode = mode ?: RoomNotificationMode.AllMessages,
                    notificationInheritedFrom = inheritedFrom,
                    isLoadingNotificationMode = false
                )
            }
        }
    }

    //  Room Upgrade

    private fun loadUpgradeInfo() {
        launch {
            val successor = runSafe { service.port.roomSuccessor(currentState.roomId) }
            val predecessor = runSafe { service.port.roomPredecessor(currentState.roomId) }
            updateState { copy(successor = successor, predecessor = predecessor) }
        }
    }

    fun navigateToUpgradedRoom() {
        val successor = currentState.successor ?: return
        launch {
            _events.send(Event.NavigateToRoom(successor.roomId, getString(Res.string.upgraded_room)))
        }
    }

    fun navigateToPredecessorRoom() {
        val predecessor = currentState.predecessor ?: return
        launch {
            _events.send(Event.NavigateToRoom(predecessor.roomId, getString(Res.string.previous_room)))
        }
    }

    fun votePoll(pollEventId: String, poll: PollData, optionId: String) {
        launch {
            val currentSelections = poll.mySelections.toSet()
            val newSelections = if (poll.maxSelections <= 1L) {
                if (currentSelections.contains(optionId)) emptyList() else listOf(optionId)
            } else {
                if (currentSelections.contains(optionId)) {
                    currentSelections - optionId
                } else if (currentSelections.size >= poll.maxSelections) {
                    _events.send(Event.ShowError(getString(Res.string.max_selections_options, poll.maxSelections)))
                    return@launch
                } else {
                    currentSelections + optionId
                }
            }.toList()

            val ok = service.port.sendPollResponse(currentState.roomId, pollEventId, newSelections).isSuccess
            if (!ok) {
                _events.send(Event.ShowError(getString(Res.string.failed_to_submit_vote)))
            }
        }
    }

    fun endPoll(pollEventId: String) {
        launch {
            val ok = service.port.sendPollEnd(currentState.roomId, pollEventId).isSuccess
            if (!ok) {
                _events.send(Event.ShowError(getString(Res.string.failed_to_end_poll)))
            } else {
                _events.send(Event.ShowSuccess(getString(Res.string.poll_ended)))
            }
        }
    }


    fun showRoomSearch() = updateState { copy(showRoomSearch = true) }
    fun hideRoomSearch() = updateState {
        copy(
            showRoomSearch = false,
            roomSearchQuery = "",
            roomSearchResults = emptyList(),
            roomSearchNextOffset = null,
            hasRoomSearched = false
        )
    }

    fun setRoomSearchQuery(query: String) {
        updateState { copy(roomSearchQuery = query) }

        searchJob?.cancel()
        if (query.length >= 2) {
            searchJob = launch {
                delay(300)
                performRoomSearch(reset = true)
            }
        } else if (query.isEmpty()) {
            updateState { copy(roomSearchResults = emptyList(), hasRoomSearched = false) }
        }
    }

    fun performRoomSearch(reset: Boolean = true) {
        val query = currentState.roomSearchQuery.trim()
        if (query.length < 2) return

        searchJob?.cancel()
        searchJob = launch {
            updateState { copy(isRoomSearching = true) }

            val offset = if (reset) null else currentState.roomSearchNextOffset
            val page = runSafe {
                service.port.searchRoom(
                    roomId = currentState.roomId,
                    query = query,
                    limit = 30,
                    offset = offset
                )
            }

            if (page != null) {
                updateState {
                    copy(
                        isRoomSearching = false,
                        hasRoomSearched = true,
                        roomSearchResults = if (reset) page.hits else roomSearchResults + page.hits,
                        roomSearchNextOffset = page.nextOffset?.toInt()
                    )
                }
            } else {
                updateState { copy(isRoomSearching = false, hasRoomSearched = true) }
            }
        }
    }

    fun loadMoreRoomSearchResults() {
        if (currentState.isRoomSearching || currentState.roomSearchNextOffset == null) return
        performRoomSearch(reset = false)
    }

    private var jumpHighlightJob: Job? = null

    fun jumpToSearchResult(hit: SearchHit) {
        hideRoomSearch()
        jumpToEvent(hit.eventId, hit.threadRootEventId)
    }

    fun jumpToEvent(eventId: String, threadRootEventId: String? = null) {
        if (eventId.isBlank()) return

        setJumpHighlight(eventId)
        jumpSeekJob?.cancel()
        jumpSeekJob = viewModelScope.launch {
            val threadRoot = resolveThreadRoot(eventId, threadRootEventId)
            if (threadRoot != null) {
                clearJumpHighlight()
                _events.send(
                    Event.NavigateToThread(
                        roomId = currentState.roomId,
                        eventId = threadRoot,
                        roomName = currentState.roomName,
                        focusedEventId = eventId,
                    )
                )
                return@launch
            }
            val idx = currentState.events.indexOfFirst { it.eventId == eventId }
            if (idx >= 0) {
                clearJumpHighlightDelayed()
                _events.send(Event.JumpToEventScrolled(idx))
                return@launch
            }
            _events.send(Event.JumpToEvent(eventId))
        }
    }

    private suspend fun resolveThreadRoot(eventId: String, explicit: String? = null): String? {
        explicit?.takeIf { it.isNotBlank() }?.let { return it }
        currentState.pinnedResolvedEvents[eventId]
            ?.threadRootEventId
            ?.takeIf { it.isNotBlank() }
            ?.let { return it }
        currentState.allEvents.firstOrNull { it.eventId == eventId }
            ?.threadRootEventId
            ?.takeIf { it.isNotBlank() }
            ?.let { return it }
        ThreadReplyIndex.rootOf(currentState.roomId, eventId)?.let { return it }
        if (currentState.allEvents.any { it.eventId == eventId }) return null
        return runSafe {
            service.port.eventDetails(currentState.roomId, eventId)
        }?.threadRootEventId?.takeIf { it.isNotBlank() }
    }

    private fun setJumpHighlight(eventId: String) {
        jumpHighlightJob?.cancel()
        _state.update { it.copy(highlightedEventId = eventId) }
    }

    fun clearJumpHighlight() {
        jumpHighlightJob?.cancel()
        _state.update { it.copy(highlightedEventId = null) }
    }

    fun clearJumpHighlightDelayed(delayMs: Long = 1600L) {
        jumpHighlightJob?.cancel()
        jumpHighlightJob = viewModelScope.launch {
            delay(delayMs)
            _state.update { it.copy(highlightedEventId = null) }
        }
    }

    private var jumpSeekJob: Job? = null

    private suspend fun awaitJumpTarget(eventId: String): JumpTargetResolution? {
        if (eventId.isBlank()) return null

        fun findIndex(): Int = currentState.events.indexOfFirst { it.eventId == eventId }

        findIndex().takeIf { it >= 0 }?.let { return JumpTargetResolution.Jump(it) }

        if (!currentState.hasTimelineSnapshot) {
            withTimeoutOrNull(JUMP_SNAPSHOT_TIMEOUT_MS) {
                state.filter { it.hasTimelineSnapshot }.first()
            }
        }

        repeat(JUMP_SYNC_SETTLE_CYCLES) {
            delay(JUMP_SYNC_SETTLE_MS)
            findIndex().takeIf { i -> i >= 0 }?.let { return JumpTargetResolution.Jump(it) }
        }

        repeat(JUMP_MAX_PAGES) {
            if (currentState.jumpHitStart) return JumpTargetResolution.NotFound
            if (currentState.isPaginatingBack) {
                delay(JUMP_PAGINATE_POLL_MS)
                findIndex().takeIf { i -> i >= 0 }?.let { return JumpTargetResolution.Jump(it) }
                return@repeat
            }

            val before = currentState.allEvents.size
            val hitStart = paginateBackAwait(useJumpHitStart = true, waitForLock = true)
                ?: return JumpTargetResolution.NotFound

            withTimeoutOrNull(JUMP_PAGE_SETTLE_TIMEOUT_MS) {
                state.filter { it.allEvents.size > before }.first()
            }
            findIndex().takeIf { i -> i >= 0 }?.let { return JumpTargetResolution.Jump(it) }
            if (hitStart == true) return JumpTargetResolution.NotFound
        }
        return JumpTargetResolution.NotFound
    }

    fun seekEvent(eventId: String) {
        if (eventId.isBlank()) return
        jumpSeekJob?.cancel()
        _state.update { it.copy(jumpHitStart = false, seekingEventId = eventId, seekingDate = false) }
        jumpSeekJob = launch {
            val threadRoot = resolveThreadRoot(eventId)
            if (threadRoot != null) {
                clearJumpHighlight()
                _state.update { it.copy(seekingEventId = null) }
                _events.send(
                    Event.NavigateToThread(
                        roomId = currentState.roomId,
                        eventId = threadRoot,
                        roomName = currentState.roomName,
                        focusedEventId = eventId,
                    )
                )
                _events.send(Event.JumpSeekEnded)
                return@launch
            }
            when (val result = awaitJumpTarget(eventId)) {
                is JumpTargetResolution.Jump -> {
                    clearJumpHighlightDelayed()
                    _state.update { it.copy(seekingEventId = null) }
                    _events.send(Event.JumpToEventScrolled(result.index))
                    _events.send(Event.JumpSeekEnded)
                }
                JumpTargetResolution.NotFound -> {
                    clearJumpHighlight()
                    _state.update { it.copy(seekingEventId = null) }
                    _events.send(Event.ShowError(getString(Res.string.message_not_found)))
                    _events.send(Event.JumpSeekEnded)
                }
                null -> {
                    _state.update { it.copy(seekingEventId = null) }
                    _events.send(Event.JumpSeekEnded)
                }
            }
        }
    }

    fun jumpToDate(dayStartMs: Long, dayEndMs: Long) {
        if (dayEndMs <= dayStartMs) return
        jumpSeekJob?.cancel()
        _state.update { it.copy(jumpHitStart = false, seekingEventId = null, seekingDate = true) }
        jumpSeekJob = launch {
            when (val result = resolveDateTarget(dayStartMs, dayEndMs)) {
                is JumpTargetResolution.Jump -> {
                    currentState.events.getOrNull(result.index)?.let { setJumpHighlight(it.eventId) }
                    clearJumpHighlightDelayed()
                    _state.update { it.copy(seekingDate = false) }
                    _events.send(Event.JumpToEventScrolled(result.index))
                    _events.send(Event.JumpSeekEnded)
                }
                JumpTargetResolution.NotFound -> {
                    clearJumpHighlight()
                    _state.update { it.copy(seekingDate = false) }
                    _events.send(Event.ShowError(getString(Res.string.jump_to_date_no_messages)))
                    _events.send(Event.JumpSeekEnded)
                }
                null -> {
                    _state.update { it.copy(seekingDate = false) }
                    _events.send(Event.JumpSeekEnded)
                }
            }
        }
    }

    private suspend fun resolveDateTarget(dayStartMs: Long, dayEndMs: Long): JumpTargetResolution? {
        val serverEventId = runCatching {
            service.port.eventAtTimestamp(currentState.roomId, dayStartMs, backward = false)
        }.getOrNull()
        if (serverEventId != null) {
            when (val result = awaitJumpTarget(serverEventId)) {
                is JumpTargetResolution.Jump -> return result
                null -> return null
                JumpTargetResolution.NotFound -> _state.update { it.copy(jumpHitStart = false) }
            }
        }
        return awaitDateTarget(dayStartMs, dayEndMs)
    }

    private suspend fun awaitDateTarget(dayStartMs: Long, dayEndMs: Long): JumpTargetResolution? {
        fun targetIndex(): Int {
            val events = currentState.events
            if (events.isEmpty()) return -1
            if (events.first().timestampMs >= dayEndMs) return -1
            val lastBeforeDayEnd = events.indexOfLast { it.timestampMs < dayEndMs }
            if (lastBeforeDayEnd < 0) return -1
            val firstOfDay = events.indexOfFirst { it.timestampMs >= dayStartMs }
            return if (firstOfDay in 0..lastBeforeDayEnd) firstOfDay else lastBeforeDayEnd
        }

        if (!currentState.hasTimelineSnapshot) {
            withTimeoutOrNull(JUMP_SNAPSHOT_TIMEOUT_MS) {
                state.filter { it.hasTimelineSnapshot }.first()
            }
        }

        targetIndex().takeIf { it >= 0 }?.let { return JumpTargetResolution.Jump(it) }

        repeat(JUMP_MAX_PAGES) {
            if (currentState.jumpHitStart) return JumpTargetResolution.NotFound
            if (currentState.isPaginatingBack) {
                delay(JUMP_PAGINATE_POLL_MS)
                targetIndex().takeIf { it >= 0 }?.let { return JumpTargetResolution.Jump(it) }
                return@repeat
            }

            val before = currentState.allEvents.size
            val hitStart = paginateBackAwait(useJumpHitStart = true, waitForLock = true)
                ?: return JumpTargetResolution.NotFound

            withTimeoutOrNull(JUMP_PAGE_SETTLE_TIMEOUT_MS) {
                state.filter { it.allEvents.size > before }.first()
            }
            targetIndex().takeIf { it >= 0 }?.let { return JumpTargetResolution.Jump(it) }
            if (hitStart == true) return JumpTargetResolution.NotFound
        }
        return JumpTargetResolution.NotFound
    }

    sealed interface JumpTargetResolution {
        data class Jump(val index: Int) : JumpTargetResolution
        data object NotFound : JumpTargetResolution
    }

    fun startForward(event: MessageEvent) {
        updateState {
            copy(
                forwardingEvent = event,
                showForwardPicker = true,
                isLoadingForwardRooms = true,
                forwardSearchQuery = ""
            )
        }
        launch {
            val rooms = loadForwardableRooms(service, excludeRoomId = currentState.roomId)
            updateState { copy(forwardableRooms = rooms, isLoadingForwardRooms = false) }
        }
    }

    fun cancelForward() {
        updateState {
            copy(
                forwardingEvent = null,
                showForwardPicker = false,
                forwardableRooms = emptyList(),
                forwardSearchQuery = ""
            )
        }
    }

    fun setForwardSearch(query: String) {
        updateState { copy(forwardSearchQuery = query) }
    }

    val filteredForwardRooms: List<ForwardableRoom>
        get() {
            val query = currentState.forwardSearchQuery.lowercase()
            return if (query.isBlank()) {
                currentState.forwardableRooms
            } else {
                currentState.forwardableRooms.filter { it.name.lowercase().contains(query) }
            }
        }

    fun forwardTo(targetRoomId: String) {
        val event = currentState.forwardingEvent ?: return

        launch {
            updateState { copy(showForwardPicker = false) }

            val success = forwardMessage(event, targetRoomId)

            if (success) {
                _events.send(Event.ShowSuccess(getString(Res.string.message_forwarded)))
                val targetName = currentState.forwardableRooms
                    .find { it.roomId == targetRoomId }?.name ?: getString(Res.string.room)
                _events.send(Event.NavigateToRoom(targetRoomId, targetName))
            } else {
                _events.send(Event.ShowError(getString(Res.string.failed_to_forward_message)))
            }

            updateState { copy(forwardingEvent = null, forwardableRooms = emptyList()) }
        }
    }

    private fun postProcessNewEvents(newEvents: List<MessageEvent>) {
        val visible = newEvents.filter { it.threadRootEventId == null }

        // Recompute thread counts from all events in timeline
        recomputeThreadCountsFromTimeline()

        prefetchThumbnailsForEvents(visible.takeLast(8))
        prefetchLinkPreviews(visible.takeLast(8))
        prefetchSenderAvatars(newEvents)
        prefetchMentionProfiles(newEvents)
        prefetchReactionUserAvatars(newEvents)
        prefetchReceiptAvatars(newEvents)
        prefetchAudioForEvents(visible.takeLast(8))
    }

    private fun refreshRoomMembers() {
        launch {
            val members = runSafe { service.port.listMembers(currentState.roomId) }.orEmpty()
            if (members.isNotEmpty()) {
                updateState { copy(roomMembers = members) }
            }
            prefetchSenderAvatars(currentState.allEvents)
        }
    }

    private fun prefetchSenderAvatars(events: List<MessageEvent>) {
        val membersById = currentState.roomMembers.associateBy { it.userId }
        val byUser = events
            .asReversed()
            .mapNotNull { event ->
                // A Pending sender profile maps to a null avatarUrl even when
                // the member's synced state already carries one.
                val avatarUrl = event.senderAvatarUrl
                    ?: membersById[event.sender]?.avatarUrl
                    ?: return@mapNotNull null
                if (currentState.avatarUrlByUserId[event.sender] == avatarUrl) return@mapNotNull null
                event.sender to avatarUrl
            }
            .distinctBy { it.first }
            .take(24)

        val covered = byUser.map { it.first }.toSet()
        val missingSenders = events
            .map { it.sender }
            .distinct()
            .filter { it !in covered && it !in currentState.avatarByUserId }
        if (missingSenders.isNotEmpty()) {
            prefetchUserAvatars(missingSenders)
        }

        if (byUser.isEmpty()) return

        launch {
            val resolved = coroutineScope {
                byUser.map { (userId, avatarUrl) ->
                    async {
                        val path = service.avatars.resolve(avatarUrl, px = 64, crop = true)
                        if (path != null) userId to path else null
                    }
                }
            }.awaitAll().filterNotNull().toMap()

            if (resolved.isNotEmpty()) {
                val resolvedUrls = byUser.filter { it.first in resolved }.toMap()
                updateState {
                    copy(
                        avatarByUserId = avatarByUserId + resolved,
                        avatarUrlByUserId = avatarUrlByUserId + resolvedUrls,
                    )
                }
            }
        }
    }

    private fun prefetchReactionUserAvatars(events: List<MessageEvent>) {
        prefetchUserAvatars(
            events.flatMap { event -> event.reactions.flatMap { it.userIds } }
        )
    }

    private fun prefetchReceiptAvatars(events: List<MessageEvent>) {
        prefetchUserAvatars(
            events.flatMap { event -> event.readReceipts.map { it.userId } }
        )
    }

    private fun prefetchUserAvatars(ids: List<String>) {
        val userIds = ids
            .distinct()
            .filter { it !in currentState.avatarByUserId }
            .take(24)

        if (userIds.isEmpty()) return

        val members = currentState.roomMembers

        launch {
            val memberAvatars = coroutineScope {
                members
                    .filter { it.userId in userIds }
                    .map { member ->
                        async {
                            val avatarUrl = member.avatarUrl ?: return@async null
                            val path = service.avatars.resolve(avatarUrl, px = 64, crop = true)
                            if (path != null) member.userId to path else null
                        }
                    }
            }.awaitAll().filterNotNull().toMap()

            val missingUserIds = userIds.filter { it !in memberAvatars }
            if (missingUserIds.isNotEmpty()) {
                val profileAvatars = coroutineScope {
                    missingUserIds.map { userId ->
                        async {
                            var path: String? = null
                            var attempt = 0
                            while (path == null && attempt < 3) {
                                if (attempt == 1) delay(2_000)
                                if (attempt == 2) delay(6_000)
                                attempt++
                                val profile = try {
                                    service.port.getUserProfile(userId)
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (e: Exception) {
                                    null
                                }
                                val avatarUrl = profile?.avatarUrl ?: continue
                                path = service.avatars.resolve(avatarUrl, px = 64, crop = true)
                            }
                            if (path != null) userId to path else null
                        }
                    }
                }.awaitAll().filterNotNull().toMap()

                val allResolved = memberAvatars + profileAvatars
                if (allResolved.isNotEmpty()) {
                    updateState { copy(avatarByUserId = avatarByUserId + allResolved) }
                }
            } else if (memberAvatars.isNotEmpty()) {
                updateState { copy(avatarByUserId = avatarByUserId + memberAvatars) }
            }
        }
    }

    /**
     * Thread counts come from the root's bundled `m.relations.m.thread`
     * aggregation, which the SDK also maintains locally from thread caches.
     */
    private fun recomputeThreadCountsFromTimeline() {
        val bundledCounts = mutableMapOf<String, Int>()
        currentState.allEvents.forEach { event ->
            event.threadReplyCount?.let { count ->
                bundledCounts[event.eventId] = count
            }
        }

        val merged = currentState.threadCount.toMutableMap()
        bundledCounts.forEach { (eventId, count) ->
            merged[eventId] = count
        }
        if (merged != currentState.threadCount) {
            updateState { copy(threadCount = merged) }
        }
    }

    /**
     * Fetch accurate thread count from API for a specific root event.
     */
    private suspend fun fetchThreadCountFromApi(rootEventId: String) {
        if (rootEventId.isBlank()) return
        if (rootEventId in checkedThreadRootsViaApi) return

        checkedThreadRootsViaApi.add(rootEventId)

        val summary = runSafe {
            service.port.threadSummary(
                roomId = currentState.roomId,
                rootEventId = rootEventId,
                perPage = 100,
                maxPages = 5
            )
        }

        if (summary != null) {
            updateState {
                copy(
                    threadCount = threadCount.toMutableMap().apply {
                        put(rootEventId, summary.count.toInt())
                    }
                )
            }
        }
    }

    fun startCall(intent: CallIntent = CallIntent.StartCall, languageTag: String?, theme: String?) {
        val state = currentState
        val startingCall = intent == CallIntent.StartCall || intent == CallIntent.StartCallVoiceDm
        if (startingCall && state.isDm && state.memberCount <= 1) return
        launch {
            val elementCallUrl = settings.value.elementCallUrl.trim()
                .ifBlank { platformEmbeddedElementCallUrlOrNull() }


            val ok = callManager.startOrJoinCall(
                roomId = currentState.roomId,
                roomName = currentState.roomName,
                intent,
                elementCallUrl,
                platformEmbeddedElementCallParentUrlOrNull(),
                languageTag = languageTag,
                theme = theme
            )
            if (!ok) _events.send(Event.ShowError(getString(Res.string.failed_to_start_call)))
        }
    }

    fun startVoiceCall(languageTag: String?, theme: String?) {
        val state = currentState
        if (!state.isDm || state.memberCount <= 1) return
        startCall(CallIntent.StartCallVoiceDm, languageTag, theme)
    }

    fun joinActiveCall(isAudio: Boolean, languageTag: String?, theme: String?) {
        val intent = if (isAudio) CallIntent.JoinExistingVoiceDm else CallIntent.JoinExisting
        startCall(intent, languageTag, theme)
    }

    fun showReadReceiptsSheet(entries: List<SeenByEntry>) {
        updateState {
            copy(
                showReadReceiptsSheet = true,
                readReceiptsForEvent = entries
            )
        }
    }

    fun hideReadReceiptsSheet() {
        updateState {
            copy(
                showReadReceiptsSheet = false,
                readReceiptsForEvent = emptyList()
            )
        }
    }

    fun selectMemberFromReceipt(entry: SeenByEntry) {
        hideReadReceiptsSheet()
        selectMemberForAction(
            entry.userId,
            MemberSummary(
                userId = entry.userId,
                displayName = entry.displayName,
                avatarUrl = entry.avatarUrl,
            ),
        )
    }

    private suspend fun forwardMessage(event: MessageEvent, targetRoomId: String): Boolean {
        return try {
            val attachment = event.attachment
            val sticker = event.sticker

            val result = when {
                attachment != null -> {
                    val captionBody = event.body.takeIf { it.isNotBlank() }?.let { b ->
                        if (attachment.fileName == null) b
                        else b.takeIf { it != attachment.fileName }
                    }
                    val isRealCaption = captionBody != null && attachment.fileName != null
                    service.port.sendExistingAttachment(
                        roomId = targetRoomId,
                        attachment = attachment,
                        body = captionBody,
                        formattedBody = event.formattedBody?.takeIf { it.isNotBlank() && isRealCaption },
                    )
                }
                sticker != null -> {
                    val path = service.downloadStickerToCache(sticker).getOrNull() ?: return false
                    val body = event.body.takeIf { it.isNotBlank() } ?: getString(Res.string.picker_sticker)
                    service.port.sendStickerFromPath(
                        roomId = targetRoomId,
                        path = path,
                        mime = sticker.mime ?: "image/png",
                        body = body,
                        filename = null
                    ) { _, _ -> }
                }
                else -> service.sendMessage(targetRoomId, event.body)
            }
            val ok = when (result) {
                is Result<*> -> result.isSuccess
                is Boolean -> result
                else -> false
            }
            if (!ok) {
                val message = if (result is Result<*>) {
                    result.toUserMessage(getString(Res.string.send_failed))
                } else {
                    getString(Res.string.send_failed)
                }
                _events.send(Event.ShowError(message))
            }
            ok
        } catch (e: Exception) {
            e.printStackTrace()
            false
        }
    }

    //  Thread Navigation

    fun openThread(event: MessageEvent) {
        if (event.eventId.isBlank()) {
            launch { _events.send(Event.ShowError(getString(Res.string.cannot_open_thread_for_unsent_message))) }
            return
        }
        launch {
            _events.send(Event.NavigateToThread(currentState.roomId, event.eventId, currentState.roomName))
        }
    }

    //  Private Helpers

    private fun observeTimeline() {
        Notifier.onRoomOpened(
            currentState.roomId,
            clearNotifications = !settings.value.notifyWhileRoomOpen,
        )
        updateState { copy(isCatchingUp = true) }
        scheduleCatchUpTimeout()
        observeThreadUnread()

        viewModelScope.launch(Dispatchers.Default) {
            service.timelineDiffs(currentState.roomId)
                .buffer(capacity = Channel.BUFFERED)
                .collect { diff -> processDiff(diff) }
        }
    }

    private fun observeThreadUnread() {
        threadUnreadJob?.cancel()
        threadUnreadJob = viewModelScope.launch {
            while (isActive) {
                if (settings.value.threadUnreadIndicator != ThreadUnreadIndicator.Off) {
                    refreshThreadUnread()
                }
                delay(THREAD_UNREAD_REFRESH_MS)
            }
        }
    }

    private suspend fun refreshThreadUnread() {
        val roomId = currentState.roomId
        if (roomId.isBlank()) return
        val counts = service.port.threadUnreadCounts(roomId).getOrNull() ?: return
        val unread = counts.associate { counts ->
            counts.threadId to ThreadUnreadUi(
                messages = counts.unreadMessages,
                notifications = counts.unreadNotifications,
                mentions = counts.unreadMentions,
            )
        }
        if (unread != currentState.threadUnread) {
            updateState { copy(threadUnread = unread) }
        }
    }

    private fun scheduleCatchUpTimeout(timeoutMs: Long = 8000L) {
        catchUpTimeoutJob?.cancel()
        catchUpTimeoutJob = viewModelScope.launch {
            delay(timeoutMs)
            if (currentState.isCatchingUp) {
                Logger.d("Room ${currentState.roomId} catch-up timeout, clearing banner")
                updateState { copy(isCatchingUp = false) }
            }
        }
    }

    private fun processDiff(diff: TimelineDiff<MessageEvent>) {
        var delta: List<MessageEvent> = emptyList()
        var didClear = false
        val isLiveAppend = when (diff) {
            is TimelineDiff.Append -> diff.items.isNotEmpty()
            is TimelineDiff.Prepend -> true
            is TimelineDiff.UpdateByItemId, is TimelineDiff.Insert -> true
            else -> false
        }
        if (diff is TimelineDiff.Reset) {
            Logger.d("Room ${currentState.roomId} Reset items=${diff.items.size}")
        }

        updateState {
            val r = TimelineListReducer.apply(
                current = allEvents,
                diff = diff,
                itemIdOf = { it.itemId },
                stableIdOf = { it.stableKey() },
                timeOf = { it.timestampMs },
                tieOf = { it.stableKey() },
            )
            delta = r.delta
            didClear = r.cleared

            var newAll = r.list
            if (r.reset && newAll.size < allEvents.size) {
                val lostPending = allEvents.filter { ev ->
                    !ev.txnId.isNullOrBlank() &&
                        newAll.none { it.itemId == ev.itemId }
                }
                if (lostPending.isNotEmpty()) {
                    newAll = newAll.toMutableList().also { list ->
                        lostPending.forEach { list.add(it) }
                    }
                }
            }

            var thumbs = thumbByEvent
            newAll.forEach { ev ->
                thumbs = ev.withBridgedThumb(thumbs) ?: thumbs
            }

            copy(
                allEvents = newAll,
                events = filteredVisibleEvents(newAll),
                thumbByEvent = thumbs,
                hasTimelineSnapshot = when {
                    r.reset -> true
                    r.cleared -> false
                    else -> hasTimelineSnapshot
                },
                isCatchingUp = when {
                    r.reset -> true
                    r.cleared -> false
                    isLiveAppend -> false
                    else -> isCatchingUp
                }
            )
        }

        if (diff is TimelineDiff.Reset) {
            launch { refreshOwnLastRead() }
        }
        resolvePendingReadMarker()

        if (isLiveAppend) {
            val replies = delta.filter { it.sender != myUserId && it.timestampMs > 0 }
            if (replies.isNotEmpty()) {
                val json = kotlinx.serialization.json.Json
                val toCancel = runCatching {
                    json.decodeFromString<List<ScheduledMessage>>(settings.value.scheduledMessagesJson)
                }.getOrDefault(emptyList()).filter { scheduled ->
                    scheduled.roomId == currentState.roomId &&
                        scheduled.cancelOnReply &&
                        replies.any { it.timestampMs >= scheduled.createdAtMs }
                }
                if (toCancel.isNotEmpty()) {
                    launch {
                        toCancel.forEach { scheduled ->
                            if (service.port.updateDelayedEvent(scheduled.delayId, "cancel").isSuccess) {
                                forgetScheduled(scheduled.delayId)
                            }
                        }
                    }
                }
            }
        }

        val firedDelayIds = delta.mapNotNull { it.delayId?.takeIf { id -> id.isNotBlank() } }.toSet()
        if (firedDelayIds.isNotEmpty()) {
            val json = kotlinx.serialization.json.Json
            val fired = runCatching {
                json.decodeFromString<List<ScheduledMessage>>(settings.value.scheduledMessagesJson)
            }.getOrDefault(emptyList()).filter { it.delayId in firedDelayIds }
            if (fired.isNotEmpty()) {
                launch { fired.forEach { forgetScheduled(it.delayId) } }
            }
        }

        val threadRootsSeen = delta
            .mapNotNull { event ->
                event.threadRootEventId?.takeIf { it.isNotBlank() }?.let { root -> event.eventId to root }
            }
            .toMap()
        ThreadReplyIndex.record(currentState.roomId, threadRootsSeen)

        val visibleDelta = filteredDeltaEvents(delta)
        if (diff is TimelineDiff.Reset) {
            scheduleCatchUpTimeout()
            refreshRoomMembers()
        } else if (isLiveAppend && visibleDelta.isNotEmpty()) {
            catchUpTimeoutJob?.cancel()
        }
        if (!didClear && visibleDelta.isNotEmpty()) {
            postProcessNewEvents(visibleDelta)
        }

        recomputeLiveLocationShares()
        recomputeDerived()
        armDeletedMessageTimer()
    }

    private fun observeTyping() {
        launch {
            typingToken?.let { runCatching { service.portOrNull?.stopTypingObserver(it) } }
            typingToken = service.observeTyping(currentState.roomId) { names ->
                updateState { copy(typingNames = names) }
            }
        }
    }

    private fun observeRoomCallState() {
        launch {
            roomCallStateToken?.let { runCatching { service.portOrNull?.unobserveRoomCallState(it) } }
            roomCallStateToken = null
            remoteCallActiveForRoom = false
            remoteCallIsAudioForRoom = null
            remoteCallParticipants = emptyList()
            recomputeActiveCall()
            roomCallStateToken = service.port.observeRoomCallState(
                currentState.roomId,
                object : RoomCallStateObserver {
                    override fun onUpdate(state: RoomCallState) {
                        remoteCallActiveForRoom = state.hasActiveCall
                        remoteCallIsAudioForRoom = state.callIsAudio
                        remoteCallParticipants = state.activeParticipants
                        recomputeActiveCall()
                    }
                }
            )
        }
    }

    private fun observeRoomStateEvents() {
        launch {
            roomStateToken?.let { runCatching { service.port.unobserveRoomStateEvents(it) } }
            roomStateToken = null
            roomStateToken = runSafe {
                service.port.observeRoomStateEvents(
                    currentState.roomId,
                    "m.room.image_pack",
                    object : MatrixPort.RoomStateObserver {
                        override fun onStateEvents(roomId: String, eventsJson: String) {
                            if (roomId == currentState.roomId) refreshImagePacks()
                        }
                    },
                )
            }
        }
    }

    private fun observeAccountData() {
        launch {
            accountDataToken?.let { runCatching { service.port.unobserveAccountData(it) } }
            accountDataToken = null
            accountDataToken = runSafe {
                service.port.observeAccountData(
                    object : MatrixPort.AccountDataObserver {
                        override fun onChange(field: String, value: String) {
                            if (field == "imagePackRooms") refreshImagePacks()
                        }
                    },
                )
            }
        }
    }

    private fun observeRoomRetention() {
        launch {
            retentionToken?.let { runCatching { service.port.unobserveRoomRetention(it) } }
            retentionToken = null
            retentionToken = runSafe {
                service.port.observeRoomRetention(
                    currentState.roomId,
                    object : MatrixPort.RetentionObserver {
                        override fun onUpdate(maxLifetimeMs: Long?) {
                            updateState { copy(serverRetentionMs = maxLifetimeMs) }
                            recomputeVisibleEvents()
                        }
                    },
                )
            }
        }
    }

    private fun observeRoomInfo() {
        launch {
            val port = service.portOrNull ?: return@launch
            port.roomInfoUpdates(currentState.roomId).collect { snapshot ->
                if (service.portOrNull !== port || currentState.roomId != snapshot.roomId) return@collect
                val actionState = snapshot.actionState
                val avatarMxc = snapshot.profile.avatarUrl
                if (lastRoomAvatarMxc != avatarMxc) {
                    lastRoomAvatarMxc = avatarMxc
                    if (avatarMxc == null) {
                        updateState { copy(roomAvatarUrl = null) }
                    } else {
                        launch {
                            val path = service.avatars.resolve(avatarMxc, px = 96, crop = true)
                            if (path != null && currentState.roomId == snapshot.roomId) {
                                updateState { copy(roomAvatarUrl = path) }
                            }
                        }
                    }
                }
                updateState {
                    copy(
                        roomName = snapshot.profile.name.takeIf { it.isNotBlank() } ?: roomName,
                        isDm = snapshot.profile.isDm,
                        canMentionRoom = snapshot.canMentionRoom,
                        memberCount = snapshot.profile.memberCount,
                        identityKnown = true,
                        voiceCallAction = actionState.voiceCall.toUi(),
                        videoCallAction = actionState.videoCall.toUi(),
                        sendMessageAction = actionState.sendMessage.toUi(),
                        sendReactionAction = actionState.sendReaction.toUi(),
                        editNameAction = actionState.editName.toUi(),
                        editTopicAction = actionState.editTopic.toUi(),
                        inviteAction = actionState.invite.toUi(),
                        manageSettingsAction = actionState.manageSettings.toUi(),
                        redactOthersAction = actionState.redactOthers.toUi(),
                        pinAction = actionState.pin.toUi(),
                    )
                }
                remoteCallActiveForRoom = snapshot.callState.hasActiveCall
                remoteCallIsAudioForRoom = snapshot.callState.callIsAudio
                remoteCallParticipants = snapshot.callState.activeParticipants
                recomputeActiveCall()
                onPinnedEventsChanged(snapshot.pinnedEventIds)
            }
        }
    }

    private fun observeRoomMembership() {
        launch {
            roomMembershipToken?.let { runCatching { service.portOrNull?.unobserveRoomMembership(it) } }
            roomMembershipToken = null
            roomMembershipToken = runSafe {
                service.port.observeRoomMembership(
                    currentState.roomId,
                    object : MatrixPort.RoomMembershipObserver {
                        override fun onChange(membership: RoomListMembership?) {
                            if (membership.keepsRoomOpen()) return
                            _events.trySend(Event.RoomUnavailable(currentState.roomId))
                        }
                    }
                )
            }
        }
    }

    private fun observeOwnReceipt() {
        launch {
            ownReceiptToken?.let { runCatching { service.portOrNull?.stopReceiptsObserver(it) } }
            ownReceiptToken = runSafe {
                service.port.observeOwnReceipt(currentState.roomId, object : ReceiptsObserver {
                    override fun onChanged() {
                        launch { refreshOwnLastRead() }
                    }
                })
            }
            refreshOwnLastRead()
        }
    }

    private suspend fun refreshOwnLastRead() {
        if (!currentState.hasTimelineSnapshot) return
        val refresh = ++readRefresh
        val roomId = currentState.roomId
        val local = service.locallyReadEvent(roomId)
        local?.let { (id, ts) -> updateReadMarker(id, ts) }
        val (id, timestamp) = runSafe { service.port.ownLastRead(roomId) } ?: return
        if (refresh != readRefresh) return
        val resolved = id != null && currentState.allEvents.any { it.eventId == id }
        if (resolved || (local == null && timestamp != null && timestamp > 0)) {
            pendingReadEventIds = emptyList()
            updateReadMarker(id, timestamp)
            return
        }
        val fallback = if (currentState.lastReadEventId == null && currentState.lastReadTs == null) {
            runSafe { service.port.fullyReadEventId(roomId) }
        } else null
        if (refresh != readRefresh) return
        pendingReadEventIds = listOfNotNull(id, fallback).distinct()
        if (pendingReadEventIds.isEmpty()) updateState { copy(hasLoadedLastRead = true) }
        else resolvePendingReadMarker()
    }

    private fun resolvePendingReadMarker() {
        val id = pendingReadEventIds.firstOrNull { candidate ->
            currentState.allEvents.any { it.eventId == candidate }
        } ?: return
        pendingReadEventIds = pendingReadEventIds.takeWhile { it != id }
        updateReadMarker(id, null)
    }

    suspend fun onRoomOpened() = refreshOwnLastRead()

    private fun updateReadMarker(eventId: String?, timestamp: Long?) {
        updateState {
            val previousIndex = allEvents.indexOfLast { it.eventId == lastReadEventId }
            val nextIndex = allEvents.indexOfLast { it.eventId == eventId }
            val previousTs = allEvents.getOrNull(previousIndex)?.timestampMs ?: lastReadTs
            val nextTs = allEvents.getOrNull(nextIndex)?.timestampMs ?: timestamp
            // An id without a resolvable position cannot place the divider: the
            // boundary search needs either the event in the timeline or a timestamp.
            val resolvable = nextIndex >= 0 || (nextTs != null && nextTs > 0L)
            val advances = resolvable && when {
                nextIndex >= 0 && previousIndex >= 0 -> nextIndex >= previousIndex
                else -> previousTs == null || (nextTs != null && nextTs > previousTs) ||
                    (nextTs == previousTs && lastReadEventId == null)
            }
            if (advances) {
                copy(lastReadEventId = eventId, lastReadTs = nextTs, hasLoadedLastRead = true)
            } else {
                copy(hasLoadedLastRead = true)
            }
        }
    }

    private fun recomputeLiveLocationShares() {
        updateState {
            val updated = liveLocationShares.toMutableMap()
            val items = allEvents
            var idx = 0
            while (idx < items.size) {
                val ll = items[idx].liveLocation
                if (ll != null) {
                    val existing = updated[ll.userId]
                    if (existing != null && (existing.geoUri.isBlank() || existing.tsMs < ll.tsMs)) {
                        updated[ll.userId] = existing.copy(geoUri = ll.geoUri, tsMs = ll.tsMs)
                    }
                }
                idx++
            }
            copy(liveLocationShares = updated)
        }
    }

    private fun recomputeDerived() {
        val s = currentState
        val me = s.myUserId ?: return

        if (s.events.isEmpty()) {
            updateState { copy(lastIncomingFromOthersTs = null, lastOutgoingRead = false) }
            return
        }

        val lastIncoming = s.events.asSequence().filter { it.sender != me }.maxOfOrNull { it.timestampMs }
        updateState { copy(lastIncomingFromOthersTs = lastIncoming) }

        if (s.isDm) recomputeReadStatuses()
    }

    private fun recomputeReadStatuses() {
        val s = currentState
        if (!s.isDm) return

        val me = s.myUserId ?: return
        val lastOutgoing = s.events.lastOrNull { it.sender == me } ?: run {
            updateState { copy(lastOutgoingRead = false) }
            return
        }

        val peer = dmPeer ?: return
        launch {
            val read = runSafe {
                service.port.isEventReadBy(s.roomId, lastOutgoing.eventId, peer)
            } ?: false
            updateState { copy(lastOutgoingRead = read) }
        }
    }

    private fun resolveMessageInfoAvatars(entries: List<SeenByEntry>) {
        entries.forEach { entry ->
            resolveAvatar(service, entry.avatarUrl, 64) { path ->
                copy(
                    messageInfoEntries = messageInfoEntries.map { current ->
                        if (current.userId == entry.userId) current.copy(avatarUrl = path) else current
                    }
                )
            }
        }
    }

    private suspend fun loadMessageInfoReactions(
        requestVersion: Long,
        roomId: String,
        eventId: String,
    ) {
        val loaded = runSafe { service.port.reactions(roomId, eventId) }
        if (loaded == null) {
            if (isCurrentMessageInfoRequest(requestVersion, eventId)) {
                val text = getString(Res.string.failed_to_load_reactions)
                updateState {
                    copy(
                        isLoadingMessageInfoReactions = false,
                        messageInfoReactionsError = text,
                    )
                }
            }
            return
        }
        val summaries = loaded.ifEmpty { currentState.messageInfoEvent?.reactions.orEmpty() }

        if (!isCurrentMessageInfoRequest(requestVersion, eventId)) return

        val members = currentState.roomMembers.associateBy { it.userId }
        val details = summaries.map { summary ->
            ReactionDetail(
                key = summary.key,
                count = summary.count,
                users = summary.userIds.map { userId ->
                    val member = members[userId]
                    ReactionUser(
                        userId = userId,
                        displayName = member?.displayName?.takeIf { it.isNotBlank() },
                        avatarUrl = member?.avatarUrl,
                    )
                },
            )
        }

        updateState {
            copy(
                isLoadingMessageInfoReactions = false,
                messageInfoReactionsError = null,
                messageInfoReactions = details,
            )
        }

        val unknown = summaries
            .flatMap { it.userIds }
            .distinct()
            .filterNot(members::containsKey)
            .take(MAX_REACTION_PROFILE_FETCHES)
        if (unknown.isNotEmpty()) {
            val profiles = coroutineScope {
                unknown.map { userId ->
                    async { userId to service.profiles.resolve(userId) }
                }.awaitAll()
            }.toMap()

            if (!isCurrentMessageInfoRequest(requestVersion, eventId)) return

            updateState {
                copy(
                    messageInfoReactions = messageInfoReactions.map { detail ->
                        detail.copy(
                            users = detail.users.map { user ->
                                val profile = profiles[user.userId]
                                if (profile == null) {
                                    user
                                } else {
                                    user.copy(
                                        displayName = user.displayName ?: profile.displayName,
                                        avatarUrl = user.avatarUrl ?: profile.avatarUrl,
                                    )
                                }
                            }
                        )
                    }
                )
            }
        }

        applyReactionAvatars(requestVersion, eventId)
    }

    private suspend fun applyReactionAvatars(requestVersion: Long, eventId: String) {
        if (!isCurrentMessageInfoRequest(requestVersion, eventId)) return
        val users = currentState.messageInfoReactions
            .flatMap { it.users }
            .filter { !it.avatarUrl.isNullOrBlank() && it.avatarPath == null }
            .distinctBy { it.userId }
            .take(MAX_REACTION_AVATARS)
        if (users.isEmpty()) return

        val paths = coroutineScope {
            users.map { user ->
                async {
                    val url = user.avatarUrl ?: return@async null
                    val path = runSafe { service.avatars.resolve(url, px = 64, crop = true) }
                    if (path != null) user.userId to path else null
                }
            }.awaitAll()
        }.filterNotNull().toMap()

        if (paths.isEmpty()) return
        if (!isCurrentMessageInfoRequest(requestVersion, eventId)) return

        updateState {
            copy(
                messageInfoReactions = messageInfoReactions.map { detail ->
                    detail.copy(
                        users = detail.users.map { user ->
                            val path = paths[user.userId]
                            if (path != null) user.copy(avatarPath = path) else user
                        }
                    )
                }
            )
        }
    }

    private fun mediaPreviewsAllowed(): Boolean =
        settings.value.mediaPreviews.allowsMediaPreviews(currentState.isDm)

    private fun linkPreviewsAllowed(): Boolean =
        settings.value.linkPreviews.allowsLinkPreviews(currentState.isRoomEncrypted)

    private fun prefetchLinkPreviews(events: List<MessageEvent>) {
        if (!linkPreviewsAllowed()) return

        events.forEach { ev ->
            ensureLinkPreview(ev)
        }
    }

    private fun prefetchThumbnailsForEvents(events: List<MessageEvent>) {
        if (!mediaPreviewsAllowed()) return

        events.forEach { ev ->
            ensureThumbnail(ev)
        }
    }

    private fun prefetchMentionProfiles(events: List<MessageEvent>) {
        val known = currentState.mentionProfilesByUserId
        val wanted = LinkedHashSet<String>()
        // The timeline already carries a name for everyone who spoke, which covers the
        // common case of being mentioned by someone in view.
        val seen = LinkedHashMap<String, UserProfile>()
        events.forEach { event ->
            val senderName = event.senderDisplayName
            if (!senderName.isNullOrBlank()) {
                seen[event.sender] = UserProfile(senderName, event.senderAvatarUrl)
            }
            event.mentionedUserIds.forEach { userId ->
                if (userId.isNotBlank() && userId !in known) wanted += userId
            }
        }
        if (wanted.isEmpty()) return

        launch {
            service.profiles.rememberAll(seen + currentState.roomMembers
                .filter { it.userId in wanted }
                .mapNotNull { member ->
                    member.displayName?.let { member.userId to UserProfile(it, member.avatarUrl) }
                }
                .toMap())

            val resolved = LinkedHashMap<String, MentionProfileUi>()
            wanted.take(24).forEach { userId ->
                val profile = withTimeoutOrNull(8_000) {
                    runCatching { service.profiles.resolve(userId) }.getOrNull()
                }
                val name = profile?.displayName?.takeIf { it.isNotBlank() } ?: userId
                val avatarUrl = profile?.avatarUrl
                val avatarPath = if (avatarUrl != null && mediaPreviewsAllowed()) {
                    runCatching { service.avatars.resolve(avatarUrl, px = 64, crop = true) }.getOrNull()
                } else {
                    null
                }
                resolved[userId] = MentionProfileUi(userId, name, avatarPath)
            }
            if (resolved.isEmpty()) return@launch
            updateState { copy(mentionProfilesByUserId = mentionProfilesByUserId + resolved) }
        }
    }

    fun ensureLinkPreview(event: MessageEvent) {
        if (!linkPreviewsAllowed()) return
        if (event.isRedacted || event.eventId.isBlank()) return
        if (currentState.linkPreviewByEvent.containsKey(event.eventId)) return
        if (!linkPreviewFetchInFlight.add(event.eventId)) return

        val link = firstLinkIn(event.body, event.formattedBody)
        if (link == null) {
            rememberLinkPreview(event.eventId, null)
            linkPreviewFetchInFlight.remove(event.eventId)
            return
        }

        launch {
            try {
                val preview = service.linkPreviews.resolve(link)
                rememberLinkPreview(event.eventId, preview)

                val mxc = preview?.imageMxcUri ?: return@launch
                if (!mediaPreviewsAllowed()) return@launch
                val path = service.avatars.resolve(mxc, px = LINK_PREVIEW_IMAGE_PX, crop = false)
                    ?: return@launch
                updateState {
                    copy(linkPreviewImageByEvent = linkPreviewImageByEvent + (event.eventId to path))
                }
            } finally {
                linkPreviewFetchInFlight.remove(event.eventId)
            }
        }
    }

    private fun rememberLinkPreview(eventId: String, preview: LinkPreview?) = updateState {
        copy(linkPreviewByEvent = linkPreviewByEvent + (eventId to preview))
    }

    fun showMediaPreview(event: MessageEvent) {
        if (mediaPreviewsAllowed()) return
        if (event.eventId.isNotBlank() && event.eventId !in currentState.revealedPreviewEventIds) {
            updateState { copy(revealedPreviewEventIds = revealedPreviewEventIds + event.eventId) }
        }
        ensureThumbnail(event)
    }

    fun ensureThumbnail(event: MessageEvent, retryAttempt: Int = 0) {
        ensureReplyThumbnail(event)
        ensureEmotes(event)
        if (!mediaPreviewsAllowed() && event.eventId !in currentState.revealedPreviewEventIds) return
        val key = event.thumbKey ?: return
        if (currentState.thumbByEvent.containsKey(key)) return
        val bridged = event.withBridgedThumb(currentState.thumbByEvent)
        if (bridged != null) {
            updateState { copy(thumbByEvent = bridged) }
            return
        }
        if (key in thumbnailFetchInFlight) return

        val a = event.attachment
        val s = event.sticker
        if (event.eventId.isBlank() && a?.kind == AttachmentKind.Video) return
        val hasValidMedia = when {
            a != null -> {
                if (a.kind != AttachmentKind.Image && a.kind != AttachmentKind.Video && a.thumbnailMxcUri == null) false
                else (a.thumbnailMxcUri ?: a.mxcUri).isNotBlank()
            }
            s != null -> (s.thumbnailMxcUri ?: s.mxcUri).isNotBlank()
            else -> false
        }
        if (!hasValidMedia) return
        if (!thumbnailFetchInFlight.add(key)) return

        launch {
            var retryPending = false
            try {
                val thumbRequest = a?.let { service.previewThumbnail(it) }
                    ?: s?.let { service.downloadStickerToCache(it) }
                val path = thumbRequest?.getOrNull()?.takeIf { it.isNotBlank() }
                if (path != null) {
                    updateState { copy(thumbByEvent = thumbByEvent + (key to path)) }
                } else if (retryAttempt < THUMBNAIL_FETCH_ATTEMPTS - 1) {
                    retryPending = true
                    launch {
                        try {
                            delay(1_000L * (retryAttempt + 1))
                        } finally {
                            thumbnailFetchInFlight.remove(key)
                        }
                        ensureThumbnail(event, retryAttempt + 1)
                    }
                }
            } finally {
                if (!retryPending) thumbnailFetchInFlight.remove(key)
            }
        }
    }

    /**
     * Discovers the inline images in a `formatted_body` and caches them locally.
     *
     * The `src` scan is only a cheap pre-filter; `parseFormattedBody` performs the
     * authoritative parse and repeats the scheme check, so a message crafted to
     * fool this regex still cannot cause a non-mxc fetch.
     */
    fun ensureEmotes(event: MessageEvent) {
        val uris = emoteMxcUrisFrom(event.formattedBody)
        if (uris.isEmpty()) return
        if (!mediaPreviewsAllowed()) return
        val missing = uris
            .filterNot { currentState.emotePathByMxc.containsKey(it) }
            .filter { emoteFetchInFlight.add(it) }
        if (missing.isEmpty()) return

        launch {
            try {
                val resolved = missing.mapNotNull { mxc ->
                    service.emoteToCache(mxc, px = EMOTE_PX)
                        ?.takeIf { it.isNotBlank() }
                        ?.let { mxc to it }
                }.toMap()
                if (resolved.isNotEmpty()) {
                    updateState { copy(emotePathByMxc = emotePathByMxc + resolved) }
                }
            } finally {
                missing.forEach { emoteFetchInFlight.remove(it) }
            }
        }
    }

    private fun ensureReplyThumbnail(event: MessageEvent, retryAttempt: Int = 0) {
        if (!mediaPreviewsAllowed()) return
        val replyId = event.replyToEventId?.takeIf { it.isNotBlank() } ?: return
        val preview = event.replyPreview ?: return
        if (preview.kind != ReplyPreviewKind.Image &&
            preview.kind != ReplyPreviewKind.Video &&
            preview.kind != ReplyPreviewKind.Sticker
        ) return
        if (currentState.replyThumbByEvent.containsKey(replyId) ||
            currentState.thumbByEvent.containsKey(replyId)
        ) return

        val inFlightKey = "reply:$replyId"
        if (!thumbnailFetchInFlight.add(inFlightKey)) return

        val attachment = preview.attachment
        val sticker = preview.sticker
        if (attachment == null && sticker == null) {
            thumbnailFetchInFlight.remove(inFlightKey)
            return
        }

        launch {
            var retryPending = false
            try {
                val result = attachment?.let { service.thumbnailToCache(it, 320, 320, true) }
                    ?: sticker?.let { service.port.downloadStickerToCache(it) }
                val path = result?.getOrNull()?.takeIf { it.isNotBlank() }
                if (path != null) {
                    updateState {
                        copy(replyThumbByEvent = replyThumbByEvent + (replyId to path))
                    }
                } else if (retryAttempt < THUMBNAIL_FETCH_ATTEMPTS - 1) {
                    retryPending = true
                    launch {
                        try {
                            delay(1_000L * (retryAttempt + 1))
                        } finally {
                            thumbnailFetchInFlight.remove(inFlightKey)
                        }
                        ensureReplyThumbnail(event, retryAttempt + 1)
                    }
                }
            } finally {
                if (!retryPending) thumbnailFetchInFlight.remove(inFlightKey)
            }
        }
    }

    private fun prefetchAudioForEvents(events: List<MessageEvent>) {
        if (!mediaPreviewsAllowed()) return
        events.forEach { ev ->
            val a = ev.attachment ?: return@forEach
            if (a.kind != AttachmentKind.Audio) return@forEach
            if (currentState.audioFileByEvent.containsKey(ev.eventId)) return@forEach
            if (ev.eventId.isBlank()) return@forEach
            val eventId = ev.eventId
            if (!audioFetchInFlight.add(eventId)) return@forEach

            launch {
                try {
                    val nameHint = "voice_${eventId}.${voiceMessageExtension}"
                    val path = retryUntilPresent(attempts = 3, delayMs = 1_000) {
                        service.port.downloadAttachmentToCache(a, nameHint).getOrNull()
                            ?.takeIf { it.isNotBlank() }
                    }
                    if (path != null) {
                        updateState {
                            copy(
                                audioFileByEvent = audioFileByEvent + (eventId to path),
                                waveformByEvent = a.waveform?.let { waveformByEvent + (eventId to it) } ?: waveformByEvent
                            )
                        }
                    }
                } finally {
                    audioFetchInFlight.remove(eventId)
                }
            }
        }
    }

    private fun List<MessageEvent>.withoutThreadReplies(): List<MessageEvent> {
        val roomId = currentState.roomId
        return this.filter { event ->
            event.threadRootEventId == null && ThreadReplyIndex.rootOf(roomId, event.eventId) == null
        }
    }

    private fun List<MessageEvent>.dedupByItemId(): List<MessageEvent> =
        distinctBy { it.itemId }

    private fun MessageEvent.stableKey(): String =
        when {
            !txnId.isNullOrBlank() -> "t:$txnId"
            eventId.isNotBlank() -> "e:$eventId"
            else -> "i:$itemId"
        }

    //  Draft helpers

    private suspend fun loadDraft(roomId: String): String? =
        ComposerDrafts.text(settingsRepo.flow.first().roomDraftsJson, ComposerDrafts.roomKey(roomId))

    private suspend fun saveDraft(roomId: String, text: String) {
        settingsRepo.update { settings ->
            settings.copy(
                roomDraftsJson = ComposerDrafts.updated(
                    settings.roomDraftsJson,
                    ComposerDrafts.roomKey(roomId),
                    text,
                )
            )
        }
    }

    override fun onCleared() {
        super.onCleared()
        checkedThreadRootsViaApi.clear()
        typingToken?.let { runCatching { service.portOrNull?.stopTypingObserver(it) } }
        ownReceiptToken?.let { runCatching { service.portOrNull?.stopReceiptsObserver(it) } }
        roomCallStateToken?.let { runCatching { service.portOrNull?.unobserveRoomCallState(it) } }
        roomMembershipToken?.let { runCatching { service.portOrNull?.unobserveRoomMembership(it) } }
        roomStateToken?.let { runCatching { service.portOrNull?.unobserveRoomStateEvents(it) } }
        accountDataToken?.let { runCatching { service.portOrNull?.unobserveAccountData(it) } }
        retentionToken?.let { runCatching { service.portOrNull?.unobserveRoomRetention(it) } }
        threadUnreadJob?.cancel()
        currentState.liveLocationSubToken?.let { runCatching { service.portOrNull?.stopObserveLiveLocation(it) } }
        liveLocationBeaconToken?.let { runCatching { service.portOrNull?.unsubscribeFromOwnBeaconInfoUpdates(it) } }
        LiveLocationSharingCoordinator.onLocationDispatched = null
        LiveLocationSharingCoordinator.onError = null
    }
}
