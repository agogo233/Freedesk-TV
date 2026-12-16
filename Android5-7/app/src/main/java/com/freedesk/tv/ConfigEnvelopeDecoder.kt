package com.freedesk.tv

import java.io.ByteArrayOutputStream
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * 公开 TVBox / 影视仓配置封装解包器（纯 Kotlin，API 21+ 兼容，零外部依赖）。
 *
 * 按顺序识别并解包以下公开配置形态：
 * 1. 明文 JSON / JSONC（含 BOM、//、/* */ 注释）
 * 2. 伪装图片/任意前缀 + `**` 标记后的 Base64 正文
 * 3. TVBox 标准 AES-128-CBC 十六进制密文（`2423`...`2324` 魔数格式）
 */
internal object ConfigEnvelopeDecoder {
    private const val MAX_DECODED_BYTES = 4 * 1024 * 1024
    private const val HEX_PREFIX = "2423" // "$#"
    private const val HEX_SEPARATOR = "2324" // "#$"

    data class DecodedConfig(
        val text: String,
        val format: String = "plain",
    )

    fun decode(rawText: String): DecodedConfig {
        val trimmed = rawText.removePrefix("\uFEFF")
        val leading = trimmed.trimStart()
        if (leading.startsWith("{") || leading.startsWith("//") || leading.startsWith("/*")) {
            return DecodedConfig(trimmed, "plain")
        }

        // 1. 伪装图片或文本头部 + "**" + Base64 正文
        val starIndex = trimmed.indexOf("**")
        if (starIndex >= 0 && starIndex < trimmed.length - 2) {
            val payload = trimmed.substring(starIndex + 2)
            decodeBase64Text(payload)?.let { decoded ->
                if (looksLikeConfigJson(decoded)) {
                    return DecodedConfig(decoded, "base64-star")
                }
            }
        }

        // 2. TVBox 标准 AES-128-CBC 十六进制密文（2423 <keyHex> 2324 <cipherHex> <13-byte ivHex>）
        val compact = trimmed.filterNot { it.isWhitespace() }
        if (compact.length >= 64 && compact.startsWith(HEX_PREFIX, ignoreCase = true) && isPureHex(compact)) {
            decodeTvBoxAesCbcHex(compact)?.let { decoded ->
                if (looksLikeConfigJson(decoded)) {
                    return DecodedConfig(decoded, "aes-128-cbc")
                }
            }
        }

        // 3. 纯 Base64 包装配置（不带 ** 标记）
        if (compact.length >= 24 && compact.length <= MAX_DECODED_BYTES * 2 && !trimmed.contains("#EXTM3U", ignoreCase = true) && !trimmed.contains("#genre#", ignoreCase = true)) {
            decodeBase64Text(compact)?.let { decoded ->
                if (looksLikeConfigJson(decoded)) {
                    return DecodedConfig(decoded, "base64")
                }
            }
        }

        return DecodedConfig(trimmed, "plain")
    }

    internal fun looksLikeConfigJson(text: String): Boolean {
        val candidate = text.removePrefix("\uFEFF").trimStart()
        if (candidate.startsWith("{")) return true
        if (candidate.startsWith("//") || candidate.startsWith("/*")) {
            return runCatching { configWithoutComments(candidate).trimStart().startsWith("{") }.getOrDefault(false)
        }
        return false
    }

    internal fun decodeTvBoxAesCbcHex(hexInput: String): String? {
        val lower = hexInput.lowercase()
        if (!lower.startsWith(HEX_PREFIX)) return null
        val sepIdx = lower.indexOf(HEX_SEPARATOR, startIndex = HEX_PREFIX.length)
        if (sepIdx <= HEX_PREFIX.length) return null
        val keyHex = lower.substring(HEX_PREFIX.length, sepIdx)
        val tailHex = lower.substring(sepIdx + HEX_SEPARATOR.length)
        // TVBox 标准格式在尾部附加 13 字节（26 hex 字符）的时间戳 IV 原文，右补 '0' 至 16 字节。
        if (tailHex.length <= 26 || tailHex.length % 2 != 0 || keyHex.length % 2 != 0) return null
        val keySeed = hexToBytes(keyHex)?.toString(Charsets.UTF_8) ?: return null
        val ivSeed = hexToBytes(tailHex.substring(tailHex.length - 26))?.toString(Charsets.UTF_8) ?: return null
        val cipherBytes = hexToBytes(tailHex.substring(0, tailHex.length - 26)) ?: return null
        if (cipherBytes.isEmpty() || cipherBytes.size > MAX_DECODED_BYTES || cipherBytes.size % 16 != 0) return null

        val key16 = padRightZeroBytes(keySeed.toByteArray(Charsets.UTF_8))
        val iv16 = padRightZeroBytes(ivSeed.toByteArray(Charsets.UTF_8))
        return runCatching {
            val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key16, "AES"), IvParameterSpec(iv16))
            val plain = cipher.doFinal(cipherBytes)
            if (plain.size > MAX_DECODED_BYTES) return null
            plain.toString(Charsets.UTF_8).removePrefix("\uFEFF")
        }.getOrNull()
    }

    /** 构造 TVBox 标准 AES-128-CBC 十六进制密文（供单元测试使用）。 */
    internal fun encodeTvBoxAesCbcHexForTest(plainJson: String, keySeed: String, ivSeed13: String): String {
        require(ivSeed13.toByteArray(Charsets.UTF_8).size == 13) { "ivSeed 须为 13 字节" }
        val key16 = padRightZeroBytes(keySeed.toByteArray(Charsets.UTF_8))
        val iv16 = padRightZeroBytes(ivSeed13.toByteArray(Charsets.UTF_8))
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key16, "AES"), IvParameterSpec(iv16))
        val encrypted = cipher.doFinal(plainJson.toByteArray(Charsets.UTF_8))
        return HEX_PREFIX +
            bytesToHex(keySeed.toByteArray(Charsets.UTF_8)) +
            HEX_SEPARATOR +
            bytesToHex(encrypted) +
            bytesToHex(ivSeed13.toByteArray(Charsets.UTF_8))
    }

    private fun padRightZeroBytes(raw: ByteArray): ByteArray {
        val out = ByteArray(16) { '0'.code.toByte() }
        val copy = minOf(raw.size, 16)
        System.arraycopy(raw, 0, out, 0, copy)
        return out
    }

    internal fun decodeBase64Text(raw: String): String? {
        val cleaned = StringBuilder(raw.length)
        for (ch in raw) {
            when {
                ch.isWhitespace() -> Unit
                ch == '-' -> cleaned.append('+')
                ch == '_' -> cleaned.append('/')
                (ch in 'A'..'Z') || (ch in 'a'..'z') || (ch in '0'..'9') || ch == '+' || ch == '/' || ch == '=' -> cleaned.append(ch)
                else -> return null
            }
        }
        val length = cleaned.length
        if (length < 8) return null
        val mod = length % 4
        if (mod == 1) return null
        if (mod > 0) repeat(4 - mod) { cleaned.append('=') }
        val bytes = decodeBase64Bytes(cleaned.toString()) ?: return null
        if (bytes.size > MAX_DECODED_BYTES) return null
        return bytes.toString(Charsets.UTF_8).removePrefix("\uFEFF")
    }

    private fun decodeBase64Bytes(input: String): ByteArray? {
        val out = ByteArrayOutputStream((input.length * 3) / 4)
        var i = 0
        while (i < input.length) {
            val c0 = base64Value(input[i])
            val c1 = base64Value(input[i + 1])
            val c2Char = input[i + 2]
            val c3Char = input[i + 3]
            if (c0 < 0 || c1 < 0) return null
            val b0 = (c0 shl 2) or (c1 ushr 4)
            out.write(b0)
            if (c2Char != '=') {
                val c2 = base64Value(c2Char)
                if (c2 < 0) return null
                out.write(((c1 and 0x0F) shl 4) or (c2 ushr 2))
                if (c3Char != '=') {
                    val c3 = base64Value(c3Char)
                    if (c3 < 0) return null
                    out.write(((c2 and 0x03) shl 6) or c3)
                }
            }
            if (out.size() > MAX_DECODED_BYTES) return null
            i += 4
        }
        return out.toByteArray()
    }

    private fun base64Value(c: Char): Int = when (c) {
        in 'A'..'Z' -> c.code - 'A'.code
        in 'a'..'z' -> c.code - 'a'.code + 26
        in '0'..'9' -> c.code - '0'.code + 52
        '+' -> 62
        '/' -> 63
        else -> -1
    }

    private fun isPureHex(s: String): Boolean {
        for (ch in s) {
            val ok = (ch in '0'..'9') || (ch in 'a'..'f') || (ch in 'A'..'F')
            if (!ok) return false
        }
        return true
    }

    private fun hexToBytes(hex: String): ByteArray? {
        if (hex.length % 2 != 0) return null
        val out = ByteArray(hex.length / 2)
        for (i in out.indices) {
            val hi = hexNibble(hex[i * 2])
            val lo = hexNibble(hex[i * 2 + 1])
            if (hi < 0 || lo < 0) return null
            out[i] = ((hi shl 4) or lo).toByte()
        }
        return out
    }

    private fun hexNibble(c: Char): Int = when (c) {
        in '0'..'9' -> c.code - '0'.code
        in 'a'..'f' -> c.code - 'a'.code + 10
        in 'A'..'F' -> c.code - 'A'.code + 10
        else -> -1
    }

    private fun bytesToHex(bytes: ByteArray): String {
        val hexChars = "0123456789abcdef"
        val out = StringBuilder(bytes.size * 2)
        for (b in bytes) {
            val v = b.toInt() and 0xFF
            out.append(hexChars[v ushr 4]).append(hexChars[v and 0x0F])
        }
        return out.toString()
    }
}
