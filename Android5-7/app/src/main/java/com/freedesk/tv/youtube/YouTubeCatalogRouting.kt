package com.freedesk.tv.youtube

import java.io.IOException

internal const val YOUTUBE_TV_CATALOG_CURSOR_MAX_LENGTH = 16512
private const val CATALOG_CURSOR_PREFIX = "tv-catalog-742:"

internal data class YouTubeCatalogCursor(val backend: String, val token: String)

/** Scope and protocol travel with a continuation; a browse cursor is never submitted to search. */
internal fun youtubeCatalogCursor(scope: String, cursor: String): YouTubeCatalogCursor? {
    require(scope.matches(Regex("[a-z][a-z0-9-]{0,49}")))
    if (cursor.isEmpty()) return null
    if (cursor.length > YOUTUBE_TV_CATALOG_CURSOR_MAX_LENGTH) throw IOException("目录续页超过处理上限")
    val prefix = "$CATALOG_CURSOR_PREFIX$scope:"
    if (!cursor.startsWith(prefix)) throw IOException("目录续页与当前分类不匹配，请刷新")
    val remainder = cursor.removePrefix(prefix)
    val split = remainder.indexOf(':')
    if (split < 0) throw IOException("目录续页格式已失效，请刷新")
    val backend = remainder.substring(0, split)
    val token = remainder.substring(split + 1)
    if (backend !in setOf("browse", "search", "discovery") || token.isBlank() || token.length > 16384 ||
        backend == "discovery" && token != "start")
        throw IOException("目录续页格式已失效，请刷新")
    return YouTubeCatalogCursor(backend, token)
}

internal fun youtubeCatalogCursor(scope: String, backend: String, token: String): String {
    require(scope.matches(Regex("[a-z][a-z0-9-]{0,49}")) && backend in setOf("browse", "search", "discovery"))
    if (backend == "discovery" && token != "start") throw IOException("目录发现阶段已失效，请刷新")
    if (token.isBlank()) return ""
    if (token.length > 16384) throw IOException("目录续页超过处理上限")
    return "$CATALOG_CURSOR_PREFIX$scope:$backend:$token"
}

/** A finite recommendation feed is followed by one explicit public discovery search, never invented rows. */
internal fun youtubeCatalogNextCursor(scope: String, backend: String, token: String): String {
    require(backend in setOf("browse", "search"))
    return if (backend == "browse" && token.isBlank()) youtubeCatalogCursor(scope, "discovery", "start")
    else youtubeCatalogCursor(scope, backend, token)
}

internal fun youtubeWindowDateSearch(filter: YouTubeSearchFilter): Boolean = filter.type == "video" && filter.order == "date" &&
    filter.days == 0 && filter.duration == "any" && !filter.live && !filter.hd && filter.after.isEmpty()

internal fun youtubeMusicBackend(topicId: String, filter: YouTubeMusicFilter): String {
    require(youtubeMusicTopics.any { it.id == topicId })
    return if (filter.active()) "data-api-v1" else if (topicId == "default") "tv-music-feed-v2" else "tv-music-search-v2"
}

internal fun youtubeLiveBackend(topicId: String): String {
    require(youtubeLiveTopics.any { it.id == topicId })
    return if (topicId == "default") "tv-live-feed-v1" else "data-api-v1"
}
