package org.mlm.mages.matrix
import co.touchlab.kermit.Logger

import kotlinx.browser.document
import kotlinx.browser.window
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.await
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.decodeFromJsonElement
import kotlin.time.Clock
import kotlin.time.ExperimentalTime
import org.mlm.mages.AttachmentInfo
import org.mlm.mages.AttachmentKind
import org.mlm.mages.LinkPreview
import org.mlm.mages.MessageEvent
import org.mlm.mages.RoomSummary
import org.mlm.mages.StickerInfo
import org.mlm.mages.platform.MagesPaths
import org.mlm.mages.platform.clearWebBlob
import org.mlm.mages.platform.isTgsSticker
import org.mlm.mages.platform.retrieveWebBlob
import org.mlm.mages.platform.navigatorOnLine
import org.w3c.dom.url.URL
import org.w3c.dom.events.Event
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.js.JsAny
import kotlin.js.JsArray
import kotlin.js.JsNumber
import kotlin.js.JsString
import kotlin.js.Promise
import kotlin.js.ExperimentalWasmJsInterop
import kotlin.js.toJsNumber
import kotlin.js.toJsString

// -- Callback fns since Kotlin/Wasm cannot pass lambdas as JsAny? --

@JsFun("(fn) => function() { fn(); }")
private external fun jsCallback0(fn: () -> Unit): JsAny

@JsFun("(fn) => function(a) { return fn(a); }")
private external fun jsCallback1(fn: (JsAny?) -> Unit): JsAny

@JsFun("(fn) => function(msg) { fn(msg); }")
private external fun jsWidgetObserver(fn: (String) -> Unit): JsAny

@JsFun("(arr) => arr")
private external fun jsArrayPassthrough(arr: JsAny): JsAny

data class ResultWithError(val ok: Boolean, val error: String?) {
    companion object {
        fun success() = ResultWithError(ok = true, error = null)
    }
}

/** Maps a Rust `FfiError` message back to the typed exception the shared code checks for. */
private fun ffiException(error: String?): Exception = when (error) {
    INVITE_BLOCKED_MESSAGE -> InviteBlockedException()
    USER_LIMIT_EXCEEDED_MESSAGE -> UserLimitExceededException()
    else -> IllegalStateException(error ?: "Unknown error")
}


private suspend fun Promise<JsAny?>.awaitResult(): ResultWithError {
    val obj = await<JsAny?>()?.toJsonObject()
        ?: return ResultWithError(ok = false, error = "null response")
    val ok = (obj["ok"] as? JsonPrimitive)?.booleanOrNull == true
    val error = (obj["error"] as? JsonPrimitive)?.contentOrNull
    return ResultWithError(ok, error)
}

/** Envelope -> Boolean (ok field). Use for envelope-returning methods only. */
private suspend fun Promise<JsAny?>.awaitBool(): Boolean =
    awaitResult().ok

/** Envelope -> Result<Unit>. */
private suspend fun Promise<JsAny?>.awaitUnitResult(): Result<Unit> {
    val result = awaitResult()
    return if (result.ok) Result.success(Unit) else Result.failure(ffiException(result.error))
}

/** Synchronous envelope -> Result<Unit>, for non-Promise WASM exports. */
private fun JsAny?.toUnitResult(label: String): Result<Unit> {
    val obj = this?.toJsonObject()
        ?: return Result.failure(IllegalStateException("$label returned no response"))
    val ok = (obj["ok"] as? JsonPrimitive)?.booleanOrNull == true
    if (ok) return Result.success(Unit)
    val error = (obj["error"] as? JsonPrimitive)?.contentOrNull
    return Result.failure(ffiException(error ?: "$label failed"))
}

/** Envelope -> Result<Boolean> (reads inner "value" bool). */
private suspend fun Promise<JsAny?>.awaitBoolResult(): Result<Boolean> {
    val obj = await<JsAny?>()?.toJsonObject()
        ?: return Result.failure(Exception("null response"))

    val ok = (obj["ok"] as? JsonPrimitive)?.booleanOrNull == true
    if (!ok) {
        val error = (obj["error"] as? JsonPrimitive)?.contentOrNull
        return Result.failure(ffiException(error ?: "Unknown error"))
    }

    val value = (obj["value"] as? JsonPrimitive)?.booleanOrNull
        ?: return Result.failure(Exception("Missing inner value"))

    return Result.success(value)
}

/** Envelope -> typed value extracted from "value" key, or null on failure. */
private suspend inline fun <reified T> Promise<JsAny?>.awaitValue(label: String): T? {
    val obj = await<JsAny?>()?.toJsonObject() ?: return null
    val ok = (obj["ok"] as? JsonPrimitive)?.booleanOrNull == true
    if (!ok) {
        val error = (obj["error"] as? JsonPrimitive)?.contentOrNull
        Logger.w("awaitValue($label) failed: $error")
        return null
    }
    val value = obj["value"] ?: return null
    if (value is JsonNull) return null
    return wasmJson.decodeFromJsonElement(value)
}

/** Envelope -> String extracted from "value" key, or null. */
private suspend fun Promise<JsAny?>.awaitStringValue(): String? {
    val obj = await<JsAny?>()?.toJsonObject() ?: return null
    val ok = (obj["ok"] as? JsonPrimitive)?.booleanOrNull == true
    if (!ok) return null
    return (obj["value"] as? JsonPrimitive)?.contentOrNull
}


/** Envelope -> Result<String>. */
private suspend fun Promise<JsAny?>.awaitStringResult(): Result<String> {
    val obj = await<JsAny?>()?.toJsonObject()
        ?: return Result.failure(Exception("null response"))
    val ok = (obj["ok"] as? JsonPrimitive)?.booleanOrNull == true
    if (!ok) {
        val error = (obj["error"] as? JsonPrimitive)?.contentOrNull
        return Result.failure(ffiException(error ?: "Unknown error"))
    }
    val value = (obj["value"] as? JsonPrimitive)?.contentOrNull
        ?: return Result.failure(Exception("Missing value"))
    return Result.success(value)
}

/** Plain bool (no envelope). For Rust methods that still return bare true/false. */
private suspend fun Promise<JsAny?>.awaitPlainBool(): Boolean =
    await<JsAny?>()?.toString() == "true"

private suspend fun Promise<JsAny?>.awaitString(): String? =
    await<JsAny?>()?.toString()?.takeIf { it != "null" && it != "undefined" }

private suspend fun Promise<JsAny?>.awaitDataUri(): String? {
    val value = await<JsAny?>() ?: return null
    val obj = value.toJsonObject()
    if (obj != null) {
        if ((obj["ok"] as? JsonPrimitive)?.booleanOrNull != true) return null
        return (obj["value"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.startsWith("data:") }
    }
    return value.toString().takeIf { it.startsWith("data:") }
}

private fun mxcDataUriOrThrow(value: JsAny?): String {
    val obj = value.toJsonObject()
    if (obj != null) {
        if ((obj["ok"] as? JsonPrimitive)?.booleanOrNull == true) {
            return (obj["value"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.startsWith("data:") }
                ?: error("mxc thumbnail fetch failed")
        }
        val err = (obj["error"] as? JsonPrimitive)?.contentOrNull.orEmpty()
        if (err.startsWith(MXC_NOT_FOUND_WASM_PREFIX)) throw MxcNotFoundException()
        error(err.ifBlank { "mxc thumbnail fetch failed" })
    }
    return value.toString().takeIf { it.startsWith("data:") } ?: error("mxc thumbnail fetch failed")
}

private suspend fun Promise<JsAny?>.awaitUnit(): Result<Unit> {
    await<JsAny?>()
    return Result.success(Unit)
}

private suspend fun Promise<JsAny?>.awaitAny(): JsAny? =
    await()

@JsFun("""(base64) => {
    const bin = atob(base64);
    const bytes = new Uint8Array(bin.length);
    for (let i = 0; i < bin.length; i++) bytes[i] = bin.charCodeAt(i);
    return bytes;
}""")
private external fun base64ToUint8Array(base64: String): JsAny

@JsFun("(ms) => ms == null ? undefined : BigInt(Math.trunc(ms))")
private external fun optionalMillisToJs(ms: Double?): JsAny?

/** wasm-bindgen converts `u64` parameters with `BigInt.asUintN`, which rejects plain numbers. */
@JsFun("(value) => BigInt(Math.trunc(value))")
private external fun u64ToJs(value: Double): JsAny

@OptIn(ExperimentalEncodingApi::class)
fun ByteArray.toJsUint8Array(): JsAny {
    val b64 = Base64.encode(this)
    return base64ToUint8Array(b64)
}

@OptIn(ExperimentalEncodingApi::class)
private fun stickerBytesFromWebPath(path: String): ByteArray? {
    retrieveWebBlob(path)?.let { return it }
    val comma = path.indexOf(',')
    if (!path.startsWith("data:") || comma < 0) return null
    if (!path.substring(5, comma).endsWith(";base64")) return null
    return runCatching { Base64.decode(path.substring(comma + 1)) }.getOrNull()
}


@JsFun("""(url, redirectOrigin) => new Promise((resolve) => {
    const w = window.open(url, '_blank', 'width=600,height=700,popup=yes');
    if (!w) { resolve(null); return; }

    const timer = setInterval(() => {
        try {
            if (w.location.origin === redirectOrigin) {
                const href = w.location.href;
                clearInterval(timer);
                w.close();
                resolve(href);
            }
        } catch (e) {

        }
    }, 200);

    const closeTimer = setInterval(() => {
        if (w.closed) {
            clearInterval(timer);
            clearInterval(closeTimer);
            resolve(null);
        }
    }, 500);
})""")
private external fun openOAuthPopup(url: String, redirectOrigin: String): Promise<JsAny?>

@JsFun("""(client, roomId, txnId) => {
  if (!client) return Promise.resolve(false);
  const fn = client.retryByTxn || client.retry_by_txn;
  if (typeof fn !== 'function') return Promise.resolve(false);
  try {
    return Promise.resolve(fn.call(client, roomId, txnId));
  } catch (_) {
    return Promise.resolve(false);
  }
}""")
private external fun retryByTxnInterop(
  client: WasmClient,
  roomId: String,
  txnId: String
): Promise<JsAny?>

@JsFun("""(client, roomId, txnId) => {
  if (!client) return Promise.resolve(false);
  const fn = client.cancelByTxn || client.cancel_by_txn;
  if (typeof fn !== 'function') return Promise.resolve(false);
  try {
    return Promise.resolve(fn.call(client, roomId, txnId));
  } catch (_) {
    return Promise.resolve(false);
  }
}""")
private external fun cancelByTxnInterop(
  client: WasmClient,
  roomId: String,
  txnId: String
): Promise<JsAny?>

private suspend fun Promise<JsAny?>.awaitBoolLike(): Boolean {
  val value = await<JsAny?>() ?: return false
  val obj = value.toJsonObject()
  if (obj != null) {
    val inner = (obj["value"] as? JsonPrimitive)?.booleanOrNull
    if (inner != null) return inner
    val ok = (obj["ok"] as? JsonPrimitive)?.booleanOrNull
    if (ok != null) return ok
  }
  return value.toString() == "true"
}

internal fun List<String>.toJsArray(): JsArray<JsString> = JsArray<JsString>().also { arr ->
    forEachIndexed { i, v -> arr[i] = v.toJsString() }
}

internal fun List<Double>.toJsArray(): JsArray<JsNumber> = JsArray<JsNumber>().also { arr ->
    forEachIndexed { i, v -> arr[i] = v.toJsNumber() }
}

@OptIn(ExperimentalWasmJsInterop::class)
class WebStubMatrixPort : MatrixPort, VerificationService {
    private var client: WasmClient? = null
    private var currentHs: String? = null
    private var currentAccountId: String? = null
    private var currentProxyUrl: String? = null
    private var currentRestoreSession: Boolean = false
    private var isInForeground: Boolean = true

    private var nextConnectionObserverToken: ULong = 1uL
    private val connectionObserverStops = mutableMapOf<ULong, () -> Unit>()

    override suspend fun init(
        hs: String,
        accountId: String?,
        proxyUrl: String?,
        enableShareHistoryOnInvite: Boolean,
        restoreSession: Boolean,
    ) {
        if (currentHs == hs && currentAccountId == accountId && currentProxyUrl == proxyUrl &&
            currentRestoreSession == restoreSession && client != null
        ) return

        ensureWasmBridgeReady()
        val old = client
        client = null
        currentHs = null
        currentAccountId = null
        currentProxyUrl = null
        currentRestoreSession = false
        try { old?.free() } catch (e: Exception) { e.printStackTrace() }
        val created = try {
            createWasmClient(
                hs,
                MagesPaths.storeDir(),
                accountId,
                proxyUrl,
                enableShareHistoryOnInvite,
                restoreSession,
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            if (e.toString().contains("session expired")) throw SessionExpiredException()
            throw e
        }
        client = created
        currentHs = hs
        currentAccountId = accountId
        currentProxyUrl = proxyUrl
        currentRestoreSession = restoreSession
    }

    private fun requireClient(): WasmClient {
        return client ?: throw IllegalStateException("Matrix client not initialized. Wait for init call.")
    }

    private fun requireClientOrNull(): WasmClient? = client

    private fun decodeTimelineDiff(diffValue: JsAny?): TimelineDiff<MessageEvent>? {
        val element = diffValue.toJsonElement()
        if (element is JsonPrimitive && element.isString) {
            return if (element.content == "Clear") TimelineDiff.Clear() else null
        }
        val obj = element as? JsonObject ?: return null
        if (obj.isEmpty()) return null

        val entry = obj.entries.first()
        val key = entry.key
        val value = entry.value as? JsonObject

        return when (key) {
            "Reset" -> TimelineDiff.Reset(
                wasmJson.decodeFromJsonElement<List<MessageEvent>>(value?.get("values") ?: return null)
            )

            "Clear" -> TimelineDiff.Clear()

            "Append" -> TimelineDiff.Append(
                wasmJson.decodeFromJsonElement<List<MessageEvent>>(value?.get("values") ?: return null)
            )

            "PushBack" -> TimelineDiff.Append(
                listOf(wasmJson.decodeFromJsonElement<MessageEvent>(value?.get("value") ?: return null))
            )

            "PushFront" -> TimelineDiff.Prepend(
                wasmJson.decodeFromJsonElement<MessageEvent>(value?.get("value") ?: return null)
            )

            "UpdateByItemId" -> TimelineDiff.UpdateByItemId(
                itemId = (value?.get("item_id") as? JsonPrimitive)?.content ?: return null,
                item = wasmJson.decodeFromJsonElement<MessageEvent>(value["value"] ?: return null)
            )

            "RemoveByItemId" -> TimelineDiff.RemoveByItemId(
                itemId = (value?.get("item_id") as? JsonPrimitive)?.content ?: return null,
            )

            "Insert" -> TimelineDiff.Insert(
                index = (value?.get("index") as? JsonPrimitive)?.content?.toIntOrNull() ?: return null,
                itemId = (value?.get("item_id") as? JsonPrimitive)?.content ?: return null,
                item = wasmJson.decodeFromJsonElement<MessageEvent>(value["value"] ?: return null)
            )

            else -> null
        }
    }

    private inline fun <reified T> decodeValue(value: JsAny?): T =
        wasmJson.decodeFromJsonElement(value.toJsonElement())

    private inline fun <reified T> decodeValueOrNull(value: JsAny?, label: String = "decode"): T? {
        val element = value?.toJsonElement() ?: return null
        if (element is JsonNull) return null
        return runCatching {
            wasmJson.decodeFromJsonElement<T>(element)
        }.onFailure {
            Logger.w("$label failed: ${it.message}")
        }.getOrNull()
    }

    private inline fun <reified T : Enum<T>> decodeEnum(name: JsAny?): T? {
        val str = name?.toString()?.removeSurrounding("\"")?.takeIf { it != "null" && it != "undefined" } ?: return null
        return runCatching { enumValueOf<T>(str) }.getOrNull()
    }

    private fun unitResult(ok: Boolean, action: String): Result<Unit> =
        unitResult(ok, action, null)

    private fun unitResult(ok: Boolean, action: String, error: String?): Result<Unit> =
        if (ok) Result.success(Unit)
        else Result.failure(ffiException(error ?: "Failed to $action"))

    private fun decodeStringList(value: JsAny?): List<String> =
        decodeValueOrNull<List<String>>(value) ?: emptyList()

    private fun decodeNullableStringList(value: JsAny?): List<String>? =
        decodeValueOrNull<List<String>>(value)

    private fun decodeOwnLastRead(value: JsAny?): Pair<String?, Long?> {
        val obj = value.toJsonObject() ?: return null to null
        val eventPrimitive = obj["event_id"] as? JsonPrimitive
        val eventId = eventPrimitive?.content?.takeUnless { it == "null" }
        val tsPrimitive = obj["ts_ms"] as? JsonPrimitive
        val tsMs = tsPrimitive?.content?.toLongOrNull()
        return eventId to tsMs
    }

    private fun parseVerificationInboxPayload(value: JsAny?): Triple<String, String, String>? {
        val obj = value?.toJsonObject() ?: return null
        val flowId = (obj["flowId"] as? JsonPrimitive)?.content ?: return null
        val fromUser = (obj["fromUser"] as? JsonPrimitive)?.content ?: return null
        val fromDevice = (obj["fromDevice"] as? JsonPrimitive)?.content ?: ""
        return Triple(flowId, fromUser, fromDevice)
    }

    override suspend fun login(user: String, password: String, deviceDisplayName: String?) {
        val result = requireClient().loginAsync(user, password, deviceDisplayName).await<JsAny?>()
        val error = result.toJsonPrimitive()?.contentOrNull
        if (error != null) {
            throw ffiException(error)
        }
        if (!isLoggedIn()) {
            throw IllegalStateException("Login failed")
        }
    }

    override suspend fun loginEmail(email: String, password: String, deviceDisplayName: String?) {
        val result = requireClient().loginEmail(email, password, deviceDisplayName).await<JsAny?>()
        val error = result.toJsonPrimitive()?.contentOrNull
        if (error != null) {
            throw ffiException(error)
        }
        if (!isLoggedIn()) {
            throw IllegalStateException("Login failed")
        }
    }

    override suspend fun loginPhone(country: String, phone: String, password: String, deviceDisplayName: String?) {
        val result = requireClient().loginPhone(country, phone, password, deviceDisplayName).await<JsAny?>()
        val error = result.toJsonPrimitive()?.contentOrNull
        if (error != null) {
            throw ffiException(error)
        }
        if (!isLoggedIn()) {
            throw IllegalStateException("Login failed")
        }
    }

    override suspend fun listRooms(): List<RoomSummary> =
        run {
            val raw = requireClient().rooms().await<JsAny?>()
            val arr = raw.toJsonArray()
            wasmJson.decodeFromJsonElement<List<RoomSummary>>(arr)
        }

    override suspend fun recent(roomId: String, limit: Int): List<MessageEvent> {
        val raw = requireClient().recentEvents(roomId, limit.toDouble()).await<JsAny?>()
        return runCatching {
            wasmJson.decodeFromJsonElement<List<MessageEvent>>(raw.toJsonArray())
        }.onFailure {
            Logger.w("recent failed: ${it.message}")
        }.getOrElse { emptyList() }
    }

    override suspend fun eventsByIds(roomId: String, eventIds: List<String>): List<MessageEvent> {
        val raw = requireClient().eventsByIds(roomId, eventIds.toJsArray()).await<JsAny?>()
        return runCatching {
            wasmJson.decodeFromJsonElement<List<MessageEvent>>(raw.toJsonArray())
        }.onFailure {
            Logger.w("eventsByIds failed: ${it.message}")
        }.getOrElse { emptyList() }
    }

    override suspend fun eventDetails(roomId: String, eventId: String): MessageEvent? =
        requireClient().eventDetails(roomId, eventId).awaitValue("eventDetails")

    override fun timelineDiffs(roomId: String): Flow<TimelineDiff<MessageEvent>> = callbackFlow {
        val f = requireClientOrNull() ?: run { close(); return@callbackFlow }
        val subscription = f.observeTimeline(
            roomId,
            jsCallback1 { diffValue: JsAny? ->
                runCatching {
                    decodeTimelineDiff(diffValue)
                }.onFailure {
                    Logger.w("timeline diff decode failed: ${it.message}")
                }.getOrNull()?.let { diff ->
                    trySend(diff)
                }
            },
            jsCallback1 { error: JsAny? ->
                val message = error?.toString() ?: "Timeline error"
                Logger.w("timeline observer error = $message")
                close(IllegalStateException(message))
            }
        )
        if (subscription == 0.0) {
            close()
            return@callbackFlow
        }
        awaitClose {
            requireClientOrNull()?.unobserveTimeline(subscription)
        }
    }

    override fun threadTimelineDiffs(
        roomId: String,
        rootEventId: String,
    ): Flow<TimelineDiff<MessageEvent>> = callbackFlow {
        val f = requireClientOrNull() ?: run { close(); return@callbackFlow }
        val subscription = f.observeThreadTimeline(
            roomId,
            rootEventId,
            jsCallback1 { diffValue: JsAny? ->
                runCatching {
                    decodeTimelineDiff(diffValue)
                }.onFailure {
                    Logger.w("thread timeline diff decode failed: ${it.message}")
                }.getOrNull()?.let { diff ->
                    trySend(diff)
                }
            },
            jsCallback1 { error: JsAny? ->
                val message = error?.toString() ?: "Thread timeline error"
                Logger.w("thread timeline observer error = $message")
                close(IllegalStateException(message))
            }
        )
        if (subscription == 0.0) {
            close()
            return@callbackFlow
        }
        awaitClose {
            requireClientOrNull()?.unobserveThreadTimeline(subscription)
        }
    }

    override suspend fun send(roomId: String, body: String, formattedBody: String?): Result<Unit> {
        return requireClient().sendMessage(roomId, body, formattedBody).awaitUnitResult()
    }

    override suspend fun sendTyped(
        roomId: String,
        body: String,
        formattedBody: String?,
        sendType: MessageSendType,
    ): Result<Unit> = requireClient()
        .sendMessageTyped(roomId, body, formattedBody, sendType.name)
        .awaitUnitResult()

    override suspend fun sendQueueSetEnabled(enabled: Boolean): Result<Unit> =
        requireClient().sendQueueSetEnabled(enabled).awaitUnitResult()

    override suspend fun sendExistingAttachment(
        roomId: String,
        attachment: AttachmentInfo,
        body: String?,
        formattedBody: String?,
        onProgress: ((Long, Long?) -> Unit)?
    ): Result<Unit> {
        return requireClient().sendExistingAttachment(roomId, wasmJson.encodeToString(attachment), body, formattedBody).awaitUnitResult()
    }

    override fun isLoggedIn(): Boolean = client?.isLoggedIn() == true

    override suspend fun isLoggedInSuspend(): Boolean = isLoggedIn()

    override suspend fun isSessionHardExpired(): Boolean =
        requireClient().sessionHardExpired().awaitBoolResult().getOrDefault(false)

    override fun close() {
        val old = client
        client = null
        currentHs = null
        currentAccountId = null
        currentProxyUrl = null
        try { old?.free() } catch (e: Exception) { e.printStackTrace() }
    }

    override suspend fun setTyping(roomId: String, typing: Boolean): Result<Unit> =
        requireClient().setTyping(roomId, typing).awaitUnitResult()

    override fun whoami(): String? = client?.whoami()

    override suspend fun currentDeviceId(): String? =
        listMyDevices().firstOrNull { it.isOwn }?.deviceId?.takeIf { it.isNotBlank() }

    override suspend fun accountManagementUrl(): String? =
        requireClient().accountManagementUrl().await<JsAny?>()?.toString()?.takeIf { it != "null" }

    override fun setupRecovery(observer: MatrixPort.RecoveryObserver): Boolean {
        val client = requireClient()
        GlobalScope.launch {
            try {
                observer.onProgress("Starting recovery setup…")
                val result = client.setupRecovery().await<JsAny?>()
                val key = result?.toString() ?: ""
                if (key.isNotBlank()) {
                    observer.onDone(key)
                } else {
                    observer.onError("Recovery returned empty key")
                }
            } catch (e: Exception) {
                observer.onError(e.message ?: "Recovery error")
            }
        }
        return true
    }

    override suspend fun resetRecoveryKey(): Result<String> = try {
        val key = requireClient().resetRecoveryKey().await<JsAny?>()?.toString().orEmpty()
        if (key.isBlank()) {
            Result.failure(IllegalStateException("Recovery returned empty key"))
        } else {
            Result.success(key)
        }
    } catch (e: Exception) {
        Result.failure(e)
    }

    override fun observeRecoveryState(observer: MatrixPort.RecoveryStateObserver): ULong =
        requireClient().observeRecoveryState(
            jsCallback1 { stateValue: JsAny? ->
                val state = runCatching {
                    wasmJson.decodeFromJsonElement<MatrixPort.RecoveryState>(stateValue.toJsonElement())
                }.getOrNull() ?: return@jsCallback1
                observer.onUpdate(state)
            }
        ).toULong()

    override fun unobserveRecoveryState(subId: ULong) {
        requireClientOrNull()?.unobserveRecoveryState(subId.toDouble())
    }

    override fun observeBackupState(observer: MatrixPort.BackupStateObserver): ULong =
        requireClient().observeBackupState(
            jsCallback1 { stateValue: JsAny? ->
                val state = runCatching {
                    wasmJson.decodeFromJsonElement<MatrixPort.BackupState>(stateValue.toJsonElement())
                }.getOrNull() ?: return@jsCallback1
                observer.onUpdate(state)
            }
        ).toULong()

    override fun unobserveBackupState(subId: ULong) {
        requireClientOrNull()?.unobserveBackupState(subId.toDouble())
    }

    override suspend fun startQrLogin(
        deviceName: String?,
        observer: MatrixPort.QrLoginObserver,
    ): Unit = throw UnsupportedOperationException("QR login is not supported on web")

    override suspend fun submitQrLoginCheckCode(code: Int): Unit =
        throw UnsupportedOperationException("QR login is not supported on web")

    override fun cancelQrLogin(): Boolean = false

    override suspend fun startQrGrant(
        qrBytes: ByteArray,
        observer: MatrixPort.QrGrantObserver,
    ): Unit = throw UnsupportedOperationException("QR login is not supported on web")

    override suspend fun confirmQrGrant(): Unit =
        throw UnsupportedOperationException("QR login is not supported on web")

    override fun cancelQrGrant(): Boolean = false

    override suspend fun backupExistsOnServer(fetch: Boolean): Boolean =
        requireClient().backupExistsOnServer(fetch).awaitPlainBool()

    override suspend fun setKeyBackupEnabled(enabled: Boolean): Boolean =
        requireClient().setKeyBackupEnabled(enabled).awaitPlainBool()

    override fun observeSends(): Flow<SendUpdate> = callbackFlow {
        val f = requireClientOrNull() ?: run { close(); return@callbackFlow }
        val token = f.observeSends(
            jsCallback1 { updateValue: JsAny? ->
                val update = runCatching {
                    wasmJson.decodeFromJsonElement<SendUpdate>(updateValue.toJsonElement())
                }.getOrNull() ?: return@jsCallback1
                trySend(update)
            }
        )
        awaitClose { requireClientOrNull()?.unobserveSends(token) }
    }

    override suspend fun roomTags(roomId: String): Pair<Boolean, Boolean>? {
        val obj = requireClient().roomTags(roomId).await<JsAny?>()?.toJsonObject() ?: return null
        val ok = (obj["ok"] as? JsonPrimitive)?.booleanOrNull == true
        if (!ok) return null
        val value = obj["value"] as? JsonObject ?: return null
        val favourite = (value["is_favourite"] as? JsonPrimitive)?.booleanOrNull == true
        val lowPriority = (value["is_low_priority"] as? JsonPrimitive)?.booleanOrNull == true
        return favourite to lowPriority
    }

    override suspend fun setRoomFavourite(roomId: String, favourite: Boolean): Result<Unit> {
        val result = requireClient().setRoomFavourite(roomId, favourite).awaitResult()
        return unitResult(result.ok, "update room favourite", result.error)
    }

    override suspend fun setRoomLowPriority(roomId: String, lowPriority: Boolean): Result<Unit> {
        val result = requireClient().setRoomLowPriority(roomId, lowPriority).awaitResult()
        return unitResult(result.ok, "update room priority", result.error)
    }

    override suspend fun thumbnailToCache(
        info: AttachmentInfo,
        width: Int,
        height: Int,
        crop: Boolean,
        animated: Boolean,
        maxBytes: Long
    ): Result<String> = runCatching {
        val raw = requireClient()
            .thumbnailToCache(wasmJson.encodeToString(info), width.toDouble(), height.toDouble(), crop, animated)
            .await<JsAny?>()
            ?.toString()
            ?.takeIf { it.startsWith("data:") }
            ?: error("Thumbnail fetch failed")
        raw
    }

    override suspend fun observeConnection(observer: MatrixPort.ConnectionObserver): ULong {
        fun emit() {
            val connected = navigatorOnLine()

            observer.onConnectionChange(
                if (connected) {
                    MatrixPort.ConnectionState.Connected
                } else {
                    MatrixPort.ConnectionState.Disconnected
                }
            )
        }

        val onlineHandler: (Event) -> Unit = { emit() }
        val offlineHandler: (Event) -> Unit = { emit() }

        window.addEventListener("online", onlineHandler)
        window.addEventListener("offline", offlineHandler)

        val token = nextConnectionObserverToken++
        connectionObserverStops[token] = {
            window.removeEventListener("online", onlineHandler)
            window.removeEventListener("offline", offlineHandler)
        }

        emit()
        return token
    }

    override fun stopConnectionObserver(token: ULong) {
        connectionObserverStops.remove(token)?.invoke()
    }

    override suspend fun startVerificationInbox(observer: MatrixPort.VerificationInboxObserver): ULong =
        requireClient().startVerificationInbox(
            jsCallback1 { payload: JsAny? ->
                parseVerificationInboxPayload(payload)?.let { (flowId, fromUser, fromDevice) ->
                    observer.onRequest(flowId, fromUser, fromDevice)
                }
            },
            jsCallback1 { message: JsAny? ->
                observer.onError(message?.toString() ?: "Verification inbox error")
            }
        ).toULong()

    override fun stopVerificationInbox(token: ULong) {
        requireClientOrNull()?.unobserveVerificationInbox(token.toDouble())
    }

    override suspend fun retryByTxn(roomId: String, txnId: String): Boolean =
        runCatching {
            retryByTxnInterop(requireClient(), roomId, txnId).awaitBoolLike()
        }.getOrDefault(false)

    override suspend fun cancelByTxn(roomId: String, txnId: String): Boolean =
        runCatching {
            cancelByTxnInterop(requireClient(), roomId, txnId).awaitBoolLike()
        }.getOrDefault(false)

    override fun stopTypingObserver(token: ULong) {
        requireClientOrNull()?.unobserveTyping(token.toDouble())
    }

    override suspend fun paginateBack(roomId: String, count: Int): Result<Boolean> =
        requireClient().paginateBackwards(roomId, count.toDouble()).awaitBoolResult()

    override suspend fun paginateForward(roomId: String, count: Int): Result<Boolean> =
        requireClient().paginateForwards(roomId, count.toDouble()).awaitBoolResult()

    override suspend fun markRead(roomId: String, sendPublicReceipt: Boolean): Result<Unit> =
        requireClient().markRead(roomId, sendPublicReceipt).awaitUnitResult()

    override suspend fun markReadAt(roomId: String, eventId: String, sendPublicReceipt: Boolean): Result<Unit> =
        requireClient().markReadAt(roomId, eventId, sendPublicReceipt).awaitUnitResult()

    override suspend fun markThreadReadAt(
        roomId: String,
        threadRootEventId: String,
        eventId: String,
        sendPublicReceipt: Boolean,
    ): Result<Unit> = requireClient()
        .markThreadReadAt(roomId, threadRootEventId, eventId, sendPublicReceipt)
        .awaitUnitResult()

    override suspend fun setMarkUnread(roomId: String, unread: Boolean): Result<Unit> =
        requireClient().setMarkUnread(roomId, unread).awaitUnitResult()

    override suspend fun markFullyReadAt(roomId: String, eventId: String, sendPublicReceipt: Boolean): Result<Unit> =
        requireClient().markFullyReadAt(roomId, eventId, sendPublicReceipt).awaitUnitResult()

    override suspend fun markRoomSeenLatest(roomId: String, sendPublicReceipt: Boolean): Result<Boolean> =
        requireClient().markRoomSeenLatest(roomId, sendPublicReceipt).awaitBoolResult()

    override suspend fun react(
        roomId: String,
        eventId: String,
        key: String,
        shortcode: String?,
        threadRootEventId: String?,
    ): Result<Unit> =
        requireClient().react(roomId, eventId, key, shortcode, threadRootEventId).awaitUnitResult()

    override suspend fun reply(
        roomId: String,
        inReplyToEventId: String,
        body: String,
        formattedBody: String?
    ): Result<Unit> =
        requireClient().reply(roomId, inReplyToEventId, body, formattedBody).awaitUnitResult()

    override suspend fun replyTyped(
        roomId: String,
        inReplyToEventId: String,
        body: String,
        formattedBody: String?,
        sendType: MessageSendType,
    ): Result<Unit> = requireClient()
        .replyTyped(roomId, inReplyToEventId, body, formattedBody, sendType.name)
        .awaitUnitResult()

    override suspend fun edit(
        roomId: String,
        targetEventId: String,
        newBody: String,
        formattedBody: String?,
        isEmote: Boolean
    ): Result<Unit> =
        requireClient().edit(roomId, targetEventId, newBody, formattedBody, isEmote).awaitUnitResult()

    override suspend fun editCaption(
        roomId: String,
        targetEventId: String,
        caption: String?,
        formattedCaption: String?
    ): Result<Unit> =
        requireClient().editCaption(roomId, targetEventId, caption, formattedCaption).awaitUnitResult()

    override suspend fun editPoll(
        roomId: String,
        pollEventId: String,
        question: String,
        answers: List<String>,
        maxSelections: Int
    ): Result<Unit> =
        unitResult(
            requireClient().editPoll(
                roomId,
                pollEventId,
                question,
                answers.toJsArray(),
                "disclosed",
                maxSelections.coerceIn(1, answers.size).toDouble()
            ).awaitPlainBool(),
            "edit poll"
        )

    override suspend fun redact(roomId: String, eventId: String, reason: String?): Result<Unit> =
        requireClient().redact(roomId, eventId, reason).awaitUnitResult()

    override suspend fun getUserPowerLevel(roomId: String, userId: String): Long =
        requireClient()
            .getUserPowerLevel(roomId, userId)
            .await<JsAny?>()
            .toString()
            .toDoubleOrNull()
            ?.toLong()
            ?: 0L

    override suspend fun getPinnedEvents(roomId: String): List<String>? =
        decodeNullableStringList(requireClient().getPinnedEvents(roomId).awaitAny())

    override suspend fun setPinnedEvents(roomId: String, eventIds: List<String>): Result<Unit> =
        requireClient().setPinnedEvents(roomId, eventIds.toJsArray()).awaitUnitResult()

    override suspend fun observeTyping(roomId: String, onUpdate: (List<String>) -> Unit): ULong =
        requireClient().observeTyping(
            roomId,
            jsCallback1 { users: JsAny? ->
                val parsed = runCatching {
                    wasmJson.decodeFromJsonElement<List<String>>(users.toJsonElement())
                }.getOrDefault(emptyList())
                onUpdate(parsed)
            }
        ).toULong()

    override suspend fun startSupervisedSync(observer: MatrixPort.SyncObserver) {
        client?.startSupervisedSync(
            jsCallback1 { stateValue: JsAny? ->
                val state = runCatching {
                    wasmJson.decodeFromJsonElement<MatrixPort.SyncStatus>(stateValue.toJsonElement())
                }.getOrElse {
                    MatrixPort.SyncStatus(MatrixPort.SyncPhase.Error, it.message)
                }
                observer.onState(state)
            }
        )
    }

    override suspend fun listMyDevices(): List<DeviceSummary> =
        decodeValueOrNull(requireClient().listMyDevices().awaitAny(), "listMyDevices") ?: emptyList()

    override suspend fun listDevicesOf(userId: String): List<DeviceSummary> =
        decodeValueOrNull(requireClient().listDevicesFor(userId).awaitAny(), "listDevicesFor") ?: emptyList()

    override suspend fun renameOwnDevice(name: String): Result<Unit> = runCatching {
        val ok = requireClient().renameOwnDevice(name).awaitPlainBool()
        if (!ok) error("Device rename failed")
    }

    override fun isForegrounded(): Boolean = isInForeground

    override fun enterForeground() {
        isInForeground = true
    }

    override fun enterBackground() {
        isInForeground = false
    }

    override fun resumeActiveUi() {
        // Does not have the same lifecycle concerns as Android bubbles
        enterForeground()
    }

    override suspend fun logout(): Boolean {
        val f = requireClientOrNull() ?: return false
        return f.logout().awaitUnitResult().isSuccess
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
        val bytes = retrieveWebBlob(path) ?: throw Exception("Blob not found for path: $path")
        clearWebBlob(path)
        // Hack: need to switch to a single fn for all platforms later
        val result = requireClient().sendAttachmentBytes(
            roomId,
            filename ?: path,
            mime,
            bytes.toJsUint8Array(),
            caption,
            formattedCaption,
            replyToEventId,
            threadRootEventId,
            optionalMillisToJs(voiceDurationMs?.toDouble()),
            voiceWaveform?.map { it.toDouble() }?.toJsArray(),
            isVoice,
        ).awaitUnitResult()
        return result.isSuccess
    }

    override suspend fun sendStickerFromPath(
        roomId: String,
        path: String,
        mime: String,
        body: String,
        filename: String?,
        onProgress: ((Long, Long?) -> Unit)?
    ): Boolean {
        if (!mime.startsWith("image/") && !isTgsSticker(mime)) return false
        val bytes = stickerBytesFromWebPath(path) ?: return false
        clearWebBlob(path)
        val total = bytes.size.toLong()
        onProgress?.invoke(0L, total)
        val mxc = uploadBytes(bytes, mime).getOrNull() ?: return false
        onProgress?.invoke(total, total)
        val infoJson = JsonObject(
            mapOf(
                "mimetype" to JsonPrimitive(mime),
                "size" to JsonPrimitive(bytes.size)
            )
        ).toString()
        return sendStickerMxc(roomId, mxc, body, infoJson, threadRootEventId = null)
    }


    override suspend fun downloadAttachmentToCache(
        info: AttachmentInfo,
        filenameHint: String?,
        onProgress: ((Long, Long?) -> Unit)?
    ): Result<String> = runCatching {
        requireClient()
            .downloadAttachmentToCacheFile(wasmJson.encodeToString(info), filenameHint)
            .awaitStringValue()
            ?: error("Attachment download failed")
    }

    override suspend fun downloadStickerToCache(
        info: StickerInfo,
        filenameHint: String?
    ): Result<String> = runCatching {
        requireClient()
            .getMediaContent(wasmJson.encodeToString(info), false)
            .awaitDataUri()
            ?: error("Sticker download failed")
    }

    override suspend fun searchRoom(
        roomId: String,
        query: String,
        limit: Int,
        offset: Int?
    ): SearchPage = decodeValueOrNull(
        requireClient().searchRoom(roomId, query, limit.toDouble(), offset?.toDouble()).awaitAny(),
        "searchRoom"
    ) ?: SearchPage(emptyList(), null)

    override suspend fun recoverWithKey(recoveryKey: String): Result<Unit> = runCatching {
        val ok = requireClient().recoverWithKey(recoveryKey).awaitPlainBool()
        if (!ok) error("Recovery failed")
    }

    override suspend fun observeReceipts(roomId: String, observer: ReceiptsObserver): ULong =
        requireClient().observeReceipts(roomId, jsCallback0 { observer.onChanged() }).toULong()

    override fun stopReceiptsObserver(token: ULong) {
        requireClientOrNull()?.unobserveReceipts(token.toDouble())
    }

    override suspend fun dmPeerUserId(roomId: String): String? =
        requireClient().dmPeerUserId(roomId).awaitStringValue()

    override suspend fun isEventReadBy(roomId: String, eventId: String, userId: String): Boolean =
        requireClient().isEventReadBy(roomId, eventId, userId).awaitBool()

    override suspend fun startCallInbox(observer: MatrixPort.CallObserver): ULong =
        requireClient().startCallInbox(
            jsCallback1 { payload: JsAny? ->
                val invite = decodeValueOrNull<CallInvite>(payload, "startCallInbox")
                    ?: return@jsCallback1
                observer.onInvite(invite)
            }
        ).toULong()

    override fun stopCallInbox(token: ULong) {
        requireClientOrNull()?.stopCallInbox(token.toDouble())
    }

    override suspend fun observeRoomCallState(roomId: String, observer: MatrixPort.RoomCallStateObserver): ULong =
        requireClient().observeRoomCallState(
            roomId,
            jsCallback1 { payload: JsAny? ->
                val state = decodeValueOrNull<RoomCallState>(payload, "observeRoomCallState")
                    ?: return@jsCallback1
                observer.onUpdate(state)
            }
        ).toULong()

    override fun unobserveRoomCallState(token: ULong) {
        requireClientOrNull()?.unobserveRoomCallState(token.toDouble())
    }

    override suspend fun roomInfoSnapshot(roomId: String): RoomInfoSnapshot? =
        requireClient().roomInfoSnapshot(roomId).awaitValue("roomInfoSnapshot")

    override suspend fun observeRoomInfo(roomId: String, observer: MatrixPort.RoomInfoObserver): ULong =
        requireClient().observeRoomInfo(
            roomId,
            jsCallback1 { payload: JsAny? ->
                val snapshot = decodeValueOrNull<RoomInfoSnapshot>(payload, "observeRoomInfo")
                    ?: return@jsCallback1
                observer.onUpdate(snapshot)
            }
        ).toULong()

    override fun unobserveRoomInfo(token: ULong) {
        requireClientOrNull()?.unobserveRoomInfo(token.toDouble())
    }

    override suspend fun roomMembership(roomId: String): RoomListMembership? =
        requireClient().roomMembership(roomId).awaitValue("roomMembership")

    override suspend fun observeRoomMembership(roomId: String, observer: MatrixPort.RoomMembershipObserver): ULong =
        requireClient().observeRoomMembership(
            roomId,
            jsCallback1 { payload: JsAny? ->
                observer.onChange(
                    decodeValueOrNull<RoomListMembership>(payload, "observeRoomMembership")
                )
            }
        ).toULong()

    override fun unobserveRoomMembership(token: ULong) {
        requireClientOrNull()?.unobserveRoomMembership(token.toDouble())
    }

    override suspend fun observeCallDecline(roomId: String, notificationEventId: String, observer: MatrixPort.CallDeclineObserver): ULong =
        requireClient().observeCallDecline(
            roomId,
            notificationEventId,
            jsCallback1 { payload: JsAny? ->
                val decliner = payload?.toString() ?: return@jsCallback1
                observer.onDecline(decliner)
            }
        ).toULong()

    override fun unobserveCallDecline(token: ULong) {
        requireClientOrNull()?.unobserveCallDecline(token.toDouble())
    }

    override suspend fun registerUnifiedPush(
        appId: String,
        pushKey: String,
        gatewayUrl: String,
        deviceName: String,
        lang: String,
        profileTag: String?
    ): Boolean = false

    override suspend fun unregisterUnifiedPush(appId: String, pushKey: String): Boolean = false

    override suspend fun roomUnreadStats(roomId: String): UnreadStats? =
        requireClient().roomUnreadStats(roomId).awaitValue("roomUnreadStats")

    override suspend fun fullyReadEventId(roomId: String): String? =
        requireClient().fullyReadEventId(roomId).awaitAny().toJsonPrimitive()?.contentOrNull

    override suspend fun ownLastRead(roomId: String): Pair<String?, Long?> =
        decodeOwnLastRead(requireClient().ownLastRead(roomId).awaitAny())

    override suspend fun ownThreadLastRead(roomId: String, threadId: String): Pair<String?, Long?> =
        decodeOwnLastRead(requireClient().ownThreadLastRead(roomId, threadId).awaitAny())

    override suspend fun observeOwnReceipt(roomId: String, observer: ReceiptsObserver): ULong =
        requireClient().observeOwnReceipt(roomId, jsCallback0 { observer.onChanged() }).toULong()

    override suspend fun observeRoomList(observer: MatrixPort.RoomListObserver): ULong {
        val token = requireClient().observeRoomList(
            jsCallback1 { itemsValue: JsAny? ->
                val raw = runCatching { itemsValue.toJsonArray() }.getOrElse {
                    JsonArray(emptyList())
                }
                val items = runCatching {
                    wasmJson.decodeFromJsonElement<List<RoomListEntry>>(raw)
                }.getOrDefault(emptyList())
                observer.onReset(items)
            },
            jsCallback1 { itemValue: JsAny? ->
                val item = runCatching {
                    wasmJson.decodeFromJsonElement<RoomListEntry>(itemValue.toJsonElement())
                }.getOrNull()
                if (item != null) {
                    observer.onUpdate(item)
                }
            }
        )
        return token.toULong()
    }

    override fun unobserveRoomList(token: ULong) {
        requireClientOrNull()?.unobserveRoomList(token.toDouble())
    }

    override suspend fun fetchNotification(roomId: String, eventId: String): RenderedNotification? =
        decodeValueOrNull(
            requireClient().fetchNotification(roomId, eventId).awaitAny(),
            "fetchNotification"
        )

    override suspend fun fetchNotificationsSince(
        sinceMs: Long,
        maxRooms: Int,
        maxEvents: Int
    ): List<RenderedNotification> =
        decodeValueOrNull(
            requireClient().fetchNotificationsSince(sinceMs.toDouble(), maxRooms.toDouble(), maxEvents.toDouble()).awaitAny(),
            "fetchNotificationsSince"
        ) ?: emptyList()

    override suspend fun roomListSetUnreadOnly(token: ULong, unreadOnly: Boolean): Boolean =
        requireClient().roomListSetUnreadOnly(token.toDouble(), unreadOnly)

    override suspend fun roomListUpdateVisibleRange(token: ULong, range: List<Int>, threshold: Int): Result<Unit> =
        requireClient().roomListUpdateVisibleRange(token.toDouble(), range.map { it.toDouble() }.toJsArray(), threshold.toDouble())
            .toUnitResult("roomListUpdateVisibleRange")

    override suspend fun subscribeToVisibleRooms(roomIds: List<String>): Result<Unit> =
        requireClientOrNull()?.subscribeRooms(roomIds.toJsArray())?.toUnitResult("subscribeRooms")
            ?: Result.failure(IllegalStateException("subscribeRooms: client not available"))

    override suspend fun loginSsoLoopback(openUrl: (String) -> Boolean, deviceName: String?): Result<Unit> {
        return Result.failure(UnsupportedOperationException("SSO not supported on web"))
    }

    override suspend fun loginOauthLoopback(
        openUrl: (String) -> Boolean,
        deviceName: String?
    ): Result<Unit> {
        return when (loginOauth(openUrl, deviceName)) {
            MatrixPort.OauthLoginResult.Completed -> Result.success(Unit)
            MatrixPort.OauthLoginResult.RedirectStarted -> Result.success(Unit)
            is MatrixPort.OauthLoginResult.Failed -> Result.failure(Exception("OAuth failed"))
        }
    }

    override suspend fun loginOauth(
        openUrl: (String) -> Boolean,
        deviceName: String?
    ): MatrixPort.OauthLoginResult {
        val redirectUri = URL(".", document.baseURI).href

        return try {
            val result = requireClient()
                .loginOauthBrowser(redirectUri, deviceName)
                .await<JsAny?>()

            val obj = result?.toJsonObject()
                ?: return MatrixPort.OauthLoginResult.Failed("OAuth start failed")

            val ok = (obj["ok"] as? JsonPrimitive)?.booleanOrNull == true
            val url = (obj["url"] as? JsonPrimitive)?.contentOrNull
            val error = (obj["error"] as? JsonPrimitive)?.contentOrNull

            if (!ok || url.isNullOrBlank()) {
                return MatrixPort.OauthLoginResult.Failed(error ?: "OAuth start failed")
            }

            val redirectOrigin = URL(".", document.baseURI).origin
            val callbackHref = openOAuthPopup(url, redirectOrigin)
                .await<JsAny?>()
                ?.toString()

            if (callbackHref.isNullOrBlank()) {
                return MatrixPort.OauthLoginResult.Failed("OAuth popup closed or blocked")
            }

            val finishResult = requireClient()
                .finishLoginFromRedirect(callbackHref, "", null)
                .await<JsAny?>()
                ?.toJsonObject()

            val finishOk = (finishResult?.get("ok") as? JsonPrimitive)?.booleanOrNull == true
            val finishError = (finishResult?.get("error") as? JsonPrimitive)?.contentOrNull

            if (finishOk) {
                MatrixPort.OauthLoginResult.Completed
            } else {
                MatrixPort.OauthLoginResult.Failed(finishError ?: "OAuth finish failed")
            }
        } catch (e: Exception) {
            MatrixPort.OauthLoginResult.Failed(e.message)
        }
    }

    override suspend fun maybeFinishOauthRedirect(): Boolean = false

    override suspend fun homeserverLoginDetails(): HomeserverLoginDetails =
        wasmJson.decodeFromJsonElement(
            requireClient()
                .homeserverLoginDetails()
                .await<JsAny?>()
                .toJsonElement()
        )

    @OptIn(ExperimentalTime::class)
    override suspend fun probeHomeserver(hs: String, proxyUrl: String?): HomeserverLoginDetails {
        val port = WebStubMatrixPort()
        try {
            port.init(hs, "$PROBE_ACCOUNT_PREFIX${Clock.System.now().toEpochMilliseconds()}", proxyUrl)
            return port.homeserverLoginDetails()
        } finally {
            runCatching { port.release() }
        }
    }

    override suspend fun searchUsers(term: String, limit: Int): List<DirectoryUser> =
        decodeValueOrNull(requireClient().searchUsers(term, limit.toDouble()).await<JsAny?>(), "searchUsers") ?: emptyList()

    override suspend fun getUserProfile(userId: String): DirectoryUser? =
        decodeValueOrNull(requireClient().getUserProfile(userId).await<JsAny?>(), "getUserProfile")

    override suspend fun mutualRooms(userId: String): MutualRooms? =
        requireClient().mutualRooms(userId).awaitValue("mutualRooms")

    override suspend fun publicRooms(
        server: String?,
        search: String?,
        limit: Int,
        since: String?,
        roomTypeFilter: PublicRoomTypeFilter?
    ): PublicRoomsPage =
        wasmJson.decodeFromJsonElement(
            requireClient().publicRooms(server, search, limit.toDouble(), since, roomTypeFilter?.wireValue)
                .await<JsAny?>().toJsonElement()
        )

    override suspend fun joinByIdOrAlias(idOrAlias: String, via: List<String>): Result<Unit> {
        return try {
            val client = requireClient()
            if (via.isEmpty()) {
                client.joinByIdOrAlias(idOrAlias).await<JsAny?>()
            } else {
                client.joinByIdOrAlias(idOrAlias, via.toJsArray()).await<JsAny?>()
            }
            Result.success(Unit)
        } catch (e: Exception) {
            Result.failure(IllegalStateException("Failed to join room $idOrAlias", e))
        }
    }

    override suspend fun ensureDm(userId: String): String? =
        requireClient().ensureDm(userId).awaitStringValue()

    override suspend fun ensureDmIfAllowed(roomId: String, userId: String): String? =
        requireClient().ensureDmIfAllowed(roomId, userId).awaitStringValue()

    override suspend fun resolveRoomId(idOrAlias: String): String? =
        requireClient().resolveRoomId(idOrAlias).awaitStringValue()

    override suspend fun listInvited(): List<RoomProfile> =
        requireClient().listInvited().awaitValue<List<RoomProfile>>("listInvited") ?: emptyList()

    override suspend fun roomInviter(roomId: String): String? =
        requireClient().roomInviter(roomId).await<JsAny?>().toString().takeIf { it != "null" && it.isNotBlank() }

    override suspend fun acceptInvite(roomId: String): Result<Unit> =
        requireClient().acceptInvite(roomId).awaitUnitResult()

    override suspend fun leaveRoom(roomId: String): Result<Unit> {
        val result = requireClient().leaveRoom(roomId).awaitResult()
        return unitResult(result.ok, "leave room", result.error)
    }

    override suspend fun declineCall(roomId: String, notificationEventId: String): Result<Unit> {
        val result = requireClient().declineCall(roomId, notificationEventId).awaitResult()
        return unitResult(result.ok, "decline call", result.error)
    }

    override suspend fun createRoom(
        name: String?,
        topic: String?,
        invitees: List<String>,
        isPublic: Boolean,
        roomAlias: String?
    ): String? = requireClient().createRoom(
        name,
        topic,
        invitees.toJsArray(),
        isPublic,
        roomAlias
    ).awaitString()

    override suspend fun setRoomName(roomId: String, name: String): Result<Unit> {
        val result = requireClient().setRoomName(roomId, name).awaitResult()
        return unitResult(result.ok, "set room name", result.error)
    }

    override suspend fun setRoomTopic(
        roomId: String,
        topic: String,
        formattedTopic: String?
    ): Result<Unit> {
        val result = requireClient().setRoomTopic(roomId, topic, formattedTopic).awaitResult()
        return unitResult(result.ok, "set room topic", result.error)
    }

    override suspend fun setRoomDisplayName(roomId: String, name: String): Result<Unit> {
        val result = requireClient().setRoomDisplayName(roomId, name).awaitResult()
        return unitResult(result.ok, "set room display name", result.error)
    }

    override suspend fun roomProfile(roomId: String): RoomProfile? =
        decodeValueOrNull(
            requireClient().roomProfile(roomId).awaitAny(),
            "roomProfile"
        )

    override suspend fun roomActionState(roomId: String): RoomActionState? =
        decodeValueOrNull(
            requireClient().roomActionState(roomId).awaitAny(),
            "roomActionState"
        )

    override suspend fun memberActionState(roomId: String, userId: String): MemberActionState? =
        decodeValueOrNull(
            requireClient().memberActionState(roomId, userId).awaitAny(),
            "memberActionState"
        )

    override suspend fun messageActionState(roomId: String, eventId: String, senderUserId: String): MessageActionState? =
        decodeValueOrNull(
            requireClient().messageActionState(roomId, eventId, senderUserId).awaitAny(),
            "messageActionState"
        )

    override suspend fun roomNotificationMode(roomId: String): RoomNotificationMode? {
        val name = requireClient().roomNotificationMode(roomId).awaitStringValue() ?: return null
        return runCatching { enumValueOf<RoomNotificationMode>(name) }.getOrNull()
    }

    override suspend fun userDefinedRoomNotificationMode(roomId: String): RoomNotificationMode? {
        val name = requireClient().userDefinedRoomNotificationMode(roomId).awaitStringValue()
            ?: return null
        return runCatching { enumValueOf<RoomNotificationMode>(name) }.getOrNull()
    }

    override suspend fun setRoomNotificationMode(
        roomId: String,
        mode: RoomNotificationMode
    ): Result<Unit> = unitResult(
        requireClient()
            .setRoomNotificationMode(roomId, mode.name)
            .awaitPlainBool(),
        "set room notification mode"
    )

    override suspend fun isPushRuleEnabled(kind: PushRuleKind, ruleId: String): Result<Boolean> {
            return requireClient().isPushRuleEnabled(kind.name, ruleId).awaitBoolResult()
    }

    override suspend fun setPushRuleEnabled(
        kind: PushRuleKind,
        ruleId: String,
        enabled: Boolean
    ): Result<Unit> = unitResult(
        requireClient().setPushRuleEnabled(kind.name, ruleId, enabled).awaitBool(),
        "set push rule enabled"
    )

    override suspend fun pushRules(): Result<List<PushRuleInfo>> {
        val rules = requireClient().pushRules().awaitValue<List<PushRuleInfo>>("pushRules")
            ?: return Result.failure(Exception("Failed to load push rules"))
        return Result.success(rules)
    }

    override suspend fun getNotificationKeywords(): List<String> =
        decodeNullableStringList(requireClient().getNotificationKeywords().awaitAny()).orEmpty()

    override suspend fun addNotificationKeyword(keyword: String): Result<Unit> =
        requireClient().addNotificationKeyword(keyword).awaitUnitResult()

    override suspend fun removeNotificationKeyword(keyword: String): Result<Unit> =
        requireClient().removeNotificationKeyword(keyword).awaitUnitResult()

    override suspend fun eventAtTimestamp(roomId: String, tsMs: Long, backward: Boolean): String? =
        requireClient().eventAtTimestamp(roomId, tsMs.toDouble(), backward).awaitValue("eventAtTimestamp")

    override suspend fun isReactionNotificationsEnabled(): Result<Boolean> =
        requireClient().isReactionNotificationsEnabled().awaitBoolResult()

    override suspend fun setReactionNotificationsEnabled(
        enabled: Boolean,
    ): Result<Unit> = unitResult(
        requireClient().setReactionNotificationsEnabled(enabled).awaitBool(),
        "setReactionNotificationsEnabled"
    )

    override suspend fun setEventNotificationsEnabled(
        ruleId: String,
        eventType: String,
        enabled: Boolean,
    ): Result<Unit> = unitResult(
        requireClient().setEventNotificationsEnabled(ruleId, eventType, enabled).awaitBool(),
        "setEventNotificationsEnabled"
    )

    override suspend fun getDefaultRoomNotificationMode(
        isEncrypted: Boolean,
        isOneToOne: Boolean
    ): Result<RoomNotificationMode> {
        val name = requireClient().getDefaultRoomNotificationMode(isEncrypted, isOneToOne).awaitStringValue()
        return name?.let { runCatching { enumValueOf<RoomNotificationMode>(it) } }
            ?: Result.failure(IllegalStateException("No default mode returned"))
    }

    override suspend fun setDefaultRoomNotificationMode(
        isEncrypted: Boolean,
        isOneToOne: Boolean,
        mode: RoomNotificationMode
    ): Result<Unit> = unitResult(
        requireClient().setDefaultRoomNotificationMode(isEncrypted, isOneToOne, mode.name).awaitBool(),
        "set default room notification mode"
    )

    override suspend fun listMembers(roomId: String): List<MemberSummary> =
        requireClient().listMembers(roomId).awaitValue<List<MemberSummary>>("listMembers") ?: emptyList()

    override suspend fun listBannedMembers(roomId: String): List<MemberSummary> =
        requireClient().listBannedMembers(roomId).awaitValue<List<MemberSummary>>("listBannedMembers") ?: emptyList()

    override suspend fun reactions(roomId: String, eventId: String): List<ReactionSummary> =
        decodeValueOrNull<List<ReactionSummary>>(
            requireClient().reactionsForEvent(roomId, eventId).awaitAny(), "reactions"
        ) ?: emptyList()

    override suspend fun reactionsBatch(
        roomId: String,
        eventIds: List<String>
    ): Map<String, List<ReactionSummary>> =
        decodeValueOrNull<Map<String, List<ReactionSummary>>>(
            requireClient().reactionsBatch(roomId, eventIds.toJsArray()).awaitAny(), "reactionsBatch"
        ) ?: emptyMap()

    override suspend fun sendThreadText(
        roomId: String,
        rootEventId: String,
        body: String,
        replyToEventId: String?,
        formattedBody: String?
    ): Result<Unit> =
        requireClient().sendThreadText(
            roomId,
            rootEventId,
            body,
            replyToEventId,
            formattedBody
        ).awaitUnitResult()

    override suspend fun sendThreadTextTyped(
        roomId: String,
        rootEventId: String,
        body: String,
        replyToEventId: String?,
        formattedBody: String?,
        sendType: MessageSendType,
    ): Result<Unit> = requireClient()
        .sendThreadTextTyped(
            roomId,
            rootEventId,
            body,
            replyToEventId,
            formattedBody,
            sendType.name,
        ).awaitUnitResult()

    override suspend fun threadSummary(
        roomId: String,
        rootEventId: String,
        perPage: Int,
        maxPages: Int
    ): ThreadSummary =
        requireClient().threadSummary(roomId, rootEventId, perPage.toDouble(), maxPages.toDouble())
            .awaitValue<ThreadSummary>("threadSummary")
            ?: ThreadSummary(rootEventId, roomId, 0, null)

    override suspend fun threadUnreadCounts(roomId: String): Result<List<ThreadUnreadCount>> =
        runCatching {
            requireClient().threadUnreadCounts(roomId)
                .awaitValue<List<ThreadUnreadCount>>("threadUnreadCounts")
                ?: error("threadUnreadCounts failed")
        }

    override suspend fun paginateThread(
        roomId: String,
        rootEventId: String,
        count: Int
    ): Result<Boolean> =
        requireClient().paginateThread(roomId, rootEventId, count.toDouble()).awaitBoolResult()

    override suspend fun isSpace(roomId: String): Boolean =
        mySpaces().any { it.roomId == roomId }

    override suspend fun mySpaces(): List<SpaceInfo> =
        wasmJson.decodeFromJsonElement(requireClient().mySpaces().await<JsAny?>().toJsonElement())

    override suspend fun roomParentSpaces(roomId: String): List<SpaceParentInfo> =
        wasmJson.decodeFromJsonElement(
            requireClient().roomParentSpaces(roomId).await<JsAny?>().toJsonElement()
        )

    override suspend fun spaceUnreadCounts(): List<SpaceUnread> =
        wasmJson.decodeFromJsonElement(
            requireClient().spaceUnreadCounts().await<JsAny?>().toJsonElement()
        )

    override suspend fun createSpace(
        name: String,
        topic: String?,
        isPublic: Boolean,
        invitees: List<String>
    ): String? =
        requireClient().createSpace(name, topic, isPublic, invitees.toJsArray()).awaitString()

    override suspend fun spaceAddChild(
        spaceId: String,
        childRoomId: String,
        order: String?,
        suggested: Boolean?
    ): Result<Unit> = requireClient().spaceAddChild(spaceId, childRoomId, order, suggested).awaitUnitResult()

    override suspend fun spaceRemoveChild(spaceId: String, childRoomId: String): Result<Unit> =
        requireClient().spaceRemoveChild(spaceId, childRoomId).awaitUnitResult()

    override suspend fun spaceHierarchy(
        spaceId: String,
        from: String?,
        limit: Int,
        maxDepth: Int?,
        suggestedOnly: Boolean
    ): SpaceHierarchyPage? =
        requireClient().spaceHierarchy(spaceId, from, limit.toDouble(), maxDepth?.toDouble(), suggestedOnly)
            .awaitValue<SpaceHierarchyPage>("spaceHierarchy")

    override suspend fun spaceInviteUser(spaceId: String, userId: String): Result<Unit> {
        val result = requireClient().spaceInviteUser(spaceId, userId).awaitResult()
        return unitResult(result.ok, "invite user", result.error)
    }

    override suspend fun listSections(): List<SpaceSection> =
        runCatching {
            wasmJson.decodeFromJsonElement<List<SpaceSection>>(
                requireClient().listSections().await<JsAny?>().toJsonElement()
            )
        }.getOrDefault(emptyList())

    override suspend fun createSection(name: String, spaceId: String): SpaceSection? =
        runCatching {
            wasmJson.decodeFromJsonElement<SpaceSection>(
                requireClient().createSection(name, spaceId).await<JsAny?>().toJsonElement()
            )
        }.getOrNull()?.takeIf { it.tag.isNotEmpty() }

    override suspend fun renameSection(tag: String, name: String): Result<Unit> {
        val result = requireClient().renameSection(tag, name).awaitResult()
        return unitResult(result.ok, "rename section", result.error)
    }

    override suspend fun deleteSection(tag: String): Result<Unit> {
        val result = requireClient().deleteSection(tag).awaitResult()
        return unitResult(result.ok, "delete section", result.error)
    }

    override suspend fun moveSection(tag: String, index: Int): Result<Unit> {
        val result = requireClient().moveSection(tag, index.toDouble()).awaitResult()
        return unitResult(result.ok, "move section", result.error)
    }

    override suspend fun setRoomSection(roomId: String, tag: String?): Result<Unit> {
        val result = requireClient().setRoomSection(roomId, tag).awaitResult()
        return unitResult(result.ok, "move room into section", result.error)
    }

    override suspend fun setPresence(presence: Presence, status: String?): Result<Unit> {
        val result = requireClient().setPresence(presence.name, status).awaitResult()
        return unitResult(result.ok, "set presence", result.error)
    }

    override suspend fun ownProfile(): OwnProfile? =
        requireClient().ownProfile().awaitValue<OwnProfile>("ownProfile")

    override suspend fun setDisplayName(name: String?): Result<Unit> {
        val result = requireClient().setDisplayName(name).awaitResult()
        return unitResult(result.ok, "set display name", result.error)
    }

    override suspend fun changePassword(
        currentPassword: String,
        newPassword: String,
        logoutDevices: Boolean,
    ): Result<ChangePasswordOutcome> {
        val obj = requireClient()
            .changePassword(currentPassword, newPassword, logoutDevices)
            .await<JsAny?>()
            ?.toJsonObject()
            ?: return Result.failure(Exception("change password returned no response"))

        if ((obj["ok"] as? JsonPrimitive)?.booleanOrNull != true) {
            val error = (obj["error"] as? JsonPrimitive)?.contentOrNull
            return Result.failure(ffiException(error ?: "Unknown error"))
        }

        val value = obj["value"] ?: return Result.failure(Exception("Missing value"))
        return Result.success(wasmJson.decodeFromJsonElement<ChangePasswordOutcome>(value))
    }

    override suspend fun setUserStatus(emoji: String, text: String): Result<Unit> {
        val result = requireClient().setUserStatus(emoji, text).awaitResult()
        return unitResult(result.ok, "set user status", result.error)
    }

    override suspend fun clearUserStatus(): Result<Unit> {
        val result = requireClient().clearUserStatus().awaitResult()
        return unitResult(result.ok, "clear user status", result.error)
    }

    override suspend fun setUserCall(joinedTsMs: Long?): Result<Unit> {
        val result = requireClient().setUserCall(optionalMillisToJs(joinedTsMs?.toDouble())).awaitResult()
        return unitResult(result.ok, "set user call", result.error)
    }

    override suspend fun clearUserCall(): Result<Unit> {
        val result = requireClient().clearUserCall().awaitResult()
        return unitResult(result.ok, "clear user call", result.error)
    }

    override suspend fun fetchRoomHeroes(roomIds: List<String>): Result<Map<String, List<RoomHero>>> {
        val value = requireClient().fetchRoomHeroes(roomIds.toJsArray()).awaitValue<Map<String, List<RoomHero>>>("fetchRoomHeroes")
            ?: return Result.failure(Exception("Failed to load room heroes"))
        return Result.success(value)
    }

    override suspend fun setAvatarFromPath(path: String, mime: String): Result<String> {
        val bytes = retrieveWebBlob(path)
            ?: return Result.failure(IllegalStateException("image no longer available"))
        return requireClient()
            .setAvatarBytes(bytes.toJsUint8Array(), mime)
            .awaitStringResult()
    }

    override suspend fun setProfileBannerFromPath(path: String, mime: String): Result<String> {
        val bytes = retrieveWebBlob(path)
            ?: return Result.failure(IllegalStateException("image no longer available"))
        return requireClient()
            .setProfileBannerBytes(bytes.toJsUint8Array(), mime)
            .awaitStringResult()
    }

    override suspend fun setAvatarFromMxc(mxc: String): Result<Unit> =
        requireClient().setAvatarFromMxc(mxc).awaitUnitResult()

    override suspend fun uploadBytes(bytes: ByteArray, mime: String): Result<String> {
        return requireClient()
            .uploadBytes(bytes.toJsUint8Array(), mime)
            .awaitStringResult()
    }

    override suspend fun uploadImageFromPath(path: String, mime: String): Result<String> {
        // Picked files are staged as blobs rather than written to disk, so the
        // bytes come from that cache instead of a path.
        val bytes = retrieveWebBlob(path)
            ?: return Result.failure(IllegalStateException("image no longer available"))
        return uploadBytes(bytes, mime)
    }

    override suspend fun removeAvatar(): Result<Unit> {
        val result = requireClient().removeAvatar().awaitResult()
        return unitResult(result.ok, "remove avatar", result.error)
    }

    override suspend fun setRoomAvatarFromPath(
        roomId: String,
        path: String,
        mime: String
    ): Result<String> {
        val bytes = retrieveWebBlob(path)
            ?: return Result.failure(IllegalStateException("image no longer available"))
        return requireClient()
            .setRoomAvatarBytes(roomId, bytes.toJsUint8Array(), mime)
            .awaitStringResult()
    }

    override suspend fun setRoomAvatarFromMxc(roomId: String, mxc: String): Result<Unit> =
        requireClient().setRoomAvatarFromMxc(roomId, mxc).awaitUnitResult()

    override suspend fun upgradeRoom(roomId: String, newVersion: String): Result<String> =
        requireClient().upgradeRoom(roomId, newVersion).awaitStringResult()

    override suspend fun removeRoomAvatar(roomId: String): Result<Unit> {
        val result = requireClient().removeRoomAvatar(roomId).awaitResult()
        return unitResult(result.ok, "remove room avatar", result.error)
    }

    override suspend fun canSetProfileFields(): Boolean =
        requireClient().canSetProfileFields().awaitBool()

    override suspend fun ownProfileFields(): List<ProfileField> =
        requireClient().ownProfileFields().awaitValue("ownProfileFields") ?: emptyList()

    override suspend fun profileCard(userId: String): ProfileCard? =
        requireClient().profileCard(userId).awaitValue("profileCard")

    override suspend fun setProfileField(name: String, value: String): Result<Unit> {
        val result = requireClient().setProfileField(name, value).awaitResult()
        return unitResult(result.ok, "set profile field", result.error)
    }

    override suspend fun deleteProfileField(name: String): Result<Unit> {
        val result = requireClient().deleteProfileField(name).awaitResult()
        return unitResult(result.ok, "delete profile field", result.error)
    }

    override suspend fun applySyncPresence(presence: Presence) {
        requireClient().applySyncPresence(presence.name).await()
    }

    override suspend fun mediaPreviewConfig(): MediaPreviewMode? =
        requireClient().mediaPreviewConfig().awaitValue<MediaPreviewMode>("mediaPreviewConfig")

    override suspend fun setMediaPreviewConfig(previews: MediaPreviewMode): Result<Unit> {
        val result = requireClient()
            .setMediaPreviewConfig(previews.name)
            .awaitResult()
        return unitResult(result.ok, "set media preview config", result.error)
    }

    override suspend fun inviteBlocked(): Boolean? =
        requireClient().inviteBlocked().awaitValue("inviteBlocked")

    override suspend fun accountData(eventType: String): String? =
        requireClient().accountData(eventType).awaitStringValue()

    override suspend fun setAccountData(eventType: String, contentJson: String): Result<Unit> =
        requireClient().setAccountData(eventType, contentJson).awaitUnitResult()

    override suspend fun setInviteBlocked(blocked: Boolean): Result<Unit> {
        val result = requireClient().setInviteBlocked(blocked).awaitResult()
        return unitResult(result.ok, "set invite blocked", result.error)
    }

    override suspend fun getPresence(userId: String): Pair<Presence, String?>? =
        requireClient().getPresence(userId).awaitValue<PresenceInfo>("getPresence")
            ?.let { it.presence to it.statusMsg }

    override suspend fun ignoreUser(userId: String): Result<Unit> {
        val result = requireClient().ignoreUser(userId).awaitResult()
        return unitResult(result.ok, "ignore user", result.error)
    }

    override suspend fun unignoreUser(userId: String): Result<Unit> {
        val result = requireClient().unignoreUser(userId).awaitResult()
        return unitResult(result.ok, "unignore user", result.error)
    }

    override suspend fun ignoredUsers(): List<String> =
        requireClient().ignoredUsers().awaitValue<List<String>>("ignoredUsers") ?: emptyList()

    override suspend fun roomDirectoryVisibility(roomId: String): RoomDirectoryVisibility? =
        decodeEnum(requireClient().roomDirectoryVisibility(roomId).awaitAny())

    override suspend fun setRoomDirectoryVisibility(
        roomId: String,
        visibility: RoomDirectoryVisibility
    ): Result<Unit> = unitResult(
        requireClient().setRoomDirectoryVisibility(roomId, visibility.name).awaitPlainBool(),
        "set room directory visibility"
    )

    override suspend fun publishRoomAlias(roomId: String, alias: String): Result<Unit> =
        unitResult(requireClient().publishRoomAlias(roomId, alias).awaitPlainBool(), "publish room alias")

    override suspend fun unpublishRoomAlias(roomId: String, alias: String): Result<Unit> =
        unitResult(requireClient().unpublishRoomAlias(roomId, alias).awaitPlainBool(), "unpublish room alias")

    override suspend fun setRoomCanonicalAlias(
        roomId: String,
        alias: String?,
        altAliases: List<String>
    ): Result<Unit> = unitResult(
        requireClient().setRoomCanonicalAlias(
            roomId,
            alias,
            altAliases.toJsArray(),
        ).awaitPlainBool(),
        "set room canonical alias"
    )

    override suspend fun roomAliases(roomId: String): List<String> =
        decodeStringList(requireClient().roomAliases(roomId).awaitAny())

    override suspend fun roomJoinRule(roomId: String): RoomJoinRule? =
        decodeEnum(requireClient().roomJoinRule(roomId).awaitAny())

    override suspend fun roomJoinRuleAllowList(roomId: String): List<String> =
        requireClient().roomJoinRuleAllowList(roomId).awaitValue<List<String>>("roomJoinRuleAllowList") ?: emptyList()

    override suspend fun setRoomJoinRule(
        roomId: String,
        rule: RoomJoinRule,
        allowedRoomIds: List<String>
    ): Result<Unit> =
        unitResult(
            requireClient().setRoomJoinRule(roomId, rule.name, allowedRoomIds.toJsArray()).awaitPlainBool(),
            "set room join rule"
        )

    override suspend fun roomHistoryVisibility(roomId: String): RoomHistoryVisibility? =
        decodeEnum(requireClient().roomHistoryVisibility(roomId).awaitAny())

    override suspend fun setRoomHistoryVisibility(
        roomId: String,
        visibility: RoomHistoryVisibility
    ): Result<Unit> =
        unitResult(requireClient().setRoomHistoryVisibility(roomId, visibility.name).awaitPlainBool(), "set room history visibility")

    override suspend fun supportsDelayedEvents(): Result<Boolean> =
        requireClient().supportsDelayedEvents().awaitBoolResult()

    override suspend fun listDelayedEvents(): Result<List<DelayedEventInfo>> =
        requireClient().listDelayedEvents().awaitValue<List<DelayedEventInfo>>("listDelayedEvents")
            ?.let { Result.success(it) }
            ?: Result.failure(Exception("listDelayedEvents failed"))

    override suspend fun sendDelayed(
        roomId: String,
        body: String,
        formattedBody: String?,
        delayMs: Long,
    ): Result<String> =
        requireClient()
            .sendMessageDelayed(roomId, body, formattedBody, u64ToJs(delayMs.toDouble()))
            .awaitStringResult()

    override suspend fun sendDelayedAttachment(
        roomId: String,
        attachment: AttachmentInfo,
        body: String?,
        formattedBody: String?,
        delayMs: Long,
    ): Result<String> =
        requireClient()
            .sendDelayedAttachment(
                roomId,
                wasmJson.encodeToString(attachment),
                body,
                formattedBody,
                u64ToJs(delayMs.toDouble()),
            )
            .awaitStringResult()

    override suspend fun sendDelayedPoll(
        roomId: String,
        question: String,
        answers: List<String>,
        maxSelections: Int,
        delayMs: Long,
    ): Result<String> =
        requireClient()
            .sendDelayedPoll(
                roomId,
                question,
                answers.toJsArray(),
                u64ToJs(maxSelections.toDouble()),
                u64ToJs(delayMs.toDouble()),
            )
            .awaitStringResult()

    override suspend fun uploadAttachmentForDelayed(
        path: String,
        mime: String,
        filename: String,
    ): Result<String> {
        val bytes = retrieveWebBlob(path)
            ?: return Result.failure(IllegalStateException("attachment no longer available"))
        val mxc = uploadBytes(bytes, mime).getOrThrow()
        val kind = when {
            mime.startsWith("image/") -> AttachmentKind.Image
            mime.startsWith("video/") -> AttachmentKind.Video
            mime.startsWith("audio/") -> AttachmentKind.Audio
            else -> AttachmentKind.File
        }
        return Result.success(
            wasmJson.encodeToString(
                AttachmentInfo(
                    kind = kind,
                    mxcUri = mxc,
                    fileName = filename,
                    mime = mime,
                    sizeBytes = bytes.size.toLong(),
                )
            )
        )
    }

    override suspend fun sendDelayedRaw(
        roomId: String,
        eventType: String,
        contentJson: String,
        delayMs: Long,
    ): Result<String> =
        requireClient()
            .sendDelayedRawJson(roomId, eventType, contentJson, u64ToJs(delayMs.toDouble()))
            .awaitStringResult()

    override suspend fun updateDelayedEvent(delayId: String, action: String): Result<Unit> =
        requireClient().updateDelayedEvent(delayId, action).awaitUnitResult()

    override suspend fun roomPowerLevels(roomId: String): RoomPowerLevels? =
        requireClient().roomPowerLevels(roomId).awaitValue("roomPowerLevels")

    override suspend fun canUserBan(roomId: String, userId: String): Boolean =
        requireClient().canUserBan(roomId, userId).awaitBool()

    override suspend fun canUserInvite(roomId: String, userId: String): Boolean =
        requireClient().canUserInvite(roomId, userId).awaitBool()

    override suspend fun canUserRedactOther(roomId: String, userId: String): Boolean =
        requireClient().canUserRedactOther(roomId, userId).awaitBool()

    override suspend fun updatePowerLevelForUser(
        roomId: String,
        userId: String,
        powerLevel: Long
    ): Result<Unit> = unitResult(
        requireClient().updatePowerLevelForUser(roomId, userId, powerLevel.toDouble()).awaitPlainBool(),
        "update power level"
    )

    override suspend fun applyPowerLevelChanges(
        roomId: String,
        changes: RoomPowerLevelChanges
    ): Result<Unit> = unitResult(
        requireClient().applyPowerLevelChanges(roomId, wasmJson.encodeToString(changes)).awaitPlainBool(),
        "apply power level changes"
    )

    override suspend fun reportContent(
        roomId: String,
        eventId: String,
        score: Int?,
        reason: String?
    ): Result<Unit> = unitResult(
        requireClient().reportContent(roomId, eventId, score?.toDouble(), reason).awaitPlainBool(),
        "report content"
    )

    override suspend fun reportRoom(roomId: String, reason: String?): Result<Unit> {
        val result = requireClient().reportRoom(roomId, reason).awaitResult()
        return unitResult(result.ok, "report room", result.error)
    }

    override suspend fun banUser(roomId: String, userId: String, reason: String?): Result<Unit> {
        val result = requireClient().banUser(roomId, userId, reason).awaitResult()
        return unitResult(result.ok, "ban user", result.error)
    }

    override suspend fun unbanUser(roomId: String, userId: String, reason: String?): Result<Unit> {
        val result = requireClient().unbanUser(roomId, userId, reason).awaitResult()
        return unitResult(result.ok, "unban user", result.error)
    }

    override suspend fun kickUser(roomId: String, userId: String, reason: String?): Result<Unit> {
        val result = requireClient().kickUser(roomId, userId, reason).awaitResult()
        return unitResult(result.ok, "kick user", result.error)
    }

    override suspend fun inviteUser(roomId: String, userId: String): Result<Unit> {
        val result = requireClient().inviteUser(roomId, userId).awaitResult()
        return unitResult(result.ok, "invite user", result.error)
    }

    override suspend fun enableRoomEncryption(roomId: String): Result<Unit> {
        val result = requireClient().enableRoomEncryption(roomId).awaitResult()
        return unitResult(result.ok, "enable room encryption", result.error)
    }

    override suspend fun roomSuccessor(roomId: String): RoomUpgradeInfo? =
        requireClient().roomSuccessor(roomId).awaitValue("roomSuccessor")

    override suspend fun roomPredecessor(roomId: String): RoomPredecessorInfo? =
        requireClient().roomPredecessor(roomId).awaitValue("roomPredecessor")

    override suspend fun startLiveLocationShare(roomId: String, durationMs: Long): Result<String> =
        requireClient().startLiveLocation(roomId, durationMs.toDouble()).awaitStringResult()

    override suspend fun stopLiveLocationShare(roomId: String): Result<Unit> {
        val result = requireClient().stopLiveLocation(roomId).awaitResult()
        return unitResult(result.ok, "stop live location", result.error)
    }

    override suspend fun sendLiveLocation(roomId: String, geoUri: String): Result<Unit> {
        val result = requireClient().sendLiveLocation(roomId, geoUri).awaitResult()
        return unitResult(result.ok, "send live location", result.error)
    }

    override suspend fun sendStaticLocation(roomId: String, geoUri: String, body: String?): Result<Unit> {
        val result = requireClient().sendStaticLocation(roomId, geoUri, body).awaitResult()
        return unitResult(result.ok, "send static location", result.error)
    }

    override suspend fun observeLiveLocation(roomId: String, onShares: (List<LiveLocationShare>) -> Unit): ULong =
        requireClient().observeLiveLocation(
            roomId,
            jsCallback1 { payload: JsAny? ->
                val shares = decodeValueOrNull<List<LiveLocationShare>>(payload, "observeLiveLocation")
                    ?: emptyList()
                onShares(shares)
            }
        ).toULong()

    override fun stopObserveLiveLocation(token: ULong) {
        requireClientOrNull()?.unobserveLiveLocation(token.toDouble())
    }

    override fun subscribeToOwnBeaconInfoUpdates(onUpdate: (BeaconInfoUpdate) -> Unit): ULong = 0u

    override fun unsubscribeFromOwnBeaconInfoUpdates(token: ULong) {}

    override suspend fun sendPoll(roomId: String, question: String, answers: List<String>, maxSelections: Int): Result<Unit> {
        val eventId = requireClient().sendPollStart(roomId, question, answers.toJsArray(), "disclosed", maxSelections.coerceIn(1, answers.size).toDouble()).awaitString()
        return if (eventId != null) Result.success(Unit) else Result.failure(Exception("Failed to send poll"))
    }

    override suspend fun seenByForEvent(roomId: String, eventId: String, limit: Int): List<SeenByEntry> =
        decodeValueOrNull<List<SeenByEntry>>(
            requireClient().seenByForEvent(roomId, eventId, limit.toDouble()).await<JsAny?>(),
            "seenByForEvent",
        ) ?: emptyList()

    override suspend fun mxcThumbnailToCache(mxcUri: String, width: Int, height: Int, crop: Boolean, animated: Boolean): String =
        mxcDataUriOrThrow(
            requireClient().mxcThumbnailToCache(mxcUri, width.toDouble(), height.toDouble(), crop, animated).await<JsAny?>()
        )

    override suspend fun mxcOriginalToCache(mxcUri: String): String? = runCatching {
        mxcDataUriOrThrow(requireClient().mxcOriginalToCache(mxcUri).await<JsAny?>())
    }.getOrNull()

    override suspend fun getLinkPreview(url: String): LinkPreview? =
        requireClient().getLinkPreview(url).awaitValue("getLinkPreview")

    override suspend fun loadRoomListCache(): List<RoomListEntry> =
        wasmJson.decodeFromJsonElement(requireClient().loadRoomListCache().toJsonArray())

    override suspend fun sendPollResponse(roomId: String, pollEventId: String, answers: List<String>): Result<Unit> =
        unitResult(
            requireClient().sendPollResponse(roomId, pollEventId, answers.toJsArray()).awaitPlainBool(),
            "send poll response"
        )

    override suspend fun sendPollEnd(roomId: String, pollEventId: String): Result<Unit> =
        requireClient().sendPollEnd(roomId, pollEventId).awaitUnitResult()

    override suspend fun startElementCall(
        roomId: String,
        intent: CallIntent,
        elementCallUrl: String?,
        parentUrl: String?,
        languageTag: String?,
        theme: String?,
        observer: CallWidgetObserver
    ): CallSession? {
        val jsObserver = jsWidgetObserver { msg: String ->
            observer.onToWidget(msg)
        }
        val result = requireClient().startElementCall(
            roomId,
            elementCallUrl,
            parentUrl,
            intent.name,
            languageTag,
            theme,
            jsObserver
        ).await<JsAny?>()

        return decodeValueOrNull<CallSession>(result, "startElementCall")
    }

    override suspend fun callWidgetFromWebview(sessionId: ULong, message: String): Boolean =
        requireClient().callWidgetFromWebview(sessionId.toDouble(), message)

    override fun stopElementCall(sessionId: ULong): Boolean =
        requireClientOrNull()?.stopElementCall(sessionId.toDouble()) ?: false

    override suspend fun mediaCacheOverview(): MediaCacheOverview? =
        requireClientOrNull()?.mediaCacheOverview()?.awaitValue("mediaCacheOverview")

    override suspend fun storeSizes(): StoreSizes? =
        requireClientOrNull()?.storeSizes()?.awaitValue("storeSizes")

    override suspend fun roomStorageUsage(roomId: String): RoomStorageUsage =
        requireClientOrNull()?.roomStorageUsage(roomId)?.awaitValue("roomStorageUsage") ?: RoomStorageUsage()

    override suspend fun mediaTypeMetrics(): MediaTypeMetrics =
        requireClientOrNull()?.mediaTypeMetrics()?.awaitValue<MediaTypeMetrics>("mediaTypeMetrics") ?: MediaTypeMetrics()

    override suspend fun mediaItems(roomId: String?, kind: String?): List<MediaItem> =
        requireClientOrNull()?.mediaItems(roomId, kind)?.awaitValue<List<MediaItem>>("mediaItems")
            ?: emptyList()

    override suspend fun clearRoomMedia(roomId: String): Result<Unit> =
        requireClient().clearRoomMedia(roomId).awaitUnitResult()

    override suspend fun clearMediaItems(uris: List<String>): Result<Unit> =
        requireClient().clearMediaItems(wasmJson.encodeToString(uris)).awaitUnitResult()

    override suspend fun clearMediaType(kind: String): Result<Unit> =
        requireClient().clearMediaType(kind).awaitUnitResult()

    override suspend fun clearMediaAboveSize(minSize: ULong): Result<Unit> =
        requireClient().clearMediaAboveSize(minSize.toDouble()).awaitUnitResult()

    override suspend fun clearMediaCache(): Result<Unit> =
        requireClient().clearMediaCache().awaitUnitResult()

    override suspend fun optimizeStores(): Result<Unit> =
        requireClient().optimizeStores().awaitUnitResult()

    override suspend fun mediaRetentionPolicy(): MediaRetentionPolicyInfo? =
        requireClientOrNull()?.mediaRetentionPolicy()?.awaitValue("mediaRetentionPolicy")

    override suspend fun setMediaRetentionPolicy(policy: MediaRetentionPolicyInfo): Result<Unit> =
        requireClient()
            .setMediaRetentionPolicy(
                policy.maxCacheSizeBytes?.toDouble(),
                policy.maxFileSizeBytes?.toDouble(),
                policy.lastAccessExpiryDays?.toDouble(),
            )
            .awaitUnitResult()

    override suspend fun clearMediaCacheOlderThan(days: Long): Result<Unit> =
        requireClient().clearMediaCacheOlderThan(days.toDouble()).awaitUnitResult()

    override suspend fun setAutoDownloadRules(rules: MediaAutoDownloadRules): Result<Unit> =
        requireClient().setAutoDownloadRules(wasmJson.encodeToString(rules))
            .toUnitResult("setAutoDownloadRules")

    override suspend fun setAutoDownloadNetwork(metered: Boolean, roaming: Boolean): Result<Unit> =
        requireClient().setAutoDownloadNetwork(metered, roaming).toUnitResult("setAutoDownloadNetwork")

    override suspend fun roomPreview(idOrAlias: String, via: List<String>): Result<RoomPreview> {
        val value = requireClient().roomPreview(idOrAlias, via.toJsArray()).awaitValue<RoomPreview>("roomPreview")
        return if (value != null) Result.success(value)
        else Result.failure(Exception("Failed to load room preview"))
    }

    override suspend fun knock(idOrAlias: String, via: List<String>): Result<Unit> =
        requireClient().knock(idOrAlias, via.toJsArray()).awaitUnitResult()

    override suspend fun forwardEvent(
        sourceRoomId: String,
        eventId: String,
        targetRoomIds: List<String>
    ): Result<ForwardResult> {
        val value = requireClient()
            .forwardEvent(sourceRoomId, eventId, targetRoomIds.toJsArray())
            .awaitValue<ForwardResult>("forwardEvent")
        return if (value != null) Result.success(value)
        else Result.failure(Exception("Failed to forward the message"))
    }

    override suspend fun listImagePacks(roomId: String): List<ImagePackSummary> =
        requireClient().listImagePacks(roomId).awaitValue<List<ImagePackSummary>>("listImagePacks") ?: emptyList()

    override suspend fun listAllImagePacks(refresh: Boolean): List<ImagePackSummary> =
        requireClient().listAllImagePacks(refresh).awaitValue<List<ImagePackSummary>>("listAllImagePacks") ?: emptyList()

    override suspend fun setImagePackEnabled(
        roomId: String,
        stateKey: String,
        enabled: Boolean
    ): Result<Unit> =
        requireClient().setImagePackEnabled(roomId, stateKey, enabled).awaitUnitResult()

    override suspend fun canEditImagePacks(roomId: String): Boolean =
        requireClient().canEditImagePacks(roomId).awaitBoolResult().getOrDefault(false)

    override suspend fun saveImagePack(roomId: String, write: PackWrite): Result<String> =
        requireClient()
            .saveImagePack(roomId, wasmJson.encodeToString(write))
            .awaitStringResult()

    override suspend fun removeImagePack(roomId: String, stateKey: String): Result<Unit> =
        requireClient().removeImagePack(roomId, stateKey).awaitUnitResult()

    override suspend fun suggestImageShortcodes(
        bases: List<String>,
        taken: List<String>
    ): List<String> =
        requireClient()
            .suggestImageShortcodes(bases.toJsArray(), taken.toJsArray())
            .awaitValue<List<String>>("suggestImageShortcodes") ?: emptyList()

    override suspend fun uploadPackImage(path: String, mime: String): Result<UploadedPackImage> {
        // Picked files are staged as blobs rather than written to disk, so the
        // bytes come from that cache instead of a path. The blob is left in
        // place: the editor can retry a failed save without re-picking.
        val bytes = retrieveWebBlob(path)
            ?: return Result.failure(IllegalStateException("image no longer available"))
        return requireClient()
            .uploadPackImageBytes(bytes.toJsUint8Array(), mime)
            .awaitValue<UploadedPackImage>("uploadPackImage")
            ?.let { Result.success(it) }
            ?: Result.failure(IllegalStateException("image upload failed"))
    }

    override suspend fun recentEmoji(): List<RecentEmojiEntry> =
        requireClient().recentEmoji().awaitValue<List<RecentEmojiEntry>>("recentEmoji") ?: emptyList()

    override suspend fun recordEmojiUse(emoji: String): Result<Unit> =
        requireClient().recordEmojiUse(emoji).awaitUnitResult()

    override suspend fun packImageToCache(
        mxcUrl: String,
        width: Int,
        height: Int
    ): Result<String> = requireClient()
        .mxcThumbnailToCache(mxcUrl, width.toDouble(), height.toDouble(), false, false)
        .awaitDataUri()
        ?.let { Result.success(it) }
        ?: Result.failure(IllegalStateException("pack image fetch failed"))

    override suspend fun sendStickerMxc(
        roomId: String,
        mxcUrl: String,
        body: String,
        infoJson: String?,
        threadRootEventId: String?
    ): Boolean = requireClient()
        .sendStickerMxc(roomId, mxcUrl, body, infoJson, threadRootEventId)
        .awaitUnitResult()
        .isSuccess

    override suspend fun listKnockRequests(roomId: String): List<KnockRequestSummary> {
        return emptyList()
    }

    override suspend fun acceptKnockRequest(roomId: String, userId: String): Result<Unit> {
        return Result.failure(UnsupportedOperationException("Not implemented on web"))
    }

    override suspend fun declineKnockRequest(roomId: String, userId: String, reason: String?): Result<Unit> {
        return Result.failure(UnsupportedOperationException("Not implemented on web"))
    }

    override fun startDeviceVerification(deviceId: String): Flow<VerifEvent> = callbackFlow {
        val flowId = requireClient().startDeviceVerification(
            deviceId,
            jsCallback1 { event: JsAny? ->
                val jsonStr = event?.toString() ?: return@jsCallback1
                val parsed = runCatching {
                    verifJson.decodeFromString<VerifEvent>(jsonStr)
                }.getOrNull() ?: return@jsCallback1
                trySend(parsed)
            }
        ).await<JsAny?>()?.toString().orEmpty()
        if (flowId.isBlank()) {
            trySend(VerifEvent.Error("Failed to start device verification"))
            channel.close()
            return@callbackFlow
        }
        awaitClose { }
    }

    override fun startUserVerification(userId: String): Flow<VerifEvent> = callbackFlow {
        val flowId = requireClient().startUserVerification(
            userId,
            jsCallback1 { event: JsAny? ->
                val jsonStr = event?.toString() ?: return@jsCallback1
                val parsed = runCatching {
                    verifJson.decodeFromString<VerifEvent>(jsonStr)
                }.getOrNull() ?: return@jsCallback1
                trySend(parsed)
            }
        ).await<JsAny?>()?.toString().orEmpty()
        if (flowId.isBlank()) {
            trySend(VerifEvent.Error("Failed to start user verification"))
            channel.close()
            return@callbackFlow
        }
        awaitClose { }
    }

    override fun acceptAndObserveVerification(flowId: String, otherUserId: String): Flow<VerifEvent> = callbackFlow {
        val ok = requireClient().acceptAndObserveVerification(
            flowId,
            otherUserId,
            jsCallback1 { event: JsAny? ->
                val jsonStr = event?.toString() ?: return@jsCallback1
                runCatching {
                    verifJson.decodeFromString<VerifEvent>(jsonStr)
                }.getOrNull()?.let { trySend(it) }
            }
        ).awaitPlainBool()
        if (!ok) {
            trySend(VerifEvent.Error("Failed to accept verification"))
            channel.close()
            return@callbackFlow
        }
        awaitClose { }
    }

    override suspend fun isUserVerified(userId: String): Boolean =
        requireClient().isUserVerified(userId).awaitPlainBool()

    override suspend fun allUsersVerified(roomId: String): Boolean =
        requireClient().allUsersVerified(roomId).awaitPlainBool()

    override suspend fun confirmSas(flowId: String, otherUserId: String?): Boolean =
        if (otherUserId.isNullOrEmpty()) requireClient().confirmSas(flowId).awaitPlainBool()
        else requireClient().confirmSasWithUser(flowId, otherUserId).awaitPlainBool()

    override suspend fun cancelVerification(flowId: String, otherUserId: String?): Boolean =
        if (otherUserId.isNullOrEmpty()) requireClient().cancelVerification(flowId).awaitPlainBool()
        else requireClient().cancelVerificationWithUser(flowId, otherUserId).awaitPlainBool()
}

private const val PROBE_ACCOUNT_PREFIX = "probe_"

actual fun createMatrixPort(): MatrixPort = WebStubMatrixPort()
