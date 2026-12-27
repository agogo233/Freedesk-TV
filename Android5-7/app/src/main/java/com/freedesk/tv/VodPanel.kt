package com.freedesk.tv

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.DialogProperties
import androidx.tv.material3.Text

@Composable fun VodPanel(mode: String, media: Media, current: Episode, currentLine: String,
                        dismiss: () -> Unit, select: (PlayLine, Episode, Boolean) -> Unit) {
    var lineIndex by remember { mutableIntStateOf(media.lines.indexOfFirst { it.name == currentLine && current in it.episodes }.coerceAtLeast(0)) }
    var episodes by remember { mutableStateOf(mode == "选集") }
    var descending by remember { mutableStateOf(false) }
    val line = media.lines.getOrNull(lineIndex)
    val lineEpisodes = line?.episodes.orEmpty()
    val currentIndex = remember(lineEpisodes, current) { lineEpisodes.indexOf(current) }
    var page by remember { mutableIntStateOf(episodePageAtIndex(lineEpisodes.size, false, currentIndex)) }
    var message by remember { mutableStateOf("") }
    fun back() { if (mode == "线路" && episodes) { episodes = false; message = "" } else dismiss() }
    TvDialog({ back() }, properties = DialogProperties(usePlatformDefaultWidth = false), constrainToViewport = false) {
        PlayerCinemaOverlay {
        BackHandler { back() }
        val window = remember(lineEpisodes, descending, page) { episodeWindow(lineEpisodes, descending, page) }
        val target = window.entries.firstOrNull { it == current } ?: window.entries.firstOrNull()
        BoxWithConstraints(
            Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.42f))
                .pointerInput(mode, episodes) { detectTapGestures { back() } },
            contentAlignment = Alignment.CenterEnd,
        ) {
          val drawerMod = if (maxWidth < 760.dp) Modifier.fillMaxWidth(0.84f) else Modifier.fillMaxWidth(0.48f).widthIn(min = 380.dp, max = 580.dp)
          TvGlassDrawerSurface(Modifier.fillMaxHeight().then(drawerMod).pointerInput(Unit) { detectTapGestures { } }) {
          BoxWithConstraints(Modifier.fillMaxSize().padding(22.dp)) {
            val columns = (maxWidth / (112.dp * LocalDensity.current.fontScale)).toInt().coerceIn(1, 4)
            key(episodes, page, descending, lineIndex, columns) {
                val focus = remember { FocusRequester() }
                val targetIndex = if (episodes) 3 + (if (message.isEmpty()) 0 else 1) + window.entries.indexOf(target).coerceAtLeast(0) / columns
                    else 1 + lineIndex
                val scroll = rememberLazyListState(initialFirstVisibleItemIndex = if (targetIndex > 4) targetIndex - 1 else 0)
                LaunchedEffect(Unit) { withFrameNanos { }; focus.requestFocus() }
                LazyColumn(Modifier.fillMaxSize(), state = scroll, verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    item { Text(if (episodes) "选集 · ${line?.name.orEmpty()}" else "切换线路", fontSize = 24.sp, fontWeight = FontWeight.SemiBold, color = Ink) }
                    if (message.isNotEmpty()) item { Text(message, color = Amber) }
                    if (!episodes) {
                        if (media.lines.isEmpty()) item { Text("没有可选线路") }
                        itemsIndexed(media.lines) { index, candidate ->
                            TvAction(candidate.name, if (index == lineIndex) Modifier.focusRequester(focus) else Modifier, selected = index == lineIndex) {
                                val matched = matchingEpisode(candidate, current.name)
                                if (matched != null) select(candidate, matched, true)
                                else {
                                    lineIndex = index; episodes = true; page = 0
                                    message = "此线路无法唯一匹配 ${current.name}，请确认要播放的剧集。"
                                }
                            }
                        }
                    } else {
                        item { FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            TvAction(if (descending) "倒序" else "正序") { descending = !descending; page = episodePageAtIndex(lineEpisodes.size, descending, currentIndex) }
                            TvAction("上一段") { page = (window.page - 1).coerceAtLeast(0) }
                            TvAction("下一段") { page = (window.page + 1).coerceAtMost(window.pageCount - 1) }
                        } }
                        item { Text("${window.page + 1} / ${window.pageCount} 段 · 共 ${line?.episodes?.size ?: 0} 集", color = Muted) }
                        if (target == null) item { Text("此线路没有剧集") }
                        itemsIndexed(window.entries.chunked(columns)) { _, row -> Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            row.forEach { episode -> TvAction(episode.name, Modifier.weight(1f).then(if (episode == target) Modifier.focusRequester(focus) else Modifier), selected = episode == current && line?.name == currentLine, showIcon = false) {
                                if (line != null) select(line, episode, false)
                            } }
                            repeat(columns - row.size) { Spacer(Modifier.weight(1f)) }
                        } }
                    }
                    item { TvAction("返回", if (if (episodes) target == null else media.lines.isEmpty()) Modifier.focusRequester(focus) else Modifier) { back() } }
                }
            }
          }
          }
        }
        }
    }
}
