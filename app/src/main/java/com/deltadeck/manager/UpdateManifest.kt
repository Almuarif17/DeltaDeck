package com.deltadeck.manager

import org.json.JSONObject

data class FullApk(val url: String, val sha256: String, val size: Long)

data class PatchEntry(
    val fromVersionCode: Long,
    val url: String,
    val sha256: String,
    val size: Long,
    val format: String,
)

data class UpdateManifest(
    val versionName: String,
    val versionCode: Long,
    val packageName: String,
    val fullApk: FullApk,
    val patches: List<PatchEntry>,
    val signerCertSha256: String?,
)

/** Parses update.json schema v2. Unknown fields are ignored. */
object UpdateManifestParser {
    fun parse(json: String, expectedPackage: String): UpdateManifest {
        val root = JSONObject(json)
        val pkg = root.getString("packageName")
        if (pkg != expectedPackage) throw IllegalArgumentException("package mismatch")

        val full = root.getJSONObject("fullApk")
        val patches = mutableListOf<PatchEntry>()
        val patchesArr = root.optJSONArray("patches")
        if (patchesArr != null) {
            for (i in 0 until patchesArr.length()) {
                val p = patchesArr.getJSONObject(i)
                patches.add(
                    PatchEntry(
                        fromVersionCode = p.getLong("fromVersionCode"),
                        url = p.getString("url"),
                        sha256 = p.getString("sha256"),
                        size = p.getLong("size"),
                        format = p.optString("format", "bsdiff"),
                    )
                )
            }
        }

        val signer = if (root.has("signerCertSha256") && !root.isNull("signerCertSha256")) {
            root.getString("signerCertSha256")
        } else {
            null
        }

        return UpdateManifest(
            versionName = root.getString("versionName"),
            versionCode = root.getLong("versionCode"),
            packageName = pkg,
            fullApk = FullApk(
                url = full.getString("url"),
                sha256 = full.getString("sha256"),
                size = full.getLong("size"),
            ),
            patches = patches,
            signerCertSha256 = signer,
        )
    }
}
