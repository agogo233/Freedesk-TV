package com.freedesk.tv

import android.content.Context
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONArray
import org.json.JSONObject
import java.text.Normalizer
import java.util.Locale

internal data class LyricsCandidate(val id: String, val title: String, val artist: String, val album: String,
    val durationMs: Long, val text: String, val instrumental: Boolean, val provider: String = "lrclib") {
    val revision get() = stableId(provider, id, title, artist, album, durationMs.toString(), text, instrumental.toString())
    fun provenance() = JSONObject().put("provider", provider).put("id", id).put("title", title).put("artist", artist)
        .put("album", album).put("durationMs", durationMs).put("revision", revision)
    fun lyrics(): Lyrics = LyricsParser.parse(text.toByteArray(Charsets.UTF_8))
    fun preview() = text.lineSequence().filter(String::isNotBlank).take(5).joinToString("\n") { line -> line.take(300) + if (line.length > 300) "…" else "" }
}

internal data class LyricsComparison(val rank: Int, val reasons: List<String>, val version: String)

internal object LyricsMatching {
    // Ranking explains the evidence; it is deliberately not an automatic-application threshold.
    fun normalize(value: String) = Normalizer.normalize(value, Normalizer.Form.NFKC).lowercase(Locale.ROOT).trim().replace(Regex("\\s+"), " ")
    fun versions(value: String): Set<String> = Regex("(?i)\\b(?:live|remix|remaster(?:ed)?|acoustic|instrumental|karaoke|cover|19\\d{2}|20\\d{2})\\b|现场|伴奏|翻唱|重制|混音")
        .findAll(normalize(value)).map { it.value }.toSet()
    fun compare(media: Media, candidate: LyricsCandidate): LyricsComparison {
        val reasons = mutableListOf<String>(); var rank = 0
        if (normalize(media.title) == normalize(candidate.title)) { rank += 8; reasons += "标题一致（保留括号内容）" } else reasons += "标题不同，请核对版本"
        if (media.artist.isBlank()) reasons += "曲目缺少歌手标签"
        else if (normalize(media.artist) == normalize(candidate.artist)) { rank += 4; reasons += "歌手一致" } else reasons += "歌手不同，可能为同名／翻唱"
        val trackVersion = versions(media.title); val version = versions(candidate.title)
        if (trackVersion == version) { rank += 2; reasons += "版本标记一致" } else { rank -= 8; reasons += "版本标记不同" }
        if (media.album.isNotBlank() && normalize(media.album) == normalize(candidate.album)) { rank++; reasons += "专辑一致" }
        else reasons += if (media.album.isBlank()) "曲目缺少专辑标签" else "专辑不同或候选缺少专辑"
        if (media.durationMs > 0 && candidate.durationMs > 0) {
            val delta = kotlin.math.abs(media.durationMs - candidate.durationMs)
            reasons += "时长相差 ${delta / 1000.0} 秒"
            if (delta <= 3000) rank++ else if (delta > 10000) rank -= 4
        } else reasons += "缺少可比较时长"
        return LyricsComparison(rank, reasons, version.sorted().joinToString("、").ifBlank { "无显式版本标记" })
    }
}

internal class MusicLyricsOnline(private val context: Context, private val endpoint: HttpUrl = "https://lrclib.net/api/search".toHttpUrl()) {
    private val settings = context.getSharedPreferences("music-online", Context.MODE_PRIVATE)
    private val gateKey = "retry:${stableId(endpoint.toString())}"
    fun enabled() = settings.getBoolean("lrclib", false)
    fun enable(value: Boolean) { check(settings.edit().putBoolean("lrclib", value).commit()) }
    suspend fun search(title: String, artist: String): List<LyricsCandidate> = gate.withLock {
        require(enabled()) { "请先开启 LRCLIB 搜索" }
        val cleanTitle = title.trim(); val cleanArtist = artist.trim()
        require(cleanTitle.length in 1..300 && cleanArtist.length <= 300 && (cleanTitle + cleanArtist).none(Char::isISOControl)) { "请输入有效曲名和歌手" }
        val blockedUntil = settings.getLong(gateKey, 0)
        require(System.currentTimeMillis() >= blockedUntil) { "服务限流，请在 ${(blockedUntil - System.currentTimeMillis()).coerceAtLeast(0) / 1000 + 1} 秒后重试" }
        val wait = 300 - (android.os.SystemClock.elapsedRealtime() - lastFinished)
        if (wait > 0) delay(wait)
        currentCoroutineContext().ensureActive()
        val url = endpoint.newBuilder().addQueryParameter("track_name", cleanTitle).apply {
            if (cleanArtist.isNotEmpty()) addQueryParameter("artist_name", cleanArtist)
        }.build()
        try {
            val response = MusicOnlineHttp.read(context, url, 2 * 1024 * 1024, gateKey)
            require(response.code in 200..299) { "歌词服务请求失败（HTTP ${response.code}）" }
            val bytes = response.bytes
            withContext(Dispatchers.IO) { parse(bytes) }
        } finally { lastFinished = android.os.SystemClock.elapsedRealtime() }
    }
    companion object {
        private val gate = Mutex()
        private var lastFinished = 0L
        internal fun retryAt(value: String?, now: Long): Long {
            value?.trim()?.toLongOrNull()?.takeIf { it >= 0 }?.let { seconds ->
                return runCatching { Math.addExact(now, Math.multiplyExact(seconds, 1000L)) }.getOrDefault(Long.MAX_VALUE)
            }
            return runCatching { java.time.ZonedDateTime.parse(value, java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli().coerceAtLeast(now) }
                .getOrDefault(now + 60_000)
        }
        internal fun parse(bytes: ByteArray): List<LyricsCandidate> {
            require(bytes.size <= 2 * 1024 * 1024)
            val rows = JSONArray(bytes.toString(Charsets.UTF_8)); require(rows.length() <= 200) { "候选数量超过上限" }
            fun field(row: JSONObject, name: String) = row.optString(name).takeUnless { row.isNull(name) }.orEmpty().also {
                require(it.length <= 500 && it.none(Char::isISOControl))
            }
            val result = (0 until rows.length()).mapNotNull { index -> runCatching {
                val row = rows.getJSONObject(index)
                val rawId = row.get("id"); require(rawId is Number && rawId.toString().matches(Regex("[1-9][0-9]{0,18}")))
                val id = rawId.toString().toLong()
                val title = field(row, "trackName"); require(title.isNotBlank())
                val text = listOf("syncedLyrics", "plainLyrics").firstNotNullOfOrNull { key ->
                    if (row.isNull(key)) null else row.optString(key).takeIf(String::isNotBlank)
                }.orEmpty()
                require(text.toByteArray(Charsets.UTF_8).size <= 1024 * 1024 && '\u0000' !in text)
                val seconds = row.optDouble("duration", 0.0)
                LyricsCandidate(id.toString(), title, field(row, "artistName"), field(row, "albumName"),
                    if (seconds.isFinite() && seconds in 0.0..604800.0) (seconds * 1000).toLong() else 0,
                    text, row.optBoolean("instrumental"))
            }.getOrNull() }.distinctBy { it.id }
            require(rows.length() == 0 || result.isNotEmpty()) { "歌词服务返回的候选数据无效" }
            return result
        }
    }
}
