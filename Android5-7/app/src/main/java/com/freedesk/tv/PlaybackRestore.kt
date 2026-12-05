package com.freedesk.tv

import android.content.Context
import androidx.media3.common.MediaItem
import org.json.JSONObject

/** Stable playback identity persisted without duplicating stream URLs or request headers. */
data class PlaybackRestoreSnapshot(
    val domain: String,
    val mediaId: String,
    val sourceId: String,
    val sourceDigest: String,
    val lineIndex: Int,
    val lineName: String,
    val episodeIndex: Int,
    val episodeName: String,
    val position: Long,
    val savedAt: Long
) {
    fun json(): String = JSONObject().put("version", VERSION).put("domain", domain).put("mediaId", mediaId)
        .put("sourceId", sourceId).put("sourceDigest", sourceDigest).put("lineIndex", lineIndex)
        .put("lineName", lineName).put("episodeIndex", episodeIndex).put("episodeName", episodeName)
        .put("position", position.coerceAtLeast(0)).put("savedAt", savedAt).toString()

    fun episode(media: Media): Episode? {
        if (media.id != mediaId || media.sourceId != sourceId || media.domain != domain) return null
        val line = media.lines.getOrNull(lineIndex)?.takeIf { it.name == lineName } ?: return null
        return line.episodes.getOrNull(episodeIndex)?.takeIf { it.name == episodeName }
    }

    fun fresh(now: Long = System.currentTimeMillis()): Boolean = savedAt in (now - MAX_AGE_MS)..(now + CLOCK_SKEW_MS)

    companion object {
        const val MAX_AGE_MS = 30L * 24 * 60 * 60 * 1000
        private const val CLOCK_SKEW_MS = 5 * 60 * 1000
        private const val VERSION = 1

        fun from(media: Media, episode: Episode, lineName: String, position: Long, sourceDigest: String = "",
                 savedAt: Long = System.currentTimeMillis()): PlaybackRestoreSnapshot? {
            if (media.domain !in setOf("vod", "live")) return null
            val lineIndex = media.lines.indexOfFirst { it.name == lineName && episode in it.episodes }
            if (lineIndex < 0) return null
            val line = media.lines[lineIndex]
            val episodeIndex = line.episodes.indexOf(episode)
            if (episodeIndex < 0) return null
            return PlaybackRestoreSnapshot(media.domain, media.id, media.sourceId, sourceDigest, lineIndex, line.name,
                episodeIndex, episode.name, if (media.domain == "live") 0 else position.coerceAtLeast(0), savedAt)
        }

        fun from(json: String): PlaybackRestoreSnapshot = JSONObject(json).let { value ->
            require(value.optInt("version") == VERSION) { "不支持的播放恢复记录" }
            PlaybackRestoreSnapshot(
                value.getString("domain").also { require(it in setOf("vod", "live")) },
                value.getString("mediaId").also { require(it.isNotBlank() && it.length <= 256) },
                value.optString("sourceId").also { require(it.length <= 256) },
                value.optString("sourceDigest").also { require(it.length <= 256) },
                value.getInt("lineIndex").also { require(it in 0..10_000) },
                value.getString("lineName").also { require(it.length <= 512) },
                value.getInt("episodeIndex").also { require(it in 0..100_000) },
                value.getString("episodeName").also { require(it.length <= 512) },
                value.getLong("position").also { require(it >= 0) },
                value.getLong("savedAt").also { require(it > 0) }
            )
        }
    }
}

/** The last visible app route is separate from the playback identity and contains no URLs. */
data class PlaybackReturnRoute(
    val page: String,
    val sourceId: String,
    val sourceDigest: String,
    val category: String,
    val pageNumber: Int,
    val liveAnchor: String,
    val fullPlayer: Boolean
) {
    fun json(): String = JSONObject().put("page", page).put("sourceId", sourceId).put("sourceDigest", sourceDigest)
        .put("category", category).put("pageNumber", pageNumber.coerceAtLeast(1))
        .put("liveAnchor", liveAnchor).put("fullPlayer", fullPlayer).toString()

    companion object {
        private val PAGES = setOf("首页", "影视", "直播", "我的", "搜索", "音乐", "YouTube", "来源", "设置")
        fun from(json: String): PlaybackReturnRoute = JSONObject(json).let { value ->
            PlaybackReturnRoute(value.getString("page").also { require(it in PAGES) },
                value.optString("sourceId").also { require(it.length <= 256) },
                value.optString("sourceDigest").also { require(it.length <= 256) },
                value.optString("category").also { require(it.length <= 512) },
                value.optInt("pageNumber", 1).coerceIn(1, 100_000),
                value.optString("liveAnchor").also { require(it.length <= 512) },
                value.optBoolean("fullPlayer"))
        }
    }
}

object PlaybackRestoreStore {
    private const val PREFS = "playback-restore"
    private const val SESSION = "session"
    private const val LAST_DOMAIN = "lastDomain"
    private const val CLEARED_AT = "clearedAt"
    private const val ROUTE = "route"
    private const val ROUTE_AT = "routeAt"
    private const val SESSION_AT = "sessionAt"
    private const val DOMAIN_AT = "domainAt"
    private val writeLock = Any()
    private val lastCapture = java.util.concurrent.atomic.AtomicLong()

    // Capture order belongs to the caller, even if the clock tick or disk write is shared.
    internal fun captureTime(): Long = lastCapture.updateAndGet { maxOf(System.currentTimeMillis(), it + 1) }

    fun snapshot(context: Context): PlaybackRestoreSnapshot? = runCatching {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(SESSION, null)?.let(PlaybackRestoreSnapshot::from)
    }.getOrNull()

    fun route(context: Context): PlaybackReturnRoute? = runCatching {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(ROUTE, null)?.let(PlaybackReturnRoute::from)
    }.getOrNull()

    fun lastDomain(context: Context): String = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(LAST_DOMAIN, "").orEmpty()

    fun saveSnapshot(context: Context, snapshot: PlaybackRestoreSnapshot): Boolean = synchronized(writeLock) {
        val preferences = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (snapshot.savedAt <= preferences.getLong(CLEARED_AT, 0) || snapshot.savedAt < preferences.getLong(DOMAIN_AT, 0)) return false
        preferences.edit().putString(SESSION, snapshot.json()).putLong(SESSION_AT, snapshot.savedAt)
            .putString(LAST_DOMAIN, snapshot.domain).putLong(DOMAIN_AT, snapshot.savedAt).commit()
    }

    fun saveLastDomain(context: Context, domain: String, savedAt: Long): Boolean = synchronized(writeLock) {
        val preferences = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (savedAt <= preferences.getLong(CLEARED_AT, 0) || savedAt < preferences.getLong(DOMAIN_AT, 0)) return false
        preferences.edit().putString(LAST_DOMAIN, domain).putLong(DOMAIN_AT, savedAt).commit()
    }

    fun saveRoute(context: Context, route: PlaybackReturnRoute) = saveRoute(context, route, captureTime())

    internal fun saveRoute(context: Context, route: PlaybackReturnRoute, savedAt: Long): Unit = synchronized(writeLock) {
        val preferences = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (savedAt <= preferences.getLong(CLEARED_AT, 0) || savedAt < preferences.getLong(ROUTE_AT, 0)) return
        preferences.edit().putString(ROUTE, route.json()).putLong(ROUTE_AT, savedAt).apply()
    }

    fun clearSession(context: Context, now: Long): Boolean = synchronized(writeLock) {
        val preferences = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (now < preferences.getLong(CLEARED_AT, 0)) return true
        val edit = preferences.edit().putLong(CLEARED_AT, now)
        if (preferences.getLong(SESSION_AT, 0) <= now) edit.remove(SESSION).remove(SESSION_AT)
        if (preferences.getLong(ROUTE_AT, 0) <= now) edit.remove(ROUTE).remove(ROUTE_AT)
        if (preferences.getLong(DOMAIN_AT, 0) <= now) edit.putString(LAST_DOMAIN, "none").putLong(DOMAIN_AT, now)
        edit.commit()
    }
}

internal fun restoredPlaybackItem(media: Media, snapshot: PlaybackRestoreSnapshot, episode: Episode): MediaItem =
    playbackItem(media, episode, snapshot.lineName, queueId = "restored-${snapshot.mediaId}", restoredSession = true)
