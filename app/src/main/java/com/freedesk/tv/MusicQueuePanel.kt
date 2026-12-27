package com.freedesk.tv

import android.os.Bundle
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.*
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.DialogProperties
import androidx.media3.session.MediaController
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionResult
import androidx.tv.material3.Text
import kotlinx.coroutines.*
import java.util.concurrent.TimeUnit

@Composable fun MusicQueuePanel(controller: MediaController, revision: Int, close: () -> Unit) {
    val queue = remember(revision) { (0 until controller.mediaItemCount).map { controller.getMediaItemAt(it) } }
    var anchor by remember { mutableStateOf(controller.currentMediaItem?.mediaId.orEmpty()) }
    var mode by remember { mutableStateOf("rows") }
    var message by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var focusRevision by remember { mutableIntStateOf(0) }
    var inputRevision by remember { mutableIntStateOf(0) }
    var expected by remember { mutableStateOf<List<String>>(emptyList()) }
    var draft by remember { mutableStateOf<List<String>>(emptyList()) }
    val list = rememberLazyListState()
    val rowFocus = remember { FocusRequester() }
    val actionFocus = remember { FocusRequester() }
    val scope = rememberCoroutineScope()
    val ids = queue.map { it.mediaId }
    val selected = queue.firstOrNull { it.mediaId == anchor }
    val currentId = controller.currentMediaItem?.mediaId
    fun rows() { mode = "rows"; focusRevision++ }
    fun back() { if (busy) return; if (mode == "rows") close() else { message = if (mode == "move") "已取消移动，队列未改变" else ""; rows() } }
    fun edit(operation: String, target: Int = -1, returnAnchor: String = anchor) {
        if (busy) return
        busy = true
        val args = Bundle().apply {
            putString("operation", operation); putString("id", anchor); putInt("target", target)
            if (operation == "move") putStringArrayList("expected", ArrayList(expected))
        }
        scope.launch {
            try {
                val pending = controller.sendCustomCommand(SessionCommand(EDIT_MUSIC_QUEUE, Bundle.EMPTY), args)
                val result = withContext(Dispatchers.IO) { pending.get(10, TimeUnit.SECONDS) }
                message = if (result.resultCode == SessionResult.RESULT_SUCCESS) when (operation) {
                    "next" -> "已设为下一首，仅生效一次，原播放模式保留"
                    "remove" -> "已移除选定队列项"
                    "defer" -> "已设为播完移除"
                    "clear-waiting" -> "已清空待播，当前曲目保留"
                    "clear-all" -> "已停止并清空队列"
                    else -> "队列已更新"
                } else result.extras.getString("message") ?: "操作未完成"
                anchor = returnAnchor; rows()
            } catch (_: Exception) { message = "操作结果暂未确认，请查看队列后再试"; rows() }
            finally { busy = false }
        }
    }
    LaunchedEffect(ids) {
        if (anchor !in ids) { anchor = ids.firstOrNull().orEmpty(); rows() }
    }
    LaunchedEffect(mode, focusRevision) {
        val startedAt = inputRevision
        withFrameNanos { }
        if (mode == "rows" && ids.isNotEmpty()) {
            val index = ids.indexOf(anchor).coerceAtLeast(0) + 1
            if (list.layoutInfo.visibleItemsInfo.none { it.index == index }) list.scrollToItem(index)
            withFrameNanos { }; if (inputRevision == startedAt) rowFocus.requestFocus()
        } else if (inputRevision == startedAt) actionFocus.requestFocus()
    }
    TvDialog(::back, properties = DialogProperties(usePlatformDefaultWidth = false), constrainToViewport = false) {
        PlayerCinemaOverlay {
        BoxWithConstraints(Modifier.fillMaxSize().background(Color.Black.copy(alpha = .42f))
            .pointerInput(mode) { detectTapGestures { back() } }
            .onPreviewKeyEvent { event ->
            if (event.type == KeyEventType.KeyDown && event.key in listOf(Key.DirectionUp, Key.DirectionDown, Key.DirectionRight)) inputRevision++
            if (event.key == Key.Back || mode == "rows" && event.key == Key.DirectionLeft) {
                if (event.type == KeyEventType.KeyUp) back()
                true
            } else false
        }, contentAlignment = Alignment.CenterEnd) {
            val drawerMod = if (maxWidth < 760.dp) Modifier.fillMaxWidth(0.84f) else Modifier.fillMaxWidth(.44f).widthIn(min = 380.dp, max = 520.dp)
            TvGlassDrawerSurface(Modifier.then(drawerMod).fillMaxHeight().pointerInput(Unit) { detectTapGestures { } }) {
            Column(Modifier.fillMaxSize().padding(22.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("队列 · ${queue.size} 首", fontSize = 24.sp, fontWeight = FontWeight.SemiBold, color = Ink)
                if (message.isNotBlank()) Text(message, color = Amber)
                if (busy) Text("正在更新…", color = Muted)
                when (mode) {
                    "rows" -> LazyColumn(Modifier.weight(1f), state = list, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        item { Text("确认打开行操作；左／返回关闭", color = Muted, fontSize = 14.sp) }
                        itemsIndexed(queue, key = { _, item -> item.mediaId }) { index, item ->
                            val isCurrent = item.mediaId == currentId
                            val deferRemove = item.mediaMetadata.extras?.getBoolean("removeAfterPlay") == true
                            TvAction(
                                "${index + 1}. ${item.mediaMetadata.title}",
                                Modifier.fillMaxWidth().then(if (item.mediaId == anchor) Modifier.focusRequester(rowFocus) else Modifier)
                                    .onFocusChanged { if (it.isFocused) anchor = item.mediaId },
                                selected = isCurrent,
                                endLabel = listOfNotNull(if (isCurrent) "正在播" else null, if (deferRemove) "播完移除" else null).joinToString(" · ").ifBlank { null },
                                listRow = true,
                                showIcon = isCurrent,
                                glyph = ActionGlyph.MUSIC,
                                contentAlignment = Alignment.CenterStart,
                            ) { if (!busy) { anchor = item.mediaId; mode = "actions" } }
                        }
                        if (queue.isEmpty()) item { Text("队列为空", color = Muted) }
                        if (queue.isNotEmpty()) item { TvAction("清空队列") { if (!busy) mode = "clear" } }
                        item { TvAction("关闭队列", if (queue.isEmpty()) Modifier.focusRequester(actionFocus) else Modifier, onClick = ::back) }
                    }
                    "actions" -> {
                        Text(selected?.mediaMetadata?.title?.toString().orEmpty(), color = Ink)
                        TvAction("立即播放", Modifier.focusRequester(actionFocus)) { edit("play") }
                        TvAction("下一首播放") { edit("next") }
                        TvAction("移除") {
                            if (anchor == currentId) mode = "remove"
                            else edit("remove", returnAnchor = ids.getOrNull(ids.indexOf(anchor) + 1) ?: ids.getOrNull(ids.indexOf(anchor) - 1).orEmpty())
                        }
                        if (selected?.mediaMetadata?.extras?.getBoolean("removeAfterPlay") == true) TvAction("取消播完移除") { edit("cancel-defer") }
                        TvAction("移动") { expected = ids; draft = ids; mode = "move" }
                        TvAction("再加一次") { edit("duplicate") }
                        TvAction("返回队列", onClick = ::rows)
                    }
                    "remove" -> {
                        Text("当前曲目正在播放或暂停，请选择移除方式；无下一曲时停止。", color = Ink)
                        TvAction("播完移除") { edit("defer") }
                        TvAction("立即移除并切下一曲") { edit("remove", returnAnchor = ids.getOrNull(ids.indexOf(anchor) + 1) ?: ids.getOrNull(ids.indexOf(anchor) - 1).orEmpty()) }
                        TvAction("取消", Modifier.focusRequester(actionFocus), onClick = ::rows)
                    }
                    "clear" -> {
                        Text("仅清空待播会保留当前曲目和进度；停止并清空包含当前曲目。", color = Ink)
                        TvAction("仅清空待播") { edit("clear-waiting") }
                        TvAction("停止并清空") { edit("clear-all", returnAnchor = "") }
                        TvAction("取消", Modifier.focusRequester(actionFocus), onClick = ::rows)
                    }
                    "move" -> {
                        Text("上下调整位置；确认保存；返回取消。提交前不改变正在播放的队列。", color = Ink)
                        TvAction("移动：${selected?.mediaMetadata?.title} · ${draft.indexOf(anchor) + 1}/${draft.size}（确认保存）",
                            Modifier.focusRequester(actionFocus).onPreviewKeyEvent { event ->
                                if (event.key in listOf(Key.DirectionUp, Key.DirectionDown)) {
                                    if (!busy && event.type == KeyEventType.KeyDown) {
                                        val index = draft.indexOf(anchor)
                                        val target = index + if (event.key == Key.DirectionUp) -1 else 1
                                        if (index >= 0 && target in draft.indices) draft = draft.toMutableList().apply { add(target, removeAt(index)) }
                                    }
                                    true
                                } else false
                            }) { edit("move", draft.indexOf(anchor)) }
                        LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            itemsIndexed(draft, key = { _, id -> id }) { index, id -> Text("${index + 1}. ${queue.firstOrNull { it.mediaId == id }?.mediaMetadata?.title?.toString().orEmpty()}${if (id == currentId) " · 当前曲目" else ""}", color = if (id == anchor) Amber else Ink) }
                        }
                    }
                }
            }
            }
        }
        }
    }
}
