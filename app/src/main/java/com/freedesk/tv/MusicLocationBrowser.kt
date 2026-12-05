package com.freedesk.tv

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.tv.material3.Text
import androidx.tv.material3.MaterialTheme
import kotlinx.coroutines.*

@Composable internal fun MusicLocationBrowser(onRootBack: () -> Unit, stop: (String) -> Unit,
                                             batch: (List<Media>, Boolean) -> Unit, startCue: (List<Media>, Int) -> Unit = { songs, index -> batch(songs.drop(index), true) }, play: (Media, Episode) -> Unit,
                                             safRevision: Int = 0, pickSafTree: (String?) -> Unit = {}) {
    val context = LocalContext.current
    val locations = remember { MusicLocations(context) }
    val scope = rememberCoroutineScope()
    val indexer = remember { (context.applicationContext as FreedeskApplication).musicIndexer }
    var rows by remember { mutableStateOf(emptyList<MusicLocation>()) }
    var selectedId by rememberSaveable { mutableStateOf("") }
    var browsing by rememberSaveable { mutableStateOf(false) }
    var anchor by rememberSaveable { mutableStateOf("") }
    var mode by remember { mutableStateOf("") }
    var message by remember { mutableStateOf("") }
    var dialogError by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var focusRevision by remember { mutableIntStateOf(0) }
    val first = remember { FocusRequester() }
    val rowFocus = remember { FocusRequester() }
    val openFocus = remember { FocusRequester() }
    val renameFocus = remember { FocusRequester() }
    val rebindFocus = remember { FocusRequester() }
    val deleteFocus = remember { FocusRequester() }
    var returnFocus by remember { mutableStateOf<FocusRequester?>(null) }
    val selected = rows.firstOrNull { it.id == selectedId }
    suspend fun refresh() { rows = withContext(Dispatchers.IO) { locations.all() } }
    fun mutate(success: String, after: () -> Unit = {}, task: () -> Unit) {
        if (busy) return
        busy = true
        scope.launch {
            try {
                withContext(Dispatchers.IO) { task() }; refresh()
                if (rows.none { it.id == selectedId }) selectedId = ""
                mode = ""; message = success; after(); focusRevision++
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) { message = failure.message?.take(160) ?: "音乐位置操作失败"; dialogError = message }
            finally { busy = false }
        }
    }
    fun closeDialog() { if (!busy) { mode = ""; dialogError = ""; focusRevision++ } }
    fun back() {
        if (busy) return
        when {
            mode.isNotBlank() -> closeDialog()
            browsing -> { browsing = false; scope.launch { refresh(); focusRevision++ } }
            selected != null -> { anchor = selected.id; selectedId = ""; focusRevision++ }
            else -> onRootBack()
        }
    }
    BackHandler { back() }
    LaunchedEffect(Unit) { refresh(); focusRevision++ }
    LaunchedEffect(safRevision) { if (safRevision > 0) { refresh(); focusRevision++ } }
    LaunchedEffect(focusRevision, selectedId, browsing, mode, busy) {
        if (busy || browsing || mode.isNotBlank()) return@LaunchedEffect
        withFrameNanos { }
        val target = returnFocus?.also { returnFocus = null } ?: if (selected != null) openFocus else if (rows.any { it.id == anchor }) rowFocus else first
        runCatching { target.requestFocus() }
    }
    if (browsing && selected != null) key(selected.id) {
        when (selected.kind) {
            "smb" -> NasBrowser(onRootBack = ::back, batch = batch, locationId = selected.id, autoBrowse = true, startCue = startCue, play = play)
            "webdav" -> WebDavBrowser(onRootBack = ::back, batch = batch, locationId = selected.id, autoBrowse = true, startCue = startCue, play = play)
            else -> LocalFileBrowser(safRevision, {}, batch = batch, startCue = startCue, play = play, rootOverride = selected.root,
                rebind = { pickSafTree(selected.id) }, mediaFactory = { entry -> selected.media(entry.uri, entry.name, entry.revision) })
        }
    } else Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        if (message.isNotBlank()) Text(message)
        if (selected == null) {
            Text("音乐位置 · ${rows.size} / 32 · 各位置独立保存凭证与授权")
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                TvAction("添加 SMB 位置", Modifier.focusRequester(first)) { dialogError = ""; mode = "add-smb"; returnFocus = first }
                TvAction("添加 WebDAV 位置") { dialogError = ""; mode = "add-webdav"; returnFocus = first }
                TvAction("添加本地目录（SAF）") { dialogError = ""; pickSafTree(null) }
                TvAction("返回音乐", onClick = ::back)
            }
            LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                items(rows, key = { it.id }) { item ->
                    TvAction("${item.name} · ${item.kindLabel} · ${if (!item.enabled) "已断开" else if (item.root.isBlank()) "未连接" else "已保存连接"}",
                        Modifier.fillMaxWidth().then(if (item.id == anchor) Modifier.focusRequester(rowFocus) else Modifier)) {
                        selectedId = item.id; focusRevision++
                    }
                }
            }
        } else {
            Text(selected.name)
            Text("${selected.kindLabel} · ${if (selected.enabled) "已启用" else "已断开"} · 修改显示名称不改变曲目身份")
            Text("断开保留队列、歌单与索引；删除只删除本机连接与授权，不删除设备文件。")
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                TvAction("打开位置", Modifier.focusRequester(openFocus)) {
                    if (selected.kind == "saf" && selected.root.isBlank()) pickSafTree(selected.id)
                    else mutate("可浏览连接设置", after = { browsing = true }) { locations.enable(selected.id, true) }
                }
                TvAction("重命名位置", Modifier.focusRequester(renameFocus)) { dialogError = ""; mode = "rename"; returnFocus = renameFocus }
                TvAction(if (selected.enabled) "断开位置" else "重新启用") {
                    if (selected.enabled) { stop(selected.id); indexer.cancel(selected.id) }
                    mutate(if (selected.enabled) "已断开，保留本机记录" else "已重新启用") { locations.enable(selected.id, !selected.enabled) }
                }
                TvAction("重绑根目录", Modifier.focusRequester(rebindFocus)) { dialogError = ""; mode = "rebind"; returnFocus = rebindFocus }
                if (!selected.legacy) TvAction("删除位置", Modifier.focusRequester(deleteFocus)) { mode = "delete"; returnFocus = deleteFocus }
                TvAction("返回位置列表", onClick = ::back)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                TvAction("后台索引整个位置") { runCatching { indexer.start(selected.id) }.onSuccess { message = "已启动后台索引，可继续浏览和播放" }.onFailure { message = it.message.orEmpty() } }
                TvAction("取消位置索引") { indexer.cancel(selected.id); message = "已请求取消索引，旧库保留" }
                TvAction("清除本机索引") {
                    if (indexer.running(selected.id)) message = "请先取消索引并等待任务结束"
                    else { mode = "clear-index"; returnFocus = openFocus }
                }
            }
        }
    }
    if (mode.startsWith("add-") || mode == "rename") TextDialog(if (mode == "rename") "重命名位置" else "添加音乐位置", "位置名称", ::closeDialog, { name ->
        val action = mode
        mutate("音乐位置已保存") {
            if (action == "rename" && selected != null) locations.rename(selected.id, name)
            else locations.add(action.removePrefix("add-"), name)
        }
    }, initial = if (mode == "rename") selected?.name.orEmpty() else "", action = "保存位置", error = dialogError)
    if (mode in setOf("delete", "rebind", "clear-index") && selected != null) TvDialog(::closeDialog) {
        val cancel = remember { FocusRequester() }
        Column(Modifier.widthIn(max = 720.dp).background(MaterialTheme.colorScheme.surface).padding(24.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Text(when (mode) { "delete" -> "删除位置 · ${selected.name}"; "clear-index" -> "清除本机索引 · ${selected.name}"; else -> "重绑根目录 · ${selected.name}" })
            if (dialogError.isNotBlank()) Text(dialogError)
            Text(when (mode) { "delete" -> "仅删除此位置及其本机凭证；歌单、队列、收藏和离线索引保留为失联记录。${if (selected.kind == "saf") "同时释放目录授权，不删除设备文件。" else "服务器文件不变。"}"
                "clear-index" -> "只清除此位置的本机曲库索引与扫描记录，保留连接凭证、歌单、队列和${if (selected.kind == "saf") "设备" else "服务器"}文件。"
                else -> if (selected.kind == "saf") "将重新选择系统目录；原曲目按相同相对路径映射，只有确定目录内容对应时才继续。" else "将断开此位置，随后在连接设置中输入新根目录。原曲目按相同相对路径映射；只有确定目录内容对应时才继续。" })
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                TvAction("取消", Modifier.focusRequester(cancel), onClick = ::closeDialog)
                TvAction(when (mode) { "delete" -> "确认删除此位置"; "clear-index" -> "确认清除此位置索引"; else -> "确认重绑根目录" }) {
                    val action = mode
                    if (action == "rebind" && selected.kind == "saf") {
                        if (selected.enabled) { stop(selected.id); indexer.cancel(selected.id) }
                        closeDialog(); pickSafTree(selected.id)
                        return@TvAction
                    }
                    if (action != "clear-index") { stop(selected.id); indexer.cancel(selected.id) }
                    if (action == "delete") { returnFocus = null; anchor = "" }
                    mutate(when (action) { "delete" -> "位置已删除，${if (selected.kind == "saf") "设备" else "服务器"}文件保留"; "clear-index" -> "此位置本机索引已清除，连接与${if (selected.kind == "saf") "设备" else "服务器"}文件保留"; else -> "已允许重绑，请打开位置输入新地址" }) {
                        when (action) { "delete" -> locations.delete(selected.id); "clear-index" -> indexer.index.clear(selected.id); else -> locations.resetRoot(selected.id) }
                    }
                }
            }
        }
        LaunchedEffect(Unit) { cancel.requestFocus() }
    }
}
