package com.freedesk.tv

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.tv.material3.Text
import kotlinx.coroutines.*
import java.net.URI

@OptIn(ExperimentalLayoutApi::class)
@Composable internal fun WebDavBrowser(onRootBack: () -> Unit, batch: (List<Media>, Boolean) -> Unit, locationId: String = "webdav", autoBrowse: Boolean = false,
                                      startCue: (List<Media>, Int) -> Unit = { songs, index -> batch(songs.drop(index), true) }, play: (Media, Episode) -> Unit) {
    val context = LocalContext.current
    val locations = remember(context) { MusicLocations(context) }
    val settings = remember(context, locationId) { locations.settings(locationId, "webdav") }
    val scope = rememberCoroutineScope()
    var address by remember { mutableStateOf("") }
    var username by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var editing by rememberSaveable { mutableStateOf(true) }
    var current by rememberSaveable { mutableStateOf("") }
    var anchor by rememberSaveable { mutableStateOf("") }
    var cue by rememberSaveable { mutableStateOf("") }
    var entries by remember { mutableStateOf(emptyList<WebDavEntry>()) }
    var message by remember { mutableStateOf("输入 WebDAV 音乐目录；用户名留空表示匿名访问。") }
    var loading by remember { mutableStateOf(false) }
    var generation by remember { mutableLongStateOf(0) }
    var request by remember { mutableStateOf<Job?>(null) }
    val first = remember { FocusRequester() }
    val userFocus = remember { FocusRequester() }
    val passwordFocus = remember { FocusRequester() }
    val connectFocus = remember { FocusRequester() }
    val directoryFocus = remember { FocusRequester() }
    val toolbar = remember { FocusRequester() }
    val entryFocus = remember { FocusRequester() }
    val list = rememberLazyListState()
    fun browse(uri: URI, save: Boolean = false, restore: String = "") {
        request?.cancel(); val token = ++generation
        val credentials = NasCredentials(address, username, password)
        loading = true; message = "正在读取 WebDAV 目录…"
        request = scope.launch {
            try {
                val result = WebDav.list(credentials, uri)
                if (token != generation) return@launch
                if (save) withContext(Dispatchers.IO) { settings.save(credentials) }
                current = uri.toASCIIString(); anchor = restore; entries = result; editing = false
                message = "${result.size} 项 · 可浏览，未索引 · 不修改服务器文件"
                if (result.isNotEmpty()) {
                    list.scrollToItem(result.indexOfFirst { it.uri.toASCIIString() == anchor }.coerceAtLeast(0))
                    withFrameNanos { }; entryFocus.requestFocus()
                } else { withFrameNanos { }; toolbar.requestFocus() }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) { if (token == generation) message = failure.message?.takeIf { it.startsWith("WebDAV") }?.take(160) ?: "WebDAV 连接失败，请检查地址和网络权限" }
            finally { if (token == generation) loading = false }
        }
    }
    fun up() {
        val root = runCatching { WebDav.location(address) }.getOrNull() ?: return
        val location = runCatching { WebDav.location(current) }.getOrNull() ?: return
        if (root.path.trimEnd('/') == location.path.trimEnd('/')) onRootBack()
        else {
            val parent = URI(location.toASCIIString().trimEnd('/').substringBeforeLast('/') + "/")
            if (WebDav.contains(root, parent)) browse(parent, restore = current) else onRootBack()
        }
    }
    BackHandler(enabled = !editing) { if (loading) { generation++; request?.cancel(); loading = false; message = "已取消读取，保留原目录" } else up() }
    LaunchedEffect(Unit) {
        val saved = withContext(Dispatchers.IO) { runCatching { settings.load() } }
        saved.getOrNull()?.let { address = it.address; username = it.username; password = it.password }
        if (cue.isNotBlank() && current.isNotBlank() && saved.getOrNull() != null) editing = false
        else if (!editing && current.isNotBlank()) runCatching { WebDav.location(current) }.onSuccess { browse(it, restore = anchor) }
        else if (autoBrowse && saved.getOrNull() != null && locations.get(locationId).root.isNotBlank()) {
            val checked = withContext(Dispatchers.IO) { runCatching { locations.playback(locationId, "webdav", null).first } }
            val credentials = checked.getOrNull()
            if (credentials != null) browse(WebDav.location(credentials.address)) else { message = "保存的连接已变化，请重新连接"; withFrameNanos { }; first.requestFocus() }
        }
        else { if (saved.isFailure) message = "WebDAV 保存凭证不可用，请重新录入"; withFrameNanos { }; first.requestFocus() }
    }
    if (cue.isNotBlank()) CueBrowser(cue, load = { CueRepository.remote(context, locationId, cue) }, close = { cue = ""; browse(WebDav.location(current), restore = anchor) }, batch = batch, start = startCue)
    else Column(Modifier.then(if (editing) Modifier.verticalScroll(rememberScrollState()) else Modifier), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(message)
        if (loading) TvAction("取消读取") { generation++; request?.cancel(); loading = false; message = "已取消读取，保留原目录" }
        if (editing) {
            Text("1 · 输入WebDAV音乐目录")
            InputField(address, { address = it }, "https://服务器/dav/音乐/", Modifier.fillMaxWidth().focusRequester(first).focusProperties { down = userFocus }, keyboardType = androidx.compose.ui.text.input.KeyboardType.Uri)
            Text("2 · 设置访问账号（可匿名时留空）")
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                InputField(username, { username = it }, "WebDAV 用户名", Modifier.fillMaxWidth().focusRequester(userFocus).focusProperties { up = first; right = passwordFocus; down = passwordFocus })
                InputField(password, { password = it }, "WebDAV 密码", Modifier.fillMaxWidth().focusRequester(passwordFocus).focusProperties { up = userFocus; left = userFocus; down = connectFocus }, password = true)
            }
            Text("凭证在本机加密保存；HTTP 连接会在网络上传输明文凭证，建议使用 HTTPS。")
            Text("3 · 验证目录并保存到本机")
            FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                TvAction("连接并保存", Modifier.focusRequester(connectFocus).focusProperties { up = userFocus }) {
                    runCatching { WebDav.location(address.trimEnd('/') + "/") }.onSuccess { address = it.toASCIIString(); browse(it, save = true) }
                        .onFailure { message = "WebDAV 地址无效，请输入完整目录地址" }
                }
                TvAction("清除保存凭证") { settings.clear(); password = ""; message = "WebDAV 保存凭证已清除，服务器文件保留" }
            }
        } else {
            val profile = locations.get(locationId)
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                TvAction("修改 WebDAV 连接", Modifier.focusRequester(toolbar)) { generation++; request?.cancel(); loading = false; editing = true; scope.launch { withFrameNanos { }; first.requestFocus() } }
                TvAction("刷新目录") { browse(WebDav.location(current), restore = anchor) }
                TvAction("上级目录", onClick = ::up)
            }
            Text(URI(current).path)
            Text("确认打开或播放；返回上级。服务器无 Range 时无法跳转，可从头播放。")
            MusicScanActions(locationId, profile.directory(WebDav.mediaUrl(WebDav.location(current))))
            val songs = entries.filter { !it.directory && !isCueFile(it.uri.path) && musicFormatIssue(it.uri.path) == null }.map { profile.media(WebDav.mediaUrl(it.uri), it.name, it.revision) }
            if (!loading && songs.isNotEmpty()) Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                TvAction("播放当前目录", Modifier.focusRequester(directoryFocus).focusProperties { down = entryFocus }) { batch(songs, true) }
                TvAction("当前目录加入队列") { batch(songs, false) }
            }
            LazyColumn(Modifier.weight(1f), state = list, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                items(entries, key = { it.uri.toASCIIString() }) { entry ->
                    val target = entries.firstOrNull { it.uri.toASCIIString() == anchor } ?: entries.firstOrNull()
                    TvAction((if (entry.directory) "目录 · " else if (isCueFile(entry.uri.path)) "CUE · " else "播放 · ") + entry.name,
                        Modifier.fillMaxWidth().then(if (entry == target) Modifier.focusRequester(entryFocus) else Modifier)
                            .then(if (entry == entries.firstOrNull()) Modifier.focusProperties { up = if (songs.isNotEmpty() && !loading) directoryFocus else toolbar } else Modifier)) {
                        if (entry.directory) browse(entry.uri)
                        else if (isCueFile(entry.uri.path)) { anchor = entry.uri.toASCIIString(); cue = WebDav.mediaUrl(entry.uri) }
                        else {
                            val issue = musicFormatIssue(entry.uri.path)
                            if (issue != null) message = issue
                            else { anchor = entry.uri.toASCIIString(); val media = profile.media(WebDav.mediaUrl(entry.uri), entry.name, entry.revision); play(media, media.lines.first().episodes.first()) }
                        }
                    }
                }
            }
        }
    }
}
