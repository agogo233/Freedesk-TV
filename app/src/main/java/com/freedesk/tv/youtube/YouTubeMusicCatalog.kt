package com.freedesk.tv.youtube

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.unit.dp
import androidx.tv.material3.Text
import com.freedesk.tv.*

internal data class YouTubeCatalogTopic(val id: String, val label: String, val query: String = "", val category: String = "")
internal val youtubeMusicTopics = listOf(
    YouTubeCatalogTopic("default", "推荐"), YouTubeCatalogTopic("chinese", "华语", "华语音乐"),
    YouTubeCatalogTopic("western", "欧美", "English music"), YouTubeCatalogTopic("jpop", "日语", "J-pop"),
    YouTubeCatalogTopic("kpop", "韩语", "K-pop"), YouTubeCatalogTopic("classical", "古典", "classical music"),
    YouTubeCatalogTopic("jazz", "爵士", "jazz music"), YouTubeCatalogTopic("rock", "摇滚", "rock music"),
    YouTubeCatalogTopic("electronic", "电子", "electronic music"), YouTubeCatalogTopic("relax", "轻音乐", "relaxing music"),
    YouTubeCatalogTopic("concert", "演唱会", "concert"),
)
internal val youtubeLiveTopics = listOf(
    YouTubeCatalogTopic("default", "推荐"), YouTubeCatalogTopic("music", "音乐", category = "10"),
    YouTubeCatalogTopic("gaming", "游戏", category = "20"), YouTubeCatalogTopic("news", "新闻", category = "25"),
    YouTubeCatalogTopic("sports", "体育", category = "17"), YouTubeCatalogTopic("education", "教育", category = "27"),
    YouTubeCatalogTopic("animals", "动物", category = "15"),
)
internal data class YouTubeMusicFilter(val duration: String = "any", val days: Int = 0, val language: String = "", val after: String = "") {
    init { require(duration in listOf("any", "short", "medium", "long") && days in listOf(0, 1, 7, 30, 365) && language in listOf("", "zh-Hans", "en", "ja", "ko"))
        require(after.length <= 40 && (after.isEmpty() || runCatching { java.time.Instant.parse(after); true }.getOrDefault(false))) }
    fun active() = this != YouTubeMusicFilter()
    fun refreshedDate() = copy(after = if (days == 0) "" else java.time.Instant.now().minusSeconds(days * 86_400L).toString())
}

@Composable internal fun YouTubeMusicFilterDialog(value: YouTubeMusicFilter, close: () -> Unit, apply: (YouTubeMusicFilter) -> Unit) {
    var draft by remember { mutableStateOf(value) }
    val first = remember { FocusRequester() }
    LaunchedEffect(Unit) { withFrameNanos { }; first.requestFocus() }
    TvDialog(close) {
        LazyColumn(Modifier.widthIn(max = 680.dp).heightIn(max = 480.dp).background(Raised).padding(20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            item { Text("音乐筛选", color = Amber) }
            item { Text("时长", color = Muted) }
            item { FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                for ((index, pair) in listOf("any" to "不限", "short" to "4分钟以内", "medium" to "4–20分钟", "long" to "20分钟以上").withIndex())
                    TvAction(pair.second, if (index == 0) Modifier.focusRequester(first) else Modifier, selected = draft.duration == pair.first, showIcon = false) { draft = draft.copy(duration = pair.first) }
            } }
            item { Text("发布日期", color = Muted) }
            item { FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                for ((days, label) in listOf(0 to "不限", 1 to "近1天", 7 to "近7天", 30 to "近30天", 365 to "近1年"))
                    TvAction(label, selected = draft.days == days, showIcon = false) { draft = draft.copy(days = days) }
            } }
            item { Text("语言偏好（服务可能返回其他语言）", color = Muted) }
            item { FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                for ((code, label) in listOf("" to "不限", "zh-Hans" to "中文", "en" to "英语", "ja" to "日语", "ko" to "韩语"))
                    TvAction(label, selected = draft.language == code, showIcon = false) { draft = draft.copy(language = code) }
            } }
            item { Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TvAction("应用筛选", glyph = ActionGlyph.CHECK) { apply(draft) }
                TvAction("重置筛选", glyph = ActionGlyph.RESTORE) { draft = YouTubeMusicFilter() }
                TvAction("取消", onClick = close)
            } }
        }
    }
}
