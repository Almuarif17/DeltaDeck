package com.deltadeck.manager

import java.io.IOException
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

data class GitHubUser(val login: String, val name: String?)

data class GitHubRepo(
    val name: String,
    /** owner/name, as used in API paths. */
    val fullName: String,
    val isPrivate: Boolean,
    val defaultBranch: String,
    /** ISO 8601 in UTC, e.g. 2026-12-24T01:36:49Z. */
    val updatedAt: String?,
)

data class GitHubRelease(
    val tag: String,
    /** The tag again when the release has no name of its own. */
    val name: String,
    val publishedAt: String?,
    val assetNames: List<String>,
)

data class GitHubRun(
    val name: String,
    /** For example queued, in_progress or completed. */
    val status: String,
    /** For example success or failure; null until the run has finished. */
    val conclusion: String?,
    val event: String,
    val createdAt: String,
)

data class GitHubWorkflow(
    val name: String,
    /** For example .github/workflows/release.yml. */
    val path: String,
    /** For example active or disabled_manually. */
    val state: String,
)

/** GitHub answered with an error status. Carries only the status code, never the response. */
class GitHubApiException(val statusCode: Int) : Exception("GitHub answered HTTP $statusCode")

/**
 * Read-only GitHub REST calls. They stop when the calling coroutine is cancelled.
 * Never log anything from this class: every request carries the token.
 */
class GitHubApi(private val http: OkHttpClient = OkHttpClient()) {

    suspend fun user(token: String): GitHubUser = get("/user", token) { body ->
        val json = JSONObject(body)
        GitHubUser(login = json.getString("login"), name = json.stringOrNull("name"))
    }

    /** The 30 most recently updated repositories the user owns. */
    suspend fun repos(token: String): List<GitHubRepo> =
        get("/user/repos?affiliation=owner&sort=updated&per_page=30", token) { body ->
            val array = JSONArray(body)
            List(array.length()) { index ->
                val json = array.getJSONObject(index)
                GitHubRepo(
                    name = json.getString("name"),
                    fullName = json.getString("full_name"),
                    isPrivate = json.getBoolean("private"),
                    defaultBranch = json.getString("default_branch"),
                    updatedAt = json.stringOrNull("updated_at"),
                )
            }
        }

    /** Null when the repository has no published release. */
    suspend fun latestRelease(token: String, fullName: String): GitHubRelease? =
        try {
            get("/repos/$fullName/releases/latest", token) { body ->
                val json = JSONObject(body)
                val tag = json.getString("tag_name")
                val assets = json.getJSONArray("assets")
                GitHubRelease(
                    tag = tag,
                    name = json.stringOrNull("name")?.ifBlank { null } ?: tag,
                    publishedAt = json.stringOrNull("published_at"),
                    assetNames = List(assets.length()) { assets.getJSONObject(it).getString("name") },
                )
            }
        } catch (e: GitHubApiException) {
            if (e.statusCode == 404) null else throw e
        }

    /** The 5 newest workflow runs. */
    suspend fun recentRuns(token: String, fullName: String): List<GitHubRun> =
        get("/repos/$fullName/actions/runs?per_page=5", token) { body ->
            val array = JSONObject(body).getJSONArray("workflow_runs")
            List(array.length()) { index ->
                val json = array.getJSONObject(index)
                GitHubRun(
                    name = json.stringOrNull("name") ?: "Unnamed workflow",
                    status = json.stringOrNull("status") ?: "unknown",
                    conclusion = json.stringOrNull("conclusion"),
                    event = json.getString("event"),
                    createdAt = json.getString("created_at"),
                )
            }
        }

    /**
     * Names of the repository's Actions secrets; GitHub never returns their values.
     * Null when this login isn't allowed to see them.
     */
    suspend fun secretNames(token: String, fullName: String): Set<String>? =
        try {
            // 100 is also the most a repository can have, so there is never a second page.
            get("/repos/$fullName/actions/secrets?per_page=100", token) { body ->
                val array = JSONObject(body).getJSONArray("secrets")
                List(array.length()) { array.getJSONObject(it).getString("name") }.toSet()
            }
        } catch (e: GitHubApiException) {
            if (e.statusCode == 403 || e.statusCode == 404) null else throw e
        }

    /**
     * The repository's workflows in GitHub's order, at most 100.
     * Null when this login isn't allowed to see them.
     */
    suspend fun workflows(token: String, fullName: String): List<GitHubWorkflow>? =
        try {
            get("/repos/$fullName/actions/workflows?per_page=100", token) { body ->
                val array = JSONObject(body).getJSONArray("workflows")
                List(array.length()) { index ->
                    val json = array.getJSONObject(index)
                    GitHubWorkflow(
                        name = json.getString("name"),
                        path = json.getString("path"),
                        state = json.getString("state"),
                    )
                }
            }
        } catch (e: GitHubApiException) {
            if (e.statusCode == 403 || e.statusCode == 404) null else throw e
        }

    private suspend fun <T> get(path: String, token: String, parse: (String) -> T): T =
        withContext(Dispatchers.IO) {
            val request = Request.Builder()
                .url(BASE_URL + path)
                .header("Authorization", "Bearer $token")
                .header("Accept", "application/vnd.github+json")
                .header("X-GitHub-Api-Version", "2022-11-28")
                .build()
            val body = http.newCall(request).awaitBody()
            try {
                parse(body)
            } catch (_: JSONException) {
                // The cause is dropped because its message would quote the response.
                throw IOException("GitHub sent an unreadable answer")
            }
        }

    private suspend fun Call.awaitBody(): String = suspendCancellableCoroutine { continuation ->
        continuation.invokeOnCancellation { cancel() }
        enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                continuation.resumeWithException(e)
            }

            override fun onResponse(call: Call, response: Response) {
                continuation.resumeWith(
                    runCatching {
                        response.use {
                            if (!it.isSuccessful) throw GitHubApiException(it.code)
                            it.body?.string().orEmpty()
                        }
                    },
                )
            }
        })
    }

    /** Android's getString() turns a JSON null into the text "null", so check first. */
    private fun JSONObject.stringOrNull(name: String): String? =
        if (isNull(name)) null else getString(name)

    private companion object {
        const val BASE_URL = "https://api.github.com"
    }
}
