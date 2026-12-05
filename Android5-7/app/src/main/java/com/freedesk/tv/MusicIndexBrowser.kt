package com.freedesk.tv

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.background
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Text
import androidx.tv.material3.MaterialTheme
import kotlinx.coroutines.*

internal fun scanLabel(scan: MusicScan?): String = when (scan?.status) {
    "running", "cancelling" -> "索引中 · 已处理 ${scan.processed} 首 · 已访问 ${scan.visited} 个目录"
    "complete" -> "索引完整 · 本次 ${scan.processed} 首"
    "partial" -> "部分完成 · ${scan.failed} 项读取失败 · 保留旧库"
    "cancelled" -> "索引已取消 · 保留原快照"
    "interrupted" -> "上次索引被系统中断 · 保留原快照"
    "changed" -> "音乐位置已改变 · 原扫描未发布"
    "failed" -> "索引失败 · 检查连接、凭证或权限后重试"
    else -> "尚未索引"
}

private data class IndexLoad(val locations: List<Pair<String, String>>, val rows: List<IndexedSong>,
                             val groups: List<IndexedGroup>, val count: Int, val scan: MusicScan?, val groupCount: Int)
private fun IndexedGroup.focusKey() = stableId(locationId, name, secondary, year.toString())

@Composable internal fun MusicIndexBrowser(onRootBack: () -> Unit, play: (Media, Episode) -> Unit) {
    val context = LocalContext.current
    val inputMode = LocalInputModeManager.current.inputMode
    val app = context.applicationContext as FreedeskApplication
    val indexer = remember { app.musicIndexer }
    val index = indexer.index
    val coroutineScope = rememberCoroutineScope()
    val live by indexer.state.collectAsState()
    var locations by remember { mutableStateOf(emptyList<Pair<String, String>>()) }
    var selected by rememberSaveable { mutableStateOf("") }
    var query by rememberSaveable { mutableStateOf("") }
    var appliedQuery by rememberSaveable { mutableStateOf("") }
    var offset by rememberSaveable { mutableIntStateOf(0) }
    var groupOffset by rememberSaveable { mutableIntStateOf(0) }
    var groupCount by remember { mutableIntStateOf(0) }
    var groupAnchor by rememberSaveable { mutableStateOf("") }
    var songSort by rememberSaveable { mutableStateOf("title") }
    var descending by rememberSaveable { mutableStateOf(false) }
    var onlyAvailable by rememberSaveable { mutableStateOf(false) }
    var view by rememberSaveable { mutableStateOf("songs") }
    var selectedGroup by rememberSaveable { mutableStateOf<String?>(null) }
    var selectedGroupLocation by rememberSaveable { mutableStateOf("") }
    var selectedGroupSecondary by rememberSaveable { mutableStateOf("") }
    var selectedGroupYear by rememberSaveable { mutableIntStateOf(0) }
    var rows by remember { mutableStateOf(emptyList<IndexedSong>()) }
    var groups by remember { mutableStateOf(emptyList<IndexedGroup>()) }
    var count by remember { mutableIntStateOf(0) }
    var scan by remember { mutableStateOf<MusicScan?>(null) }
    var revision by remember { mutableIntStateOf(0) }
    var message by remember { mutableStateOf("") }
    var anchor by rememberSaveable { mutableStateOf("") }
    var songAnchor by rememberSaveable { mutableStateOf("") }
    var focusedSelection by remember { mutableStateOf<String?>(null) }
    var clearDialog by remember { mutableStateOf(false) }
    var clearing by remember { mutableStateOf(false) }
    val first = remember { FocusRequester() }
    val songFocus = remember { FocusRequester() }
    val groupFocus = remember { FocusRequester() }
    val list = rememberLazyListState()
    val groupList = rememberLazyListState()
    BackHandler {
        if (selectedGroup != null) { selectedGroup = null; selectedGroupLocation = ""; selectedGroupSecondary = ""; selectedGroupYear = 0; offset = 0 }
        else if (selected.isNotBlank()) { anchor = selected; selected = ""; selectedGroup = null; selectedGroupLocation = ""; selectedGroupSecondary = ""; selectedGroupYear = 0; offset = 0 }
        else onRootBack()
    }
    LaunchedEffect(revision, selected, appliedQuery, offset, groupOffset, descending, songSort, onlyAvailable, view, selectedGroup, selectedGroupSecondary, selectedGroupYear, selectedGroupLocation, live?.status, inputMode) {
        val id = selected; val text = appliedQuery; val start = offset; val reverse = descending; val available = onlyAvailable
        val mode = view; val group = selectedGroup; val groupSecondary = selectedGroupSecondary; val groupYear = selectedGroupYear; val groupLocation = selectedGroupLocation; val groupStart = groupOffset
        val loaded = withContext(Dispatchers.IO) {
            val configured = MusicLocations(context).all().map { it.id to it.name }
            IndexLoad((configured + index.locations()).distinctBy { it.first },
                if (id.isBlank() || mode != "songs" && group == null) emptyList() else index.page(id, text, start, reverse, available,
                    artist = group.takeIf { mode == "artists" }, album = group.takeIf { mode == "albums" }, albumArtist = groupSecondary,
                    albumYear = groupYear, albumLocation = groupLocation.takeIf { mode == "albums" }, sort = if (mode == "artists") "artist" else if (mode == "albums") "album" else songSort),
                if (id.isBlank() || mode == "songs" || group != null) emptyList() else index.groups(id, if (mode == "artists") "artist" else "album", text, reverse, available, groupStart),
                if (id.isBlank()) 0 else index.count(id), if (id.isBlank()) null else index.latest(id),
                if (id.isBlank() || mode == "songs") 0 else index.groupCount(id, if (mode == "artists") "artist" else "album", text, available))
        }
        val lastGroupOffset = ((loaded.groupCount - 1).coerceAtLeast(0) / 100) * 100
        if (groupOffset > lastGroupOffset && mode != "songs" && group == null) { groupOffset = lastGroupOffset; return@LaunchedEffect }
        locations = loaded.locations; rows = loaded.rows; groups = loaded.groups; count = loaded.count; scan = loaded.scan; groupCount = loaded.groupCount
        val focusKey = "$selected/$view/${selectedGroup != null}/$selectedGroup/$selectedGroupSecondary/$selectedGroupYear/$selectedGroupLocation/$groupOffset/$inputMode"
        if (focusedSelection != focusKey) {
            withFrameNanos { }
            val target = rows.indexOfFirst { it.media.id == songAnchor }
            if (selected.isNotBlank() && view != "songs" && selectedGroup == null && groups.isNotEmpty()) {
                val groupTarget = groups.indexOfFirst { it.focusKey() == groupAnchor }.coerceAtLeast(0)
                groupList.scrollToItem(groupTarget); withFrameNanos { }; runCatching { groupFocus.requestFocus() }
            } else if (selected.isNotBlank() && target >= 0) {
                if (list.layoutInfo.visibleItemsInfo.none { it.key == songAnchor }) list.scrollToItem(target)
                withFrameNanos { }; runCatching { songFocus.requestFocus() }
            } else runCatching { first.requestFocus() }
            focusedSelection = focusKey
        }
    }
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text("索引曲库 · 歌曲和分组每页最多 100 项 · 服务器文件保留在原位置")
        if (message.isNotBlank()) Text(message)
        if (selected.isBlank()) {
            val kinds = remember(locations) { MusicLocations(context).all().associate { it.id to it.kind } }
            val localRows = locations.filter { it.first == "local" || kinds[it.first] == "saf" }
            val networkRows = locations.filterNot { it in localRows }
            LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            item { TvAction("全部位置 · 跨本地与网络曲库", Modifier.fillMaxWidth().then(if (anchor.isBlank()) Modifier.focusRequester(first) else Modifier)) { selected = "*"; offset = 0; groupOffset = 0; groupAnchor = ""; songAnchor = "" } }
            if (localRows.isNotEmpty()) item { Text("本地 · USB／内部存储", color = MaterialTheme.colorScheme.primary, fontSize = 17.sp) }
            items(localRows, key = { "local:${it.first}" }) { item -> TvAction("索引位置 · ${item.second}", Modifier.fillMaxWidth().then(if (item.first == anchor) Modifier.focusRequester(first) else Modifier)) { selected = item.first; offset = 0; groupOffset = 0; groupAnchor = ""; songAnchor = "" } }
            if (networkRows.isNotEmpty()) item { Text("网络 · SMB／WebDAV", color = MaterialTheme.colorScheme.primary, fontSize = 17.sp) }
            items(networkRows, key = { "net:${it.first}" }) { item -> TvAction("索引位置 · ${item.second}", Modifier.fillMaxWidth().then(if (item.first == anchor) Modifier.focusRequester(first) else Modifier)) { selected = item.first; offset = 0; groupOffset = 0; groupAnchor = ""; songAnchor = "" } }
            }
        } else {
            Text("${locations.firstOrNull { it.first == selected }?.second ?: "全部位置"} · 缓存记录 $count 首 · ${if (selected == "*") "跨位置视图 · 索引请进入具体位置" else scanLabel(live?.takeIf { it.locationId == selected && indexer.running(selected) } ?: scan)}")
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                TvAction("返回索引位置", Modifier.focusRequester(first)) { anchor = selected; selected = ""; selectedGroup = null; selectedGroupLocation = ""; selectedGroupSecondary = ""; selectedGroupYear = 0; offset = 0 }
                TvAction("刷新索引列表") { revision++ }
                if (selected != "*") {
                    TvAction("后台索引此位置") {
                        runCatching { indexer.start(selected) }.onSuccess { message = "后台索引已启动，可继续浏览和播放" }.onFailure { message = it.message.orEmpty() }
                    }
                    TvAction("取消索引") { indexer.cancel(selected) }
                    TvAction("清除此位置索引") { if (indexer.running(selected)) message = "请先取消索引并等待任务结束" else clearDialog = true }
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                TvAction(if (view == "songs") "歌曲 · 当前" else "歌曲") { view = "songs"; selectedGroup = null; selectedGroupLocation = ""; selectedGroupSecondary = ""; selectedGroupYear = 0; offset = 0; groupOffset = 0; groupAnchor = "" }
                TvAction(if (view == "albums") "专辑 · 当前" else "专辑") { view = "albums"; selectedGroup = null; selectedGroupLocation = ""; selectedGroupSecondary = ""; selectedGroupYear = 0; offset = 0; groupOffset = 0; groupAnchor = "" }
                TvAction(if (view == "artists") "歌手 · 当前" else "歌手") { view = "artists"; selectedGroup = null; selectedGroupLocation = ""; selectedGroupSecondary = ""; selectedGroupYear = 0; offset = 0; groupOffset = 0; groupAnchor = "" }
            }
            if (selectedGroup != null) {
                val source = if (view == "albums" && selected == "*") " · ${locations.firstOrNull { it.first == selectedGroupLocation }?.second ?: "失联位置"}" else ""
                Text("当前：${selectedGroup?.ifBlank { "未知歌手" }}$source")
            }
            if (view == "songs") FlowRow(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf("title" to "曲名", "artist" to "歌手", "album" to "专辑曲序", "added" to "最近添加").forEach { (key, label) ->
                    TvAction("歌曲排序：$label${if (songSort == key) " · 当前" else ""}", selected = songSort == key) {
                        songSort = key; descending = key == "added"; offset = 0
                    }
                }
            }
            if (view == "songs" && songSort == "added") Text("按本机首次索引时间排序；旧记录时间未知排在后面，刷新不会改变首次添加时间。")
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                InputField(query, { query = it }, "搜索曲名、歌手或专辑", Modifier.weight(1f))
                TvAction("搜索曲库") { appliedQuery = query; offset = 0; groupOffset = 0; groupAnchor = "" }
                TvAction(if (descending) "当前视图降序" else "当前视图升序") { descending = !descending; offset = 0; groupOffset = 0; groupAnchor = "" }
                TvAction(if (onlyAvailable) "仅可用记录" else "包含失联记录") { onlyAvailable = !onlyAvailable; offset = 0; groupOffset = 0; groupAnchor = "" }
            }
            Text("离线索引可浏览，未缓存音频需要重新连接。无法读取的标签显示未知，曲名回退为文件名。")
            if (view != "songs" && selectedGroup == null) LazyColumn(Modifier.weight(1f), state = groupList, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                items(groups, key = { it.focusKey() }) { group ->
                    val identity = listOf(if (view == "albums" && selected == "*") locations.firstOrNull { it.first == group.locationId }?.second ?: "失联位置" else "", group.secondary, group.year.takeIf { it > 0 }?.toString().orEmpty()).filter(String::isNotBlank).joinToString(" · ")
                    val restore = group.focusKey() == groupAnchor || groups.none { it.focusKey() == groupAnchor } && group == groups.firstOrNull()
                    TvAction("${if (view == "albums") "专辑" else "歌手"} · ${group.name.ifBlank { "未知歌手" }}${if (identity.isBlank()) "" else " · $identity"} · ${group.count} 首", Modifier.fillMaxWidth().then(if (restore) Modifier.focusRequester(groupFocus) else Modifier)
                        .onFocusChanged { if (it.isFocused) groupAnchor = group.focusKey() }) {
                        groupAnchor = group.focusKey()
                        selectedGroup = group.name; selectedGroupLocation = group.locationId; selectedGroupSecondary = group.secondary; selectedGroupYear = group.year; offset = 0
                    }
                }
            } else LazyColumn(Modifier.weight(1f), state = list, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                items(rows, key = { it.media.id }) { song ->
                    val details = listOf(if (view == "songs" && songSort == "added") if (song.addedAt == 0L) "首次添加时间未知" else "添加于 ${java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.SHORT, java.text.DateFormat.SHORT).format(java.util.Date(song.addedAt))}" else "", song.media.artist, song.media.album, song.media.format, song.media.durationMs.takeIf { it > 0 }?.let(::timeLabel).orEmpty()).filter(String::isNotBlank).joinToString(" · ")
                    MediaCard(song.media.copy(remark = (if (song.available) "" else "失联 · ") + details), true, Modifier.fillMaxWidth().then(if (song.media.id == songAnchor) Modifier.focusRequester(songFocus) else Modifier)) {
                        val location = runCatching { MusicLocations(context).get(song.media.sourceId) }.getOrNull()
                        if (!song.available) message = "文件已失联，请重新索引或重绑位置"
                        else if (location == null || location.kind == "saf" && !location.enabled) message = "来源未连接，离线索引不能直接播放"
                        else if (location.kind != "saf" && (!location.enabled || location.root.isBlank())) message = "来源未连接，离线索引不能直接播放"
                        else {
                            songAnchor = song.media.id
                            val media = song.media.copy(locationPath = song.media.locationPath.ifBlank { song.path })
                            play(media, media.lines.first().episodes.first())
                        }
                    }
                }
            }
            if (view == "songs" || selectedGroup != null) Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                TvAction("上一百首") { offset = (offset - 100).coerceAtLeast(0) }
                Text("第 ${offset / 100 + 1} 页 · 本页 ${rows.size} 首")
                TvAction("下一百首") { if (rows.size == 100) offset += 100 }
            }
            else Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                TvAction("上一页分组") { groupAnchor = ""; groupOffset = (groupOffset - 100).coerceAtLeast(0) }
                Text("第 ${groupOffset / 100 + 1} / ${((groupCount + 99) / 100).coerceAtLeast(1)} 页 · 共 $groupCount 组")
                TvAction("下一页分组") { if (groupOffset.toLong() + 100 < groupCount) { groupAnchor = ""; groupOffset += 100 } }
            }
        }
    }
    if (clearDialog) TvDialog(onDismissRequest = { if (!clearing) clearDialog = false }) {
        val cancel = remember { FocusRequester() }
        Column(Modifier.widthIn(max = 700.dp).background(MaterialTheme.colorScheme.surface).padding(24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("清除此位置本机索引？")
            Text("只清除当前音乐位置的索引和扫描记录，保留连接、凭证、歌单、队列及服务器文件。已删除位置的离线索引也可以在这里清除。")
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                TvAction("取消", Modifier.focusRequester(cancel)) { if (!clearing) clearDialog = false }
                TvAction("确认清除此位置索引") {
                    if (!clearing) {
                        clearing = true
                        val id = selected
                        coroutineScope.launch {
                            try { withContext(Dispatchers.IO) { index.clear(id) }; clearDialog = false; revision++; message = "本机索引已清除，服务器文件保留" }
                            catch (cancelled: CancellationException) { throw cancelled }
                            catch (_: Exception) { message = "索引清理失败，请重试"; clearDialog = false }
                            finally { clearing = false }
                        }
                    }
                }
            }
        }
        LaunchedEffect(Unit) { cancel.requestFocus() }
    }
}

@Composable internal fun MusicScanActions(locationId: String, directory: String) {
    val indexer = (LocalContext.current.applicationContext as FreedeskApplication).musicIndexer
    val active by indexer.state.collectAsState()
    var message by remember { mutableStateOf("") }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            TvAction("后台索引当前目录") { runCatching { indexer.start(locationId, directory) }.onSuccess { message = "已启动当前目录索引，可继续播放" }.onFailure { message = it.message.orEmpty() } }
            if (indexer.running(locationId)) TvAction("取消目录索引") { indexer.cancel(locationId) }
        }
        Text(active?.takeIf { it.locationId == locationId }?.let(::scanLabel) ?: message.ifBlank { "索引为独立操作，不自动扫描整个服务器" })
    }
}
