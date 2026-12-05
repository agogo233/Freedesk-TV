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

@OptIn(ExperimentalLayoutApi::class)
@Composable fun NasBrowser(onRootBack: () -> Unit = {}, batch: (List<Media>, Boolean) -> Unit = { _, _ -> }, locationId: String = "nas", autoBrowse: Boolean = false,
                           startCue: (List<Media>, Int) -> Unit = { songs, index -> batch(songs.drop(index), true) }, play: (Media, Episode) -> Unit) {
    val context = LocalContext.current
    val locations = remember(context) { MusicLocations(context) }
    val settings = remember(context, locationId) { locations.settings(locationId, "smb") }
    val scope = rememberCoroutineScope()
    var address by remember { mutableStateOf("") }
    var username by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var domain by remember { mutableStateOf("") }
    var currentUrl by rememberSaveable { mutableStateOf("") }
    val location = remember(currentUrl) { runCatching { NasLocation.parse(currentUrl) }.getOrNull() }
    var anchor by rememberSaveable { mutableStateOf("") }
    var cue by rememberSaveable { mutableStateOf("") }
    var entries by remember { mutableStateOf<List<NasEntry>>(emptyList()) }
    var message by remember { mutableStateOf("输入服务器地址；用户名留空表示匿名访问。") }
    var editing by rememberSaveable { mutableStateOf(true) }
    var loading by remember { mutableStateOf(false) }
    var generation by remember { mutableLongStateOf(0) }
    var job by remember { mutableStateOf<Job?>(null) }
    val first = remember { FocusRequester() }
    val userFocus = remember { FocusRequester() }
    val passwordFocus = remember { FocusRequester() }
    val domainFocus = remember { FocusRequester() }
    val connectFocus = remember { FocusRequester() }
    val browseFocus = remember { FocusRequester() }
    val entryFocus = remember { FocusRequester() }
    val directoryPlayFocus = remember { FocusRequester() }
    val list = rememberLazyListState()
    fun browse(target: NasLocation, save: Boolean = false, restoreAnchor: String = "") {
        generation++; job?.cancel()
        val token = generation
        val credentials = NasCredentials(address, username, password, domain)
        loading = true; message = "正在读取目录…"
        job = scope.launch {
            try {
                val result = withContext(Dispatchers.IO) {
                    NasConnection(credentials).use { it.list(target) }.also { currentCoroutineContext().ensureActive(); if (save) settings.save(credentials) }
                }
                if (token == generation) {
                    currentUrl = target.url(); anchor = restoreAnchor
                    entries = result.filter { it.directory || it.isAudio() }; editing = false
                    message = if (entries.isEmpty()) "此目录没有音频或子目录" else "${entries.size} 项 · 只读取当前目录 · ${entries.count { !it.directory && musicFormatIssue(it.name) != null }} 项已识别但不支持"
                    val index = entries.indexOfFirst { it.location.url() == anchor }.coerceAtLeast(0)
                    if (entries.isNotEmpty()) {
                        if (list.layoutInfo.visibleItemsInfo.none { it.index == index }) list.scrollToItem(index)
                        withFrameNanos { }; entryFocus.requestFocus()
                    } else { withFrameNanos { }; browseFocus.requestFocus() }
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { if (token == generation) message = when (e) {
                is com.hierynomus.mssmb2.SMBApiException -> when (e.statusCode) {
                    0xc00000ccL -> "共享名称不存在，请核对地址中服务器后的共享名。"
                    0xc000006dL, 0xc000006aL -> "账号或密码验证失败，请重新录入。"
                    0xc0000022L -> "当前账号没有目录读取权限。"
                    0xc0000034L, 0xc000003aL -> "共享内的目录不存在，请核对音乐子目录。"
                    else -> "服务器拒绝访问（${java.lang.Long.toHexString(e.statusCode)}），请检查共享权限。"
                }
                is NullPointerException -> if (e.stackTrace.any { it.className == "com.hierynomus.smbj.connection.SMBSessionBuilder" && it.methodName == "deriveKey" }) "匿名会话未能建立；可选择访客访问，或填写服务器账号。" else "NAS 内部读取异常，请保留当前目录并重试。"
                else -> "连接失败，请检查网络、地址或凭证。"
            } }
            finally { if (token == generation) loading = false }
        }
    }
    fun up() {
        val current = location ?: return
        val root = runCatching { NasLocation.parse(address) }.getOrNull() ?: return
        if (current != root && root.contains(current)) browse(current.copy(path = current.path.substringBeforeLast('/', "")), restoreAnchor = current.url())
        else onRootBack()
    }
    BackHandler(enabled = !editing) { up() }
    LaunchedEffect(Unit) {
        val saved = withContext(Dispatchers.IO) { runCatching { settings.load() } }
        address = settings.address()
        val credentials = saved.getOrNull()
        credentials?.let { address = it.address; username = it.username; password = it.password; domain = it.domain }
        val root = runCatching { NasLocation.parse(address) }.getOrNull()
        val current = location
        if (cue.isNotBlank() && credentials != null && root != null && current != null && root.contains(current)) editing = false
        else if (!editing && credentials != null && root != null && current != null && root.contains(current)) browse(current, restoreAnchor = anchor)
        else if (autoBrowse && credentials != null && root != null && locations.get(locationId).root.isNotBlank()) {
            val checked = withContext(Dispatchers.IO) { runCatching { locations.playback(locationId, "smb", null).first } }
            if (checked.isSuccess) browse(root) else { message = "保存的连接已变化，请重新连接"; withFrameNanos { }; first.requestFocus() }
        }
        else {
            editing = true; currentUrl = ""; anchor = ""
            if (saved.isFailure) message = "已保存的凭证不可用，请重新录入。"
            withFrameNanos { }; first.requestFocus()
        }
    }
    if (cue.isNotBlank()) CueBrowser(cue, load = { CueRepository.remote(context, locationId, cue) }, close = { cue = ""; location?.let { browse(it, restoreAnchor = anchor) } }, batch = batch, start = startCue)
    else Column(Modifier.then(if (editing) Modifier.verticalScroll(rememberScrollState()) else Modifier), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(message)
        if (loading) TvAction("取消") { generation++; job?.cancel(); loading = false; message = "已取消，保留上次目录。" }
        if (editing) {
            Text("1 · 输入SMB音乐目录")
            InputField(address, { address = it }, "smb://服务器/共享/音乐", Modifier.fillMaxWidth().focusRequester(first).focusProperties { down = userFocus }, keyboardType = androidx.compose.ui.text.input.KeyboardType.Uri)
            Text("2 · 设置访问账号（可匿名时留空）")
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                InputField(username, { username = it }, "用户名（匿名访问留空）", Modifier.fillMaxWidth().focusRequester(userFocus).focusProperties { up = first; right = passwordFocus; down = passwordFocus })
                InputField(password, { password = it }, "密码", Modifier.fillMaxWidth().focusRequester(passwordFocus).focusProperties { up = userFocus; left = userFocus; right = domainFocus; down = domainFocus }, password = true)
                InputField(domain, { domain = it }, "域（可留空）", Modifier.fillMaxWidth().focusRequester(domainFocus).focusProperties { up = passwordFocus; left = passwordFocus; down = connectFocus })
            }
            Text("连接成功后在本机加密保存凭证；不会写入来源配置或报告。")
            Text("3 · 验证目录并保存到本机")
            FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                TvAction("连接并保存", Modifier.focusRequester(connectFocus).focusProperties { up = userFocus }) { runCatching { NasLocation.parse(address) }.onSuccess { browse(it, true) }.onFailure { message = it.message.orEmpty() } }
                TvAction("使用访客账号") { username = "Guest"; password = ""; domain = ""; message = "已选择 Guest 访客账号，按连接后尝试一次。" }
                TvAction("清除保存的凭证") { settings.clear(); password = ""; entries = emptyList(); currentUrl = ""; anchor = ""; message = "已清除保存的凭证。" }
            }
        } else {
            val current = location
            val profile = locations.get(locationId)
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                TvAction("修改连接", Modifier.focusRequester(browseFocus)) { editing = true; scope.launch { withFrameNanos { }; first.requestFocus() } }
                if (current != null) {
                    TvAction("刷新目录") { browse(current, restoreAnchor = anchor) }
                    val root = runCatching { NasLocation.parse(address) }.getOrNull()
                    if (root != null && current.path != root.path) TvAction("上级目录", onClick = ::up)
                }
            }
            Text(current?.path.orEmpty())
            Text("确认打开或播放；返回上级，根目录返回音乐来源。扩展名识别不代表支持解码。")
            if (current != null) MusicScanActions(locationId, profile.copy(root = profile.root.ifBlank { address }).directory(current.url()))
            val songs = entries.filter { !it.directory && !isCueFile(it.name) && musicFormatIssue(it.name) == null }.map { entry ->
                val episode = Episode(entry.name, entry.location.url())
                profile.media(episode.url, entry.name, entry.revision)
            }
            if (!loading && songs.isNotEmpty()) Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                TvAction("播放当前目录", Modifier.focusRequester(directoryPlayFocus).focusProperties { down = entryFocus }) { batch(songs, true) }
                TvAction("当前目录加入队列", Modifier.focusProperties { down = entryFocus }) { batch(songs, false) }
                Text("仅当前层级音频，不包含子目录及不支持格式")
            }
            LazyColumn(Modifier.weight(1f), state = list, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                items(entries, key = { it.location.url() }) { entry ->
                    val target = entries.firstOrNull { it.location.url() == anchor } ?: entries.firstOrNull()
                    val issue = if (entry.directory) null else musicFormatIssue(entry.name)
                    TvAction((if (entry.directory) "目录 · " else if (isCueFile(entry.name)) "CUE · " else if (issue != null) "不支持 · " else "播放 · ") + entry.name, Modifier.fillMaxWidth()
                        .then(if (entry == target) Modifier.focusRequester(entryFocus) else Modifier)
                        .then(if (entry == entries.firstOrNull()) Modifier.focusProperties { up = if (songs.isNotEmpty() && !loading) directoryPlayFocus else browseFocus } else Modifier)) {
                        if (entry.directory) browse(entry.location) else if (isCueFile(entry.name)) { anchor = entry.location.url(); cue = entry.location.url() } else if (issue != null) { message = issue } else {
                            anchor = entry.location.url()
                            val episode = Episode(entry.name, entry.location.url())
                            val media = profile.media(episode.url, entry.name, entry.revision)
                            play(media, episode)
                        }
                    }
                }
            }
        }
    }
}

private fun NasEntry.isAudio() = !directory && (isMusicFile(name) || isCueFile(name))
