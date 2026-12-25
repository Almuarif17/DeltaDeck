package com.deltadeck.manager

/** A single workflow run and the jobs returned for it. */
data class GitHubRunDetail(
    val run: GitHubRun,
    val jobs: List<GitHubRunJob>,
)

data class GitHubRunJob(
    val name: String,
    val status: String,
    val conclusion: String?,
    val steps: List<GitHubRunStep>,
)

data class GitHubRunStep(
    val number: Int,
    val name: String,
    val status: String,
    val conclusion: String?,
) {
    /** Only GitHub's failure conclusion marks a step red; other statuses stay as returned. */
    val failed: Boolean
        get() = conclusion == "failure"
}

/** Kept outside [DetailState], so Back to the repository does not discard its loaded state. */
sealed interface RunDetailState {
    data object Idle : RunDetailState
    data object Loading : RunDetailState
    data object NotFound : RunDetailState
    data class Failed(val message: String) : RunDetailState
    data class Loaded(val detail: GitHubRunDetail) : RunDetailState
}

/** Keep status and conclusion exactly as GitHub returned them, including underscores. */
fun runStatusText(status: String, conclusion: String?): String =
    listOfNotNull(status, conclusion).joinToString(" / ")

/** The single job line, including the conclusion when GitHub supplied one. */
fun runJobText(job: GitHubRunJob): String =
    "${job.name} - ${runStatusText(job.status, job.conclusion)}"

/** The required numbered step line; an unfinished step uses its raw status. */
fun runStepText(step: GitHubRunStep): String =
    "${step.number}. ${step.name} - ${step.conclusion ?: step.status}"

/** Text for the non-loaded run screen; null means the loaded content should be shown. */
fun runDetailMessage(state: RunDetailState): String? = when (state) {
    RunDetailState.Idle, RunDetailState.Loading -> "Loading..."
    RunDetailState.NotFound -> "Run not found"
    is RunDetailState.Failed -> state.message
    is RunDetailState.Loaded -> null
}
