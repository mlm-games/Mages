package org.mlm.mages.storage

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.mlm.mages.matrix.MatrixPort

data class UserProfile(
    val displayName: String?,
    val avatarUrl: String?,
)

class ProfileCache(
    val port: MatrixPort,
    private val maxCacheEntries: Int = 2048,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default.limitedParallelism(2))

    private val mu = Mutex()

    private val inFlight = HashMap<String, Deferred<UserProfile?>>()

    private val cache = LinkedHashMap<String, UserProfile>(maxCacheEntries)

    suspend fun remember(userId: String, displayName: String?, avatarUrl: String? = null) {
        if (userId.isBlank()) return
        val name = displayName?.trim()?.takeIf { it.isNotBlank() }
        val avatar = avatarUrl?.trim()?.takeIf { it.isNotBlank() }
        if (name == null && avatar == null) return
        mu.withLock {
            val existing = cache[userId]
            val merged = UserProfile(name ?: existing?.displayName, avatar ?: existing?.avatarUrl)
            cache.remove(userId)
            cache[userId] = merged
            trim()
        }
    }

    suspend fun rememberAll(entries: Map<String, UserProfile>) {
        entries.forEach { (userId, profile) -> remember(userId, profile.displayName, profile.avatarUrl) }
    }

    suspend fun resolve(userId: String): UserProfile? {
        val id = userId.trim()
        if (id.isBlank()) return null
        if (!scope.isActive) return null

        val deferred = mu.withLock {
            val cached = cache[id]
            if (cached != null) {
                cache.remove(id)
                cache[id] = cached
                return cached
            }
            inFlight[id]?.let { return@withLock it }
            scope.async {
                val fetched = try {
                    port.getUserProfile(id)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    null
                }
                val profile = fetched?.let {
                    UserProfile(it.displayName?.trim()?.takeIf(String::isNotBlank), it.avatarUrl)
                }
                if (profile != null) {
                    mu.withLock {
                        cache[id] = profile
                        trim()
                    }
                }
                profile
            }.also { started ->
                inFlight[id] = started
                started.invokeOnCompletion {
                    scope.launch(NonCancellable) {
                        mu.withLock {
                            if (inFlight[id] === started) inFlight.remove(id)
                        }
                    }
                }
            }
        }

        return try {
            deferred.await()
        } catch (e: CancellationException) {
            if (currentCoroutineContext().isActive) null else throw e
        }
    }

    private fun trim() {
        while (cache.size > maxCacheEntries) {
            val oldest = cache.entries.iterator()
            if (!oldest.hasNext()) break
            oldest.next()
            oldest.remove()
        }
    }

    fun shutdown() {
        scope.cancel()
    }
}
