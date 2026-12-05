package com.freedesk.tv

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Text
import kotlinx.coroutines.*

@Composable fun PlaylistBrowser(library: List<Media>, queue: () -> List<Media>, onRootBack: () -> Unit,
                                play: (List<Media>, Int) -> Unit, append: (List<Media>) -> Unit) {
    val context = LocalContext.current
    val store = remember(context) { (context.applicationContext as FreedeskApplication).library }
    val scope = rememberCoroutineScope()
    var playlists by remember { mutableStateOf<List<MusicPlaylist>>(emptyList()) }
    var selectedId by rememberSaveable { mutableStateOf("") }
    var anchor by rememberSaveable { mutableStateOf("") }
    var mode by remember { mutableStateOf("") }
    var name by remember { mutableStateOf("") }
    var message by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(true) }
    var focusRevision by remember { mutableIntStateOf(0) }
    var inputRevision by remember { mutableIntStateOf(0) }
    var candidates by remember { mutableStateOf<List<Media>>(emptyList()) }
    var candidateSource by remember { mutableStateOf("本地曲库") }
    var checked by remember { mutableStateOf<Set<Int>>(emptySet()) }
    var expected by remember { mutableStateOf<MusicPlaylist?>(null) }
    var draft by remember { mutableStateOf<List<PlaylistTrack>>(emptyList()) }
    val selected = playlists.firstOrNull { it.id == selectedId }
    val first = remember { FocusRequester() }
    val row = remember { FocusRequester() }
    val firstEntry = remember { FocusRequester() }
    val lastEntry = remember { FocusRequester() }
    val returnFocus = remember { FocusRequester() }
    val action = remember { FocusRequester() }
    val nameSave = remember { FocusRequester() }
    val list = rememberLazyListState()
    fun closeDialog() { if (!busy) { mode = ""; focusRevision++ } }
    fun back() { if (busy) return; if (mode.isNotEmpty()) closeDialog() else if (selectedId.isNotEmpty()) { anchor = selectedId; selectedId = ""; focusRevision++ } else onRootBack() }
    fun mutate(success: String, task: () -> Unit) {
        if (busy) return
        busy = true
        scope.launch {
            try {
                withContext(Dispatchers.IO) { task() }
                playlists = withContext(Dispatchers.IO) { store.playlists() }
                if (selectedId.isNotEmpty() && playlists.none { it.id == selectedId }) { anchor = ""; selectedId = "" }
                message = success; mode = ""; focusRevision++
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                message = e.message?.take(160) ?: "歌单操作失败，请重试"
            } finally { busy = false }
        }
    }
    fun pick(source: String) {
        candidateSource = source
        candidates = (if (source == "本地曲库") library else queue()).filter { it.domain == "music" && it.lines.firstOrNull()?.episodes?.firstOrNull() != null }
        checked = emptySet()
    }
    LaunchedEffect(Unit) {
        try { playlists = withContext(Dispatchers.IO) { store.playlists() } }
        catch (e: Exception) { if (e is CancellationException) throw e; message = "读取歌单失败，请重试" }
        finally { busy = false }
    }
    LaunchedEffect(busy, mode, selectedId, focusRevision) {
        if (busy || mode.isNotEmpty()) return@LaunchedEffect
        val startedAt = inputRevision
        withFrameNanos { }
        val ids = if (selected == null) playlists.map { it.id } else selected.tracks.map { it.id }
        val index = ids.indexOf(anchor)
        list.scrollToItem(if (index >= 0) index + 1 else 0)
        withFrameNanos { }
        if (inputRevision == startedAt) { if (index >= 0) row.requestFocus() else first.requestFocus() }
    }
    BackHandler(onBack = ::back)
    Column(Modifier.fillMaxSize().onPreviewKeyEvent {
        if (it.type == KeyEventType.KeyDown && it.key in listOf(Key.DirectionUp, Key.DirectionDown, Key.DirectionLeft, Key.DirectionRight)) inputRevision++
        false
    }, verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(if (selected == null) "我的歌单" else "${selected.name} · ${selected.tracks.size} 首", fontSize = 25.sp, color = Amber)
        Text(if (busy) "正在保存／读取…" else message.ifBlank { "歌单独立保存；删除歌单和曲目条目不会删除音频文件。" })
        LazyColumn(Modifier.weight(1f), state = list, verticalArrangement = Arrangement.spacedBy(10.dp)) {
            item {
                if (selected == null) TvAction("新建歌单", Modifier.focusRequester(first).focusProperties { down = if (playlists.isNotEmpty()) firstEntry else returnFocus }) { if (!busy) { name = ""; message = ""; mode = "create" } }
                else Row(Modifier.focusProperties { down = if (selected.tracks.isNotEmpty()) firstEntry else returnFocus }, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    TvAction("播放歌单", Modifier.focusRequester(first)) { if (!busy) { if (selected.tracks.isEmpty()) message = "歌单为空，请先添加曲目" else play(selected.tracks.map { it.media }, 0) } }
                    TvAction("加入队列") { if (!busy) { if (selected.tracks.isEmpty()) message = "歌单为空" else append(selected.tracks.map { it.media }) } }
                    TvAction("更多") { if (!busy) { expected = selected; mode = "more" } }
                }
            }
            if (selected == null) {
                itemsIndexed(playlists, key = { _, it -> it.id }) { index, playlist ->
                    TvAction("${playlist.name} · ${playlist.tracks.size} 首", Modifier.fillMaxWidth().then(if (anchor == playlist.id) Modifier.focusRequester(row) else Modifier)
                        .then(if (index == 0) Modifier.focusRequester(firstEntry).focusProperties { up = first } else Modifier)
                        .then(if (index == playlists.lastIndex) Modifier.focusRequester(lastEntry).focusProperties { down = returnFocus } else Modifier)
                        .onFocusChanged { if (it.isFocused) anchor = playlist.id }) { if (!busy) { selectedId = playlist.id; anchor = "" } }
                }
                if (playlists.isEmpty()) item { Text("暂无歌单，选择“新建歌单”。") }
            } else {
                itemsIndexed(selected.tracks, key = { _, it -> it.id }) { index, track ->
                    TvAction("${index + 1}. ${track.media.title}", Modifier.fillMaxWidth().then(if (anchor == track.id) Modifier.focusRequester(row) else Modifier)
                        .then(if (index == 0) Modifier.focusRequester(firstEntry).focusProperties { up = first } else Modifier)
                        .then(if (index == selected.tracks.lastIndex) Modifier.focusRequester(lastEntry).focusProperties { down = returnFocus } else Modifier)
                        .onFocusChanged { if (it.isFocused) anchor = track.id }) { if (!busy) { expected = selected; anchor = track.id; mode = "track" } }
                }
                if (selected.tracks.isEmpty()) item { Text("歌单为空，在“更多 → 选择曲目加入”中添加。") }
            }
            item { TvAction(if (selected == null) "返回音乐来源" else "返回歌单列表", Modifier.focusRequester(returnFocus).focusProperties {
                up = if ((selected?.tracks?.size ?: playlists.size) > 0) lastEntry else first
            }, onClick = ::back) }
        }
    }
    if (mode.isNotEmpty()) {
        LaunchedEffect(mode) { withFrameNanos { }; action.requestFocus() }
        TvDialog(::closeDialog) {
            Column(Modifier.fillMaxWidth().heightIn(max = 620.dp).background(Raised).padding(24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(when (mode) { "create" -> "新建歌单"; "rename" -> "重命名歌单"; "pick" -> "选择曲目加入"; "move" -> "移动歌单曲目"; "delete" -> "删除歌单？"; "remove" -> "从歌单移除？"; else -> selected?.name.orEmpty() }, fontSize = 25.sp)
                if (message.isNotBlank()) Text(message, color = Amber)
                if (busy) Text("正在保存…")
                when (mode) {
                    "create", "rename" -> {
                        InputField(name, { name = it }, "输入歌单名称", Modifier.fillMaxWidth().focusRequester(action).onPreviewKeyEvent {
                            if (it.key == Key.DirectionDown && it.type == KeyEventType.KeyDown) { nameSave.requestFocus(); true } else false
                        })
                        TvAction("保存名称", Modifier.focusRequester(nameSave)) {
                            val value = name
                            if (mode == "create") mutate("歌单已创建") { store.createPlaylist(value) }
                            else expected?.let { old -> mutate("歌单已重命名") { store.updatePlaylist(old, name = value) } }
                        }
                    }
                    "more" -> {
                        TvAction("选择曲目加入", Modifier.focusRequester(action)) { expected = selected; message = ""; pick("本地曲库"); mode = "pick" }
                        TvAction("重命名") { expected = selected; name = selected?.name.orEmpty(); message = ""; mode = "rename" }
                        TvAction("删除歌单") { expected = selected; message = ""; mode = "delete" }
                    }
                    "pick" -> {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) { listOf("本地曲库", "当前音乐队列").forEach { source -> TvAction(source, if (source == "本地曲库") Modifier.focusRequester(action) else Modifier, selected = candidateSource == source) { if (!busy) pick(source) } } }
                        Text("已选 ${checked.size} 项；切换来源会取消本次勾选，返回不保存。")
                        TvAction("加入选中曲目", Modifier.fillMaxWidth()) {
                            val old = expected; val additions = candidates.filterIndexed { i, _ -> i in checked }
                            if (additions.isEmpty()) message = "请先勾选曲目"
                            else if (old != null) mutate("已加入 ${additions.size} 项，原播放保持不变") { store.updatePlaylist(old, tracks = old.tracks + playlistTracks(additions)) }
                        }
                        LazyColumn(Modifier.weight(1f, fill = false), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            if (candidates.isEmpty()) item { Text("暂无曲目；可先导入本地音乐，或播放 NAS／目录后选择当前音乐队列。") }
                            itemsIndexed(candidates) { index, media -> TvAction("${index + 1}. ${media.title}", Modifier.fillMaxWidth(), selected = index in checked) { if (!busy) checked = if (index in checked) checked - index else checked + index } }
                        }
                    }
                    "track" -> {
                        Text(selected?.tracks?.firstOrNull { it.id == anchor }?.media?.title.orEmpty())
                        TvAction("从此曲播放", Modifier.focusRequester(action)) { selected?.let { p -> val index = p.tracks.indexOfFirst { it.id == anchor }; if (index >= 0) { closeDialog(); play(p.tracks.map { it.media }, index) } } }
                        TvAction("移动曲目") { expected = selected; draft = selected?.tracks.orEmpty(); mode = "move" }
                        TvAction("移除曲目") { expected = selected; mode = "remove" }
                    }
                    "move" -> {
                        Text("上下调整，确认保存，返回取消；当前播放队列不变。")
                        TvAction("移动位置 ${draft.indexOfFirst { it.id == anchor } + 1}/${draft.size}", Modifier.focusRequester(action).onPreviewKeyEvent { event ->
                            if (event.key in listOf(Key.DirectionUp, Key.DirectionDown)) {
                                if (!busy && event.type == KeyEventType.KeyDown) {
                                    val i = draft.indexOfFirst { it.id == anchor }; val target = i + if (event.key == Key.DirectionUp) -1 else 1
                                    if (i >= 0 && target in draft.indices) draft = draft.toMutableList().apply { add(target, removeAt(i)) }
                                }; true
                            } else false
                        }) { expected?.let { old -> val tracks = draft; mutate("歌单顺序已保存") { store.updatePlaylist(old, tracks = tracks) } } }
                        LazyColumn(Modifier.weight(1f, fill = false)) { itemsIndexed(draft, key = { _, it -> it.id }) { i, track -> Text("${i + 1}. ${track.media.title}", color = if (track.id == anchor) Amber else Color.White) } }
                    }
                    "delete", "remove" -> {
                        Text("仅删除歌单中的记录；音频文件和当前播放队列保持不变。")
                        TvAction("确认删除") { expected?.let { old ->
                            if (mode == "delete") mutate("歌单已删除") { store.deletePlaylist(old) }
                            else { val target = anchor; mutate("曲目已从歌单移除") { store.updatePlaylist(old, tracks = old.tracks.filterNot { it.id == target }) } }
                        } }
                    }
                }
                TvAction("取消", (if (mode in listOf("delete", "remove")) Modifier.focusRequester(action) else Modifier).then(if (mode == "pick") Modifier.fillMaxWidth() else Modifier), onClick = ::closeDialog)
            }
        }
    }
}
