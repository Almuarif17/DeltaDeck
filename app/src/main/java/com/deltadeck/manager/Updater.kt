package com.deltadeck.manager

import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import androidx.core.content.FileProvider
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.zip.ZipInputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import org.json.JSONObject

/** The result of resolving a link without downloading any patch or APK. */
data class LinkResolution(
    val url: String,
    val manifest: UpdateManifest?,
    val indexEntries: List<AppUpdateEntry>?,
    val label: String,
    /** Optional browser link from the manifest; parsed without changing the manifest parser. */
    val releaseNotesUrl: String? = null,
)

/** The update method selected from the installed version and manifest patch coverage. */
enum class UpdatePreviewMethod { PATCH, FULL, FRESH_INSTALL }

enum class UpdatePreviewSigner { VERIFIED_INSTALLED, VERIFIED_STAMP, BLOCKED }

/** A read-only preview of an update. Computing it never downloads a patch or APK. */
data class UpdatePreviewPlan(
    val appName: String,
    val packageName: String,
    val installedVersionName: String?,
    val installedVersionCode: Long?,
    val targetVersionName: String,
    val targetVersionCode: Long,
    val method: UpdatePreviewMethod,
    val patchSizeBytes: Long?,
    val fullSizeBytes: Long,
    val signer: UpdatePreviewSigner,
    val signerLine: String,
    val canConfirm: Boolean,
    val isLatest: Boolean,
    val releaseNotesUrl: String?,
)

/** Manifest/index metadata and, for a manifest, its read-only update plan. */
data class RepoCheckResult(
    val resolution: LinkResolution,
    val displayName: String,
    val pinnedTag: String?,
    val previewPlan: UpdatePreviewPlan?,
    val coverageNote: String?,
) {
    val pinLabel: String
        get() = pinnedTag?.let { "Pinned to $it" } ?: "Tracks latest release"
}

/**
 * Pure update-plan computation shared by repository, row, and link previews.
 * `expectedSignerSha256` is an optional index/self signer override; a blank override is
 * deliberately not replaced, because the existing row entry point treats it as a block.
 */
fun computeUpdatePreviewPlan(
    manifest: UpdateManifest,
    appName: String,
    installedVersionName: String?,
    installedVersionCode: Long?,
    installedSignerSha256: String?,
    releaseNotesUrl: String? = null,
    expectedSignerSha256: String? = null,
    publisherStamp: Boolean = false,
): UpdatePreviewPlan {
    val manifestSigner = manifest.signerCertSha256?.takeIf { it.isNotBlank() }
    val expectedSigner = expectedSignerSha256 ?: manifestSigner ?: installedSignerSha256
    val installed = installedVersionCode != null
    val installedMatchesExpected = installed &&
        installedSignerSha256 != null &&
        expectedSigner != null && expectedSigner.isNotBlank() &&
        installedSignerSha256.equals(expectedSigner, ignoreCase = true)
    val manifestMatchesInstalled = !installed || manifestSigner == null ||
        (installedSignerSha256 != null &&
            installedSignerSha256.equals(manifestSigner, ignoreCase = true))
    val blocked = if (!installed) {
        expectedSigner == null || expectedSigner.isBlank()
    } else {
        !installedMatchesExpected || !manifestMatchesInstalled
    }
    val isLatest = installedVersionCode != null && installedVersionCode >= manifest.versionCode
    val patch = if (installedVersionCode != null && !isLatest) {
        manifest.patches.firstOrNull {
            it.format == "bsdiff" && it.fromVersionCode == installedVersionCode
        }
    } else {
        null
    }
    val method = when {
        !installed -> UpdatePreviewMethod.FRESH_INSTALL
        patch != null -> UpdatePreviewMethod.PATCH
        else -> UpdatePreviewMethod.FULL
    }
    val verifiedAgainstStamp = publisherStamp ||
        (manifestSigner != null && expectedSigner != null &&
            expectedSigner.equals(manifestSigner, ignoreCase = true))
    val signer = when {
        blocked -> UpdatePreviewSigner.BLOCKED
        verifiedAgainstStamp -> UpdatePreviewSigner.VERIFIED_STAMP
        else -> UpdatePreviewSigner.VERIFIED_INSTALLED
    }
    val signerLine = when (signer) {
        UpdatePreviewSigner.VERIFIED_INSTALLED ->
            "Signer verified against the installed app."
        UpdatePreviewSigner.VERIFIED_STAMP ->
            "Signer verified against the publisher stamp."
        UpdatePreviewSigner.BLOCKED ->
            "Signer blocked - no update can be confirmed."
    }
    return UpdatePreviewPlan(
        appName = appName.ifBlank { manifest.packageName },
        packageName = manifest.packageName,
        installedVersionName = installedVersionName,
        installedVersionCode = installedVersionCode,
        targetVersionName = manifest.versionName,
        targetVersionCode = manifest.versionCode,
        method = method,
        patchSizeBytes = patch?.size,
        fullSizeBytes = manifest.fullApk.size,
        signer = signer,
        signerLine = signerLine,
        canConfirm = !blocked && !isLatest,
        isLatest = isLatest,
        releaseNotesUrl = releaseNotesUrl,
    )
}

/** Rows plus the packages whose rows came from a user-saved source. */
data class AppUpdateLoadResult(
    val rows: List<AppUpdateRow>,
    /** packageName -> saved source URL, used for tags and local removal. */
    val savedSourcePackages: Map<String, String>,
)

/** A local manifest package; patch/APK files are capped temporary cache files. */
data class ImportedPackageSelection(
    val manifest: UpdateManifest,
    val patchFiles: List<File>,
    val fullApkFile: File?,
    val singleFilePackage: Boolean,
    val currentVersionName: String?,
    val currentVersionCode: Long?,
)

/** Inspected bare APK. No installer is opened until the ViewModel confirms it. */
data class ApkImportInfo(
    val file: File,
    val packageName: String,
    val versionName: String,
    val versionCode: Long,
    val signerSha256: String?,
    val expectedSignerSha256: String?,
    val installed: Boolean,
    val hasSignerReference: Boolean,
    val signerMatches: Boolean,
)

/** Terminal failure: the update's signer does not match. Never install or fall back. */
class SignerMismatchException : Exception("signer mismatch")

/** Patch-stage failure carrying a short reason; triggers the full-download fallback. */
class PatchStageException(reason: String) : Exception(reason)

/**
 * On-device updater for DeltaDeck and indexed target apps. Every request is unauthenticated:
 * it must not reuse the stored GitHub token. All blocking network and disk work is dispatched to
 * IO; status callbacks run on the caller's dispatcher (MainViewModel uses the main dispatcher).
 */
class Updater(
    private val context: Context,
    private val client: OkHttpClient = OkHttpClient(),
) {
    /** The existing DeltaDeck self-update flow, with signer blocking before any download. */
    suspend fun checkAndUpdate(
        onStatus: (String) -> Unit,
        onSignerBlock: (String) -> Unit = {},
    ) {
        try {
            run(onStatus, onSignerBlock)
        } catch (e: CancellationException) {
            throw e
        } catch (_: SignerMismatchException) {
            onSignerBlock(context.packageName)
            onStatus(TEXT_SIGNER)
        } catch (_: Exception) {
            onStatus(TEXT_GENERIC_ERROR)
        }
    }

    private suspend fun run(
        onStatus: (String) -> Unit,
        onSignerBlock: (String) -> Unit = {},
    ) {
        val installedSigner = withContext(Dispatchers.IO) {
            SignerCheck.installedSignerSha256(context, context.packageName)
        }
        if (installedSigner == null ||
            !installedSigner.equals(EXPECTED_SELF_SIGNER_SHA256, ignoreCase = true)
        ) {
            onSignerBlock(context.packageName)
            onStatus(TEXT_SIGNER)
            return
        }
        onStatus(TEXT_CHECKING)
        val installedName = installedVersionName()
        val installedCode = installedVersionCode()

        val manifest = UpdateManifestParser.parse(
            withContext(Dispatchers.IO) { httpGetText(MANIFEST_URL) },
            context.packageName,
        )

        if (manifest.versionCode <= installedCode) {
            onStatus("You are on the latest version ($installedName).")
            return
        }

        updateFromManifest(
            manifest = manifest,
            installedCode = installedCode,
            targetPackage = context.packageName,
            requiredSigner = EXPECTED_SELF_SIGNER_SHA256,
            displayName = null,
            ignoreBlankManifestSigner = false,
            onStatus = onStatus,
            onInstallerLaunch = {},
        )
    }

    /** Finds installed, non-DeltaDeck apps whose indexed version is newer. */
    suspend fun loadAppUpdates(): List<AppUpdateRow> = loadAppUpdatesWithSources().rows

    /**
     * Loads the central/custom index and every saved source. A saved source replaces an index
     * entry with the same package, so an update can never be downloaded twice for that package.
     */
    suspend fun loadAppUpdatesWithSources(
        customIndexUrl: String? = null,
        savedSources: List<SavedLinkSource> = emptyList(),
    ): AppUpdateLoadResult = withContext(Dispatchers.IO) {
        val configuredIndex = customIndexUrl?.trim().orEmpty()
        val indexUrl = if (configuredIndex.isEmpty()) {
            APP_INDEX_URL
        } else {
            normalizeIndexUrl(configuredIndex) ?: throw IOException("Invalid custom index URL")
        }
        requireHttps(indexUrl)
        val indexJson = httpGetText(indexUrl)
        val indexEntries = CrossAppIndexParser.parse(indexJson, context.packageName)
        val entries = LinkedHashMap<String, AppUpdateEntry>()
        indexEntries.forEach { entries[it.packageName] = it }
        val savedPackages = mutableMapOf<String, String>()
        val resolutions = mutableMapOf<String, LinkResolution>(
            indexUrl to LinkResolution(indexUrl, null, indexEntries, fallbackLabel(indexUrl)),
        )
        savedSources.forEach { source ->
            val url = normalizeManifestUrl(source.url) ?: return@forEach
            val resolution = resolutions[url] ?: resolveLink(url).also { resolutions[url] = it }
            val sourceEntries = resolution.indexEntries
                ?: resolution.manifest?.let { manifest ->
                    listOf(entryFromManifest(manifest, url, source.label))
                }.orEmpty()
            sourceEntries.forEach { entry ->
                entries[entry.packageName] = entry
                // Keep the persisted URL here so Remove can clear exactly this source's tags.
                savedPackages[entry.packageName] = source.url
            }
        }
        val rows = entries.values.mapNotNull { rowForEntry(it) }
        // Every successful manual, launch, and worker check shares this one timestamp write.
        SettingsStore(context).recordCheckSuccess()
        AppUpdateLoadResult(rows = rows, savedSourcePackages = savedPackages)
    }

    /** Resolves a manifest or an index once; no patch or full APK is fetched here. */
    suspend fun resolveLink(input: String): LinkResolution = withContext(Dispatchers.IO) {
        val url = normalizeManifestUrl(input) ?: throw IOException("Link must be HTTPS")
        val json = httpGetText(url)
        val root = JSONObject(json)
        if (root.has("schemaVersion") && root.has("apps")) {
            val entries = CrossAppIndexParser.parse(json, context.packageName)
            LinkResolution(
                url = url,
                manifest = null,
                indexEntries = entries,
                label = fallbackLabel(url),
            )
        } else {
            val manifest = parseManifestJson(json)
            validateManifest(manifest)
            val label = root.optString("displayName").ifBlank {
                root.optString("name").ifBlank { manifest.packageName }
            }
            LinkResolution(
                url = url,
                manifest = manifest,
                indexEntries = null,
                label = label,
                releaseNotesUrl = releaseNotesUrl(root),
            )
        }
    }

    /**
     * Resolves a repository/release/index input and computes metadata without downloading a
     * patch or APK. The only network response read here is the manifest or index JSON.
     */
    suspend fun checkRepoLink(input: String): RepoCheckResult {
        val normalized = normalizeManifestUrl(input) ?: throw IOException("Link must be HTTPS")
        val resolution = resolveLink(normalized)
        val manifest = resolution.manifest
        val preview = if (manifest != null) previewResolvedLink(resolution) else null
        return RepoCheckResult(
            resolution = resolution,
            displayName = resolution.label.ifBlank {
                manifest?.packageName
                    ?: resolution.indexEntries?.firstOrNull()?.packageName
                    ?: normalized
            },
            pinnedTag = pinnedTag(input, resolution.url),
            previewPlan = preview,
            coverageNote = manifest?.let { patchCoverageNote(it) },
        )
    }

    /** Computes a preview from an already fetched resolution; this performs no network I/O. */
    suspend fun previewResolvedLink(resolution: LinkResolution): UpdatePreviewPlan? {
        val manifest = resolution.manifest ?: return null
        return previewManifest(
            manifest = manifest,
            appName = resolution.label,
            expectedSignerSha256 = null,
            publisherStamp = !manifest.signerCertSha256.isNullOrBlank(),
            releaseNotesUrl = resolution.releaseNotesUrl,
        )
    }

    /** Fetches only the row's manifest and returns its read-only update preview. */
    suspend fun previewApp(row: AppUpdateRow): UpdatePreviewPlan {
        val entry = row.entry
        val json = withContext(Dispatchers.IO) { httpGetText(entry.updateJsonUrl) }
        val manifest = UpdateManifestParser.parse(json, entry.packageName)
        validateManifest(manifest)
        if (manifest.versionCode != entry.latestVersionCode) {
            throw IOException("manifest version mismatch")
        }
        return previewManifest(
            manifest = manifest,
            appName = entry.displayName,
            expectedSignerSha256 = entry.signerCertSha256,
            publisherStamp = entry.signerCertSha256.isNotBlank() ||
                !manifest.signerCertSha256.isNullOrBlank(),
            releaseNotesUrl = releaseNotesUrl(JSONObject(json)),
        )
    }

    /** Reads PackageManager/signer metadata only; no patch, full APK, or installer is touched. */
    private suspend fun previewManifest(
        manifest: UpdateManifest,
        appName: String,
        expectedSignerSha256: String?,
        publisherStamp: Boolean,
        releaseNotesUrl: String?,
    ): UpdatePreviewPlan = withContext(Dispatchers.IO) {
        val installedInfo = try {
            context.packageManager.getPackageInfo(manifest.packageName, signingFlags())
        } catch (_: PackageManager.NameNotFoundException) {
            null
        }
        val installedSigner = if (installedInfo != null) {
            runCatching {
                SignerCheck.installedSignerSha256(context, manifest.packageName)
            }.getOrNull()
        } else {
            null
        }
        val expectedSigner = if (manifest.packageName == context.packageName) {
            EXPECTED_SELF_SIGNER_SHA256
        } else {
            expectedSignerSha256
        }
        computeUpdatePreviewPlan(
            manifest = manifest,
            appName = appName,
            installedVersionName = installedInfo?.versionName,
            installedVersionCode = installedInfo?.let { versionCode(it) },
            installedSignerSha256 = installedSigner,
            releaseNotesUrl = releaseNotesUrl,
            expectedSignerSha256 = expectedSigner,
            publisherStamp = publisherStamp,
        )
    }

    /** Reads a public manifest for the own-repository update button. */
    suspend fun readManifestUrl(url: String): UpdateManifest {
        val resolution = resolveLink(url)
        return resolution.manifest ?: throw IOException("Link is not an update manifest")
    }

    /** Update-from-link entry point. The manifest fetch is the only network request before the gate. */
    suspend fun updateFromLink(
        input: String,
        onStatus: (String) -> Unit,
        onInstallerLaunch: () -> Unit = {},
        onSignerBlock: (String) -> Unit = {},
    ) {
        try {
            val resolution = resolveLink(input)
            val manifest = resolution.manifest
                ?: throw IOException("Link did not resolve to update.json")
            updateResolvedManifest(
                manifest = manifest,
                manifestUrl = resolution.url,
                onStatus = onStatus,
                onInstallerLaunch = onInstallerLaunch,
                onSignerBlock = onSignerBlock,
            )
        } catch (e: CancellationException) {
            throw e
        } catch (_: SignerMismatchException) {
            onSignerBlock(context.packageName)
            onStatus(TEXT_SIGNER)
        } catch (e: Exception) {
            onStatus(updateErrorStatus(e))
        }
    }

    /** Public own-repo/link URL entry point; private authenticated fetch is deliberately not used. */
    suspend fun updateFromManifestUrl(
        url: String,
        onStatus: (String) -> Unit,
        onInstallerLaunch: () -> Unit = {},
        onSignerBlock: (String) -> Unit = {},
    ) {
        try {
            val manifest = readManifestUrl(url)
            updateResolvedManifest(
                manifest = manifest,
                manifestUrl = url,
                onStatus = onStatus,
                onInstallerLaunch = onInstallerLaunch,
                onSignerBlock = onSignerBlock,
            )
        } catch (e: CancellationException) {
            throw e
        } catch (_: SignerMismatchException) {
            onSignerBlock(context.packageName)
            onStatus(TEXT_SIGNER)
        } catch (e: Exception) {
            onStatus(updateErrorStatus(e))
        }
    }

    private fun updateErrorStatus(error: Exception): String {
        val message = error.message
        return if (message != null && message.contains("Google Drive refused", ignoreCase = true)) {
            message
        } else {
            TEXT_GENERIC_ERROR
        }
    }

    private fun fallbackLabel(url: String): String =
        url.substringAfterLast('/').ifBlank { url }

    /** Optional release-notes metadata is browser-only and must remain HTTPS. */
    private fun releaseNotesUrl(root: JSONObject): String? {
        val value = root.optString("releaseNotesUrl").trim()
        if (value.isEmpty()) return null
        return value.takeIf { candidate ->
            runCatching { requireHttps(candidate) }.isSuccess
        }
    }

    /** Describes patch coverage for the three source codes immediately before the target. */
    private fun patchCoverageNote(manifest: UpdateManifest): String {
        val sourceCodes = (1L..3L)
            .map { manifest.versionCode - it }
            .filter { it > 0L }
        if (sourceCodes.isEmpty()) return "No earlier source version codes to cover."
        val covered = sourceCodes.count { code ->
            manifest.patches.any { it.format == "bsdiff" && it.fromVersionCode == code }
        }
        return "Patch coverage for the last 3 source codes " +
            "(${sourceCodes.joinToString()}): $covered/${sourceCodes.size}."
    }

    /** The normalized URL preserves a tag pin; latest URLs do not match this expression. */
    private fun pinnedTag(input: String, normalizedUrl: String): String? {
        val inputPath = runCatching { URI(input.trim()).rawPath.orEmpty() }.getOrDefault("")
        val tagPage = Regex("^/([^/]+)/([^/]+)/releases/tag/([^/]+)/?$").find(inputPath)
        if (tagPage != null) return tagPage.groupValues[3]
        val normalizedPath = runCatching {
            URI(normalizedUrl).rawPath.orEmpty()
        }.getOrDefault("")
        return Regex("/releases/download/([^/]+)/update.json/?$")
            .find(normalizedPath)?.groupValues?.get(1)
    }

    private fun rowForEntry(entry: AppUpdateEntry): AppUpdateRow? {
        if (entry.packageName == context.packageName) return null
        val info = try {
            context.packageManager.getPackageInfo(entry.packageName, 0)
        } catch (_: PackageManager.NameNotFoundException) {
            return null
        }
        val installedCode = versionCode(info)
        if (installedCode >= entry.latestVersionCode) return null
        return AppUpdateRow(
            entry = entry,
            installedVersionName = info.versionName ?: "?",
            installedVersionCode = installedCode,
        )
    }

    private fun entryFromManifest(
        manifest: UpdateManifest,
        url: String,
        label: String,
    ): AppUpdateEntry {
        val installedSigner = runCatching {
            SignerCheck.installedSignerSha256(context, manifest.packageName)
        }.getOrNull()
        return AppUpdateEntry(
            packageName = manifest.packageName,
            displayName = label.ifBlank { manifest.packageName },
            tag = "",
            latestVersionName = manifest.versionName,
            latestVersionCode = manifest.versionCode,
            updateJsonUrl = url,
            signerCertSha256 = manifest.signerCertSha256?.takeIf { it.isNotBlank() }
                ?: installedSigner.orEmpty(),
        )
    }

    /**
     * Runs the standard pipeline for an already resolved manifest. Local import files are optional;
     * with no local files this is the same network patch/full path used by existing updates.
     */
    suspend fun updateResolvedManifest(
        manifest: UpdateManifest,
        manifestUrl: String? = null,
        localPatchFiles: List<File> = emptyList(),
        localFullApkFile: File? = null,
        onStatus: (String) -> Unit,
        onInstallerLaunch: () -> Unit = {},
        onSignerBlock: (String) -> Unit = {},
    ) {
        try {
            validateManifest(manifest)
            val packageName = manifest.packageName
            val installedInfo = withContext(Dispatchers.IO) {
                try {
                    context.packageManager.getPackageInfo(packageName, signingFlags())
                } catch (_: PackageManager.NameNotFoundException) {
                    null
                }
            }
            val installedCode = installedInfo?.let { versionCode(it) }
            val installedSigner = if (installedInfo != null) {
                withContext(Dispatchers.IO) {
                    SignerCheck.installedSignerSha256(context, packageName)
                }
            } else {
                null
            }
            val manifestSigner = manifest.signerCertSha256?.takeIf { it.isNotBlank() }
            val expectedSigner = when {
                packageName == context.packageName -> EXPECTED_SELF_SIGNER_SHA256
                manifestSigner != null -> manifestSigner
                else -> installedSigner
            }
            if (installedInfo != null &&
                (installedSigner == null || expectedSigner == null ||
                    !installedSigner.equals(expectedSigner, ignoreCase = true) ||
                    (manifestSigner != null &&
                        !installedSigner.equals(manifestSigner, ignoreCase = true)))
            ) {
                onSignerBlock(packageName)
                onStatus(TEXT_SIGNER)
                return
            }
            // A fresh install has no installed key to compare. Do not silently trust an
            // archive when the manifest supplies no signer reference either.
            if (installedInfo == null && expectedSigner == null) {
                onSignerBlock(packageName)
                onStatus(TEXT_SIGNER)
                return
            }
            if (installedCode != null && installedCode >= manifest.versionCode) {
                onStatus("You are on the latest version (${installedInfo?.versionName ?: "?"}).")
                return
            }

            val localPatch = if (localPatchFiles.isEmpty() || installedCode == null) {
                null
            } else {
                withContext(Dispatchers.IO) {
                    localPatchFiles.firstOrNull { file ->
                        manifest.patches.any { patch ->
                            patch.format == "bsdiff" &&
                                patch.fromVersionCode == installedCode &&
                                file.length() == patch.size &&
                                runCatching { Verifier.sha256Hex(file) }.getOrNull() ==
                                patch.sha256.lowercase()
                        }
                    }
                }
            }
            if (installedCode != null && localPatchFiles.isNotEmpty() && localPatch == null) {
                onStatus("Imported patch does not match the manifest for this installed version.")
                return
            }
            val ignoreBlankManifestSigner =
                packageName != context.packageName && manifest.signerCertSha256.isNullOrBlank()
            updateFromManifest(
                manifest = manifest,
                installedCode = installedCode ?: 0L,
                targetPackage = packageName,
                requiredSigner = expectedSigner,
                displayName = manifestUrl?.let { fallbackLabel(it) },
                ignoreBlankManifestSigner = ignoreBlankManifestSigner,
                onStatus = onStatus,
                onInstallerLaunch = onInstallerLaunch,
                localPatchFile = localPatch,
                localFullApkFile = localFullApkFile,
                freshInstall = installedCode == null,
            )
        } catch (e: CancellationException) {
            throw e
        } catch (_: SignerMismatchException) {
            onSignerBlock(manifest.packageName)
            onStatus(TEXT_SIGNER)
        } catch (e: Exception) {
            onStatus(updateErrorStatus(e))
        }
    }

    /** Reads one SAF-selected JSON or single-file ZIP package, with no network download. */
    suspend fun inspectImportedPackage(uri: Uri): ImportedPackageSelection =
        withContext(Dispatchers.IO) { readImportedPackage(uri) }

    /** Copies a second-pick patch to a capped cache file; manifest verification happens later. */
    suspend fun copyImportedPatch(uri: Uri): File = withContext(Dispatchers.IO) {
        copyUriToCache(uri, Bspatch.MAX_PATCH_BYTES.toLong(), ".tmp")
    }

    /** Inspects a bare APK but never opens the installer. */
    suspend fun inspectApk(uri: Uri, manifest: UpdateManifest? = null): ApkImportInfo =
        withContext(Dispatchers.IO) {
            val file = copyUriToCache(uri, Bspatch.MAX_OUTPUT_BYTES, ".apk")
            try {
                val flags = if (Build.VERSION.SDK_INT >= 28) {
                    PackageManager.GET_SIGNING_CERTIFICATES
                } else {
                    0
                }
                val info = context.packageManager.getPackageArchiveInfo(file.absolutePath, flags)
                    ?: throw IOException("APK could not be read")
                val packageName = info.packageName ?: throw IOException("APK has no package")
                val archiveSigner = SignerCheck.archiveSignerSha256(context, file)
                val installedInfo = try {
                    context.packageManager.getPackageInfo(packageName, signingFlags())
                } catch (_: PackageManager.NameNotFoundException) {
                    null
                }
                val installedSigner = if (installedInfo != null) {
                    SignerCheck.installedSignerSha256(context, packageName)
                } else {
                    null
                }
                val manifestSigner = manifest
                    ?.takeIf { it.packageName == packageName }
                    ?.signerCertSha256
                    ?.takeIf { it.isNotBlank() }
                val expectedSigner = installedSigner ?: manifestSigner
                val signerMatches = if (archiveSigner == null) {
                    false
                } else if (expectedSigner != null) {
                    archiveSigner.equals(expectedSigner, ignoreCase = true)
                } else {
                    // A fresh install has no installed key to compare. A readable archive
                    // signer allows the explicit confirmation path; installImportedApk
                    // still re-reads and verifies the archive before opening the installer.
                    installedInfo == null
                }
                ApkImportInfo(
                    file = file,
                    packageName = packageName,
                    versionName = info.versionName ?: "?",
                    versionCode = versionCode(info),
                    signerSha256 = archiveSigner,
                    expectedSignerSha256 = expectedSigner,
                    installed = installedInfo != null,
                    hasSignerReference = expectedSigner != null,
                    signerMatches = signerMatches,
                )
            } catch (t: Throwable) {
                file.delete()
                throw t
            }
        }

    /** Confirm-and-install path for a previously inspected bare APK. */
    suspend fun installImportedApk(
        info: ApkImportInfo,
        manifest: UpdateManifest? = null,
        onStatus: (String) -> Unit,
        onInstallerLaunch: () -> Unit = {},
        onSignerBlock: (String) -> Unit = {},
    ) {
        try {
            if (!info.signerMatches) {
                onSignerBlock(info.packageName)
                onStatus(TEXT_SIGNER)
                return
            }
            if (manifest != null) {
                if (manifest.packageName != info.packageName) {
                    throw IOException("APK package does not match imported manifest")
                }
                if (manifest.versionCode == info.versionCode) {
                    val verified = withContext(Dispatchers.IO) {
                        info.file.length() == manifest.fullApk.size &&
                            Verifier.sha256Hex(info.file) == manifest.fullApk.sha256.lowercase()
                    }
                    if (!verified) throw IOException("APK hash does not match imported manifest")
                }
            }
            if (info.installed) {
                if (manifest != null) {
                    checkSigner(
                        file = info.file,
                        manifest = manifest,
                        targetPackage = info.packageName,
                        requiredSigner = info.expectedSignerSha256,
                        ignoreBlankManifestSigner = manifest.signerCertSha256.isNullOrBlank(),
                    )
                } else {
                    verifyInstalledArchive(info.file, info.packageName, info.expectedSignerSha256)
                }
            } else {
                verifyFreshArchive(info.file, manifest, info.expectedSignerSha256)
            }
            if (!canRequestInstalls()) {
                onStatus(TEXT_PERMISSION)
                return
            }
            onStatus(TEXT_READY)
            onInstallerLaunch()
            openInstaller(info.file)
        } catch (e: CancellationException) {
            throw e
        } catch (_: SignerMismatchException) {
            onSignerBlock(info.packageName)
            onStatus(TEXT_SIGNER)
        } catch (e: Exception) {
            onStatus(updateErrorStatus(e))
        }
    }

    /** Synchronous package metadata helper for the own-repo button guard. */
    fun installedVersionOrNull(packageName: String): Long? = try {
        versionCode(context.packageManager.getPackageInfo(packageName, 0))
    } catch (_: PackageManager.NameNotFoundException) {
        null
    }

    /** Updates one indexed target using the same patch/full/signer engine as self-update. */
    suspend fun updateApp(
        row: AppUpdateRow,
        onStatus: (String) -> Unit,
        onInstallerLaunch: () -> Unit = {},
        onSignerBlock: (String) -> Unit = {},
    ) {
        try {
            val entry = row.entry
            // The permission check is deliberately first: no manifest or APK request is made
            // when Android will not allow this app to install updates.
            if (!canRequestInstalls()) {
                onStatus(TEXT_PERMISSION)
                return
            }
            if (entry.packageName == context.packageName) {
                throw IllegalArgumentException("own package")
            }
            val installedSigner = withContext(Dispatchers.IO) {
                SignerCheck.installedSignerSha256(context, entry.packageName)
            }
            if (installedSigner == null ||
                !installedSigner.equals(entry.signerCertSha256, ignoreCase = true)
            ) {
                onSignerBlock(entry.packageName)
                onStatus(TEXT_SIGNER)
                return
            }
            val manifest = UpdateManifestParser.parse(
                withContext(Dispatchers.IO) { httpGetText(entry.updateJsonUrl) },
                entry.packageName,
            )
            if (manifest.versionCode != entry.latestVersionCode) {
                throw IOException("manifest version mismatch")
            }
            val installedInfo = withContext(Dispatchers.IO) {
                context.packageManager.getPackageInfo(entry.packageName, 0)
            }
            val installedCode = versionCode(installedInfo)
            if (installedCode >= manifest.versionCode) {
                onStatus(TEXT_ALL_APPS_UP_TO_DATE)
                return
            }

            updateFromManifest(
                manifest = manifest,
                installedCode = installedCode,
                targetPackage = entry.packageName,
                requiredSigner = entry.signerCertSha256,
                displayName = entry.displayName,
                ignoreBlankManifestSigner = true,
                onStatus = onStatus,
                onInstallerLaunch = onInstallerLaunch,
            )
        } catch (e: CancellationException) {
            throw e
        } catch (_: SignerMismatchException) {
            onSignerBlock(row.entry.packageName)
            onStatus(TEXT_SIGNER)
        } catch (_: Exception) {
            onStatus(TEXT_GENERIC_ERROR)
        }
    }

    /** The single patch/full orchestration used by self, indexed, link, and import flows. */
    private suspend fun updateFromManifest(
        manifest: UpdateManifest,
        installedCode: Long,
        targetPackage: String,
        requiredSigner: String?,
        displayName: String?,
        ignoreBlankManifestSigner: Boolean,
        onStatus: (String) -> Unit,
        onInstallerLaunch: () -> Unit,
        localPatchFile: File? = null,
        localFullApkFile: File? = null,
        freshInstall: Boolean = false,
    ) {
        val patch = manifest.patches.firstOrNull {
            it.format == "bsdiff" && it.fromVersionCode == installedCode
        }
        val file: File = when {
            freshInstall -> fullStage(
                manifest = manifest,
                onStatus = onStatus,
                targetPackage = targetPackage,
                requiredSigner = requiredSigner,
                ignoreBlankManifestSigner = ignoreBlankManifestSigner,
                localFile = localFullApkFile,
                freshInstall = true,
            )
            patch != null -> {
                try {
                    if (localPatchFile != null) {
                        rebuildImportedPatch(
                            manifest = manifest,
                            patch = patch,
                            patchFile = localPatchFile,
                            onStatus = onStatus,
                            targetPackage = targetPackage,
                            requiredSigner = requiredSigner,
                            ignoreBlankManifestSigner = ignoreBlankManifestSigner,
                        )
                    } else {
                        patchStage(
                            manifest = manifest,
                            patch = patch,
                            onStatus = onStatus,
                            targetPackage = targetPackage,
                            requiredSigner = requiredSigner,
                            displayName = displayName,
                            ignoreBlankManifestSigner = ignoreBlankManifestSigner,
                        )
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: SignerMismatchException) {
                    // A signer failure is a hard block, never a reason to try the full APK.
                    throw e
                } catch (_: PatchStageException) {
                    // Only a patch failure may fall back; signer failures were rethrown above.
                    onStatus(TEXT_PATCH_FAILED)
                    fullStage(
                        manifest = manifest,
                        onStatus = onStatus,
                        targetPackage = targetPackage,
                        requiredSigner = requiredSigner,
                        ignoreBlankManifestSigner = ignoreBlankManifestSigner,
                        localFile = localFullApkFile,
                    )
                }
            }
            localFullApkFile != null -> fullStage(
                manifest = manifest,
                onStatus = onStatus,
                targetPackage = targetPackage,
                requiredSigner = requiredSigner,
                ignoreBlankManifestSigner = ignoreBlankManifestSigner,
                localFile = localFullApkFile,
            )
            else -> fullStage(
                manifest = manifest,
                onStatus = onStatus,
                targetPackage = targetPackage,
                requiredSigner = requiredSigner,
                ignoreBlankManifestSigner = ignoreBlankManifestSigner,
            )
        }

        if (!canRequestInstalls()) {
            onStatus(TEXT_PERMISSION)
            return
        }
        onStatus(TEXT_READY)
        onInstallerLaunch()
        openInstaller(file)
    }

    private suspend fun patchStage(
        manifest: UpdateManifest,
        patch: PatchEntry,
        onStatus: (String) -> Unit,
        targetPackage: String = context.packageName,
        requiredSigner: String? = null,
        displayName: String? = null,
        ignoreBlankManifestSigner: Boolean = false,
    ): File {
        var rebuiltFile: File? = null
        var patchFile: File? = null
        var keepRebuilt = false
        try {
            val title = displayName?.let { "Update $it v${manifest.versionName}" }
                ?: "Update v${manifest.versionName}"
            onStatus(
                "$title available: patch ${formatSize(patch.size)} " +
                    "instead of full ${formatSize(manifest.fullApk.size)}. Downloading patch..."
            )
            val outputFile = updateFile()
            rebuiltFile = outputFile
            val directory = outputFile.parentFile ?: throw IOException("update directory missing")
            val patchDownload = File.createTempFile("patch-", ".tmp", directory)
            patchFile = patchDownload
            withContext(Dispatchers.IO) {
                httpDownloadToFile(patch.url, patchDownload, Bspatch.MAX_PATCH_BYTES.toLong())
            }
            val result = rebuildFromPatchFile(
                manifest = manifest,
                patch = patch,
                patchFile = patchDownload,
                outputFile = outputFile,
                onStatus = onStatus,
                targetPackage = targetPackage,
                requiredSigner = requiredSigner,
                ignoreBlankManifestSigner = ignoreBlankManifestSigner,
            )
            keepRebuilt = true
            return result
        } catch (e: CancellationException) {
            throw e
        } catch (e: SignerMismatchException) {
            throw e
        } catch (e: PatchStageException) {
            throw e
        } catch (e: OutOfMemoryError) {
            throw PatchStageException(e.message ?: "out of memory")
        } catch (e: Exception) {
            throw PatchStageException(e.message ?: e.javaClass.simpleName)
        } finally {
            patchFile?.delete()
            if (!keepRebuilt) rebuiltFile?.delete()
        }
    }

    /** Shared rebuild+verify path for a network patch or a SAF-selected patch. */
    private suspend fun rebuildImportedPatch(
        manifest: UpdateManifest,
        patch: PatchEntry,
        patchFile: File,
        onStatus: (String) -> Unit,
        targetPackage: String,
        requiredSigner: String?,
        ignoreBlankManifestSigner: Boolean,
    ): File {
        val outputFile = updateFile()
        var keep = false
        try {
            val result = rebuildFromPatchFile(
                manifest = manifest,
                patch = patch,
                patchFile = patchFile,
                outputFile = outputFile,
                onStatus = onStatus,
                targetPackage = targetPackage,
                requiredSigner = requiredSigner,
                ignoreBlankManifestSigner = ignoreBlankManifestSigner,
            )
            keep = true
            return result
        } finally {
            if (!keep) outputFile.delete()
        }
    }

    /** Verifies the patch, rebuilds, verifies the APK hash, then runs the unchanged triple lock. */
    private suspend fun rebuildFromPatchFile(
        manifest: UpdateManifest,
        patch: PatchEntry,
        patchFile: File,
        outputFile: File,
        onStatus: (String) -> Unit,
        targetPackage: String,
        requiredSigner: String?,
        ignoreBlankManifestSigner: Boolean,
    ): File {
        try {
            val patchVerified = try {
                withContext(Dispatchers.IO) {
                    patchFile.length() <= Bspatch.MAX_PATCH_BYTES.toLong() &&
                        patchFile.length() == patch.size &&
                        Verifier.sha256Hex(patchFile) == patch.sha256.lowercase()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                false
            }
            if (!patchVerified) throw PatchStageException("patch verification failed")

            val oldFile = withContext(Dispatchers.IO) {
                File(installedSourceDir(targetPackage))
            }
            onStatus(TEXT_REBUILDING)
            withContext(Dispatchers.IO) {
                Bspatch.apply(oldFile, patchFile, outputFile)
            }
            val rebuiltVerified = try {
                withContext(Dispatchers.IO) {
                    outputFile.length() <= Bspatch.MAX_OUTPUT_BYTES &&
                        Verifier.sha256Hex(outputFile) == manifest.fullApk.sha256.lowercase()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                false
            }
            if (!rebuiltVerified) throw PatchStageException("rebuilt hash mismatch")
            checkSigner(
                file = outputFile,
                manifest = manifest,
                targetPackage = targetPackage,
                requiredSigner = requiredSigner,
                ignoreBlankManifestSigner = ignoreBlankManifestSigner,
            )
            return outputFile
        } catch (e: CancellationException) {
            throw e
        } catch (e: SignerMismatchException) {
            throw e
        } catch (e: PatchStageException) {
            throw e
        } catch (e: OutOfMemoryError) {
            throw PatchStageException(e.message ?: "out of memory")
        } catch (e: Exception) {
            throw PatchStageException(e.message ?: e.javaClass.simpleName)
        }
    }

    private suspend fun fullStage(
        manifest: UpdateManifest,
        onStatus: (String) -> Unit,
        targetPackage: String = context.packageName,
        requiredSigner: String? = null,
        ignoreBlankManifestSigner: Boolean = false,
        localFile: File? = null,
        freshInstall: Boolean = false,
    ): File {
        onStatus(TEXT_DOWNLOADING_FULL)
        val outFile = localFile ?: updateFile()
        val ownsOutput = localFile == null
        var keepFile = false
        try {
            if (localFile == null) {
                withContext(Dispatchers.IO) {
                    httpDownloadToFile(manifest.fullApk.url, outFile, Bspatch.MAX_OUTPUT_BYTES)
                }
            }
            val verified = withContext(Dispatchers.IO) {
                outFile.length() <= Bspatch.MAX_OUTPUT_BYTES &&
                    outFile.length() == manifest.fullApk.size &&
                    Verifier.sha256Hex(outFile) == manifest.fullApk.sha256.lowercase()
            }
            if (!verified) throw IOException("full download verification failed")
            if (freshInstall) {
                verifyFreshArchive(outFile, manifest, requiredSigner)
            } else {
                checkSigner(
                    file = outFile,
                    manifest = manifest,
                    targetPackage = targetPackage,
                    requiredSigner = requiredSigner,
                    ignoreBlankManifestSigner = ignoreBlankManifestSigner,
                )
            }
            keepFile = true
            return outFile
        } finally {
            if (!keepFile && ownsOutput) outFile.delete()
        }
    }

    /** Bare APKs without a manifest still recheck the current installed signer at confirmation. */
    private suspend fun verifyInstalledArchive(
        file: File,
        targetPackage: String,
        requiredSigner: String?,
    ) {
        try {
            val installed = withContext(Dispatchers.IO) {
                SignerCheck.installedSignerSha256(context, targetPackage)
            } ?: throw SignerMismatchException()
            val archive = withContext(Dispatchers.IO) {
                SignerCheck.archiveSignerSha256(context, file)
            } ?: throw SignerMismatchException()
            if (!archive.equals(installed, ignoreCase = true)) throw SignerMismatchException()
            if (requiredSigner != null && !archive.equals(requiredSigner, ignoreCase = true)) {
                throw SignerMismatchException()
            }
        } catch (e: SignerMismatchException) {
            throw e
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            throw SignerMismatchException()
        }
    }

    /** Fresh installs have no installed signer to compare; verify the declared/required key if present. */
    private suspend fun verifyFreshArchive(
        file: File,
        manifest: UpdateManifest?,
        requiredSigner: String?,
    ) {
        val archive = withContext(Dispatchers.IO) {
            SignerCheck.archiveSignerSha256(context, file)
        } ?: throw SignerMismatchException()
        val manifestSigner = manifest?.signerCertSha256?.takeIf { it.isNotBlank() }
        val expected = requiredSigner ?: manifestSigner
        if (expected != null && !archive.equals(expected, ignoreCase = true)) {
            throw SignerMismatchException()
        }
        if (manifestSigner != null && !archive.equals(manifestSigner, ignoreCase = true)) {
            throw SignerMismatchException()
        }
    }

    /** Any inability to establish either signer is a hard block; never install unverified bytes. */
    private suspend fun checkSigner(
        file: File,
        manifest: UpdateManifest,
        targetPackage: String = context.packageName,
        requiredSigner: String? = null,
        ignoreBlankManifestSigner: Boolean = false,
    ) {
        try {
            val installed = withContext(Dispatchers.IO) {
                SignerCheck.installedSignerSha256(context, targetPackage)
            } ?: throw SignerMismatchException()
            val archive = withContext(Dispatchers.IO) {
                SignerCheck.archiveSignerSha256(context, file)
            } ?: throw SignerMismatchException()
            if (!archive.equals(installed, ignoreCase = true)) throw SignerMismatchException()
            val manifestSigner = manifest.signerCertSha256
            if (manifestSigner != null &&
                (!ignoreBlankManifestSigner || manifestSigner.isNotBlank()) &&
                !archive.equals(manifestSigner, ignoreCase = true)
            ) {
                throw SignerMismatchException()
            }
            if (requiredSigner != null && !archive.equals(requiredSigner, ignoreCase = true)) {
                throw SignerMismatchException()
            }
        } catch (e: SignerMismatchException) {
            throw e
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            throw SignerMismatchException()
        }
    }

    private fun signingFlags(): Int =
        if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES else 0

    private fun parseManifestJson(json: String): UpdateManifest {
        val root = JSONObject(json)
        val packageName = root.getString("packageName")
        if (packageName.isBlank()) throw IOException("manifest package is missing")
        return UpdateManifestParser.parse(json, packageName)
    }

    /** New link/import sources must never turn an HTTPS manifest into an HTTP download. */
    private fun validateManifest(manifest: UpdateManifest) {
        if (manifest.packageName.isBlank() || manifest.versionCode <= 0L) {
            throw IOException("invalid update manifest")
        }
        requireHttps(manifest.fullApk.url)
        if (manifest.fullApk.size <= 0L || manifest.fullApk.size > Bspatch.MAX_OUTPUT_BYTES ||
            manifest.fullApk.sha256.isBlank()
        ) {
            throw IOException("invalid full APK metadata")
        }
        manifest.patches.forEach { patch ->
            requireHttps(patch.url)
            if (patch.size <= 0L || patch.size > Bspatch.MAX_PATCH_BYTES.toLong() ||
                patch.sha256.isBlank()
            ) {
                throw IOException("invalid patch metadata")
            }
        }
    }

    private fun requireHttps(url: String) {
        val uri = try {
            URI(url)
        } catch (_: Exception) {
            throw IOException("URL must be HTTPS")
        }
        if (uri.scheme?.equals("https", ignoreCase = true) != true || uri.host.isNullOrBlank()) {
            throw IOException("URL must be HTTPS")
        }
    }

    private fun readImportedPackage(uri: Uri): ImportedPackageSelection {
        val header = context.contentResolver.openInputStream(uri)?.use { input ->
            readCappedBytes(input, 512)
        } ?: throw IOException("Could not open selected package")
        val isZip = header.size >= 2 && header[0] == 'P'.code.toByte() &&
            header[1] == 'K'.code.toByte()
        val first = header.firstOrNull { !it.toInt().toChar().isWhitespace() }
        val isJson = first != null && first.toInt().toChar() == '{'
        if (!isZip && !isJson) throw IOException("update package needs update.json")
        return if (isZip) readZipPackage(uri) else readJsonPackage(uri)
    }

    private fun readJsonPackage(uri: Uri): ImportedPackageSelection {
        val manifest = parseManifestJson(readUriText(uri, MAX_MANIFEST_BYTES))
        validateManifest(manifest)
        return importedSelection(manifest, emptyList(), null, singleFilePackage = false)
    }

    /** Unzips to generic temp names; entry names are never used as output paths. */
    private fun readZipPackage(uri: Uri): ImportedPackageSelection {
        val directory = updateDirectory()
        val temporary = mutableListOf<File>()
        try {
            val input = context.contentResolver.openInputStream(uri)
                ?: throw IOException("Could not open selected package")
            var manifestJson: String? = null
            var fullApk: File? = null
            val patches = mutableListOf<File>()
            var entryCount = 0
            ZipInputStream(input).use { zip ->
                while (true) {
                    val entry = zip.nextEntry ?: break
                    entryCount += 1
                    if (entryCount > 8) throw IOException("update package has too many entries")
                    validateZipEntry(entry.name)
                    if (entry.isDirectory) {
                        zip.closeEntry()
                        continue
                    }
                    when {
                        entry.name == "update.json" -> {
                            if (manifestJson != null) throw IOException("duplicate update.json")
                            val bytes = readCappedBytes(zip, MAX_MANIFEST_BYTES)
                            if (zip.read() >= 0) throw IOException("manifest is too large")
                            manifestJson = bytes.toString(Charsets.UTF_8)
                        }
                        entry.name.lowercase().endsWith(".apk") -> {
                            if (fullApk != null) throw IOException("duplicate full APK")
                            val file = File.createTempFile("import-apk-", ".apk", directory)
                            temporary.add(file)
                            copyCapped(zip, file, Bspatch.MAX_OUTPUT_BYTES)
                            fullApk = file
                        }
                        else -> {
                            val file = File.createTempFile("import-patch-", ".tmp", directory)
                            temporary.add(file)
                            copyCapped(zip, file, Bspatch.MAX_PATCH_BYTES.toLong())
                            patches.add(file)
                        }
                    }
                    zip.closeEntry()
                }
            }
            val json = manifestJson ?: throw IOException("update package needs update.json")
            val manifest = parseManifestJson(json)
            validateManifest(manifest)
            return importedSelection(manifest, patches, fullApk, singleFilePackage = true)
        } catch (t: Throwable) {
            temporary.forEach { it.delete() }
            throw t
        }
    }

    private fun importedSelection(
        manifest: UpdateManifest,
        patches: List<File>,
        fullApk: File?,
        singleFilePackage: Boolean,
    ): ImportedPackageSelection {
        val info = try {
            context.packageManager.getPackageInfo(manifest.packageName, 0)
        } catch (_: PackageManager.NameNotFoundException) {
            null
        }
        return ImportedPackageSelection(
            manifest = manifest,
            patchFiles = patches,
            fullApkFile = fullApk,
            singleFilePackage = singleFilePackage,
            currentVersionName = info?.versionName,
            currentVersionCode = info?.let { versionCode(it) },
        )
    }

    private fun validateZipEntry(name: String) {
        val normalized = name.replace('\\', '/')
        val windowsAbsolute = Regex("^[A-Za-z]:/.*").matches(normalized)
        if (name.contains('\u0000') || normalized.startsWith("/") || windowsAbsolute ||
            normalized.split('/').any { it == ".." }
        ) {
            throw IOException("unsafe update package entry")
        }
    }

    private fun copyUriToCache(uri: Uri, maxBytes: Long, suffix: String): File {
        val output = File.createTempFile("import-", suffix, updateDirectory())
        try {
            val input = context.contentResolver.openInputStream(uri)
                ?: throw IOException("Could not open selected file")
            input.use { copyCapped(it, output, maxBytes) }
            return output
        } catch (t: Throwable) {
            output.delete()
            throw t
        }
    }

    private fun copyCapped(input: InputStream, destination: File, maxBytes: Long): Long {
        var total = 0L
        BufferedOutputStream(FileOutputStream(destination)).use { output ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                if (count == 0) continue
                if (count.toLong() > maxBytes - total) {
                    throw IOException("download exceeds size cap")
                }
                total += count.toLong()
                output.write(buffer, 0, count)
            }
        }
        if (total == 0L) throw IOException("empty response")
        return total
    }

    private fun readUriText(uri: Uri, maxBytes: Int): String {
        val input = context.contentResolver.openInputStream(uri)
            ?: throw IOException("Could not open selected file")
        return input.use {
            val bytes = readCappedBytes(it, maxBytes)
            if (it.read() >= 0) throw IOException("manifest is too large")
            if (bytes.isEmpty()) throw IOException("empty response")
            bytes.toString(Charsets.UTF_8)
        }
    }

    private fun readCappedBytes(input: InputStream, maxBytes: Int): ByteArray {
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (output.size() < maxBytes) {
            val count = input.read(buffer, 0, minOf(buffer.size, maxBytes - output.size()))
            if (count < 0) break
            if (count == 0) continue
            output.write(buffer, 0, count)
        }
        return output.toByteArray()
    }

    private fun canRequestInstalls(): Boolean {
        return if (Build.VERSION.SDK_INT >= 26) {
            context.packageManager.canRequestPackageInstalls()
        } else {
            true
        }
    }

    private suspend fun openInstaller(file: File) {
        val uri = withContext(Dispatchers.IO) {
            FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        }
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
    }

    private fun updateDirectory(): File {
        val dir = File(context.cacheDir, "updates")
        if (!dir.exists() && !dir.mkdirs() && !dir.isDirectory) {
            throw IOException("could not create update directory")
        }
        return dir
    }

    private fun updateFile(): File = File(updateDirectory(), "update.apk")

    private fun installedVersionName(): String {
        val info = context.packageManager.getPackageInfo(context.packageName, 0)
        return info.versionName ?: "?"
    }

    private fun installedVersionCode(): Long {
        val info = context.packageManager.getPackageInfo(context.packageName, 0)
        return versionCode(info)
    }

    private fun versionCode(info: PackageInfo): Long {
        return if (Build.VERSION.SDK_INT >= 28) {
            info.longVersionCode
        } else {
            @Suppress("DEPRECATION")
            info.versionCode.toLong()
        }
    }

    private fun installedSourceDir(packageName: String = context.packageName): String {
        val info = context.packageManager.getApplicationInfo(packageName, 0)
        return info.sourceDir ?: throw IOException("installed source missing")
    }

    private fun httpGetText(url: String): String {
        return httpGetBytes(url).toString(Charsets.UTF_8)
    }

    private fun httpGetBytes(
        url: String,
        maxBytes: Long? = null,
        allowDriveRetry: Boolean = true,
    ): ByteArray {
        requireHttps(url)
        // No Authorization header: this updater never uses the stored GitHub token.
        val request = Request.Builder().url(url).get().build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw IOException("HTTP ${response.code}")
            val body = response.body ?: throw IOException("empty response")
            val retryUrl = driveConfirmRetryUrl(url, response, body, allowDriveRetry)
            if (retryUrl != null) {
                return httpGetBytes(retryUrl, maxBytes, allowDriveRetry = false)
            }
            val cap = maxBytes ?: Long.MAX_VALUE
            if (body.contentLength() > cap) {
                throw IOException("download exceeds size cap")
            }
            val output = ByteArrayOutputStream()
            body.byteStream().use { input ->
                val buffer = ByteArray(8192)
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    if (count == 0) continue
                    if (output.size().toLong() + count > cap) {
                        throw IOException("download exceeds size cap")
                    }
                    output.write(buffer, 0, count)
                }
            }
            return output.toByteArray()
        }
    }

    /** Streams an unauthenticated APK/patch download to [dest] with a hard byte cap. */
    private fun httpDownloadToFile(url: String, dest: File, maxBytes: Long): Long {
        requireHttps(url)
        try {
            return downloadToFile(url, dest, maxBytes, allowDriveRetry = true)
        } catch (e: Throwable) {
            dest.delete()
            throw e
        }
    }

    private fun downloadToFile(
        url: String,
        dest: File,
        maxBytes: Long,
        allowDriveRetry: Boolean,
    ): Long {
        // No Authorization header: this updater never uses the stored GitHub token.
        val request = Request.Builder().url(url).get().build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw IOException("HTTP ${response.code}")
            val body = response.body ?: throw IOException("empty response")
            val retryUrl = driveConfirmRetryUrl(url, response, body, allowDriveRetry)
            if (retryUrl != null) {
                return downloadToFile(retryUrl, dest, maxBytes, allowDriveRetry = false)
            }
            if (body.contentLength() == 0L) throw IOException("empty response")
            if (body.contentLength() > maxBytes) {
                throw IOException("download exceeds size cap")
            }
            var total = 0L
            body.byteStream().use { input ->
                BufferedOutputStream(FileOutputStream(dest)).use { output ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        if (count == 0) continue
                        if (count.toLong() > maxBytes - total) {
                            throw IOException("download exceeds size cap")
                        }
                        total += count.toLong()
                        output.write(buffer, 0, count)
                    }
                }
            }
            if (total == 0L) throw IOException("empty response")
            return total
        }
    }

    /** Handles a Drive interstitial once for both byte-array and streaming downloads. */
    private fun driveConfirmRetryUrl(
        url: String,
        response: Response,
        body: ResponseBody,
        allowDriveRetry: Boolean,
    ): String? {
        val host = try {
            URI(url).host.orEmpty()
        } catch (_: Exception) {
            ""
        }
        val isDrive = host == "drive.google.com" || host.endsWith(".drive.google.com")
        val isHtml = response.header("Content-Type")?.contains("text/html", ignoreCase = true) == true
        if (!isDrive || !isHtml) return null

        // The interstitial is small; never read an unbounded HTML response.
        val html = body.byteStream().use { input ->
            readCappedBytes(input, 256 * 1024).toString(Charsets.UTF_8)
        }
        val token = driveConfirmToken(html, response.headers.values("Set-Cookie"))
        if (!allowDriveRetry || token == null) {
            throw IOException("Google Drive refused direct download — import the file instead")
        }
        val separator = if (URI(url).rawQuery == null) "?" else "&"
        return url + separator + "confirm=" + URLEncoder.encode(token, "UTF-8")
    }

    private fun driveConfirmToken(html: String, cookies: List<String>): String? {
        val fromHtml = Regex("confirm=([0-9A-Za-z_-]+)").find(html)?.groupValues?.get(1)
        val fromCookie = cookies.firstOrNull { it.contains("download_warning", ignoreCase = true) }
            ?.let { header -> Regex("download_warning=([^;]+)").find(header)?.groupValues?.get(1) }
        val raw = fromHtml ?: fromCookie ?: return null
        return try {
            URLDecoder.decode(raw, "UTF-8").takeIf { it.isNotBlank() }
        } catch (_: Exception) {
            null
        }
    }

    private fun formatSize(size: Long): String {
        return when {
            size < 1024L -> "$size B"
            size < 1024L * 1024L -> "${size / 1024L} KB"
            else -> "${size / (1024L * 1024L)} MB"
        }
    }

    companion object {
        const val EXPECTED_SELF_SIGNER_SHA256 =
            "9932932c29e37d5658b1caa9868ed4b4f4a52f99532e07b2c109bf090ea1bf15"
        const val MANIFEST_URL =
            "https://github.com/Almuarif17/DeltaDeck/releases/latest/download/update.json"
        const val APP_INDEX_URL =
            "https://raw.githubusercontent.com/Almuarif17/udu-Patches/main/index.json"
        const val TEXT_CHECKING = "Checking for updates..."
        const val TEXT_CHECKING_APPS = "Checking app updates..."
        const val TEXT_ALL_APPS_UP_TO_DATE = "All apps are up to date."
        const val TEXT_REBUILDING = "Rebuilding update on this phone..."
        const val TEXT_PATCH_FAILED =
            "Patch failed (patch verification failed). Downloading full update instead..."
        const val TEXT_DOWNLOADING_FULL = "Downloading full update..."
        const val TEXT_READY = "Ready — opening Android installer..."
        const val TEXT_SIGNER = "Update blocked: signer mismatch. Nothing installed."
        const val TEXT_PERMISSION =
            "Allow installs for this app in Android settings, then tap Check for updates again."
        const val TEXT_GENERIC_ERROR = "Could not check for updates. Try again later."

        private const val MAX_MANIFEST_BYTES = 1024 * 1024
        private val DRIVE_ID = Regex("^[A-Za-z0-9_-]+$")

        /** Custom indexes are URLs, not repository shorthand: preserve them as entered. */
        fun normalizeIndexUrl(input: String): String? {
            val value = input.trim()
            if (value.isEmpty()) return null
            val uri = try {
                URI(value)
            } catch (_: Exception) {
                return null
            }
            if (uri.scheme?.equals("https", ignoreCase = true) != true || uri.host.isNullOrBlank()) {
                return null
            }
            val host = uri.host.lowercase()
            // Drive share links are convenient for an index too; GitHub repo shorthand is not.
            return if (host == "drive.google.com" || host == "www.drive.google.com") {
                normalizeManifestUrl(value)
            } else {
                value
            }
        }

        /** Normalizes only HTTPS sources; unsupported or malformed input returns null. */
        fun normalizeManifestUrl(input: String): String? {
            val value = input.trim()
            if (value.isEmpty()) return null
            val uri = try {
                URI(value)
            } catch (_: Exception) {
                return null
            }
            if (uri.scheme?.equals("https", ignoreCase = true) != true || uri.host.isNullOrBlank()) {
                return null
            }
            val path = uri.rawPath.orEmpty()
            // An explicit manifest URL is already in the form the pipeline needs.
            if (path.endsWith("/update.json")) return value

            val host = uri.host.lowercase()
            if (host == "drive.google.com" || host == "www.drive.google.com") {
                val fileMatch = Regex("^/file/d/([^/]+)(?:/.*)?$").find(path)
                val isFilePath = path.startsWith("/file/d/")
                val isOpenPath = path == "/open" || path == "/open/"
                val rawId = fileMatch?.groupValues?.get(1)
                    ?: if (isOpenPath) queryParameter(uri, "id") else null
                val id = rawId?.let(::decodeDriveId)
                if (id != null && DRIVE_ID.matches(id)) {
                    return "https://drive.google.com/uc?export=download&id=$id"
                }
                if (isFilePath || isOpenPath) return null
            }
            if (host == "github.com" || host == "www.github.com") {
                val tagMatch = Regex("^/([^/]+)/([^/]+)/releases/tag/([^/]+)/?$").find(path)
                if (tagMatch != null) {
                    val owner = tagMatch.groupValues[1]
                    val repo = tagMatch.groupValues[2]
                    val tag = tagMatch.groupValues[3]
                    return "https://github.com/$owner/$repo/releases/download/$tag/update.json"
                }
                val rootMatch = Regex("^/([^/]+)/([^/]+)(?:/releases(?:/latest)?)?/?$").find(path)
                if (rootMatch != null) {
                    val owner = rootMatch.groupValues[1]
                    val repo = rootMatch.groupValues[2]
                    return "https://github.com/$owner/$repo/releases/latest/download/update.json"
                }
            }
            // Other HTTPS links are manifests as-is, including signed/query URLs.
            return value
        }

        private fun queryParameter(uri: URI, name: String): String? {
            uri.rawQuery?.split('&')?.forEach { part ->
                val pieces = part.split('=', limit = 2)
                if (pieces.size == 2 && pieces[0] == name) {
                    return try {
                        URLDecoder.decode(pieces[1], "UTF-8")
                    } catch (_: Exception) {
                        null
                    }
                }
            }
            return null
        }

        private fun decodeDriveId(value: String): String? = try {
            URLDecoder.decode(value, "UTF-8")
        } catch (_: Exception) {
            null
        }

        /** Visible version label used by the main screen; name and code are both required. */
        fun currentVersionLabel(context: Context): String {
            val info = context.packageManager.getPackageInfo(context.packageName, 0)
            val name = info.versionName ?: "?"
            val code = if (Build.VERSION.SDK_INT >= 28) {
                info.longVersionCode
            } else {
                @Suppress("DEPRECATION")
                info.versionCode.toLong()
            }
            return "Current version: $name ($code)"
        }
    }
}
