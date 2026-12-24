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
    val isPrivate: Boolean,
    val defaultBranch: String,
    /** ISO 8601 in UTC, e.g. 2026-12-24T01:36:49Z. */
    val updatedAt: String?,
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
                    isPrivate = json.getBoolean("private"),
                    defaultBranch = json.getString("default_branch"),
                    updatedAt = json.stringOrNull("updated_at"),
                )
            }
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
