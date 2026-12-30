package com.deltadeck.manager

import android.app.Application
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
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

enum class Screen { LOADING, SETUP, LOGIN, LOGGED_IN }

data class SelfUpdateState(
    val currentVersion: String = "Current version: unavailable",
    val status: String? = null,
    val busy: Boolean = false,
    val signerBlockPackage: String? = null,
)

data class AppUpdateState(
    val rows: List<AppUpdateRow> = emptyList(),
    val status: String? = null,
    val checking: Boolean = false,
    val updatingPackage: String? = null,
    val signerBlockPackage: String? = null,
) {
    val busy: Boolean
        get() = checking || updatingPackage != null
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
    private var appUpdateGeneration = 0L
    private var refreshAppUpdatesOnResume = false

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

    /** Recomputes matching after the installer returns; this never starts an update by itself. */
    fun onResume() {
        if (!refreshAppUpdatesOnResume || appUpdateState.busy || updateState.busy) return
        refreshAppUpdatesOnResume = false
        checkAppUpdates()
    }

    /** Fetches the public index and lists only installed targets with a newer version code. */
    fun checkAppUpdates() {
        if (appUpdateState.busy || updateState.busy) return
        clearSignerBlocks()
        val generation = ++appUpdateGeneration
        appUpdateJob?.cancel()
        appUpdateState = appUpdateState.copy(
            checking = true,
            status = Updater.TEXT_CHECKING_APPS,
        )
        appUpdateJob = viewModelScope.launch {
            try {
                val rows = updater.loadAppUpdates()
                if (generation != appUpdateGeneration) return@launch
                appUpdateState = appUpdateState.copy(
                    rows = rows,
                    checking = false,
                    status = if (rows.isEmpty()) Updater.TEXT_ALL_APPS_UP_TO_DATE else null,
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

    /** Starts exactly one target update. The engine performs the permission check first. */
    fun updateApp(row: AppUpdateRow) {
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
        ui = ui.copy(
            detail = DetailState.Loading,
            trigger = if (ui.trigger == TriggerState.Sending) ui.trigger else TriggerState.Idle,
            releaseTag = if (ui.releaseTag.sending) ui.releaseTag else ReleaseTagState(),
            releaseNotes = ReleaseNotesState(),
            copiedAssetName = null,
        )
        detailJob = viewModelScope.launch {
            val detail = withToken<DetailState>(DetailState::Failed) { token ->
                val release = api.latestRelease(token, repo.fullName)
                val manifest = release?.let { api.manifestDataOrNull(token, it) }
                DetailState.Loaded(
                    release = release,
                    runs = api.recentRuns(token, repo.fullName),
                    secretNames = api.secretNames(token, repo.fullName),
                    workflows = api.workflows(token, repo.fullName),
                    manifestCode = manifest?.versionCode,
                    releaseSavings = manifest?.savings,
                )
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
        ui = ui.copy(openRun = run, runDetail = RunDetailState.Loading)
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
