package com.freedesk.tv

import org.json.JSONObject

internal data class SubtitleCue(val startMs: Long, val endMs: Long, val text: String)
internal data class SubtitleFile(val name: String, val cues: List<SubtitleCue>) {
    fun active(positionMs: Long, offsetMs: Long): SubtitleCue? {
        if (cues.isEmpty()) return null
        val target = positionMs + offsetMs
        if (target < cues.first().startMs || target >= cues.last().endMs) return null
        var low = 0; var high = cues.size - 1
        while (low <= high) {
            val middle = (low + high) / 2
            val cue = cues[middle]
            when {
                target < cue.startMs -> high = middle - 1
                target >= cue.endMs -> low = middle + 1
                else -> return cue
            }
        }
        return null
    }
    companion object {
        private val overrideBlocks = Regex("\\{[^}]*\\}")
        private val markupTags = Regex("<[^>]*>")
        private val repeatedWhitespace = Regex("\\s{2,}")

        fun parse(name: String, bytes: ByteArray): SubtitleFile {
            require(bytes.size <= 1024 * 1024) { "字幕文件超过 1 MiB" }
            val text = decodeMusicText(bytes)
            val cues = if (Regex("(?m)^Dialogue:").containsMatchIn(text) || text.contains("[Script Info]", ignoreCase = true)) parseAss(text) else parseSrt(text)
            require(cues.isNotEmpty()) { "字幕为空或格式无法识别（支持 SRT／ASS／SSA）" }
            return SubtitleFile(name.take(120), cues)
        }
        private fun parseSrt(text: String): List<SubtitleCue> {
            val cues = mutableListOf<SubtitleCue>()
            val timeRegex = Regex("(\\d{1,2}:)?\\d{1,2}:\\d{1,2}[,.]\\d{1,3}\\s*-->\\s*(\\d{1,2}:)?\\d{1,2}:\\d{1,2}[,.]\\d{1,3}")
            var pending: Pair<Long, Long>? = null
            val lines = mutableListOf<String>()
            fun flush() {
                val window = pending
                if (window != null && lines.isNotEmpty()) {
                    val content = lines.joinToString("\n").trim()
                    if (content.isNotEmpty()) cues += SubtitleCue(window.first, window.second, plain(content))
                }
                pending = null; lines.clear()
            }
            text.lineSequence().forEach { raw ->
                val line = raw.trim().removePrefix("\uFEFF").trimEnd()
                val match = timeRegex.find(line)
                if (match != null) {
                    flush()
                    val parts = line.split("-->")
                    val start = parts[0].trim(); val end = parts.getOrNull(1)?.trim()?.take(12).orEmpty()
                    pending = srtTime(start) to srtTime(end)
                } else if (line.isBlank()) flush()
                else if (pending != null && !line.all { it.isDigit() }) lines += line
            }
            flush()
            return cues.filter { it.endMs > it.startMs && it.text.isNotBlank() }.sortedBy { it.startMs }
        }
        private fun parseAss(text: String): List<SubtitleCue> {
            val cues = mutableListOf<SubtitleCue>()
            val format = Regex("(?im)^Format:\\s*(.+)$").find(text)?.groupValues?.get(1)?.split(',')?.map { it.trim().lowercase() }.orEmpty()
            val startIndex = format.indexOf("start").takeIf { it >= 0 } ?: 1
            val endIndex = format.indexOf("end").takeIf { it >= 0 } ?: 2
            val textIndex = format.indexOf("text").takeIf { it >= 0 } ?: (format.size - 1).coerceAtLeast(9)
            Regex("(?m)^Dialogue:\\s*(.+)$").findAll(text).forEach { match ->
                val fields = match.groupValues[1].split(',')
                if (fields.size > maxOf(startIndex, endIndex, textIndex)) {
                    val start = assTime(fields[startIndex].trim()); val end = assTime(fields[endIndex].trim())
                    val content = fields.drop(textIndex).joinToString(",").trim()
                    if (start >= 0 && end > start && content.isNotBlank()) cues += SubtitleCue(start, end, plain(content))
                }
            }
            return cues.sortedBy { it.startMs }
        }
        private fun srtTime(value: String): Long {
            val parts = value.split(':', ',', '.')
            if (parts.size < 3) return -1
            val hours = parts[0].trim().toLongOrNull() ?: return -1
            val minutes = parts[1].trim().toLongOrNull() ?: return -1
            val seconds = parts[2].trim().toLongOrNull() ?: return -1
            val fraction = parts.getOrNull(3)?.trim()?.padEnd(3, '0')?.take(3)?.toLongOrNull() ?: 0
            return hours * 3600_000 + minutes * 60_000 + seconds * 1000 + fraction
        }
        private fun assTime(value: String): Long {
            val match = Regex("(\\d+):(\\d{2}):(\\d{2})[.](\\d{1,2})").matchEntire(value.trim()) ?: return -1
            val fraction = match.groupValues[4].padEnd(3, '0').take(3).toLong()
            return match.groupValues[1].toLong() * 3600_000 + match.groupValues[2].toLong() * 60_000 + match.groupValues[3].toLong() * 1000 + fraction
        }
        // Display text only: drop override blocks and markup, keep readable characters.
        private fun plain(value: String): String = value
            .replace(overrideBlocks, "")
            .replace(markupTags, "")
            .replace("\\N", " ").replace("\\n", " ").replace("\\h", " ")
            .lines().joinToString(" ") { it.trim() }.replace(repeatedWhitespace, " ").trim()
            .take(400)
            .ifEmpty { "（空行）" }
    }
}

internal fun subtitleKey(mediaId: String, episode: String) = "$mediaId|$episode"

internal fun subtitleBinding(preferences: android.content.SharedPreferences, key: String): Pair<String, String>? {
    val raw = preferences.getString(key, null) ?: return null
    val record = runCatching { JSONObject(raw) }.getOrNull() ?: return null
    val uri = record.optString("uri"); val name = record.optString("name").ifBlank { "外挂字幕" }
    return if (uri.isBlank()) null else uri to name
}
