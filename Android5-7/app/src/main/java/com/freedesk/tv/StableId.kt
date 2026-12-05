package com.freedesk.tv

import java.security.MessageDigest

/** Same SHA-256 identity as previous builds, without 32 Formatter allocations per call. */
fun stableId(vararg parts: String): String {
    val digest = MessageDigest.getInstance("SHA-256").digest(parts.joinToString("\u0000").toByteArray())
    val digits = "0123456789abcdef"
    val hex = CharArray(digest.size * 2)
    for (index in digest.indices) {
        val byte = digest[index].toInt() and 0xff
        hex[index * 2] = digits[byte ushr 4]
        hex[index * 2 + 1] = digits[byte and 15]
    }
    return String(hex)
}
