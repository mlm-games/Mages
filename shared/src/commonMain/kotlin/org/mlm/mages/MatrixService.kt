package org.mlm.mages

import co.touchlab.kermit.Logger
import io.github.mlmgames.settings.core.SettingsRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import mages.shared.generated.resources.*
import org.mlm.mages.accounts.InitOutcome
import org.mlm.mages.matrix.SessionExpiredException
import org.mlm.mages.accounts.AccountStore
import org.mlm.mages.accounts.MatrixAccount
import org.mlm.mages.accounts.MatrixClients
import org.mlm.mages.matrix.*
import org.mlm.mages.settings.AppSettings
import org.mlm.mages.storage.AvatarLoader
import org.mlm.mages.storage.LinkPreviewLoader
import org.mlm.mages.storage.ProfileCache
import kotlin.concurrent.Volatile
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import org.jetbrains.compose.resources.getString
import mages.shared.generated.resources.Res

@OptIn(ExperimentalAtomicApi::class)
class MatrixService(
    val accountStore: AccountStore,
    private val clients: MatrixClients,
    private val settingsRepository: SettingsRepository<AppSettings>,
) {
    val port: MatrixPort
        get() = clients.port

    val portOrNull: MatrixPort?
        get() = clients.portOrNull

    val activeAccount: StateFlow<MatrixAccount?>
        get() = clients.activeAccount

    val accounts: StateFlow<List<MatrixAccount>>
        get() = accountStore.accounts

    suspend fun restoreTemporaryPort(accountId: String) = clients.restoreTemporaryPort(accountId)

    val isReady: StateFlow<Boolean>
        get() = clients.isReady

    private val backgroundScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @Volatile
    private var supervisedSyncStarted = false

    private val _syncStatus = MutableStateFlow<MatrixPort.SyncStatus?>(null)
    val syncStatus: StateFlow<MatrixPort.SyncStatus?> = _syncStatus.asStateFlow()

    private val avatarsRef = AtomicReference<AvatarLoader?>(null)
    val avatars: AvatarLoader
        get() {
            val currentPort = clients.port
            while (true) {
                val loader = avatarsRef.load()
                if (loader != null && loader.port === currentPort) return loader
                val created = AvatarLoader(
                    currentPort,
                    animateAllAvatars = {
                        settingsRepository.flow.first().animateListAvatars
                    },
                )
                if (avatarsRef.compareAndSet(loader, created)) {
                    loader?.shutdown()
                    return created
                }
                created.shutdown()
            }
        }

    private val linkPreviewsRef = AtomicReference<LinkPreviewLoader?>(null)
    val linkPreviews: LinkPreviewLoader
        get() {
            val currentPort = clients.port
            while (true) {
                val loader = linkPreviewsRef.load()
                if (loader != null && loader.port === currentPort) return loader
                val created = LinkPreviewLoader(currentPort)
                if (linkPreviewsRef.compareAndSet(loader, created)) {
                    loader?.shutdown()
                    return created
                }
                created.shutdown()
            }
        }

    private val profilesRef = AtomicReference<ProfileCache?>(null)
    val profiles: ProfileCache
        get() {
            val currentPort = clients.port
            while (true) {
                val cache = profilesRef.load()
                if (cache != null && cache.port === currentPort) return cache
                val created = ProfileCache(currentPort)
                if (profilesRef.compareAndSet(cache, created)) {
                    cache?.shutdown()
                    return created
                }
                created.shutdown()
            }
        }

    suspend fun initFromDisk(proxyUrl: String? = null): Boolean {
        val previousPort = clients.portOrNull
        val result = clients.initFromDisk(proxyUrl)
        if (previousPort !== clients.portOrNull) resetClientCaches()
        return result
    }

    suspend fun init(hs: String) {
        port.init(hs.trim())
    }

    suspend fun login(user: String, password: String, deviceDisplayName: String?) {
        port.login(user.trim(), password, deviceDisplayName)
    }

    suspend fun loginEmail(email: String, password: String, deviceDisplayName: String?) {
        port.loginEmail(email.trim(), password, deviceDisplayName)
    }

    suspend fun loginPhone(country: String, phone: String, password: String, deviceDisplayName: String?) {
        port.loginPhone(country.trim().uppercase(), phone.trim(), password, deviceDisplayName)
    }

    fun isLoggedIn(): Boolean = clients.hasActiveClient()

    suspend fun isLoggedInSuspend(): Boolean = clients.hasActiveClient()

    fun observeSends(): Flow<SendUpdate> = port.observeSends()

    fun observeTotalUnread(): Flow<ULong> = callbackFlow {
        val currentPort = portOrNull ?: run {
            close()
            return@callbackFlow
        }
        val observer = object : MatrixPort.TotalUnreadObserver {
            override fun onUpdate(value: ULong) {
                trySend(value)
            }
        }
        val token = currentPort.observeTotalUnread(observer)
        awaitClose { currentPort.unobserveTotalUnread(token) }
    }

    suspend fun thumbnailToCache(info: AttachmentInfo, w: Int, h: Int, crop: Boolean) =
        port.thumbnailToCache(info, w, h, crop)

    suspend fun startSupervisedSync(externalObserver: MatrixPort.SyncObserver? = null) {
        if (supervisedSyncStarted) return
        supervisedSyncStarted = true

        val wrappedObserver = object : MatrixPort.SyncObserver {
            override fun onState(status: MatrixPort.SyncStatus) {
                _syncStatus.value = status
                externalObserver?.onState(status)
            }
        }
        runCatching { port.startSupervisedSync(wrappedObserver) }
    }

    fun resetSyncState() {
        supervisedSyncStarted = false
        _syncStatus.value = null
    }

    private fun resetClientCaches() {
        resetSyncState()
        locallyReadEvents.clear()
        ThreadReplyIndex.clear()
        avatarsRef.exchange(null)?.shutdown()
        linkPreviewsRef.exchange(null)?.shutdown()
        profilesRef.exchange(null)?.shutdown()
    }

    suspend fun switchAccount(account: MatrixAccount): Result<Unit> {
        return when (clients.switchTo(account)) {
            InitOutcome.Success -> {
                resetClientCaches()
                Result.success(Unit)
            }
            InitOutcome.Expired -> Result.failure(SessionExpiredException(account.userId))
            InitOutcome.Failed -> Result.failure(Exception(getString(Res.string.failed_to_switch_account)))
        }
    }

    suspend fun signInAgain(accountId: String) {
        clients.signInAgain(accountId)
    }

    suspend fun removeAccount(accountId: String) {
        if (clients.activeAccount.value?.id == accountId) {
            resetClientCaches()
        }
        clients.removeAccount(accountId)
    }

    fun timelineDiffs(roomId: String): Flow<TimelineDiff<MessageEvent>> = port.timelineDiffs(roomId)

    fun threadTimelineDiffs(roomId: String, rootEventId: String): Flow<TimelineDiff<MessageEvent>> =
        port.threadTimelineDiffs(roomId, rootEventId)

    suspend fun sendMessage(roomId: String, body: String, formattedBody: String? = null): Result<Unit> =
        port.send(roomId, body, formattedBody)

    suspend fun sendMessageTyped(
        roomId: String,
        body: String,
        formattedBody: String? = null,
        sendType: MessageSendType = MessageSendType.Text,
    ): Result<Unit> = port.sendTyped(roomId, body, formattedBody, sendType)

    suspend fun replyTyped(
        roomId: String,
        inReplyToEventId: String,
        body: String,
        formattedBody: String? = null,
        sendType: MessageSendType = MessageSendType.Text,
    ): Result<Unit> = port.replyTyped(roomId, inReplyToEventId, body, formattedBody, sendType)

    suspend fun sendThreadTextTyped(
        roomId: String,
        rootEventId: String,
        body: String,
        replyToEventId: String? = null,
        formattedBody: String? = null,
        sendType: MessageSendType = MessageSendType.Text,
    ): Result<Unit> = port.sendThreadTextTyped(
        roomId, rootEventId, body, replyToEventId, formattedBody, sendType
    )

    suspend fun paginateBack(roomId: String, count: Int): Result<Boolean> =
        port.paginateBack(roomId, count)

    suspend fun paginateThread(roomId: String, rootEventId: String, count: Int): Result<Boolean> =
        port.paginateThread(roomId, rootEventId, count)

    suspend fun markRead(roomId: String, sendPublicReceipt: Boolean = true): Result<Unit> =
        port.markRead(roomId, sendPublicReceipt)

    suspend fun markReadAt(roomId: String, eventId: String, sendPublicReceipt: Boolean = true): Result<Unit> =
        port.markReadAt(roomId, eventId, sendPublicReceipt)

    suspend fun markThreadReadAt(
        roomId: String,
        threadRootEventId: String,
        eventId: String,
        sendPublicReceipt: Boolean = true,
    ): Result<Unit> = port.markThreadReadAt(roomId, threadRootEventId, eventId, sendPublicReceipt)

    suspend fun markFullyReadAt(roomId: String, eventId: String, sendPublicReceipt: Boolean = true): Result<Unit> =
        port.markFullyReadAt(roomId, eventId, sendPublicReceipt)

    private val readReceiptLock = Mutex()

    fun markRoomSeenInBackground(roomId: String, sendPublicReceipt: Boolean, eventId: String? = null) {
        val port = portOrNull ?: return
        backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) {
            runCatching {
                readReceiptLock.withLock {
                    if (eventId == null) port.markRoomSeenLatest(roomId, sendPublicReceipt).getOrThrow()
                    else port.markReadAt(roomId, eventId, sendPublicReceipt).getOrThrow()
                }
            }.onFailure {
                if (it is CancellationException) throw it
                Logger.w("Failed to mark room read: ${it.message}")
            }
        }
    }

    private val locallyReadEvents = mutableMapOf<String, Pair<String, Long>>()

    fun recordLocallyRead(roomId: String, eventId: String, timestampMs: Long) {
        locallyReadEvents[roomId] = eventId to timestampMs
    }

    fun locallyReadEvent(roomId: String): Pair<String, Long>? = locallyReadEvents[roomId]

    suspend fun react(
        roomId: String,
        eventId: String,
        key: String,
        shortcode: String? = null,
        threadRootEventId: String? = null,
    ): Result<Unit> = port.react(roomId, eventId, key, shortcode, threadRootEventId)

    suspend fun reply(roomId: String, inReplyToEventId: String, body: String, formattedBody: String? = null): Result<Unit> =
        port.reply(roomId, inReplyToEventId, body, formattedBody)

    suspend fun edit(roomId: String, targetEventId: String, newBody: String, formattedBody: String? = null, isEmote: Boolean = false): Result<Unit> =
        port.edit(roomId, targetEventId, newBody, formattedBody, isEmote)

    suspend fun redact(roomId: String, eventId: String, reason: String? = null): Result<Unit> =
        port.redact(roomId, eventId, reason)

    suspend fun observeTyping(roomId: String, onUpdate: (List<String>) -> Unit): ULong =
        port.observeTyping(roomId, onUpdate)

    fun stopTypingObserver(token: ULong) = port.stopTypingObserver(token)

    suspend fun listMyDevices(): Result<List<DeviceSummary>> =
        runCatching { port.listMyDevices() }

    suspend fun listDevicesOf(userId: String): Result<List<DeviceSummary>> =
        runCatching { port.listDevicesOf(userId) }

    suspend fun renameOwnDevice(name: String): Result<Unit> =
        port.renameOwnDevice(name)

    suspend fun logout(): Result<Unit> = runCatching {
        supervisedSyncStarted = false
        ThreadReplyIndex.clear()
        val ok = port.logout()
        check(ok) { getString(Res.string.logout_failed) }
    }

    suspend fun sendAttachmentFromPath(
        roomId: String,
        path: String,
        mime: String,
        filename: String? = null,
        caption: String? = null,
        formattedCaption: String? = null,
        replyToEventId: String? = null,
        threadRootEventId: String? = null,
        voiceDurationMs: Long? = null,
        voiceWaveform: List<Float>? = null,
        isVoice: Boolean? = null,
        txnId: String? = null,
        onProgress: ((sent: Long, total: Long?) -> Unit)? = null,
    ): Result<Unit> = runCatching {
        val ok = port.sendAttachmentFromPath(roomId, path, mime, filename, caption, formattedCaption, replyToEventId, threadRootEventId, voiceDurationMs, voiceWaveform, isVoice, txnId, onProgress)
        check(ok) { getString(Res.string.failed_to_send_attachment) }
    }

    suspend fun sendStickerFromPath(
        roomId: String,
        path: String,
        mime: String,
        body: String,
        filename: String? = null,
        onProgress: ((Long, Long?) -> Unit)? = null,
    ): Result<Unit> = runCatching {
        val ok = port.sendStickerFromPath(roomId, path, mime, body, filename, onProgress)
        check(ok) { getString(Res.string.failed_to_send_sticker) }
    }

    suspend fun downloadStickerToCache(
        info: StickerInfo,
        filenameHint: String? = null,
    ): Result<String> = port.downloadStickerToCache(info, filenameHint)

    suspend fun recoverWithKey(recoveryKey: String): Result<Unit> =
        port.recoverWithKey(recoveryKey)

    suspend fun retryByTxn(roomId: String, txnId: String): Result<Unit> = runCatching {
        val ok = port.retryByTxn(roomId, txnId)
        check(ok) { getString(Res.string.retry_failed) }
    }

    suspend fun cancelSend(roomId: String, txnId: String): Result<Unit> = runCatching {
        val ok = port.cancelByTxn(roomId, txnId)
        check(ok) { getString(Res.string.cancel_send_failed) }
    }

    suspend fun isSpace(roomId: String): Boolean =
        port.isSpace(roomId)

    suspend fun mySpaces(): List<SpaceInfo> =
        port.mySpaces()

    suspend fun createSpace(
        name: String,
        topic: String?,
        isPublic: Boolean,
        invitees: List<String>
    ): Result<String> {
        val result = port.createSpace(name, topic, isPublic, invitees)
        return if (result != null) Result.success(result) else Result.failure(Exception(getString(Res.string.failed_to_create_space)))
    }

    suspend fun spaceAddChild(
        spaceId: String,
        childRoomId: String,
        order: String? = null,
        suggested: Boolean? = null
    ): Result<Unit> = port.spaceAddChild(spaceId, childRoomId, order, suggested)

    suspend fun spaceRemoveChild(spaceId: String, childRoomId: String): Result<Unit> =
        port.spaceRemoveChild(spaceId, childRoomId)

    suspend fun spaceHierarchy(
        spaceId: String,
        from: String? = null,
        limit: Int = 50,
        maxDepth: Int? = null,
        suggestedOnly: Boolean = false
    ): Result<SpaceHierarchyPage> {
        val result = port.spaceHierarchy(spaceId, from, limit, maxDepth, suggestedOnly)
        return if (result != null) Result.success(result) else Result.failure(Exception(getString(Res.string.failed_to_load_space_contents)))
    }

    suspend fun spaceInviteUser(spaceId: String, userId: String): Result<Unit> =
        port.spaceInviteUser(spaceId, userId)

    suspend fun listSections(): List<SpaceSection> = port.listSections()

    suspend fun createSection(name: String, spaceId: String): Result<SpaceSection> {
        val result = port.createSection(name, spaceId)
        return result?.let { Result.success(it) }
            ?: Result.failure(Exception(getString(Res.string.failed_to_create_section)))
    }

    suspend fun renameSection(tag: String, name: String): Result<Unit> =
        port.renameSection(tag, name)

    suspend fun deleteSection(tag: String): Result<Unit> = port.deleteSection(tag)

    suspend fun moveSection(tag: String, index: Int): Result<Unit> =
        port.moveSection(tag, index)

    suspend fun setRoomSection(roomId: String, tag: String?): Result<Unit> =
        port.setRoomSection(roomId, tag)

    // The SDK keeps the space graph live, so this is a cheap in-memory lookup and needs no
    // caching of its own.
    suspend fun roomParentSpaces(roomId: String): List<SpaceParentInfo> =
        port.roomParentSpaces(roomId)

    suspend fun spaceUnreadCounts(): List<SpaceUnread> =
        port.spaceUnreadCounts()
}
