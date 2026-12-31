package org.mlm.mages.ui.viewmodel
import co.touchlab.kermit.Logger

import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import io.github.mlmgames.settings.core.SettingsRepository
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.isActive
import mages.shared.generated.resources.*
import org.koin.core.component.inject
import org.mlm.mages.AttachmentInfo
import org.mlm.mages.AttachmentKind
import org.mlm.mages.MatrixService
import org.mlm.mages.RoomSummary
import org.mlm.mages.StickerInfo
import org.mlm.mages.matrix.LatestRoomEvent
import org.mlm.mages.matrix.MatrixPort
import org.mlm.mages.matrix.RoomListEntry
import org.mlm.mages.matrix.RoomNotificationMode
import org.mlm.mages.matrix.allowsMediaPreviews
import org.mlm.mages.platform.LiveLocationSharingCoordinator
import org.mlm.mages.settings.AppSettings
import org.mlm.mages.settings.MediaPreviewsMode
import org.mlm.mages.settings.RoomSwipeAction
import org.mlm.mages.settings.readReceiptsForRoom
import org.mlm.mages.ui.LastMessageType
import org.mlm.mages.ui.RoomListItemUi
import org.mlm.mages.ui.RoomTypeFilter
import org.mlm.mages.ui.RoomsUiState
import org.mlm.mages.ui.ScheduledMessage
import org.mlm.mages.ui.SpaceBadgeUi
import org.mlm.mages.ui.util.nowMs
import org.jetbrains.compose.resources.getString
import org.jetbrains.compose.resources.StringResource
import mages.shared.generated.resources.Res

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class RoomsViewModel(
    private val service: MatrixService
) : BaseViewModel<RoomsUiState>(RoomsUiState(isLoading = true)) {

    private val settingsRepo: SettingsRepository<AppSettings> by inject()
    private val settings = settingsRepo.flow
        .stateIn(viewModelScope, SharingStarted.Eagerly, AppSettings())

    // One-time events
    sealed class Event {
        data class OpenRoom(val roomId: String, val name: String) : Event()
        data class OpenSpace(val spaceId: String, val name: String) : Event()
        data class RoomsLeft(val roomIds: Set<String>) : Event()
        data class ShowError(val message: String) : Event()
    }

    private val _events = Channel<Event>(Channel.BUFFERED)
    val events = _events.receiveAsFlow()

    private var connToken: ULong? = null
    private var roomListToken: ULong? = null
    private var initialized = false
    private var observerJob: Job? = null
    private var subscribePrefetchJob: Job? = null
    private val stickerPreviewPathByMxc = mutableMapOf<String, String>()
    private val stickerPreviewFetchInFlight = mutableSetOf<String>()
    private val latestStickerByRoomId = mutableMapOf<String, StickerInfo>()
    private val imagePreviewPathByMxc = mutableMapOf<String, String>()
    private val imagePreviewFetchInFlight = mutableSetOf<String>()
    private val latestImageByRoomId = mutableMapOf<String, AttachmentInfo>()

    init {
        observeScheduled(settingsRepo.flow, null, {
            service.port.listDelayedEvents().getOrDefault(emptyList())
        }) { merged ->
            updateState { copy(scheduledMessages = merged) }
        }
        launch {
            settingsRepo.flow.collect { current ->
                recomputeGroupedRooms()
                prefetchVisibleStickerPreviews(current.mediaPreviews)
                prefetchVisibleImagePreviews(current.mediaPreviews)
                loadRoomListHeroes()
            }
        }

        launch {
            // A scheduled entry only exists once the homeserver accepted it, so
            // an entry whose send time is long past was delivered while the app
            // was closed or another room was open. Drop the stale bookkeeping.
            val json = kotlinx.serialization.json.Json
            while (isActive) {
                val now = nowMs()
                val due = runCatching {
                    json.decodeFromString<List<ScheduledMessage>>(settings.value.scheduledMessagesJson)
                }.getOrDefault(emptyList()).filter { now - it.sendAtMs > SCHEDULE_STALE_AFTER_MS }
                if (due.isNotEmpty()) {
                    settingsRepo.update { settings ->
                        val existing = runCatching {
                            json.decodeFromString<List<ScheduledMessage>>(settings.scheduledMessagesJson)
                        }.getOrDefault(emptyList())
                        settings.copy(
                            scheduledMessagesJson = json.encodeToString(
                                existing.filterNot { entry -> due.any { it.delayId == entry.delayId } }
                            )
                        )
                    }
                }
                delay(STALE_SWEEP_INTERVAL_MS)
            }
        }

        launch {
            service.activeAccount
                .flatMapLatest { account ->
                    if (account != null && service.port.supportsLiveObservers) {
                        service.observeTotalUnread()
                    } else {
                        flowOf(0uL)
                    }
                }
                .collect { count -> updateState { copy(totalUnreadCount = count) } }
        }

        observerJob = launch {
            while (!service.isLoggedInSuspend()) {
                delay(100)
            }

            service.activeAccount.collect { account ->
                if (account != null) {
                    resetObservers()
                    observeConnection()
                    bootstrapRoomListFromCache()
                    observeRoomList()
                }
            }
        }
    }

    private fun resetObservers() {
        roomListToken?.let { token ->
            runCatching { service.portOrNull?.unobserveRoomList(token) }
        }
        roomListToken = null

        connToken?.let { token ->
            runCatching { service.portOrNull?.stopConnectionObserver(token) }
        }
        connToken = null

        initialized = false
        updateState { RoomsUiState(isLoading = true) }
    }

    //  Public Actions

    fun setSearchQuery(query: String) {
        updateState { copy(roomSearchQuery = query) }
        recomputeGroupedRooms()
    }

    fun toggleUnreadOnly() {
        val next = !currentState.unreadOnly
        updateState { copy(unreadOnly = next) }

        roomListToken?.let { token ->
            launch { service.port.roomListSetUnreadOnly(token, next) }
        }
        recomputeGroupedRooms()
    }

    fun setTypeFilter(filter: RoomTypeFilter) {
        if (currentState.typeFilter == filter) {
            updateState { copy(typeFilter = RoomTypeFilter.All) }
        } else {
            updateState { copy(typeFilter = filter) }
        }
        recomputeGroupedRooms()
    }

    fun cancelScheduled(delayId: String) {
        launch {
            if (!runCatchingResult { service.port.updateDelayedEvent(delayId, "cancel") }.isSuccess) return@launch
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
    }

    fun openScheduledRoom(roomId: String, fallbackName: String) {
        launch {
            val profile = runCatching { service.port.roomProfile(roomId) }.getOrNull()
            openRoom(RoomSummary(roomId, profile?.name?.takeIf { it.isNotBlank() } ?: fallbackName))
        }
    }

    fun openRoom(room: RoomSummary) {
        launch {
            // Trust the row's `isSpace` flag from the room list snapshot rather
            // than re-querying the SDK: a space is classified by its
            // `m.room.create` room_type, and that flag is already computed when
            // the list is built. Re-querying here can race with the snapshot
            // and reclassify a normal room as a space (or vice versa), which
            // made rooms open as empty same-named spaces (#187).
            val isSpace = currentState.allItems
                .firstOrNull { it.roomId == room.id }
                ?.isSpace
                ?: runCatching { service.isSpace(room.id) }.getOrDefault(false)
            if (isSpace) {
                _events.send(Event.OpenSpace(room.id, room.name))
            } else {
                _events.send(Event.OpenRoom(room.id, room.name))
            }
        }
    }

    fun markRead(roomId: String) {
        launch {
            val sendPublicReceipt = settings.value.readReceiptsForRoom(roomId)
            service.port.markRead(roomId, sendPublicReceipt).onSuccess {
                updateState {
                    copy(
                        unread = unread - roomId,
                        allItems = allItems.map {
                            if (it.roomId == roomId) {
                                it.copy(unreadCount = 0, hasUnreadMessages = false, isMarkedUnread = false)
                            } else {
                                it
                            }
                        }
                    )
                }
                recomputeGroupedRooms()
            }
        }
    }

    fun markUnread(roomId: String) {
        launch {
            service.port.setMarkUnread(roomId, true).onSuccess {
                updateState {
                    copy(
                        unread = unread + (roomId to 1),
                        allItems = allItems.map { item ->
                            if (item.roomId == roomId) item.copy(hasUnreadMessages = true, isMarkedUnread = true) else item
                        }
                    )
                }
                recomputeGroupedRooms()
            }
        }
    }

    fun onListSwipeAction(action: RoomSwipeAction, roomId: String) {
        when (action) {
            RoomSwipeAction.MarkRead -> markRead(roomId)
            RoomSwipeAction.MarkUnread -> markUnread(roomId)
            RoomSwipeAction.ToggleUnread -> {
                val item = currentState.allItems.firstOrNull { it.roomId == roomId } ?: return
                if (item.isMarkedUnread || item.unreadCount > 0 || item.hasUnreadMessages) {
                    markRead(roomId)
                } else {
                    markUnread(roomId)
                }
            }
            RoomSwipeAction.Nothing -> Unit
        }
    }

    fun toggleFavourite(roomId: String, currentFavourite: Boolean) {
        setFavourite(roomId, !currentFavourite)
    }

    fun toggleLowPriority(roomId: String, currentLowPriority: Boolean) {
        setLowPriority(roomId, !currentLowPriority)
    }

    private fun setFavourite(roomId: String, favourite: Boolean) {
        launch {
            service.port.setRoomFavourite(roomId, favourite).onSuccess {
                updateState {
                    copy(favourites = if (favourite) favourites + roomId else favourites - roomId)
                }
                recomputeGroupedRooms()
            }
        }
    }

    private fun setLowPriority(roomId: String, enabled: Boolean) {
        launch {
            service.port.setRoomLowPriority(roomId, enabled).onSuccess {
                updateState {
                    copy(lowPriority = if (enabled) lowPriority + roomId else lowPriority - roomId)
                }
                recomputeGroupedRooms()
            }
        }
    }

    private fun setMuted(roomId: String, muted: Boolean) {
        launch {
            service.port.setRoomNotificationMode(
                roomId,
                if (muted) RoomNotificationMode.Mute else RoomNotificationMode.AllMessages,
            )
        }
    }

    //  Bulk room selection

    fun startRoomSelection(roomId: String) {
        updateState {
            copy(selectionMode = true, selectedRoomIds = setOf(roomId))
        }
    }

    fun toggleRoomSelection(roomId: String) {
        val selected = currentState.selectedRoomIds
        updateState {
            copy(selectedRoomIds = if (roomId in selected) selected - roomId else selected + roomId)
        }
    }

    fun selectAllVisibleRooms() {
        val ids = (currentState.favouriteItems + currentState.normalItems + currentState.lowPriorityItems)
            .map { it.roomId }
            .toSet()
        if (ids.isEmpty()) return
        updateState { copy(selectedRoomIds = ids) }
    }

    fun clearRoomSelection() {
        updateState { copy(selectionMode = false, selectedRoomIds = emptySet()) }
    }

    fun bulkMarkRead() = forEachSelectedRoom(::markRead)

    fun bulkMarkUnread() = forEachSelectedRoom(::markUnread)

    fun bulkSetFavourite(favourite: Boolean) = forEachSelectedRoom { setFavourite(it, favourite) }

    fun bulkSetLowPriority(lowPriority: Boolean) = forEachSelectedRoom { setLowPriority(it, lowPriority) }

    fun bulkSetMuted(muted: Boolean) = forEachSelectedRoom { setMuted(it, muted) }

    fun bulkLeaveRooms() {
        val ids = currentState.selectedRoomIds
        if (ids.isEmpty()) return
        clearRoomSelection()
        launch {
            val left = mutableSetOf<String>()
            for (roomId in ids) {
                if (runSafe { service.port.leaveRoom(roomId) }?.isSuccess == true) left += roomId
            }
            if (left.isNotEmpty()) _events.send(Event.RoomsLeft(left))
            if (left.size < ids.size) _events.send(Event.ShowError(getString(Res.string.failed_to_leave_room)))
        }
    }

    private fun forEachSelectedRoom(op: (String) -> Unit) {
        val ids = currentState.selectedRoomIds
        if (ids.isEmpty()) return
        clearRoomSelection()
        ids.forEach(op)
    }

    fun refresh() {
        updateState { copy(isLoading = true) }
        runCatching { service.port.enterForeground() }
    }

    fun updateVisibleRange(range: IntRange, threshold: Int = 60) {
        roomListToken?.let { token ->
            launch {
                service.port.roomListUpdateVisibleRange(token, range.toList(), threshold)
                    .onFailure { Logger.w("Failed to update visible range: ${it.message}") }
            }
        }
        subscribePrefetchJob?.cancel()
        subscribePrefetchJob = launch {
            delay(300)
            if (range.isEmpty()) return@launch
            val items = currentState.allItems
            if (items.isEmpty()) return@launch
            val extendedEnd = (range.last + 20).coerceAtMost(items.lastIndex)
            val clamped = range.first.coerceIn(0, items.lastIndex)..extendedEnd
            if (clamped.isEmpty()) return@launch
            val roomIds = clamped.mapNotNull { items.getOrNull(it)?.roomId }
                .take(40)
            if (roomIds.isEmpty()) return@launch
            service.port.subscribeToVisibleRooms(roomIds)
                .onFailure { Logger.w("Failed to subscribe visible rooms: ${it.message}") }
        }
    }

    private fun RoomListEntry.unreadMarkerCount(): Int {
        val messages = messages.toInt()
        return if (markedUnread) maxOf(messages, 1) else messages
    }

    private fun mapRoomSummary(entry: RoomListEntry): RoomSummary {
        return RoomSummary(
            id = entry.roomId,
            name = entry.name,
            avatarUrl = entry.avatarUrl,
            isDm = entry.isDm,
            isEncrypted = entry.isEncrypted
        )
    }

    private fun mapRoomEntryToUi(entry: RoomListEntry): RoomListItemUi {
        val lastEvent = entry.latestEvent
        val lastType = determineMessageType(lastEvent)
        val lastBody = formatBodyForPreview(lastEvent, lastType)
        val lastLabel = bodyLabelForPreview(lastEvent, lastType)
        val lastSticker = lastEvent?.sticker
        val lastImage = lastEvent?.attachment?.takeIf { it.kind == AttachmentKind.Image }
        val spaces = currentState.parentSpaces[entry.roomId].orEmpty()
        val heroes = currentState.roomListHeroes[entry.roomId].orEmpty()

        return RoomListItemUi(
            roomId = entry.roomId,
            name = entry.name,
            avatarUrl = entry.avatarUrl,
            isDm = entry.isDm,
            isEncrypted = entry.isEncrypted,
            unreadCount = entry.notifications.toInt(),
            hasUnreadMessages = entry.messages > 0u || entry.markedUnread,
            isMarkedUnread = entry.markedUnread,
            isFavourite = entry.isFavourite,
            isLowPriority = entry.isLowPriority,
            isInvited = entry.isInvited,
            isSpace = entry.isSpace,
            lastMessageBody = lastBody,
            lastMessageLabel = lastLabel,
            lastMessageSender = lastEvent?.senderDisplayName?.takeIf { it.isNotBlank() } ?: lastEvent?.sender,
            lastMessageType = lastType,
            lastMessageTs = lastEvent?.timestamp,
            lastMessageStickerMxc = lastSticker?.mxcUri,
            lastMessageStickerPath = lastSticker?.mxcUri?.let { stickerPreviewPathByMxc[it] },
            lastMessageStickerMime = lastSticker?.mime,
            lastMessageImageMxc = lastImage?.mxcUri,
            lastMessageImagePath = lastImage?.mxcUri?.let { imagePreviewPathByMxc[it] },
            isSharingLocation = LiveLocationSharingCoordinator.isSharing(entry.roomId),
            peerStatusEmoji = entry.peerStatusEmoji,
            peerStatusText = entry.peerStatusText,
            peerCallJoinedTsMs = entry.peerCallJoinedTsMs,
            heroes = heroes,
            parentSpaces = if (settings.value.showSpaceBadgeInRoomList) {
                spaces.map { space ->
                    SpaceBadgeUi(
                        spaceId = space.spaceId,
                        name = space.name,
                        avatarUrl = currentState.parentSpaceAvatarPath[space.spaceId]
                    )
                }
            } else {
                emptyList()
            }
        )
    }

    // Only re-resolve when the visible room set actually changes; the search box and the
    // type filter call recomputeGroupedRooms on every keystroke. The key lives in the state
    // so it is cleared together with the maps it guards when observers are reset.

    private fun loadRoomListHeroes() {
        val roomIds = currentState.allItems.map { it.roomId }
        if (roomIds.isEmpty()) return
        val key = roomIds.joinToString(",")
        if (key == currentState.roomListHeroesResolvedKey) return
        updateState { copy(roomListHeroesResolvedKey = key) }
        launch {
            val byRoom = runSafe { service.port.fetchRoomHeroes(roomIds) }?.getOrNull().orEmpty()
            updateState {
                fun List<RoomListItemUi>.withHeroes() = map { item ->
                    item.copy(heroes = byRoom[item.roomId].orEmpty())
                }
                copy(
                    roomListHeroes = byRoom,
                    allItems = allItems.withHeroes(),
                    favouriteItems = favouriteItems.withHeroes(),
                    normalItems = normalItems.withHeroes(),
                    lowPriorityItems = lowPriorityItems.withHeroes(),
                    inviteItems = inviteItems.withHeroes(),
                )
            }
        }
    }

    private fun loadParentSpaces() {
        val roomIds = currentState.allItems.map { it.roomId }
        if (roomIds.isEmpty()) return
        val key = roomIds.joinToString(",")
        if (key == currentState.parentSpacesResolvedKey) return
        updateState { copy(parentSpacesResolvedKey = key) }
        launch {
            val byRoom = buildMap {
                for (roomId in roomIds) {
                    val spaces = runSafe { service.roomParentSpaces(roomId) }.orEmpty()
                    if (spaces.isNotEmpty()) put(roomId, spaces)
                }
            }
            updateState {
                fun List<RoomListItemUi>.withBadgeVisibility() = map { item ->
                    if (settings.value.showSpaceBadgeInRoomList) item
                    else item.copy(parentSpaces = emptyList())
                }

                fun List<RoomListItemUi>.withSpaces() = map { item ->
                    val spaces = byRoom[item.roomId]
                    if (spaces == null) item
                    else item.copy(
                        parentSpaces = spaces.map { space ->
                            SpaceBadgeUi(
                                spaceId = space.spaceId,
                                name = space.name,
                                avatarUrl = parentSpaceAvatarPath[space.spaceId]
                            )
                        }
                    )
                }.withBadgeVisibility()
                copy(
                    parentSpaces = byRoom,
                    allItems = allItems.withSpaces(),
                    favouriteItems = favouriteItems.withSpaces(),
                    normalItems = normalItems.withSpaces(),
                    lowPriorityItems = lowPriorityItems.withSpaces(),
                    inviteItems = inviteItems.withSpaces()
                )
            }
            byRoom.values.flatten().distinctBy { it.spaceId }.forEach { space ->
                maybePrefetchParentSpaceAvatar(space.spaceId, space.avatarUrl)
            }
            recomputeGroupedRooms()
        }
    }


    private fun determineMessageType(event: LatestRoomEvent?): LastMessageType {
        if (event == null) return LastMessageType.Unknown
        if (event.isRedacted) return LastMessageType.Redacted

        val msgtype = event.msgtype
        val evType = event.eventType

        return when {
            msgtype == "m.image"    -> LastMessageType.Image
            msgtype == "m.video"    -> LastMessageType.Video
            msgtype == "m.audio"    -> LastMessageType.Audio
            msgtype == "m.file"     -> LastMessageType.File
            msgtype == "m.sticker"  -> LastMessageType.Sticker
            msgtype == "m.location" -> LastMessageType.Location
            evType  == "m.poll.start"   -> LastMessageType.Poll
            evType  == "m.call.invite"  -> LastMessageType.Call
            evType  == "m.rtc.notification" -> LastMessageType.Call
            evType  == "m.call.notify" -> LastMessageType.Call
            evType == "m.room.member" ||
                evType == "m.room.create" ||
                evType == "m.room.name" ||
                evType == "m.room.topic" ||
                evType == "m.room.avatar" ||
                evType == "m.room.canonical_alias" ||
                evType == "m.room.encryption" ||
                evType == "m.room.guest_access" ||
                evType == "m.room.history_visibility" ||
                evType == "m.room.join_rules" ||
                evType == "m.room.power_levels" ||
                evType == "m.room.server_acl" ||
                evType == "m.room.third_party_invite" ||
                evType == "m.room.pinned_events" ||
                evType == "m.space.child" ||
                evType == "m.space.parent" ||
                evType == "m.policy.rule.room" ||
                evType == "m.policy.rule.server" ||
                evType == "m.policy.rule.user" -> LastMessageType.Membership
            event.isEncrypted && event.body == null -> LastMessageType.Encrypted
            else -> LastMessageType.Text
        }
    }

    private fun formatBodyForPreview(event: LatestRoomEvent?, type: LastMessageType): String? {
        if (event == null) return null
        if (type == LastMessageType.Call) return event.body
        val body = event.body

        if (body != null && body.startsWith("mxc://")) return null
        if (event.msgtype == "m.emote" && body != null) return "* $body"
        return body
    }

    private fun bodyLabelForPreview(event: LatestRoomEvent?, type: LastMessageType): StringResource? {
        if (event == null) return null
        if (type == LastMessageType.Call) return if (event.body == null) Res.string.call else null
        val body = event.body

        if (body != null && body.startsWith("mxc://")) {
            return when (type) {
                LastMessageType.Image -> Res.string.photo
                LastMessageType.Video -> Res.string.video
                LastMessageType.Audio -> Res.string.audio
                LastMessageType.File  -> Res.string.file
                else -> null
            }
        }
        return null
    }

    //  Private Methods

    private fun observeRoomList() {
        if (roomListToken != null) return

        launch {
            try {
                roomListToken = service.port.observeRoomList(object : MatrixPort.RoomListObserver {
                    override fun onReset(items: List<RoomListEntry>) {
                        initialized = true

                        if (items.isEmpty() && currentState.allItems.isNotEmpty() && currentState.offlineBanner != null) {
                            updateState { copy(isLoading = false) }
                            return
                        }

                        items.forEach { maybePrefetchRoomAvatar(it.roomId, it.avatarUrl) }
                        items.forEach { maybePrefetchStickerPreview(it) }
                        items.forEach { maybePrefetchImagePreview(it) }
                        val domainRooms = items.map(::mapRoomSummary)
                        val uiItems     = items.map(::mapRoomEntryToUi)

                        updateState {
                            copy(
                                rooms = domainRooms,
                                unread = items.associate { e -> e.roomId to e.unreadMarkerCount() },
                                favourites = items.filter { e -> e.isFavourite }.map { e -> e.roomId }.toSet(),
                                lowPriority = items.filter { e -> e.isLowPriority }.map { e -> e.roomId }.toSet(),
                                allItems = uiItems,
                                isLoading = false
                            )
                        }
                        recomputeGroupedRooms()
                    }

                    override fun onUpdate(item: RoomListEntry) {
                        maybePrefetchRoomAvatar(item.roomId, item.avatarUrl)
                        maybePrefetchStickerPreview(item)
                        maybePrefetchImagePreview(item)
                        updateState {
                            val updatedRooms = rooms.map { room ->
                                if (room.id == item.roomId) mapRoomSummary(item) else room
                            }

                            val updatedUiItems = allItems.map { existing ->
                                if (existing.roomId == item.roomId) mapRoomEntryToUi(item) else existing
                            }

                            val updatedUnread = unread.toMutableMap().apply {
                                put(item.roomId, item.unreadMarkerCount())
                            }

                            val updatedFavourites =
                                if (item.isFavourite) favourites + item.roomId else favourites - item.roomId
                            val updatedLowPriority =
                                if (item.isLowPriority) lowPriority + item.roomId else lowPriority - item.roomId

                            copy(
                                rooms = updatedRooms,
                                unread = updatedUnread,
                                favourites = updatedFavourites,
                                lowPriority = updatedLowPriority,
                                allItems = updatedUiItems
                            )
                        }
                        recomputeGroupedRooms()
                    }
                })
            } catch (e: Exception) {
                Logger.w("Failed to observe room list: ${e.message}")
            }
        }
    }

    private fun observeConnection() {
        if (connToken != null) return

        launch {
            try {
                connToken = service.portOrNull?.observeConnection(object : MatrixPort.ConnectionObserver {
                    override fun onConnectionChange(state: MatrixPort.ConnectionState) {
                        val banner: StringResource? = when (state) {
                            MatrixPort.ConnectionState.Disconnected -> Res.string.no_connection
                            MatrixPort.ConnectionState.Reconnecting -> Res.string.reconnecting
                            MatrixPort.ConnectionState.Connecting -> Res.string.connecting
                            else -> null
                        }
                        updateState {
                            copy(
                                offlineBanner = banner,
                                isLoading = if (banner != null && allItems.isEmpty()) false else isLoading
                            )
                        }
                    }
                })
            } catch (e: Exception) {
                Logger.w("Failed to observe connection: ${e.message}")
            }
        }
    }


    private fun recomputeGroupedRooms() {
        val s = currentState
        val query = s.roomSearchQuery.trim()
        val includeSilent = settings.value.includeSilentUnreadInFilter
        val includeSilentInSpacesBadge = settings.value.includeSilentUnreadInSpacesBadge

        fun RoomListItemUi.hasUnread(): Boolean =
            isMarkedUnread || if (includeSilent) hasUnreadMessages || unreadCount > 0 else unreadCount > 0

        fun RoomListItemUi.hasUnreadInSpaces(): Boolean =
            isMarkedUnread || if (includeSilentInSpacesBadge) hasUnreadMessages || unreadCount > 0 else unreadCount > 0

        val visibleRooms = s.allItems.filter { item ->
            when {
                item.isInvited -> true
                item.isSpace -> false
                settings.value.hideSpaceRoomsInRoomList -> s.parentSpaces[item.roomId].isNullOrEmpty()
                else -> true
            }
        }

        var list = visibleRooms

        if (query.isNotBlank()) {
            list = list.filter {
                it.name.contains(query, ignoreCase = true) ||
                        it.roomId.contains(query, ignoreCase = true)
            }
        }

        if (s.unreadOnly) {
            list = list.filter { it.hasUnread() }
        }

        list = when (s.typeFilter) {
            RoomTypeFilter.All -> list
            RoomTypeFilter.Favourites -> list.filter { it.isFavourite }
            RoomTypeFilter.Groups -> list.filter { !it.isDm }
            RoomTypeFilter.Dms -> list.filter { it.isDm }
            RoomTypeFilter.Invites -> list.filter { it.isInvited }
            RoomTypeFilter.SendLater -> emptyList()
        }

        fun sortUnread(items: List<RoomListItemUi>): List<RoomListItemUi> {
            val sortByUnread = settings.value.sortByUnread
            if (!sortByUnread && (!s.unreadOnly || !includeSilent)) return items
            return items.sortedByDescending { it.unreadCount > 0 || it.isMarkedUnread }
        }

        val allFiltered = visibleRooms.filter { !it.isInvited }
        val chipRooms = if (settings.value.excludeLowPriorityFromUnreadBadge) {
            allFiltered.filterNot { it.isLowPriority }
        } else {
            allFiltered
        }
        val unreadChatCount = chipRooms.count { it.hasUnread() }
        val unreadFavouritesCount = chipRooms.count { it.isFavourite && it.hasUnread() }
        val unreadGroupsCount = chipRooms.count { !it.isDm && it.hasUnread() }
        val unreadDmsCount = chipRooms.count { it.isDm && it.hasUnread() }
        val spacesUnreadCount = s.allItems.count { item ->
            if (item.isInvited || s.parentSpaces[item.roomId].isNullOrEmpty()) {
                false
            } else {
                item.hasUnreadInSpaces()
            }
        }
        val favourites  = sortUnread(list.filter { it.isFavourite })
        val lowPriority = sortUnread(list.filter { it.isLowPriority })
        val normal      = sortUnread(list.filter { !it.isFavourite && !it.isLowPriority && !it.isInvited })
        val invites     = visibleRooms.filter { it.isInvited }

        updateState {
            copy(
                favouriteItems = favourites,
                normalItems = normal,
                lowPriorityItems = lowPriority,
                inviteItems = invites,
                unreadChatCount = unreadChatCount,
                unreadFavouritesCount = unreadFavouritesCount,
                unreadGroupsCount = unreadGroupsCount,
                unreadDmsCount = unreadDmsCount,
                spacesUnreadCount = spacesUnreadCount,
            )
        }
        loadParentSpaces()
        loadRoomListHeroes()
    }

    private fun maybePrefetchRoomAvatar(roomId: String, avatarMxc: String?) {
        if (avatarMxc.isNullOrBlank()) return
        if (currentState.roomAvatarUrlByRoomId[roomId] == avatarMxc &&
            currentState.roomAvatarPath.containsKey(roomId)
        ) return

        resolveAvatar(service, avatarMxc, 96) { path ->
            copy(
                roomAvatarPath = roomAvatarPath + (roomId to path),
                roomAvatarUrlByRoomId = roomAvatarUrlByRoomId + (roomId to avatarMxc),
            )
        }
    }

    private fun maybePrefetchParentSpaceAvatar(spaceId: String, avatarMxc: String?) {
        if (avatarMxc.isNullOrBlank()) return
        if (currentState.parentSpaceAvatarPath.containsKey(spaceId)) return

        resolveAvatar(service, avatarMxc, 64) { path ->
            val updated = copy(parentSpaceAvatarPath = parentSpaceAvatarPath + (spaceId to path))
            fun List<RoomListItemUi>.withSpacePath() = map { item ->
                if (item.parentSpaces.none { it.spaceId == spaceId }) item
                else item.copy(
                    parentSpaces = item.parentSpaces.map { badge ->
                        if (badge.spaceId == spaceId) badge.copy(avatarUrl = path) else badge
                    }
                )
            }
            updated.copy(
                allItems = updated.allItems.withSpacePath(),
                favouriteItems = updated.favouriteItems.withSpacePath(),
                normalItems = updated.normalItems.withSpacePath(),
                lowPriorityItems = updated.lowPriorityItems.withSpacePath(),
                inviteItems = updated.inviteItems.withSpacePath()
            )
        }
    }

    private fun maybePrefetchStickerPreview(entry: RoomListEntry) {
        val sticker = entry.latestEvent?.sticker
        if (sticker == null) {
            latestStickerByRoomId.remove(entry.roomId)
            return
        }
        latestStickerByRoomId[entry.roomId] = sticker
        prefetchSticker(sticker, entry.isDm)
    }

    private fun prefetchSticker(
        sticker: StickerInfo,
        isDm: Boolean,
        mode: MediaPreviewsMode = settings.value.mediaPreviews
    ) {
        if (!mode.allowsMediaPreviews(isDm)) return
        val mxc = sticker.mxcUri
        if (mxc.isBlank()) return
        if (stickerPreviewPathByMxc.containsKey(mxc)) return
        if (!stickerPreviewFetchInFlight.add(mxc)) return

        launch {
            try {
                val path = service.downloadStickerToCache(sticker).getOrNull()
                if (!path.isNullOrBlank()) {
                    stickerPreviewPathByMxc[mxc] = path
                    updateState {
                        fun List<RoomListItemUi>.withStickerPath() = map { item ->
                            if (item.lastMessageStickerMxc == mxc) {
                                item.copy(lastMessageStickerPath = path)
                            } else {
                                item
                            }
                        }
                        copy(
                            allItems = allItems.withStickerPath(),
                            favouriteItems = favouriteItems.withStickerPath(),
                            normalItems = normalItems.withStickerPath(),
                            lowPriorityItems = lowPriorityItems.withStickerPath(),
                            inviteItems = inviteItems.withStickerPath()
                        )
                    }
                }
            } finally {
                stickerPreviewFetchInFlight.remove(mxc)
            }
        }
    }

    private fun prefetchVisibleStickerPreviews(mode: MediaPreviewsMode) {
        currentState.allItems.forEach { item ->
            val mxc = item.lastMessageStickerMxc ?: return@forEach
            if (!mode.allowsMediaPreviews(item.isDm)) return@forEach
            val sticker = latestStickerByRoomId[item.roomId] ?: return@forEach
            if (sticker.mxcUri == mxc) prefetchSticker(sticker, item.isDm, mode)
        }
    }

    private fun maybePrefetchImagePreview(entry: RoomListEntry) {
        val image = entry.latestEvent?.attachment?.takeIf { it.kind == AttachmentKind.Image }
        if (image == null) {
            latestImageByRoomId.remove(entry.roomId)
            return
        }
        latestImageByRoomId[entry.roomId] = image
        prefetchImage(image, entry.isDm)
    }

    private fun prefetchImage(
        image: AttachmentInfo,
        isDm: Boolean,
        mode: MediaPreviewsMode = settings.value.mediaPreviews
    ) {
        if (!mode.allowsMediaPreviews(isDm)) return
        val mxc = image.mxcUri
        if (mxc.isBlank()) return
        if (imagePreviewPathByMxc.containsKey(mxc)) return
        if (!imagePreviewFetchInFlight.add(mxc)) return

        launch {
            try {
                val path = service.thumbnailToCache(image, 96, 96, true).getOrNull()
                if (!path.isNullOrBlank()) {
                    imagePreviewPathByMxc[mxc] = path
                    updateState {
                        fun List<RoomListItemUi>.withImagePath() = map { item ->
                            if (item.lastMessageImageMxc == mxc) {
                                item.copy(lastMessageImagePath = path)
                            } else {
                                item
                            }
                        }
                        copy(
                            allItems = allItems.withImagePath(),
                            favouriteItems = favouriteItems.withImagePath(),
                            normalItems = normalItems.withImagePath(),
                            lowPriorityItems = lowPriorityItems.withImagePath(),
                            inviteItems = inviteItems.withImagePath()
                        )
                    }
                }
            } finally {
                imagePreviewFetchInFlight.remove(mxc)
            }
        }
    }

    private fun prefetchVisibleImagePreviews(mode: MediaPreviewsMode) {
        currentState.allItems.forEach { item ->
            val mxc = item.lastMessageImageMxc ?: return@forEach
            if (!mode.allowsMediaPreviews(item.isDm)) return@forEach
            val image = latestImageByRoomId[item.roomId] ?: return@forEach
            if (image.mxcUri == mxc) prefetchImage(image, item.isDm, mode)
        }
    }

    private fun bootstrapRoomListFromCache() {
        viewModelScope.launch {
            if (initialized) return@launch
            if (currentState.allItems.isNotEmpty()) return@launch

            val cached = runCatching { service.port.loadRoomListCache() }
                .getOrElse { emptyList() }

            if (cached.isEmpty()) return@launch
            cached.forEach { maybePrefetchRoomAvatar(it.roomId, it.avatarUrl) }
            cached.forEach { maybePrefetchStickerPreview(it) }
            cached.forEach { maybePrefetchImagePreview(it) }

            val domainRooms = cached.map(::mapRoomSummary)
            val uiItems = cached.map(::mapRoomEntryToUi)

            updateState {
                if (initialized || allItems.isNotEmpty()) this
                else copy(
                    rooms = domainRooms,
                    unread = cached.associate { e -> e.roomId to e.messages.toInt() },
                    favourites = cached.filter { it.isFavourite }.map { it.roomId }.toSet(),
                    lowPriority = cached.filter { it.isLowPriority }.map { it.roomId }.toSet(),
                    allItems = uiItems
                )
            }

            recomputeGroupedRooms()
        }
    }

    override fun onCleared() {
        super.onCleared()
        observerJob?.cancel()

        roomListToken?.let { token ->
            runCatching { service.portOrNull?.unobserveRoomList(token) }
        }
        connToken?.let { token ->
            runCatching { service.portOrNull?.stopConnectionObserver(token) }
        }
    }

    private companion object {
        /** Grace before a past-due schedule is treated as delivered elsewhere. */
        const val SCHEDULE_STALE_AFTER_MS = 10 * 60 * 1000L
        const val STALE_SWEEP_INTERVAL_MS = 60 * 1000L
    }
}
