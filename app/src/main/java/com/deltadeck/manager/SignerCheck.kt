package com.deltadeck.manager

import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.Signature
import android.os.Build
import java.io.File

/** SHA-256 of the signing certificate DER for an installed package or APK archive. */
object SignerCheck {
    fun installedSignerSha256(context: Context): String? =
        installedSignerSha256(context, context.packageName)

    fun installedSignerSha256(context: Context, packageName: String): String? {
        val info = context.packageManager.getPackageInfo(packageName, signingFlags())
        return signerSha256(info)
    }

    fun archiveSignerSha256(context: Context, apk: File): String? {
        val info = context.packageManager.getPackageArchiveInfo(apk.absolutePath, signingFlags())
            ?: return null
        return signerSha256(info)
    }

    private fun signingFlags(): Int {
        return if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES else 0
    }

    private fun signerSha256(info: PackageInfo): String? {
        val sigs: Array<Signature>? = if (Build.VERSION.SDK_INT >= 28) {
            info.signingInfo?.apkContentsSigners
        } else {
            @Suppress("DEPRECATION")
            info.signatures
        }
        val first = sigs?.firstOrNull() ?: return null
        return Verifier.sha256Hex(first.toByteArray())
    }
}
