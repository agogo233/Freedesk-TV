package com.freedesk.tv.youtube

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.unit.dp
import androidx.tv.material3.Text
import com.freedesk.tv.*
import okhttp3.HttpUrl
import org.json.JSONObject

internal data class YouTubeSearchFilter(val type: String = "video", val order: String = "date",
    val duration: String = "any", val days: Int = 0, val live: Boolean = false, val hd: Boolean = false, val after: String = "") {
    init {
        require(type in listOf("video", "channel", "playlist") && order in listOf("date", "relevance", "viewCount"))
        require(duration in listOf("any", "short", "medium", "long") && days in listOf(0, 1, 7, 30, 365))
        require(type == "video" || duration == "any" && !live && !hd)
        require(after.length <= 40 && (after.isEmpty() || runCatching { java.time.Instant.parse(after); true }.getOrDefault(false)))
    }
    fun forType(value: String) = if (value == "video") copy(type = value) else copy(type = value, duration = "any", live = false, hd = false)
    fun refreshed() = copy(after = if (days == 0) "" else java.time.Instant.now().minusSeconds(days * 86_400L).toString())
    fun encode(): String = JSONObject().put("type", type).put("order", order).put("duration", duration)
        .put("days", days).put("live", live).put("hd", hd).put("after", after).toString()
    fun badge(): String = listOf(when (type) { "channel" -> "频道"; "playlist" -> "播放列表"; else -> "视频" }, when (order) { "date" -> if (youtubeWindowDateSearch(this)) "已加载窗口按日期" else "最新"; "viewCount" -> "播放量"; else -> "相关性" },
        if (duration == "any") "" else when (duration) { "short" -> "短于4分钟"; "medium" -> "4–20分钟"; else -> "超过20分钟" },
        if (days == 0) "" else "近${days}天", if (live) "直播中" else "", if (hd) "高清" else "").filter { it.isNotBlank() }.joinToString(" · ")
    companion object {
        fun decode(value: String) = runCatching { val j = JSONObject(value); YouTubeSearchFilter(j.optString("type", "video"), j.optString("order", "date"),
            j.optString("duration", "any"), j.optInt("days"), j.optBoolean("live"), j.optBoolean("hd"), j.optString("after")) }.getOrDefault(YouTubeSearchFilter())
    }
}

internal fun youtubePlaylistId(value: String): String? = value.takeIf { it.matches(Regex("[A-Za-z0-9_-]{10,100}")) }

/** Playlist entries retain service order; search order is independent of the global preference. */
internal fun youtubeCatalogNewestFirst(section: String, filter: YouTubeSearchFilter, newestFirst: Boolean): Boolean = when (section) {
    "播放列表", "历史", "订阅" -> false
    "搜索" -> filter.type == "video" && filter.order == "date"
    else -> newestFirst
}

internal fun youtubeSearchUrl(query: String, filter: YouTubeSearchFilter, cursor: String): HttpUrl {
    require(query.trim().isNotEmpty() && query.length <= 200 && cursor.length <= 4096)
    return HttpUrl.Builder().scheme("https").host("www.googleapis.com").addPathSegments("youtube/v3/search")
        .addQueryParameter("part", "snippet").addQueryParameter("maxResults", "50").addQueryParameter("type", filter.type)
        .addQueryParameter("q", query.trim()).addQueryParameter("order", filter.order).apply {
            if (filter.duration != "any") addQueryParameter("videoDuration", filter.duration)
            if (filter.live) addQueryParameter("eventType", "live")
            if (filter.hd) addQueryParameter("videoDefinition", "high")
            if (filter.days > 0) { require(filter.after.isNotBlank()); addQueryParameter("publishedAfter", filter.after) }
            if (cursor.isNotBlank()) addQueryParameter("pageToken", cursor)
        }.build()
}

internal fun youtubeSearchHistory(values: List<String>, query: String): List<String> =
    (listOf(query.trim().take(200)) + values).filter { it.isNotBlank() }.distinctBy { it.lowercase(java.util.Locale.ROOT) }.take(30)

@Composable internal fun YouTubeSearchHistoryDialog(settings: YouTubeSettings, close: () -> Unit, select: (String) -> Unit) {
    var revision by remember { mutableIntStateOf(0) }; val first = remember { FocusRequester() }
    val values = remember(revision) { settings.searchHistory() }
    LaunchedEffect(Unit) { withFrameNanos { }; first.requestFocus() }
    TvDialog(close) { Column(Modifier.widthIn(max = 700.dp).heightIn(max = 480.dp).background(Raised).padding(20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("本机搜索历史", color = Amber)
        TvAction("记录搜索历史：${if (settings.searchHistoryEnabled()) "开启" else "关闭"}", Modifier.focusRequester(first), glyph = ActionGlyph.HISTORY) {
            settings.saveSearchHistoryEnabled(!settings.searchHistoryEnabled()); revision++
        }
        TvAction("在线搜索建议：${if (settings.onlineSearchSuggestionsEnabled()) "开启" else "关闭"}", glyph = ActionGlyph.SEARCH) {
            settings.saveOnlineSearchSuggestionsEnabled(!settings.onlineSearchSuggestionsEnabled()); revision++
        }
        Text("开启后，输入文字将发送至 Google；不发送账号信息，不保存在线建议。", color = Muted)
        androidx.compose.foundation.lazy.LazyColumn(Modifier.weight(1f, fill = false).heightIn(max = 260.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            for (value in values) item(key = value) { Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TvAction(value, Modifier.weight(1f), showIcon = false) { select(value) }
                TvAction("删除$value", glyph = ActionGlyph.DELETE, compact = true) { settings.removeSearch(value); revision++ }
            } }
            if (values.isEmpty()) item { Text("暂无搜索记录", color = Muted) }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TvAction("清空搜索历史", glyph = ActionGlyph.DELETE) { settings.clearSearchHistory(); revision++ }
            TvAction("关闭搜索历史", glyph = ActionGlyph.BACK, onClick = close)
        }
    } }
}

@Composable internal fun YouTubeSearchFilterDialog(value: YouTubeSearchFilter, close: () -> Unit, apply: (YouTubeSearchFilter) -> Unit) {
    var draft by remember { mutableStateOf(value) }; val first = remember { FocusRequester() }
    LaunchedEffect(Unit) { withFrameNanos { }; first.requestFocus() }
    TvDialog(close) { Column(Modifier.widthIn(max = 700.dp).heightIn(max = 480.dp).background(Raised).padding(20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("搜索筛选", color = Amber)
        androidx.compose.foundation.lazy.LazyColumn(Modifier.weight(1f, fill = false), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        item { Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) { for (type in listOf("video", "channel", "playlist"))
            TvAction(when (type) { "channel" -> "频道"; "playlist" -> "播放列表"; else -> "视频" }, if (type == "video") Modifier.focusRequester(first) else Modifier, selected = draft.type == type, showIcon = false) {
                draft = draft.forType(type)
            } } }
        item { Text("排序", color = Muted) }
        item { Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) { for ((code, label) in listOf("date" to "最新发布", "relevance" to "相关性", "viewCount" to "播放量"))
            TvAction(label, selected = draft.order == code, showIcon = false) { draft = draft.copy(order = code) } } }
        if (youtubeWindowDateSearch(draft)) item { Text("普通视频搜索按已加载窗口日期排序；精确日期、时长等附加筛选仍使用服务端筛选。", color = Muted) }
        item { Text("发布日期", color = Muted) }
        item { FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) { for ((days, label) in listOf(0 to "不限日期", 1 to "近1天", 7 to "近7天", 30 to "近30天", 365 to "近1年"))
            TvAction(label, selected = draft.days == days, showIcon = false) { draft = draft.copy(days = days) } } }
        if (draft.type == "video") {
            item { Text("视频条件", color = Muted) }
            item { FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) { for ((code, label) in listOf("any" to "不限时长", "short" to "4分钟以内", "medium" to "4–20分钟", "long" to "20分钟以上"))
                TvAction(label, selected = draft.duration == code, showIcon = false) { draft = draft.copy(duration = code) } } }
            item { Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                TvAction("仅正在直播", selected = draft.live, showIcon = false) { draft = draft.copy(live = !draft.live) }
                TvAction("高清（不保证4K/HDR）", selected = draft.hd, showIcon = false) { draft = draft.copy(hd = !draft.hd) }
            } }
        }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TvAction("应用搜索筛选", glyph = ActionGlyph.CHECK) { apply(draft.refreshed()) }
            TvAction("重置搜索筛选", glyph = ActionGlyph.RESTORE) { draft = YouTubeSearchFilter() }
            TvAction("取消", onClick = close)
        }
    } }
}
