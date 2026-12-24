package com.deltadeck.manager

import android.os.SystemClock
import java.io.IOException
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.json.JSONException
import org.json.JSONObject

/** GitHub said no. [message] is written for the user and never contains a token or code. */
class GitHubAuthException(message: String) : Exception(message)

/** Not a data class on purpose: a generated toString() would expose the device code. */
class DeviceCode(
    val userCode: String,
    val deviceCode: String,
    val verificationUri: String,
    val expiresInSeconds: Long,
    val intervalSeconds: Long,
)

/**
 * GitHub's OAuth Device Flow. Both calls stop when the calling coroutine is cancelled.
 * Never log anything from this class: requests and responses carry codes and tokens.
 */
class GitHubAuth(private val http: OkHttpClient = OkHttpClient()) {

    /** Step 1: ask GitHub for the short code the user types on the verification page. */
    suspend fun requestDeviceCode(clientId: String): DeviceCode {
        val json = post(DEVICE_CODE_URL, "client_id" to clientId, "scope" to SCOPE)
        json.text("error")?.let { throw GitHubAuthException(describe(it)) }
        return DeviceCode(
            userCode = json.required("user_code"),
            deviceCode = json.required("device_code"),
            verificationUri = json.text("verification_uri") ?: json.required("verification_url"),
            expiresInSeconds = json.optLong("expires_in", DEFAULT_EXPIRY_SECONDS),
            intervalSeconds = json.optLong("interval", MIN_INTERVAL_SECONDS),
        )
    }

    /** Step 2: keep asking until the user approves, refuses, or the code expires. */
    suspend fun waitForToken(
        clientId: String,
        code: DeviceCode,
        onStatus: (String) -> Unit,
    ): String {
        // elapsedRealtime keeps counting while the phone sleeps.
        val deadline = SystemClock.elapsedRealtime() + code.expiresInSeconds * 1000
        var waitSeconds = maxOf(code.intervalSeconds, MIN_INTERVAL_SECONDS)
        while (true) {
            delay(waitSeconds * 1000)
            if (SystemClock.elapsedRealtime() >= deadline) {
                throw GitHubAuthException(describe("expired_token"))
            }
            val json = try {
                post(
                    ACCESS_TOKEN_URL,
                    "client_id" to clientId,
                    "device_code" to code.deviceCode,
                    "grant_type" to DEVICE_GRANT_TYPE,
                )
            } catch (_: IOException) {
                // Common while the browser is in front; the code is still valid, so keep trying.
                onStatus("Can't reach GitHub. Trying again...")
                continue
            }
            json.text("access_token")?.let { return it }
            when (val error = json.text("error")) {
                "authorization_pending" -> onStatus("Waiting for you to approve on GitHub...")
                "slow_down" -> {
                    waitSeconds = maxOf(waitSeconds + SLOW_DOWN_SECONDS, json.optLong("interval"))
                    onStatus("GitHub asked to slow down. Checking every $waitSeconds seconds...")
                }
                else -> throw GitHubAuthException(describe(error))
            }
        }
    }

    private suspend fun post(url: String, vararg fields: Pair<String, String>): JSONObject =
        withContext(Dispatchers.IO) {
            val form = FormBody.Builder().apply { fields.forEach { (k, v) -> add(k, v) } }.build()
            val request = Request.Builder()
                .url(url)
                .header("Accept", "application/json")
                .post(form)
                .build()
            val body = http.newCall(request).awaitBody()
            try {
                JSONObject(body)
            } catch (_: JSONException) {
                // The cause is dropped because its message would quote the response.
                throw IOException("GitHub sent an unreadable answer")
            }
        }

    /** Error answers also arrive as JSON, with any status code, so only 5xx counts as a failure. */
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
                            if (it.code >= 500) throw IOException("GitHub error ${it.code}")
                            it.body?.string().orEmpty()
                        }
                    },
                )
            }
        })
    }

    private fun JSONObject.text(name: String): String? =
        if (isNull(name)) null else optString(name).ifEmpty { null }

    private fun JSONObject.required(name: String): String =
        text(name) ?: throw IOException("GitHub's answer has no $name")

    private fun describe(error: String?): String = when (error) {
        "expired_token" -> "The code expired before it was approved. Press Start to get a new one."
        "access_denied" -> "The login was refused on GitHub."
        "device_flow_disabled" ->
            "Device Flow is off for this OAuth app. Turn on \"Enable Device Flow\" in its GitHub settings."
        // "Not Found" is what GitHub answers when the Client ID doesn't exist.
        "incorrect_client_credentials", "Not Found" -> "GitHub doesn't know this Client ID. Check it for typos."
        else -> "GitHub refused the login (${error ?: "no reason given"})."
    }

    private companion object {
        const val DEVICE_CODE_URL = "https://github.com/login/device/code"
        const val ACCESS_TOKEN_URL = "https://github.com/login/oauth/access_token"
        const val DEVICE_GRANT_TYPE = "urn:ietf:params:oauth:grant-type:device_code"
        const val SCOPE = "repo workflow"
        const val MIN_INTERVAL_SECONDS = 5L
        const val SLOW_DOWN_SECONDS = 5L
        const val DEFAULT_EXPIRY_SECONDS = 900L
    }
}
