package com.deltadeck.manager

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.launch

/** The repository secrets a signed Android release needs. */
private val SIGNING_SECRETS = listOf(
    "ANDROID_KEYSTORE_BASE64",
    "ANDROID_KEYSTORE_PASSWORD",
    "ANDROID_KEY_ALIAS",
    "ANDROID_KEY_PASSWORD",
)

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
                App(
                    viewModel = viewModel,
                    openPage = ::openVerificationPage,
                    onAutoCheckChanged = ::changeAutoCheck,
                    onAutoCheckPermissionDenied = ::autoCheckPermissionDenied,
                )
            }
        }
        handleOpenUpdatesIntent()
    }

    override fun onStart() {
        super.onStart()
        viewModel.onStart()
        syncAutoCheckWork()
    }

    override fun onResume() {
        super.onResume()
        viewModel.onResume()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleOpenUpdatesIntent()
    }

    private fun handleOpenUpdatesIntent() {
        if (!intent.getBooleanExtra("open_updates", false)) return
        intent.removeExtra("open_updates")
        viewModel.openAppUpdates()
    }

    /** Re-assert the unique periodic work without creating an Application class. */
    private fun syncAutoCheckWork() {
        lifecycleScope.launch {
            val enabled = try {
                SettingsStore(this@MainActivity).autoCheckEnabled()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Exception) {
                false
            }
            if (enabled) enqueueAutoCheck() else cancelAutoCheck()
        }
    }

    private fun changeAutoCheck(enabled: Boolean) {
        if (enabled) enqueueAutoCheck() else cancelAutoCheck()
        viewModel.setAutoCheckEnabled(enabled)
    }

    private fun autoCheckPermissionDenied() {
        cancelAutoCheck()
        viewModel.autoCheckPermissionDenied()
    }

    private fun enqueueAutoCheck() {
        val request = PeriodicWorkRequestBuilder<UpdateCheckWorker>(24, TimeUnit.HOURS)
            .setConstraints(
                Constraints.Builder()
                    .setRequiredNetworkType(NetworkType.CONNECTED)
                    .build(),
            )
            .build()
        WorkManager.getInstance(this).enqueueUniquePeriodicWork(
            "delta-auto-check",
            ExistingPeriodicWorkPolicy.KEEP,
            request,
        )
    }

    private fun cancelAutoCheck() {
        WorkManager.getInstance(this).cancelUniqueWork("delta-auto-check")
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
private fun App(
    viewModel: MainViewModel,
    openPage: (String) -> Unit,
    onAutoCheckChanged: (Boolean) -> Unit,
    onAutoCheckPermissionDenied: () -> Unit,
) {
    val ui = viewModel.ui
    // Kept outside the branches below, so Back returns to the same place in each screen.
    val scrollState = rememberScrollState()
    val repoScrollState = rememberScrollState()
    if (!ui.showAppUpdates && ui.openRun != null) {
        RunDetailScreen(
            state = ui.runDetail,
            onBack = viewModel::closeRun,
            onRefresh = viewModel::refreshRun,
        )
        return
    }
    if (!ui.showAppUpdates && ui.openRepo != null) {
        DetailScreen(
            repo = ui.openRepo,
            detail = ui.detail,
            trigger = ui.trigger,
            releaseTag = ui.releaseTag,
            onTrigger = viewModel::askToTrigger,
            onCancelTrigger = viewModel::cancelTrigger,
            onConfirmTrigger = viewModel::confirmTrigger,
            onValueChangeTrigger = viewModel::updateTriggerValue,
            onCreateTag = viewModel::askToCreateTag,
            onCancelCreateTag = viewModel::cancelCreateTag,
            onConfirmCreateTag = viewModel::confirmCreateTag,
            onTagChange = viewModel::updateReleaseTag,
            onVersionCodeChange = viewModel::updateVersionCode,
            onBack = viewModel::closeRepo,
            onRefresh = viewModel::refreshDetail,
            onOpenRun = viewModel::openRun,
            scrollState = repoScrollState,
            releaseNotes = ui.releaseNotes,
            copiedAssetName = ui.copiedAssetName,
            onCopyAsset = viewModel::copyReleaseAsset,
            onEditNotes = viewModel::askToEditNotes,
            onCancelEditNotes = viewModel::cancelEditNotes,
            onSaveNotes = viewModel::saveReleaseNotes,
            onNotesChange = viewModel::updateReleaseNotes,
            onUpdateOwnRepo = viewModel::updateOwnRepo,
            error = ui.error,
        )
        return
    }
    Scaffold { innerPadding ->
        Column(
            modifier = Modifier
                .padding(innerPadding)
                .verticalScroll(scrollState)
                .padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(text = "DeltaDeck", style = MaterialTheme.typography.headlineMedium)
            if (ui.showAppUpdates) {
                TextButton(onClick = viewModel::closeAppUpdates) {
                    Text(text = "Back")
                }
            }
            SelfUpdateSection(
                state = viewModel.updateState,
                onCheck = viewModel::checkForUpdates,
                appUpdatesBusy = viewModel.appUpdateState.busy,
                onDismissSignerBlock = viewModel::dismissSignerBlock,
                onSignerBlockError = viewModel::showSignerBlockError,
            )
            when {
                ui.showAppUpdates || ui.screen == Screen.LOGGED_IN -> LoggedInScreen(
                    account = ui.account,
                    onOpenRepo = viewModel::openRepo,
                    onRefresh = viewModel::refreshAccount,
                    onLogout = viewModel::logout,
                    appUpdates = viewModel.appUpdateState,
                    selfUpdateBusy = viewModel.updateState.busy,
                    onCheckAppUpdates = viewModel::checkAppUpdates,
                    onUpdateApp = viewModel::updateApp,
                    onDismissSignerBlock = viewModel::dismissSignerBlock,
                    onSignerBlockError = viewModel::showSignerBlockError,
                    onLinkInputChange = viewModel::updateLinkInput,
                    onUpdateFromLink = viewModel::updateFromLink,
                    onCheckRepository = viewModel::checkRepoLink,
                    onRepoInputChange = viewModel::updateRepoInput,
                    onSaveCheckedRepo = viewModel::saveCheckedRepo,
                    onUpdateCheckedRepo = viewModel::updateCheckedRepo,
                    onConfirmPreview = viewModel::confirmPreview,
                    onCancelPreview = viewModel::cancelPreview,
                    onOpenReleaseNotes = openPage,
                    onAddLink = viewModel::addLink,
                    onRemoveSavedSource = viewModel::removeSavedSource,
                    onCustomIndexInputChange = viewModel::updateCustomIndexInput,
                    onSaveCustomIndex = viewModel::saveCustomIndex,
                    onClearCustomIndex = viewModel::clearCustomIndex,
                    onImportPackage = viewModel::importPackage,
                    onDownloadPendingImport = viewModel::downloadPendingImport,
                    onImportPatch = viewModel::importPatch,
                    onImportApk = viewModel::importApk,
                    onConfirmApkImport = viewModel::confirmApkImport,
                    onCancelApkImport = viewModel::cancelApkImport,
                    onAutoCheckChanged = onAutoCheckChanged,
                    onAutoCheckPermissionDenied = onAutoCheckPermissionDenied,
                )
                ui.screen == Screen.LOADING -> Text(text = "Loading...")
                ui.screen == Screen.SETUP -> SetupScreen(ui.clientId, onSave = viewModel::saveClientId)
                ui.screen == Screen.LOGIN -> LoginScreen(
                    ui = ui,
                    onStart = viewModel::startLogin,
                    onCancel = viewModel::cancelLogin,
                    onChangeClientId = viewModel::changeClientId,
                    openPage = openPage,
                )
            }
            ui.error?.let { Text(text = it, color = MaterialTheme.colorScheme.error) }
        }
    }
}

@Composable
private fun SelfUpdateSection(
    state: SelfUpdateState,
    onCheck: () -> Unit,
    appUpdatesBusy: Boolean,
    onDismissSignerBlock: () -> Unit,
    onSignerBlockError: (String) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(text = state.currentVersion, style = MaterialTheme.typography.bodyMedium)
        Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Button(onClick = onCheck, enabled = !state.busy && !appUpdatesBusy) {
                Text(text = "Check for updates")
            }
            if (state.busy) {
                CircularProgressIndicator(modifier = Modifier.size(20.dp))
            }
        }
        state.status?.let { status ->
            Text(text = status, style = MaterialTheme.typography.bodyMedium)
        }
        state.signerBlockPackage?.let { packageName ->
            SignerBlockWarning(
                packageName = packageName,
                onDismiss = onDismissSignerBlock,
                onError = onSignerBlockError,
            )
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
private fun LoggedInScreen(
    account: AccountState,
    onOpenRepo: (GitHubRepo) -> Unit,
    onRefresh: () -> Unit,
    onLogout: () -> Unit,
    appUpdates: AppUpdateState,
    selfUpdateBusy: Boolean,
    onCheckAppUpdates: () -> Unit,
    onUpdateApp: (AppUpdateRow) -> Unit,
    onDismissSignerBlock: () -> Unit,
    onSignerBlockError: (String) -> Unit,
    onLinkInputChange: (String) -> Unit,
    onUpdateFromLink: () -> Unit,
    onCheckRepository: () -> Unit,
    onRepoInputChange: (String) -> Unit,
    onSaveCheckedRepo: () -> Unit,
    onUpdateCheckedRepo: () -> Unit,
    onConfirmPreview: () -> Unit,
    onCancelPreview: () -> Unit,
    onOpenReleaseNotes: (String) -> Unit,
    onAddLink: () -> Unit,
    onRemoveSavedSource: (SavedLinkSource) -> Unit,
    onCustomIndexInputChange: (String) -> Unit,
    onSaveCustomIndex: () -> Unit,
    onClearCustomIndex: () -> Unit,
    onImportPackage: (Uri) -> Unit,
    onDownloadPendingImport: () -> Unit,
    onImportPatch: (Uri) -> Unit,
    onImportApk: (Uri) -> Unit,
    onConfirmApkImport: () -> Unit,
    onCancelApkImport: () -> Unit,
    onAutoCheckChanged: (Boolean) -> Unit,
    onAutoCheckPermissionDenied: () -> Unit,
) {
    // This is below SelfUpdateSection in App, including its status line.
    AppUpdatesSection(
        state = appUpdates,
        selfUpdateBusy = selfUpdateBusy,
        onCheck = onCheckAppUpdates,
        onUpdate = onUpdateApp,
        onDismissSignerBlock = onDismissSignerBlock,
        onSignerBlockError = onSignerBlockError,
        onLinkInputChange = onLinkInputChange,
        onUpdateFromLink = onUpdateFromLink,
        onCheckRepository = onCheckRepository,
        onRepoInputChange = onRepoInputChange,
        onSaveCheckedRepo = onSaveCheckedRepo,
        onUpdateCheckedRepo = onUpdateCheckedRepo,
        onConfirmPreview = onConfirmPreview,
        onCancelPreview = onCancelPreview,
        onOpenReleaseNotes = onOpenReleaseNotes,
        onAddLink = onAddLink,
        onRemoveSavedSource = onRemoveSavedSource,
        onCustomIndexInputChange = onCustomIndexInputChange,
        onSaveCustomIndex = onSaveCustomIndex,
        onClearCustomIndex = onClearCustomIndex,
        onImportPackage = onImportPackage,
        onDownloadPendingImport = onDownloadPendingImport,
        onImportPatch = onImportPatch,
        onImportApk = onImportApk,
        onConfirmApkImport = onConfirmApkImport,
        onCancelApkImport = onCancelApkImport,
        onAutoCheckChanged = onAutoCheckChanged,
        onAutoCheckPermissionDenied = onAutoCheckPermissionDenied,
    )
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
        account.repos.forEach { repo -> RepoRow(repo, onClick = { onOpenRepo(repo) }) }
    }
}

@Composable
private fun AppUpdatesSection(
    state: AppUpdateState,
    selfUpdateBusy: Boolean,
    onCheck: () -> Unit,
    onUpdate: (AppUpdateRow) -> Unit,
    onDismissSignerBlock: () -> Unit,
    onSignerBlockError: (String) -> Unit,
    onLinkInputChange: (String) -> Unit,
    onUpdateFromLink: () -> Unit,
    onCheckRepository: () -> Unit,
    onRepoInputChange: (String) -> Unit,
    onSaveCheckedRepo: () -> Unit,
    onUpdateCheckedRepo: () -> Unit,
    onConfirmPreview: () -> Unit,
    onCancelPreview: () -> Unit,
    onOpenReleaseNotes: (String) -> Unit,
    onAddLink: () -> Unit,
    onRemoveSavedSource: (SavedLinkSource) -> Unit,
    onCustomIndexInputChange: (String) -> Unit,
    onSaveCustomIndex: () -> Unit,
    onClearCustomIndex: () -> Unit,
    onImportPackage: (Uri) -> Unit,
    onDownloadPendingImport: () -> Unit,
    onImportPatch: (Uri) -> Unit,
    onImportApk: (Uri) -> Unit,
    onConfirmApkImport: () -> Unit,
    onCancelApkImport: () -> Unit,
    onAutoCheckChanged: (Boolean) -> Unit,
    onAutoCheckPermissionDenied: () -> Unit,
) {
    val packageLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) onImportPackage(uri)
    }
    val jsonLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) onImportPackage(uri)
    }
    val patchLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) onImportPatch(uri)
    }
    val apkLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) onImportApk(uri)
    }
    val context = LocalContext.current
    var pendingAutoCheckPermission by rememberSaveable { mutableStateOf(false) }
    var pendingRemovalUrl by rememberSaveable { mutableStateOf<String?>(null) }
    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (pendingAutoCheckPermission) {
            pendingAutoCheckPermission = false
            if (granted) onAutoCheckChanged(true) else onAutoCheckPermissionDenied()
        }
    }
    val onAutoCheckToggle: (Boolean) -> Unit = { checked ->
        if (checked && Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS,
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            pendingAutoCheckPermission = true
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            onAutoCheckChanged(checked)
        }
    }
    val enabled = !state.busy && !selfUpdateBusy
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(text = "App updates", style = MaterialTheme.typography.titleMedium)
        Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Button(onClick = onCheck, enabled = enabled) {
                Text(text = "Check app updates")
            }
            if (state.busy) {
                CircularProgressIndicator(modifier = Modifier.size(20.dp))
            }
        }
        state.status?.let { status ->
            Text(text = status, style = MaterialTheme.typography.bodyMedium)
        }
        state.importConfirmation?.let { confirmation ->
            if (state.status != confirmation) {
                Text(text = confirmation, style = MaterialTheme.typography.bodyMedium)
            }
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "Auto-check in background (about once a day)",
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.weight(1f),
            )
            Switch(
                checked = state.autoCheckEnabled,
                onCheckedChange = onAutoCheckToggle,
                enabled = enabled && !pendingAutoCheckPermission,
            )
        }
        Text(
            text = "Checks only — patches download only when you tap Update.",
            style = MaterialTheme.typography.bodySmall,
        )
        Text(
            text = "Android may defer background checks under battery saver.",
            style = MaterialTheme.typography.bodySmall,
        )
        state.signerBlockPackage?.let { packageName ->
            SignerBlockWarning(
                packageName = packageName,
                onDismiss = onDismissSignerBlock,
                onError = onSignerBlockError,
            )
        }

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(text = "Add & check repository", style = MaterialTheme.typography.titleSmall)
                OutlinedTextField(
                    value = state.repoCheck.input,
                    onValueChange = onRepoInputChange,
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text(text = "Repository or release link") },
                    enabled = enabled,
                    singleLine = true,
                )
                Button(onClick = onCheckRepository, enabled = enabled) {
                    Text(text = "Check repository")
                }
                state.repoCheck.status?.let { status ->
                    Text(text = status, style = MaterialTheme.typography.bodySmall)
                }
                state.repoCheck.result?.let { result ->
                    RepoCheckResultCard(
                        result = result,
                        enabled = enabled,
                        onSave = onSaveCheckedRepo,
                        onUpdate = onUpdateCheckedRepo,
                    )
                }
            }
        }

        OutlinedTextField(
            value = state.linkInput,
            onValueChange = onLinkInputChange,
            modifier = Modifier.fillMaxWidth(),
            label = { Text(text = "Update from link or saved source") },
            enabled = enabled,
            singleLine = true,
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = onUpdateFromLink, enabled = enabled) {
                Text(text = "Update from link")
            }
            OutlinedButton(onClick = onAddLink, enabled = enabled) {
                Text(text = "Save link")
            }
        }
        Text(
            text = "Only load links or packages from publishers you trust. DeltaDeck verifies the signing key and file hashes, not the publisher's intentions.",
            style = MaterialTheme.typography.bodySmall,
        )
        Text(text = "Saved links", style = MaterialTheme.typography.titleSmall)
        if (state.savedSources.isEmpty()) {
            Text(text = "None saved yet.", style = MaterialTheme.typography.bodyMedium)
        }
        state.savedSources.forEach { source ->
            val matchingRows = state.rows.filter { row ->
                state.savedSourcePackages[row.entry.packageName] == source.url
            }
            if (matchingRows.isEmpty()) {
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = source.label.ifBlank { source.url },
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    Text(text = savedSourceTail(source.url), style = MaterialTheme.typography.bodySmall)
                }
            } else {
                matchingRows.forEach { row ->
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            text = row.entry.displayName.ifBlank { row.entry.packageName },
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        Text(text = savedSourceTail(source.url), style = MaterialTheme.typography.bodySmall)
                        Button(onClick = { onUpdate(row) }, enabled = enabled) {
                            Text(text = "Update")
                        }
                    }
                }
            }
            TextButton(
                onClick = { pendingRemovalUrl = source.url },
                enabled = enabled,
            ) {
                Text(text = "Remove")
            }
        }
        state.savedSources.firstOrNull { it.url == pendingRemovalUrl }?.let { source ->
            AlertDialog(
                onDismissRequest = { pendingRemovalUrl = null },
                title = { Text(text = "Remove saved link?") },
                text = { Text(text = "Are you sure you want to remove this saved link?") },
                confirmButton = {
                    TextButton(
                        onClick = {
                            onRemoveSavedSource(source)
                            pendingRemovalUrl = null
                        },
                    ) {
                        Text(text = "Remove")
                    }
                },
                dismissButton = {
                    TextButton(onClick = { pendingRemovalUrl = null }) {
                        Text(text = "Cancel")
                    }
                },
            )
        }

        OutlinedTextField(
            value = state.customIndexInput,
            onValueChange = onCustomIndexInputChange,
            modifier = Modifier.fillMaxWidth(),
            label = { Text(text = "Custom index URL (optional)") },
            enabled = enabled,
            singleLine = true,
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = onSaveCustomIndex, enabled = enabled) { Text(text = "Save") }
            TextButton(onClick = onClearCustomIndex, enabled = enabled) { Text(text = "Clear") }
        }

        Text(text = "Import", style = MaterialTheme.typography.titleSmall)
        Button(
            onClick = { packageLauncher.launch(arrayOf("*/*")) },
            enabled = enabled,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(text = "Import update package… (ZIP)")
        }
        OutlinedButton(
            onClick = { jsonLauncher.launch(arrayOf("application/json")) },
            enabled = enabled,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(text = "Import update.json…")
        }
        OutlinedButton(
            onClick = { apkLauncher.launch(arrayOf("application/vnd.android.package-archive")) },
            enabled = enabled,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(text = "Import APK file…")
        }

        state.pendingImport?.let { pending ->
            val manifest = pending.manifest
            val current = pending.currentVersionName?.let { "$it (${pending.currentVersionCode})" }
                ?: "not installed"
            Text(
                text = "Imported target: $current -> ${manifest.versionName} (${manifest.versionCode})",
                style = MaterialTheme.typography.bodyMedium,
            )
            if (!pending.singleFilePackage) {
                Button(onClick = onDownloadPendingImport, enabled = enabled) {
                    Text(text = "Download patch & update")
                }
                OutlinedButton(
                    onClick = { patchLauncher.launch(arrayOf("*/*")) },
                    enabled = enabled,
                ) {
                    Text(text = "Choose patch file…")
                }
            }
        }
        state.pendingApk?.let { apk ->
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(text = "APK ready to confirm", style = MaterialTheme.typography.titleMedium)
                    Text(text = "Package: ${apk.packageName}")
                    Text(text = "Version: ${apk.versionName} (${apk.versionCode})")
                    Text(text = "Signer SHA-256: ${apk.signerSha256 ?: "unavailable"}")
                    if (!apk.hasSignerReference) {
                        Text(text = "No installed app or imported manifest signer is available to verify.")
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(
                            onClick = onConfirmApkImport,
                            enabled = enabled && apk.signerMatches,
                        ) {
                            Text(text = "Confirm install")
                        }
                        OutlinedButton(onClick = onCancelApkImport, enabled = enabled) {
                            Text(text = "Cancel")
                        }
                    }
                }
            }
        }

        state.rows.forEach { row ->
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                val sourceTag = if (state.savedSourcePackages.containsKey(row.entry.packageName)) {
                    " · via your link"
                } else {
                    ""
                }
                Text(text = row.label + sourceTag, style = MaterialTheme.typography.bodyMedium)
                Button(onClick = { onUpdate(row) }, enabled = enabled) {
                    Text(text = "Update")
                }
            }
        }

        state.pendingPreview?.let { pending ->
            val plan = pending.plan
            val installed = plan.installedVersionCode?.let { code ->
                "${plan.installedVersionName ?: "?"} ($code)"
            } ?: "not installed"
            AlertDialog(
                onDismissRequest = onCancelPreview,
                title = { Text(text = "Update preview") },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(text = plan.appName, style = MaterialTheme.typography.titleSmall)
                        Text(
                            text = "Installed $installed → Target " +
                                "${plan.targetVersionName} (${plan.targetVersionCode})",
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        if (plan.isLatest) {
                            Text(text = "Already on the latest version.")
                        } else {
                            Text(text = previewMethodLabel(plan))
                        }
                        Text(
                            text = plan.signerLine,
                            color = if (plan.signer == UpdatePreviewSigner.BLOCKED) {
                                MaterialTheme.colorScheme.error
                            } else {
                                MaterialTheme.colorScheme.onSurface
                            },
                        )
                        plan.releaseNotesUrl?.let { url ->
                            TextButton(onClick = { onOpenReleaseNotes(url) }) {
                                Text(text = "Release notes")
                            }
                        }
                    }
                },
                confirmButton = {
                    if (plan.canConfirm) {
                        Button(onClick = onConfirmPreview, enabled = !selfUpdateBusy) {
                            Text(text = "Update")
                        }
                    }
                },
                dismissButton = {
                    TextButton(onClick = onCancelPreview) {
                        Text(text = "Not now")
                    }
                },
            )
        }
    }
}

@Composable
private fun RepoCheckResultCard(
    result: RepoCheckResult,
    enabled: Boolean,
    onSave: () -> Unit,
    onUpdate: () -> Unit,
) {
    val resolution = result.resolution
    val manifest = resolution.manifest
    val entries = resolution.indexEntries
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        AssistChip(
            onClick = {},
            enabled = false,
            label = { Text(text = result.pinLabel) },
        )
        Text(text = result.displayName, style = MaterialTheme.typography.titleSmall)
        Text(text = "Normalized: ${resolution.url}", style = MaterialTheme.typography.bodySmall)
        if (manifest != null) {
            Text(text = "Package: ${manifest.packageName}", style = MaterialTheme.typography.bodySmall)
            Text(
                text = "Version: ${manifest.versionName} (${manifest.versionCode})",
                style = MaterialTheme.typography.bodyMedium,
            )
            val stamp = manifest.signerCertSha256?.trim()?.takeIf { it.isNotEmpty() }
            if (stamp != null) {
                Text(text = "Signer stamp ✓ ${stamp.take(12)}", style = MaterialTheme.typography.bodySmall)
            } else {
                Text(
                    text = "Not stamped - fresh installs can't be verified; updates still verify against the installed app",
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            Text(text = "Full APK: ${formatMegabytes(manifest.fullApk.size)}", style = MaterialTheme.typography.bodySmall)
            if (manifest.patches.isEmpty()) {
                Text(text = "No patches listed.", style = MaterialTheme.typography.bodySmall)
            }
            manifest.patches.forEach { patch ->
                Text(
                    text = "From version ${patch.fromVersionCode}: ${formatMegabytes(patch.size)}",
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            result.coverageNote?.let { note ->
                Text(text = note, style = MaterialTheme.typography.bodySmall)
            }
        } else if (entries != null) {
            Text(text = "Index with ${entries.size} apps", style = MaterialTheme.typography.titleSmall)
            entries.forEach { entry ->
                Text(
                    text = entry.displayName.ifBlank { entry.packageName },
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = onSave, enabled = enabled) {
                Text(text = "Save link")
            }
            if (manifest != null) {
                Button(onClick = onUpdate, enabled = enabled) {
                    Text(text = "Update now")
                }
            }
        }
        if (entries != null) {
            Text(text = "Save, then Check app updates", style = MaterialTheme.typography.bodySmall)
        }
    }
}

private fun previewMethodLabel(plan: UpdatePreviewPlan): String = when (plan.method) {
    UpdatePreviewMethod.PATCH ->
        "Patch (${plan.patchSizeBytes?.let { humanSize(it) } ?: "size unavailable"})"
    UpdatePreviewMethod.FULL -> "Full (${humanSize(plan.fullSizeBytes)})"
    UpdatePreviewMethod.FRESH_INSTALL ->
        "Fresh install (full ${humanSize(plan.fullSizeBytes)})"
}

private fun formatMegabytes(bytes: Long): String = String.format(
    Locale.US,
    "%.1f MB",
    bytes.toDouble() / (1024.0 * 1024.0),
)

private fun savedSourceTail(url: String): String = url.substringAfterLast('/').ifBlank { url }

@Composable
private fun SignerBlockWarning(
    packageName: String,
    onDismiss: () -> Unit,
    onError: (String) -> Unit,
) {
    val context = LocalContext.current
    val packageManager = context.packageManager
    val appLabel = try {
        packageManager.getApplicationLabel(
            packageManager.getApplicationInfo(packageName, 0),
        ).toString()
    } catch (_: PackageManager.NameNotFoundException) {
        packageName
    }
    val isDeltaDeck = packageName == context.packageName
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = "Signing key mismatch — update stopped before downloading",
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.error,
            )
            Text(
                text = "\"$appLabel\" is signed by a different key than the update.\n" +
                    "Android cannot update it in place, so nothing was downloaded or installed and your data is untouched. " +
                    "To switch, first open the app and back up anything important inside it " +
                    "(DeltaDeck cannot back up another app's data), then uninstall the old app and install the new one.",
                style = MaterialTheme.typography.bodyMedium,
            )
            if (!isDeltaDeck) {
                Button(
                    onClick = {
                        try {
                            val intent = packageManager.getLaunchIntentForPackage(packageName)
                            if (intent == null) {
                                onError(packageName)
                            } else {
                                context.startActivity(intent)
                            }
                        } catch (_: ActivityNotFoundException) {
                            onError(packageName)
                        }
                    },
                ) {
                    Text(text = "Open installed app")
                }
                OutlinedButton(
                    onClick = {
                        try {
                            context.startActivity(
                                Intent(Intent.ACTION_DELETE, Uri.parse("package:$packageName")),
                            )
                        } catch (_: ActivityNotFoundException) {
                            onError(packageName)
                        }
                    },
                ) {
                    Text(text = "Uninstall old app…")
                }
            }
            TextButton(onClick = onDismiss) {
                Text(text = "Dismiss")
            }
        }
    }
}

@Composable
private fun RepoRow(repo: GitHubRepo, onClick: () -> Unit) {
    val visibility = if (repo.isPrivate) "Private" else "Public"
    val updated = repo.updatedAt?.let { ", updated ${it.take(10)}" }.orEmpty()
    Column(modifier = Modifier.fillMaxWidth().clickable(onClick = onClick)) {
        Text(text = repo.name, style = MaterialTheme.typography.titleMedium)
        Text(text = visibility + updated, style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
private fun DetailScreen(
    repo: GitHubRepo,
    detail: DetailState,
    trigger: TriggerState,
    releaseTag: ReleaseTagState,
    onTrigger: (GitHubWorkflow) -> Unit,
    onCancelTrigger: () -> Unit,
    onConfirmTrigger: () -> Unit,
    onValueChangeTrigger: (String, String) -> Unit,
    onCreateTag: () -> Unit,
    onCancelCreateTag: () -> Unit,
    onConfirmCreateTag: () -> Unit,
    onTagChange: (String) -> Unit,
    onVersionCodeChange: (String) -> Unit,
    onBack: () -> Unit,
    onRefresh: () -> Unit,
    onOpenRun: (GitHubRun) -> Unit = {},
    scrollState: ScrollState,
    releaseNotes: ReleaseNotesState = ReleaseNotesState(),
    copiedAssetName: String? = null,
    onCopyAsset: (GitHubReleaseAsset) -> Unit = {},
    onEditNotes: () -> Unit = {},
    onCancelEditNotes: () -> Unit = {},
    onSaveNotes: () -> Unit = {},
    onNotesChange: (String) -> Unit = {},
    onUpdateOwnRepo: () -> Unit = {},
    error: String? = null,
) {
    // The phone's own back gesture also returns to the list instead of closing the app.
    BackHandler(onBack = onBack)
    if (trigger is TriggerState.Confirming) {
        TriggerDialog(
            trigger = trigger,
            repo = repo,
            onCancel = onCancelTrigger,
            onConfirm = onConfirmTrigger,
            onValueChange = onValueChangeTrigger,
        )
    }
    if (releaseTag.dialogOpen) {
        ReleaseTagDialog(
            state = releaseTag,
            repo = repo,
            onCancel = onCancelCreateTag,
            onConfirm = onConfirmCreateTag,
        )
    }
    if (releaseNotes.dialogOpen) {
        ReleaseNotesDialog(
            state = releaseNotes,
            onCancel = onCancelEditNotes,
            onSave = onSaveNotes,
            onValueChange = onNotesChange,
        )
    }
    Scaffold { innerPadding ->
        Column(modifier = Modifier.padding(innerPadding).padding(horizontal = 24.dp)) {
            // Above the scrolling part, so Back stays visible however long the content is.
            Row(
                modifier = Modifier.padding(vertical = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                OutlinedButton(onClick = onBack, enabled = !releaseNotes.sending) {
                    Text(text = "Back")
                }
                Button(onClick = onRefresh, enabled = !releaseNotes.sending) {
                    Text(text = "Refresh")
                }
            }
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(scrollState)
                    .padding(bottom = 24.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(text = repo.fullName, style = MaterialTheme.typography.titleLarge)
                error?.let { message ->
                    Text(text = message, color = MaterialTheme.colorScheme.error)
                }
                when (detail) {
                    DetailState.Loading -> Text(text = "Loading...")
                    is DetailState.Failed -> Text(text = detail.message, color = MaterialTheme.colorScheme.error)
                    is DetailState.Loaded -> {
                        Text(text = "Latest release", style = MaterialTheme.typography.titleMedium)
                        if (detail.release == null) {
                            Text(text = "No releases yet")
                        } else {
                            ReleaseInfo(
                                release = detail.release,
                                savings = detail.releaseSavings,
                                notes = releaseNotes,
                                copiedAssetName = copiedAssetName,
                                onCopyAsset = onCopyAsset,
                                onEditNotes = onEditNotes,
                            )
                        }
                        if (detail.privateRepoUpdate) {
                            OutlinedButton(onClick = onUpdateOwnRepo) {
                                Text(text = "private release — use Import")
                            }
                        } else if (detail.ownRepoUpdateAvailable) {
                            Button(onClick = onUpdateOwnRepo) {
                                Text(text = "Update app")
                            }
                        }
                        Text(text = "Recent runs", style = MaterialTheme.typography.titleMedium)
                        if (detail.runs.isEmpty()) Text(text = "No workflow runs yet")
                        detail.runs.forEach { run -> RunRow(run, onClick = { onOpenRun(run) }) }
                        Text(text = "Signing secrets", style = MaterialTheme.typography.titleMedium)
                        SigningSecrets(detail.secretNames)
                        Text(text = "Workflows", style = MaterialTheme.typography.titleMedium)
                        when {
                            detail.workflows == null -> Text(text = "Workflows unavailable")
                            detail.workflows.isEmpty() -> Text(text = "No workflows found")
                            else -> detail.workflows.forEach { WorkflowRow(it, trigger, onTrigger = { onTrigger(it) }) }
                        }
                        ReleaseTagSection(
                            state = releaseTag,
                            onTagChange = onTagChange,
                            onVersionCodeChange = onVersionCodeChange,
                            onCreateTag = onCreateTag,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ReleaseInfo(
    release: GitHubRelease,
    savings: ReleaseSavings?,
    notes: ReleaseNotesState,
    copiedAssetName: String?,
    onCopyAsset: (GitHubReleaseAsset) -> Unit,
    onEditNotes: () -> Unit,
) {
    val title = if (release.name == release.tag) release.tag else "${release.name} (${release.tag})"
    val assets = if (release.assets.isNotEmpty()) {
        release.assets
    } else {
        release.assetNames.map { GitHubReleaseAsset(name = it, browserDownloadUrl = null) }
    }
    Column {
        Text(text = title)
        release.publishedAt?.let {
            Text(text = "Published ${it.take(10)}", style = MaterialTheme.typography.bodyMedium)
        }
        if (assets.isEmpty()) {
            Text(text = "No files attached", style = MaterialTheme.typography.bodyMedium)
        }
        assets.forEach { asset ->
            Column {
                Text(
                    text = asset.name,
                    modifier = if (asset.browserDownloadUrl == null) {
                        Modifier
                    } else {
                        Modifier.clickable { onCopyAsset(asset) }
                    },
                    style = MaterialTheme.typography.bodyMedium,
                )
                if (copiedAssetName == asset.name) {
                    Text(text = "Copied ${asset.name}", style = MaterialTheme.typography.bodyMedium)
                }
            }
        }
        savings?.let {
            Text(text = formatSavingsLine(it), style = MaterialTheme.typography.bodyMedium)
        }
        if (!notes.hideBody && release.body.isNotEmpty()) {
            Text(text = release.body)
        }
        notes.message?.let { message ->
            Text(
                text = message,
                color = if (notes.failed) MaterialTheme.colorScheme.error else Color.Unspecified,
            )
        }
        OutlinedButton(onClick = onEditNotes, enabled = !notes.sending) {
            Text(text = "Edit notes")
        }
    }
}

@Composable
private fun RunRow(run: GitHubRun, onClick: () -> Unit = {}) {
    // "completed / success" once finished, just "in progress" or "queued" before that.
    val state = listOfNotNull(run.status, run.conclusion).joinToString(" / ").replace('_', ' ')
    Column(modifier = Modifier.fillMaxWidth().clickable(onClick = onClick)) {
        Text(text = "${run.name} - $state")
        Text(
            text = "${run.event}, ${run.createdAt.take(10)}",
            style = MaterialTheme.typography.bodyMedium,
        )
    }
}

@Composable
private fun RunDetailScreen(
    state: RunDetailState,
    onBack: () -> Unit,
    onRefresh: () -> Unit,
) {
    BackHandler(onBack = onBack)
    Scaffold { innerPadding ->
        Column(modifier = Modifier.padding(innerPadding).padding(horizontal = 24.dp)) {
            Row(
                modifier = Modifier.padding(vertical = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                OutlinedButton(onClick = onBack) { Text(text = "Back") }
                Button(onClick = onRefresh) { Text(text = "Refresh") }
            }
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(bottom = 24.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                val message = runDetailMessage(state)
                if (message != null) {
                    Text(
                        text = message,
                        color = if (state is RunDetailState.NotFound || state is RunDetailState.Failed) {
                            MaterialTheme.colorScheme.error
                        } else {
                            Color.Unspecified
                        },
                    )
                } else if (state is RunDetailState.Loaded) {
                    RunDetailContent(state.detail)
                }
            }
        }
    }
}

@Composable
private fun RunDetailContent(detail: GitHubRunDetail) {
    val run = detail.run
    Text(text = run.name, style = MaterialTheme.typography.titleLarge)
    Text(text = "Event: ${run.event}")
    Text(text = "Ref: ${run.ref}")
    Text(text = "Status: ${runStatusText(run.status, run.conclusion)}")
    Text(text = "Created: ${run.createdAt}")
    if (detail.jobs.isEmpty()) Text(text = "No jobs found")
    detail.jobs.forEach { job ->
        Column {
            Text(
                text = runJobText(job),
                style = MaterialTheme.typography.titleMedium,
            )
            job.steps.forEach { step -> RunStepRow(step) }
        }
    }
}

@Composable
private fun RunStepRow(step: GitHubRunStep) {
    Text(
        text = runStepText(step),
        color = if (step.failed) MaterialTheme.colorScheme.error else Color.Unspecified,
    )
}

@Composable
private fun SigningSecrets(secretNames: Set<String>?) {
    if (secretNames == null) {
        Text(text = "Secrets status unavailable")
        return
    }
    Column {
        SIGNING_SECRETS.forEach { name ->
            val status = if (name in secretNames) "Present" else "Missing"
            Text(text = "$name - $status")
        }
    }
}

@Composable
private fun WorkflowRow(workflow: GitHubWorkflow, trigger: TriggerState, onTrigger: () -> Unit) {
    Column {
        Text(text = workflow.name)
        Text(
            text = "${workflow.path} - ${workflow.state}",
            style = MaterialTheme.typography.bodyMedium,
        )
        if (workflow.canTrigger) {
            OutlinedButton(onClick = onTrigger, enabled = trigger != TriggerState.Sending) {
                Text(text = "Trigger")
            }
        }
        // Next to the button that was pressed, so it's in view however long the list is.
        if (trigger is TriggerState.Finished && trigger.workflowId == workflow.id) {
            Text(
                text = trigger.message,
                color = if (trigger.failed) MaterialTheme.colorScheme.error else Color.Unspecified,
            )
        }
    }
}

@Composable
private fun TriggerDialog(
    trigger: TriggerState.Confirming,
    repo: GitHubRepo,
    onCancel: () -> Unit,
    onConfirm: () -> Unit,
    onValueChange: (String, String) -> Unit,
) {
    val workflow = trigger.workflow
    AlertDialog(
        onDismissRequest = onCancel,
        confirmButton = {
            TextButton(onClick = onConfirm, enabled = trigger.canConfirm) {
                Text(text = "Trigger")
            }
        },
        dismissButton = { TextButton(onClick = onCancel) { Text(text = "Cancel") } },
        title = { Text(text = "Trigger this workflow?") },
        text = {
            val header =
                "Workflow: ${workflow.name}\nRepository: ${repo.fullName}\nRef: ${repo.defaultBranch}"
            if (workflow.inputs.isEmpty()) {
                // Keep the Step 2f dialog unchanged when the file declares no inputs.
                Text(text = header)
            } else {
                Column {
                    Text(text = header)
                    workflow.inputs.forEach { input ->
                        TriggerInputField(
                            input = input,
                            value = trigger.values[input.name].orEmpty(),
                            onValueChange = { onValueChange(input.name, it) },
                        )
                    }
                }
            }
        },
    )
}

@Composable
private fun TriggerInputField(
    input: WorkflowInput,
    value: String,
    onValueChange: (String) -> Unit,
) {
    val label = input.description?.ifBlank { null } ?: input.name
    when (input.type) {
        WorkflowInputType.CHOICE -> {
            var expanded by rememberSaveable { mutableStateOf(false) }
            Column {
                Text(text = label, style = MaterialTheme.typography.bodyMedium)
                Box {
                    OutlinedButton(
                        onClick = { expanded = true },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(text = value.ifEmpty { input.name })
                    }
                    DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                        input.options.forEach { option ->
                            DropdownMenuItem(
                                text = { Text(text = option) },
                                onClick = {
                                    onValueChange(option)
                                    expanded = false
                                },
                            )
                        }
                    }
                }
            }
        }
        WorkflowInputType.BOOLEAN -> Row(verticalAlignment = Alignment.CenterVertically) {
            Checkbox(
                checked = value.equals("true", ignoreCase = true),
                onCheckedChange = { onValueChange(it.toString()) },
            )
            Text(text = label)
        }
        else -> OutlinedTextField(
            value = value,
            onValueChange = onValueChange,
            modifier = Modifier.fillMaxWidth(),
            label = { Text(text = label) },
            singleLine = true,
        )
    }
}

@Composable
private fun ReleaseTagSection(
    state: ReleaseTagState,
    onTagChange: (String) -> Unit,
    onVersionCodeChange: (String) -> Unit,
    onCreateTag: () -> Unit,
) {
    Column {
        Text(text = "Create release tag", style = MaterialTheme.typography.titleMedium)
        OutlinedTextField(
            value = state.form.tag,
            onValueChange = onTagChange,
            modifier = Modifier.fillMaxWidth(),
            label = { Text(text = "Tag") },
            enabled = !state.sending,
            singleLine = true,
        )
        OutlinedTextField(
            value = state.form.versionCode,
            onValueChange = onVersionCodeChange,
            modifier = Modifier.fillMaxWidth(),
            label = { Text(text = "Version code") },
            enabled = !state.sending,
            singleLine = true,
        )
        Button(onClick = onCreateTag, enabled = !state.sending) {
            Text(text = "Create tag")
        }
        state.message?.let { message ->
            Text(
                text = message,
                color = if (state.failed) MaterialTheme.colorScheme.error else Color.Unspecified,
            )
        }
    }
}

@Composable
private fun ReleaseNotesDialog(
    state: ReleaseNotesState,
    onCancel: () -> Unit,
    onSave: () -> Unit,
    onValueChange: (String) -> Unit,
) {
    AlertDialog(
        onDismissRequest = onCancel,
        confirmButton = {
            TextButton(onClick = onSave, enabled = !state.sending) {
                Text(text = "Save")
            }
        },
        dismissButton = {
            TextButton(onClick = onCancel, enabled = !state.sending) {
                Text(text = "Cancel")
            }
        },
        title = { Text(text = "Edit release notes") },
        text = {
            OutlinedTextField(
                value = state.draft,
                onValueChange = onValueChange,
                modifier = Modifier.fillMaxWidth(),
                enabled = !state.sending,
                singleLine = false,
            )
        },
    )
}

@Composable
private fun ReleaseTagDialog(
    state: ReleaseTagState,
    repo: GitHubRepo,
    onCancel: () -> Unit,
    onConfirm: () -> Unit,
) {
    val form = state.form
    val latestPublished = when {
        form.latestTag == null -> "No published release yet"
        form.latestCode != null -> "${form.latestTag} + ${form.latestCode}"
        else -> "${form.latestTag} + version code unavailable"
    }
    AlertDialog(
        onDismissRequest = onCancel,
        confirmButton = {
            TextButton(onClick = onConfirm, enabled = !state.sending) {
                Text(text = "Create tag")
            }
        },
        dismissButton = {
            TextButton(onClick = onCancel, enabled = !state.sending) {
                Text(text = "Cancel")
            }
        },
        title = { Text(text = "Create release tag?") },
        text = {
            Text(
                text = "Repository: ${repo.fullName}\n" +
                    "Tag: ${form.tag}\n" +
                    "Version code: ${form.versionCode}\n" +
                    "Latest published: $latestPublished\n" +
                    "Target branch: ${repo.defaultBranch}\n" +
                    "Creating a tag can start release workflows on GitHub.",
            )
        },
    )
}
