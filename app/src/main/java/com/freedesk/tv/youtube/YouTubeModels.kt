package com.freedesk.tv.youtube

import org.json.JSONObject
import org.jsoup.parser.Parser
import java.net.URI

internal data class YouTubeItem(
    val id: String,
    val title: String,
    val channel: String = "",
    val channelId: String = "",
    val thumbnail: String = "",
    val kind: String = "video",
    val description: String = "",
    val published: String = "",
    val views: String = "",
    val publishedAt: String = "",
    val metadataText: String = "",
)

internal data class YouTubePage(val items: List<YouTubeItem>, val next: String, val notice: String = "")

/** A repeatable catalog request snapshot. It deliberately contains no API credential. */
internal data class YouTubePageRequest(
    val section: String,
    val owner: String,
    val query: String,
    val token: String,
    val append: Boolean,
)

internal fun snapshotYouTubePageRequest(
    section: String,
    owner: String,
    query: String,
    nextToken: String,
    append: Boolean,
) = YouTubePageRequest(section, owner, query.trim(), if (append) nextToken else "", append)

private val youtubeCatalogId = Regex("[A-Za-z0-9_-]{1,100}")
internal val youtubeChannelIdPattern = Regex("UC[A-Za-z0-9_-]{22}")

internal fun isYouTubeVideoId(value: String): Boolean = value.length == 11 && value.all { char ->
    char in 'A'..'Z' || char in 'a'..'z' || char in '0'..'9' || char == '_' || char == '-'
}

internal fun youtubeVideoId(input: String): String? {
    val value = input.trim()
    if (isYouTubeVideoId(value)) return value
    return runCatching {
        val uri = URI(value)
        if (uri.scheme != "https" || uri.userInfo != null || uri.port !in listOf(-1, 443)) return null
        val host = uri.host?.lowercase() ?: return null
        val id = if (host == "youtu.be") uri.path.trim('/').takeIf { '/' !in it }
        else if (host in listOf("youtube.com", "www.youtube.com", "m.youtube.com", "www.youtube-nocookie.com")) {
            if (uri.path == "/watch") uri.rawQuery.orEmpty().split('&').firstOrNull { it.startsWith("v=") }?.substringAfter('=')
            else uri.path.split('/').takeIf { it.size == 3 && it[1] in listOf("embed", "shorts", "live") }?.get(2)
        } else null
        id?.takeIf(::isYouTubeVideoId)
    }.getOrNull()
}

internal fun parseYouTubePage(json: JSONObject, section: String): YouTubePage {
    val rows = json.optJSONArray("items") ?: return YouTubePage(emptyList(), "")
    val items = (0 until rows.length()).mapNotNull { index ->
        val row = rows.optJSONObject(index) ?: return@mapNotNull null
        val snippet = row.optJSONObject("snippet") ?: return@mapNotNull null
        val resource = row.optJSONObject("id")
        val kind = resource?.optString("kind")?.substringAfter('#') ?: if (section == "playlists") "playlist" else "video"
        val id = when {
            section == "playlistItems" -> snippet.optJSONObject("resourceId")?.optString("videoId")
            resource != null -> resource.optString(if (kind == "channel") "channelId" else if (kind == "playlist") "playlistId" else "videoId")
            else -> row.optString("id")
        }.orEmpty()
        if (!youtubeCatalogId.matches(id) || (kind == "video" && !isYouTubeVideoId(id))) return@mapNotNull null
        val thumbs = snippet.optJSONObject("thumbnails")
        val image = (thumbs?.optJSONObject("medium") ?: thumbs?.optJSONObject("default"))?.optString("url").orEmpty()
        YouTubeItem(id, Parser.unescapeEntities(snippet.optString("title"), false).take(300),
            snippet.optString("channelTitle").take(200), snippet.optString("channelId").take(100),
            image.takeIf { it.startsWith("https://") }.orEmpty(), kind, snippet.optString("description").take(3000),
            published = snippet.optString("publishedAt").take(10), publishedAt = snippet.optString("publishedAt").take(100))
    }.distinctBy { it.kind + ":" + it.id }
    return YouTubePage(items, json.optString("nextPageToken").take(1024))
}
