package org.mlm.mages.matrix
import co.touchlab.kermit.Logger

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.channels.trySendBlocking
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNamingStrategy
import mages.FfiException
import mages.FfiPushRuleKind
import mages.FfiRoomNotificationMode
import mages.TimelineDiffKind
import mages.Client as FfiClient
import mages.RoomSummary as FfiRoom
import mages.ActionAvailability as FfiActionAvailability
import mages.ActionPresentation as FfiActionPresentation
import mages.RoomActionState as FfiRoomActionState
import mages.MemberActionState as FfiMemberActionState
import mages.MessageActionState as FfiMessageActionState
import mages.MediaRetentionPolicyInfo as FfiMediaRetentionPolicyInfo
import org.mlm.mages.*
import org.mlm.mages.platform.AndroidBrowserAuthCoordinator
import org.mlm.mages.platform.MagesPaths
import java.util.concurrent.Executors
import kotlin.time.Clock
import kotlin.time.ExperimentalTime
import org.mlm.mages.platform.platformNeedsControlledAudioDevices

private inline fun <T> runWithFfiResult(block: () -> T): Result<T> =
    runCatching(block).recoverCatching { e ->
        val mapped = (e as? FfiException)?.let { ex ->
            when (ex) {
                is FfiException.Msg -> IllegalStateException(ex.v1)
                is FfiException.NotLive -> ex
                is FfiException.BeaconNotFound -> ex
                is FfiException.TlsUnavailable -> TlsUnavailableException(ex.v1)
                 is FfiException.LocationPermissionDenied -> IllegalStateException("Location permission denied")
                is FfiException.InviteBlocked -> InviteBlockedException()
                is FfiException.UserLimitExceeded -> UserLimitExceededException()
                is FfiException.NotFound -> MxcNotFoundException()
            }
        } ?: e as? Exception ?: IllegalStateException(e.toString())
        throw mapped
    }

/** Distinct from network errs, retry won't help. */
class TlsUnavailableException(message: String) : IllegalStateException(message)

private val matrixDispatcher = Dispatchers.IO.limitedParallelism(4)

/** Building a probe client blocks for as long as discovery takes, so it gets its own thread. */
private val probeDispatcher = Dispatchers.IO.limitedParallelism(1)

private val closeExecutor = Executors.newCachedThreadPool { r ->
    Thread(r, "mages-ffi-free").apply { isDaemon = true }
}

private const val PROBE_ACCOUNT_PREFIX = "probe_"

/** Structured payloads cross the uniffi boundary as JSON, snake_cased to match Rust. */
private val packJson = Json { ignoreUnknownKeys = true; namingStrategy = JsonNamingStrategy.SnakeCase }

class RustMatrixPort(private val isProbe: Boolean = false) : MatrixPort, VerificationService {
    /** A probe blocks for as long as discovery takes, so it never shares the app's pool. */
    private val callDispatcher = if (isProbe) probeDispatcher else matrixDispatcher

    // Per-port media lanes: a fetch still blocking in the FFI after this port
    // is released only occupies this port's own lane, never the next account's.
    private val mediaDispatcher = Dispatchers.IO.limitedParallelism(2)

    @Volatile
    private var client: FfiClient? = null
    private val clientLock = Any()
    private var currentHs: String? = null
    private var currentAccountId: String? = null
    private var currentProxyUrl: String? = null
    private var currentRestoreSession: Boolean = false

    override suspend fun init(
        hs: String,
        accountId: String?,
        proxyUrl: String?,
        enableShareHistoryOnInvite: Boolean,
        restoreSession: Boolean,
    ) = withContext(callDispatcher) {
        synchronized(clientLock) {
            if (currentHs == hs && currentAccountId == accountId && currentProxyUrl == proxyUrl &&
                currentRestoreSession == restoreSession && client != null
            ) return@synchronized

            client?.let { c ->
                runCatching { c.shutdown() }
                runCatching { c.close() }
            }

            client = FfiClient(hs, MagesPaths.storeDir(), accountId, proxyUrl, enableShareHistoryOnInvite, restoreSession)
            currentHs = hs
            currentAccountId = accountId
            currentProxyUrl = proxyUrl
            currentRestoreSession = restoreSession
        }
    }

    private inline fun <T> withClient(block: (FfiClient) -> T): T {
        val c = client ?: error("Matrix client not initialized. Wait for init call.")
        return block(c)
    }

    private inline fun <T> withClientOrNull(block: (FfiClient) -> T): T? = client?.let(block)

    override fun close() {
        val c = takeClient() ?: return
        runCatching { c.shutdown() }
        // The free runs on a background thread: drop code touches the store and
        // the crypto machine, and this may be called from the main thread.
        closeExecutor.execute { runCatching { c.close() } }
    }

    override suspend fun release() {
        withContext(callDispatcher) {
            val c = takeClient() ?: return@withContext
            runCatching { c.stopSync() }
            runCatching { c.shutdown() }
            runCatching { c.close() }
        }
    }

    /** Detaches the client so no later call can reach a freed one. */
    private fun takeClient(): FfiClient? = synchronized(clientLock) {
        client.also {
            client = null
            currentHs = null
            currentAccountId = null
            currentProxyUrl = null
        }
    }

    @OptIn(ExperimentalTime::class)
    override suspend fun probeHomeserver(hs: String, proxyUrl: String?): HomeserverLoginDetails {
        val port = RustMatrixPort(isProbe = true)
        try {
            port.init(hs, "${PROBE_ACCOUNT_PREFIX}${Clock.System.now().toEpochMilliseconds()}", proxyUrl)
            return port.homeserverLoginDetails()
        } finally {
            runCatching { port.release() }
        }
    }

    override suspend fun login(user: String, password: String, deviceDisplayName: String?) =
        withContext(matrixDispatcher) {
            withClient {
                it.login(user, password, deviceDisplayName)
            }
        }

    override suspend fun loginEmail(email: String, password: String, deviceDisplayName: String?) =
        withContext(matrixDispatcher) {
            withClient {
                it.loginEmail(email, password, deviceDisplayName)
            }
        }

    override suspend fun loginPhone(country: String, phone: String, password: String, deviceDisplayName: String?) =
        withContext(matrixDispatcher) {
            withClient {
                it.loginPhone(country, phone, password, deviceDisplayName)
            }
        }

    override fun isLoggedIn(): Boolean {
        val c = client
        return c != null && c.isLoggedIn()
    }

    override suspend fun isLoggedInSuspend(): Boolean = isLoggedIn()

    override suspend fun isSessionHardExpired(): Boolean = withContext(matrixDispatcher) {
        runWithFfiResult { withClient { it.sessionHardExpired() } }.getOrDefault(false)
    }

    override suspend fun listRooms(): List<RoomSummary> =
        withContext(matrixDispatcher) {
            withClient { it.rooms().map { r -> r.toModel() } }
        }

    override suspend fun recent(roomId: String, limit: Int): List<MessageEvent> =
        withContext(matrixDispatcher) {
            withClient { cl ->
                cl.recentEvents(roomId, limit.toUInt()).map { it.toModel() }
            }
        }

    override suspend fun eventsByIds(roomId: String, eventIds: List<String>): List<MessageEvent> =
        withContext(matrixDispatcher) {
            withClient { cl ->
                cl.eventsByIds(roomId, eventIds).map { it.toModel() }
            }
        }

    override suspend fun eventDetails(roomId: String, eventId: String): MessageEvent? =
        withContext(matrixDispatcher) {
            withClient { cl ->
                cl.eventDetails(roomId, eventId)?.toModel()
            }
        }

    private fun timelineFlow(
        observe: (mages.TimelineObserver) -> ULong,
        unobserve: (ULong) -> Unit,
    ): Flow<TimelineDiff<MessageEvent>> = callbackFlow {
        val obs = object : mages.TimelineObserver {
            override fun onDiff(diff: TimelineDiffKind) {
                val mapped: TimelineDiff<MessageEvent>? = when (diff) {
                    is TimelineDiffKind.Reset -> TimelineDiff.Reset(diff.values.map { it.toModel() })
                    is TimelineDiffKind.Clear -> TimelineDiff.Clear()
                    is TimelineDiffKind.Append -> {
                        val items = diff.values.map { it.toModel() }
                        if (items.isNotEmpty()) TimelineDiff.Append(items) else null
                    }
                    is TimelineDiffKind.PushBack -> TimelineDiff.Append(listOf(diff.value.toModel()))
                    is TimelineDiffKind.PushFront -> TimelineDiff.Prepend(diff.value.toModel())
                    is TimelineDiffKind.UpdateByItemId -> TimelineDiff.UpdateByItemId(diff.itemId, diff.value.toModel())
                    is TimelineDiffKind.RemoveByItemId -> TimelineDiff.RemoveByItemId(diff.itemId)
                    is TimelineDiffKind.Insert -> TimelineDiff.Insert(diff.index.toInt(), diff.itemId, diff.value.toModel())
                }
                mapped?.let { trySendBlocking(it) }
            }

            override fun onError(message: String) {
                Logger.w("Timeline error: $message")
                trySendBlocking(TimelineDiff.Reset(emptyList()))
            }
        }

        val token = withContext(matrixDispatcher) { observe(obs) }
        if (token == 0uL) {
            close()
            return@callbackFlow
        }
        awaitClose { unobserve(token) }
    }

    override fun timelineDiffs(roomId: String): Flow<TimelineDiff<MessageEvent>> =
        timelineFlow(
            observe = { obs -> withClientOrNull { it.observeTimeline(roomId, obs) } ?: 0uL },
            unobserve = { token -> withClientOrNull { it.unobserveTimeline(token) } },
        )

    override fun threadTimelineDiffs(
        roomId: String,
        rootEventId: String,
    ): Flow<TimelineDiff<MessageEvent>> =
        timelineFlow(
            observe = { obs ->
                withClientOrNull { it.observeThreadTimeline(roomId, rootEventId, obs) } ?: 0uL
            },
            unobserve = { token -> withClientOrNull { it.unobserveThreadTimeline(token) } },
        )

    override suspend fun observeConnection(observer: MatrixPort.ConnectionObserver): ULong =
        withContext(matrixDispatcher) {
            val cb = object : mages.ConnectionObserver {
                override fun onConnectionChange(state: mages.ConnectionState) {
                    val mapped = when (state) {
                        is mages.ConnectionState.Disconnected -> MatrixPort.ConnectionState.Disconnected
                        is mages.ConnectionState.Connecting -> MatrixPort.ConnectionState.Connecting
                        is mages.ConnectionState.Connected -> MatrixPort.ConnectionState.Connected
                        is mages.ConnectionState.Syncing -> MatrixPort.ConnectionState.Syncing
                        is mages.ConnectionState.Reconnecting -> MatrixPort.ConnectionState.Reconnecting
                    }
                    observer.onConnectionChange(mapped)
                }
            }
            withClient { it.monitorConnection(cb) }
        }

    override fun stopConnectionObserver(token: ULong) {
        withClientOrNull { it.unobserveConnection(token) }
    }

    override suspend fun startVerificationInbox(observer: MatrixPort.VerificationInboxObserver): ULong =
        withContext(matrixDispatcher) {
            val cb = object : mages.VerificationInboxObserver {
                override fun onRequest(flowId: String, fromUser: String, fromDevice: String) {
                    observer.onRequest(flowId, fromUser, fromDevice)
                }

                override fun onError(message: String) {
                    observer.onError(message)
                }
            }
            withClient { it.startVerificationInbox(cb) }
        }

    override fun stopVerificationInbox(token: ULong) {
        withClientOrNull { it.unobserveVerificationInbox(token) }
    }

    override suspend fun send(roomId: String, body: String, formattedBody: String?): Result<Unit> =
        withContext(matrixDispatcher) {
            runWithFfiResult { withClient { it.sendMessage(roomId, body, formattedBody) } }
        }

    override suspend fun sendTyped(
        roomId: String,
        body: String,
        formattedBody: String?,
        sendType: MessageSendType,
    ): Result<Unit> = withContext(matrixDispatcher) {
        runWithFfiResult {
            withClient { it.sendMessageTyped(roomId, body, formattedBody, sendType.toFfi()) }
        }
    }

    override suspend fun supportsDelayedEvents(): Result<Boolean> = withContext(matrixDispatcher) {
        runWithFfiResult { withClient { it.supportsDelayedEvents() } }
    }

    override suspend fun listDelayedEvents(): Result<List<DelayedEventInfo>> = withContext(matrixDispatcher) {
        runWithFfiResult { withClient { it.listDelayedEvents() } }.map { list -> list.map { it.toModel() } }
    }

    override suspend fun sendDelayed(
        roomId: String,
        body: String,
        formattedBody: String?,
        delayMs: Long,
    ): Result<String> = withContext(matrixDispatcher) {
        runWithFfiResult { withClient { it.sendMessageDelayed(roomId, body, formattedBody, delayMs.toULong()) } }
    }

    override suspend fun sendDelayedAttachment(
        roomId: String,
        attachment: AttachmentInfo,
        body: String?,
        formattedBody: String?,
        delayMs: Long,
    ): Result<String> = withContext(matrixDispatcher) {
        runWithFfiResult {
            withClient {
                it.sendDelayedAttachment(roomId, attachment.toFfi(), body, formattedBody, delayMs.toULong())
            }
        }
    }

    override suspend fun sendDelayedPoll(
        roomId: String,
        question: String,
        answers: List<String>,
        maxSelections: Int,
        delayMs: Long,
    ): Result<String> = withContext(matrixDispatcher) {
        runWithFfiResult {
            withClient { it.sendDelayedPoll(roomId, question, answers, maxSelections.toULong(), delayMs.toULong()) }
        }
    }

    override suspend fun uploadAttachmentForDelayed(
        path: String,
        mime: String,
        filename: String,
    ): Result<String> = withContext(matrixDispatcher) {
        runWithFfiResult { withClient { it.uploadAttachmentForDelayed(path, mime, filename) } }
    }

    override suspend fun sendDelayedRaw(
        roomId: String,
        eventType: String,
        contentJson: String,
        delayMs: Long,
    ): Result<String> = withContext(matrixDispatcher) {
        runWithFfiResult {
            withClient { it.sendDelayedRawJson(roomId, eventType, contentJson, delayMs.toULong()) }
        }
    }

    override suspend fun updateDelayedEvent(delayId: String, action: String): Result<Unit> =
        withContext(matrixDispatcher) {
            runWithFfiResult { withClient { it.updateDelayedEvent(delayId, action) } }
        }

    override suspend fun sendQueueSetEnabled(enabled: Boolean): Result<Unit> =
        withContext(matrixDispatcher) {
            runWithFfiResult { withClient { it.sendQueueSetEnabled(enabled) } }
        }

    override suspend fun sendExistingAttachment(
        roomId: String,
        attachment: AttachmentInfo,
        body: String?,
        formattedBody: String?,
        onProgress: ((Long, Long?) -> Unit)?
    ): Result<Unit> = withContext(matrixDispatcher) {
        val cb = if (onProgress != null) object : mages.ProgressObserver {
            override fun onProgress(sent: ULong, total: ULong?) {
                onProgress(sent.toLong(), total?.toLong())
            }
        } else null

        runWithFfiResult { withClient { it.sendExistingAttachment(roomId, attachment.toFfi(), body, formattedBody, cb) } }
    }

    override fun observeSends(): Flow<SendUpdate> = callbackFlow {
        val obs = object : mages.SendObserver {
            override fun onUpdate(update: mages.SendUpdate) {
                trySend(
                    SendUpdate(
                        roomId = update.roomId,
                        txnId = update.txnId,
                        attempts = update.attempts.toInt(),
                        state = when (update.state) {
                            mages.SendState.ENQUEUED -> SendState.Enqueued
                            mages.SendState.SENDING -> SendState.Sending
                            mages.SendState.SENT -> SendState.Sent
                            mages.SendState.RETRYING -> SendState.Retrying
                            mages.SendState.FAILED -> SendState.Failed
                        },
                        eventId = update.eventId,
                        error = update.error
                    )
                )
            }
        }
        val token = withContext(matrixDispatcher) {
            withClientOrNull { it.observeSends(obs) }
        } ?: run {
            close()
            return@callbackFlow
        }
        awaitClose {
            withClientOrNull { it.unobserveSends(token) }
        }
    }

    override val supportsLiveObservers: Boolean get() = true

    override suspend fun observeTotalUnread(observer: MatrixPort.TotalUnreadObserver): ULong =
        withContext(matrixDispatcher) {
            val cb = object : mages.U64Observer {
                override fun onUpdate(value: ULong) = observer.onUpdate(value)
            }
            withClientOrNull { it.observeTotalUnread(cb) } ?: 0uL
        }

    override fun unobserveTotalUnread(token: ULong) {
        withClientOrNull { it.unobserveTotalUnread(token) }
    }

    override suspend fun observeAccountData(observer: MatrixPort.AccountDataObserver): ULong =
        withContext(matrixDispatcher) {
            val cb = object : mages.AccountDataObserver {
                override fun onChange(field: String, value: String) = observer.onChange(field, value)
            }
            withClientOrNull { it.observeAccountData(cb) } ?: 0uL
        }

    override fun unobserveAccountData(token: ULong) {
        withClientOrNull { it.unobserveAccountData(token) }
    }

    override suspend fun observeRoomStateEvents(
        roomId: String,
        eventType: String,
        observer: MatrixPort.RoomStateObserver,
    ): ULong = withContext(matrixDispatcher) {
        val cb = object : mages.RoomStateObserver {
            override fun onStateEvents(roomId: String, eventsJson: String) =
                observer.onStateEvents(roomId, eventsJson)
        }
        withClientOrNull { it.observeRoomStateEvents(roomId, eventType, cb) } ?: 0uL
    }

    override fun unobserveRoomStateEvents(token: ULong) {
        withClientOrNull { it.unobserveRoomStateEvents(token) }
    }

    override suspend fun observeRoomRetention(
        roomId: String,
        observer: MatrixPort.RetentionObserver,
    ): ULong = withContext(matrixDispatcher) {
        val cb = object : mages.RetentionObserver {
            override fun onUpdate(maxLifetimeMs: Long?) =
                observer.onUpdate(maxLifetimeMs)
        }
        withClientOrNull { it.observeRoomRetention(roomId, cb) } ?: 0uL
    }

    override fun unobserveRoomRetention(token: ULong) {
        withClientOrNull { it.unobserveRoomRetention(token) }
    }

    override suspend fun thumbnailToCache(
        info: AttachmentInfo, width: Int, height: Int, crop: Boolean, animated: Boolean, maxBytes: Long
    ): Result<String> {
        val c = synchronized(clientLock) { client }
            ?: return Result.failure(
                IllegalStateException("Matrix client not initialized. Wait for init call.")
            )
        return withContext(mediaDispatcher) {
            runWithFfiResult {
                c.thumbnailToCache(info.toFfi(), width.toUInt(), height.toUInt(), crop, animated, maxBytes.toULong())
            }
        }
    }

    override suspend fun setTyping(roomId: String, typing: Boolean): Result<Unit> =
        withContext(matrixDispatcher) {
            runWithFfiResult { withClient { it.setTyping(roomId, typing) } }
        }

    override fun whoami(): String? {
        return withClient { it.whoami() }
    }

    override suspend fun currentDeviceId(): String? = withContext(matrixDispatcher) {
        runWithFfiResult { withClient { it.deviceId() } }.getOrNull()
    }

    override suspend fun accountManagementUrl(): String? {
        return withContext(matrixDispatcher) {
            withClient { it.accountManagementUrl() }
        }
    }

    override fun setupRecovery(observer: MatrixPort.RecoveryObserver): Boolean {
        val cb = object : mages.RecoveryObserver {
            override fun onProgress(step: String) {
                observer.onProgress(step)
            }
            override fun onDone(recoveryKey: String) {
                observer.onDone(recoveryKey)
            }
            override fun onError(message: String) {
                observer.onError(message)
            }
        }
        return withClient { it.setupRecovery(cb) }
    }

    override suspend fun resetRecoveryKey(): Result<String> = runCatching {
        withClient { it.resetRecoveryKey() }
    }

    override fun observeRecoveryState(observer: MatrixPort.RecoveryStateObserver): ULong {
        val cb = object : mages.RecoveryStateObserver {
            override fun onUpdate(state: mages.RecoveryState) {
                val mapped = when (state) {
                    mages.RecoveryState.DISABLED -> MatrixPort.RecoveryState.Disabled
                    mages.RecoveryState.ENABLED -> MatrixPort.RecoveryState.Enabled
                    mages.RecoveryState.INCOMPLETE -> MatrixPort.RecoveryState.Incomplete
                    else -> MatrixPort.RecoveryState.Unknown
                }
                observer.onUpdate(mapped)
            }
        }
        return withClient { it.observeRecoveryState(cb) }
    }

    override fun unobserveRecoveryState(subId: ULong) {
        withClientOrNull { it.unobserveRecoveryState(subId) }
    }

    override fun observeBackupState(observer: MatrixPort.BackupStateObserver): ULong {
        val cb = object : mages.BackupStateObserver {
            override fun onUpdate(state: mages.BackupState) {
                val mapped = when (state) {
                    mages.BackupState.UNKNOWN -> MatrixPort.BackupState.Unknown
                    mages.BackupState.CREATING -> MatrixPort.BackupState.Creating
                    mages.BackupState.ENABLING -> MatrixPort.BackupState.Enabling
                    mages.BackupState.RESUMING -> MatrixPort.BackupState.Resuming
                    mages.BackupState.ENABLED -> MatrixPort.BackupState.Enabled
                    mages.BackupState.DOWNLOADING -> MatrixPort.BackupState.Downloading
                    mages.BackupState.DISABLING -> MatrixPort.BackupState.Disabling
                }
                observer.onUpdate(mapped)
            }
        }
        return withClient { it.observeBackupState(cb) }
    }

    override fun unobserveBackupState(subId: ULong) {
        withClientOrNull { it.unobserveBackupState(subId) }
    }

    override suspend fun startQrLogin(
        deviceName: String?,
        observer: MatrixPort.QrLoginObserver,
    ) = withContext(matrixDispatcher) {
        val callback = object : mages.QrLoginObserver {
            override fun onQrReady(matrix: mages.QrMatrix) {
                observer.onQrReady(QrMatrix(matrix.size.toInt(), matrix.modules))
            }

            override fun onScanned() = observer.onScanned()

            override fun onWaitingForToken(userCode: String) =
                observer.onWaitingForToken(userCode)

            override fun onSyncingSecrets() = observer.onSyncingSecrets()

            override fun onDone() = observer.onDone()

            override fun onError(message: String) = observer.onError(message)
        }
        runWithFfiResult { withClient { it.startQrLogin(deviceName, callback) } }.getOrThrow()
    }

    override suspend fun submitQrLoginCheckCode(code: Int) = withContext(matrixDispatcher) {
        runWithFfiResult { withClient { it.submitQrLoginCheckCode(code.toUByte()) } }.getOrThrow()
    }

    override fun cancelQrLogin(): Boolean =
        withClientOrNull { it.cancelQrLogin() } ?: false

    override suspend fun startQrGrant(
        qrBytes: ByteArray,
        observer: MatrixPort.QrGrantObserver,
    ) = withContext(matrixDispatcher) {
        val callback = object : mages.QrGrantObserver {
            override fun onCheckCode(code: UByte) = observer.onCheckCode(code.toInt())

            override fun onWaitingForAuth(verificationUri: String) =
                observer.onWaitingForAuth(verificationUri)

            override fun onSyncingSecrets() = observer.onSyncingSecrets()

            override fun onDone() = observer.onDone()

            override fun onError(message: String) = observer.onError(message)
        }
        runWithFfiResult { withClient { it.startQrGrant(qrBytes, callback) } }.getOrThrow()
    }

    override suspend fun confirmQrGrant() = withContext(matrixDispatcher) {
        runWithFfiResult { withClient { it.confirmQrGrant() } }.getOrThrow()
    }

    override fun cancelQrGrant(): Boolean =
        withClientOrNull { it.cancelQrGrant() } ?: false

    override suspend fun backupExistsOnServer(fetch: Boolean): Boolean =
        withContext(matrixDispatcher) {
            runWithFfiResult { withClient { it.backupExistsOnServer(fetch) } }.isSuccess
        }

    override suspend fun setKeyBackupEnabled(enabled: Boolean): Boolean =
        withContext(matrixDispatcher) {
            runWithFfiResult { withClient { it.setKeyBackupEnabled(enabled) } }.isSuccess
        }

    override suspend fun paginateBack(roomId: String, count: Int): Result<Boolean> =
        withContext(matrixDispatcher) {
            runWithFfiResult { withClient { it.paginateBackwards(roomId, count.toUShort()) } }
        }

    override suspend fun paginateForward(roomId: String, count: Int): Result<Boolean> =
        withContext(matrixDispatcher) {
            runWithFfiResult { withClient { it.paginateForwards(roomId, count.toUShort()) } }
        }

    override suspend fun markRead(roomId: String, sendPublicReceipt: Boolean): Result<Unit> =
        withContext(matrixDispatcher) {
            runWithFfiResult { withClient { it.markRead(roomId, sendPublicReceipt) } }
        }

    override suspend fun markReadAt(roomId: String, eventId: String, sendPublicReceipt: Boolean): Result<Unit> =
        withContext(matrixDispatcher) {
            runWithFfiResult { withClient { it.markReadAt(roomId, eventId, sendPublicReceipt) } }
        }

    override suspend fun markThreadReadAt(
        roomId: String,
        threadRootEventId: String,
        eventId: String,
        sendPublicReceipt: Boolean,
    ): Result<Unit> = withContext(matrixDispatcher) {
        runWithFfiResult {
            withClient {
                it.markThreadReadAt(roomId, threadRootEventId, eventId, sendPublicReceipt)
            }
        }
    }

    override suspend fun setMarkUnread(roomId: String, unread: Boolean): Result<Unit> =
        withContext(matrixDispatcher) {
            runWithFfiResult { withClient { it.setMarkUnread(roomId, unread) } }
        }

    override suspend fun react(
        roomId: String,
        eventId: String,
        key: String,
        shortcode: String?,
        threadRootEventId: String?,
    ): Result<Unit> =
        withContext(matrixDispatcher) {
            runWithFfiResult {
                withClient { it.react(roomId, eventId, key, shortcode, threadRootEventId) }
            }
        }

    override suspend fun reply(roomId: String, inReplyToEventId: String, body: String, formattedBody: String?): Result<Unit> =
        withContext(matrixDispatcher) {
            runWithFfiResult { withClient { it.reply(roomId, inReplyToEventId, body, formattedBody) } }
        }

    override suspend fun replyTyped(
        roomId: String,
        inReplyToEventId: String,
        body: String,
        formattedBody: String?,
        sendType: MessageSendType,
    ): Result<Unit> = withContext(matrixDispatcher) {
        runWithFfiResult {
            withClient { it.replyTyped(roomId, inReplyToEventId, body, formattedBody, sendType.toFfi()) }
        }
    }

    override suspend fun edit(roomId: String, targetEventId: String, newBody: String, formattedBody: String?, isEmote: Boolean): Result<Unit> =
        withContext(matrixDispatcher) {
            runWithFfiResult { withClient { it.edit(roomId, targetEventId, newBody, formattedBody, isEmote) } }
        }

    override suspend fun editCaption(
        roomId: String,
        targetEventId: String,
        caption: String?,
        formattedCaption: String?
    ): Result<Unit> = withContext(matrixDispatcher) {
        runWithFfiResult {
            withClient { it.editCaption(roomId, targetEventId, caption, formattedCaption) }
        }
    }

    override suspend fun editPoll(
        roomId: String,
        pollEventId: String,
        question: String,
        answers: List<String>,
        maxSelections: Int
    ): Result<Unit> = withContext(matrixDispatcher) {
        val def = mages.PollDefinition(
            question = question,
            answers = answers,
            kind = mages.PollKind.DISCLOSED,
            maxSelections = maxSelections.coerceIn(1, answers.size).toUInt()
        )
        runWithFfiResult { withClient { it.editPoll(roomId, pollEventId, def) } }
    }

    override suspend fun redact(roomId: String, eventId: String, reason: String?): Result<Unit> =
        withContext(matrixDispatcher) {
            runWithFfiResult { withClient { it.redact(roomId, eventId, reason) } }
        }

    override suspend fun reportContent(roomId: String, eventId: String, score: Int?, reason: String?): Result<Unit> =
        withContext(matrixDispatcher) {
            runWithFfiResult { withClient { it.reportContent(roomId, eventId, score, reason) } }
        }

    override suspend fun getUserPowerLevel(roomId: String, userId: String): Long =
        withContext(matrixDispatcher) {
            runWithFfiResult { withClient { it.getUserPowerLevel(roomId, userId) } }.getOrDefault(-1L)
        }

    override suspend fun getPinnedEvents(roomId: String): List<String>? =
        withContext(matrixDispatcher) {
            runWithFfiResult { withClient { it.getPinnedEvents(roomId) } }.getOrNull()
        }

    override suspend fun setPinnedEvents(roomId: String, eventIds: List<String>): Result<Unit> =
        withContext(matrixDispatcher) {
            runWithFfiResult { withClient { it.setPinnedEvents(roomId, eventIds) } }
        }

    override suspend fun observeTyping(roomId: String, onUpdate: (List<String>) -> Unit): ULong =
        withContext(matrixDispatcher) {
            val obs = object : mages.TypingObserver {
                override fun onUpdate(names: List<String>) {
                    onUpdate(names)
                }
            }
            withClient { it.observeTyping(roomId, obs) }
        }

    override fun stopTypingObserver(token: ULong) {
        withClientOrNull { it.unobserveTyping(token) }
    }

    override suspend fun observeReceipts(roomId: String, observer: ReceiptsObserver): ULong =
        withContext(matrixDispatcher) {
            val cb = object : mages.ReceiptsObserver {
                override fun onChanged() {
                    observer.onChanged()
                }
            }
            withClient { it.observeReceipts(roomId, cb) }
        }

    override fun stopReceiptsObserver(token: ULong) {
        withClientOrNull { it.unobserveReceipts(token) }
    }

    override suspend fun dmPeerUserId(roomId: String): String? =
        withContext(matrixDispatcher) {
            runWithFfiResult { withClient { it.dmPeerUserId(roomId) } }.getOrNull()
        }

    override suspend fun isEventReadBy(roomId: String, eventId: String, userId: String): Boolean =
        withContext(matrixDispatcher) {
            runWithFfiResult { withClient { it.isEventReadBy(roomId, eventId, userId) } }.isSuccess
        }

    override suspend fun startCallInbox(observer: MatrixPort.CallObserver): ULong =
        withContext(matrixDispatcher) {
            val cb = object : mages.CallObserver {
                override fun onInvite(invite: mages.CallInvite) {
                    observer.onInvite(
                        CallInvite(
                            roomId = invite.roomId,
                            sender = invite.sender,
                            callId = invite.callId,
                            isVideo = invite.isVideo,
                            tsMs = invite.tsMs.toLong()
                        )
                    )
                }
            }
            withClient { it.startCallInbox(cb) }
        }

    override fun stopCallInbox(token: ULong) {
        withClientOrNull { it.stopCallInbox(token) }
    }

    override suspend fun observeRoomCallState(roomId: String, observer: MatrixPort.RoomCallStateObserver): ULong =
        withContext(matrixDispatcher) {
            val cb = object : mages.RoomCallStateObserver {
                override fun onUpdate(state: mages.RoomCallState) {
                    observer.onUpdate(
                        RoomCallState(
                            hasActiveCall = state.hasActiveCall,
                            activeParticipants = state.activeParticipants,
                            callIsAudio = state.callIsAudio
                        )
                    )
                }
            }
            withClient { it.observeRoomCallState(roomId, cb) }
        }

    override fun unobserveRoomCallState(token: ULong) {
        withClientOrNull { it.unobserveRoomCallState(token) }
    }

    override suspend fun roomInfoSnapshot(roomId: String): RoomInfoSnapshot? =
        withContext(matrixDispatcher) {
            runWithFfiResult { withClient { it.roomInfoSnapshot(roomId) } }.getOrNull()?.toModel()
        }

    override suspend fun observeRoomInfo(roomId: String, observer: MatrixPort.RoomInfoObserver): ULong =
        withContext(matrixDispatcher) {
            val cb = object : mages.RoomInfoObserver {
                override fun onUpdate(snapshot: mages.RoomInfoSnapshot) {
                    observer.onUpdate(snapshot.toModel())
                }
            }
            withClient { it.observeRoomInfo(roomId, cb) }
        }

    override fun unobserveRoomInfo(token: ULong) {
        withClientOrNull { it.unobserveRoomInfo(token) }
    }

    override suspend fun roomMembership(roomId: String): RoomListMembership? =
        withContext(matrixDispatcher) {
            runWithFfiResult { withClient { it.roomMembership(roomId) } }
                .getOrNull()
                ?.toKotlin()
        }

    override suspend fun observeRoomMembership(roomId: String, observer: MatrixPort.RoomMembershipObserver): ULong =
        withContext(matrixDispatcher) {
            val cb = object : mages.RoomMembershipObserver {
                override fun onChange(membership: mages.RoomListMembership?) {
                    observer.onChange(membership?.toKotlin())
                }
            }
            withClient { it.observeRoomMembership(roomId, cb) }
        }

    override fun unobserveRoomMembership(token: ULong) {
        withClientOrNull { it.unobserveRoomMembership(token) }
    }

    private fun mages.ImagePackSummary.toModel() = ImagePackSummary(
        packId = packId,
        sourceRoom = sourceRoom,
        sourceRoomName = sourceRoomName,
        stateKey = stateKey,
        displayName = displayName,
        avatarUrl = avatarUrl,
        usage = usage,
        attribution = attribution,
        isGlobal = isGlobal,
        images = images.map { entry ->
            ImagePackImageEntry(
                shortcode = entry.shortcode,
                mxcUrl = entry.mxcUrl,
                body = entry.body,
                infoJson = entry.infoJson,
                thumbnailMxcUri = entry.thumbnailMxcUri,
                isAnimated = entry.isAnimated,
                mime = entry.mime
            )
        }
    )

    private fun mages.ForwardResult.toModel() = ForwardResult(
        sent = sent,
        failed = failed
    )

    private fun mages.RoomInfoSnapshot.toModel() = RoomInfoSnapshot(
        roomId = roomId,
        profile = profile.toModel(),
        powerLevels = powerLevels.toModel(),
        actionState = actionState.toModel(),
        callState = RoomCallState(
            hasActiveCall = callState.hasActiveCall,
            activeParticipants = callState.activeParticipants,
            callIsAudio = callState.callIsAudio
        ),
        membership = membership.toKotlin(),
        joinRule = joinRule?.toKotlin(),
        historyVisibility = historyVisibility?.toKotlin(),
        canMentionRoom = canMentionRoom,
    )

    private fun mages.RoomProfile.toModel() = RoomProfile(
        roomId = roomId,
        name = name,
        topic = topic,
        topicHtml = topicHtml,
        memberCount = memberCount.toLong(),
        isEncrypted = isEncrypted,
        isDm = isDm,
        isPublic = isPublic,
        avatarUrl = avatarUrl,
        canonicalAlias = canonicalAlias,
        altAliases = altAliases,
        roomVersion = roomVersion,
    )

    private fun mages.RoomPowerLevels.toModel() = RoomPowerLevels(
        users = users,
        usersDefault = usersDefault,
        events = events,
        eventsDefault = eventsDefault,
        stateDefault = stateDefault,
        ban = ban,
        kick = kick,
        redact = redact,
        invite = invite,
        roomName = roomName,
        roomAvatar = roomAvatar,
        roomTopic = roomTopic,
        roomCanonicalAlias = roomCanonicalAlias,
        roomHistoryVisibility = roomHistoryVisibility,
        roomJoinRules = roomJoinRules,
        roomPowerLevels = roomPowerLevels,
        notificationsRoom = notificationsRoom,
        spaceChild = spaceChild,
        beacon = beacon,
        beaconInfo = beaconInfo,
    )

    override suspend fun observeCallDecline(roomId: String, notificationEventId: String, observer: MatrixPort.CallDeclineObserver): ULong =
        withContext(matrixDispatcher) {
            val cb = object : mages.CallDeclineObserver {
                override fun onDecline(declinerUserId: String) {
                    observer.onDecline(declinerUserId)
                }
            }
            withClient { it.observeCallDecline(roomId, notificationEventId, cb) }
        }

    override fun unobserveCallDecline(token: ULong) {
        withClientOrNull { it.unobserveCallDecline(token) }
    }

    override suspend fun startSupervisedSync(observer: MatrixPort.SyncObserver) =
        withContext(matrixDispatcher) {
            val cb = object : mages.SyncObserver {
                override fun onState(status: mages.SyncStatus) {
                    val phase = when (status.phase) {
                        mages.SyncPhase.IDLE -> MatrixPort.SyncPhase.Idle
                        mages.SyncPhase.RUNNING -> MatrixPort.SyncPhase.Running
                        mages.SyncPhase.BACKING_OFF -> MatrixPort.SyncPhase.BackingOff
                        mages.SyncPhase.ERROR -> MatrixPort.SyncPhase.Error
                    }
                    observer.onState(MatrixPort.SyncStatus(phase, status.message))
                }
            }
            withClient { it.startSupervisedSync(cb) }
        }

    override suspend fun listMyDevices(): List<DeviceSummary> =
        withContext(matrixDispatcher) {
            runCatching {
                withClient {
                    it.devices().map { d ->
                        DeviceSummary(
                            deviceId = d.deviceId,
                            displayName = d.displayName,
                            ed25519 = d.ed25519,
                            isOwn = d.isOwn,
                            verified = d.verified,
                            signingKeyChanged = d.signingKeyChanged
                        )
                    }
                }
            }.getOrElse { emptyList() }
        }

    override suspend fun listDevicesOf(userId: String): List<DeviceSummary> =
        withContext(matrixDispatcher) {
            runCatching {
                withClient {
                    it.devicesForUser(userId).map { d ->
                        DeviceSummary(
                            deviceId = d.deviceId,
                            displayName = d.displayName,
                            ed25519 = d.ed25519,
                            isOwn = d.isOwn,
                            verified = d.verified,
                            signingKeyChanged = d.signingKeyChanged
                        )
                    }
                }
            }.getOrElse { emptyList() }
        }

    override suspend fun renameOwnDevice(name: String): Result<Unit> =
        withContext(matrixDispatcher) {
            runWithFfiResult { withClient { it.renameOwnDevice(name) } }
        }

    private val json = Json { ignoreUnknownKeys = true; classDiscriminator = "phase" }

    override fun startDeviceVerification(deviceId: String): Flow<VerifEvent> = callbackFlow {
        val listener = object : mages.VerifEventListener {
            override fun onEvent(eventJson: String) {
                runCatching {
                    json.decodeFromString<VerifEvent>(eventJson)
                }.getOrNull()?.let { trySend(it) }
            }
        }
        val flowId = withContext(matrixDispatcher) {
            client?.startDeviceVerification(deviceId, listener).orEmpty()
        }
        if (flowId.isBlank()) {
            trySend(VerifEvent.Error("Failed to start device verification"))
            channel.close()
            return@callbackFlow
        }
        awaitClose { }
    }

    override fun startUserVerification(userId: String): Flow<VerifEvent> = callbackFlow {
        val listener = object : mages.VerifEventListener {
            override fun onEvent(eventJson: String) {
                runCatching {
                    json.decodeFromString<VerifEvent>(eventJson)
                }.getOrNull()?.let { trySend(it) }
            }
        }
        val flowId = withContext(matrixDispatcher) {
            client?.startUserVerification(userId, listener).orEmpty()
        }
        if (flowId.isBlank()) {
            trySend(VerifEvent.Error("Failed to start user verification"))
            channel.close()
            return@callbackFlow
        }
        awaitClose { }
    }

    override fun acceptAndObserveVerification(flowId: String, otherUserId: String): Flow<VerifEvent> = callbackFlow {
        val listener = object : mages.VerifEventListener {
            override fun onEvent(eventJson: String) {
                runCatching {
                    json.decodeFromString<VerifEvent>(eventJson)
                }.getOrNull()?.let { trySend(it) }
            }
        }
        val ok = withContext(matrixDispatcher) {
            client?.acceptAndObserveVerification(flowId, otherUserId, listener) ?: false
        }
        if (!ok) {
            trySend(VerifEvent.Error("Failed to accept verification"))
            channel.close()
            return@callbackFlow
        }
        awaitClose { }
    }

    override suspend fun waitForSync(): Result<Unit> = withContext(matrixDispatcher) {
        runCatching { withClient { it.waitForSync() } }
    }

    override suspend fun isUserVerified(userId: String): Boolean =
        withContext(matrixDispatcher) {
            client?.isUserVerified(userId) ?: false
        }

    override suspend fun hasEncryptedRooms(): Boolean =
        withContext(matrixDispatcher) {
            runCatching { withClient { it.hasEncryptedRooms() } }.getOrDefault(false)
        }

    override suspend fun fetchRetentionConfiguration(): Boolean =
        withContext(matrixDispatcher) {
            runCatching { withClient { it.fetchRetentionConfiguration() } }.getOrDefault(false)
        }

    override suspend fun allUsersVerified(roomId: String): Boolean =
        withContext(matrixDispatcher) {
            client?.allUsersVerified(roomId) ?: false
        }

    override suspend fun confirmSas(flowId: String, otherUserId: String?): Boolean =
        withContext(matrixDispatcher) {
            client?.confirmSas(flowId, otherUserId?.ifEmpty { null }) ?: false
        }

    override suspend fun cancelVerification(flowId: String, otherUserId: String?): Boolean =
        withContext(matrixDispatcher) {
            client?.cancelVerification(flowId, otherUserId?.ifEmpty { null }) ?: false
        }

    override suspend fun logout(): Boolean =
        withContext(matrixDispatcher) {
            runWithFfiResult { withClient { it.logout() } }.isSuccess
        }

    override suspend fun retryByTxn(roomId: String, txnId: String): Boolean =
        withContext(matrixDispatcher) {
            runWithFfiResult { withClient { it.retryByTxn(roomId, txnId) } }.getOrDefault(false)
        }

    override suspend fun cancelByTxn(roomId: String, txnId: String): Boolean =
        withContext(matrixDispatcher) {
            runWithFfiResult { withClient { it.cancelByTxn(roomId, txnId) } }.isSuccess
        }

    override fun isForegrounded(): Boolean = org.mlm.mages.platform.isUiInForeground()

    override fun enterForeground() {
        withClientOrNull { it.enterForeground() }
    }

    override fun enterBackground() {
        withClientOrNull { it.enterBackground() }
    }

    override fun resumeActiveUi() {
        withClientOrNull { it.resumeActiveUi() }
    }

    override suspend fun sendAttachmentFromPath(
        roomId: String,
        path: String,
        mime: String,
        filename: String?,
        caption: String?,
        formattedCaption: String?,
        replyToEventId: String?,
        threadRootEventId: String?,
        voiceDurationMs: Long?,
        voiceWaveform: List<Float>?,
        isVoice: Boolean?,
        txnId: String?,
        onProgress: ((Long, Long?) -> Unit)?
    ): Boolean {
        val request = mages.SendAttachmentRequest(
            roomId = roomId,
            path = path,
            mime = mime,
            filename = filename,
            caption = caption,
            formattedCaption = formattedCaption,
            replyToEventId = replyToEventId,
            threadRootEventId = threadRootEventId,
            voiceDurationMs = voiceDurationMs?.toULong(),
            voiceWaveform = voiceWaveform,
            isVoice = isVoice,
            txnId = txnId
        )
        val cb = if (onProgress != null) object : mages.ProgressObserver {
            override fun onProgress(sent: ULong, total: ULong?) {
                onProgress(sent.toLong(), total?.toLong())
            }
        } else null
        return withContext(Dispatchers.IO) {
            runWithFfiResult { withClient { it.sendAttachmentFromPath(request, cb) } }.getOrDefault(false)
        }
    }

    override suspend fun downloadAttachmentToCache(
        info: AttachmentInfo,
        filenameHint: String?,
        onProgress: ((Long, Long?) -> Unit)?
    ): Result<String> =
        withContext(mediaDispatcher) {
            val cb = if (onProgress != null) object : mages.ProgressObserver {
                override fun onProgress(sent: ULong, total: ULong?) {
                    onProgress(sent.toLong(), total?.toLong())
                }
            } else null
            runWithFfiResult {
                withClient { it.downloadAttachmentToCacheFile(info.toFfi(), filenameHint, cb).path }
            }
        }

    override suspend fun sendStickerFromPath(
        roomId: String,
        path: String,
        mime: String,
        body: String,
        filename: String?,
        onProgress: ((Long, Long?) -> Unit)?
    ): Boolean = withContext(matrixDispatcher) {
        val cb = if (onProgress != null) object : mages.ProgressObserver {
            override fun onProgress(sent: ULong, total: ULong?) {
                onProgress(sent.toLong(), total?.toLong())
            }
        } else null
        runWithFfiResult { withClient { it.sendStickerFromPath(roomId, path, mime, body, filename, cb) } }.isSuccess
    }

    override suspend fun downloadStickerToCache(
        info: StickerInfo,
        filenameHint: String?
    ): Result<String> =
        withContext(mediaDispatcher) {
            runWithFfiResult { withClient { it.downloadStickerToCache(info.toFfi(), filenameHint).path } }
        }

    override suspend fun recoverWithKey(recoveryKey: String): Result<Unit> =
        withContext(matrixDispatcher) {
            runWithFfiResult { withClient { it.recoverWithKey(recoveryKey) } }
        }

    override suspend fun registerUnifiedPush(
        appId: String,
        pushKey: String,
        gatewayUrl: String,
        deviceName: String,
        lang: String,
        profileTag: String?,
    ): Boolean = withContext(matrixDispatcher) {
        runCatching {
            withClient { it.registerUnifiedpush(appId, pushKey, gatewayUrl, deviceName, lang, profileTag) }
        }.isSuccess
    }

    override suspend fun unregisterUnifiedPush(appId: String, pushKey: String): Boolean =
        withContext(matrixDispatcher) {
            runWithFfiResult { withClient { it.unregisterUnifiedpush(appId, pushKey) } }.isSuccess
        }

    override suspend fun roomUnreadStats(roomId: String): UnreadStats? =
        withContext(matrixDispatcher) {
            runCatching {
                withClient {
                    it.roomUnreadStats(roomId)?.let { s ->
                        UnreadStats(
                            s.messages.toLong(),
                            s.notifications.toLong(),
                            s.mentions.toLong(),
                            s.serverNotifications.toLong(),
                            s.serverMentions.toLong()
                        )
                    }
                }
            }.getOrNull()
        }

    override suspend fun roomNotificationMode(roomId: String): RoomNotificationMode? =
        withContext(matrixDispatcher) {
            runWithFfiResult { withClient { it.roomNotificationMode(roomId)?.toKotlin() } }.getOrNull()
        }

    override suspend fun userDefinedRoomNotificationMode(roomId: String): RoomNotificationMode? =
        withContext(matrixDispatcher) {
            runWithFfiResult {
                withClient { it.userDefinedRoomNotificationMode(roomId)?.toKotlin() }
            }.getOrNull()
        }

    override suspend fun setRoomNotificationMode(
        roomId: String,
        mode: RoomNotificationMode
    ): Result<Unit> = withContext(matrixDispatcher) {
        runWithFfiResult { withClient { it.setRoomNotificationMode(roomId, mode.toFfi()) } }
    }

    override suspend fun isPushRuleEnabled(kind: PushRuleKind, ruleId: String): Result<Boolean> =
        withContext(matrixDispatcher) {
            runWithFfiResult { withClient { it.isPushRuleEnabled(kind.toFfi(), ruleId) } }
        }

    override suspend fun setPushRuleEnabled(
        kind: PushRuleKind,
        ruleId: String,
        enabled: Boolean
    ): Result<Unit> = withContext(matrixDispatcher) {
        runWithFfiResult { withClient { it.setPushRuleEnabled(kind.toFfi(), ruleId, enabled) } }
    }

    override suspend fun pushRules(): Result<List<PushRuleInfo>> =
        withContext(matrixDispatcher) {
            runWithFfiResult { withClient { it.pushRules() } }.map { rules ->
                rules.map { rule ->
                    PushRuleInfo(
                        kind = rule.kind.toPushRuleKind(),
                        ruleId = rule.ruleId,
                        enabled = rule.enabled,
                        isDefault = rule.isDefault,
                        actions = rule.actions,
                    )
                }
            }
        }

    override suspend fun getNotificationKeywords(): List<String> =
        withContext(matrixDispatcher) {
            runWithFfiResult { withClient { it.getNotificationKeywords() } }.getOrDefault(emptyList())
        }

    override suspend fun addNotificationKeyword(keyword: String): Result<Unit> =
        withContext(matrixDispatcher) {
            runWithFfiResult { withClient { it.addNotificationKeyword(keyword) } }
        }

    override suspend fun removeNotificationKeyword(keyword: String): Result<Unit> =
        withContext(matrixDispatcher) {
            runWithFfiResult { withClient { it.removeNotificationKeyword(keyword) } }
        }

    override suspend fun eventAtTimestamp(roomId: String, tsMs: Long, backward: Boolean): String? =
        withContext(matrixDispatcher) {
            runWithFfiResult { withClient { it.eventAtTimestamp(roomId, tsMs, backward) } }.getOrNull()
        }

    override suspend fun isReactionNotificationsEnabled(): Result<Boolean> =
        withContext(matrixDispatcher) {
            runWithFfiResult { withClient { it.isReactionNotificationsEnabled() } }
        }

    override suspend fun setReactionNotificationsEnabled(enabled: Boolean): Result<Unit> =
        withContext(matrixDispatcher) {
            runWithFfiResult { withClient { it.setReactionNotificationsEnabled(enabled) } }
        }

    override suspend fun setEventNotificationsEnabled(
        ruleId: String,
        eventType: String,
        enabled: Boolean
    ): Result<Unit> = withContext(matrixDispatcher) {
        runWithFfiResult { withClient { it.setEventNotificationsEnabled(ruleId, eventType, enabled) } }
    }

    override suspend fun getDefaultRoomNotificationMode(
        isEncrypted: Boolean,
        isOneToOne: Boolean
    ): Result<RoomNotificationMode> = withContext(matrixDispatcher) {
        runWithFfiResult {
            withClient { it.getDefaultRoomNotificationMode(isEncrypted, isOneToOne).toKotlin() }
        }
    }

    override suspend fun setDefaultRoomNotificationMode(
        isEncrypted: Boolean,
        isOneToOne: Boolean,
        mode: RoomNotificationMode
    ): Result<Unit> = withContext(matrixDispatcher) {
        runWithFfiResult {
            withClient { it.setDefaultRoomNotificationMode(isEncrypted, isOneToOne, mode.toFfi()) }
        }
    }

    override suspend fun ownThreadLastRead(roomId: String, threadId: String): Pair<String?, Long?> =
        withContext(matrixDispatcher) {
            runCatching {
                withClient { it.ownThreadLastRead(roomId, threadId).let { r -> r.eventId to r.tsMs?.toLong() } }
            }.getOrElse { null to null }
        }

    override suspend fun fullyReadEventId(roomId: String): String? =
        withContext(matrixDispatcher) { runCatching { withClient { it.fullyReadEventId(roomId) } }.getOrNull() }

    override suspend fun ownLastRead(roomId: String): Pair<String?, Long?> =
        withContext(matrixDispatcher) {
            runCatching {
                withClient { it.ownLastRead(roomId).let { r -> r.eventId to r.tsMs?.toLong() } }
            }.getOrElse { null to null }
        }

    override suspend fun observeOwnReceipt(roomId: String, observer: ReceiptsObserver): ULong =
        withContext(matrixDispatcher) {
            val cb = object : mages.ReceiptsObserver {
                override fun onChanged() {
                    observer.onChanged()
                }
            }
            withClient { it.observeOwnReceipt(roomId, cb) }
        }

    override suspend fun markFullyReadAt(roomId: String, eventId: String, sendPublicReceipt: Boolean): Result<Unit> =
        withContext(matrixDispatcher) {
            runWithFfiResult { withClient { it.markFullyReadAt(roomId, eventId, sendPublicReceipt) } }
        }

    override suspend fun markRoomSeenLatest(roomId: String, sendPublicReceipt: Boolean): Result<Boolean> =
        withContext(matrixDispatcher) {
            runWithFfiResult { withClient { it.markRoomSeenLatest(roomId, sendPublicReceipt) } }
        }

    override suspend fun observeRoomList(observer: MatrixPort.RoomListObserver): ULong =
        withContext(matrixDispatcher) {
            val currentVisible = linkedMapOf<String, RoomListEntry>()

            val cb = object : mages.RoomListObserver {
                override fun onReset(items: List<mages.RoomListEntry>) {
                    currentVisible.clear()
                    items.asSequence()
                        .map { it.toKotlinRoomListEntry() }
                        .filter { it.isVisibleInMainRoomList() }
                        .forEach { currentVisible[it.roomId] = it }

                    observer.onReset(currentVisible.values.toList())
                }

                override fun onUpdate(item: mages.RoomListEntry) {
                    val mapped = item.toKotlinRoomListEntry()

                    if (mapped.isVisibleInMainRoomList()) {
                        currentVisible[mapped.roomId] = mapped
                        observer.onUpdate(mapped)
                    } else {
                        val removed = currentVisible.remove(mapped.roomId)
                        if (removed != null) {
                            observer.onReset(currentVisible.values.toList())
                        }
                    }
                }
            }
            withClient { it.observeRoomList(cb) }
        }

    override fun unobserveRoomList(token: ULong) {
        withClientOrNull { it.unobserveRoomList(token) }
    }

    override suspend fun fetchNotification(roomId: String, eventId: String): RenderedNotification? =
        withContext(matrixDispatcher) {
            runCatching {
                withClient {
                    it.fetchNotification(roomId, eventId)?.let { n ->
                        RenderedNotification(
                            roomId = n.roomId,
                            eventId = n.eventId,
                            roomName = n.roomName,
                            sender = n.sender,
                            content = n.content.toModel(),
                            isNoisy = n.isNoisy,
                            hasMention = n.hasMention,
                            senderUserId = n.senderUserId,
                            tsMs = n.tsMs.toLong(),
                            isDm = n.isDm,
                            callIsAudio = n.callIsAudio,
                            threadId = n.threadId,
                            kind = n.kind.toKotlin(),
                            expiresAtMs = n.expiresAtMs?.toLong()
                        )
                    }
                }
            }.getOrNull()
        }

    override suspend fun fetchNotificationsSince(
        sinceMs: Long,
        maxRooms: Int,
        maxEvents: Int
    ): List<RenderedNotification> = withContext(matrixDispatcher) {
        runCatching {
            withClient {
                it.fetchNotificationsSince(
                    sinceMs.toULong(),
                    maxRooms.toUInt(),
                    maxEvents.toUInt()
                )
            }
        }.getOrElse { emptyList() }
            .map { n ->
                RenderedNotification(
                    roomId = n.roomId,
                    eventId = n.eventId,
                    roomName = n.roomName,
                    sender = n.sender,
                    content = n.content.toModel(),
                    isNoisy = n.isNoisy,
                    hasMention = n.hasMention,
                    senderUserId = n.senderUserId,
                    tsMs = n.tsMs.toLong(),
                    isDm = n.isDm,
                    callIsAudio = n.callIsAudio,
                    threadId = n.threadId,
                    kind = n.kind.toKotlin(),
                    expiresAtMs = n.expiresAtMs?.toLong()
                )
            }
    }

    override suspend fun roomListSetUnreadOnly(token: ULong, unreadOnly: Boolean): Boolean =
        withContext(matrixDispatcher) {
            withClient {
                it.roomListSetUnreadOnly(token, unreadOnly)
            }
        }

    override suspend fun roomListUpdateVisibleRange(token: ULong, range: List<Int>, threshold: Int): Result<Unit> =
        withContext(matrixDispatcher) {
            runWithFfiResult {
                withClient {
                    it.roomListUpdateVisibleRange(token, range.map { it.toULong() }, threshold.toUInt())
                }
            }
        }

    override suspend fun subscribeToVisibleRooms(roomIds: List<String>): Result<Unit> =
        withContext(matrixDispatcher) {
            runWithFfiResult { withClient { it.subscribeRooms(roomIds) } }
        }

    override suspend fun loginSsoLoopback(
        openUrl: (String) -> Boolean,
        deviceName: String?
    ): Result<Unit> = withContext(matrixDispatcher) {
        val pending = AndroidBrowserAuthCoordinator.beginLogin()
        try {
            val ssoUrl = runWithFfiResult {
                withClient { it.startSsoLogin(AndroidBrowserAuthCoordinator.ssoRedirectUri, null) }
            }.getOrElse { return@withContext Result.failure(it) }

            if (!openUrl(ssoUrl)) {
                return@withContext Result.failure(IllegalStateException("Failed to open SSO URL"))
            }

            val callback = withTimeoutOrNull(180_000) { pending.await() }
                ?: return@withContext Result.failure(IllegalStateException("SSO callback timed out"))

            runWithFfiResult { withClient { it.finishSsoLogin(callback, deviceName) } }
        } finally {
            AndroidBrowserAuthCoordinator.clear(pending)
        }
    }

    override suspend fun loginOauthLoopback(
        openUrl: (String) -> Boolean,
        deviceName: String?
    ): Result<Unit> = withContext(matrixDispatcher) {
        val pending = AndroidBrowserAuthCoordinator.beginLogin()
        try {
            val authUrl = runWithFfiResult {
                withClient { it.startOauthLogin(AndroidBrowserAuthCoordinator.oauthRedirectUri) }
            }.getOrElse { return@withContext Result.failure(it) }

            if (!openUrl(authUrl)) {
                return@withContext Result.failure(IllegalStateException("Failed to open OAuth URL"))
            }

            val callback = withTimeoutOrNull(180_000) { pending.await() }
                ?: return@withContext Result.failure(IllegalStateException("OAuth callback timed out"))

            runWithFfiResult { withClient { it.finishOauthLogin(callback, deviceName) } }
        } finally {
            AndroidBrowserAuthCoordinator.clear(pending)
        }
    }

    override suspend fun homeserverLoginDetails(): HomeserverLoginDetails = withContext(callDispatcher) {
        val details = withClient { it.homeserverLoginDetails() }
        HomeserverLoginDetails(
            homeserverUrl = details.homeserverUrl,
            supportsOauth = details.supportsOauth,
            supportsSso = details.supportsSso,
            supportsPassword = details.supportsPassword,
            supportsQrLogin = details.supportsQrLogin,
        )
    }

    override suspend fun searchUsers(term: String, limit: Int): List<DirectoryUser> =
        withContext(matrixDispatcher) {
            runCatching {
                withClient {
                    it.searchUsers(term, limit.toULong()).map { u ->
                        DirectoryUser(u.userId, u.displayName, u.avatarUrl)
                    }
                }
            }.getOrElse { emptyList() }
        }

    override suspend fun getUserProfile(userId: String): DirectoryUser? =
        withContext(matrixDispatcher) {
            runCatching {
                withClient {
                    val profile = it.getUserProfile(userId)
                    DirectoryUser(profile.userId, profile.displayName, profile.avatarUrl)
                }
            }.getOrNull()
        }

    override suspend fun mutualRooms(userId: String): MutualRooms? =
        withContext(matrixDispatcher) {
            runCatching {
                withClient {
                    val resp = it.mutualRooms(userId)
                    MutualRooms(resp.count.toLong(), resp.roomIds)
                }
            }.getOrNull()
        }

    override suspend fun publicRooms(
        server: String?,
        search: String?,
        limit: Int,
        since: String?,
        roomTypeFilter: PublicRoomTypeFilter?
    ): PublicRoomsPage = withContext(matrixDispatcher) {
        val resp = withClient {
            it.publicRooms(server, search, limit.toUInt(), since, roomTypeFilter?.wireValue)
        }
        PublicRoomsPage(
            rooms = resp.rooms.map { r ->
                PublicRoom(
                    roomId = r.roomId,
                    name = r.name,
                    topic = r.topic,
                    alias = r.alias,
                    avatarUrl = r.avatarUrl,
                    memberCount = r.memberCount.toLong(),
                    isSpace = r.isSpace,
                    worldReadable = r.worldReadable,
                    guestCanJoin = r.guestCanJoin
                )
            },
            nextBatch = resp.nextBatch,
            prevBatch = resp.prevBatch
        )
    }

    override suspend fun joinByIdOrAlias(idOrAlias: String, via: List<String>): Result<Unit> =
        withContext(matrixDispatcher) {
            runWithFfiResult { withClient { it.joinByIdOrAlias(idOrAlias, via) } }
        }

    override suspend fun roomPreview(idOrAlias: String, via: List<String>): Result<RoomPreview> =
        withContext(matrixDispatcher) {
            runWithFfiResult { withClient { it.roomPreview(idOrAlias, via).toModel() } }
        }

    override suspend fun knock(idOrAlias: String, via: List<String>): Result<Unit> =
        withContext(matrixDispatcher) {
            runWithFfiResult { withClient { it.knock(idOrAlias, via) } }
        }

    override suspend fun forwardEvent(
        sourceRoomId: String,
        eventId: String,
        targetRoomIds: List<String>
    ): Result<ForwardResult> =
        withContext(matrixDispatcher) {
            runWithFfiResult { withClient { it.forwardEvent(sourceRoomId, eventId, targetRoomIds) }.toModel() }
        }

    override suspend fun ensureDm(userId: String): String? =
        withContext(matrixDispatcher) {
            runWithFfiResult { withClient { it.ensureDm(userId) } }.getOrNull()
        }

    override suspend fun ensureDmIfAllowed(roomId: String, userId: String): String? =
        withContext(matrixDispatcher) {
            runWithFfiResult { withClient { it.ensureDmIfAllowed(roomId, userId) } }.getOrNull()
        }

    override suspend fun roomActionState(roomId: String): RoomActionState? =
        withContext(matrixDispatcher) {
            runWithFfiResult { withClient { it.roomActionState(roomId) } }.getOrNull()?.toModel()
        }

    override suspend fun memberActionState(roomId: String, userId: String): MemberActionState? =
        withContext(matrixDispatcher) {
            runWithFfiResult { withClient { it.memberActionState(roomId, userId) } }.getOrNull()?.toModel()
        }

    override suspend fun messageActionState(roomId: String, eventId: String, senderUserId: String): MessageActionState? =
        withContext(matrixDispatcher) {
            runWithFfiResult { withClient { it.messageActionState(roomId, eventId, senderUserId) } }.getOrNull()?.toModel()
        }

    private fun FfiRoomActionState.toModel() = RoomActionState(
        roomId = roomId,
        voiceCall = voiceCall.toModel(),
        videoCall = videoCall.toModel(),
        sendMessage = sendMessage.toModel(),
        sendReaction = sendReaction.toModel(),
        editName = editName.toModel(),
        editTopic = editTopic.toModel(),
        editAvatar = editAvatar.toModel(),
        invite = invite.toModel(),
        manageSettings = manageSettings.toModel(),
        spaceChild = spaceChild.toModel(),
        redactOthers = redactOthers.toModel(),
        pin = pin.toModel(),
    )

    private fun FfiMemberActionState.toModel() = MemberActionState(
        roomId = roomId,
        userId = userId,
        directMessage = directMessage.toModel(),
        kick = kick.toModel(),
        ban = ban.toModel(),
        unban = unban.toModel(),
    )

    private fun FfiMessageActionState.toModel() = MessageActionState(
        roomId = roomId,
        eventId = eventId,
        edit = edit.toModel(),
        delete = delete.toModel(),
        pin = pin.toModel(),
        unpin = unpin.toModel(),
        react = react.toModel(),
    )

    private fun FfiActionAvailability.toModel() = ActionAvailability(
        presentation = when (presentation) {
            FfiActionPresentation.HIDDEN -> ActionPresentation.Hidden
            FfiActionPresentation.DISABLED -> ActionPresentation.Disabled
            FfiActionPresentation.ENABLED -> ActionPresentation.Enabled
        },
        reason = reason,
    )

    override suspend fun resolveRoomId(idOrAlias: String): String? =
        withContext(matrixDispatcher) {
            runWithFfiResult { withClient { it.resolveRoomId(idOrAlias) } }.getOrNull()
        }

    override suspend fun listInvited(): List<RoomProfile> = withContext(matrixDispatcher) {
        runCatching {
            withClient {
                it.listInvited().map { p ->
                    RoomProfile(
                        p.roomId,
                        p.name,
                        p.topic,
                        p.topicHtml,
                        p.memberCount.toLong(),
                        p.isEncrypted,
                        p.isDm,
                        p.isPublic,
                        p.avatarUrl,
                        p.canonicalAlias,
                        p.altAliases,
                        p.roomVersion
                    )
                }
            }
        }.getOrElse { emptyList() }
    }

    override suspend fun roomInviter(roomId: String): String? = withContext(matrixDispatcher) {
        runWithFfiResult { withClient { it.roomInviter(roomId) } }.getOrNull()
    }

    override suspend fun acceptInvite(roomId: String): Result<Unit> = withContext(matrixDispatcher) {
        runWithFfiResult { withClient { it.acceptInvite(roomId) } }
    }

    override suspend fun leaveRoom(roomId: String): Result<Unit> = withContext(matrixDispatcher) {
        runWithFfiResult { withClient { it.leaveRoom(roomId) } }
    }

    override suspend fun declineCall(roomId: String, notificationEventId: String): Result<Unit> = withContext(matrixDispatcher) {
        runWithFfiResult { withClient { it.declineCall(roomId, notificationEventId) } }
    }

    override suspend fun createRoom(
        name: String?, topic: String?, invitees: List<String>, isPublic: Boolean, roomAlias: String?
    ): String? = withContext(matrixDispatcher) {
        runWithFfiResult { withClient { it.createRoom(name, topic, invitees, isPublic, roomAlias) } }
            .onFailure { Logger.e("createRoom failed", it) }
            .getOrThrow()
    }

    override suspend fun setRoomName(roomId: String, name: String): Result<Unit> =
        withContext(matrixDispatcher) {
            runWithFfiResult { withClient { it.setRoomName(roomId, name) } }.map { }
        }

    override suspend fun setRoomTopic(
        roomId: String,
        topic: String,
        formattedTopic: String?
    ): Result<Unit> =
        withContext(matrixDispatcher) {
            runWithFfiResult { withClient { it.setRoomTopic(roomId, topic, formattedTopic) } }
                .map { }
        }

    override suspend fun setRoomDisplayName(roomId: String, name: String): Result<Unit> =
        withContext(matrixDispatcher) {
            runWithFfiResult { withClient { it.setRoomDisplayName(roomId, name) } }.map { }
        }

    override suspend fun roomProfile(roomId: String): RoomProfile? = withContext(matrixDispatcher) {
        runWithFfiResult { withClient { it.roomProfile(roomId) } }.getOrNull()?.let {
            RoomProfile(
                it.roomId,
                it.name,
                it.topic,
                it.topicHtml,
                it.memberCount.toLong(),
                it.isEncrypted,
                it.isDm,
                it.isPublic,
                it.avatarUrl,
                it.canonicalAlias,
                it.altAliases,
                it.roomVersion,
            )
        }
    }

    override suspend fun listMembers(roomId: String): List<MemberSummary> =
        withContext(matrixDispatcher) {
            runWithFfiResult { withClient { it.listMembers(roomId) } }
                .getOrElse { emptyList() }.map { it.toModel() }
        }

    override suspend fun listBannedMembers(roomId: String): List<MemberSummary> =
        withContext(matrixDispatcher) {
            runWithFfiResult { withClient { it.listBannedMembers(roomId) } }
                .getOrElse { emptyList() }.map { it.toModel() }
        }

    override suspend fun listImagePacks(roomId: String): List<ImagePackSummary> =
        withContext(matrixDispatcher) {
            runWithFfiResult { withClient { it.listImagePacks(roomId) } }
                .getOrElse { emptyList() }.map { it.toModel() }
        }

    override suspend fun listAllImagePacks(refresh: Boolean): List<ImagePackSummary> =
        withContext(matrixDispatcher) {
            runWithFfiResult { withClient { it.listAllImagePacks(refresh) } }
                .getOrElse { emptyList() }.map { it.toModel() }
        }

    override suspend fun setImagePackEnabled(
        roomId: String,
        stateKey: String,
        enabled: Boolean
    ): Result<Unit> = withContext(matrixDispatcher) {
        runWithFfiResult {
            withClient { it.setImagePackEnabled(roomId, stateKey, enabled) }
        }
    }

    override suspend fun canEditImagePacks(roomId: String): Boolean =
        withContext(matrixDispatcher) {
            runWithFfiResult { withClient { it.canEditImagePacks(roomId) } }
                .getOrDefault(false)
        }

    override suspend fun saveImagePack(roomId: String, write: PackWrite): Result<String> =
        withContext(matrixDispatcher) {
            runWithFfiResult {
                withClient { it.saveImagePack(roomId, packJson.encodeToString(write)) }
            }
        }

    override suspend fun removeImagePack(roomId: String, stateKey: String): Result<Unit> =
        withContext(matrixDispatcher) {
            runWithFfiResult { withClient { it.removeImagePack(roomId, stateKey) } }
        }

    override suspend fun suggestImageShortcodes(
        bases: List<String>,
        taken: List<String>
    ): List<String> = withContext(matrixDispatcher) {
        runWithFfiResult { withClient { it.suggestImageShortcodes(bases, taken) } }
            .getOrElse { emptyList() }
    }

    override suspend fun uploadPackImage(path: String, mime: String): Result<UploadedPackImage> =
        withContext(mediaDispatcher) {
            runWithFfiResult { withClient { it.uploadPackImageFromPath(path, mime) } }
                .map { UploadedPackImage(mxcUrl = it.mxcUrl, infoJson = it.infoJson) }
        }

    override suspend fun recentEmoji(): List<RecentEmojiEntry> =
        withContext(matrixDispatcher) {
            runWithFfiResult { withClient { it.recentEmoji() } }
                .getOrElse { emptyList() }
                .map { RecentEmojiEntry(emoji = it.emoji, total = it.total) }
        }

    override suspend fun recordEmojiUse(emoji: String): Result<Unit> =
        withContext(matrixDispatcher) {
            runWithFfiResult { withClient { it.recordEmojiUse(emoji) } }
        }

    override suspend fun packImageToCache(
        mxcUrl: String,
        width: Int,
        height: Int
    ): Result<String> = withContext(mediaDispatcher) {
        runWithFfiResult {
            withClient { it.packImageToCache(mxcUrl, width.toUInt(), height.toUInt()) }
        }
    }

    override suspend fun sendStickerMxc(
        roomId: String,
        mxcUrl: String,
        body: String,
        infoJson: String?,
        threadRootEventId: String?
    ): Boolean = withContext(matrixDispatcher) {
        runWithFfiResult {
            withClient {
                it.sendStickerMxc(roomId, mxcUrl, body, infoJson, threadRootEventId)
            }
        }.isSuccess
    }

    override suspend fun listKnockRequests(roomId: String): List<KnockRequestSummary> =
        withContext(matrixDispatcher) {
            runWithFfiResult { withClient { it.listKnockRequests(roomId) } }
                .getOrElse { emptyList() }
                .map {
                    KnockRequestSummary(
                        eventId = it.eventId,
                        userId = it.userId,
                        displayName = it.displayName,
                        avatarUrl = it.avatarUrl,
                        reason = it.reason,
                        tsMs = it.tsMs?.toLong(),
                        isSeen = it.isSeen,
                    )
                }
        }

    override suspend fun reactions(roomId: String, eventId: String): List<ReactionSummary> =
        withContext(matrixDispatcher) {
            runCatching {
                withClient {
                    it.reactionsForEvent(roomId, eventId)
                        .map { r -> ReactionSummary(r.key, r.count.toInt(), r.mine, r.userIds) }
                }
            }.getOrElse { emptyList() }
        }

    override suspend fun reactionsBatch(
        roomId: String,
        eventIds: List<String>
    ): Map<String, List<ReactionSummary>> = withContext(matrixDispatcher) {
        runCatching {
            withClient {
                it.reactionsBatch(roomId, eventIds)
                    .mapValues { (_, chips) ->
                        chips.map { c -> ReactionSummary(c.key, c.count.toInt(), c.mine, c.userIds) }
                    }
            }
        }.getOrElse { emptyMap() }
    }

    override suspend fun threadSummary(
        roomId: String,
        rootEventId: String,
        perPage: Int,
        maxPages: Int
    ): ThreadSummary = withContext(matrixDispatcher) {
        val s = withClient {
            it.threadSummary(roomId, rootEventId, perPage.toUInt(), maxPages.toUInt())
        }
        ThreadSummary(s.rootEventId, s.roomId, s.count.toLong(), s.latestTsMs?.toLong())
    }

    override suspend fun threadUnreadCounts(roomId: String): Result<List<ThreadUnreadCount>> =
        withContext(matrixDispatcher) {
            runCatching {
                withClient { it.threadUnreadCounts(roomId) }.map { counts ->
                    ThreadUnreadCount(
                        threadId = counts.threadId,
                        unreadMessages = counts.unreadMessages,
                        unreadNotifications = counts.unreadNotifications,
                        unreadMentions = counts.unreadMentions,
                    )
                }
            }
        }

    override suspend fun paginateThread(
        roomId: String,
        rootEventId: String,
        count: Int
    ): Result<Boolean> = withContext(matrixDispatcher) {
        runWithFfiResult { withClient { it.paginateThread(roomId, rootEventId, count.toUShort()) } }
    }

    override suspend fun sendThreadText(
        roomId: String,
        rootEventId: String,
        body: String,
        replyToEventId: String?,
        formattedBody: String?
    ): Result<Unit> = withContext(matrixDispatcher) {
        runWithFfiResult { withClient { it.sendThreadText(roomId, rootEventId, body, replyToEventId, formattedBody) } }
    }

    override suspend fun sendThreadTextTyped(
        roomId: String,
        rootEventId: String,
        body: String,
        replyToEventId: String?,
        formattedBody: String?,
        sendType: MessageSendType,
    ): Result<Unit> = withContext(matrixDispatcher) {
        runWithFfiResult {
            withClient {
                it.sendThreadTextTyped(
                    roomId, rootEventId, body, replyToEventId, formattedBody, sendType.toFfi()
                )
            }
        }
    }

    override suspend fun isSpace(roomId: String): Boolean =
        withContext(matrixDispatcher) {
            runWithFfiResult { withClient { it.isSpace(roomId) } }.getOrDefault(false)
        }

    override suspend fun mySpaces(): List<SpaceInfo> =
        withContext(matrixDispatcher) {
            runCatching {
                withClient {
                    it.mySpaces().map { space ->
                        SpaceInfo(
                            roomId = space.roomId,
                            name = space.name,
                            topic = space.topic,
                            topicHtml = space.topicHtml,
                            memberCount = space.memberCount.toLong(),
                            isEncrypted = space.isEncrypted,
                            isPublic = space.isPublic,
                            avatarUrl = space.avatarUrl,
                            canonicalAlias = space.canonicalAlias
                        )
                    }
                }
            }.getOrDefault(emptyList())
        }

    override suspend fun roomParentSpaces(roomId: String): List<SpaceParentInfo> =
        withContext(matrixDispatcher) {
            runCatching {
                withClient { it.roomParentSpaces(roomId) }
                    .map { parent ->
                        SpaceParentInfo(
                            spaceId = parent.spaceId,
                            name = parent.name,
                            avatarUrl = parent.avatarUrl
                        )
                    }
            }.getOrDefault(emptyList())
        }

    override suspend fun spaceUnreadCounts(): List<SpaceUnread> =
        withContext(matrixDispatcher) {
            runCatching {
                withClient { it.spaceUnreadCounts() }
                    .map { unread ->
                        SpaceUnread(
                            spaceId = unread.spaceId,
                            unreadMessages = unread.unreadMessages,
                            unreadNotifications = unread.unreadNotifications
                        )
                    }
            }.getOrDefault(emptyList())
        }

    override suspend fun createSpace(
        name: String,
        topic: String?,
        isPublic: Boolean,
        invitees: List<String>
    ): String? = withContext(matrixDispatcher) {
        runWithFfiResult { withClient { it.createSpace(name, topic, isPublic, invitees) } }.getOrNull()
    }

    override suspend fun spaceAddChild(
        spaceId: String,
        childRoomId: String,
        order: String?,
        suggested: Boolean?
    ): Result<Unit> = withContext(matrixDispatcher) {
        runWithFfiResult { withClient { it.spaceAddChild(spaceId, childRoomId, order, suggested) } }
    }

    override suspend fun spaceRemoveChild(
        spaceId: String,
        childRoomId: String
    ): Result<Unit> = withContext(matrixDispatcher) {
        runWithFfiResult { withClient { it.spaceRemoveChild(spaceId, childRoomId) } }
    }

    override suspend fun spaceHierarchy(
        spaceId: String,
        from: String?,
        limit: Int,
        maxDepth: Int?,
        suggestedOnly: Boolean
    ): SpaceHierarchyPage? = withContext(matrixDispatcher) {
        runCatching {
            val page = withClient {
                it.spaceHierarchy(
                    spaceId = spaceId,
                    from = from,
                    limit = limit.toUInt(),
                    maxDepth = maxDepth?.toUInt(),
                    suggestedOnly = suggestedOnly
                )
            }
            SpaceHierarchyPage(
                children = page.children.map { child ->
                    SpaceChildInfo(
                        roomId = child.roomId,
                        name = child.name,
                        topic = child.topic,
                        alias = child.alias,
                        avatarUrl = child.avatarUrl,
                        isSpace = child.isSpace,
                        memberCount = child.memberCount.toLong(),
                        worldReadable = child.worldReadable,
                        guestCanJoin = child.guestCanJoin,
                        suggested = child.suggested,
                        via = child.via,
                        membership = child.membership?.toKotlin(),
                        sectionTag = child.sectionTag
                    )
                },
                nextBatch = page.nextBatch
            )
        }.getOrNull()
    }

    override suspend fun spaceInviteUser(spaceId: String, userId: String): Result<Unit> =
        withContext(matrixDispatcher) {
            runWithFfiResult { withClient { it.spaceInviteUser(spaceId, userId) } }
        }

    override suspend fun listSections(): List<SpaceSection> = withContext(matrixDispatcher) {
        runWithFfiResult { withClient { it.listSections() } }
            .getOrDefault(emptyList())
            .map { SpaceSection(tag = it.tag, name = it.name, spaceId = it.spaceId) }
    }

    override suspend fun createSection(name: String, spaceId: String): SpaceSection? =
        withContext(matrixDispatcher) {
            runWithFfiResult { withClient { it.createSection(name, spaceId) } }.getOrNull()?.let {
                SpaceSection(tag = it.tag, name = it.name, spaceId = it.spaceId)
            }
        }

    override suspend fun renameSection(tag: String, name: String): Result<Unit> =
        withContext(matrixDispatcher) {
            runWithFfiResult { withClient { it.renameSection(tag, name) } }
        }

    override suspend fun deleteSection(tag: String): Result<Unit> = withContext(matrixDispatcher) {
        runWithFfiResult { withClient { it.deleteSection(tag) } }
    }

    override suspend fun moveSection(tag: String, index: Int): Result<Unit> =
        withContext(matrixDispatcher) {
            runWithFfiResult { withClient { it.moveSection(tag, index.toUInt()) } }
        }

    override suspend fun setRoomSection(roomId: String, tag: String?): Result<Unit> =
        withContext(matrixDispatcher) {
            runWithFfiResult { withClient { it.setRoomSection(roomId, tag) } }
        }

    override suspend fun roomTags(roomId: String): Pair<Boolean, Boolean>? = withContext(matrixDispatcher) {
        runWithFfiResult { withClient { it.roomTags(roomId) } }.getOrNull()?.let {
            it.isFavourite to it.isLowPriority
        }
    }

    override suspend fun setRoomFavourite(roomId: String, favourite: Boolean): Result<Unit> =
        withContext(matrixDispatcher) {
            runWithFfiResult { withClient { it.setRoomFavourite(roomId, favourite) } }.map { }
        }

    override suspend fun setRoomLowPriority(roomId: String, lowPriority: Boolean): Result<Unit> =
        withContext(matrixDispatcher) {
            runWithFfiResult { withClient { it.setRoomLowPriority(roomId, lowPriority) } }.map { }
        }

    override suspend fun setPresence(presence: Presence, status: String?): Result<Unit> =
        withContext(matrixDispatcher) {
            runWithFfiResult { withClient { it.setPresence(presence.toFfi(), status) } }.map { }
        }

    override suspend fun ownProfile(): OwnProfile? =
        withContext(matrixDispatcher) {
            runWithFfiResult {
                withClient {
                    val profile = it.ownProfile()
                    OwnProfile(
                        userId = profile.userId,
                        displayName = profile.displayName,
                        avatarUrl = profile.avatarUrl,
                        canChangeDisplayName = profile.canChangeDisplayName,
                        canChangeAvatar = profile.canChangeAvatar,
                        statusEmoji = profile.statusEmoji,
                        statusText = profile.statusText,
                        callJoinedTsMs = profile.callJoinedTsMs
                    )
                }
            }.getOrNull()
        }

    override suspend fun setUserStatus(emoji: String, text: String): Result<Unit> =
        withContext(matrixDispatcher) {
            runWithFfiResult { withClient { it.setUserStatus(emoji, text) } }.map { }
        }

    override suspend fun changePassword(
        currentPassword: String,
        newPassword: String,
        logoutDevices: Boolean,
    ): Result<ChangePasswordOutcome> =
        withContext(matrixDispatcher) {
            runWithFfiResult {
                withClient {
                    val outcome = it.changePassword(currentPassword, newPassword, logoutDevices)
                    ChangePasswordOutcome(
                        kind = ChangePasswordKind.valueOf(outcome.kind.name),
                        message = outcome.message,
                    )
                }
            }
        }

    override suspend fun clearUserStatus(): Result<Unit> =
        withContext(matrixDispatcher) {
            runWithFfiResult { withClient { it.clearUserStatus() } }.map { }
        }

    override suspend fun setUserCall(joinedTsMs: Long?): Result<Unit> =
        withContext(matrixDispatcher) {
            runWithFfiResult { withClient { it.setUserCall(joinedTsMs) } }.map { }
        }

    override suspend fun clearUserCall(): Result<Unit> =
        withContext(matrixDispatcher) {
            runWithFfiResult { withClient { it.clearUserCall() } }.map { }
        }

    override suspend fun fetchRoomHeroes(roomIds: List<String>): Result<Map<String, List<RoomHero>>> =
        withContext(matrixDispatcher) {
            runWithFfiResult { withClient { it.fetchRoomHeroes(roomIds) } }.map { heroes ->
                heroes.mapValues { (_, list) -> list.map { it.toModel() } }
            }
        }

    override suspend fun setDisplayName(name: String?): Result<Unit> =
        withContext(matrixDispatcher) {
            runWithFfiResult { withClient { it.setDisplayName(name) } }.map { }
        }

    override suspend fun setAvatarFromPath(path: String, mime: String): Result<String> =
        withContext(mediaDispatcher) {
            runWithFfiResult { withClient { it.setAvatarFromPath(path, mime) } }
        }

    override suspend fun setProfileBannerFromPath(path: String, mime: String): Result<String> =
        withContext(mediaDispatcher) {
            runWithFfiResult { withClient { it.setProfileBannerFromPath(path, mime) } }
        }

    override suspend fun setAvatarFromMxc(mxc: String): Result<Unit> =
        withContext(matrixDispatcher) {
            runWithFfiResult { withClient { it.setAvatarFromMxc(mxc) } }.map { }
        }

    override suspend fun uploadBytes(bytes: ByteArray, mime: String): Result<String> =
        withContext(mediaDispatcher) {
            runWithFfiResult { withClient { it.uploadBytes(bytes, mime) } }
        }

    override suspend fun uploadImageFromPath(path: String, mime: String): Result<String> =
        withContext(mediaDispatcher) {
            val bytes = runCatching { java.io.File(path).readBytes() }.getOrElse { error ->
                return@withContext Result.failure(
                    IllegalStateException("cannot read $path: ${error.message}")
                )
            }
            runWithFfiResult { withClient { it.uploadBytes(bytes, mime) } }
        }

    override suspend fun removeAvatar(): Result<Unit> =
        withContext(matrixDispatcher) {
            runWithFfiResult { withClient { it.removeAvatar() } }.map { }
        }

    override suspend fun setRoomAvatarFromPath(
        roomId: String,
        path: String,
        mime: String
    ): Result<String> =
        withContext(mediaDispatcher) {
            runWithFfiResult { withClient { it.setRoomAvatarFromPath(roomId, path, mime) } }
        }

    override suspend fun setRoomAvatarFromMxc(roomId: String, mxc: String): Result<Unit> =
        withContext(matrixDispatcher) {
            runWithFfiResult { withClient { it.setRoomAvatarFromMxc(roomId, mxc) } }.map { }
        }

    override suspend fun upgradeRoom(roomId: String, newVersion: String): Result<String> =
        withContext(matrixDispatcher) {
            runWithFfiResult { withClient { it.upgradeRoom(roomId, newVersion) } }
        }

    override suspend fun removeRoomAvatar(roomId: String): Result<Unit> =
        withContext(matrixDispatcher) {
            runWithFfiResult { withClient { it.removeRoomAvatar(roomId) } }.map { }
        }

    override suspend fun canSetProfileFields(): Boolean =
        withContext(matrixDispatcher) {
            runWithFfiResult { withClient { it.canSetProfileFields() } }.getOrDefault(false)
        }

    override suspend fun ownProfileFields(): List<ProfileField> =
        withContext(matrixDispatcher) {
            runWithFfiResult {
                withClient { it.ownProfileFields().map { f -> ProfileField(f.name, f.value) } }
            }.getOrDefault(emptyList())
        }

    override suspend fun profileCard(userId: String): ProfileCard? =
        withContext(matrixDispatcher) {
            runWithFfiResult { withClient { it.profileCard(userId) } }
                .getOrNull()
                ?.let {
                    ProfileCard(
                        userId = it.userId,
                        pronouns = it.pronouns,
                        bio = it.bio,
                        bioHtml = it.bioHtml,
                        statusEmoji = it.statusEmoji,
                        statusText = it.statusText,
                        bannerUrl = it.bannerUrl,
                        colorScheme = it.colorScheme?.let { scheme ->
                            ProfileColorScheme(scheme.color, scheme.brightness)
                        },
                    )
                }
        }

    override suspend fun setProfileField(name: String, value: String): Result<Unit> =
        withContext(matrixDispatcher) {
            runWithFfiResult { withClient { it.setProfileField(name, value) } }.map { }
        }

    override suspend fun deleteProfileField(name: String): Result<Unit> =
        withContext(matrixDispatcher) {
            runWithFfiResult { withClient { it.deleteProfileField(name) } }.map { }
        }

    override suspend fun applySyncPresence(presence: Presence) {
        withContext(matrixDispatcher) {
            withClient { it.applySyncPresence(presence.toFfi()) }
        }
    }

    override suspend fun mediaPreviewConfig(): MediaPreviewMode? =
        withContext(matrixDispatcher) {
            withClient { it.mediaPreviewConfig() }?.let {
                when (it) {
                    mages.MediaPreviewMode.ON -> MediaPreviewMode.On
                    mages.MediaPreviewMode.PRIVATE -> MediaPreviewMode.Private
                    mages.MediaPreviewMode.OFF -> MediaPreviewMode.Off
                }
            }
        }

    override suspend fun setMediaPreviewConfig(previews: MediaPreviewMode): Result<Unit> =
        withContext(matrixDispatcher) {
            runWithFfiResult {
                withClient { it.setMediaPreviewConfig(previews.toFfi()) }
            }.map { }
        }

    override suspend fun inviteBlocked(): Boolean? = withContext(matrixDispatcher) {
        runWithFfiResult { withClient { it.inviteBlocked() } }.getOrNull()
    }

    override suspend fun accountData(eventType: String): String? = withContext(matrixDispatcher) {
        runWithFfiResult { withClient { it.accountData(eventType) } }.getOrNull()
    }

    override suspend fun setAccountData(eventType: String, contentJson: String): Result<Unit> =
        withContext(matrixDispatcher) {
            runWithFfiResult { withClient { it.setAccountData(eventType, contentJson) } }.map { }
        }

    override suspend fun setInviteBlocked(blocked: Boolean): Result<Unit> =
        withContext(matrixDispatcher) {
            runWithFfiResult { withClient { it.setInviteBlocked(blocked) } }.map { }
        }

    override suspend fun getPresence(userId: String): Pair<Presence, String?>? =
        withContext(matrixDispatcher) {
            val info = runWithFfiResult { withClient { it.getPresence(userId) } }.getOrNull()
                ?: return@withContext null
            info.presence.toKotlin() to info.statusMsg
        }

    override suspend fun ignoreUser(userId: String): Result<Unit> = withContext(matrixDispatcher) {
        runWithFfiResult { withClient { it.ignoreUser(userId) } }
    }

    override suspend fun unignoreUser(userId: String): Result<Unit> = withContext(matrixDispatcher) {
        runWithFfiResult { withClient { it.unignoreUser(userId) } }
    }

    override suspend fun ignoredUsers(): List<String> = withContext(matrixDispatcher) {
        runWithFfiResult { withClient { it.ignoredUsers() } }.getOrElse { emptyList() }
    }

    override suspend fun roomDirectoryVisibility(roomId: String): RoomDirectoryVisibility? =
        withContext(matrixDispatcher) {
            runWithFfiResult { withClient { it.roomDirectoryVisibility(roomId) } }.getOrNull()?.toKotlin()
        }

    override suspend fun setRoomDirectoryVisibility(
        roomId: String,
        visibility: RoomDirectoryVisibility
    ): Result<Unit> = withContext(matrixDispatcher) {
        runWithFfiResult { withClient { it.setRoomDirectoryVisibility(roomId, visibility.toFfi()) } }
    }

    override suspend fun publishRoomAlias(roomId: String, alias: String): Result<Unit> = withContext(matrixDispatcher) {
        runWithFfiResult { withClient { it.publishRoomAlias(roomId, alias) } }.map { }
    }

    override suspend fun unpublishRoomAlias(roomId: String, alias: String): Result<Unit> = withContext(matrixDispatcher) {
        runWithFfiResult { withClient { it.unpublishRoomAlias(roomId, alias) } }.map { }
    }

    override suspend fun setRoomCanonicalAlias(roomId: String, alias: String?, altAliases: List<String>): Result<Unit> =
        withContext(matrixDispatcher) {
            runWithFfiResult { withClient { it.setRoomCanonicalAlias(roomId, alias, altAliases) } }
        }

    override suspend fun roomAliases(roomId: String): List<String> = withContext(matrixDispatcher) {
        runWithFfiResult { withClient { it.roomAliases(roomId) } }.getOrDefault(emptyList())
    }

    override suspend fun roomJoinRule(roomId: String): RoomJoinRule? = withContext(matrixDispatcher) {
        runWithFfiResult { withClient { it.roomJoinRule(roomId) } }.getOrNull()?.toKotlin()
    }

    override suspend fun roomJoinRuleAllowList(roomId: String): List<String> = withContext(matrixDispatcher) {
        runWithFfiResult { withClient { it.roomJoinRuleAllowList(roomId) } }.getOrDefault(emptyList())
    }

    override suspend fun setRoomJoinRule(
        roomId: String,
        rule: RoomJoinRule,
        allowedRoomIds: List<String>
    ): Result<Unit> = withContext(matrixDispatcher) {
        runWithFfiResult { withClient { it.setRoomJoinRule(roomId, rule.toFfi(), allowedRoomIds) } }
    }

    override suspend fun roomHistoryVisibility(roomId: String): RoomHistoryVisibility? = withContext(matrixDispatcher) {
        runWithFfiResult { withClient { it.roomHistoryVisibility(roomId) } }.getOrNull()?.toKotlin()
    }

    override suspend fun setRoomHistoryVisibility(roomId: String, visibility: RoomHistoryVisibility): Result<Unit> = withContext(matrixDispatcher) {
        runWithFfiResult { withClient { it.setRoomHistoryVisibility(roomId, visibility.toFfi()) } }
    }

    override suspend fun roomPowerLevels(roomId: String): RoomPowerLevels? = withContext(matrixDispatcher) {
        runWithFfiResult { withClient { it.roomPowerLevels(roomId) } }.getOrNull()?.let {
            RoomPowerLevels(
                users = it.users,
                usersDefault = it.usersDefault,
                events = it.events,
                eventsDefault = it.eventsDefault,
                stateDefault = it.stateDefault,
                ban = it.ban,
                kick = it.kick,
                redact = it.redact,
                invite = it.invite,
                roomName = it.roomName,
                roomAvatar = it.roomAvatar,
                roomTopic = it.roomTopic,
                roomCanonicalAlias = it.roomCanonicalAlias,
                roomHistoryVisibility = it.roomHistoryVisibility,
                roomJoinRules = it.roomJoinRules,
                roomPowerLevels = it.roomPowerLevels,
                notificationsRoom = it.notificationsRoom,
                spaceChild = it.spaceChild,
               beacon = it.beacon,
               beaconInfo = it.beaconInfo
            )
        }
    }

    override suspend fun canUserBan(roomId: String, userId: String): Boolean = withContext(matrixDispatcher) {
        runWithFfiResult { withClient { it.canUserBan(roomId, userId) } }.isSuccess
    }

    override suspend fun canUserInvite(roomId: String, userId: String): Boolean = withContext(matrixDispatcher) {
        runWithFfiResult { withClient { it.canUserInvite(roomId, userId) } }.isSuccess
    }

    override suspend fun canUserRedactOther(roomId: String, userId: String): Boolean = withContext(matrixDispatcher) {
        runWithFfiResult { withClient { it.canUserRedactOther(roomId, userId) } }.isSuccess
    }

    override suspend fun updatePowerLevelForUser(roomId: String, userId: String, powerLevel: Long): Result<Unit> = withContext(matrixDispatcher) {
        runWithFfiResult { withClient { it.updatePowerLevelForUser(roomId, userId, powerLevel) } }
    }

    override suspend fun applyPowerLevelChanges(roomId: String, changes: RoomPowerLevelChanges): Result<Unit> = withContext(matrixDispatcher) {
        runCatching {
            withClient {
                it.applyPowerLevelChanges(
                    roomId,
                    mages.RoomPowerLevelChanges(
                        changes.usersDefault,
                        changes.eventsDefault,
                        changes.stateDefault,
                        changes.ban,
                        changes.kick,
                        changes.redact,
                        changes.invite,
                        changes.roomName,
                        changes.roomAvatar,
                        changes.roomTopic,
                        changes.spaceChild,
                        changes.beacon,
                        changes.beaconInfo,
                    )
                )
            }
        }
    }

    override suspend fun reportRoom(roomId: String, reason: String?): Result<Unit> = withContext(matrixDispatcher) {
        runWithFfiResult { withClient { it.reportRoom(roomId, reason) } }
    }

    override suspend fun banUser(roomId: String, userId: String, reason: String?): Result<Unit> =
        withContext(matrixDispatcher) {
            runWithFfiResult { withClient { it.banUser(roomId, userId, reason) } }.map { }
        }

    override suspend fun unbanUser(roomId: String, userId: String, reason: String?): Result<Unit> =
        withContext(matrixDispatcher) {
            runWithFfiResult { withClient { it.unbanUser(roomId, userId, reason) } }.map { }
        }

    override suspend fun kickUser(roomId: String, userId: String, reason: String?): Result<Unit> =
        withContext(matrixDispatcher) {
            runWithFfiResult { withClient { it.kickUser(roomId, userId, reason) } }.map { }
        }

    override suspend fun acceptKnockRequest(roomId: String, userId: String): Result<Unit> =
        withContext(matrixDispatcher) {
            runWithFfiResult { withClient { it.acceptKnockRequest(roomId, userId) } }.map { }
        }

    override suspend fun declineKnockRequest(roomId: String, userId: String, reason: String?): Result<Unit> =
        withContext(matrixDispatcher) {
            runWithFfiResult { withClient { it.declineKnockRequest(roomId, userId, reason) } }.map { }
        }

    override suspend fun inviteUser(roomId: String, userId: String): Result<Unit> =
        withContext(matrixDispatcher) {
            runWithFfiResult { withClient { it.inviteUser(roomId, userId) } }.map { }
        }

    override suspend fun enableRoomEncryption(roomId: String): Result<Unit> = withContext(matrixDispatcher) {
        runWithFfiResult { withClient { it.enableRoomEncryption(roomId) } }.map { }
    }

    override suspend fun roomSuccessor(roomId: String): RoomUpgradeInfo? = withContext(matrixDispatcher) {
        runWithFfiResult { withClient { it.roomSuccessor(roomId) } }.getOrNull()?.let { ffi ->
            RoomUpgradeInfo(roomId = ffi.roomId, reason = ffi.reason)
        }
    }

    override suspend fun roomPredecessor(roomId: String): RoomPredecessorInfo? = withContext(matrixDispatcher) {
        runWithFfiResult { withClient { it.roomPredecessor(roomId) } }.getOrNull()?.let { ffi ->
            RoomPredecessorInfo(roomId = ffi.roomId)
        }
    }

    override suspend fun startLiveLocationShare(
        roomId: String,
        durationMs: Long
    ): Result<String> = withContext(matrixDispatcher) {
        runWithFfiResult { withClient { it.startLiveLocation(roomId, durationMs.toULong(), null) } }
    }

    override suspend fun stopLiveLocationShare(roomId: String): Result<Unit> =
        withContext(matrixDispatcher) {
            runWithFfiResult { withClient { it.stopLiveLocation(roomId) } }
        }

    override suspend fun sendLiveLocation(roomId: String, geoUri: String): Result<Unit> =
        withContext(matrixDispatcher) {
            runWithFfiResult { withClient { it.sendLiveLocation(roomId, geoUri) } }
        }

    override suspend fun sendStaticLocation(roomId: String, geoUri: String, body: String?): Result<Unit> =
        withContext(matrixDispatcher) {
            runWithFfiResult { withClient { it.sendStaticLocation(roomId, geoUri, body) } }
        }

    override suspend fun observeLiveLocation(
        roomId: String,
        onShares: (List<LiveLocationShare>) -> Unit
    ): ULong = withContext(matrixDispatcher) {
        val cb = object : mages.LiveLocationObserver {
            override fun onUpdate(shares: List<mages.LiveLocationShareInfo>) {
                val mapped = shares.map {
                    LiveLocationShare(
                        userId = it.userId,
                        geoUri = it.geoUri,
                        tsMs = it.tsMs.toLong(),
                        isLive = it.isLive,
                        beaconInfoEventId = it.beaconInfoEventId,
                        endTimestampMs = it.endTimestampMs.toLong(),
                    )
                }
                onShares(mapped)
            }
        }
        withClient { it.observeLiveLocation(roomId, cb) }
    }

    override fun stopObserveLiveLocation(token: ULong) {
        withClientOrNull { it.unobserveLiveLocation(token) }
    }

    override fun subscribeToOwnBeaconInfoUpdates(onUpdate: (BeaconInfoUpdate) -> Unit): ULong {
        val listener = object : mages.BeaconInfoListener {
            override fun onUpdate(update: mages.BeaconInfoUpdate) {
                onUpdate(
                    BeaconInfoUpdate(
                        roomId = update.roomId,
                        eventId = update.eventId,
                        live = update.live
                    )
                )
            }
        }
        return withClient { it.subscribeToOwnBeaconInfoUpdates(listener) }
    }

    override fun unsubscribeFromOwnBeaconInfoUpdates(token: ULong) {
        withClientOrNull { it.unsubscribeFromOwnBeaconInfoUpdates(token) }
    }

    override suspend fun sendPoll(
        roomId: String,
        question: String,
        answers: List<String>,
        maxSelections: Int
    ): Result<Unit> = withContext(matrixDispatcher) {
        val def = mages.PollDefinition(
            question = question,
            answers = answers,
            kind = mages.PollKind.DISCLOSED,
            maxSelections = maxSelections.coerceIn(1, answers.size).toUInt()
        )
        runWithFfiResult { withClient { it.sendPollStart(roomId, def) } }.map { }
    }

    override suspend fun sendPollResponse(
        roomId: String,
        pollEventId: String,
        answers: List<String>
    ): Result<Unit> = withContext(matrixDispatcher) {
        runWithFfiResult { withClient { it.sendPollResponse(roomId, pollEventId, answers) } }
    }

    override suspend fun sendPollEnd(
        roomId: String,
        pollEventId: String
    ): Result<Unit> = withContext(matrixDispatcher) {
        runWithFfiResult { withClient { it.sendPollEnd(roomId, pollEventId) } }
    }

    override suspend fun seenByForEvent(
        roomId: String,
        eventId: String,
        limit: Int
    ): List<SeenByEntry> = withContext(matrixDispatcher) {
        withClient {
            it.seenByForEvent(roomId, eventId, limit.toUInt()).map { entry ->
                SeenByEntry(
                    userId = entry.userId,
                    displayName = entry.displayName,
                    avatarUrl = entry.avatarUrl,
                    tsMs = entry.tsMs
                )
            }
        }
    }

    override suspend fun mxcThumbnailToCache(
        mxcUri: String,
        width: Int,
        height: Int,
        crop: Boolean,
        animated: Boolean
    ): String {
        // Capture the client now, not when the queued media lane reaches
        // this call: after an account switch the field points at the next
        // account (or nothing), which would fetch against the wrong server.
        val c = synchronized(clientLock) { client }
            ?: error("Matrix client not initialized. Wait for init call.")
        return try {
            withContext(mediaDispatcher) {
                c.mxcThumbnailToCache(mxcUri, width.toUInt(), height.toUInt(), crop, animated)
            }
        } catch (e: FfiException.NotFound) {
            throw MxcNotFoundException()
        }
    }

    override suspend fun mxcOriginalToCache(mxcUri: String): String? {
        val c = synchronized(clientLock) { client } ?: return null
        return withContext(mediaDispatcher) {
            runCatching { c.mxcOriginalToCache(mxcUri) }.getOrNull()
        }
    }

    override suspend fun getLinkPreview(url: String): LinkPreview? {
        val c = synchronized(clientLock) { client } ?: return null
        return withContext(mediaDispatcher) {
            val preview = runWithFfiResult { c.getLinkPreview(url) }
                .getOrNull()
                ?: return@withContext null
            LinkPreview(
                url = preview.url,
                title = preview.title,
                description = preview.description,
                siteName = preview.siteName,
                imageMxcUri = preview.imageMxcUri,
                imageMimeType = preview.imageMimeType,
                imageAlt = preview.imageAlt,
                imageWidth = preview.imageWidth?.toInt(),
                imageHeight = preview.imageHeight?.toInt(),
                imageSizeBytes = preview.imageSizeBytes?.toLong(),
            )
        }
    }

    override suspend fun loadRoomListCache(): List<RoomListEntry> =
        withContext(matrixDispatcher) {
            withClient { cl ->
                cl.loadRoomListCache().map { it.toKotlinRoomListEntry() }
            }
        }

    override suspend fun searchRoom(
        roomId: String,
        query: String,
        limit: Int,
        offset: Int?
    ): SearchPage = withContext(matrixDispatcher) {
        withClient {
            it.searchRoom(roomId, query, limit.toUInt(), offset?.toUInt()).toKotlin()
        }
    }

    override suspend fun clearSearchIndex(): Result<Unit> = withContext(matrixDispatcher) {
        runWithFfiResult { withClient { it.clearSearchIndex() } }
    }

    override suspend fun runSearchBackfill(): Result<Unit> = withContext(matrixDispatcher) {
        runWithFfiResult { withClient { it.runSearchBackfill() } }
    }

    override suspend fun startElementCall(
        roomId: String,
        intent: CallIntent,
        elementCallUrl: String?,
        parentUrl: String?,
        languageTag: String?,
        theme: String?,
        observer: CallWidgetObserver,
    ): CallSession? = withContext(matrixDispatcher) {
        val ffiIntent = when (intent) {
            CallIntent.StartCall -> mages.ElementCallIntent.START_CALL
            CallIntent.JoinExisting -> mages.ElementCallIntent.JOIN_EXISTING
            CallIntent.StartCallVoiceDm -> mages.ElementCallIntent.START_CALL_VOICE_DM
            CallIntent.JoinExistingVoiceDm -> mages.ElementCallIntent.JOIN_EXISTING_VOICE_DM

        }

        val cb = object : mages.CallWidgetObserver {
            override fun onToWidget(message: String) = observer.onToWidget(message)
        }

        runCatching {
            withClient { cl ->
                val info = cl.startElementCall(
                    roomId,
                    elementCallUrl,
                    parentUrl,
                    platformNeedsControlledAudioDevices(),
                    ffiIntent,
                    cb,
                    languageTag,
                    theme
                )
                CallSession(
                    sessionId = info.sessionId,
                    widgetUrl = info.widgetUrl,
                    widgetBaseUrl = info.widgetBaseUrl,
                    parentUrl = info.parentUrl
                )
            }
        }.getOrNull()
    }

    override suspend fun callWidgetFromWebview(sessionId: ULong, message: String): Boolean =
        withContext(matrixDispatcher) {
            runWithFfiResult { withClient { it.callWidgetFromWebview(sessionId, message) } }
                .getOrDefault(false)
        }

    override fun stopElementCall(sessionId: ULong): Boolean {
        return runWithFfiResult { withClient { it.stopElementCall(sessionId) } }.isSuccess
    }

    override suspend fun mediaCacheOverview(): MediaCacheOverview? = withContext(matrixDispatcher) {
        withClient {
            runCatching {
                val overview = it.mediaCacheOverview()
                MediaCacheOverview(
                    storeBytes = overview.storeBytes,
                    thumbnailBytes = overview.thumbnailBytes,
                    eventBytes = overview.eventBytes,
                )
            }.getOrNull()
        }
    }

    override suspend fun storeSizes(): StoreSizes? = withContext(matrixDispatcher) {
        runWithFfiResult { withClient { it.storeSizes() } }.getOrNull()?.let { sizes ->
            StoreSizes(
                cryptoStoreBytes = sizes.cryptoStoreBytes,
                stateStoreBytes = sizes.stateStoreBytes,
                eventCacheStoreBytes = sizes.eventCacheStoreBytes,
                mediaStoreBytes = sizes.mediaStoreBytes,
            )
        }
    }

    override suspend fun roomStorageUsage(roomId: String): RoomStorageUsage =
        withContext(matrixDispatcher) {
            withClient {
                runCatching {
                    val usage = it.roomStorageUsage(roomId)
                    RoomStorageUsage(
                        messages = usage.messages,
                        files = usage.files,
                        bytes = usage.bytes,
                    )
                }.getOrNull() ?: RoomStorageUsage()
            }
        }

    override suspend fun mediaTypeMetrics(): MediaTypeMetrics = withContext(matrixDispatcher) {
        withClient {
            runCatching {
                val metrics = it.mediaTypeMetrics()
                MediaTypeMetrics(
                    images = MediaTypeUsage(
                        count = metrics.images.count,
                        size = metrics.images.size,
                    ),
                    videos = MediaTypeUsage(
                        count = metrics.videos.count,
                        size = metrics.videos.size,
                    ),
                    audio = MediaTypeUsage(
                        count = metrics.audio.count,
                        size = metrics.audio.size,
                    ),
                    files = MediaTypeUsage(
                        count = metrics.files.count,
                        size = metrics.files.size,
                    ),
                    other = MediaTypeUsage(
                        count = metrics.other.count,
                        size = metrics.other.size,
                    ),
                )
            }.getOrNull() ?: MediaTypeMetrics()
        }
    }

    override suspend fun mediaItems(roomId: String?, kind: String?): List<MediaItem> =
        withContext(matrixDispatcher) {
            withClient {
                runCatching {
                    it.mediaItems(roomId, kind).map { item ->
                        MediaItem(
                            uri = item.uri,
                            thumbnailUri = item.thumbnailUri,
                            kind = item.kind,
                            size = item.size,
                            body = item.body,
                            roomId = item.roomId,
                        )
                    }
                }.getOrDefault(emptyList())
            }
        }

    override suspend fun clearRoomMedia(roomId: String): Result<Unit> = withContext(matrixDispatcher) {
        withClient {
            runWithFfiResult { it.clearRoomMedia(roomId) }
        }
    }

    override suspend fun clearMediaItems(uris: List<String>): Result<Unit> =
        withContext(matrixDispatcher) {
            withClient {
                runWithFfiResult { it.clearMediaItems(uris) }
            }
        }

    override suspend fun clearMediaType(kind: String): Result<Unit> =
        withContext(matrixDispatcher) {
            withClient {
                runWithFfiResult { it.clearMediaType(kind) }
            }
        }

    override suspend fun clearMediaAboveSize(minSize: ULong): Result<Unit> =
        withContext(matrixDispatcher) {
            withClient {
                runWithFfiResult { it.clearMediaAboveSize(minSize) }
            }
        }

    override suspend fun clearMediaCache(): Result<Unit> = withContext(matrixDispatcher) {
        withClient {
            runWithFfiResult { it.clearMediaCache() }
        }
    }

    override suspend fun optimizeStores(): Result<Unit> = withContext(matrixDispatcher) {
        withClient {
            runWithFfiResult { it.optimizeStores() }
        }
    }

    override suspend fun mediaRetentionPolicy(): MediaRetentionPolicyInfo? = withContext(matrixDispatcher) {
        withClient {
            runCatching {
                it.mediaRetentionPolicy()?.let { policy ->
                    MediaRetentionPolicyInfo(
                        maxCacheSizeBytes = policy.maxCacheSizeBytes,
                        maxFileSizeBytes = policy.maxFileSizeBytes,
                        lastAccessExpiryDays = policy.lastAccessExpiryDays,
                    )
                }
            }.getOrNull()
        }
    }

    override suspend fun setMediaRetentionPolicy(
        policy: MediaRetentionPolicyInfo,
    ): Result<Unit> = withContext(matrixDispatcher) {
        withClient {
            runWithFfiResult {
                it.setMediaRetentionPolicy(
                    FfiMediaRetentionPolicyInfo(
                        maxCacheSizeBytes = policy.maxCacheSizeBytes,
                        maxFileSizeBytes = policy.maxFileSizeBytes,
                        lastAccessExpiryDays = policy.lastAccessExpiryDays,
                    )
                )
            }
        }
    }

    override suspend fun clearMediaCacheOlderThan(days: Long): Result<Unit> = withContext(matrixDispatcher) {
        withClient {
            runWithFfiResult { it.clearMediaCacheOlderThan(days.toULong()) }
        }
    }

    override suspend fun setAutoDownloadRules(rules: MediaAutoDownloadRules): Result<Unit> =
        withContext(matrixDispatcher) {
            withClient {
                runWithFfiResult {
                    it.setAutoDownloadRules(
                        mages.MediaAutoDownloadRules(
                            photos = rules.photos.map(AutoDownloadNetwork::toFfi),
                            audio = rules.audio.map(AutoDownloadNetwork::toFfi),
                            video = rules.video.map(AutoDownloadNetwork::toFfi),
                            documents = rules.documents.map(AutoDownloadNetwork::toFfi),
                        )
                    )
                }
            }
        }

    override suspend fun setAutoDownloadNetwork(metered: Boolean, roaming: Boolean): Result<Unit> =
        withContext(matrixDispatcher) {
            withClient {
                runWithFfiResult { it.setAutoDownloadNetwork(metered, roaming) }
            }
        }
}

private fun AutoDownloadNetwork.toFfi(): mages.AutoDownloadNetwork = when (this) {
    AutoDownloadNetwork.Wifi -> mages.AutoDownloadNetwork.WIFI
    AutoDownloadNetwork.Mobile -> mages.AutoDownloadNetwork.MOBILE
    AutoDownloadNetwork.Roaming -> mages.AutoDownloadNetwork.ROAMING
}

private fun FfiRoom.toModel() = RoomSummary(id = id, name = name)

private fun mages.RoomPreview.toModel() = RoomPreview(
    roomId = roomId,
    canonicalAlias = canonicalAlias,
    name = name,
    topic = topic,
    avatarUrl = avatarUrl,
    memberCount = memberCount.toLong(),
    worldReadable = worldReadable,
    joinRule = joinRule?.toKotlin(),
    membership = membership?.toKotlin(),
    heroes = heroes.map { it.toModel() },
)

private fun mages.RoomHeroInfo.toModel() = RoomHero(
    userId = userId,
    displayName = displayName,
    avatarUrl = avatarUrl,
    statusEmoji = statusEmoji,
    statusText = statusText,
    callJoinedTsMs = callJoinedTsMs,
)

private fun mages.MessageEvent.toModel() = MessageEvent(
    itemId = itemId,
    eventId = eventId,
    roomId = roomId,
    sender = sender,
    body = body,
    formattedBody = formattedBody,
    mentionedUserIds = mentionedUserIds,
    mentionsRoom = mentionsRoom,
    timestampMs = timestampMs.toLong(),
    sendState = sendState?.toKotlin(),
    editSendState = editSendState?.toKotlin(),
    redactionSendState = redactionSendState?.toKotlin(),
    txnId = txnId,
    replyToEventId = replyToEventId,
    replyToSender = replyToSender,
    replyToBody = replyToBody,
    attachment = attachment?.toModel(),
    sticker = sticker?.toModel(),
    threadRootEventId = threadRootEventId,
    threadReplyCount = threadReplyCount?.toInt(),
    threadReplyIsFallback = threadReplyIsFallback,
    isEdited = isEdited,
    senderAvatarUrl = senderAvatarUrl,
    senderDisplayName = senderDisplayName,
    replyToSenderDisplayName = replyToSenderDisplayName,
    replyPreview = replyPreview?.toModel(),
    pollData = pollData?.toModel(),
    reactions = reactions.map { ReactionSummary(it.key, it.count.toInt(), it.mine, it.userIds) },
    eventType = eventType.toKotlin(),
    isRedacted = isRedacted,
    redactedAtMs = redactedAtMs?.toLong(),
    stateEventType = stateEventType,
    callType = callType,
    callDeclined = callDeclined,
    liveLocation = liveLocation?.toModel(),
    rawJson = rawJson,
    shield = shield?.let { MessageShield(it.level.toKotlin(), it.code.toKotlin()) },
    sendFailure = sendFailure?.toKotlin(),
    utd = utd?.let { UtdInfo(it.algorithmKnown, it.isMegolm) },
    readReceipts = readReceipts.map { ReadReceiptUser(it.userId, it.tsMs?.toLong()) },
)

private fun mages.ReplyPreview.toModel() = ReplyPreview(
    kind = kind.toKotlin(),
    text = text,
    attachment = attachment?.toModel(),
    sticker = sticker?.toModel(),
)

private fun mages.ReplyPreviewKind.toKotlin(): ReplyPreviewKind = when (this) {
    mages.ReplyPreviewKind.TEXT -> ReplyPreviewKind.Text
    mages.ReplyPreviewKind.IMAGE -> ReplyPreviewKind.Image
    mages.ReplyPreviewKind.VIDEO -> ReplyPreviewKind.Video
    mages.ReplyPreviewKind.AUDIO -> ReplyPreviewKind.Audio
    mages.ReplyPreviewKind.VOICE -> ReplyPreviewKind.Voice
    mages.ReplyPreviewKind.FILE -> ReplyPreviewKind.File
    mages.ReplyPreviewKind.STICKER -> ReplyPreviewKind.Sticker
    mages.ReplyPreviewKind.POLL -> ReplyPreviewKind.Poll
    mages.ReplyPreviewKind.CALL -> ReplyPreviewKind.Call
    mages.ReplyPreviewKind.VOICE_CALL -> ReplyPreviewKind.VoiceCall
    mages.ReplyPreviewKind.VIDEO_CALL -> ReplyPreviewKind.VideoCall
    mages.ReplyPreviewKind.LOCATION -> ReplyPreviewKind.Location
    mages.ReplyPreviewKind.LIVE_LOCATION -> ReplyPreviewKind.LiveLocation
    mages.ReplyPreviewKind.REDACTED -> ReplyPreviewKind.Redacted
    mages.ReplyPreviewKind.ENCRYPTED -> ReplyPreviewKind.Encrypted
    mages.ReplyPreviewKind.UNSUPPORTED -> ReplyPreviewKind.Unsupported
}

private fun mages.ShieldLevel.toKotlin(): ShieldLevel = when (this) {
    mages.ShieldLevel.RED -> ShieldLevel.Red
    mages.ShieldLevel.GREY -> ShieldLevel.Grey
}

private fun mages.ShieldCode.toKotlin(): ShieldCode = when (this) {
    mages.ShieldCode.AUTHENTICITY_NOT_GUARANTEED -> ShieldCode.AuthenticityNotGuaranteed
    mages.ShieldCode.UNKNOWN_DEVICE -> ShieldCode.UnknownDevice
    mages.ShieldCode.UNSIGNED_DEVICE -> ShieldCode.UnsignedDevice
    mages.ShieldCode.UNVERIFIED_IDENTITY -> ShieldCode.UnverifiedIdentity
    mages.ShieldCode.VERIFICATION_VIOLATION -> ShieldCode.VerificationViolation
    mages.ShieldCode.MISMATCHED_SENDER -> ShieldCode.MismatchedSender
    mages.ShieldCode.SENT_IN_CLEAR -> ShieldCode.SentInClear
}

private fun mages.SendFailureReason.toKotlin(): SendFailureReason = when (this) {
    mages.SendFailureReason.UNKNOWN_DEVICE -> SendFailureReason.UnknownDevice
    mages.SendFailureReason.UNVERIFIED_DEVICE -> SendFailureReason.UnverifiedDevice
    mages.SendFailureReason.USER_IDENTITY_MISMATCH -> SendFailureReason.UserIdentityMismatch
    mages.SendFailureReason.UNABLE_TO_DECRYPT -> SendFailureReason.UnableToDecrypt
    mages.SendFailureReason.TOO_LARGE -> SendFailureReason.TooLarge
    mages.SendFailureReason.UNKNOWN -> SendFailureReason.Unknown
}

private fun mages.LiveLocationEvent.toModel() = LiveLocationEvent(
    userId = userId,
    geoUri = geoUri,
    tsMs = tsMs.toLong(),
    isLive = isLive,
    beaconInfoEventId = beaconInfoEventId,
)

private fun mages.SendState.toKotlin(): SendState = when (this) {
    mages.SendState.SENDING -> SendState.Sending
    mages.SendState.SENT -> SendState.Sent
    mages.SendState.FAILED -> SendState.Failed
    mages.SendState.ENQUEUED -> SendState.Enqueued
    mages.SendState.RETRYING -> SendState.Retrying
}

private fun mages.EventType.toKotlin(): EventType = when (this) {
    mages.EventType.MESSAGE -> EventType.Message
    mages.EventType.EMOTE -> EventType.Emote
    mages.EventType.MEMBERSHIP_CHANGE -> EventType.MembershipChange
    mages.EventType.PROFILE_CHANGE -> EventType.ProfileChange
    mages.EventType.ROOM_NAME -> EventType.RoomName
    mages.EventType.ROOM_TOPIC -> EventType.RoomTopic
    mages.EventType.ROOM_AVATAR -> EventType.RoomAvatar
    mages.EventType.ROOM_ENCRYPTION -> EventType.RoomEncryption
    mages.EventType.ROOM_PINNED_EVENTS -> EventType.RoomPinnedEvents
    mages.EventType.ROOM_POWER_LEVELS -> EventType.RoomPowerLevels
    mages.EventType.ROOM_CANONICAL_ALIAS -> EventType.RoomCanonicalAlias
    mages.EventType.OTHER_STATE -> EventType.OtherState
    mages.EventType.CALL_INVITE -> EventType.CallInvite
    mages.EventType.CALL_NOTIFICATION -> EventType.CallNotification
    mages.EventType.POLL -> EventType.Poll
    mages.EventType.STICKER -> EventType.Sticker
    mages.EventType.LIVE_LOCATION -> EventType.LiveLocation
    mages.EventType.LOCATION -> EventType.Location
    mages.EventType.UNSUPPORTED -> EventType.Unsupported
}

private fun mages.EncFile.toModel() = EncFile(url = url, json = json)

private fun mages.AttachmentInfo.toModel() = AttachmentInfo(
    kind = when (kind) {
        mages.AttachmentKind.IMAGE -> AttachmentKind.Image
        mages.AttachmentKind.VIDEO -> AttachmentKind.Video
        mages.AttachmentKind.AUDIO -> AttachmentKind.Audio
        mages.AttachmentKind.FILE -> AttachmentKind.File
    },
    mxcUri = mxcUri,
    fileName = fileName,
    mime = mime,
    sizeBytes = sizeBytes?.toLong(),
    width = width?.toInt(),
    height = height?.toInt(),
    durationMs = durationMs?.toLong(),
    thumbnailMxcUri = thumbnailMxcUri,
    encrypted = encrypted?.toModel(),
    thumbnailEncrypted = thumbnailEncrypted?.toModel(),
    waveform = waveform,
    isVoice = isVoice,
    blurhash = blurhash,
)

private fun EncFile.toFfi() = mages.EncFile(url = url, json = json)

private fun FfiRoomNotificationMode.toKotlin(): RoomNotificationMode = when (this) {
    FfiRoomNotificationMode.ALL_MESSAGES -> RoomNotificationMode.AllMessages
    FfiRoomNotificationMode.MENTIONS_AND_KEYWORDS_ONLY -> RoomNotificationMode.MentionsAndKeywordsOnly
    FfiRoomNotificationMode.MUTE -> RoomNotificationMode.Mute
}

private fun AttachmentInfo.toFfi() = mages.AttachmentInfo(
    kind = when (kind) {
        AttachmentKind.Image -> mages.AttachmentKind.IMAGE
        AttachmentKind.Video -> mages.AttachmentKind.VIDEO
        AttachmentKind.Audio -> mages.AttachmentKind.AUDIO
        AttachmentKind.File -> mages.AttachmentKind.FILE
    },
    mxcUri = mxcUri,
    mime = mime,
    fileName = fileName,
    sizeBytes = sizeBytes?.toULong(),
    width = width?.toUInt(),
    height = height?.toUInt(),
    durationMs = durationMs?.toULong(),
    thumbnailMxcUri = thumbnailMxcUri,
    encrypted = encrypted?.toFfi(),
    thumbnailEncrypted = thumbnailEncrypted?.toFfi(),
    waveform = waveform,
    isVoice = isVoice,
    blurhash = blurhash,
)

private fun StickerInfo.toFfi() = mages.StickerInfo(
    mxcUri = mxcUri,
    mime = mime,
    sizeBytes = sizeBytes?.toULong(),
    width = width?.toUInt(),
    height = height?.toUInt(),
    thumbnailMxcUri = thumbnailMxcUri,
    encrypted = encrypted?.toFfi(),
    thumbnailEncrypted = thumbnailEncrypted?.toFfi(),
    isAnimated = isAnimated,
    blurhash = blurhash,
)

private fun mages.NotificationContent.toModel() = NotificationContent(
    kind = when (kind) {
        mages.NotificationContentKind.TEXT -> NotificationContentKind.Text
        mages.NotificationContentKind.MEDIA -> NotificationContentKind.Media
        mages.NotificationContentKind.STICKER -> NotificationContentKind.Sticker
        mages.NotificationContentKind.POLL -> NotificationContentKind.Poll
        mages.NotificationContentKind.LOCATION -> NotificationContentKind.Location
        mages.NotificationContentKind.REACTION -> NotificationContentKind.Reaction
        mages.NotificationContentKind.CALL -> NotificationContentKind.Call
        mages.NotificationContentKind.INVITE -> NotificationContentKind.Invite
        mages.NotificationContentKind.UNKNOWN -> NotificationContentKind.Unknown
    },
    body = body,
    formattedBody = formattedBody,
    attachmentKind = attachmentKind?.let {
        when (it) {
            mages.AttachmentKind.IMAGE -> AttachmentKind.Image
            mages.AttachmentKind.VIDEO -> AttachmentKind.Video
            mages.AttachmentKind.AUDIO -> AttachmentKind.Audio
            mages.AttachmentKind.FILE -> AttachmentKind.File
        }
    },
    fileName = fileName,
    mxcUri = mxcUri,
    thumbnailMxcUri = thumbnailMxcUri,
    encrypted = encrypted?.toModel(),
    thumbnailEncrypted = thumbnailEncrypted?.toModel(),
    mime = mime,
    sizeBytes = sizeBytes?.toLong(),
    width = width?.toInt(),
    height = height?.toInt(),
    durationMs = durationMs?.toLong(),
    isVoice = isVoice,
    question = question,
    isEnd = isEnd,
    geoUri = geoUri,
    isLive = isLive,
    reactionKey = reactionKey,
    isInvite = isInvite,
)

private fun mages.StickerInfo.toModel() = StickerInfo(
    mxcUri = mxcUri,
    mime = mime,
    sizeBytes = sizeBytes?.toLong(),
    width = width?.toInt(),
    height = height?.toInt(),
    thumbnailMxcUri = thumbnailMxcUri,
    encrypted = encrypted?.toModel(),
    thumbnailEncrypted = thumbnailEncrypted?.toModel(),
    isAnimated = isAnimated,
    blurhash = blurhash,
)

private fun RoomNotificationMode.toFfi(): FfiRoomNotificationMode = when (this) {
    RoomNotificationMode.AllMessages -> FfiRoomNotificationMode.ALL_MESSAGES
    RoomNotificationMode.MentionsAndKeywordsOnly -> FfiRoomNotificationMode.MENTIONS_AND_KEYWORDS_ONLY
    RoomNotificationMode.Mute -> FfiRoomNotificationMode.MUTE
}

private fun PushRuleKind.toFfi(): FfiPushRuleKind = when (this) {
    PushRuleKind.Override -> FfiPushRuleKind.OVERRIDE
    PushRuleKind.Underride -> FfiPushRuleKind.UNDERRIDE
    PushRuleKind.Sender -> FfiPushRuleKind.SENDER
    PushRuleKind.Room -> FfiPushRuleKind.ROOM
    PushRuleKind.Content -> FfiPushRuleKind.CONTENT
}

private fun FfiPushRuleKind.toPushRuleKind(): PushRuleKind = when (this) {
    FfiPushRuleKind.OVERRIDE -> PushRuleKind.Override
    FfiPushRuleKind.UNDERRIDE -> PushRuleKind.Underride
    FfiPushRuleKind.SENDER -> PushRuleKind.Sender
    FfiPushRuleKind.ROOM -> PushRuleKind.Room
    FfiPushRuleKind.CONTENT -> PushRuleKind.Content
}

private fun Presence.toFfi(): mages.Presence = when (this) {
    Presence.Online -> mages.Presence.ONLINE
    Presence.Offline -> mages.Presence.OFFLINE
    Presence.Unavailable -> mages.Presence.UNAVAILABLE
}

private fun mages.Presence.toKotlin(): Presence = when (this) {
    mages.Presence.ONLINE -> Presence.Online
    mages.Presence.OFFLINE -> Presence.Offline
    mages.Presence.UNAVAILABLE -> Presence.Unavailable
}

private fun MessageSendType.toFfi(): mages.MessageSendType = when (this) {
    MessageSendType.Text -> mages.MessageSendType.TEXT
    MessageSendType.Emote -> mages.MessageSendType.EMOTE
}

private fun MediaPreviewMode.toFfi(): mages.MediaPreviewMode = when (this) {
    MediaPreviewMode.On -> mages.MediaPreviewMode.ON
    MediaPreviewMode.Private -> mages.MediaPreviewMode.PRIVATE
    MediaPreviewMode.Off -> mages.MediaPreviewMode.OFF
}

private fun RoomDirectoryVisibility.toFfi(): mages.RoomDirectoryVisibility = when (this) {
    RoomDirectoryVisibility.Public -> mages.RoomDirectoryVisibility.PUBLIC
    RoomDirectoryVisibility.Private -> mages.RoomDirectoryVisibility.PRIVATE
}

private fun mages.RoomDirectoryVisibility.toKotlin(): RoomDirectoryVisibility = when (this) {
    mages.RoomDirectoryVisibility.PUBLIC -> RoomDirectoryVisibility.Public
    mages.RoomDirectoryVisibility.PRIVATE -> RoomDirectoryVisibility.Private
}

private fun RoomJoinRule.toFfi(): mages.RoomJoinRule = when (this) {
    RoomJoinRule.Public -> mages.RoomJoinRule.PUBLIC
    RoomJoinRule.Invite -> mages.RoomJoinRule.INVITE
    RoomJoinRule.Knock -> mages.RoomJoinRule.KNOCK
    RoomJoinRule.Restricted -> mages.RoomJoinRule.RESTRICTED
    RoomJoinRule.KnockRestricted -> mages.RoomJoinRule.KNOCK_RESTRICTED
}

private fun mages.RoomJoinRule.toKotlin(): RoomJoinRule = when (this) {
    mages.RoomJoinRule.PUBLIC -> RoomJoinRule.Public
    mages.RoomJoinRule.INVITE -> RoomJoinRule.Invite
    mages.RoomJoinRule.KNOCK -> RoomJoinRule.Knock
    mages.RoomJoinRule.RESTRICTED -> RoomJoinRule.Restricted
    mages.RoomJoinRule.KNOCK_RESTRICTED -> RoomJoinRule.KnockRestricted
}

private fun mages.RoomPreviewMembership.toKotlin(): RoomPreviewMembership = when (this) {
    mages.RoomPreviewMembership.JOINED -> RoomPreviewMembership.Joined
    mages.RoomPreviewMembership.INVITED -> RoomPreviewMembership.Invited
    mages.RoomPreviewMembership.KNOCKED -> RoomPreviewMembership.Knocked
    mages.RoomPreviewMembership.LEFT -> RoomPreviewMembership.Left
    mages.RoomPreviewMembership.BANNED -> RoomPreviewMembership.Banned
}

private fun RoomHistoryVisibility.toFfi(): mages.RoomHistoryVisibility = when (this) {
    RoomHistoryVisibility.Invited -> mages.RoomHistoryVisibility.INVITED
    RoomHistoryVisibility.Joined -> mages.RoomHistoryVisibility.JOINED
    RoomHistoryVisibility.Shared -> mages.RoomHistoryVisibility.SHARED
    RoomHistoryVisibility.WorldReadable -> mages.RoomHistoryVisibility.WORLD_READABLE
}

private fun mages.RoomHistoryVisibility.toKotlin(): RoomHistoryVisibility = when (this) {
    mages.RoomHistoryVisibility.INVITED -> RoomHistoryVisibility.Invited
    mages.RoomHistoryVisibility.JOINED -> RoomHistoryVisibility.Joined
    mages.RoomHistoryVisibility.SHARED -> RoomHistoryVisibility.Shared
    mages.RoomHistoryVisibility.WORLD_READABLE -> RoomHistoryVisibility.WorldReadable
}

private fun mages.NotificationKind.toKotlin(): NotificationKind = when (this) {
    mages.NotificationKind.MESSAGE -> NotificationKind.Message
    mages.NotificationKind.REACTION -> NotificationKind.Reaction
    mages.NotificationKind.CALL_RING -> NotificationKind.CallRing
    mages.NotificationKind.CALL_NOTIFY -> NotificationKind.CallNotify
    mages.NotificationKind.CALL_INVITE -> NotificationKind.CallInvite
    mages.NotificationKind.INVITE -> NotificationKind.Invite
    mages.NotificationKind.STATE_EVENT -> NotificationKind.StateEvent
}

private fun mages.SearchPage.toKotlin(): SearchPage =
    SearchPage(
        hits = hits.map { it.toKotlin() },
        nextOffset = nextOffset
    )

private fun mages.SearchHit.toKotlin(): SearchHit =
    SearchHit(
        roomId = roomId,
        eventId = eventId,
        sender = sender,
        body = body,
        timestampMs = timestampMs,
        threadRootEventId = threadRootEventId,
        mentionsMe = mentionsMe,
    )

//private fun mages.DownloadResult.toKotlin(): DownloadResult =
//    DownloadResult(
//        path,
//        bytes
//    )

private fun mages.MemberRole.toModel() = when (this) {
    mages.MemberRole.CREATOR -> MemberRole.Creator
    mages.MemberRole.OWNER -> MemberRole.Owner
    mages.MemberRole.ADMIN -> MemberRole.Admin
    mages.MemberRole.MODERATOR -> MemberRole.Moderator
    mages.MemberRole.USER -> MemberRole.User
}

private fun mages.MemberSummary.toModel() = MemberSummary(
    userId = userId,
    displayName = displayName,
    avatarUrl = avatarUrl,
    isMe = isMe,
    membership = membership,
    statusEmoji = statusEmoji,
    statusText = statusText,
    callJoinedTsMs = callJoinedTsMs,
    powerLevel = powerLevel,
    role = role.toModel(),
)

private fun mages.RoomListMembership.toKotlin(): RoomListMembership = when (this) {
    mages.RoomListMembership.JOINED -> RoomListMembership.Joined
    mages.RoomListMembership.INVITED -> RoomListMembership.Invited
    mages.RoomListMembership.LEFT -> RoomListMembership.Left
    mages.RoomListMembership.KNOCKED -> RoomListMembership.Knocked
    mages.RoomListMembership.BANNED -> RoomListMembership.Banned
}

private fun RoomListEntry.isVisibleInMainRoomList(): Boolean =
    membership == RoomListMembership.Joined || membership == RoomListMembership.Invited

private fun mages.RoomListEntry.toKotlinRoomListEntry(): RoomListEntry =
    RoomListEntry(
        roomId = roomId,
        name = name,
        lastTs = lastTs,
        notifications = notifications,
        messages = messages,
        mentions = mentions,
        markedUnread = markedUnread,
        isFavourite = isFavourite,
        isLowPriority = isLowPriority,
        isInvited = isInvited,
        isSpace = isSpace,
        membership = membership.toKotlin(),
        avatarUrl = avatarUrl,
        isDm = isDm,
        isEncrypted = isEncrypted,
        memberCount = memberCount.toInt(),
        topic = topic,
        latestEvent = latestEvent?.let { e ->
            LatestRoomEvent(
                eventId = e.eventId,
                sender = e.sender,
                senderDisplayName = e.senderDisplayName,
                body = e.body,
                msgtype = e.msgtype,
                eventType = e.eventType,
                timestamp = e.timestamp,
                isRedacted = e.isRedacted,
                isEncrypted = e.isEncrypted,
                sticker = e.sticker?.toModel(),
                attachment = e.attachment?.toModel()
            )
        },
        peerStatusEmoji = peerStatusEmoji,
        peerStatusText = peerStatusText,
        peerCallJoinedTsMs = peerCallJoinedTsMs,
    )

private fun mages.DelayedEventInfo.toModel() = DelayedEventInfo(
    delayId = delayId,
    roomId = roomId,
    sendAtMs = sendAtMs,
    eventType = eventType,
    contentJson = contentJson,
    delayMs = delayMs,
)

private fun mages.PollData.toModel(): PollData {
    val mappedOptions = options.map { it.toModel() }
    val voteMap = options.associate { it.id to it.votes.toInt() }
    val mySelections = options.filter { it.isSelected }.map { it.id }

    return PollData(
        question = question,
        kind = if (kind == mages.PollKind.DISCLOSED) PollKind.Disclosed else PollKind.Undisclosed,
        maxSelections = maxSelections.toLong(),
        options = mappedOptions, //TODO: Use the new sent counts for all 3
        votes = voteMap,
        totalVotes = totalVotes.toLong(),
        mySelections = mySelections,
        isEnded = isEnded
    )
}

private fun mages.PollOption.toModel() = PollOption(
    id = id,
    text = text,
    isWinner = isWinner,
    votes = votes.toLong(),
    isSelected = isSelected
)

actual fun createMatrixPort(): MatrixPort = RustMatrixPort()
