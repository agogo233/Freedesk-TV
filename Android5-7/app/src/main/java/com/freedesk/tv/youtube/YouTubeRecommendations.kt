package com.freedesk.tv.youtube

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject

internal fun youtubeRecommendationsBody(videoId: String, continuation: String): JSONObject {
    require(youtubeVideoId(videoId) == videoId && continuation.length <= 16384)
    return if (continuation.isBlank()) JSONObject().put("videoId", videoId)
    else JSONObject().put("continuation", continuation)
}

/** WatchNext pivot shelves only: metadata, autoplay, chats and menu previews are not recommendations. */
internal fun parseTvRecommendations(json: JSONObject, checkActive: () -> Unit = {}): YouTubePage {
    checkActive()
    json.optJSONObject("error")?.let { throw java.io.IOException("YouTube 推荐服务返回错误（${it.optInt("code")}）") }
    fun shelfPage(contents: JSONArray?): YouTubePage? {
        if (contents == null) return null
        require(contents.length() <= 64) { "YouTube 推荐分组超过处理上限" }
        val items = linkedMapOf<String, YouTubeItem>()
        var next = ""
        for (index in 0 until contents.length()) {
            checkActive()
            val shelf = contents.optJSONObject(index)?.optJSONObject("shelfRenderer") ?: continue
            if (shelf.optString("tvhtml5ShelfRendererType") == "TVHTML5_SHELF_RENDERER_TYPE_SHORTS") continue
            val page = parseTvSearchCatalog(JSONObject().put("contents", JSONObject().put("shelfRenderer", shelf)), "video", checkActive)
            page.items.forEach { if (items.size < 150) items.putIfAbsent(it.id, it) }
            if (next.isBlank() && page.items.isNotEmpty()) next = page.next
        }
        return if (items.isEmpty()) null else YouTubePage(items.values.toList(), next)
    }
    val continued = json.optJSONObject("continuationContents")
    if (continued != null) {
        val section = continued.optJSONObject("sectionListContinuation")
            ?: continued.optJSONObject("tvSurfaceContentContinuation")?.optJSONObject("content")?.optJSONObject("sectionListRenderer")
        if (section != null) {
            val page = shelfPage(section.optJSONArray("contents")) ?: return YouTubePage(emptyList(), "")
            if (page.next.isNotBlank()) return page
            val tokens = section.optJSONArray("continuations") ?: return page
            require(tokens.length() <= 16)
            val next = (0 until tokens.length()).mapNotNull {
                tokens.optJSONObject(it)?.optJSONObject("nextContinuationData")?.optString("continuation")?.takeIf(String::isNotBlank)
            }.distinct()
            require(next.size <= 1 && next.all { it.length <= 16384 }) { "推荐续页无法确定目标" }
            return page.copy(next = next.singleOrNull().orEmpty())
        }
        return parseTvSearchCatalog(json, "video", checkActive).copy(notice = "")
    }
    val contents = json.optJSONObject("contents")
    val pivot = contents?.optJSONObject("singleColumnWatchNextResults")?.optJSONObject("pivot")
    val shelves = (pivot?.optJSONObject("pivot") ?: pivot?.optJSONObject("sectionListRenderer"))?.optJSONArray("contents")
    shelfPage(shelves)?.let { return it }
    // The web two-column shape is equally explicit; never scan the entire WatchNext response.
    val secondary = contents?.optJSONObject("twoColumnWatchNextResults")?.optJSONObject("secondaryResults")?.optJSONObject("secondaryResults")
    if (secondary != null) return parseTvSearchCatalog(JSONObject().put("contents", secondary), "video", checkActive).copy(notice = "")
    if (json.has("onResponseReceivedActions") || json.has("onResponseReceivedCommands"))
        return parseTvSearchCatalog(json, "video", checkActive).copy(notice = "")
    return YouTubePage(emptyList(), "", "当前视频暂无相关推荐")
}

/** On-demand public metadata only. No stream preparation, history changes, or account writes. */
internal suspend fun loadYouTubeRecommendations(videoId: String, fetch: suspend (String) -> YouTubePage): List<YouTubeItem> {
    require(youtubeVideoId(videoId) == videoId)
    val rows = linkedMapOf<String, YouTubeItem>(); val seen = mutableSetOf<String>()
    var cursor = ""
    val completed = withTimeoutOrNull(20_000) {
        repeat(10) {
            if (!seen.add(cursor)) return@withTimeoutOrNull
            val page = try { fetch(cursor) } catch (e: CancellationException) { throw e }
            catch (e: Exception) { if (rows.isEmpty()) throw e else return@withTimeoutOrNull }
            page.items.filter { it.kind == "video" && youtubeVideoId(it.id) == it.id && it.id != videoId && it.title.isNotBlank() }
                .forEach { if (rows.size < 50) rows.putIfAbsent(it.id, it) }
            if (rows.size == 50 || page.next.isBlank()) return@withTimeoutOrNull
            cursor = page.next
        }
    }
    if (completed == null && rows.isEmpty()) throw java.io.IOException("推荐请求超时，请重试")
    return rows.values.toList()
}
