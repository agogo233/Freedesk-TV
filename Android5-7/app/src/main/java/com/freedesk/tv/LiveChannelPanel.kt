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
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.DialogProperties
import androidx.tv.material3.Text

internal fun liveChannelEpisode(media: Media): Pair<PlayLine, Episode>? = media.lines.firstNotNullOfOrNull { line ->
    line.episodes.firstOrNull { it.url.isNotBlank() }?.let { line to it }
}
internal fun playableLiveChannels(channels: List<Media>, sourceId: String): List<Media> = channels.filter {
    it.domain == "live" && it.sourceId == sourceId && liveChannelEpisode(it) != null
}.distinctBy { it.id }

@Composable internal fun LiveChannelPanel(channels: List<Media>, current: PlaybackIdentity?, loading: Boolean, message: String,
    retry: () -> Unit, close: () -> Unit, select: (Media) -> Unit) {
    var group by remember { mutableStateOf<String?>(null) }
    var groupsOpen by remember { mutableStateOf(false) }
    var restoreFilter by remember { mutableStateOf(false) }
    val groups = remember(channels) { channels.map { it.remark.ifBlank { "默认分组" } }.distinct() }
    val filtered = remember(channels, group) { channels.filter { group == null || it.remark.ifBlank { "默认分组" } == group } }
    val channelKey = remember(channels) { "${channels.size}:${channels.firstOrNull()?.id.orEmpty()}:${channels.lastOrNull()?.id.orEmpty()}" }
    val filterFocus = remember { FocusRequester() }; val closeFocus = remember { FocusRequester() }
    val inputMode = LocalInputModeManager.current.inputMode
    val targetIndex = remember(groupsOpen, groups, group, filtered, current?.mediaId, current?.sourceId) {
        if (groupsOpen) (groups.indexOf(group) + 1).coerceAtLeast(0)
        else filtered.indexOfFirst { it.id == current?.mediaId && it.sourceId == current.sourceId }.coerceAtLeast(0)
    }
    fun back() { if (groupsOpen) { groupsOpen = false; restoreFilter = true } else close() }
    TvDialog(::back, properties = DialogProperties(usePlatformDefaultWidth = false), constrainToViewport = false) {
        PlayerCinemaOverlay {
        BackHandler { back() }
        BoxWithConstraints(
            Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.42f))
                .pointerInput(::back) { detectTapGestures { back() } },
            contentAlignment = Alignment.CenterEnd,
        ) {
            val drawerMod = if (maxWidth < 760.dp) Modifier.fillMaxWidth(0.82f) else Modifier.fillMaxWidth(0.46f).widthIn(min = 380.dp, max = 520.dp)
            TvGlassDrawerSurface(Modifier.fillMaxHeight().then(drawerMod).pointerInput(Unit) { detectTapGestures { } }) {
            Column(Modifier.fillMaxSize().padding(22.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(if (groupsOpen) "频道分组" else "频道 · ${filtered.size}", fontSize = 24.sp, fontWeight = FontWeight.SemiBold, color = Ink)
                if (!groupsOpen) TvAction("分组：${group ?: "全部"}", Modifier.fillMaxWidth().focusRequester(filterFocus)) { groupsOpen = true }
                key(groupsOpen, group, channelKey, loading) {
                  val rowFocus = remember { FocusRequester() }
                  val list = rememberLazyListState(initialFirstVisibleItemIndex = targetIndex)
                  LaunchedEffect(inputMode) {
                      withFrameNanos { }
                      if (restoreFilter && !groupsOpen) { filterFocus.requestFocus(); restoreFilter = false }
                      else if ((if (groupsOpen) groups.size + 1 else filtered.size) > 0) rowFocus.requestFocus()
                      else closeFocus.requestFocus()
                  }
                  LazyColumn(Modifier.weight(1f).fillMaxWidth(), state = list, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (groupsOpen) {
                        itemsIndexed(listOf<String?>(null) + groups) { index, name ->
                            TvAction(name ?: "全部频道", Modifier.fillMaxWidth().then(if (index == targetIndex) Modifier.focusRequester(rowFocus) else Modifier), selected = group == name) {
                                group = name; groupsOpen = false; restoreFilter = false
                            }
                        }
                    } else {
                        itemsIndexed(filtered, key = { _, channel -> channel.id }) { index, channel ->
                            TvAction(channel.title, Modifier.fillMaxWidth().then(if (index == targetIndex) Modifier.focusRequester(rowFocus) else Modifier),
                                selected = channel.id == current?.mediaId && channel.sourceId == current.sourceId,
                                supportingText = (if (channel.id == current?.mediaId && channel.sourceId == current.sourceId) "当前频道 · " else "") + channel.remark.ifBlank { "默认分组" }) { select(channel) }
                        }
                        if (loading) item { Text("正在读取当前来源频道…", color = Muted) }
                        if (message.isNotBlank()) item { Text(message, color = Amber) }
                        if (!loading && filtered.isEmpty() && message.isBlank()) item { Text("此分组没有可用频道", color = Muted) }
                        if (!loading && message.isNotBlank()) item { TvAction("重新读取频道", onClick = retry) }
                    }
                  }
                }
                TvAction(if (groupsOpen) "返回频道" else "关闭频道", Modifier.fillMaxWidth().focusRequester(closeFocus), onClick = ::back)
            }
            }
        }
        }
    }
}
