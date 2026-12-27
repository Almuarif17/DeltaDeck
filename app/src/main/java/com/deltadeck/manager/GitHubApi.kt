package com.deltadeck.manager

import android.util.Base64
import java.io.IOException
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.Response
import okio.BufferedSink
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

data class GitHubReleaseAsset(
    val name: String,
    val browserDownloadUrl: String?,
)

data class GitHubRelease(
    val tag: String,
    /** The tag again when the release has no name of its own. */
    val name: String,
    val publishedAt: String?,
    val assetNames: List<String>,
    val assets: List<GitHubReleaseAsset> = emptyList(),
    /** The releases/latest ID used by the notes PATCH. */
    val id: Long = 0L,
    /** Plain release notes; null and missing bodies are both empty. */
    val body: String = "",
)

data class GitHubRun(
    val name: String,
    /** For example queued, in_progress or completed. */
    val status: String,
    /** For example success or failure; null until the run has finished. */
    val conclusion: String?,
    val event: String,
    val createdAt: String,
    /** The id used by the run-detail endpoints; zero only for older synthetic list data. */
    val id: Long = 0L,
    /** Branch or tag, as returned by GitHub. */
    val ref: String = "",
)

data class GitHubWorkflow(
    val id: Long,
    val name: String,
    /** For example .github/workflows/release.yml. */
    val path: String,
    /** For example active or disabled_manually. */
    val state: String,
    /** Whether the workflow file allows starting it by hand. */
    val canTrigger: Boolean,
    /** Inputs declared by workflow_dispatch, in the order written in the file. */
    val inputs: List<WorkflowInput> = emptyList(),
)

/** GitHub answered with an error status. Carries only the status code, never the response. */
class GitHubApiException(val statusCode: Int) : Exception("GitHub answered HTTP $statusCode")

/**
 * GitHub REST calls; [triggerWorkflow], [createTagRef], and [updateReleaseNotes] are the only
 * ones that change anything. They stop when the calling coroutine is cancelled.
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

    /** The curated order, or null when the optional fleet file cannot be used. */
    suspend fun fleetOrderOrNull(token: String, login: String): List<String>? = try {
        get("/repos/$login/DeltaDeck/contents/fleet.yml", token) { body ->
            val content = JSONObject(body).getString("content").filterNot { it.isWhitespace() }
            parseFleet(String(Base64.decode(content, Base64.DEFAULT)))
        }
    } catch (e: GitHubApiException) {
        if (e.statusCode == 401) throw e else null
    } catch (_: IOException) {
        null
    } catch (_: IllegalArgumentException) {
        null
    }

    /** Null when the repository has no published release. */
    suspend fun latestRelease(token: String, fullName: String): GitHubRelease? =
        try {
            get("/repos/$fullName/releases/latest", token) { body ->
                val json = JSONObject(body)
                val tag = json.getString("tag_name")
                val assetArray = runCatching { json.getJSONArray("assets") }.getOrNull()
                val assets = assetArray?.let { array ->
                    (0 until array.length()).mapNotNull { index ->
                        runCatching {
                            val asset = array.getJSONObject(index)
                            GitHubReleaseAsset(
                                name = asset.getString("name"),
                                browserDownloadUrl = runCatching {
                                    asset.stringOrNull("browser_download_url")
                                }.getOrNull(),
                            )
                        }.getOrNull()
                    }
                }.orEmpty()
                GitHubRelease(
                    tag = tag,
                    name = json.stringOrNull("name")?.ifBlank { null } ?: tag,
                    publishedAt = json.stringOrNull("published_at"),
                    assetNames = assets.map { it.name },
                    assets = assets,
                    id = json.optLong("id"),
                    body = json.stringOrNull("body").orEmpty(),
                )
            }
        } catch (e: GitHubApiException) {
            if (e.statusCode == 404) null else throw e
        }

    /**
     * The latest manifest code and optional update.json savings for the detail screen. Failures
     * leave both values empty; a rejected login is still important and is rethrown for the
     * existing global handling. The manifest is fetched once for both values.
     */
    suspend fun manifestDataOrNull(token: String, release: GitHubRelease): ReleaseManifestData? =
        try {
            readManifest(token, release) { body, assetName ->
                ReleaseManifestData(
                    versionCode = runCatching {
                        parseManifestVersionCode(body, assetName)
                    }.getOrNull(),
                    savings = if (assetName == "update.json") {
                        runCatching { parseReleaseSavings(body) }.getOrNull()
                    } else {
                        null
                    },
                )
            }
        } catch (e: GitHubApiException) {
            if (e.statusCode == 401) throw e else null
        } catch (_: IOException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        }

    /**
     * The latest manifest code for form prefill. Failures leave the field empty; a rejected login
     * is still important and is rethrown for the existing global handling.
     */
    suspend fun manifestCodeOrNull(token: String, release: GitHubRelease): Long? =
        try {
            readManifestCode(token, release)
        } catch (e: GitHubApiException) {
            if (e.statusCode == 401) throw e else null
        } catch (_: IOException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        }

    /** Null means no published release. Any other manifest failure is an IOException for the guard. */
    suspend fun readLatestManifestCode(token: String, fullName: String): Long? {
        val release = latestRelease(token, fullName) ?: return null
        return readManifestCode(token, release)
    }

    private suspend fun readManifestCode(token: String, release: GitHubRelease): Long =
        readManifest(token, release) { body, assetName ->
            parseManifestVersionCode(body, assetName)
        }

    /** Reads the same update.json/release.json asset used by the version-code flow. */
    private suspend fun <T> readManifest(
        token: String,
        release: GitHubRelease,
        parse: (body: String, assetName: String) -> T,
    ): T {
        val asset = release.assets.firstOrNull { it.name == "update.json" }
            ?: release.assets.firstOrNull { it.name == "release.json" }
            ?: throw IOException("No version manifest")
        val url = asset.browserDownloadUrl ?: throw IOException("Manifest has no download URL")
        return try {
            get(url, token) { body -> parse(body, asset.name) }
        } catch (e: GitHubApiException) {
            if (e.statusCode == 401) throw e
            throw IOException("Manifest could not be read")
        } catch (e: IOException) {
            throw e
        } catch (_: IllegalArgumentException) {
            throw IOException("Manifest URL is invalid")
        }
    }

    /** True when the tag already exists; 404 means that it is available. */
    suspend fun tagExists(token: String, fullName: String, tag: String): Boolean =
        try {
            get("/repos/$fullName/git/ref/tags/$tag", token) { true }
        } catch (e: GitHubApiException) {
            if (e.statusCode == 404) false else throw e
        }

    /** The commit currently pointed to by the repository's default branch. */
    suspend fun headSha(token: String, fullName: String, branch: String): String =
        get("/repos/$fullName/git/ref/heads/$branch", token) { body ->
            JSONObject(body).getJSONObject("object").getString("sha")
        }

    /** Creates a lightweight tag ref. The body is one-shot, like the workflow dispatch body. */
    suspend fun createTagRef(token: String, fullName: String, tag: String, sha: String) {
        val body = JSONObject()
            .put("ref", "refs/tags/$tag")
            .put("sha", sha)
        val request = request("/repos/$fullName/git/refs", token)
            .post(OneShotJson(body))
            .build()
        http.newCall(request).awaitBody()
    }

    /** Updates only the notes field of the release identified by releases/latest. */
    suspend fun updateReleaseNotes(
        token: String,
        fullName: String,
        releaseId: Long,
        notes: String,
    ) {
        val body = JSONObject().put("body", notes)
        val request = request("/repos/$fullName/releases/$releaseId", token)
            .patch(OneShotJson(body))
            .build()
        http.newCall(request).awaitBody(expectedStatus = 200)
    }

    /** The 20 newest workflow runs. */
    suspend fun recentRuns(token: String, fullName: String): List<GitHubRun> =
        get("/repos/$fullName/actions/runs?per_page=20", token) { body ->
            val array = JSONObject(body).getJSONArray("workflow_runs")
            List(array.length()) { index -> parseRun(array.getJSONObject(index)) }
        }

    /** One run and its jobs. Both requests are read-only GETs. */
    suspend fun runDetail(token: String, fullName: String, runId: Long): GitHubRunDetail {
        val run = get("/repos/$fullName/actions/runs/$runId", token) { body ->
            parseRun(JSONObject(body), requireDetail = true)
        }
        val jobs = get("/repos/$fullName/actions/runs/$runId/jobs?per_page=100", token) { body ->
            parseRunJobs(JSONObject(body))
        }
        return GitHubRunDetail(run = run, jobs = jobs)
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
            val workflows = get("/repos/$fullName/actions/workflows?per_page=100", token) { body ->
                val array = JSONObject(body).getJSONArray("workflows")
                List(array.length()) { index ->
                    val json = array.getJSONObject(index)
                    GitHubWorkflow(
                        id = json.getLong("id"),
                        name = json.getString("name"),
                        path = json.getString("path"),
                        state = json.getString("state"),
                        canTrigger = false,
                    )
                }
            }
            // The list doesn't say which workflows can be started by hand; only their files do.
            coroutineScope {
                workflows.map { workflow ->
                    async {
                        val details = workflowDetails(token, fullName, workflow.path)
                        workflow.copy(canTrigger = details.first, inputs = details.second)
                    }
                }.awaitAll()
            }
        } catch (e: GitHubApiException) {
            if (e.statusCode == 403 || e.statusCode == 404) null else throw e
        }

    /** False on any failure, so a file that can't be read never hides the workflow itself. */
    private suspend fun workflowDetails(
        token: String,
        fullName: String,
        path: String,
    ): Pair<Boolean, List<WorkflowInput>> =
        try {
            get("/repos/$fullName/contents/$path", token) { body ->
                val content = JSONObject(body).getString("content")
                val yaml = String(Base64.decode(content, Base64.DEFAULT))
                val canTrigger = hasManualTrigger(yaml)
                // A bad inputs block must not hide an otherwise usable Trigger button.
                val inputs = try {
                    parseWorkflowInputs(yaml)
                } catch (_: Exception) {
                    emptyList()
                }
                canTrigger to inputs
            }
        } catch (_: GitHubApiException) {
            false to emptyList()
        } catch (_: IOException) {
            false to emptyList()
        } catch (_: IllegalArgumentException) {
            // Not valid base64.
            false to emptyList()
        }

    /**
     * Starts a run on [ref]. Empty optional values are omitted; all supplied values are strings.
     * An empty [inputs] map means the workflow declared no inputs, so the key is omitted too.
     */
    suspend fun triggerWorkflow(
        token: String,
        fullName: String,
        workflowId: Long,
        ref: String,
        inputs: Map<String, String> = emptyMap(),
    ) {
        val body = JSONObject().put("ref", ref)
        if (inputs.isNotEmpty()) {
            val values = JSONObject()
            inputs.forEach { (name, value) ->
                if (value.isNotEmpty()) values.put(name, value)
            }
            body.put("inputs", values)
        }
        val request = request("/repos/$fullName/actions/workflows/$workflowId/dispatches", token)
            .post(OneShotJson(body))
            .build()
        http.newCall(request).awaitBody()
    }

    private fun parseRun(json: JSONObject, requireDetail: Boolean = false): GitHubRun {
        // Keep the recent-list fallback unchanged; only the detail response needs these fields.
        val name = json.stringOrNull("name")
            ?: if (requireDetail) json.stringOrNull("display_title") else null
        val status = json.stringOrNull("status")
        val ref = json.stringOrNull("head_branch") ?: json.stringOrNull("ref")
        if (requireDetail) {
            if (name == null) throw JSONException("Missing run name")
            if (status == null) throw JSONException("Missing run status")
            if (ref == null) throw JSONException("Missing run ref")
        }
        return GitHubRun(
            name = name ?: "Unnamed workflow",
            status = status ?: "unknown",
            conclusion = json.stringOrNull("conclusion"),
            event = if (requireDetail) json.requiredString("event") else json.getString("event"),
            createdAt = if (requireDetail) {
                json.requiredString("created_at")
            } else {
                json.getString("created_at")
            },
            id = if (requireDetail) json.getLong("id") else json.optLong("id"),
            ref = ref.orEmpty(),
        )
    }

    private fun parseRunJobs(json: JSONObject): List<GitHubRunJob> {
        val jobs = json.getJSONArray("jobs")
        return List(jobs.length()) { index ->
            val job = jobs.getJSONObject(index)
            val steps = job.getJSONArray("steps")
            GitHubRunJob(
                name = job.requiredString("name"),
                status = job.requiredString("status"),
                conclusion = job.stringOrNull("conclusion"),
                steps = List(steps.length()) { stepIndex ->
                    val step = steps.getJSONObject(stepIndex)
                    GitHubRunStep(
                        number = step.getInt("number"),
                        name = step.requiredString("name"),
                        status = step.requiredString("status"),
                        conclusion = step.stringOrNull("conclusion"),
                    )
                },
            )
        }
    }

    private suspend fun <T> get(path: String, token: String, parse: (String) -> T): T =
        withContext(Dispatchers.IO) {
            val body = http.newCall(request(path, token).build()).awaitBody()
            try {
                parse(body)
            } catch (_: JSONException) {
                // The cause is dropped because its message would quote the response.
                throw IOException("GitHub sent an unreadable answer")
            }
        }

    private fun request(path: String, token: String): Request.Builder =
        Request.Builder()
            // Manifest assets use their browser_download_url; API paths use the API root.
            .url(if (path.startsWith("https://") || path.startsWith("http://")) path else BASE_URL + path)
            .header("Authorization", "Bearer $token")
            .header("Accept", "application/vnd.github+json")
            .header("X-GitHub-Api-Version", "2022-11-28")

    private suspend fun Call.awaitBody(expectedStatus: Int? = null): String =
        suspendCancellableCoroutine { continuation ->
            continuation.invokeOnCancellation { cancel() }
            enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    continuation.resumeWithException(e)
                }

                override fun onResponse(call: Call, response: Response) {
                    continuation.resumeWith(
                        runCatching {
                            response.use {
                                if (expectedStatus != null) {
                                    if (it.code != expectedStatus) throw GitHubApiException(it.code)
                                } else if (!it.isSuccessful) {
                                    throw GitHubApiException(it.code)
                                }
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

    private fun JSONObject.requiredString(name: String): String =
        stringOrNull(name) ?: throw JSONException("Missing $name")

    /** OkHttp may resend other bodies when the connection drops, which could start a second run. */
    private class OneShotJson(json: JSONObject) : RequestBody() {
        private val bytes = json.toString().toByteArray()

        override fun contentType(): MediaType = "application/json".toMediaType()
        override fun contentLength(): Long = bytes.size.toLong()
        override fun isOneShot(): Boolean = true
        override fun writeTo(sink: BufferedSink) {
            sink.write(bytes)
        }
    }

    private companion object {
        const val BASE_URL = "https://api.github.com"
    }
}
