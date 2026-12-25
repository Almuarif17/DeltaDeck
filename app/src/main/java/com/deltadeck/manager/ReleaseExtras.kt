package com.deltadeck.manager

import java.util.Locale
import org.json.JSONException
import org.json.JSONObject

/** Byte sizes from the latest release's update.json manifest. */
data class ReleaseSavings(
    val fullSize: Long,
    val patchSize: Long,
)

/** The existing manifest version code plus optional savings metadata. */
data class ReleaseManifestData(
    val versionCode: Long?,
    val savings: ReleaseSavings?,
)

/** State for the release-notes editor; the release body itself stays in DetailState. */
data class ReleaseNotesState(
    val dialogOpen: Boolean = false,
    val draft: String = "",
    val sending: Boolean = false,
    val message: String? = null,
    val failed: Boolean = false,
    /** HTTP failures deliberately hide the old body until a successful save or reload. */
    val hideBody: Boolean = false,
)

data class ReleaseNotesResult(
    val message: String,
    val failed: Boolean,
    /** Null preserves the current visibility after a network failure. */
    val hideBody: Boolean? = null,
)

/**
 * Reads fullApk.size and the smallest valid patches[].size from update.json.
 * Null means that the manifest does not contain usable savings data.
 */
fun parseReleaseSavings(body: String): ReleaseSavings? {
    return try {
        val json = JSONObject(body)
        val fullSize = json.getJSONObject("fullApk").getLong("size")
        val patches = json.getJSONArray("patches")
        val patchSizes = (0 until patches.length()).mapNotNull { index ->
            runCatching { patches.getJSONObject(index).getLong("size") }.getOrNull()
        }.filter { it > 0 }
        val patchSize = patchSizes.minOrNull() ?: return null
        if (fullSize <= 0 || patchSize >= fullSize) return null
        ReleaseSavings(fullSize = fullSize, patchSize = patchSize)
    } catch (_: JSONException) {
        null
    } catch (_: IllegalArgumentException) {
        null
    }
}

/** Human-readable binary size, using the requested KB/MB units and one decimal. */
fun humanSize(bytes: Long): String = if (bytes >= 1024L * 1024L) {
    String.format(Locale.US, "%.1f MB", bytes.toDouble() / (1024.0 * 1024.0))
} else {
    String.format(Locale.US, "%.1f KB", bytes.toDouble() / 1024.0)
}

/** The single savings line shown under the latest release assets. */
fun formatSavingsLine(savings: ReleaseSavings): String {
    val percent = (savings.fullSize - savings.patchSize).toDouble() *
        100.0 / savings.fullSize
    val percentText = String.format(Locale.US, "%.1f", percent)
    return "Full ${humanSize(savings.fullSize)} - smallest patch ${humanSize(savings.patchSize)} " +
        "($percentText% smaller)"
}
