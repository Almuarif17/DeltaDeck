package com.deltadeck.manager

import java.io.File
import java.security.MessageDigest

/** SHA-256 helpers (pure JVM, no Android dependencies). */
object Verifier {
    fun sha256Hex(data: ByteArray): String {
        return toHex(MessageDigest.getInstance("SHA-256").digest(data))
    }

    fun sha256Hex(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(8192)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                if (n > 0) md.update(buffer, 0, n)
            }
        }
        return toHex(md.digest())
    }

    private fun toHex(bytes: ByteArray): String {
        val hex = "0123456789abcdef"
        val sb = StringBuilder(bytes.size * 2)
        for (b in bytes) {
            val v = b.toInt()
            sb.append(hex[(v ushr 4) and 0x0F])
            sb.append(hex[v and 0x0F])
        }
        return sb.toString()
    }
}
