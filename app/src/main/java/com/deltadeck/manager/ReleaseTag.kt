package com.deltadeck.manager

import org.json.JSONException
import org.json.JSONObject

/** Values and the latest-published information used by the create-tag section. */
data class ReleaseTagForm(
    val tag: String = "",
    val versionCode: String = "",
    val latestTag: String? = null,
    val latestCode: Long? = null,
)

/** The create-tag section is independent of the detail reload, just like workflow triggering. */
data class ReleaseTagState(
    val form: ReleaseTagForm = ReleaseTagForm(),
    val dialogOpen: Boolean = false,
    val sending: Boolean = false,
    val message: String? = null,
    val failed: Boolean = false,
)

data class ReleaseTagResult(val message: String, val failed: Boolean)

private val RELEASE_TAG = Regex("""^v\d+\.\d+\.\d+$""")
private val VERSION_CODE = Regex("""^[0-9]+$""")
private val SEMVER_TAG = Regex("""^v(\d+)\.(\d+)\.(\d+)$""")

fun isValidReleaseTag(tag: String): Boolean = RELEASE_TAG.matches(tag)

/** Null for empty, non-numeric, zero, negative, or overflowing values. */
fun versionCodeOrNull(value: String): Long? {
    if (!VERSION_CODE.matches(value)) return null
    return value.toLongOrNull()?.takeIf { it >= 1 }
}

/** The next patch tag, or an empty string when the latest tag is not v<int>.<int>.<int>. */
fun nextReleaseTag(latestTag: String?): String {
    val match = SEMVER_TAG.matchEntire(latestTag.orEmpty()) ?: return ""
    val patch = match.groupValues[3].toLongOrNull() ?: return ""
    if (patch == Long.MAX_VALUE) return ""
    return "v${match.groupValues[1]}.${match.groupValues[2]}.${patch + 1}"
}

fun nextVersionCode(latestCode: Long?): String =
    latestCode?.let { if (it == Long.MAX_VALUE) "" else (it + 1).toString() }.orEmpty()

/**
 * Reads the integer versionCode from an update.json or release.json manifest.
 * ChronicTube's release.json also uses versionCode; code is accepted as a fallback for release.json.
 */
fun parseManifestVersionCode(body: String, assetName: String): Long {
    val json = JSONObject(body)
    val value = when (assetName) {
        "update.json" -> json.opt("versionCode")
        "release.json" -> json.opt("versionCode") ?: json.opt("code")
        else -> throw JSONException("Unknown manifest")
    } ?: throw JSONException("Missing version code")
    val code = value.toString().toLongOrNull() ?: throw JSONException("Invalid version code")
    if (code < 1) throw JSONException("Invalid version code")
    return code
}
