package org.mlm.mages.accounts

import co.touchlab.kermit.Logger
import io.github.mlmgames.settings.core.SettingsRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.mlm.mages.matrix.MatrixPort
import org.mlm.mages.matrix.isSessionExpired
import org.mlm.mages.matrix.createMatrixPort
import org.mlm.mages.platform.MagesPaths
import org.mlm.mages.platform.deleteDirectory
import org.mlm.mages.settings.AppSettings
import org.mlm.mages.toPresence
import kotlin.concurrent.Volatile

enum class InitOutcome { Success, Expired, Failed }

internal fun Throwable.isTlsUnavailable(): Boolean {
    var current: Throwable? = this
    while (current != null) {
        if (current::class.simpleName == "TlsUnavailableException") return true
        current = current.cause
    }
    return false
}

class MatrixClients(
    private val accountStore: AccountStore,
    private val settingsRepository: SettingsRepository<AppSettings>
) {
    private val mutex = Mutex()

    private val _activeAccount = MutableStateFlow<MatrixAccount?>(null)
    val activeAccount: StateFlow<MatrixAccount?> = _activeAccount.asStateFlow()

    private val _isReady = MutableStateFlow(false)
    val isReady: StateFlow<Boolean> = _isReady.asStateFlow()

    @Volatile
    private var _activePort: MatrixPort? = null

    val port: MatrixPort
        get() = _activePort ?: error("No active Matrix client. Call initFromDisk() or switchTo() first.")

    val portOrNull: MatrixPort?
        get() = _activePort

    /**
     * Restores the previously active account if available.
     */
    suspend fun initFromDisk(proxyUrl: String? = null): Boolean = mutex.withLock {
        accountStore.init()

        val activeId = accountStore.activeAccountId.value
        Logger.i { "MatrixClients: restore activeId=$activeId, storedAccounts=${accountStore.accounts.value.size}" }
        val account = if (activeId != null) {
            accountStore.getAccountById(activeId)
        } else {
            accountStore.accounts.value.firstOrNull()
        }

        if (account == null) {
            _activePort?.let { runCatching { it.release() } }
            _activePort = null
            _activeAccount.value = null
            _isReady.value = true
            return@withLock false
        }

        val current = _activePort
        if (current != null && _activeAccount.value?.id == account.id && runCatching { current.isLoggedIn() }.getOrDefault(false)) {
            _isReady.value = true
            return@withLock true
        }

        if (!account.isTokenValid) {
            val fallback = accountStore.accounts.value.firstOrNull {
                it.id != account.id && it.isTokenValid
            }
            if (fallback != null) {
                return@withLock initAccountInternal(fallback, proxyUrl) == InitOutcome.Success
            }
            _activeAccount.value = account
            _isReady.value = true
            return@withLock false
        }

        return@withLock initAccountInternal(account, proxyUrl) == InitOutcome.Success
    }

    suspend fun switchTo(account: MatrixAccount, proxyUrl: String? = null): InitOutcome = mutex.withLock {
        initAccountInternal(account, proxyUrl)
    }

    /** Restores a non-active account into a temporary port; caller must release it. */
    suspend fun restoreTemporaryPort(accountId: String): Pair<MatrixAccount, MatrixPort>? {
        val account = accountStore.getAccountById(accountId)?.takeIf { it.isTokenValid } ?: return null
        if (_activeAccount.value?.id == accountId) return null
        val port = createMatrixPort()
        return try {
            port.init(
                hs = account.homeserver,
                accountId = account.id,
                proxyUrl = account.proxyUrl,
                enableShareHistoryOnInvite = account.enableShareHistoryOnInvite,
                restoreSession = true,
            )
            if (port.isSessionHardExpired() || !port.isLoggedInSuspend()) {
                runCatching { port.release() }
                null
            } else {
                account to port
            }
        } catch (e: Exception) {
            runCatching { port.release() }
            null
        }
    }

    suspend fun signInAgain(accountId: String) = mutex.withLock {
        if (_activeAccount.value?.id == accountId) {
            _activePort?.let { runCatching { it.release() } }
            _activePort = null
            _activeAccount.value = null
        }
        runCatching { deleteDirectory(accountStoreDir(accountId)) }
        deleteSessionFiles(accountId)
        _isReady.value = true
    }

    /**
     * The port should already be logged in.
     */
    suspend fun addLoggedInAccount(account: MatrixAccount, port: MatrixPort) = mutex.withLock {
        accountStore.init()
        _activePort?.let { runCatching { it.release() } }

        val existing = accountStore.getAccountByUserId(account.userId)
        accountStore.addAccount(account)
        if (existing != null && existing.id != account.id) {
            runCatching { deleteDirectory(accountStoreDir(existing.id)) }
            deleteSessionFiles(existing.id)
        }
        accountStore.setActiveAccountId(account.id)

        _activePort = port
        _activeAccount.value = account
        applyStoredPresence(port)
        _isReady.value = true
    }

    suspend fun logoutCurrent() = mutex.withLock {
        val current = _activeAccount.value ?: return@withLock

        _activePort?.let {
            runCatching { it.logout() }
            // Waits for the store handles, the directory below is theirs.
            runCatching { it.release() }
        }
        _activePort = null
        _activeAccount.value = null

        accountStore.removeAccount(current.id)
        runCatching { deleteDirectory(accountStoreDir(current.id)) }
        deleteSessionFiles(current.id)

        val next = accountStore.accounts.value.firstOrNull { it.isTokenValid }
        if (next != null) {
            initAccountInternal(next)
        } else {
            _isReady.value = true
        }
    }

    suspend fun removeAccount(accountId: String) = mutex.withLock {
        val wasActive = _activeAccount.value?.id == accountId

        if (wasActive) {
            _activePort?.let { port ->
                runCatching { port.logout() }
                runCatching { port.release() }
            }
            _activePort = null
            _activeAccount.value = null
        }

        accountStore.removeAccount(accountId)

        val storeDir = accountStoreDir(accountId)
        runCatching {
            deleteDirectory(storeDir)
        }
        deleteSessionFiles(accountId)

        if (wasActive) {
            val nextAccount = accountStore.accounts.value.firstOrNull { it.isTokenValid }
            if (nextAccount != null) {
                initAccountInternal(nextAccount)
            }
        }
    }

    fun hasActiveClient(): Boolean {
        val port = _activePort ?: return false
        return runCatching { port.isLoggedIn() }.getOrDefault(false)
    }

    fun getAccounts(): List<MatrixAccount> = accountStore.accounts.value

    private suspend fun initAccountInternal(account: MatrixAccount, proxyUrl: String? = null): InitOutcome {
        val previousPort = _activePort
        val port = createMatrixPort()
        val effectiveProxy = proxyUrl ?: account.proxyUrl

        return try {
            port.init(
                hs = account.homeserver,
                accountId = account.id,
                proxyUrl = effectiveProxy,
                enableShareHistoryOnInvite = account.enableShareHistoryOnInvite,
                restoreSession = true,
            )

            if (port.isSessionHardExpired()) {
                if (account.isTokenValid) {
                    accountStore.updateAccount(account.copy(isTokenValid = false))
                }
                Logger.w { "MatrixClients: session hard-expired for ${account.userId}" }
                runCatching { port.release() }
                _isReady.value = true
                return InitOutcome.Expired
            }

            applyStoredPresence(port)

            val loggedIn = try {
                port.isLoggedInSuspend()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                false
            }

            if (!loggedIn) {
                Logger.w { "MatrixClients: SDK session unavailable for ${account.userId}, restore failed" }
                runCatching { port.release() }
                _isReady.value = true
                return InitOutcome.Failed
            }

            if (previousPort != null && previousPort !== port) {
                runCatching { previousPort.release() }
            }
            _activePort = port
            val resumedAccount = account.copy(
                deviceId = if (account.deviceId.isBlank()) {
                    port.currentDeviceId()?.takeIf { it.isNotBlank() } ?: account.deviceId
                } else {
                    account.deviceId
                },
                isTokenValid = true,
            )
            _activeAccount.value = resumedAccount
            if (resumedAccount != account) {
                accountStore.updateAccount(resumedAccount)
            }
            accountStore.setActiveAccountId(account.id)
            _isReady.value = true
            InitOutcome.Success
        } catch (e: CancellationException) {
            withContext(NonCancellable) { runCatching { port.release() } }
            _isReady.value = true
            throw e
        } catch (e: Exception) {
            if (e.isSessionExpired()) {
                if (account.isTokenValid) {
                    accountStore.updateAccount(account.copy(isTokenValid = false))
                }
                runCatching { port.release() }
                _isReady.value = true
                return InitOutcome.Expired
            }
            if (e.isTlsUnavailable()) {
                Logger.e(e) { "MatrixClients: TLS unavailable, session resume failed for ${account.userId}" }
            } else {
                Logger.w(e) { "MatrixClients: session resume failed for ${account.userId}" }
            }
            runCatching { port.release() }
            _isReady.value = true
            InitOutcome.Failed
        }
    }

    private suspend fun applyStoredPresence(port: MatrixPort) {
        try {
            port.applySyncPresence(settingsRepository.flow.first().presence.toPresence())
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Logger.w(e) { "MatrixClients: presence restore skipped" }
        }
    }

    private fun accountStoreDir(accountId: String): String {
        val base = MagesPaths.storeDir()
        return "$base/accounts/$accountId"
    }

    private fun deleteSessionFiles(accountId: String) {
        val base = MagesPaths.storeDir()
        runCatching { deleteDirectory("$base/accounts/$accountId.session.json") }
        runCatching { deleteDirectory("$base/accounts/$accountId.session.tmp") }
    }
}
