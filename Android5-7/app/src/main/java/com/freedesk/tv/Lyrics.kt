package com.freedesk.tv

import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction

data class LyricLine(val time: Long, val text: String)
data class Lyrics(val lines: List<LyricLine>, val plain: String, val fileOffset: Long) {
    fun active(position: Long, userOffset: Long): Int = lines.indexOfLast { it.time <= position + fileOffset + userOffset }
}

object LyricsParser {
    private val timestamp = Regex("\\[(\\d{1,3}):(\\d{2})(?:[.:](\\d{1,3}))?]")
    private val offset = Regex("\\[offset:([+-]?\\d+)]", RegexOption.IGNORE_CASE)
    private val metadata = Regex("\\[(?:ar|ti|al|by|re|ve|length|offset):[^]]*]", RegexOption.IGNORE_CASE)
    fun parse(bytes: ByteArray): Lyrics {
        val text = decodeMusicText(bytes)
        val lines = mutableListOf<LyricLine>()
        val plain = mutableListOf<String>()
        text.lineSequence().forEach { raw ->
            val stamps = timestamp.findAll(raw).toList()
            val content = metadata.replace(timestamp.replace(raw, ""), "").trim()
            if (stamps.isEmpty() && content.isNotBlank()) plain += content
            stamps.forEach { match ->
                val seconds = match.groupValues[2].toInt()
                if (seconds < 60) {
                    val fraction = match.groupValues[3].padEnd(3, '0').take(3).toLong()
                    lines += LyricLine(match.groupValues[1].toLong() * 60_000 + seconds * 1000 + fraction, content)
                }
            }
        }
        return Lyrics(lines.sortedBy { it.time }, plain.joinToString("\n"), offset.find(text)?.groupValues?.get(1)?.toLongOrNull()?.coerceIn(-600_000, 600_000) ?: 0)
    }
}

internal fun decodeMusicText(bytes: ByteArray): String {
        require(bytes.size <= 1024 * 1024) { "文本文件超过 1 MiB" }
        val charset = when {
            bytes.take(2) == listOf(0xff.toByte(), 0xfe.toByte()) -> Charsets.UTF_16LE
            bytes.take(2) == listOf(0xfe.toByte(), 0xff.toByte()) -> Charsets.UTF_16BE
            else -> Charsets.UTF_8
        }
        fun decode(charset: Charset) = charset.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString()
        return runCatching { decode(charset) }.getOrElse { decode(Charset.forName("GB18030")) }.removePrefix("\uFEFF")
}

fun java.io.InputStream.readBytesBounded(limit: Int): ByteArray {
    val result = java.io.ByteArrayOutputStream()
    val buffer = ByteArray(8192)
    while (true) {
        val count = read(buffer)
        if (count < 0) break
        require(result.size() + count <= limit) { "文件超过读取上限" }
        result.write(buffer, 0, count)
    }
    return result.toByteArray()
}
