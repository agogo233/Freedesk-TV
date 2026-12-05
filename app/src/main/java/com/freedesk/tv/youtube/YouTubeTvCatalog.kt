package com.freedesk.tv.youtube

import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.URI

/** Choose once from the submitted conditions. A failed page never changes protocol. */
@Suppress("UNUSED_PARAMETER")
internal fun youtubeSearchBackend(filter: YouTubeSearchFilter, signed: Boolean): String = when {
    filter.order == "relevance" && filter.days == 0 && filter.duration == "any" && !filter.live && !filter.hd && filter.after.isEmpty() -> "tv-typed-v1"
    youtubeWindowDateSearch(filter) -> "tv-window-v2"
    else -> "data-api-v1"
}

internal fun youtubeCatalogBackend(section: String, filter: YouTubeSearchFilter, signed: Boolean): String = when (section) {
    "搜索" -> youtubeSearchBackend(filter, signed)
    "播放列表" -> "tv-playlist-v1"
    "首页" -> "tv-home-v2"
    else -> "existing-v1"
}

// Fixed MediaServiceCore 40fec843 SearchFilterHelper type-only constants; no inferred combinations.
internal fun youtubeTvSearchBody(query: String, filter: YouTubeSearchFilter, continuation: String): JSONObject {
    require(query.trim().isNotEmpty() && query.length <= 200 && query.none(Char::isISOControl))
    require(filter.order == "relevance" && filter.days == 0 && filter.duration == "any" && !filter.live && !filter.hd && filter.after.isEmpty()) {
        "TV 原型仅支持类型与相关性筛选"
    }
    require(continuation.length <= 16384)
    if (continuation.isNotBlank()) return JSONObject().put("continuation", continuation)
    val params = when (filter.type) {
        "video" -> "EgIQAQ%3D%3D"
        "channel" -> "EgIQAg%3D%3D"
        "playlist" -> "EgIQAw%3D%3D"
        else -> throw IllegalArgumentException("未知 TV 搜索类型")
    }
    return JSONObject().put("query", query.trim()).put("params", params)
}

// BrowseApiHelper.getChannelQuery + BrowseService2.getChannelTV use the playlist's VL browse id.
internal fun youtubeTvPlaylistBody(id: String, cursor: String): JSONObject {
    require(youtubePlaylistId(id) == id && cursor.length <= 16384)
    return if (cursor.isBlank()) JSONObject().put("browseId", "VL$id") else JSONObject().put("continuation", cursor)
}

internal fun parseTvSearchCatalog(json: JSONObject, kind: String, checkActive: () -> Unit = {}): YouTubePage {
    require(kind in setOf("video", "channel", "playlist"))
    return TvCatalogReader(kind, playlist = false, checkActive = checkActive).read(json)
}

internal fun parseTvPlaylistCatalog(json: JSONObject, checkActive: () -> Unit = {}): YouTubePage = TvCatalogReader("video", playlist = true, checkActive = checkActive).read(json)

/** Prototype parser: only main result containers are traversed; a complete card is always a leaf. */
private class TvCatalogReader(private val kind: String, private val playlist: Boolean, private val checkActive: () -> Unit) {
    private val items = linkedMapOf<String, YouTubeItem>()
    private var visited = 0
    private var next = ""
    private var mismatchedKinds = 0
    private val wrappers = linkedMapOf(
        "videoRenderer" to "video", "gridVideoRenderer" to "video", "compactVideoRenderer" to "video",
        "pivotVideoRenderer" to "video", "playlistVideoRenderer" to "video",
        "channelRenderer" to "channel", "gridChannelRenderer" to "channel", "compactChannelRenderer" to "channel", "pivotChannelRenderer" to "channel",
        "playlistRenderer" to "playlist", "gridPlaylistRenderer" to "playlist", "compactPlaylistRenderer" to "playlist", "pivotPlaylistRenderer" to "playlist",
        "tileRenderer" to "tile", "lockupViewModel" to "lockup",
    )
    private val containers = listOf("sectionListRenderer", "itemSectionRenderer", "shelfRenderer", "horizontalListRenderer",
        "expandedShelfContentsRenderer", "gridRenderer", "playlistVideoListRenderer", "richGridRenderer", "richItemRenderer",
        "richSectionRenderer", "richShelfRenderer", "tvBrowseRenderer", "tvSurfaceContentRenderer", "content")

    fun read(json: JSONObject): YouTubePage {
        checkActive()
        json.optJSONObject("error")?.let { throw IOException("TV 目录服务返回错误（${it.optInt("code")}）") }
        val continuations = json.optJSONObject("continuationContents")
        if (continuations != null) {
            val names = if (playlist) listOf("playlistVideoListContinuation", "gridContinuation", "horizontalListContinuation", "itemSectionContinuation", "sectionListContinuation", "tvSurfaceContentContinuation")
                else listOf("horizontalListContinuation", "gridContinuation", "itemSectionContinuation", "sectionListContinuation", "tvSurfaceContentContinuation")
            val roots = names.mapNotNull { continuations.optJSONObject(it) }
            if (roots.size > 1) throw IOException("TV 目录存在多个续页主列表，无法确定目标")
            roots.singleOrNull()?.let { walk(it, 0) }
        } else if (json.has("contents")) walk(json.opt("contents"), 0)
        else {
            var main: JSONObject? = null
            for (name in listOf("onResponseReceivedActions", "onResponseReceivedCommands")) {
                val actions = json.optJSONArray(name) ?: continue
                if (actions.length() > 16) throw IOException("TV 目录续页操作超过处理上限")
                for (index in 0 until actions.length()) {
                    val action = actions.optJSONObject(index) ?: continue
                    for (wrapper in listOf("appendContinuationItemsAction", "reloadContinuationItemsCommand")) {
                        val candidate = action.optJSONObject(wrapper) ?: continue
                        if (main != null) throw IOException("TV 目录存在多个续页操作，无法确定主列表")
                        main = candidate
                    }
                }
            }
            main?.let { walk(it.optJSONArray("continuationItems"), 0) }
        }
        return YouTubePage(items.values.toList(), next, if (mismatchedKinds == 0) "" else "TV_MAIN_KIND_MISMATCH:$mismatchedKinds")
    }

    private fun cursor(value: String) {
        if (value.length > 16384) throw IOException("TV 目录续页超过处理上限")
        if (value.isBlank()) return
        if (next.isNotBlank() && next != value) throw IOException("TV 目录存在多个不同续页，无法确定主列表")
        next = value
    }

    private fun walk(value: Any?, depth: Int): Int {
        checkActive()
        if (value == null) return 0
        if (depth > 32 || ++visited > 10000) throw IOException("TV 目录结构超过处理上限")
        if (value !is JSONObject && value !is JSONArray) return 0
        if (value is JSONArray) {
            var matches = 0
            val cursorItems = mutableListOf<String>()
            for (index in 0 until value.length()) {
                val entry = value.opt(index)
                val continuation = (entry as? JSONObject)?.optJSONObject("continuationItemRenderer")
                if (continuation != null) {
                    if (depth + 1 > 32 || ++visited > 10000) throw IOException("TV 目录结构超过处理上限")
                    val token = continuation.optJSONObject("continuationEndpoint")?.optJSONObject("continuationCommand")?.optString("token").orEmpty()
                    if (token.length > 16384) throw IOException("TV 目录续页超过处理上限")
                    cursorItems += token
                } else matches += walk(entry, depth + 1)
            }
            if (matches > 0) cursorItems.forEach(::cursor)
            return matches
        }
        value as JSONObject
        for ((wrapper, type) in wrappers) value.optJSONObject(wrapper)?.let { return card(it, type) }
        // Never visit the secondary search column or the metadata/preview column of a playlist.
        value.optJSONObject("twoColumnSearchResultsRenderer")?.let { return walk(it.optJSONObject("primaryContents"), depth + 1) }
        value.optJSONObject("twoColumnRenderer")?.let { return walk(it.optJSONObject("rightColumn"), depth + 1) }
        for (name in listOf("twoColumnBrowseResultsRenderer", "singleColumnBrowseResultsRenderer")) value.optJSONObject(name)?.let { browse ->
            val tabs = browse.optJSONArray("tabs") ?: return 0
            val records = (0 until tabs.length().coerceAtMost(16)).mapNotNull { tabs.optJSONObject(it)?.optJSONObject("tabRenderer") }
            return walk((records.firstOrNull { it.optBoolean("selected") } ?: records.firstOrNull())?.optJSONObject("content"), depth + 1)
        }
        var matches = 0
        // Only these fields carry main cards. Do not recurse through arbitrary endpoint/menu keys.
        for (name in containers) matches += walk(value.opt(name), depth + 1)
        for (name in listOf("items", "contents", "continuationItems")) matches += walk(value.optJSONArray(name), depth + 1)
        if (matches > 0) {
            val tokens = value.optJSONArray("continuations")
            if (tokens != null && tokens.length() > 16) throw IOException("TV 目录续页数量超过处理上限")
            if (tokens != null) for (index in 0 until tokens.length()) {
                val entry = tokens.optJSONObject(index) ?: continue
                cursor(entry.optJSONObject("nextContinuationData")?.optString("continuation").orEmpty())
            }
        }
        return matches
    }

    private fun text(value: Any?): String = when (value) {
        is String -> value.take(1000)
        is JSONObject -> (value.opt("simpleText") as? String ?: value.opt("content") as? String).orEmpty().ifBlank {
            val runs = value.optJSONArray("runs") ?: return@ifBlank ""
            (0 until runs.length().coerceAtMost(20)).joinToString("") { (runs.optJSONObject(it)?.opt("text") as? String).orEmpty().take(300) }
        }.take(1000)
        else -> ""
    }

    private fun tileMetadata(record: JSONObject): List<JSONObject> = buildList {
        record.optJSONObject("metadata")?.optJSONObject("tileMetadataRenderer")?.let(::add)
        val overlays = record.optJSONObject("header")?.optJSONObject("tileHeaderRenderer")?.optJSONArray("thumbnailOverlays")
        if (overlays != null) for (index in 0 until overlays.length().coerceAtMost(8)) {
            overlays.optJSONObject(index)?.optJSONObject("tileMetadataRenderer")?.let(::add)
        }
    }

    // MediaServiceCore 40fec843 combines these generic labels; their positions do not identify author/date/views.
    private fun metadataText(tiles: List<JSONObject>, lockup: JSONObject?): String {
        val labels = linkedSetOf<String>()
        var length = 0
        fun add(value: Any?) {
            if (length >= 400) return
            val label = text(value).filterNot { it.isISOControl() || Character.getType(it) == Character.FORMAT.toInt() }.trim().take(400)
            if (label.isNotEmpty() && labels.add(label)) length += label.length + if (labels.size > 1) 3 else 0
        }
        for (tile in tiles) {
            val lines = tile.optJSONArray("lines") ?: continue
            for (lineIndex in 0 until lines.length().coerceAtMost(8)) {
                val entries = lines.optJSONObject(lineIndex)?.optJSONObject("lineRenderer")?.optJSONArray("items") ?: continue
                for (index in 0 until entries.length().coerceAtMost(16)) add(entries.optJSONObject(index)?.optJSONObject("lineItemRenderer")?.opt("text"))
            }
        }
        val rows = lockup?.optJSONObject("metadata")?.optJSONObject("contentMetadataViewModel")?.optJSONArray("metadataRows")
        if (rows != null) for (rowIndex in 0 until rows.length().coerceAtMost(8)) {
            val parts = rows.optJSONObject(rowIndex)?.optJSONArray("metadataParts") ?: continue
            for (index in 0 until parts.length().coerceAtMost(16)) add(parts.optJSONObject(index)?.opt("text"))
        }
        return labels.joinToString(" · ").take(400)
    }

    private fun endpoint(record: JSONObject): JSONObject? = record.optJSONObject("onSelectCommand") ?: record.optJSONObject("navigationEndpoint")
        ?: record.optJSONObject("rendererContext")?.optJSONObject("commandContext")?.optJSONObject("onTap")?.optJSONObject("innertubeCommand")

    private fun card(record: JSONObject, wrapperType: String): Int {
        val music = wrapperType == "lockup" && record.optString("contentType") == "LOCKUP_CONTENT_TYPE_MUSIC"
        val type = if (music) "video" else if (wrapperType in setOf("tile", "lockup")) when (record.optString("contentType")) {
            "TILE_CONTENT_TYPE_VIDEO", "LOCKUP_CONTENT_TYPE_VIDEO" -> "video"
            "TILE_CONTENT_TYPE_CHANNEL", "LOCKUP_CONTENT_TYPE_CHANNEL" -> "channel"
            "TILE_CONTENT_TYPE_PLAYLIST", "LOCKUP_CONTENT_TYPE_PLAYLIST" -> "playlist"
            else -> "unknown"
        } else wrapperType
        if (type != kind) {
            if (type in setOf("video", "channel", "playlist")) mismatchedKinds++
            return 0
        }
        // A MUSIC contentId can describe a track/collection. Only its explicit watch command identifies a video.
        val command = if (music) record.optJSONObject("rendererContext")?.optJSONObject("commandContext")
            ?.optJSONObject("onTap")?.optJSONObject("innertubeCommand") else endpoint(record)
        val browse = command?.optJSONObject("browseEndpoint")?.optString("browseId").orEmpty()
        val id = when (type) {
            "video" -> if (music) command?.optJSONObject("watchEndpoint")?.optString("videoId").orEmpty()
                else record.optString("videoId").ifBlank { command?.optJSONObject("watchEndpoint")?.optString("videoId").orEmpty() }.ifBlank { record.optString("contentId") }
            "channel" -> record.optString("channelId").ifBlank { browse }.ifBlank { record.optString("contentId") }
            else -> record.optString("playlistId").ifBlank { command?.optJSONObject("watchEndpoint")?.optString("playlistId").orEmpty() }
                .ifBlank { command?.optJSONObject("watchPlaylistEndpoint")?.optString("playlistId").orEmpty() }
                .ifBlank { if (browse.startsWith("VL")) browse.removePrefix("VL") else "" }.ifBlank { record.optString("contentId") }
        }
        val valid = when (type) {
            "video" -> isYouTubeVideoId(id)
            "channel" -> youtubeChannelIdPattern.matches(id)
            else -> youtubePlaylistId(id) == id
        }
        if (!valid) return 0
        val metadata = record.optJSONObject("metadata")
        val tiles = tileMetadata(record)
        val title = text(record.opt("title")).ifBlank { text(metadata?.optJSONObject("tileMetadataRenderer")?.opt("title")) }
            .ifBlank { text(metadata?.optJSONObject("lockupMetadataViewModel")?.opt("title")) }
            .ifBlank { tiles.firstNotNullOfOrNull { text(it.opt("title")).takeIf(String::isNotBlank) }.orEmpty() }
        if (title.isBlank()) return 0
        val thumbnail = record.optJSONObject("thumbnail")?.optJSONArray("thumbnails")
            ?: record.optJSONObject("header")?.optJSONObject("tileHeaderRenderer")?.optJSONObject("thumbnail")?.optJSONArray("thumbnails")
            ?: record.optJSONObject("contentImage")?.optJSONObject("thumbnailViewModel")?.optJSONObject("image")?.optJSONArray("sources")
            ?: record.optJSONObject("contentImage")?.optJSONObject("collectionThumbnailViewModel")?.optJSONObject("primaryThumbnail")
                ?.optJSONObject("thumbnailViewModel")?.optJSONObject("image")?.optJSONArray("sources")
        val image = thumbnail?.let { it.optJSONObject((it.length() - 1).coerceAtLeast(0))?.optString("url") }.orEmpty()
        val safeImage = image.takeIf { it.length <= 1000 && runCatching { URI(it).let { uri -> uri.scheme == "https" && uri.host != null && uri.userInfo == null && uri.port in listOf(-1, 443) } }.getOrDefault(false) }.orEmpty()
        val owner = record.optJSONObject("shortBylineText") ?: record.optJSONObject("longBylineText") ?: record.optJSONObject("ownerText")
        val ownerId = owner?.optJSONArray("runs")?.optJSONObject(0)?.optJSONObject("navigationEndpoint")?.optJSONObject("browseEndpoint")?.optString("browseId").orEmpty()
        if (id !in items && items.size == 150) throw IOException("TV 目录条目超过处理上限")
        items.putIfAbsent(id, YouTubeItem(id, title.take(300), text(owner).take(200), if (type == "channel") id else ownerId.takeIf(youtubeChannelIdPattern::matches).orEmpty(),
            safeImage, type, text(record.opt("descriptionSnippet")).take(1000), text(record.opt("publishedTimeText")).take(120),
            text(record.opt("videoCountText")).ifBlank { text(record.opt("viewCountText")) }.take(120),
            metadataText = metadataText(tiles, metadata?.optJSONObject("lockupMetadataViewModel"))))
        return 1
    }
}
