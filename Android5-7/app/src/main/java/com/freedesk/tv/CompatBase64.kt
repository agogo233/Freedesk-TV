package com.freedesk.tv

import java.io.ByteArrayOutputStream

/**
 * 兼容 Android 5.0–7.0（API 21–25）及主机 JVM 单元测试的纯 Kotlin RFC 4648 Base64 工具，
 * 替代 API 26 才引入 Android 的 `java.util.Base64`。
 */
object CompatBase64 {
    private const val STD_ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"
    private const val URL_ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"

    private val STD_TABLE = IntArray(128) { -1 }.apply {
        STD_ALPHABET.forEachIndexed { idx, ch -> this[ch.code] = idx }
    }
    private val URL_TABLE = IntArray(128) { -1 }.apply {
        URL_ALPHABET.forEachIndexed { idx, ch -> this[ch.code] = idx }
    }

    fun encodeStd(bytes: ByteArray): String = encode(bytes, STD_ALPHABET, pad = true)

    fun encodeUrlNoPadding(bytes: ByteArray): String = encode(bytes, URL_ALPHABET, pad = false)

    fun decodeUrl(input: String): ByteArray = decode(input, URL_TABLE)

    fun decodeStd(input: String): ByteArray = decode(input, STD_TABLE)

    private fun encode(bytes: ByteArray, alphabet: String, pad: Boolean): String {
        if (bytes.isEmpty()) return ""
        val out = StringBuilder((bytes.size + 2) / 3 * 4)
        var i = 0
        while (i < bytes.size) {
            val b0 = bytes[i].toInt() and 0xFF
            val has1 = i + 1 < bytes.size
            val has2 = i + 2 < bytes.size
            val b1 = if (has1) bytes[i + 1].toInt() and 0xFF else 0
            val b2 = if (has2) bytes[i + 2].toInt() and 0xFF else 0
            out.append(alphabet[(b0 ushr 2) and 0x3F])
            out.append(alphabet[((b0 and 0x03) shl 4) or (b1 ushr 4)])
            if (has1) out.append(alphabet[((b1 and 0x0F) shl 2) or (b2 ushr 6)]) else if (pad) out.append('=')
            if (has2) out.append(alphabet[b2 and 0x3F]) else if (pad) out.append('=')
            i += 3
        }
        return out.toString()
    }

    private fun decode(input: String, table: IntArray): ByteArray {
        if (input.isEmpty()) return ByteArray(0)
        val out = ByteArrayOutputStream(input.length * 3 / 4)
        var buffer = 0
        var bits = 0
        var seenPad = false
        for (ch in input) {
            if (ch == '=') {
                seenPad = true
                continue
            }
            if (seenPad) throw IllegalArgumentException("Invalid Base64 padding")
            val code = ch.code
            val value = if (code < table.size) table[code] else -1
            if (value < 0) throw IllegalArgumentException("Illegal Base64 character: $ch")
            buffer = (buffer shl 6) or value
            bits += 6
            if (bits >= 8) {
                bits -= 8
                out.write((buffer ushr bits) and 0xFF)
            }
        }
        return out.toByteArray()
    }
}
