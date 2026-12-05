package com.freedesk.tv.youtube

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.CompletableFuture
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Separate preferences and key alias: neither source import nor diagnostics export owns this state. */
internal class YouTubeSettings(context: Context, storageName: String = "youtube") {
    init { require(storageName.matches(Regex("[a-z0-9-]{1,80}"))) }
    private class StorageWrites(val snapshots: SnapshotWriteQueue) {
        // While commit() is blocked, preference readers still see the last confirmed value.
        var hdrBeforeWrite: Boolean? = null
        var channelsBeforeWrite: String? = null
    }
    companion object {
        private val channelPreferenceId = Regex("UC[A-Za-z0-9_-]{22}")
        private const val CHANNEL_PLAYBACK = "channelPlayback"
        private val snapshotExecutor = java.util.concurrent.Executors.newSingleThreadExecutor { task ->
            Thread(task, "youtube-snapshots").apply { isDaemon = true }
        }
        private val snapshotWriters = java.util.concurrent.ConcurrentHashMap<String, StorageWrites>()
        private fun writer(context: Context, name: String) = snapshotWriters.getOrPut(context.packageName + ":" + name) {
            StorageWrites(SnapshotWriteQueue(snapshotExecutor))
        }
        fun clearProfile(context: Context, storageName: String) {
            require(storageName.matches(Regex("[a-z0-9-]{1,80}")))
            writer(context, storageName).snapshots.retire {
                check(context.getSharedPreferences(storageName, Context.MODE_PRIVATE).edit().clear().commit())
            }.get()
            KeyStore.getInstance("AndroidKeyStore").apply { load(null); val alias = "freedesk-$storageName-data-api"; if (containsAlias(alias)) deleteEntry(alias) }
        }
    }
    private val prefs = context.getSharedPreferences(storageName, Context.MODE_PRIVATE)
    private val writes = writer(context, storageName)
    private val snapshots = writes.snapshots
    private val routeEncoder = YouTubeRouteEncoder()
    private fun observeSnapshot(result: java.util.concurrent.CompletableFuture<SnapshotWriteQueue.Result>) = result.also {
        it.whenComplete { _, failure ->
            if (failure != null) android.util.Log.w("FreedeskSnapshot", "Local checkpoint was not persisted")
        }
    }
    /** Called on IO by exit/verification paths; never wait on the Player application thread. */
    fun awaitSnapshots() { snapshots.flush().get() }
    private val alias = "freedesk-$storageName-data-api"
    private fun key(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        return store.getKey(alias, null) as? SecretKey ?: KeyGenerator.getInstance("AES", "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
        }.generateKey()
    }
    fun apiKey(): String {
        val encoded = prefs.getString("apiKey", null) ?: return ""
        val bytes = Base64.decode(encoded, Base64.NO_WRAP)
        require(bytes.size > 12) { "YouTube 配置已损坏，请重新录入" }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, bytes.copyOfRange(0, 12))) }
        return String(cipher.doFinal(bytes.copyOfRange(12, bytes.size)), Charsets.UTF_8)
    }
    fun saveApiKey(value: String) {
        val clean = value.trim()
        require(clean.matches(Regex("[A-Za-z0-9_-]{20,200}"))) { "密钥格式无效" }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, key()) }
        check(prefs.edit().putString("apiKey", Base64.encodeToString(cipher.iv + cipher.doFinal(clean.toByteArray(Charsets.UTF_8)), Base64.NO_WRAP)).commit()) { "配置保存失败" }
    }
    fun clearApiKey() { check(prefs.edit().remove("apiKey").commit()); KeyStore.getInstance("AndroidKeyStore").apply { load(null); if (containsAlias(alias)) deleteEntry(alias) } }
    fun history(): List<YouTubeItem> = runCatching {
        val array = JSONArray(prefs.getString("history", "[]"))
        (0 until array.length().coerceAtMost(100)).mapNotNull { index ->
            val row = array.optJSONObject(index) ?: return@mapNotNull null
            if (System.currentTimeMillis() - row.optLong("at", 0) > 30L * 24 * 60 * 60 * 1000) null
            else youtubeVideoId(row.optString("id"))?.let { YouTubeItem(it, row.optString("title").take(300), row.optString("channel").take(200), row.optString("channelId"), row.optString("thumbnail").takeIf { it.startsWith("https://") }.orEmpty(),
                description = row.optString("description").take(1000), published = row.optString("published").take(120), views = row.optString("views").take(120), publishedAt = row.optString("publishedAt").take(100), metadataText = row.optString("metadataText").take(400)) }
        }
    }.getOrDefault(emptyList())
    suspend fun readHistory(): List<YouTubeItem> = withContext(Dispatchers.IO) {
        snapshots.barrier().get()
        history()
    }
    fun enqueueHistory(item: YouTubeItem): java.util.concurrent.CompletableFuture<SnapshotWriteQueue.Result> {
        val watchedAt = System.currentTimeMillis()
        return observeSnapshot(snapshots.writeBarrier("history") { writeHistory(item, watchedAt) })
    }
    private fun writeHistory(item: YouTubeItem, now: Long) {
        val old = runCatching { JSONArray(prefs.getString("history", "[]")) }.getOrDefault(JSONArray())
        val rows = JSONArray().put(JSONObject().put("id", item.id).put("title", item.title).put("channel", item.channel)
            .put("channelId", item.channelId).put("thumbnail", item.thumbnail).put("at", now)
            .put("published", item.published).put("publishedAt", item.publishedAt).put("views", item.views).put("description", item.description).put("metadataText", item.metadataText.take(400)))
        for (index in 0 until old.length().coerceAtMost(100)) {
            val row = old.optJSONObject(index) ?: continue
            // Preserve each metadata timestamp; watching another video must not extend stale entries.
            if (rows.length() < 100 && row.optString("id") != item.id && now - row.optLong("at") <= 30L * 24 * 60 * 60 * 1000) rows.put(row)
        }
        check(prefs.edit().putString("history", rows.toString()).commit())
    }
    fun clearHistory() { snapshots.writeBarrier("history", clearsPrefix = "position:") {
        check(prefs.edit().remove("history").remove("positions").remove("lastVideo").commit())
    }.get() }
    fun resumePosition(id: String): Long = runCatching {
        val row = JSONObject(prefs.getString("positions", "{}")).optJSONObject(id) ?: return@runCatching 0L
        if (System.currentTimeMillis() - row.optLong("at") !in 0..2_592_000_000L) 0L else row.optLong("position").coerceAtLeast(0)
    }.getOrDefault(0L)
    fun savePosition(id: String, position: Long, duration: Long) {
        snapshots.writeBarrier("position:$id") { writePosition(id, position, duration) }.get()
    }
    fun enqueuePosition(id: String, position: Long, duration: Long) = observeSnapshot(
        snapshots.submit("position:$id") { writePosition(id, position, duration) })
    fun enqueuePlayerExit(id: String, position: Long, duration: Long) = observeSnapshot(
        snapshots.writeBarrier("position:$id") {
            val edit = prefs.edit()
            if (youtubeVideoId(id) == id && duration > 0) edit.putString("positions", encodePosition(id, position, duration))
            if (lastVideo() == id) edit.remove("lastVideo")
            check(edit.commit())
        })
    private fun writePosition(id: String, position: Long, duration: Long) {
        if (youtubeVideoId(id) != id || duration <= 0) return
        check(prefs.edit().putString("positions", encodePosition(id, position, duration)).commit())
    }
    private fun encodePosition(id: String, position: Long, duration: Long): String {
        val now = System.currentTimeMillis()
        val rows = runCatching { JSONObject(prefs.getString("positions", "{}")) }.getOrDefault(JSONObject())
        rows.keys().asSequence().toList().filter { now - (rows.optJSONObject(it)?.optLong("at") ?: 0) !in 0..2_592_000_000L }.forEach(rows::remove)
        if (position < 5000 || duration - position < 10_000) rows.remove(id)
        else rows.put(id, JSONObject().put("position", position.coerceAtMost(duration)).put("at", now))
        while (rows.length() > 100) rows.remove(rows.keys().asSequence().minByOrNull { rows.optJSONObject(it)?.optLong("at") ?: 0 } ?: break)
        return rows.toString()
    }
    fun lastVideo(): String = prefs.getString("lastVideo", "").orEmpty().takeIf { youtubeVideoId(it) == it }.orEmpty()
    fun searchHistoryEnabled(): Boolean = prefs.getBoolean("searchHistoryEnabled", true)
    fun saveSearchHistoryEnabled(value: Boolean) { prefs.edit().putBoolean("searchHistoryEnabled", value).apply() }
    fun onlineSearchSuggestionsEnabled(): Boolean = prefs.getBoolean("onlineSearchSuggestionsEnabled", false)
    fun saveOnlineSearchSuggestionsEnabled(value: Boolean) { prefs.edit().putBoolean("onlineSearchSuggestionsEnabled", value).apply() }
    fun searchHistory(): List<String> = runCatching { val rows = JSONArray(prefs.getString("searchHistory", "[]"));
        (0 until rows.length().coerceAtMost(30)).map { rows.optString(it).take(200) }.filter { it.isNotBlank() }.distinct() }.getOrDefault(emptyList())
    // Search UI reads the new value immediately; only persistence is asynchronous.
    fun rememberSearch(query: String) { if (searchHistoryEnabled() && query.isNotBlank()) prefs.edit().putString("searchHistory", JSONArray(youtubeSearchHistory(searchHistory(), query)).toString()).apply() }
    fun removeSearch(query: String) { prefs.edit().putString("searchHistory", JSONArray(searchHistory().filter { it != query }).toString()).apply() }
    fun clearSearchHistory() { prefs.edit().remove("searchHistory").apply() }
    fun route(): YouTubeRouteState = YouTubeRouteState.decode(prefs.getString("catalogRoute", "{}").orEmpty())
    fun saveRoute(route: YouTubeRouteState): Boolean = runCatching {
        snapshots.writeBarrier("route") { persistRoute(route) }.get()
    }.isSuccess
    fun enqueueRoute(route: YouTubeRouteState): java.util.concurrent.CompletableFuture<SnapshotWriteQueue.Result> {
        val snapshot = route.copy(items = route.items.toList(), playlistParentItems = route.playlistParentItems.toList())
        return observeSnapshot(snapshots.submit("route") { persistRoute(snapshot) })
    }
    private fun persistRoute(route: YouTubeRouteState) {
        check(prefs.edit().putString("catalogRoute", routeEncoder.encode(route)).commit())
    }
    fun enqueueClearRoute() = observeSnapshot(snapshots.writeBarrier("route") {
        check(prefs.edit().remove("catalogRoute").commit())
        routeEncoder.clear()
    })
    fun clearRoute() { enqueueClearRoute().get() }
    fun enqueueLastVideo(id: String) = observeSnapshot(snapshots.submit("lastVideo") {
        check(prefs.edit().putString("lastVideo", id.takeIf { youtubeVideoId(it) == it }.orEmpty()).commit())
    })
    fun saveLastVideo(id: String) { enqueueLastVideo(id).get() }
    fun queue(): List<YouTubeItem> = runCatching {
        val rows = JSONArray(prefs.getString("queue", "[]"))
        (0 until rows.length().coerceAtMost(100)).mapNotNull { index -> rows.optJSONObject(index)?.let { row ->
            youtubeVideoId(row.optString("id"))?.let { YouTubeItem(it, row.optString("title").take(300), row.optString("channel").take(200), "", "") }
        } }.distinctBy { it.id }
    }.getOrDefault(emptyList())
    fun queueIsManual(): Boolean = prefs.getBoolean("queueIsManual", false)
    fun saveQueue(items: List<YouTubeItem>, manual: Boolean = queueIsManual()) {
        val snapshot = items.toList()
        snapshots.writeBarrier("queue") { writeQueue(snapshot, manual) }.get()
    }
    fun enqueueQueue(items: List<YouTubeItem>, manual: Boolean): java.util.concurrent.CompletableFuture<SnapshotWriteQueue.Result> {
        val snapshot = items.toList()
        return observeSnapshot(snapshots.submit("queue") { writeQueue(snapshot, manual) })
    }
    private fun writeQueue(items: List<YouTubeItem>, manual: Boolean) {
        val rows = JSONArray()
        items.filter { youtubeVideoId(it.id) == it.id }.distinctBy { it.id }.take(100).forEach { rows.put(JSONObject().put("id", it.id).put("title", it.title.take(300)).put("channel", it.channel.take(200))) }
        check(prefs.edit().putString("queue", rows.toString()).putBoolean("queueIsManual", manual && rows.length() > 0).commit())
    }
    fun keepPlayed(): Boolean = prefs.getBoolean("queueKeepPlayed", true)
    fun saveKeepPlayed(value: Boolean) { prefs.edit().putBoolean("queueKeepPlayed", value).apply() }
    fun autoNext(): Boolean = prefs.getBoolean("autoNext", false)
    fun saveAutoNext(value: Boolean) { prefs.edit().putBoolean("autoNext", value).apply() }
    fun queueMode(): String = prefs.getString("queueMode", "next").takeIf { it in listOf("next", "loop", "reverse", "random", "exit") } ?: "next"
    fun saveQueueMode(value: String) { require(value in listOf("next", "loop", "reverse", "random", "exit")); prefs.edit().putString("queueMode", value).apply() }
    fun seekSeconds(): Int = prefs.getInt("seekSeconds", 10).takeIf { it in listOf(5, 10, 15, 30, 60) } ?: 10
    fun saveSeekSeconds(value: Int) { require(value in listOf(5, 10, 15, 30, 60)); prefs.edit().putInt("seekSeconds", value).apply() }
    fun hideSeconds(): Int = prefs.getInt("hideSeconds", 4).takeIf { it in listOf(0, 3, 4, 5, 10) } ?: 4
    fun saveHideSeconds(value: Int) { require(value in listOf(0, 3, 4, 5, 10)); prefs.edit().putInt("hideSeconds", value).apply() }
    fun subtitleSize(): Int = prefs.getInt("subtitleSize", 22).coerceIn(16, 40)
    fun saveSubtitleSize(value: Int) { require(value in 16..40); prefs.edit().putInt("subtitleSize", value).apply() }
    fun compactControls(): Boolean = prefs.getBoolean("compactControls", false)
    fun saveCompactControls(value: Boolean) { prefs.edit().putBoolean("compactControls", value).apply() }
    fun subtitleStyle(): String = prefs.getString("subtitleStyle", "standard").takeIf { it in listOf("standard", "yellow", "outline") } ?: "standard"
    fun saveSubtitleStyle(value: String) { require(value in listOf("standard", "yellow", "outline")); prefs.edit().putString("subtitleStyle", value).apply() }
    fun subtitleBottom(): Int = prefs.getInt("subtitleBottom", 8).takeIf { it in listOf(8, 18, 28) } ?: 8
    fun saveSubtitleBottom(value: Int) { require(value in listOf(8, 18, 28)); prefs.edit().putInt("subtitleBottom", value).apply() }
    fun preferredHeight(): Int = prefs.getInt("playbackHeight", 0).coerceIn(0, 2160)
    fun savePreferredHeight(value: Int) { require(value in 0..2160); prefs.edit().putInt("playbackHeight", value).apply() }
    fun hdmiHdrCompatibilityEnabled(): Boolean = synchronized(writes) {
        writes.hdrBeforeWrite ?: prefs.getBoolean("hdmiHdrCompatibilityEnabled", false)
    }
    fun enqueueToggleHdmiHdrCompatibility() = enqueueHdmiHdrCompatibility { !it }
    @androidx.annotation.WorkerThread
    fun saveHdmiHdrCompatibilityEnabled(value: Boolean): Boolean =
        runCatching { enqueueHdmiHdrCompatibility { value }.get() }.isSuccess
    private fun enqueueHdmiHdrCompatibility(change: (Boolean) -> Boolean) = snapshots.barrier {
        val key = "hdmiHdrCompatibilityEnabled"
        val previous = prefs.getBoolean(key, false)
        val present = prefs.contains(key)
        synchronized(writes) { writes.hdrBeforeWrite = previous }
        try {
            commitPlaybackPreference(prefs.edit().putBoolean(key, change(previous))) {
                if (present) putBoolean(key, previous) else remove(key)
            }
        } finally {
            synchronized(writes) { writes.hdrBeforeWrite = null }
        }
    }
    fun preferredFormat(): String = prefs.getString("playbackFormat", "").orEmpty().take(100)
    fun savePreferredFormat(option: TvStreamOption) { prefs.edit().putString("playbackFormat", tvFormatPreference(option)).apply() }
    fun playbackSpeed(): Float = prefs.getFloat("playbackSpeed", 1f).takeIf { it in setOf(.5f, .75f, 1f, 1.25f, 1.5f, 2f) } ?: 1f
    fun savePlaybackSpeed(value: Float) { require(value in setOf(.5f, .75f, 1f, 1.25f, 1.5f, 2f)); prefs.edit().putFloat("playbackSpeed", value).apply() }
    fun aspect(): String = prefs.getString("playbackAspect", "fit").takeIf { it in setOf("fit", "fill", "zoom") } ?: "fit"
    fun saveAspect(value: String) { require(value in setOf("fit", "fill", "zoom")); prefs.edit().putString("playbackAspect", value).apply() }
    fun repeatVideo(): Boolean = prefs.getBoolean("playbackRepeat", false)
    fun saveRepeatVideo(value: Boolean) { prefs.edit().putBoolean("playbackRepeat", value).apply() }
    fun clearPreferredFormat() { prefs.edit().remove("playbackFormat").apply() }
    fun hasRoute(): Boolean = prefs.contains("catalogRoute")
    fun startSection(): String = prefs.getString("startSection", "首页").orEmpty().takeIf { it in setOf("首页", "音乐", "直播", "短视频", "订阅", "历史") } ?: "首页"
    fun saveStartSection(value: String) { require(value in setOf("首页", "音乐", "直播", "短视频", "订阅", "历史")); prefs.edit().putString("startSection", value).apply() }
    fun newestFirst(): Boolean = prefs.getBoolean("newestFirst", true)
    fun saveNewestFirst(value: Boolean) { prefs.edit().putBoolean("newestFirst", value).apply() }
    fun autoLoad(): Boolean = prefs.getBoolean("autoLoad", true)
    fun saveAutoLoad(value: Boolean) { prefs.edit().putBoolean("autoLoad", value).apply() }
    fun homeTopicIds(): List<String> {
        if (!prefs.contains("homeTopics")) return youtubeHomeTopics.map { it.id }
        return listOf("default") + prefs.getString("homeTopics", "").orEmpty().split(',').filter { it != "default" && youtubeHomeTopics.any { topic -> topic.id == it } }.distinct()
    }
    fun saveHomeTopicIds(ids: List<String>) { prefs.edit().putString("homeTopics", (listOf("default") + ids.filter { it != "default" && youtubeHomeTopics.any { topic -> topic.id == it } }).distinct().joinToString(",")).apply() }
    fun captionsEnabled(): Boolean = prefs.getBoolean("captionsEnabled", false)
    fun saveCaptionsEnabled(value: Boolean) { prefs.edit().putBoolean("captionsEnabled", value).apply() }
    fun allowAutomaticCaptions(): Boolean = prefs.getBoolean("automaticCaptions", true)
    fun saveAllowAutomaticCaptions(value: Boolean) { prefs.edit().putBoolean("automaticCaptions", value).apply() }
    private fun languages(key: String): List<String> = tvLanguageList(prefs.getString(key, "").orEmpty().split(','))
    fun captionLanguages(): List<String> = languages("captionLanguages")
    fun audioLanguages(): List<String> = languages("audioLanguages")
    fun saveCaptionLanguages(values: List<String>) { prefs.edit().putString("captionLanguages", tvLanguageList(values).joinToString(",")).apply() }
    fun saveAudioLanguages(values: List<String>) { prefs.edit().putString("audioLanguages", tvLanguageList(values).joinToString(",")).apply() }
    fun controlVisible(id: String): Boolean = id !in setOf("seek", "next") || prefs.getBoolean("control-$id", true)
    fun saveControlVisible(id: String, value: Boolean) { require(id in setOf("seek", "next")); prefs.edit().putBoolean("control-$id", value).apply() }
    fun resetControls() { prefs.edit().remove("control-seek").remove("control-next").remove("compactControls").remove("seekSeconds").remove("hideSeconds").apply() }
    private fun readChannelRows() = runCatching { prefs.getString(CHANNEL_PLAYBACK, null) }.getOrNull()
    private fun channelRows(raw: String) = runCatching { JSONObject(raw) }.getOrDefault(JSONObject())
    fun channelPreference(id: String): TvChannelPreference {
        if (!id.matches(channelPreferenceId)) return TvChannelPreference()
        val raw = synchronized(writes) { writes.channelsBeforeWrite ?: readChannelRows() ?: "{}" }
        return channelPreference(channelRows(raw), id)
    }
    private fun channelPreference(rows: JSONObject, id: String): TvChannelPreference {
        val row = rows.optJSONObject(id) ?: return TvChannelPreference()
        val speed = if (row.has("speed")) row.optDouble("speed").toFloat().takeIf { it in setOf(.5f, .75f, 1f, 1.25f, 1.5f, 2f) } else null
        return TvChannelPreference(speed, if (row.has("captions")) row.optBoolean("captions") else null,
            if (row.has("languages")) tvLanguageList(row.optString("languages").split(',')) else null)
    }
    @androidx.annotation.WorkerThread
    fun saveChannelPreference(id: String, value: TvChannelPreference) {
        val snapshot = value.copy(languages = value.languages?.toList())
        enqueueChannelPreference(id) { snapshot }.get()
    }
    fun enqueueChannelPreference(id: String, change: (TvChannelPreference) -> TvChannelPreference): CompletableFuture<SnapshotWriteQueue.Result> {
        require(id.matches(channelPreferenceId))
        return enqueueChannelRows { previous ->
            val rows = channelRows(previous ?: "{}")
            val value = change(channelPreference(rows, id))
            require(value.speed == null || value.speed in setOf(.5f, .75f, 1f, 1.25f, 1.5f, 2f))
            if (value == TvChannelPreference()) rows.remove(id) else {
                val row = JSONObject().put("at", System.currentTimeMillis())
                value.speed?.let { row.put("speed", it) }; value.captions?.let { row.put("captions", it) }
                value.languages?.let { row.put("languages", tvLanguageList(it).joinToString(",")) }; rows.put(id, row)
            }
            while (rows.length() > 100) rows.remove(rows.keys().asSequence().minByOrNull { rows.optJSONObject(it)?.optLong("at") ?: 0 } ?: break)
            rows.toString()
        }
    }
    fun enqueueClearChannelPreferences() = enqueueChannelRows { null }
    private fun enqueueChannelRows(change: (String?) -> String?) = snapshots.barrier {
        val previous = readChannelRows()
        val replacement = change(previous)
        synchronized(writes) { writes.channelsBeforeWrite = previous ?: "{}" }
        try {
            commitPlaybackPreference(prefs.edit().putString(CHANNEL_PLAYBACK, replacement)) { putString(CHANNEL_PLAYBACK, previous) }
        } finally {
            synchronized(writes) { writes.channelsBeforeWrite = null }
        }
    }
    private fun commitPlaybackPreference(editor: SharedPreferences.Editor, restore: SharedPreferences.Editor.() -> Unit) {
        if (editor.commit()) return
        val restored = prefs.edit().apply(restore).commit()
        throw IOException(if (restored) "本机资料保存失败，请重试" else "本机资料恢复未能保存，请重试")
    }
    fun playbackPreference(channel: String = "") = tvChannelPreference(TvPlaybackPreference(playbackSpeed(), captionsEnabled(), captionLanguages()), channelPreference(channel))
}
