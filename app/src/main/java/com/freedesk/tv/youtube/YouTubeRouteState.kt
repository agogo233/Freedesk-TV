package com.freedesk.tv.youtube

import org.json.JSONArray
import org.json.JSONObject

/** Local UI state only: no authorization, media URLs or continuation credentials. */
internal data class YouTubeRouteState(
    val section: String = "首页", val topic: String = "default", val query: String = "",
    val channel: String = "", val channelTitle: String = "", val parent: String = "首页",
    val subscriptionChannels: Boolean = false, val anchor: String = "", val items: List<YouTubeItem> = emptyList(),
    val musicTopic: String = "default", val liveTopic: String = "default", val musicFilter: YouTubeMusicFilter = YouTubeMusicFilter(),
    val searchFilter: YouTubeSearchFilter = YouTubeSearchFilter(),
    val playlist: String = "", val playlistTitle: String = "", val playlistParent: String = "搜索",
    val playlistParentAnchor: String = "", val playlistParentItems: List<YouTubeItem> = emptyList(),
    val dramaTopic: String = "全部", val dramaRegion: String = "不限", val dramaPlaylists: Boolean = false,
    val channelParentAnchor: String = "",
) {
    fun encode(): String = fields().put("items", routeRows(routeWindow(items, anchor)))
        .put("playlistParentItems", routeRows(routeWindow(playlistParentItems, playlistParentAnchor))).toString()

    internal fun fields(): JSONObject =
        JSONObject().put("dramaTopic", dramaTopic).put("dramaRegion", dramaRegion).put("dramaPlaylists", dramaPlaylists).put("section", section).put("topic", topic).put("query", query.take(200))
            .put("channel", channel).put("channelTitle", channelTitle.take(200)).put("parent", parent)
            .put("subscriptionChannels", subscriptionChannels).put("anchor", anchor.take(110))
            .put("musicTopic", musicTopic).put("liveTopic", liveTopic).put("musicDuration", musicFilter.duration)
            .put("musicDays", musicFilter.days).put("musicLanguage", musicFilter.language).put("musicAfter", musicFilter.after)
            .put("searchFilter", searchFilter.encode()).put("playlist", playlist).put("playlistTitle", playlistTitle.take(300))
            .put("playlistParent", playlistParent).put("playlistParentAnchor", playlistParentAnchor.take(110))
            .put("channelParentAnchor", channelParentAnchor.take(110))

    companion object {
        fun decode(value: String): YouTubeRouteState = runCatching {
            require(value.length <= 512 * 1024)
            val json = JSONObject(value)
            val sections = setOf("首页", "直播", "音乐", "短剧", "短视频", "订阅", "搜索", "历史", "账号", "频道", "播放列表")
            val section = json.optString("section").takeIf { it in sections } ?: "首页"
            val channel = json.optString("channel").takeIf { it.matches(Regex("UC[A-Za-z0-9_-]{22}")) }.orEmpty()
            val playlist = youtubePlaylistId(json.optString("playlist")).orEmpty()
            YouTubeRouteState(if (section == "频道" && channel.isBlank() || section == "播放列表" && playlist.isBlank()) "首页" else section,
                json.optString("topic").takeIf { t -> youtubeHomeTopics.any { it.id == t } } ?: "default",
                json.optString("query").take(200), channel, json.optString("channelTitle").take(200),
                json.optString("parent").takeIf { it in sections && it != "频道" && (it != "播放列表" || playlist.isNotBlank()) } ?: "首页",
                json.optBoolean("subscriptionChannels"), json.optString("anchor").take(110), routeItems(json.optJSONArray("items")),
                json.optString("musicTopic").takeIf { t -> youtubeMusicTopics.any { it.id == t } } ?: "default",
                json.optString("liveTopic").takeIf { t -> youtubeLiveTopics.any { it.id == t } } ?: "default",
                runCatching { YouTubeMusicFilter(json.optString("musicDuration", "any"), json.optInt("musicDays"), json.optString("musicLanguage"), json.optString("musicAfter")) }.getOrDefault(YouTubeMusicFilter()),
                YouTubeSearchFilter.decode(json.optString("searchFilter")), playlist, json.optString("playlistTitle").take(300),
                json.optString("playlistParent").takeIf { it in sections && it !in setOf("频道", "播放列表") } ?: "搜索",
                json.optString("playlistParentAnchor").take(110), routeItems(json.optJSONArray("playlistParentItems")),
                json.optString("dramaTopic").takeIf { it in youtubeDramaTopics } ?: "全部",
                json.optString("dramaRegion").takeIf { it in youtubeDramaRegions } ?: "不限", json.optBoolean("dramaPlaylists"),
                json.optString("channelParentAnchor").take(110))
        }.getOrDefault(YouTubeRouteState())
    }
}

/** One encoder per settings instance. It is used only on the snapshot writer. */
internal class YouTubeRouteEncoder {
    private class Window(val items: List<YouTubeItem>, val json: String)

    private var current: Window? = null
    private var parent: Window? = null

    fun encode(route: YouTubeRouteState): String {
        val currentWindow = encodeWindow(routeWindow(route.items, route.anchor), current).also { current = it }
        val parentWindow = encodeWindow(routeWindow(route.playlistParentItems, route.playlistParentAnchor), parent).also { parent = it }
        val fields = route.fields().toString()
        // Both array fragments come from JSONArray, with the same object shape as old snapshots.
        return buildString(fields.length + currentWindow.json.length + parentWindow.json.length + 40) {
            append(fields, 0, fields.lastIndex)
            append(",\"items\":")
            append(currentWindow.json)
            append(",\"playlistParentItems\":")
            append(parentWindow.json)
            append('}')
        }
    }

    fun clear() {
        current = null
        parent = null
    }

    private fun encodeWindow(items: List<YouTubeItem>, cached: Window?): Window =
        cached?.takeIf { it.items == items } ?: Window(items.toList(), routeRows(items).toString())
}

private fun routeWindow(items: List<YouTubeItem>, anchor: String): List<YouTubeItem> {
    if (items.size <= 100) return items
    val index = items.indexOfFirst { anchor.length == it.kind.length + it.id.length &&
        anchor.startsWith(it.kind) && anchor.endsWith(it.id) }.coerceAtLeast(0)
    val start = (index - 49).coerceIn(0, (items.size - 100).coerceAtLeast(0))
    return items.subList(start, start + 100)
}

private fun routeRows(items: List<YouTubeItem>): JSONArray {
    val rows = JSONArray()
    items.forEach { item -> rows.put(JSONObject().put("id", item.id).put("kind", item.kind)
        .put("title", item.title.take(300)).put("channel", item.channel.take(200)).put("channelId", item.channelId.take(100))
        .put("thumbnail", item.thumbnail.take(1000)).put("published", item.published.take(120))
        .put("publishedAt", item.publishedAt.take(100)).put("views", item.views.take(100)).put("metadataText", item.metadataText.take(400))) }
    return rows
}

private fun routeItems(array: JSONArray?): List<YouTubeItem> = (0 until (array?.length() ?: 0).coerceAtMost(100)).mapNotNull { i ->
    val row = array?.optJSONObject(i) ?: return@mapNotNull null
    val id = row.optString("id"); val kind = row.optString("kind")
    if (!(kind == "video" && youtubeVideoId(id) == id || kind == "channel" && id.matches(Regex("UC[A-Za-z0-9_-]{22}")) ||
            kind == "playlist" && youtubePlaylistId(id) == id)) return@mapNotNull null
    YouTubeItem(id, row.optString("title").take(300), row.optString("channel").take(200), row.optString("channelId").take(100),
        row.optString("thumbnail").take(1000).takeIf { it.startsWith("https://") }.orEmpty(), kind,
        published = row.optString("published").take(120), views = row.optString("views").take(100), publishedAt = row.optString("publishedAt").take(100),
        metadataText = row.optString("metadataText").take(400))
}.distinctBy { it.kind + it.id }
