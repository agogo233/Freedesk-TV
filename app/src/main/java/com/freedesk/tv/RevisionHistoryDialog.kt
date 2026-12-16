package com.freedesk.tv

import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.*
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Text
import kotlinx.coroutines.launch

@Composable internal fun RevisionHistoryDialog(history: LibraryStore.RevisionHistory, busy: Boolean, error: String,
                                               dismiss: () -> Unit, preview: (Int) -> Unit) {
    val density = LocalDensity.current; val close = remember { FocusRequester() }
    val body = remember { FocusRequester() }; val first = remember { FocusRequester() }
    val list = rememberLazyListState(); val scope = rememberCoroutineScope()
    var bodyFocused by remember { mutableStateOf(false) }
    TvDialog(onDismissRequest = { if (!busy) dismiss() }) {
        CompositionLocalProvider(LocalDensity provides density) {
            TvGlassDialogSurface(Modifier.widthIn(max = 720.dp).heightIn(max = 600.dp)) {
            Column(Modifier.fillMaxWidth().padding(24.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("仓库修订记录", color = Ink, fontSize = 25.sp)
                LazyColumn(Modifier.weight(1f).fillMaxWidth()
                    .dialogReadingFocus(bodyFocused).padding(4.dp)
                    .focusRequester(body).onFocusChanged { bodyFocused = it.isFocused }.semantics { contentDescription = "修订列表说明" }
                    .onPreviewKeyEvent { event ->
                        if (!bodyFocused || event.key !in listOf(Key.DirectionUp, Key.DirectionDown, Key.DirectionRight)) false else {
                            if (event.type == KeyEventType.KeyDown) when (event.key) {
                                Key.DirectionRight -> if (history.entries.isEmpty()) close.requestFocus() else scope.launch {
                                    list.scrollToItem(2); withFrameNanos { }; first.requestFocus()
                                }
                                Key.DirectionUp -> if (!list.canScrollBackward) close.requestFocus() else scope.launch { list.animateScrollBy(-list.layoutInfo.viewportSize.height * 0.7f) }
                                else -> if (!list.canScrollForward) close.requestFocus() else scope.launch { list.animateScrollBy(list.layoutInfo.viewportSize.height * 0.7f) }
                            }
                            true
                        }
                    }.focusable(), state = list, verticalArrangement = Arrangement.spacedBy(14.dp)) {
                    item { Text(history.origin.ifBlank { "本地与旧版来源" }, color = Muted, fontSize = 13.sp) }
                    item { Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                        Text("保留最近5份；恢复前核对差异，确认后保存为新修订。", color = Muted, fontSize = 15.sp)
                        Text("上下键或滑动浏览，右键进入修订列表。", color = Muted, fontSize = 13.sp)
                    } }
                    if (history.entries.isEmpty()) item { Text("此仓库暂无保存修订", color = Muted, fontSize = 17.sp) }
                    itemsIndexed(history.entries, key = { _, entry -> entry.revision }) { index, entry ->
                        Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                            val current = entry.revision == history.active
                            TvAction(if (current && entry.issue.isBlank()) "重新应用修订 ${entry.revision}" else if (entry.issue.isBlank()) "预览修订 ${entry.revision}" else "修订 ${entry.revision}：无法恢复",
                                Modifier.then(if (index == 0) Modifier.focusRequester(first) else Modifier).focusProperties {
                                    if (index == 0) up = body
                                    if (index == history.entries.lastIndex) down = close
                                }) {
                                if (!busy) preview(entry.revision)
                            }
                            Text((if (current) "当前 · " else "") + java.time.Instant.ofEpochMilli(entry.created).atZone(java.time.ZoneId.systemDefault())
                                .format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")), color = Muted, fontSize = 13.sp)
                            if (entry.issue.isNotBlank()) Text(entry.issue, color = Amber, fontSize = 15.sp)
                        }
                    }
                    if (error.isNotBlank()) item { Text(error, color = Amber, fontSize = 16.sp) }
                    if (busy) item { Text("正在读取…", color = Muted, fontSize = 16.sp) }
                }
                TvAction("关闭", Modifier.focusRequester(close).focusProperties { up = body }) { if (!busy) dismiss() }
            }
            }
            LaunchedEffect(busy) { if (!busy) close.requestFocus() }
            LaunchedEffect(error) { if (error.isNotBlank()) list.scrollToItem(2 + history.entries.size + if (history.entries.isEmpty()) 1 else 0) }
        }
    }
}
