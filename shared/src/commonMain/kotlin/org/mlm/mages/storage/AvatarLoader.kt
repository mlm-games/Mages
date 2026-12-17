package org.mlm.mages.storage

import co.touchlab.kermit.Logger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.mlm.mages.matrix.MatrixPort
import org.mlm.mages.matrix.isMxcNotFound
import kotlin.time.Clock
import kotlin.time.ExperimentalTime

/** How long a failed fetch is remembered before it may be retried. */
internal const val AVATAR_FAILURE_TTL_MS = 30_000L

/**
 * How long a media-not-found (404) fetch is remembered. There is no intra-call
 * retry for it — a thumbnail the homeserver says does not exist will not appear
 * milliseconds later — but the window stays finite because remote-media 404s
 * can be transient federation failures that heal minutes later.
 */
internal const val AVATAR_NOT_FOUND_TTL_MS = 900_000L

/** Upper bound on remembered failures, so broken avatars cannot grow the map forever. */
internal const val AVATAR_MAX_FAILURES = 256

/** Delays between fetch attempts; the number of attempts is this size plus one. */
internal val AVATAR_RETRY_BACKOFF_MS = listOf(500L, 1_500L, 4_000L)

/**
 * From this requested size on, avatars are fetched whole instead of as a
 * server thumbnail, because thumbnails flatten animated GIF/WebP pictures.
 * Small list and timeline avatars stay on cheap thumbnails.
 */
internal const val AVATAR_ORIGINAL_MIN_PX = 128

class AvatarLoader internal constructor(
    val port: MatrixPort?,
    dispatcher: CoroutineDispatcher,
    private val maxCacheEntries: Int,
    private val retryBackoffMs: List<Long>,
    private val failureTtlMs: Long,
    private val notFoundTtlMs: Long,
    private val nowMs: () -> Long,
    private val fetch: suspend (url: String, px: Int, crop: Boolean) -> String?,
) {
    @OptIn(ExperimentalTime::class)
    constructor(
        port: MatrixPort,
        parallelism: Int = 4,
        dispatcher: CoroutineDispatcher = Dispatchers.Default.limitedParallelism(parallelism),
        maxCacheEntries: Int = 1024,
        retryBackoffMs: List<Long> = AVATAR_RETRY_BACKOFF_MS,
        failureTtlMs: Long = AVATAR_FAILURE_TTL_MS,
        notFoundTtlMs: Long = AVATAR_NOT_FOUND_TTL_MS,
        nowMs: () -> Long = { Clock.System.now().toEpochMilliseconds() },
        animateAllAvatars: suspend () -> Boolean = { false },
    ) : this(
        port = port,
        dispatcher = dispatcher,
        maxCacheEntries = maxCacheEntries,
        retryBackoffMs = retryBackoffMs,
        failureTtlMs = failureTtlMs,
        notFoundTtlMs = notFoundTtlMs,
        nowMs = nowMs,
        fetch = { url, px, crop ->
            val whole = px >= AVATAR_ORIGINAL_MIN_PX || animateAllAvatars()
            val original = if (whole) {
                runCatching { port.mxcOriginalToCache(url) }.getOrNull()
            } else {
                null
            }
            original ?: port.mxcThumbnailToCache(url, px, px, crop, animated = whole)
        },
    )

    internal constructor(
        fetch: suspend (url: String, px: Int, crop: Boolean) -> String?,
        dispatcher: CoroutineDispatcher,
        maxCacheEntries: Int = 1024,
        retryBackoffMs: List<Long> = AVATAR_RETRY_BACKOFF_MS,
        failureTtlMs: Long = AVATAR_FAILURE_TTL_MS,
        notFoundTtlMs: Long = AVATAR_NOT_FOUND_TTL_MS,
        nowMs: () -> Long = { 0L },
    ) : this(
        port = null,
        dispatcher = dispatcher,
        maxCacheEntries = maxCacheEntries,
        retryBackoffMs = retryBackoffMs,
        failureTtlMs = failureTtlMs,
        notFoundTtlMs = notFoundTtlMs,
        nowMs = nowMs,
        fetch = fetch,
    )

    private val scope = CoroutineScope(SupervisorJob() + dispatcher)

    private val mu = Mutex()

    private val inFlight = HashMap<String, Deferred<String?>>()

    // resolved cache (key -> local file path), bounded (simple oldest-drop)
    private val cache = LinkedHashMap<String, String>(maxCacheEntries)

    // keys that failed recently (key -> epoch ms before which it is not retried), bounded
    private val failures = LinkedHashMap<String, Long>()

    /**
     * Resolve avatarUrl to something UI-renderable.
     *
     * If avatarUrl is:
     * - null/blank -> null
     * - not mxc://  -> returned as-is
     * - mxc://      -> returns local cached file path
     *
     * A failed fetch is retried a few times with backoff inside this call, so a
     * momentary failure (for example while an account switch tears the old
     * client down) heals without the caller having to ask again. Only once
     * every attempt has failed is the key remembered for [failureTtlMs], so a
     * broken avatar cannot be re-requested on every render pass. A media
     * not-found (404) is not retried and is remembered for [notFoundTtlMs]
     * instead. Cancellation is never recorded as a failure.
     */
    suspend fun resolve(avatarUrl: String?, px: Int, crop: Boolean = true): String? {
        val url = avatarUrl?.trim().takeIf { !it.isNullOrBlank() } ?: return null
        if (!url.startsWith("mxc://")) return url
        if (!scope.isActive) return null

        val key = "$url|${px}x$px|crop=$crop"

        // One shared download per key, created and registered atomically with
        // the cache checks, and owned by AvatarLoader's own scope so a
        // cancelled caller neither kills the fetch nor loses its result.
        val deferred = mu.withLock {
            val cached = cache[key]
            if (cached != null) {
                cache.remove(key)
                cache[key] = cached
                return cached
            }
            val retryAt = failures[key]
            if (retryAt != null) {
                if (retryAt > nowMs()) return null
                failures.remove(key)
            }
            inFlight[key]?.let { return@withLock it }
            scope.async { fetchWithRetries(url, px, crop) }.also { started ->
                inFlight[key] = started
                started.invokeOnCompletion {
                    // Best effort: a cancelled scope drops the map with this loader.
                    scope.launch(NonCancellable) {
                        mu.withLock {
                            if (inFlight[key] === started) inFlight.remove(key)
                        }
                    }
                }
            }
        }

        return try {
            deferred.await()
        } catch (e: CancellationException) {
            // The loader was shut down under a live caller (account switch):
            // report a miss so the caller retries against the next loader.
            if (currentCoroutineContext().isActive) null else throw e
        }
    }

    private suspend fun fetchWithRetries(url: String, px: Int, crop: Boolean): String? {
        var fetched: String? = null
        var permanent = false
        var lastError: Throwable? = null
        var attempt = 0
        while (true) {
            fetched = try {
                fetch(url, px, crop)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                lastError = e
                if (e.isMxcNotFound()) permanent = true
                null
            }
            if (!fetched.isNullOrBlank() || permanent) break
            val backoff = retryBackoffMs.getOrNull(attempt++) ?: break
            delay(backoff)
        }
        val result = fetched?.takeIf { it.isNotBlank() }
        if (result == null) {
            if (permanent) {
                Logger.w { "AvatarLoader: mxc not found $url" }
            } else {
                lastError?.let { Logger.w(it) { "AvatarLoader: failed to fetch $url" } }
            }
        }
        val key = "$url|${px}x$px|crop=$crop"
        mu.withLock {
            if (result != null) {
                cache[key] = result
                failures.remove(key)
                trimOldest(cache, maxCacheEntries)
            } else {
                failures[key] = nowMs() + if (permanent) notFoundTtlMs else failureTtlMs
                trimOldest(failures, AVATAR_MAX_FAILURES)
            }
        }
        return result
    }

    fun shutdown() {
        scope.cancel()
    }

    private fun trimOldest(map: LinkedHashMap<String, *>, max: Int) {
        while (map.size > max) {
            val it = map.entries.iterator()
            if (!it.hasNext()) break
            it.next()
            it.remove()
        }
    }
}
