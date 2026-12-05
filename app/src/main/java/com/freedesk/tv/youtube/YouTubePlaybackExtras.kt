package com.freedesk.tv.youtube

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONObject

// Caption URLs are ephemeral signed addresses and must not appear in generated toString diagnostics.
internal class TvCaption(val id: String, val label: String, val language: String, val url: String, val automatic: Boolean = false)
internal data class TvAudioOption(val id: String, val label: String, val language: String)
internal data class TvChapter(val position: Long, val title: String)
internal fun tvFormatPreference(value: TvStreamOption): String = "${value.height}|${value.fps}|${value.hdr}|${value.codecs.substringBefore('.')}"
internal fun tvNextQueueIndex(index: Int, count: Int, mode: String, random: Int = 0): Int? {
    if (index !in 0 until count) return null
    return when (mode) {
        "loop" -> (index + 1) % count
        "reverse" -> (index - 1).takeIf { it >= 0 }
        "random" -> if (count < 2) null else ((index + 1 + Math.floorMod(random, count - 1)) % count)
        "next" -> (index + 1).takeIf { it < count }
        else -> null
    }
}
internal fun tvChannelAvatar(value: String): String = value.toHttpUrlOrNull()?.takeIf {
    it.scheme == "https" && it.port == 443 && it.username.isEmpty() && it.password.isEmpty() &&
        (it.host == "yt3.ggpht.com" || it.host == "yt3.googleusercontent.com" || it.host == "i.ytimg.com")
}?.toString().orEmpty()

internal class TvStoryboardFrame(val url: String, val column: Int, val row: Int, val columns: Int, val rows: Int)
internal class TvStoryboard(private val base: String, private val level: Int, private val count: Int,
    private val columns: Int, private val rows: Int, private val interval: Long, private val name: String, private val signature: String) {
    fun frame(position: Long): TvStoryboardFrame? {
        val index = (position.coerceAtLeast(0) / interval).coerceAtMost(count - 1L).toInt()
        val group = index / (columns * rows)
        val url = base.replace("\$L", level.toString()).replace("\$N", name.replace("\$M", group.toString())).replace("\$M", group.toString()).toHttpUrlOrNull() ?: return null
        return TvStoryboardFrame(url.newBuilder().setQueryParameter("sigh", signature).build().toString(), index % columns, index / columns % rows, columns, rows)
    }
}

/** YouTube's published storyboard spec uses a URL template followed by bounded grid levels. */
internal fun tvStoryboard(response: JSONObject): TvStoryboard? {
    val spec = response.optJSONObject("storyboards")?.optJSONObject("playerStoryboardSpecRenderer")?.optString("spec").orEmpty()
    if (spec.length !in 1..32_768) return null
    val parts = spec.split('|').take(12); val base = parts.first()
    val url = base.toHttpUrlOrNull() ?: return null
    if (url.scheme != "https" || url.port != 443 || url.username.isNotBlank() || url.password.isNotBlank() ||
        !url.host.matches(Regex("i[0-9]?\\.ytimg\\.com")) || !url.encodedPath.startsWith("/sb/")) return null
    return parts.drop(1).mapIndexedNotNull { level, row ->
        val fields = row.split('#'); if (fields.size != 8) return@mapIndexedNotNull null
        val w = fields[0].toIntOrNull() ?: return@mapIndexedNotNull null
        val h = fields[1].toIntOrNull() ?: return@mapIndexedNotNull null
        val count = fields[2].toIntOrNull() ?: return@mapIndexedNotNull null
        val cols = fields[3].toIntOrNull() ?: return@mapIndexedNotNull null
        val rows = fields[4].toIntOrNull() ?: return@mapIndexedNotNull null
        val interval = fields[5].toLongOrNull() ?: return@mapIndexedNotNull null
        if (w !in 16..320 || h !in 9..180 || count !in 1..100_000 || cols !in 1..10 || rows !in 1..10 || interval !in 100..60_000 ||
            w.toLong() * h * cols * rows > 1_500_000 || !fields[6].matches(Regex("[A-Za-z0-9$]{1,40}")) || fields[7].length !in 1..512) return@mapIndexedNotNull null
        w to TvStoryboard(base, level, count, cols, rows, interval, fields[6], fields[7])
    }.maxByOrNull { it.first }?.second
}

internal fun tvCaptions(response: JSONObject): List<TvCaption> {
    val array = response.optJSONObject("captions")?.optJSONObject("playerCaptionsTracklistRenderer")?.optJSONArray("captionTracks") ?: return emptyList()
    return (0 until array.length().coerceAtMost(100)).mapNotNull { index ->
        val row = array.optJSONObject(index) ?: return@mapNotNull null
        val url = row.optString("baseUrl").toHttpUrlOrNull()?.takeIf {
            it.scheme == "https" && it.host == "www.youtube.com" && it.port == 443 && it.username.isEmpty() && it.password.isEmpty() && it.encodedPath == "/api/timedtext"
        } ?: return@mapNotNull null
        val language = row.optString("languageCode").takeIf { it.matches(Regex("[A-Za-z0-9-]{1,30}")) } ?: return@mapNotNull null
        val name = row.optJSONObject("name")
        val label = name?.optString("simpleText").orEmpty().ifBlank { name?.optJSONArray("runs")?.optJSONObject(0)?.optString("text").orEmpty() }.take(100).ifBlank { language }
        TvCaption(row.optString("vssId").take(100).ifBlank { "$language-$index" }, label + if (row.optString("kind") == "asr") " · 自动字幕" else "", language,
            url.newBuilder().setQueryParameter("fmt", "vtt").build().toString(), row.optString("kind") == "asr")
    }
}

/** Playback responses may carry chapter renderers; do not scan arbitrary descriptions for guessed timestamps. */
internal fun tvChapters(response: JSONObject): List<TvChapter> {
    val result = linkedMapOf<Long, TvChapter>(); var visited = 0
    fun visit(value: Any?, depth: Int) {
        if (++visited > 10_000 || depth > 24) return
        when (value) {
            is JSONObject -> {
                value.optJSONObject("chapterRenderer")?.let { chapter ->
                    val position = chapter.optLong("timeRangeStartMillis", -1)
                    val name = chapter.optJSONObject("title")
                    val title = name?.optString("simpleText").orEmpty().ifBlank { name?.optJSONArray("runs")?.optJSONObject(0)?.optString("text").orEmpty() }.take(200)
                    if (position >= 0 && title.isNotBlank() && result.size < 300) result[position] = TvChapter(position, title)
                }
                value.keys().forEach { visit(value.opt(it), depth + 1) }
            }
            is org.json.JSONArray -> for (index in 0 until value.length().coerceAtMost(1000)) visit(value.opt(index), depth + 1)
        }
    }
    visit(response, 0)
    return result.values.sortedBy { it.position }
}
