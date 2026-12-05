package com.freedesk.tv.youtube

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull

internal data class YouTubeHomeTopic(val id: String, val label: String, val owner: String = "", val query: String = "")

/** Native TV feeds where available; additional topics use real public YouTube search, not invented feed IDs. */
internal val youtubeHomeTopics = listOf(
    YouTubeHomeTopic("default", "推荐", "default"), YouTubeHomeTopic("news", "新闻", "FEtopics_news"),
    YouTubeHomeTopic("music", "音乐", "FEtopics_music"), YouTubeHomeTopic("gaming", "游戏", "FEtopics_gaming"),
    YouTubeHomeTopic("film", "电影", query = "电影"), YouTubeHomeTopic("series", "剧集", query = "电视剧"),
    YouTubeHomeTopic("animation", "动漫", query = "动漫"), YouTubeHomeTopic("documentary", "纪录片", query = "纪录片"),
    YouTubeHomeTopic("technology", "科技", query = "科技 科普"), YouTubeHomeTopic("education", "教育", query = "教育 课程"),
    YouTubeHomeTopic("sports", "体育", query = "体育"), YouTubeHomeTopic("food", "美食", query = "美食"),
    YouTubeHomeTopic("travel", "旅行", query = "旅行"), YouTubeHomeTopic("cars", "汽车", query = "汽车"),
    YouTubeHomeTopic("pets", "宠物", query = "宠物"), YouTubeHomeTopic("life", "生活", query = "生活"),
    YouTubeHomeTopic("comedy", "喜剧", query = "喜剧"), YouTubeHomeTopic("art", "艺术", query = "艺术 创作"),
)

internal data class YouTubeHomeBatch(val page: YouTubePage, val baseVideos: Int, val targetVideos: Int, val pages: Int)

/** Fetch enough distinct videos for four times the first page, with a deadline and cursor-cycle guard. */
internal suspend fun loadYouTubeHomeBatch(continuation: String = "", onPage: (YouTubePage) -> Unit = {}, fetch: suspend (String) -> YouTubePage): YouTubeHomeBatch {
    val items = linkedMapOf<String, YouTubeItem>(); val visited = mutableSetOf<String>()
    var next = continuation; var base = 0; var target = 0; var pages = 0; var notice = ""
    val completed = withTimeoutOrNull(45_000) {
        repeat(12) {
            if (!visited.add(next)) { next = ""; return@withTimeoutOrNull true }
            val page = try { fetch(next) } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                if (pages == 0) throw e
                notice = "部分内容暂未加载，可选择加载下一页继续"; return@withTimeoutOrNull true
            }
            pages++
            val videos = page.items.filter { it.kind == "video" }
            if (pages == 1) { base = videos.distinctBy { it.id }.size; target = (base.coerceAtLeast(1) * 4).coerceAtMost(1200) }
            videos.forEach { items[it.id] = it }
            next = page.next
            if (page.notice.isNotBlank()) notice = page.notice
            onPage(YouTubePage(items.values.take(1200), next, notice))
            if (next.isBlank() || items.size >= target || items.size >= 1200) return@withTimeoutOrNull true
            if (next in visited) { next = ""; return@withTimeoutOrNull true }
        }
        true
    }
    if (completed == null) notice = "已显示当前结果，可选择加载下一页继续"
    return YouTubeHomeBatch(YouTubePage(items.values.take(1200), next, notice), base, target, pages)
}

internal fun youtubeQueueWindow(items: List<YouTubeItem>, selected: String): List<YouTubeItem> {
    val videos = items.filter { it.kind == "video" }.distinctBy { it.id }
    val index = videos.indexOfFirst { it.id == selected }
    if (index < 0) return emptyList()
    val start = (index - 49).coerceAtLeast(0).coerceAtMost((videos.size - 100).coerceAtLeast(0))
    return videos.drop(start).take(100)
}

internal fun youtubeQueueForSelection(queue: List<YouTubeItem>, manual: Boolean, items: List<YouTubeItem>, selected: String): List<YouTubeItem> =
    if (manual || queue.any { it.id == selected }) queue else youtubeQueueWindow(items, selected)

internal fun youtubeAppendQueue(queue: List<YouTubeItem>, items: List<YouTubeItem>): List<YouTubeItem> =
    (queue + items.filter { it.kind == "video" }).distinctBy { it.id }.take(100)

internal fun youtubeMoveQueue(queue: List<YouTubeItem>, id: String, delta: Int): List<YouTubeItem> {
    val index = queue.indexOfFirst { it.id == id }; val target = index + delta
    if (index < 0 || delta !in listOf(-1, 1) || target !in queue.indices) return queue
    return queue.toMutableList().apply { add(target, removeAt(index)) }
}
