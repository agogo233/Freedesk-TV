package com.freedesk.tv

import android.content.Context
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

internal data class ArtworkRelease(val id: String, val title: String, val artist: String, val date: String, val country: String,
    val status: String, val version: String) {
    fun json() = JSONObject().put("releaseId", id).put("title", title).put("artist", artist).put("date", date).put("country", country).put("status", status).put("version", version)
    fun reasons(media: Media): List<String> {
        val expectedArtist = media.albumArtist.ifBlank { media.artist }
        return listOf(
            if (media.album.isBlank()) "曲目缺少专辑标签" else if (LyricsMatching.normalize(media.album) == LyricsMatching.normalize(title)) "专辑名称一致" else "专辑名称不同",
            if (expectedArtist.isBlank()) "曲目缺少发行艺人标签" else if (LyricsMatching.normalize(expectedArtist) == LyricsMatching.normalize(artist)) "发行艺人一致" else "发行艺人不同，请核对同名专辑",
            "发行版本封面，不代表当前曲目录音的时长或音质已匹配")
    }
}
internal data class ArtworkPage(val releases: List<ArtworkRelease>, val count: Int, val offset: Int)
internal data class ArtworkFront(val id: String, val url: String, val approved: Boolean)
internal data class ArtworkPreview(val release: ArtworkRelease, val front: ArtworkFront, val file: File, val digest: String) {
    fun provenance() = release.json().put("provider", "musicbrainz-caa").put("imageId", front.id).put("imageUrl", front.url)
        .put("communityApproved", front.approved).put("revision", stableId(release.json().toString(), front.id, front.url, digest))
}

internal class MusicArtworkOnline(private val context: Context,
    private val musicBrainz: HttpUrl = "https://musicbrainz.org/ws/2/release/".toHttpUrl(),
    private val archive: HttpUrl = "https://coverartarchive.org/".toHttpUrl()) {
    private val settings = context.getSharedPreferences("music-online", Context.MODE_PRIVATE)
    private val cache = File(context.cacheDir, "music-online-artwork-v1").apply { mkdirs() }
    fun enabled() = settings.getBoolean("musicbrainz-artwork", false)
    fun enable(value: Boolean) { check(settings.edit().putBoolean("musicbrainz-artwork", value).commit()) }
    private fun retryKey(url: HttpUrl) = "retry:${stableId(url.scheme, url.host, url.port.toString())}"
    suspend fun search(album: String, artist: String, offset: Int = 0): ArtworkPage = gate.withLock {
        require(enabled()) { "请先开启 MusicBrainz／CAA 封面搜索" }
        require(album.trim().length in 1..300 && artist.length <= 300 && (album + artist).none(Char::isISOControl) && offset in 0..10000) { "请填写有效专辑名和歌手，结果过多时缩小搜索词" }
        val wait = 1000 - (android.os.SystemClock.elapsedRealtime() - lastFinished)
        if (wait > 0) delay(wait)
        val query = "release:${quoted(album.trim())}" + if (artist.isNotBlank()) " AND artist:${quoted(artist.trim())}" else ""
        val url = musicBrainz.newBuilder().addQueryParameter("query", query).addQueryParameter("fmt", "json")
            .addQueryParameter("limit", "25").addQueryParameter("offset", offset.toString()).build()
        try {
            val result = MusicOnlineHttp.read(context, url, 2 * 1024 * 1024, retryKey(url), backoffOn503 = true)
            require(result.code == 200) { "专辑搜索失败（HTTP ${result.code}）" }
            withContext(Dispatchers.IO) { parseReleases(result.bytes, offset) }
        } finally { lastFinished = android.os.SystemClock.elapsedRealtime() }
    }
    suspend fun fronts(release: ArtworkRelease, refresh: Boolean = false): List<ArtworkFront> = withContext(Dispatchers.IO) {
        require(enabled() && validId(release.id)) { "请检查在线搜索开关和发行标识" }
        val key = stableId(archive.toString(), release.id, "fronts")
        if (!refresh) cached(key)?.let { return@withContext parseFronts(it.inputStream().use { input -> input.readBytesBounded(2 * 1024 * 1024) }, release.id) }
        val url = archive.newBuilder().addPathSegment("release").addPathSegment(release.id).build()
        val response = archiveResponse(url, release.id, 2 * 1024 * 1024, metadata = true)
        val bytes = if (response.code == 404) JSONObject().put("images", JSONArray()).toString().toByteArray() else {
            require(response.code == 200) { "封面目录请求失败（HTTP ${response.code}）" }; response.bytes
        }
        val rows = parseFronts(bytes, release.id)
        save(key, bytes, if (rows.isEmpty()) 15L * 60 * 1000 else 30L * 24 * 60 * 60 * 1000)
        rows
    }
    suspend fun preview(release: ArtworkRelease, front: ArtworkFront, refresh: Boolean = false): ArtworkPreview = withContext(Dispatchers.IO) {
        require(enabled() && validId(release.id) && front.id.matches(Regex("[1-9][0-9]{0,29}")))
        val url = imageUrl(front.url, release.id)
        val key = stableId(archive.toString(), release.id, front.id, url.toString())
        val file = if (!refresh) cached(key) else null
        val result = file ?: run {
            val response = archiveResponse(url, release.id, 5 * 1024 * 1024, metadata = false)
            require(response.code == 200) { if (response.code == 404) "此封面文件不存在，可返回选择其他候选" else "封面读取失败（HTTP ${response.code}）" }
            val decoded = MusicAssets(context).decodeCover(response.bytes)
            save(key, decoded, 30L * 24 * 60 * 60 * 1000)
        }
        currentCoroutineContext().ensureActive()
        ArtworkPreview(release, front, result, contentDigest(result.inputStream().use { it.readBytesBounded(5 * 1024 * 1024) }))
    }
    internal fun imageUrl(value: String, releaseId: String): HttpUrl = checkedImageUrl(value, releaseId, archive)
    private suspend fun archiveResponse(start: HttpUrl, releaseId: String, limit: Int, metadata: Boolean): MusicOnlineResponse {
        var url = checkedArchiveUrl(start.toString(), releaseId, archive, metadata)
        val seen = mutableSetOf<String>()
        repeat(5) {
            currentCoroutineContext().ensureActive(); require(seen.add(url.toString())) { "封面服务重定向形成循环" }
            val response = MusicOnlineHttp.read(context, url, limit, retryKey(url), backoffOn503 = true)
            if (response.code !in setOf(301, 302, 303, 307, 308)) return response
            url = checkedArchiveUrl(url.resolve(response.location ?: error("封面服务重定向缺少地址"))?.toString() ?: error("封面地址无效"), releaseId, archive, metadata)
        }
        error("封面服务重定向超过上限")
    }
    private fun cached(key: String): File? {
        val file = File(cache, "$key.bin"); val info = File(cache, "$key.json")
        if (!file.isFile || !info.isFile || file.length() > 5 * 1024 * 1024) return null
        val record = runCatching { JSONObject(info.inputStream().use { it.readBytesBounded(4096).toString(Charsets.UTF_8) }) }.getOrNull() ?: return null
        val age = System.currentTimeMillis() - record.optLong("savedAt")
        return file.takeIf { age >= 0 && age < record.optLong("ttl") }
    }
    private suspend fun save(key: String, bytes: ByteArray, ttl: Long): File {
        check(cache.isDirectory || cache.mkdirs()) { "封面缓存目录无法创建" }
        val file = File(cache, "$key.bin"); val temp = File(cache, "${java.util.UUID.randomUUID()}.tmp")
        try {
            temp.writeBytes(bytes); currentCoroutineContext().ensureActive()
            synchronized(cacheLock) {
                check(temp.renameTo(file))
                File(cache, "$key.json").writeText(JSONObject().put("savedAt", System.currentTimeMillis()).put("ttl", ttl).toString())
                var size = cache.listFiles().orEmpty().sumOf { it.length() }
                cache.listFiles().orEmpty().filter { it.name.matches(Regex("[0-9a-f]{64}\\.(bin|json)")) && !it.name.startsWith(key) }.sortedBy { it.lastModified() }.forEach {
                    if (size > 64L * 1024 * 1024) { val length = it.length(); if (it.delete()) size -= length }
                }
            }
        } finally { temp.delete() }
        return file
    }
    companion object {
        private val gate = Mutex(); private var lastFinished = 0L; private val cacheLock = Any()
        internal fun checkedImageUrl(value: String, releaseId: String, archive: HttpUrl = "https://coverartarchive.org/".toHttpUrl()): HttpUrl = checkedArchiveUrl(value, releaseId, archive, metadata = false)
        internal fun checkedArchiveUrl(value: String, releaseId: String, archive: HttpUrl = "https://coverartarchive.org/".toHttpUrl(), metadata: Boolean): HttpUrl {
            require(validId(releaseId) && value.length <= 4000)
            var url = value.toHttpUrl(); require(url.username.isEmpty() && url.password.isEmpty() && url.fragment == null)
            val owned = archive.host == "127.0.0.1" && url.host == archive.host && url.port == archive.port && url.scheme == archive.scheme
            if (owned) return url
            require(url.host == "coverartarchive.org" || url.host == "archive.org" || url.host.endsWith(".archive.org")) { "封面地址不属于封面档案服务" }
            require(url.port == 80 && url.scheme == "http" || url.port == 443 && url.scheme == "https")
            if (url.scheme == "http") url = url.newBuilder().scheme("https").port(443).build()
            require(if (url.host == "coverartarchive.org") url.encodedPath.startsWith("/release/$releaseId/") || metadata && url.encodedPath == "/release/$releaseId"
                else Regex("(^|/)mbid-$releaseId(/|-)").containsMatchIn(url.encodedPath)) { "封面文件不属于所选发行版本" }
            return url
        }
        internal fun validId(value: String) = value.matches(Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}"))
        internal fun quoted(value: String) = "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
        internal fun contentDigest(bytes: ByteArray) = java.security.MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        internal fun parseReleases(bytes: ByteArray, offset: Int): ArtworkPage {
            val data = JSONObject(bytes.toString(Charsets.UTF_8)); val rows = data.getJSONArray("releases"); require(rows.length() <= 50)
            fun text(row: JSONObject, key: String) = if (row.isNull(key)) "" else row.optString(key).also { require(it.length <= 500 && it.none(Char::isISOControl)) }
            val releases = (0 until rows.length()).mapNotNull { index -> runCatching {
                val row = rows.getJSONObject(index); val id = row.getString("id"); require(validId(id))
                val title = text(row, "title"); require(title.isNotBlank())
                val credit = row.optJSONArray("artist-credit") ?: JSONArray(); require(credit.length() <= 50)
                val artist = (0 until credit.length()).joinToString("") { i -> val item = credit.getJSONObject(i); text(item, "name").ifBlank { item.optJSONObject("artist")?.let { text(it, "name") }.orEmpty() } + text(item, "joinphrase") }
                require(artist.length <= 1000)
                val group = row.optJSONObject("release-group") ?: JSONObject()
                val types = group.optJSONArray("secondary-types") ?: JSONArray(); require(types.length() <= 20)
                val version = (listOf(text(row, "disambiguation"), text(group, "primary-type")) + (0 until types.length()).map { types.getString(it).take(100) }).filter(String::isNotBlank).joinToString(" · ")
                ArtworkRelease(id, title, artist, text(row, "date"), text(row, "country"), text(row, "status"), version)
            }.getOrNull() }.distinctBy { it.id }
            require(rows.length() == 0 || releases.isNotEmpty()) { "发行候选数据无效" }
            val count = data.optInt("count", -1)
            return ArtworkPage(releases, if (count >= offset + releases.size) count else -1, offset)
        }
        internal fun parseFronts(bytes: ByteArray, releaseId: String): List<ArtworkFront> {
            val data = JSONObject(bytes.toString(Charsets.UTF_8)); val rows = data.getJSONArray("images"); require(rows.length() <= 200)
            data.optString("release").takeIf(String::isNotBlank)?.let {
                val link = it.toHttpUrl(); require(link.host == "musicbrainz.org" && link.encodedPath.trimEnd('/') == "/release/$releaseId") { "封面目录的发行身份不一致" }
            }
            return (0 until rows.length()).mapNotNull { index ->
                val row = rows.getJSONObject(index)
                if (row.opt("front") != true) null else {
                    val id = row.get("id").toString(); require(id.matches(Regex("[1-9][0-9]{0,29}")))
                    val thumbnails = row.optJSONObject("thumbnails")
                    val url = listOf("500", "large", "250", "small").firstNotNullOfOrNull { thumbnails?.optString(it)?.takeIf(String::isNotBlank) } ?: row.getString("image")
                    require(url.length <= 4000)
                    ArtworkFront(id, url, row.opt("approved") == true)
                }
            }.distinctBy { it.id }.sortedByDescending { it.approved }
        }
    }
}
