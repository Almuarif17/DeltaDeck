package com.deltadeck.manager

import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.FileProvider
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request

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
    suspend fun loadAppUpdates(): List<AppUpdateRow> = withContext(Dispatchers.IO) {
        val entries = CrossAppIndexParser.parse(httpGetText(APP_INDEX_URL), context.packageName)
        entries.mapNotNull { entry ->
            if (entry.packageName == context.packageName) return@mapNotNull null
            val info = try {
                context.packageManager.getPackageInfo(entry.packageName, 0)
            } catch (_: PackageManager.NameNotFoundException) {
                return@mapNotNull null
            }
            val installedCode = versionCode(info)
            if (installedCode >= entry.latestVersionCode) return@mapNotNull null
            AppUpdateRow(
                entry = entry,
                installedVersionName = info.versionName ?: "?",
                installedVersionCode = installedCode,
            )
        }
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

    /** The single patch/full orchestration used by both self-update and indexed targets. */
    private suspend fun updateFromManifest(
        manifest: UpdateManifest,
        installedCode: Long,
        targetPackage: String,
        requiredSigner: String?,
        displayName: String?,
        ignoreBlankManifestSigner: Boolean,
        onStatus: (String) -> Unit,
        onInstallerLaunch: () -> Unit,
    ) {
        val patch = manifest.patches.firstOrNull {
            it.format == "bsdiff" && it.fromVersionCode == installedCode
        }
        val file: File = if (patch != null) {
            try {
                patchStage(
                    manifest = manifest,
                    patch = patch,
                    onStatus = onStatus,
                    targetPackage = targetPackage,
                    requiredSigner = requiredSigner,
                    displayName = displayName,
                    ignoreBlankManifestSigner = ignoreBlankManifestSigner,
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: SignerMismatchException) {
                // A signer failure is a hard block, never a reason to try the full APK.
                throw e
            } catch (_: PatchStageException) {
                // SignerMismatchException is rethrown above and never reaches fullStage;
                // this fallback is only for patch failures after the precheck passed.
                onStatus(TEXT_PATCH_FAILED)
                fullStage(
                    manifest = manifest,
                    onStatus = onStatus,
                    targetPackage = targetPackage,
                    requiredSigner = requiredSigner,
                    ignoreBlankManifestSigner = ignoreBlankManifestSigner,
                )
            }
        } else {
            fullStage(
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
            val patchVerified = try {
                withContext(Dispatchers.IO) {
                    patchDownload.length() <= Bspatch.MAX_PATCH_BYTES.toLong() &&
                        patchDownload.length() == patch.size &&
                        Verifier.sha256Hex(patchDownload) == patch.sha256.lowercase()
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
                Bspatch.apply(oldFile, patchDownload, outputFile)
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
            keepRebuilt = true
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
        } finally {
            patchFile?.delete()
            if (!keepRebuilt) rebuiltFile?.delete()
        }
    }

    private suspend fun fullStage(
        manifest: UpdateManifest,
        onStatus: (String) -> Unit,
        targetPackage: String = context.packageName,
        requiredSigner: String? = null,
        ignoreBlankManifestSigner: Boolean = false,
    ): File {
        onStatus(TEXT_DOWNLOADING_FULL)
        val outFile = updateFile()
        var keepFile = false
        try {
            withContext(Dispatchers.IO) {
                httpDownloadToFile(manifest.fullApk.url, outFile, Bspatch.MAX_OUTPUT_BYTES)
            }
            val verified = withContext(Dispatchers.IO) {
                outFile.length() <= Bspatch.MAX_OUTPUT_BYTES &&
                    outFile.length() == manifest.fullApk.size &&
                    Verifier.sha256Hex(outFile) == manifest.fullApk.sha256.lowercase()
            }
            if (!verified) throw IOException("full download verification failed")
            checkSigner(
                file = outFile,
                manifest = manifest,
                targetPackage = targetPackage,
                requiredSigner = requiredSigner,
                ignoreBlankManifestSigner = ignoreBlankManifestSigner,
            )
            keepFile = true
            return outFile
        } finally {
            if (!keepFile) outFile.delete()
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

    private fun httpGetBytes(url: String, maxBytes: Long? = null): ByteArray {
        // No Authorization header: this updater never uses the stored GitHub token.
        val request = Request.Builder().url(url).get().build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw IOException("HTTP ${response.code}")
            val body = response.body ?: throw IOException("empty response")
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
        // No Authorization header: this updater never uses the stored GitHub token.
        val request = Request.Builder().url(url).get().build()
        try {
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) throw IOException("HTTP ${response.code}")
                val body = response.body ?: throw IOException("empty response")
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
        } catch (e: Throwable) {
            dest.delete()
            throw e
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
