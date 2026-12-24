package com.deltadeck.manager

import android.app.Application
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

enum class Screen { LOADING, SETUP, LOGIN, LOGGED_IN }

data class UiState(
    val screen: Screen = Screen.LOADING,
    val clientId: String = "",
    /** Set only while a login is running. */
    val status: String? = null,
    val userCode: String? = null,
    val verificationUri: String? = null,
    val error: String? = null,
    /** Shown on the logged-in screen only. */
    val account: AccountState = AccountState.Loading,
    /** The repository whose detail screen is open, or null while the list is shown. */
    val openRepo: GitHubRepo? = null,
    val detail: DetailState = DetailState.Loading,
)

sealed interface AccountState {
    data object Loading : AccountState
    data class Failed(val message: String) : AccountState
    data class Loaded(val user: GitHubUser, val repos: List<GitHubRepo>) : AccountState
}

sealed interface DetailState {
    data object Loading : DetailState
    data class Failed(val message: String) : DetailState
    data class Loaded(
        /** Null when nothing has been released yet. */
        val release: GitHubRelease?,
        val runs: List<GitHubRun>,
        /** Null when this login isn't allowed to see them. */
        val secretNames: Set<String>?,
        /** Null when this login isn't allowed to see them. */
        val workflows: List<GitHubWorkflow>?,
    ) : DetailState
}

/** Lives longer than the activity, so rotating the phone doesn't interrupt a login. */
class MainViewModel(application: Application) : AndroidViewModel(application) {
    private val settings = SettingsStore(application)
    private val auth = GitHubAuth()
    private val api = GitHubApi()
    private var loginJob: Job? = null
    private var accountJob: Job? = null
    private var detailJob: Job? = null

    var ui by mutableStateOf(UiState())
        private set

    init {
        viewModelScope.launch {
            ui = try {
                val clientId = settings.clientId()
                val screen = when {
                    settings.token() != null -> Screen.LOGGED_IN
                    clientId.isNotEmpty() -> Screen.LOGIN
                    else -> Screen.SETUP
                }
                UiState(screen, clientId)
            } catch (_: IOException) {
                UiState(Screen.SETUP, error = "Couldn't read the saved settings.")
            }
            if (ui.screen == Screen.LOGGED_IN) refreshAccount()
        }
    }

    fun saveClientId(clientId: String) {
        viewModelScope.launch {
            ui = try {
                settings.saveClientId(clientId)
                UiState(Screen.LOGIN, clientId)
            } catch (_: IOException) {
                ui.copy(error = "Couldn't save the Client ID.")
            }
        }
    }

    fun startLogin() {
        loginJob?.cancel()
        ui = UiState(Screen.LOGIN, ui.clientId, status = "Asking GitHub for a code...")
        loginJob = viewModelScope.launch {
            val token = try {
                val code = auth.requestDeviceCode(ui.clientId)
                ui = ui.copy(
                    userCode = code.userCode,
                    verificationUri = code.verificationUri,
                    status = "Waiting for you to approve on GitHub...",
                )
                auth.waitForToken(ui.clientId, code) { ui = ui.copy(status = it) }
            } catch (e: GitHubAuthException) {
                loginFailed(e.message)
                return@launch
            } catch (_: IOException) {
                loginFailed("Couldn't get an answer from GitHub. Check your internet connection and try again.")
                return@launch
            }
            try {
                settings.saveToken(token)
                ui = UiState(Screen.LOGGED_IN, ui.clientId)
                refreshAccount()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Keystore failures come as several unrelated exception types.
                loginFailed("GitHub approved the login, but this phone couldn't save the token securely.")
            }
        }
    }

    /** Stops polling and returns to the Start button. */
    fun cancelLogin() {
        loginJob?.cancel()
        ui = UiState(Screen.LOGIN, ui.clientId)
    }

    fun changeClientId() {
        loginJob?.cancel()
        ui = UiState(Screen.SETUP, ui.clientId)
    }

    /** Loads the user and repositories. */
    fun refreshAccount() {
        accountJob?.cancel()
        ui = ui.copy(account = AccountState.Loading)
        accountJob = viewModelScope.launch {
            val account = withToken<AccountState>(AccountState::Failed) { token ->
                AccountState.Loaded(api.user(token), api.repos(token))
            }
            ui = ui.copy(account = account)
        }
    }

    fun openRepo(repo: GitHubRepo) {
        ui = ui.copy(openRepo = repo)
        refreshDetail()
    }

    /** Loads everything the detail screen shows about the open repository. */
    fun refreshDetail() {
        val repo = ui.openRepo ?: return
        detailJob?.cancel()
        ui = ui.copy(detail = DetailState.Loading)
        detailJob = viewModelScope.launch {
            val detail = withToken<DetailState>(DetailState::Failed) { token ->
                DetailState.Loaded(
                    release = api.latestRelease(token, repo.fullName),
                    runs = api.recentRuns(token, repo.fullName),
                    secretNames = api.secretNames(token, repo.fullName),
                    workflows = api.workflows(token, repo.fullName),
                )
            }
            ui = ui.copy(detail = detail)
        }
    }

    /** Back to the list, which is still loaded. */
    fun closeRepo() {
        detailJob?.cancel()
        ui = ui.copy(openRepo = null)
    }

    /** Stops polling and loading, and deletes the saved token. */
    fun logout() {
        loginJob?.cancel()
        accountJob?.cancel()
        viewModelScope.launch {
            ui = try {
                settings.clearToken()
                UiState(Screen.LOGIN, ui.clientId)
            } catch (_: IOException) {
                ui.copy(account = AccountState.Failed("Couldn't delete the saved token. Try again."))
            }
        }
    }

    fun showError(message: String) {
        ui = ui.copy(error = message)
    }

    /**
     * Runs [load] with the decrypted token, turning any failure into a message for the user.
     * The token is only passed to [load]; it must never end up in [ui].
     */
    private suspend fun <T> withToken(failed: (String) -> T, load: suspend (token: String) -> T): T =
        try {
            val token = settings.token()
            if (token == null) {
                failed("This phone can't read the saved login. Log out and log in again.")
            } else {
                load(token)
            }
        } catch (e: GitHubApiException) {
            failed(
                if (e.statusCode == 401) {
                    "GitHub rejected the saved login. Log out and log in again."
                } else {
                    "GitHub answered with error ${e.statusCode}. Press Refresh to try again."
                },
            )
        } catch (_: IOException) {
            failed("Couldn't get an answer from GitHub. Press Refresh to try again.")
        }

    private fun loginFailed(message: String?) {
        ui = UiState(Screen.LOGIN, ui.clientId, error = message)
    }
}
