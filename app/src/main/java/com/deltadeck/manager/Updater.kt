package com.deltadeck.manager

import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.content.FileProvider
import java.io.File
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
 * On-device updater for DeltaDeck releases. The manifest request is deliberately unauthenticated:
 * it must not reuse the stored GitHub token. All blocking network and disk work is dispatched to IO;
 * status callbacks run on the caller's dispatcher (MainViewModel uses the main dispatcher).
 */
class Updater(
    private val context: Context,
    private val client: OkHttpClient = OkHttpClient(),
) {
    suspend fun checkAndUpdate(onStatus: (String) -> Unit) {
        try {
            run(onStatus)
        } catch (e: CancellationException) {
            throw e
        } catch (_: SignerMismatchException) {
            onStatus(TEXT_SIGNER)
        } catch (_: Exception) {
            onStatus(TEXT_GENERIC_ERROR)
        }
    }

    private suspend fun run(onStatus: (String) -> Unit) {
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

        val patch = manifest.patches.firstOrNull {
            it.format == "bsdiff" && it.fromVersionCode == installedCode
        }
        val file: File = if (patch != null) {
            try {
                patchStage(manifest, patch, onStatus)
            } catch (e: CancellationException) {
                throw e
            } catch (e: SignerMismatchException) {
                // A signer failure is a hard block, never a reason to try the full APK.
                throw e
            } catch (_: Exception) {
                onStatus(TEXT_PATCH_FAILED)
                fullStage(manifest, onStatus)
            }
        } else {
            fullStage(manifest, onStatus)
        }

        if (!canRequestInstalls()) {
            onStatus(TEXT_PERMISSION)
            return
        }
        onStatus(TEXT_READY)
        openInstaller(file)
    }

    private suspend fun patchStage(
        manifest: UpdateManifest,
        patch: PatchEntry,
        onStatus: (String) -> Unit,
    ): File {
        onStatus(
            "Update v${manifest.versionName} available: patch ${formatSize(patch.size)} " +
                "instead of full ${formatSize(manifest.fullApk.size)}. Downloading patch..."
        )
        val patchBytes = withContext(Dispatchers.IO) { httpGetBytes(patch.url) }
        if (patchBytes.size > Bspatch.MAX_PATCH_BYTES ||
            patchBytes.size.toLong() != patch.size ||
            Verifier.sha256Hex(patchBytes) != patch.sha256.lowercase()
        ) {
            throw PatchStageException("patch verification failed")
        }

        val oldBytes = withContext(Dispatchers.IO) {
            File(installedSourceDir()).readBytes()
        }
        onStatus(TEXT_REBUILDING)
        val rebuilt: ByteArray = try {
            withContext(Dispatchers.IO) { Bspatch.apply(oldBytes, patchBytes) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw PatchStageException(e.message ?: e.javaClass.simpleName)
        }

        if (rebuilt.size.toLong() > Bspatch.MAX_OUTPUT_BYTES ||
            Verifier.sha256Hex(rebuilt) != manifest.fullApk.sha256.lowercase()
        ) {
            throw PatchStageException("rebuilt hash mismatch")
        }
        val outFile = withContext(Dispatchers.IO) {
            updateFile().also { it.writeBytes(rebuilt) }
        }
        checkSigner(outFile, manifest)
        return outFile
    }

    private suspend fun fullStage(manifest: UpdateManifest, onStatus: (String) -> Unit): File {
        onStatus(TEXT_DOWNLOADING_FULL)
        val bytes = withContext(Dispatchers.IO) { httpGetBytes(manifest.fullApk.url) }
        if (bytes.size.toLong() > Bspatch.MAX_OUTPUT_BYTES ||
            bytes.size.toLong() != manifest.fullApk.size ||
            Verifier.sha256Hex(bytes) != manifest.fullApk.sha256.lowercase()
        ) {
            throw IOException("full download verification failed")
        }
        val outFile = withContext(Dispatchers.IO) {
            updateFile().also { it.writeBytes(bytes) }
        }
        checkSigner(outFile, manifest)
        return outFile
    }

    /** Any inability to establish the signer is also a hard block; never install unverified bytes. */
    private suspend fun checkSigner(file: File, manifest: UpdateManifest) {
        try {
            val installed = withContext(Dispatchers.IO) {
                SignerCheck.installedSignerSha256(context)
            } ?: throw SignerMismatchException()
            val archive = withContext(Dispatchers.IO) {
                SignerCheck.archiveSignerSha256(context, file)
            } ?: throw SignerMismatchException()
            if (!archive.equals(installed, ignoreCase = true)) throw SignerMismatchException()
            val expected = manifest.signerCertSha256
            if (expected != null && !archive.equals(expected, ignoreCase = true)) {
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

    private fun updateFile(): File {
        val dir = File(context.cacheDir, "updates")
        if (!dir.exists() && !dir.mkdirs() && !dir.isDirectory) {
            throw IOException("could not create update directory")
        }
        return File(dir, "update.apk")
    }

    private fun installedVersionName(): String {
        val info = context.packageManager.getPackageInfo(context.packageName, 0)
        return info.versionName ?: "?"
    }

    private fun installedVersionCode(): Long {
        val info = context.packageManager.getPackageInfo(context.packageName, 0)
        return if (Build.VERSION.SDK_INT >= 28) {
            info.longVersionCode
        } else {
            @Suppress("DEPRECATION")
            info.versionCode.toLong()
        }
    }

    private fun installedSourceDir(): String {
        val info = context.packageManager.getPackageInfo(context.packageName, 0)
        return info.applicationInfo?.sourceDir ?: throw IOException("installed source missing")
    }

    private fun httpGetText(url: String): String {
        return httpGetBytes(url).toString(Charsets.UTF_8)
    }

    private fun httpGetBytes(url: String): ByteArray {
        // No Authorization header: this updater never uses the stored GitHub token.
        val request = Request.Builder().url(url).get().build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw IOException("HTTP ${response.code}")
            val body = response.body ?: throw IOException("empty response")
            return body.bytes()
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
        const val MANIFEST_URL =
            "https://github.com/Almuarif17/DeltaDeck/releases/latest/download/update.json"
        const val TEXT_CHECKING = "Checking for updates..."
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
