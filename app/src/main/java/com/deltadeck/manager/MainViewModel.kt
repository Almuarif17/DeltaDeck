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
)

/** Lives longer than the activity, so rotating the phone doesn't interrupt a login. */
class MainViewModel(application: Application) : AndroidViewModel(application) {
    private val settings = SettingsStore(application)
    private val auth = GitHubAuth()
    private var loginJob: Job? = null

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

    /** Stops polling and deletes the saved token. */
    fun logout() {
        loginJob?.cancel()
        viewModelScope.launch {
            ui = try {
                settings.clearToken()
                UiState(Screen.LOGIN, ui.clientId)
            } catch (_: IOException) {
                ui.copy(error = "Couldn't delete the saved token. Try again.")
            }
        }
    }

    fun showError(message: String) {
        ui = ui.copy(error = message)
    }

    private fun loginFailed(message: String?) {
        ui = UiState(Screen.LOGIN, ui.clientId, error = message)
    }
}
