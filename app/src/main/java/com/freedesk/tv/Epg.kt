package com.freedesk.tv

import android.util.Xml
import org.xmlpull.v1.XmlPullParser
import java.io.BufferedInputStream
import java.io.ByteArrayInputStream
import java.io.FilterInputStream
import java.io.InputStream
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.util.zip.GZIPInputStream

@androidx.compose.runtime.Immutable
data class Programme(val channel: String, val title: String, val start: Long, val end: Long, val description: String = "") {
    fun current(now: Long) = start <= now && end > now
}
@androidx.compose.runtime.Immutable
data class EpgGuide(val names: Map<String, Set<String>>, val programmes: Map<String, List<Programme>>) {
    fun matchingChannels(media: Media): List<String> {
        if (media.liveIdentityConflict) return emptyList()
        if (media.tvgId.isNotBlank()) return listOf(media.tvgId).filter { it in programmes || it in names }
        val wanted = media.tvgName.ifBlank { media.title }.trim()
        return names.filterValues { wanted in it }.keys.toList()
    }
    fun schedule(media: Media, manualId: String = ""): List<Programme> =
        (manualId.takeIf { it.isNotBlank() } ?: matchingChannels(media).singleOrNull())?.let { programmes[it] }.orEmpty()
    fun channelChoices(media: Media, query: String): List<String> {
        val preferred = matchingChannels(media).toSet()
        val search = query.trim()
        return (names.keys + programmes.keys).distinct().filter { id ->
            id.contains(search, true) || names[id].orEmpty().any { it.contains(search, true) }
        }.sortedBy { if (it in preferred) 0 else 1 }
    }
}

object EpgParser {
    const val MAX_BYTES = 24 * 1024 * 1024
    private val timestampSeparator = Regex("\\s+")
    private val timestampDigits = Regex("\\d{4}(?:\\d{2}){0,5}")
    private val timestampOffset = Regex("[+-]\\d{4}")
    private val customEntity = Regex("<!ENTITY", RegexOption.IGNORE_CASE)

    private fun String.asciiNumberAt(start: Int, length: Int = 2): Int? {
        var result = 0
        for (index in start until start + length) {
            val digit = this[index] - '0'
            if (digit !in 0..9) return null
            result = result * 10 + digit
        }
        return result
    }

    private fun standardTimestamp(value: String): Long? {
        if (value.length != 14 && (value.length != 20 || value[14] != ' ')) return null
        val year = value.asciiNumberAt(0, 4) ?: return null
        val month = value.asciiNumberAt(4) ?: return null
        val day = value.asciiNumberAt(6) ?: return null
        val hour = value.asciiNumberAt(8) ?: return null
        val minute = value.asciiNumberAt(10) ?: return null
        val second = value.asciiNumberAt(12) ?: return null
        val zone = if (value.length == 14) ZoneOffset.UTC else {
            val sign = when (value[15]) {
                '+' -> 1
                '-' -> -1
                else -> return null
            }
            val hours = value.asciiNumberAt(16) ?: return null
            val minutes = value.asciiNumberAt(18) ?: return null
            ZoneOffset.ofHoursMinutes(sign * hours, sign * minutes)
        }
        return LocalDateTime.of(year, month, day, hour, minute, second).toInstant(zone).toEpochMilli()
    }

    fun timestamp(raw: String): Long {
        val trimmed = raw.trim()
        standardTimestamp(trimmed)?.let { return it }
        val parts = trimmed.split(timestampSeparator)
        require(parts.size in 1..2 && parts[0].matches(timestampDigits)) { "节目时间格式无效" }
        val digits = parts[0]
        fun part(start: Int, fallback: Int) = if (digits.length >= start + 2) digits.substring(start, start + 2).toInt() else fallback
        val zone = when (val value = parts.getOrElse(1) { "+0000" }) {
            "UTC", "GMT" -> ZoneOffset.UTC
            "BST" -> ZoneOffset.ofHours(1)
            else -> { require(value.matches(timestampOffset)) { "节目时区未识别" }; ZoneOffset.of(value) }
        }
        return LocalDateTime.of(digits.take(4).toInt(), part(4, 1), part(6, 1), part(8, 0), part(10, 0), part(12, 0)).toInstant(zone).toEpochMilli()
    }
    /** 有界计数流：流式解压时严格防御 GZIP 炸弹，避免整块解压分配 24 MB 连续堆内存。 */
    private class BoundedInputStream(source: InputStream, private val limit: Int) : FilterInputStream(source) {
        private var seen = 0L
        override fun read(): Int {
            val b = super.read()
            if (b != -1 && ++seen > limit) throw IllegalArgumentException("节目单解压超过 24 MB")
            return b
        }
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            val n = super.read(b, off, len)
            if (n > 0) {
                seen += n
                if (seen > limit) throw IllegalArgumentException("节目单解压超过 24 MB")
            }
            return n
        }
    }

    fun parse(
        bytes: ByteArray,
        channelFilter: Set<String>? = null,
        timeWindowMs: Pair<Long, Long>? = null,
    ): EpgGuide {
        require(bytes.size <= MAX_BYTES) { "节目单下载超过 24 MB" }
        val isGzip = bytes.size >= 2 && bytes[0] == 0x1f.toByte() && bytes[1] == 0x8b.toByte()
        val rawStream: InputStream = if (isGzip) {
            BoundedInputStream(GZIPInputStream(ByteArrayInputStream(bytes)), MAX_BYTES)
        } else {
            ByteArrayInputStream(bytes)
        }
        val buffered = BufferedInputStream(rawStream, 64 * 1024)
        return buffered.use { stream ->
            // Disable DTD processing; inspect only the header prologue (<=64KB) via mark/reset without allocating a 24MB buffer.
            stream.mark(64 * 1024 + 16)
            val prologueBuf = ByteArray(64 * 1024)
            var prologueLen = 0
            while (prologueLen < prologueBuf.size) {
                val n = stream.read(prologueBuf, prologueLen, prologueBuf.size - prologueLen)
                if (n <= 0) break
                prologueLen += n
            }
            val prologue = String(prologueBuf, 0, prologueLen, Charsets.UTF_8)
            require(!customEntity.containsMatchIn(prologue)) { "节目单不允许自定义实体" }
            stream.reset()

            val parser = Xml.newPullParser()
            parser.setFeature(XmlPullParser.FEATURE_PROCESS_DOCDECL, false)
            parser.setInput(stream, null)
            val names = linkedMapOf<String, MutableSet<String>>()
            val internChannel = HashMap<String, String>(256)
            fun internId(raw: String): String = internChannel.getOrPut(raw) { raw }
            val matchedChannelIds = if (channelFilter != null) HashSet<String>(channelFilter.size * 2) else null
            val winStart = timeWindowMs?.first ?: Long.MIN_VALUE
            val winEnd = timeWindowMs?.second ?: Long.MAX_VALUE

            val rows = mutableListOf<Programme>()
            var root = false
            var channel = ""
            var activeChannel = ""
            var start = 0L
            var end = 0L
            var title = ""
            var desc = ""
            var valid = false
            while (parser.eventType != XmlPullParser.END_DOCUMENT) {
                if (parser.eventType == XmlPullParser.START_TAG) when {
                    parser.depth == 1 -> { require(parser.name == "tv") { "不是 XMLTV 节目单" }; root = true }
                    parser.depth == 2 && parser.name == "channel" -> {
                        val rawId = parser.getAttributeValue(null, "id").orEmpty()
                        require(rawId.isNotBlank() && (rawId in names || names.size < 20_000)) { "节目频道标识无效或超限" }
                        channel = internId(rawId)
                        if (channel !in names) names[channel] = linkedSetOf()
                        if (channelFilter != null && channel in channelFilter) matchedChannelIds!!.add(channel)
                    }
                    parser.depth == 3 && parser.name == "display-name" && channel.isNotBlank() -> {
                        val display = parser.nextText().trim()
                        names.getValue(channel).add(display)
                        if (channelFilter != null && display in channelFilter) matchedChannelIds!!.add(channel)
                    }
                    parser.depth == 2 && parser.name == "programme" -> {
                        val rawCh = parser.getAttributeValue(null, "channel").orEmpty()
                        val channelAccepted = rawCh.isNotBlank() &&
                            (channelFilter == null || rawCh in channelFilter || rawCh in matchedChannelIds!!)
                        if (!channelAccepted) {
                            activeChannel = ""
                            valid = false
                        } else {
                            activeChannel = internId(rawCh)
                            val from = parser.getAttributeValue(null, "start").orEmpty()
                            val to = parser.getAttributeValue(null, "stop").orEmpty()
                            valid = runCatching {
                                start = timestamp(from)
                                end = if (to.isBlank()) 0 else timestamp(to)
                                val timeOk = end == 0L || end > start
                                val inWindow = if (timeWindowMs == null) true
                                else (end == 0L && start in winStart..winEnd) || (end > winStart && start < winEnd)
                                timeOk && inWindow
                            }.getOrDefault(false)
                        }
                        title = ""; desc = ""
                    }
                    parser.depth == 3 && valid && activeChannel.isNotBlank() && parser.name == "title" -> {
                        val text = parser.nextText().trim(); if (title.isBlank()) title = text
                    }
                    parser.depth == 3 && valid && activeChannel.isNotBlank() && parser.name == "desc" -> {
                        val text = parser.nextText().trim(); if (desc.isBlank()) desc = text.take(4000)
                    }
                }
                if (parser.eventType == XmlPullParser.END_TAG && parser.depth == 2) when (parser.name) {
                    "channel" -> channel = ""
                    "programme" -> {
                        require(rows.size < 100_000) { "节目数量超过 100000" }
                        if (valid && activeChannel.isNotBlank() && title.isNotBlank()) {
                            rows += Programme(activeChannel, title.take(500), start, end, desc)
                        }
                        activeChannel = ""; valid = false
                    }
                }
                parser.next()
            }
            require(root) { "节目单为空" }
            val programmes = rows.distinct().groupBy { it.channel }.mapValues { (_, list) ->
                val sorted = list.sortedBy { it.start }
                sorted.mapIndexed { index, programme ->
                    val next = sorted.getOrNull(index + 1)?.start ?: 0
                    if (programme.end == 0L && next > programme.start) programme.copy(end = next) else programme
                }
            }
            EpgGuide(names, programmes)
        }
    }
}
