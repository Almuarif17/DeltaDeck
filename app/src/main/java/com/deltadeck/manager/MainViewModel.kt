package com.deltadeck.manager

import android.app.Application
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.net.Uri
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private const val NO_ANSWER = "Couldn't get an answer from GitHub. Press Refresh to try again."
private const val DISPATCH_NO_ANSWER =
    "No answer from GitHub. Check Recent runs before you trigger again."
private const val RELEASE_TAG_NO_ANSWER =
    "No answer from GitHub. Check the repo's tags before you try again."
private const val RELEASE_MANIFEST_ERROR =
    "Could not read the latest version code. Tag not created."
private const val RELEASE_NOTES_UPDATED = "Release notes updated"
private const val RELEASE_NOTES_NO_ANSWER =
    "No answer from GitHub. Check the release before you try again."
private const val LAUNCH_CHECK_INTERVAL_MS = 6 * 60 * 60 * 1000L

enum class Screen { LOADING, SETUP, LOGIN, LOGGED_IN }

data class SelfUpdateState(
    val currentVersion: String = "Current version: unavailable",
    val status: String? = null,
    val busy: Boolean = false,
    val signerBlockPackage: String? = null,
)

data class RepoCheckState(
    val input: String = "",
    val result: RepoCheckResult? = null,
    val status: String? = null,
)

/** The existing entry point to reuse after the user confirms a preview. */
sealed interface PreviewSource {
    data class Row(val row: AppUpdateRow) : PreviewSource
    data class Link(val input: String) : PreviewSource
}

data class PendingPreview(
    val plan: UpdatePreviewPlan,
    val source: PreviewSource,
)

data class AppUpdateState(
    val rows: List<AppUpdateRow> = emptyList(),
    val status: String? = null,
    val checking: Boolean = false,
    val updatingPackage: String? = null,
    val signerBlockPackage: String? = null,
    val linkInput: String = "",
    val savedSources: List<SavedLinkSource> = emptyList(),
    val savedSourcePackages: Map<String, String> = emptyMap(),
    val customIndexInput: String = "",
    val customIndexUrl: String = "",
    val sourceBusy: Boolean = false,
    val pendingImport: ImportedPackageSelection? = null,
    val pendingApk: ApkImportInfo? = null,
    /** Successful single-ZIP inspection, kept separate from the pipeline status. */
    val importConfirmation: String? = null,
    val autoCheckEnabled: Boolean = false,
    val repoCheck: RepoCheckState = RepoCheckState(),
    val pendingPreview: PendingPreview? = null,
) {
    val busy: Boolean
        get() = checking || updatingPackage != null || sourceBusy || pendingPreview != null
}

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
    /** Kept outside [detail], so a refresh can't enable the buttons while a request is running. */
    val trigger: TriggerState = TriggerState.Idle,
    val releaseTag: ReleaseTagState = ReleaseTagState(),
    /** The tapped run; the repository detail remains loaded underneath it. */
    val openRun: GitHubRun? = null,
    val runDetail: RunDetailState = RunDetailState.Idle,
    val releaseNotes: ReleaseNotesState = ReleaseNotesState(),
    /** The asset whose exact download URL was just copied; cleared after a short delay. */
    val copiedAssetName: String? = null,
    /** Notification taps reopen the updates section instead of a repository/run detail. */
    val showAppUpdates: Boolean = false,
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
        /** Latest manifest code used only to prefill the create-tag form. */
        val manifestCode: Long? = null,
        /** Null when update.json is missing, unreadable, or has no usable sizes. */
        val releaseSavings: ReleaseSavings? = null,
        /** Public own-repo update is offered only for an installed older target. */
        val ownRepoUpdateAvailable: Boolean = false,
        /** Private assets are never fetched by the unauthenticated updater. */
        val privateRepoUpdate: Boolean = false,
    ) : DetailState
}

/** Starting a workflow by hand, from the question to GitHub's answer. */
sealed interface TriggerState {
    data object Idle : TriggerState
    data class Confirming(
        val workflow: GitHubWorkflow,
        val values: Map<String, String> = workflow.inputs.associate { it.name to it.initialValue() },
    ) : TriggerState {
        val canConfirm: Boolean
            get() = workflow.inputs.all { input ->
                !input.required || values[input.name]?.isNotEmpty() == true
            }
    }
    data object Sending : TriggerState
    data class Finished(val workflowId: Long, val message: String, val failed: Boolean) : TriggerState
}

/** Lives longer than the activity, so rotating the phone doesn't interrupt a login. */
class MainViewModel(application: Application) : AndroidViewModel(application) {
    private val settings = SettingsStore(application)
    private val auth = GitHubAuth()
    private val api = GitHubApi()
    private val updater = Updater(application)
    private var loginJob: Job? = null
    private var accountJob: Job? = null
    private var detailJob: Job? = null
    private var runJob: Job? = null
    private var runGeneration = 0L
    private var appUpdateJob: Job? = null
    private var sourceJob: Job? = null
    private var appUpdateGeneration = 0L
    private var refreshAppUpdatesOnResume = false
    private var importedManifest: UpdateManifest? = null
    private var ownRepoManifest: UpdateManifest? = null
    private var ownRepoManifestUrl: String? = null

    var ui by mutableStateOf(UiState())
        private set

    /** Independent of login state: the update manifest itself is public and unauthenticated. */
    var updateState by mutableStateOf(SelfUpdateState())
        private set

    /** Public index matching is independent of the saved GitHub login token. */
    var appUpdateState by mutableStateOf(AppUpdateState())
        private set

    init {
        updateState = updateState.copy(
            currentVersion = runCatching { Updater.currentVersionLabel(application) }
                .getOrDefault("Current version: unavailable"),
        )
        viewModelScope.launch {
            ui = try {
                val clientId = settings.clientId()
                val customIndex = settings.customIndexUrl()
                val savedSources = settings.savedLinkSources()
                appUpdateState = appUpdateState.copy(
                    customIndexInput = customIndex,
                    customIndexUrl = customIndex,
                    savedSources = savedSources,
                    autoCheckEnabled = settings.autoCheckEnabled(),
                )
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

    /** Starts one unauthenticated update check; the button stays busy until every step ends. */
    fun checkForUpdates() {
        if (updateState.busy || appUpdateState.busy) return
        clearSignerBlocks()
        updateState = updateState.copy(busy = true, status = Updater.TEXT_CHECKING)
        viewModelScope.launch {
            try {
                updater.checkAndUpdate(
                    onStatus = { status ->
                        updateState = updateState.copy(status = status)
                    },
                    onSignerBlock = { packageName ->
                        updateState = updateState.copy(signerBlockPackage = packageName)
                    },
                )
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                updateState = updateState.copy(status = Updater.TEXT_GENERIC_ERROR)
            } finally {
                updateState = updateState.copy(busy = false)
            }
        }
    }

    /** Runs the same manifest-only check at launch when the last success is stale. */
    fun onStart() {
        if (appUpdateState.busy || updateState.busy) return
        viewModelScope.launch {
            try {
                val lastSuccess = settings.lastCheckSuccessMs()
                val stale = lastSuccess == 0L ||
                    System.currentTimeMillis() - lastSuccess > LAUNCH_CHECK_INTERVAL_MS
                if (stale) checkAppUpdates(revealUpdates = true)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                appUpdateState = appUpdateState.copy(status = Updater.TEXT_GENERIC_ERROR)
            }
        }
    }

    /** Opens the updates destination and performs the normal manual source check. */
    fun openAppUpdates() {
        ui = ui.copy(showAppUpdates = true, openRepo = null, openRun = null)
        checkAppUpdates()
    }

    fun closeAppUpdates() {
        ui = ui.copy(showAppUpdates = false)
    }

    fun setAutoCheckEnabled(enabled: Boolean) {
        appUpdateState = appUpdateState.copy(
            autoCheckEnabled = enabled,
            status = if (enabled) "Auto-check enabled" else "Auto-check disabled",
        )
        viewModelScope.launch {
            try {
                settings.saveAutoCheckEnabled(enabled)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                appUpdateState = appUpdateState.copy(status = Updater.TEXT_GENERIC_ERROR)
            }
        }
    }

    /** A denied runtime permission leaves the opt-in toggle off and explains why. */
    fun autoCheckPermissionDenied() {
        appUpdateState = appUpdateState.copy(
            autoCheckEnabled = false,
            status = "Notification permission denied. Auto-check remains off.",
        )
        viewModelScope.launch {
            try {
                settings.saveAutoCheckEnabled(false)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // The toggle is already off; there is no permission prompt to retry here.
            }
        }
    }

    /** Recomputes matching after the installer returns; this never starts an update by itself. */
    fun onResume() {
        if (!refreshAppUpdatesOnResume || appUpdateState.busy || updateState.busy) return
        refreshAppUpdatesOnResume = false
        checkAppUpdates()
    }

    /** Fetches central/custom and saved sources, then merges installed targets by package. */
    fun checkAppUpdates() {
        checkAppUpdates(revealUpdates = false)
    }

    private fun checkAppUpdates(revealUpdates: Boolean) {
        if (appUpdateState.busy || updateState.busy) return
        clearSignerBlocks()
        sourceJob?.cancel()
        val generation = ++appUpdateGeneration
        appUpdateJob?.cancel()
        appUpdateState = appUpdateState.copy(
            checking = true,
            sourceBusy = false,
            status = Updater.TEXT_CHECKING_APPS,
            importConfirmation = null,
        )
        appUpdateJob = viewModelScope.launch {
            try {
                val customIndex = settings.customIndexUrl()
                val savedSources = settings.savedLinkSources()
                val result = updater.loadAppUpdatesWithSources(customIndex, savedSources)
                if (generation != appUpdateGeneration) return@launch
                if (revealUpdates && result.rows.isNotEmpty()) {
                    ui = ui.copy(showAppUpdates = true, openRepo = null, openRun = null)
                }
                appUpdateState = appUpdateState.copy(
                    rows = result.rows,
                    savedSourcePackages = result.savedSourcePackages,
                    savedSources = savedSources,
                    customIndexInput = customIndex,
                    customIndexUrl = customIndex,
                    checking = false,
                    status = if (result.rows.isEmpty()) Updater.TEXT_ALL_APPS_UP_TO_DATE else null,
                )
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                if (generation == appUpdateGeneration) {
                    appUpdateState = appUpdateState.copy(
                        rows = emptyList(),
                        checking = false,
                        status = Updater.TEXT_GENERIC_ERROR,
                    )
                }
            }
        }
    }

    /** Prepares a preview first; the existing update entry runs only after confirmation. */
    fun updateApp(row: AppUpdateRow) {
        if (appUpdateState.busy || updateState.busy) return
        clearSignerBlocks()
        startSourceOperation("Preparing update preview...") {
            val plan = updater.previewApp(row)
            appUpdateState = appUpdateState.copy(
                pendingPreview = PendingPreview(plan, PreviewSource.Row(row)),
                status = null,
            )
        }
    }

    /** Starts exactly one confirmed target update. The engine performs the permission check first. */
    private fun startRowUpdate(row: AppUpdateRow) {
        if (appUpdateState.busy || updateState.busy) return
        clearSignerBlocks()
        refreshAppUpdatesOnResume = false
        appUpdateState = appUpdateState.copy(
            updatingPackage = row.entry.packageName,
            status = null,
        )
        appUpdateJob = viewModelScope.launch {
            try {
                updater.updateApp(
                    row = row,
                    onStatus = { status ->
                        appUpdateState = appUpdateState.copy(status = status)
                    },
                    onInstallerLaunch = { refreshAppUpdatesOnResume = true },
                    onSignerBlock = { packageName ->
                        appUpdateState = appUpdateState.copy(signerBlockPackage = packageName)
                    },
                )
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                appUpdateState = appUpdateState.copy(status = Updater.TEXT_GENERIC_ERROR)
            } finally {
                appUpdateState = appUpdateState.copy(updatingPackage = null)
            }
        }
    }

    fun updateLinkInput(value: String) {
        if (!appUpdateState.busy) appUpdateState = appUpdateState.copy(linkInput = value)
    }

    fun updateRepoInput(value: String) {
        if (appUpdateState.busy) return
        appUpdateState = appUpdateState.copy(
            status = null,
            repoCheck = appUpdateState.repoCheck.copy(
                input = value,
                result = null,
                status = null,
            ),
        )
    }

    /** Checks only the resolved manifest/index and its local PackageManager preview metadata. */
    fun checkRepoLink() {
        if (appUpdateState.busy || updateState.busy) return
        val input = appUpdateState.repoCheck.input
        if (Updater.normalizeManifestUrl(input) == null) {
            appUpdateState = appUpdateState.copy(
                repoCheck = appUpdateState.repoCheck.copy(
                    status = "Enter a valid HTTPS repository or release link.",
                ),
            )
            return
        }
        appUpdateState = appUpdateState.copy(
            repoCheck = appUpdateState.repoCheck.copy(result = null, status = null),
            pendingPreview = null,
        )
        startSourceOperation(
            status = "Checking repository...",
            onError = {
                appUpdateState = appUpdateState.copy(
                    repoCheck = appUpdateState.repoCheck.copy(
                        status = Updater.TEXT_GENERIC_ERROR,
                    ),
                )
                Updater.TEXT_GENERIC_ERROR
            },
        ) {
            val result = updater.checkRepoLink(input)
            appUpdateState = appUpdateState.copy(
                repoCheck = appUpdateState.repoCheck.copy(result = result, status = null),
                status = null,
                pendingPreview = null,
            )
        }
    }

    /** Saves exactly the normalized URL returned by the repository resolver. */
    fun saveCheckedRepo() {
        if (appUpdateState.busy || updateState.busy) return
        val result = appUpdateState.repoCheck.result ?: return
        val source = SavedLinkSource(result.resolution.url, result.resolution.label)
        startSourceOperation("Saving link...") {
            val sources = appUpdateState.savedSources.filterNot { it.url == source.url } + source
            settings.saveSavedLinkSources(sources)
            appUpdateState = appUpdateState.copy(
                savedSources = sources,
                repoCheck = appUpdateState.repoCheck.copy(status = "Saved normalized URL"),
                status = "Saved link: ${source.label}",
            )
        }
    }

    /** Opens the preview for a manifest result; indexes keep the save/check hint instead. */
    fun updateCheckedRepo() {
        if (appUpdateState.busy || updateState.busy) return
        val result = appUpdateState.repoCheck.result ?: return
        if (result.resolution.manifest == null) {
            val hint = "Save, then Check app updates"
            appUpdateState = appUpdateState.copy(
                status = hint,
                repoCheck = appUpdateState.repoCheck.copy(status = hint),
            )
            return
        }
        val plan = result.previewPlan ?: run {
            appUpdateState = appUpdateState.copy(status = Updater.TEXT_GENERIC_ERROR)
            return
        }
        clearSignerBlocks()
        appUpdateState = appUpdateState.copy(
            pendingPreview = PendingPreview(
                plan = plan,
                source = PreviewSource.Link(result.resolution.url),
            ),
            status = null,
        )
    }

    fun updateCustomIndexInput(value: String) {
        if (!appUpdateState.busy) appUpdateState = appUpdateState.copy(customIndexInput = value)
    }

    /** Resolves once, then persists only a valid manifest or index source. */
    fun addLink() {
        if (appUpdateState.busy || updateState.busy) return
        val normalized = Updater.normalizeManifestUrl(appUpdateState.linkInput)
            ?: run {
                appUpdateState = appUpdateState.copy(status = Updater.TEXT_GENERIC_ERROR)
                return
            }
        startSourceOperation("Resolving link...") {
            val resolution = updater.resolveLink(normalized)
            val source = SavedLinkSource(resolution.url, resolution.label)
            val sources = appUpdateState.savedSources.filterNot { it.url == source.url } + source
            settings.saveSavedLinkSources(sources)
            appUpdateState = appUpdateState.copy(
                savedSources = sources,
                linkInput = "",
                status = "Saved link: ${source.label}",
            )
        }
    }

    fun removeSavedSource(source: SavedLinkSource) {
        if (appUpdateState.busy || updateState.busy) return
        startSourceOperation("Removing link...") {
            val sources = appUpdateState.savedSources.filterNot { it.url == source.url }
            val removedPackages = appUpdateState.savedSourcePackages.filterValues {
                it == source.url
            }.keys
            settings.saveSavedLinkSources(sources)
            appUpdateState = appUpdateState.copy(
                rows = appUpdateState.rows.filterNot { it.entry.packageName in removedPackages },
                savedSources = sources,
                savedSourcePackages = appUpdateState.savedSourcePackages.filterNot {
                    it.value == source.url
                },
                status = "Link removed",
            )
        }
    }

    fun saveCustomIndex() {
        if (appUpdateState.busy || updateState.busy) return
        val value = appUpdateState.customIndexInput.trim()
        if (value.isEmpty()) {
            clearCustomIndex()
            return
        }
        val normalized = Updater.normalizeIndexUrl(value) ?: run {
            appUpdateState = appUpdateState.copy(status = Updater.TEXT_GENERIC_ERROR)
            return
        }
        startSourceOperation("Saving custom index...") {
            settings.saveCustomIndexUrl(normalized)
            appUpdateState = appUpdateState.copy(
                customIndexInput = normalized,
                customIndexUrl = normalized,
                status = "Custom index saved",
            )
        }
    }

    fun clearCustomIndex() {
        if (appUpdateState.busy || updateState.busy) return
        startSourceOperation("Clearing custom index...") {
            settings.clearCustomIndexUrl()
            appUpdateState = appUpdateState.copy(
                customIndexInput = "",
                customIndexUrl = "",
                status = "Custom index cleared",
            )
        }
    }

    /** Resolves a link for preview; confirmation reuses the existing link update entry. */
    fun updateFromLink() {
        if (appUpdateState.busy || updateState.busy) return
        val input = appUpdateState.linkInput
        if (Updater.normalizeManifestUrl(input) == null) {
            appUpdateState = appUpdateState.copy(status = Updater.TEXT_GENERIC_ERROR)
            return
        }
        startSourceOperation("Preparing update preview...") {
            val resolution = updater.resolveLink(input)
            val manifest = resolution.manifest
            if (manifest == null) {
                appUpdateState = appUpdateState.copy(
                    status = "Save, then Check app updates",
                    pendingPreview = null,
                )
            } else {
                val plan = updater.previewResolvedLink(resolution)
                if (plan != null) {
                    appUpdateState = appUpdateState.copy(
                        pendingPreview = PendingPreview(
                            plan = plan,
                            source = PreviewSource.Link(input),
                        ),
                        status = null,
                    )
                }
            }
        }
    }

    private fun startLinkUpdate(input: String) {
        if (appUpdateState.busy || updateState.busy) return
        startAppUpdate("link") {
            updater.updateFromLink(
                input = input,
                onStatus = { appStatus(it) },
                onInstallerLaunch = { appInstallerLaunched() },
                onSignerBlock = { appSignerBlock(it) },
            )
        }
    }

    /** The same SAF entry point handles the primary ZIP and the JSON fallback. */
    fun importPackage(uri: Uri) {
        if (appUpdateState.busy || updateState.busy) return
        var loadedSelection: ImportedPackageSelection? = null
        startSourceOperation(
            status = "Reading update package...",
            block = {
                val selection = updater.inspectImportedPackage(uri)
                loadedSelection = selection
                importedManifest = selection.manifest
                val confirmation = importStatus(selection)
                appUpdateState = appUpdateState.copy(
                    pendingImport = selection,
                    importConfirmation = if (selection.singleFilePackage) confirmation else null,
                    status = confirmation,
                )
            },
            onComplete = {
                val selection = loadedSelection
                if (selection != null && selection.singleFilePackage) {
                    startPendingImport(selection, null)
                }
            },
            onError = { error -> error.message ?: Updater.TEXT_GENERIC_ERROR },
        )
    }

    fun downloadPendingImport() {
        val selection = appUpdateState.pendingImport ?: return
        startPendingImport(selection, null)
    }

    fun importPatch(uri: Uri) {
        val selection = appUpdateState.pendingImport ?: return
        startPendingImport(selection, uri)
    }

    private fun startPendingImport(selection: ImportedPackageSelection, patchUri: Uri?) {
        if (appUpdateState.busy || updateState.busy) return
        startAppUpdate(selection.manifest.packageName) {
            val patches = if (patchUri != null) {
                listOf(updater.copyImportedPatch(patchUri))
            } else {
                selection.patchFiles
            }
            updater.updateResolvedManifest(
                manifest = selection.manifest,
                localPatchFiles = patches,
                localFullApkFile = selection.fullApkFile,
                onStatus = { appStatus(it) },
                onInstallerLaunch = { appInstallerLaunched() },
                onSignerBlock = { appSignerBlock(it) },
            )
            appUpdateState = appUpdateState.copy(pendingImport = null)
        }
    }

    private fun importStatus(selection: ImportedPackageSelection): String {
        val current = selection.currentVersionName?.let {
            "$it (${selection.currentVersionCode})"
        } ?: "not installed"
        val target = "${selection.manifest.versionName} (${selection.manifest.versionCode})"
        return if (selection.singleFilePackage) {
            "Imported package OK: ${selection.manifest.packageName} $current -> $target"
        } else {
            "Imported ${selection.manifest.packageName}: $current -> $target"
        }
    }

    /** Bare APK inspection is always followed by an explicit confirmation, never auto-install. */
    fun importApk(uri: Uri) {
        if (appUpdateState.busy || updateState.busy) return
        startSourceOperation(
            status = "Reading APK...",
            block = {
                val candidate = updater.inspectApk(uri, importedManifest)
                appUpdateState.pendingApk?.file?.delete()
                val status = when {
                    !candidate.hasSignerReference ->
                        "APK cannot be verified without an installed app or imported manifest signer"
                    !candidate.signerMatches -> Updater.TEXT_SIGNER
                    else -> "APK ready — confirm install"
                }
                appUpdateState = appUpdateState.copy(
                    pendingApk = candidate,
                    status = status,
                    signerBlockPackage = if (candidate.hasSignerReference && !candidate.signerMatches) {
                        candidate.packageName
                    } else {
                        null
                    },
                )
            },
            onError = { error -> error.message ?: Updater.TEXT_GENERIC_ERROR },
        )
    }

    fun confirmApkImport() {
        val candidate = appUpdateState.pendingApk ?: return
        if (!candidate.signerMatches) {
            appUpdateState = appUpdateState.copy(
                status = if (candidate.hasSignerReference) {
                    Updater.TEXT_SIGNER
                } else {
                    "APK cannot be verified without an installed app or imported manifest signer"
                },
            )
            return
        }
        startAppUpdate(candidate.packageName) {
            updater.installImportedApk(
                info = candidate,
                manifest = importedManifest,
                onStatus = { appStatus(it) },
                onInstallerLaunch = { appInstallerLaunched() },
                onSignerBlock = { appSignerBlock(it) },
            )
            appUpdateState = appUpdateState.copy(pendingApk = null)
        }
    }

    fun cancelApkImport() {
        appUpdateState.pendingApk?.file?.delete()
        clearSignerBlocks()
        appUpdateState = appUpdateState.copy(pendingApk = null, status = null)
    }

    /** Confirmation is the only path from a preview to an existing update entry. */
    fun confirmPreview() {
        val pending = appUpdateState.pendingPreview ?: return
        if (!pending.plan.canConfirm) {
            appUpdateState = appUpdateState.copy(status = pending.plan.signerLine)
            return
        }
        // pendingPreview itself makes [AppUpdateState.busy] true; check the other operations.
        if (updateState.busy || appUpdateState.checking ||
            appUpdateState.updatingPackage != null || appUpdateState.sourceBusy
        ) {
            return
        }
        val source = pending.source
        appUpdateState = appUpdateState.copy(pendingPreview = null)
        when (source) {
            is PreviewSource.Row -> startRowUpdate(source.row)
            is PreviewSource.Link -> startLinkUpdate(source.input)
        }
    }

    /** Cancelling a preview never starts a manifest fetch or a download. */
    fun cancelPreview() {
        if (appUpdateState.updatingPackage != null) return
        appUpdateState = appUpdateState.copy(pendingPreview = null, status = null)
    }

    /** Public own-repo updates use the already resolved public asset; private assets use Import. */
    fun updateOwnRepo() {
        val loaded = ui.detail as? DetailState.Loaded ?: return
        if (loaded.privateRepoUpdate) {
            showError("private release — use Import")
            return
        }
        val manifest = ownRepoManifest ?: run {
            showError(Updater.TEXT_GENERIC_ERROR)
            return
        }
        val url = ownRepoManifestUrl ?: run {
            showError(Updater.TEXT_GENERIC_ERROR)
            return
        }
        startAppUpdate(manifest.packageName) {
            updater.updateResolvedManifest(
                manifest = manifest,
                manifestUrl = url,
                onStatus = { appStatus(it) },
                onInstallerLaunch = { appInstallerLaunched() },
                onSignerBlock = { appSignerBlock(it) },
            )
        }
    }

    private fun startAppUpdate(packageName: String, block: suspend () -> Unit) {
        if (appUpdateState.busy || updateState.busy) return
        clearSignerBlocks()
        refreshAppUpdatesOnResume = false
        appUpdateState = appUpdateState.copy(
            updatingPackage = packageName,
            status = Updater.TEXT_CHECKING,
            // Preserve only the confirmation belonging to the import being started.
            importConfirmation = if (appUpdateState.pendingImport == null) {
                null
            } else {
                appUpdateState.importConfirmation
            },
        )
        appUpdateJob = viewModelScope.launch {
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                appStatus(Updater.TEXT_GENERIC_ERROR)
            } finally {
                appUpdateState = appUpdateState.copy(updatingPackage = null)
            }
        }
    }

    private fun startSourceOperation(
        status: String,
        onComplete: () -> Unit = {},
        onError: (Exception) -> String = { Updater.TEXT_GENERIC_ERROR },
        block: suspend () -> Unit,
    ) {
        if (appUpdateState.busy || updateState.busy) return
        sourceJob?.cancel()
        appUpdateState = appUpdateState.copy(
            sourceBusy = true,
            status = status,
            importConfirmation = null,
        )
        sourceJob = viewModelScope.launch {
            var completed = false
            try {
                block()
                completed = true
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                appStatus(onError(e))
            } finally {
                appUpdateState = appUpdateState.copy(sourceBusy = false)
                // A failed or cancelled inspection must never trigger its auto-update callback.
                if (completed) onComplete()
            }
        }
    }

    private fun appStatus(status: String) {
        appUpdateState = appUpdateState.copy(status = status)
    }

    private fun appSignerBlock(packageName: String) {
        appUpdateState = appUpdateState.copy(signerBlockPackage = packageName)
    }

    private fun appInstallerLaunched() {
        refreshAppUpdatesOnResume = true
    }

    fun dismissSignerBlock() {
        clearSignerBlocks()
    }

    fun showSignerBlockError(packageName: String) {
        when {
            updateState.signerBlockPackage == packageName -> {
                updateState = updateState.copy(status = Updater.TEXT_GENERIC_ERROR)
            }
            appUpdateState.signerBlockPackage == packageName -> {
                appUpdateState = appUpdateState.copy(status = Updater.TEXT_GENERIC_ERROR)
            }
            else -> showError(Updater.TEXT_GENERIC_ERROR)
        }
    }

    private fun clearSignerBlocks() {
        updateState = updateState.copy(signerBlockPackage = null)
        appUpdateState = appUpdateState.copy(signerBlockPackage = null)
    }

    /** Loads the user and repositories. */
    fun refreshAccount() {
        accountJob?.cancel()
        ui = ui.copy(account = AccountState.Loading)
        accountJob = viewModelScope.launch {
            val account = withToken<AccountState>(AccountState::Failed) { token ->
                val user = api.user(token)
                val repos = api.repos(token)
                val fleet = api.fleetOrderOrNull(token, user.login)
                AccountState.Loaded(user, orderReposByFleet(repos, fleet))
            }
            ui = ui.copy(account = account)
        }
    }

    fun openRepo(repo: GitHubRepo) {
        runGeneration++
        runJob?.cancel()
        ui = ui.copy(
            openRepo = repo,
            openRun = null,
            showAppUpdates = false,
            runDetail = RunDetailState.Idle,
            releaseNotes = ReleaseNotesState(),
            copiedAssetName = null,
        )
        refreshDetail()
    }

    /** Loads everything the detail screen shows about the open repository. */
    fun refreshDetail() {
        val repo = ui.openRepo ?: return
        if (ui.releaseNotes.sending) return
        detailJob?.cancel()
        ownRepoManifest = null
        ownRepoManifestUrl = null
        ui = ui.copy(
            detail = DetailState.Loading,
            trigger = if (ui.trigger == TriggerState.Sending) ui.trigger else TriggerState.Idle,
            releaseTag = if (ui.releaseTag.sending) ui.releaseTag else ReleaseTagState(),
            releaseNotes = ReleaseNotesState(),
            copiedAssetName = null,
        )
        detailJob = viewModelScope.launch {
            var ownManifest: UpdateManifest? = null
            var ownManifestUrl: String? = null
            var privateUpdate = false
            val detail = withToken<DetailState>(DetailState::Failed) { token ->
                val release = api.latestRelease(token, repo.fullName)
                val manifest = release?.let { api.manifestDataOrNull(token, it) }
                if (repo.isPrivate) {
                    privateUpdate = release?.assets?.any { it.name == "update.json" } == true ||
                        manifest != null
                } else if (release != null) {
                    val url = release.assets.firstOrNull { it.name == "update.json" }
                        ?.browserDownloadUrl
                    if (url != null) {
                        try {
                            // This path is deliberately unauthenticated, like every Updater request.
                            ownManifest = updater.readManifestUrl(url)
                            ownManifestUrl = url
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            // The existing detail metadata remains usable without an update button.
                        }
                    }
                }
                val installedCode = ownManifest?.let { updater.installedVersionOrNull(it.packageName) }
                val ownUpdateAvailable = ownManifest?.let { target ->
                    installedCode != null && installedCode < target.versionCode
                } == true
                DetailState.Loaded(
                    release = release,
                    runs = api.recentRuns(token, repo.fullName),
                    secretNames = api.secretNames(token, repo.fullName),
                    workflows = api.workflows(token, repo.fullName),
                    manifestCode = manifest?.versionCode,
                    releaseSavings = manifest?.savings,
                    ownRepoUpdateAvailable = ownUpdateAvailable,
                    privateRepoUpdate = privateUpdate,
                )
            }
            if (ui.openRepo?.fullName == repo.fullName) {
                ownRepoManifest = ownManifest
                ownRepoManifestUrl = ownManifestUrl
            }
            val loaded = detail as? DetailState.Loaded
            val releaseTag = if (ui.releaseTag.sending) {
                ui.releaseTag
            } else if (loaded != null) {
                ReleaseTagState(
                    form = ReleaseTagForm(
                        tag = nextReleaseTag(loaded.release?.tag),
                        versionCode = nextVersionCode(loaded.manifestCode),
                        latestTag = loaded.release?.tag,
                        latestCode = loaded.manifestCode,
                    ),
                )
            } else {
                ui.releaseTag
            }
            ui = ui.copy(detail = detail, releaseTag = releaseTag)
        }
    }

    /** Copies the asset's exact browser_download_url; it never opens the URL. */
    fun copyReleaseAsset(asset: GitHubReleaseAsset) {
        val url = asset.browserDownloadUrl ?: return
        val clipboard = getApplication<Application>().getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            ?: return
        clipboard.setPrimaryClip(ClipData.newPlainText(asset.name, url))
        val name = asset.name
        ui = ui.copy(copiedAssetName = name)
        viewModelScope.launch {
            delay(2_000)
            if (ui.copiedAssetName == name) ui = ui.copy(copiedAssetName = null)
        }
    }

    /** Opens the editor with the current body, including an empty body when there is none. */
    fun askToEditNotes() {
        val release = (ui.detail as? DetailState.Loaded)?.release ?: return
        if (ui.releaseNotes.sending) return
        ui = ui.copy(
            releaseNotes = ui.releaseNotes.copy(
                dialogOpen = true,
                draft = release.body,
                message = null,
                failed = false,
            ),
        )
    }

    /** Cancel, outside dismissal, and Back only close the editor; they send nothing. */
    fun cancelEditNotes() {
        if (!ui.releaseNotes.sending) {
            ui = ui.copy(releaseNotes = ui.releaseNotes.copy(dialogOpen = false, draft = ""))
        }
    }

    fun updateReleaseNotes(value: String) {
        if (!ui.releaseNotes.sending) {
            ui = ui.copy(releaseNotes = ui.releaseNotes.copy(draft = value))
        }
    }

    /** Sends one PATCH; a second Save is ignored while the first request is running. */
    fun saveReleaseNotes() {
        val repo = ui.openRepo ?: return
        val loaded = ui.detail as? DetailState.Loaded ?: return
        val release = loaded.release ?: return
        val state = ui.releaseNotes
        if (state.sending || !state.dialogOpen) return
        val notes = state.draft
        ui = ui.copy(releaseNotes = state.copy(sending = true, message = null, failed = false))
        // Keep the editor and its buttons disabled until GitHub answers; never retry automatically.
        viewModelScope.launch {
            val result = withToken<ReleaseNotesResult?>(
                failed = { message ->
                    // Keep the same global rejected-login handling as the other writes.
                    ui = ui.copy(detail = DetailState.Failed(message), releaseNotes = ReleaseNotesState())
                    null
                },
            ) { token -> updateNotes(token, repo, release.id, notes) }
            if (result != null && ui.openRepo?.fullName == repo.fullName) {
                val current = ui.detail as? DetailState.Loaded
                val currentRelease = current?.release
                val updatedDetail = if (current != null && currentRelease != null &&
                    currentRelease.id == release.id
                ) {
                    current.copy(
                        release = if (result.failed) currentRelease else currentRelease.copy(body = notes),
                    )
                } else {
                    current
                }
                val hideBody = result.hideBody ?: ui.releaseNotes.hideBody
                ui = ui.copy(
                    detail = updatedDetail ?: ui.detail,
                    releaseNotes = ReleaseNotesState(
                        message = result.message,
                        failed = result.failed,
                        hideBody = hideBody,
                    ),
                )
            }
        }
    }

    private suspend fun updateNotes(
        token: String,
        repo: GitHubRepo,
        releaseId: Long,
        notes: String,
    ): ReleaseNotesResult = try {
        api.updateReleaseNotes(token, repo.fullName, releaseId, notes)
        ReleaseNotesResult(RELEASE_NOTES_UPDATED, failed = false, hideBody = false)
    } catch (e: GitHubApiException) {
        if (e.statusCode == 401) throw e
        ReleaseNotesResult(
            "Could not update notes (HTTP ${e.statusCode})",
            failed = true,
            hideBody = true,
        )
    } catch (_: IOException) {
        ReleaseNotesResult(RELEASE_NOTES_NO_ANSWER, failed = true)
    } catch (_: IllegalArgumentException) {
        ReleaseNotesResult(RELEASE_NOTES_NO_ANSWER, failed = true)
    }

    /** Opens only the run detail; the repository detail stays loaded for Back. */
    fun openRun(run: GitHubRun) {
        ui = ui.copy(openRun = run, showAppUpdates = false, runDetail = RunDetailState.Loading)
        refreshRun()
    }

    /** Re-fetches the run and jobs without requesting the repository's run list again. */
    fun refreshRun() {
        val repo = ui.openRepo ?: return
        val run = ui.openRun ?: return
        val generation = ++runGeneration
        runJob?.cancel()
        ui = ui.copy(runDetail = RunDetailState.Loading)
        runJob = viewModelScope.launch {
            val result = withToken<RunDetailState?>(
                failed = { message ->
                    if (generation == runGeneration) {
                        // This is the same rejected-login text as the other screens; keep the token.
                        ui = ui.copy(runDetail = RunDetailState.Failed(message))
                    }
                    null
                },
            ) { token ->
                try {
                    RunDetailState.Loaded(api.runDetail(token, repo.fullName, run.id))
                } catch (e: GitHubApiException) {
                    if (e.statusCode == 404) RunDetailState.NotFound else throw e
                }
            }
            if (result != null && generation == runGeneration && ui.openRun?.id == run.id) {
                ui = ui.copy(runDetail = result)
            }
        }
    }

    /** Back only leaves the run screen; repo detail, Trigger, and Create tag stay untouched. */
    fun closeRun() {
        runGeneration++
        runJob?.cancel()
        ui = ui.copy(openRun = null, runDetail = RunDetailState.Idle)
    }

    /** Only asks the user; nothing is sent before [confirmTrigger]. */
    fun askToTrigger(workflow: GitHubWorkflow) {
        if (ui.trigger != TriggerState.Sending) ui = ui.copy(trigger = TriggerState.Confirming(workflow))
    }

    fun cancelTrigger() {
        if (ui.trigger is TriggerState.Confirming) ui = ui.copy(trigger = TriggerState.Idle)
    }

    /** Changes one form value without sending anything. */
    fun updateTriggerValue(name: String, value: String) {
        val current = ui.trigger as? TriggerState.Confirming ?: return
        if (current.workflow.inputs.none { it.name == name }) return
        ui = ui.copy(trigger = current.copy(values = current.values + (name to value)))
    }

    /** Starts the workflow the user was asked about. A second tap finds no question and does nothing. */
    fun confirmTrigger() {
        val repo = ui.openRepo ?: return
        val confirming = ui.trigger as? TriggerState.Confirming ?: return
        if (!confirming.canConfirm) return
        val workflow = confirming.workflow
        ui = ui.copy(trigger = TriggerState.Sending)
        // Not stopped by Back or Refresh: GitHub may already have started the run.
        viewModelScope.launch {
            withToken<Unit>(
                // A login problem concerns the whole screen, as with every other call.
                failed = { ui = ui.copy(detail = DetailState.Failed(it), trigger = TriggerState.Idle) },
            ) { token ->
                val result = trigger(token, repo, workflow, confirming.values)
                ui = ui.copy(trigger = result)
            }
        }
    }

    private suspend fun trigger(
        token: String,
        repo: GitHubRepo,
        workflow: GitHubWorkflow,
        values: Map<String, String>,
    ): TriggerState =
        try {
            val ref = repo.defaultBranch
            val inputs = workflow.inputs.associate { it.name to values[it.name].orEmpty() }
            api.triggerWorkflow(token, repo.fullName, workflow.id, ref, inputs)
            TriggerState.Finished(workflow.id, "Triggered ${workflow.name} ($ref)", failed = false)
        } catch (e: GitHubApiException) {
            if (e.statusCode == 401) throw e
            val message = "Could not trigger ${workflow.name} (HTTP ${e.statusCode})"
            TriggerState.Finished(workflow.id, message, failed = true)
        } catch (_: IOException) {
            TriggerState.Finished(workflow.id, DISPATCH_NO_ANSWER, failed = true)
        }

    /** Opens the confirmation only; no request is sent until [confirmCreateTag]. */
    fun askToCreateTag() {
        if (!ui.releaseTag.sending) {
            ui = ui.copy(
                releaseTag = ui.releaseTag.copy(dialogOpen = true, message = null, failed = false),
            )
        }
    }

    fun cancelCreateTag() {
        if (!ui.releaseTag.sending) {
            ui = ui.copy(releaseTag = ui.releaseTag.copy(dialogOpen = false))
        }
    }

    fun updateReleaseTag(value: String) {
        if (!ui.releaseTag.sending) {
            ui = ui.copy(
                releaseTag = ui.releaseTag.copy(
                    form = ui.releaseTag.form.copy(tag = value),
                    message = null,
                    failed = false,
                ),
            )
        }
    }

    fun updateVersionCode(value: String) {
        if (!ui.releaseTag.sending) {
            ui = ui.copy(
                releaseTag = ui.releaseTag.copy(
                    form = ui.releaseTag.form.copy(versionCode = value),
                    message = null,
                    failed = false,
                ),
            )
        }
    }

    /** Runs every guard before creating the ref. A 401 from a GET escapes for global login handling. */
    fun confirmCreateTag() {
        val repo = ui.openRepo ?: return
        val state = ui.releaseTag
        if (state.sending || !state.dialogOpen) return
        val form = state.form
        ui = ui.copy(
            releaseTag = state.copy(dialogOpen = false, sending = true, message = null, failed = false),
        )
        // Back and Refresh do not cancel this request: GitHub may already have created the tag.
        viewModelScope.launch {
            val result = withToken<ReleaseTagResult?>(
                failed = { message ->
                    ui = ui.copy(
                        detail = DetailState.Failed(message),
                        releaseTag = ReleaseTagState(form = form),
                    )
                    null
                },
            ) { token -> createTag(token, repo, form) }
            if (result != null) {
                ui = ui.copy(
                    releaseTag = ReleaseTagState(
                        form = form,
                        message = result.message,
                        failed = result.failed,
                    ),
                )
            }
        }
    }

    private suspend fun createTag(
        token: String,
        repo: GitHubRepo,
        form: ReleaseTagForm,
    ): ReleaseTagResult {
        // Keep these checks in the instruction's order, before any network request.
        if (!isValidReleaseTag(form.tag)) {
            return ReleaseTagResult("Tag must look like v1.2.3", failed = true)
        }
        val enteredCode = versionCodeOrNull(form.versionCode)
            ?: return ReleaseTagResult("Enter a whole version code", failed = true)

        val latestCode = try {
            api.readLatestManifestCode(token, repo.fullName)
        } catch (e: GitHubApiException) {
            if (e.statusCode == 401) throw e
            return releaseTagHttpError(e.statusCode)
        } catch (_: IOException) {
            return ReleaseTagResult(RELEASE_MANIFEST_ERROR, failed = true)
        } catch (_: IllegalArgumentException) {
            return ReleaseTagResult(RELEASE_MANIFEST_ERROR, failed = true)
        }
        if (latestCode != null && enteredCode <= latestCode) {
            return ReleaseTagResult(
                "Version code must be greater than the latest published code $latestCode.",
                failed = true,
            )
        }

        val tagExists = try {
            api.tagExists(token, repo.fullName, form.tag)
        } catch (e: GitHubApiException) {
            if (e.statusCode == 401) throw e
            return releaseTagHttpError(e.statusCode)
        } catch (_: IOException) {
            return ReleaseTagResult(RELEASE_TAG_NO_ANSWER, failed = true)
        } catch (_: IllegalArgumentException) {
            return ReleaseTagResult(RELEASE_TAG_NO_ANSWER, failed = true)
        }
        if (tagExists) {
            return ReleaseTagResult("Tag ${form.tag} already exists", failed = true)
        }

        val sha = try {
            api.headSha(token, repo.fullName, repo.defaultBranch)
        } catch (e: GitHubApiException) {
            if (e.statusCode == 401) throw e
            return releaseTagHttpError(e.statusCode)
        } catch (_: IOException) {
            return ReleaseTagResult(RELEASE_TAG_NO_ANSWER, failed = true)
        } catch (_: IllegalArgumentException) {
            return ReleaseTagResult(RELEASE_TAG_NO_ANSWER, failed = true)
        }

        try {
            api.createTagRef(token, repo.fullName, form.tag, sha)
        } catch (e: GitHubApiException) {
            return ReleaseTagResult("Could not create tag (HTTP ${e.statusCode})", failed = true)
        } catch (_: IOException) {
            return ReleaseTagResult(RELEASE_TAG_NO_ANSWER, failed = true)
        } catch (_: IllegalArgumentException) {
            return ReleaseTagResult(RELEASE_TAG_NO_ANSWER, failed = true)
        }
        return ReleaseTagResult("Created tag ${form.tag}", failed = false)
    }

    private fun releaseTagHttpError(statusCode: Int): ReleaseTagResult =
        ReleaseTagResult(
            "GitHub answered with error $statusCode. Press Refresh to try again.",
            failed = true,
        )

    /** Back to the list, which is still loaded. */
    fun closeRepo() {
        if (ui.releaseNotes.sending) return
        if (ui.releaseNotes.dialogOpen) {
            cancelEditNotes()
            return
        }
        if (ui.releaseTag.dialogOpen && !ui.releaseTag.sending) {
            cancelCreateTag()
            return
        }
        detailJob?.cancel()
        runGeneration++
        runJob?.cancel()
        ui = ui.copy(
            openRepo = null,
            openRun = null,
            runDetail = RunDetailState.Idle,
            releaseNotes = ReleaseNotesState(),
            copiedAssetName = null,
        )
    }

    /** Stops polling and loading, and deletes the saved token. */
    fun logout() {
        loginJob?.cancel()
        accountJob?.cancel()
        runGeneration++
        runJob?.cancel()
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
            failed(NO_ANSWER)
        }

    private fun loginFailed(message: String?) {
        ui = UiState(Screen.LOGIN, ui.clientId, error = message)
    }
}
