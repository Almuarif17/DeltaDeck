package com.deltadeck.manager

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

class MainActivity : ComponentActivity() {
    private val viewModel: MainViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // targetSdk 35 is always edge-to-edge on Android 15+; match that on older versions.
        enableEdgeToEdge()
        setContent {
            MaterialTheme(
                colorScheme = if (isSystemInDarkTheme()) darkColorScheme() else lightColorScheme(),
            ) {
                App(viewModel, openPage = ::openVerificationPage)
            }
        }
    }

    private fun openVerificationPage(uri: String) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(uri)))
        } catch (_: ActivityNotFoundException) {
            viewModel.showError("No browser found. Open $uri on any device instead.")
        }
    }
}

@Composable
private fun App(viewModel: MainViewModel, openPage: (String) -> Unit) {
    val ui = viewModel.ui
    Scaffold { innerPadding ->
        Column(
            modifier = Modifier
                .padding(innerPadding)
                .verticalScroll(rememberScrollState())
                .padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(text = "DeltaDeck", style = MaterialTheme.typography.headlineMedium)
            when (ui.screen) {
                Screen.LOADING -> Text(text = "Loading...")
                Screen.SETUP -> SetupScreen(ui.clientId, onSave = viewModel::saveClientId)
                Screen.LOGIN -> LoginScreen(
                    ui = ui,
                    onStart = viewModel::startLogin,
                    onCancel = viewModel::cancelLogin,
                    onChangeClientId = viewModel::changeClientId,
                    openPage = openPage,
                )
                Screen.LOGGED_IN -> LoggedInScreen(
                    account = ui.account,
                    onRefresh = viewModel::refreshAccount,
                    onLogout = viewModel::logout,
                )
            }
            ui.error?.let { Text(text = it, color = MaterialTheme.colorScheme.error) }
        }
    }
}

@Composable
private fun SetupScreen(savedClientId: String, onSave: (String) -> Unit) {
    var clientId by rememberSaveable { mutableStateOf(savedClientId) }
    Text(text = "Enter the Client ID of your GitHub OAuth app. Device Flow must be enabled in its settings.")
    OutlinedTextField(
        value = clientId,
        onValueChange = { clientId = it },
        modifier = Modifier.fillMaxWidth(),
        label = { Text(text = "Client ID") },
        keyboardOptions = KeyboardOptions(autoCorrectEnabled = false),
        singleLine = true,
    )
    Button(onClick = { onSave(clientId.trim()) }, enabled = clientId.isNotBlank()) {
        Text(text = "Save")
    }
}

@Composable
private fun LoginScreen(
    ui: UiState,
    onStart: () -> Unit,
    onCancel: () -> Unit,
    onChangeClientId: () -> Unit,
    openPage: (String) -> Unit,
) {
    if (ui.status == null) {
        Text(text = "Log in with GitHub to continue.")
        Button(onClick = onStart) { Text(text = "Start") }
        TextButton(onClick = onChangeClientId) { Text(text = "Change Client ID") }
        return
    }
    if (ui.userCode != null && ui.verificationUri != null) {
        Text(text = "Enter this code at ${ui.verificationUri}")
        SelectionContainer {
            Text(text = ui.userCode, style = MaterialTheme.typography.displayMedium)
        }
        Button(onClick = { openPage(ui.verificationUri) }) { Text(text = "Open verification page") }
    }
    Text(text = ui.status)
    OutlinedButton(onClick = onCancel) { Text(text = "Cancel") }
}

@Composable
private fun LoggedInScreen(account: AccountState, onRefresh: () -> Unit, onLogout: () -> Unit) {
    // Something is shown here in every state, so the buttons don't jump during a refresh.
    when (account) {
        AccountState.Loading -> Text(text = "Loading...", style = MaterialTheme.typography.titleLarge)
        is AccountState.Failed -> Text(text = account.message, color = MaterialTheme.colorScheme.error)
        is AccountState.Loaded -> {
            val name = account.user.name?.let { " ($it)" }.orEmpty()
            Text(text = "@${account.user.login}$name", style = MaterialTheme.typography.titleLarge)
        }
    }
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Button(onClick = onRefresh) { Text(text = "Refresh") }
        OutlinedButton(onClick = onLogout) { Text(text = "Logout") }
    }
    if (account is AccountState.Loaded) {
        if (account.repos.isEmpty()) Text(text = "No repositories yet")
        account.repos.forEach { RepoRow(it) }
    }
}

@Composable
private fun RepoRow(repo: GitHubRepo) {
    val visibility = if (repo.isPrivate) "Private" else "Public"
    val updated = repo.updatedAt?.let { ", updated ${it.take(10)}" }.orEmpty()
    Column {
        Text(text = repo.name, style = MaterialTheme.typography.titleMedium)
        Text(text = visibility + updated, style = MaterialTheme.typography.bodyMedium)
    }
}
