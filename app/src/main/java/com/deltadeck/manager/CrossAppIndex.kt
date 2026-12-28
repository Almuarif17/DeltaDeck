package com.deltadeck.manager

import org.json.JSONObject

/** One entry from the frozen central-index schema v1. */
data class AppUpdateEntry(
    val packageName: String,
    val displayName: String,
    val tag: String,
    val latestVersionName: String,
    val latestVersionCode: Long,
    val updateJsonUrl: String,
    val signerCertSha256: String,
)

/** An installed target that is older than its indexed release. */
data class AppUpdateRow(
    val entry: AppUpdateEntry,
    val installedVersionName: String,
    val installedVersionCode: Long,
) {
    val label: String
        get() = "${entry.displayName} $installedVersionName -> ${entry.latestVersionName}"
}

/** Parses the central index without ever deriving download URLs from release tags. */
object CrossAppIndexParser {
    fun parse(json: String, ownPackage: String? = null): List<AppUpdateEntry> {
        val root = JSONObject(json)
        if (root.getInt("schemaVersion") != 1) {
            throw IllegalArgumentException("unsupported index schema")
        }
        val apps = root.getJSONArray("apps")
        val result = mutableListOf<AppUpdateEntry>()
        for (i in 0 until apps.length()) {
            val item = apps.getJSONObject(i)
            val packageName = item.getString("packageName")
            if (packageName == ownPackage) continue
            val updateJsonUrl = item.getString("updateJsonUrl")
            if (!updateJsonUrl.startsWith("https://")) {
                throw IllegalArgumentException("update URL must be HTTPS")
            }
            result.add(
                AppUpdateEntry(
                    packageName = packageName,
                    displayName = item.getString("displayName"),
                    tag = item.getString("tag"),
                    latestVersionName = item.getString("latestVersionName"),
                    latestVersionCode = item.getLong("latestVersionCode"),
                    updateJsonUrl = updateJsonUrl,
                    signerCertSha256 = item.getString("signerCertSha256"),
                )
            )
        }
        return result
    }
}
