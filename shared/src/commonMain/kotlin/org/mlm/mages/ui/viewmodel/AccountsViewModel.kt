package org.mlm.mages.ui.viewmodel

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.receiveAsFlow
import mages.shared.generated.resources.*
import org.mlm.mages.MatrixService
import org.mlm.mages.matrix.SessionExpiredException
import org.mlm.mages.accounts.AccountStore
import org.mlm.mages.accounts.MatrixAccount
import org.jetbrains.compose.resources.getString
import mages.shared.generated.resources.Res

data class AccountsUiState(
    val accounts: List<MatrixAccount> = emptyList(),
    val activeAccountId: String? = null,
    val isSwitching: Boolean = false,
    val error: String? = null
)

class AccountsViewModel(
    private val service: MatrixService,
    private val accountStore: AccountStore
) : BaseViewModel<AccountsUiState>(AccountsUiState()) {

    sealed class Event {
        data object AccountSwitched : Event()
        data object AccountRemoved : Event()
        data object AddAccountRequested : Event()
        data class ShowError(val message: String) : Event()
        data class SessionExpired(val account: MatrixAccount) : Event()
    }

    private val _events = Channel<Event>(Channel.BUFFERED)
    val events = _events.receiveAsFlow()

    init {
        launch {
            accountStore.accounts.collect { accounts ->
                updateState { copy(accounts = accounts) }
            }
        }

        launch {
            accountStore.activeAccountId.collect { id ->
                updateState { copy(activeAccountId = id) }
            }
        }
    }

    fun switchAccount(account: MatrixAccount) {
        if (account.id == currentState.activeAccountId) return
        if (!account.isTokenValid) {
            launch { _events.send(Event.SessionExpired(account)) }
            return
        }

        launch(onError = { t ->
            updateState { copy(isSwitching = false, error = t.message) }
            launch { _events.send(Event.ShowError(t.message ?: getString(Res.string.failed_to_switch_account))) }
        }) {
            updateState { copy(isSwitching = true, error = null) }

            val result = service.switchAccount(account)

            updateState { copy(isSwitching = false) }

            if (result.isSuccess) {
                _events.send(Event.AccountSwitched)
            } else if (result.exceptionOrNull() is SessionExpiredException) {
                _events.send(Event.SessionExpired(account))
            } else {
                _events.send(Event.ShowError(result.toUserMessage(getString(Res.string.failed_to_switch_to_account, account.userId))))
            }
        }
    }

    fun removeAccount(account: MatrixAccount) {
        launch(onError = { t ->
            launch { _events.send(Event.ShowError(t.message ?: getString(Res.string.failed_to_remove_account))) }
        }) {
            service.removeAccount(account.id)
            _events.send(Event.AccountRemoved)
        }
    }

    fun addAccount() {
        launch {
            _events.send(Event.AddAccountRequested)
        }
    }

    fun clearError() {
        updateState { copy(error = null) }
    }
}