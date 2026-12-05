package com.freedesk.tv.youtube

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.DialogProperties
import androidx.tv.material3.Text
import com.freedesk.tv.Amber
import com.freedesk.tv.Muted
import com.freedesk.tv.Raised
import com.freedesk.tv.InputField
import com.freedesk.tv.TextDialog
import com.freedesk.tv.TvAction
import com.freedesk.tv.TvDialog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/** Catalog state is module-owned. The only host callback yields the existing audio session. */
@Composable
internal fun YouTubeScreen(
    firstAction: FocusRequester,
    memoryState: YouTubeCatalogMemoryState,
    yieldPlayback: () -> Unit,
    catalogOverride: YouTubeCatalog? = null,
    settingsOverride: YouTubeSettings? = null,
) {
    val context = LocalContext.current
    val settings = remember(settingsOverride) { settingsOverride ?: YouTubeSettings(context.applicationContext) }
    val repository = remember(catalogOverride) { catalogOverride ?: YouTubeRepository() }
    val scope = rememberCoroutineScope()
    var request by remember { mutableStateOf<Job?>(null) }
    var generation by remember { mutableIntStateOf(0) }
    var query by rememberSaveable { mutableStateOf("") }
    var section by rememberSaveable { mutableStateOf("videos") }
    var owner by rememberSaveable { mutableStateOf("") }
    var next by rememberSaveable { mutableStateOf("") }
    // Catalog payloads stay in this module-owned, host-retained memory object. They never enter
    // the Activity saved-state Bundle, while state survives switching to another app module.
    var rowsJson by memoryState.rows
    var parents by memoryState.parents
    var catalogLoaded by rememberSaveable { mutableStateOf(false) }
    var restorePending by remember { mutableStateOf(catalogLoaded && !memoryState.routeLoaded) }
    val rows = remember(rowsJson) { decodeItems(rowsJson) }
    val itemFocusRequesters = remember { mutableMapOf<String, FocusRequester>() }
    var busy by remember { mutableStateOf(false) }
    var failedRequest by remember { mutableStateOf<YouTubePageRequest?>(null) }
    var message by remember { mutableStateOf("选择公开热门或输入关键词；也可直接打开视频链接") }
    var settingsOpen by rememberSaveable { mutableStateOf(false) }
    var directOpen by remember { mutableStateOf(false) }
    var detail by remember { mutableStateOf<YouTubeItem?>(null) }
    var playing by remember { mutableStateOf<YouTubeItem?>(null) }
    var apiDraft by remember { mutableStateOf("") }
    var configMessage by remember { mutableStateOf("") }
    var confirmHistoryClear by remember { mutableStateOf(false) }
    val list = rememberLazyGridState()
    fun cancel() { generation++; request?.cancel(); request = null; busy = false }
    fun loadHistory() {
        cancel()
        failedRequest = null; catalogLoaded = true; memoryState.routeLoaded = true
        settingsOpen = false; section = "history"; rowsJson = "[]"; next = ""
        val currentGeneration = generation
        busy = true; message = "正在读取本机记录…"
        request = scope.launch {
            try {
                val encoded = withContext(Dispatchers.IO) { encodeItems(settings.readHistory()) }
                if (currentGeneration == generation) { rowsJson = encoded; message = "仅本机记录，不同步 YouTube 账号" }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { if (currentGeneration == generation) message = "读取本机记录失败，请重试" }
            finally { if (currentGeneration == generation) busy = false }
        }
    }
    fun restoreParent() {
        val snapshot = parents.lastOrNull()?.let(::JSONObject) ?: return
        cancel(); failedRequest = null; parents = parents.dropLast(1); memoryState.routeLoaded = true
        section = snapshot.getString("section"); owner = snapshot.getString("owner"); query = snapshot.getString("query")
        rowsJson = snapshot.getString("rows"); next = snapshot.getString("next"); message = "已返回上一层"
        scope.launch { list.scrollToItem(snapshot.optInt("index"), snapshot.optInt("offset")) }
    }
    fun load(target: String, targetOwner: String = "", append: Boolean = false, nested: Boolean = false,
        retryRequest: YouTubePageRequest? = null) {
        if (nested) parents = (parents + JSONObject().put("section", section).put("owner", owner).put("query", query)
            .put("rows", rowsJson).put("next", next).put("index", list.firstVisibleItemIndex).put("offset", list.firstVisibleItemScrollOffset).toString()).takeLast(3)
        else if (!append && retryRequest == null) parents = emptyList()
        cancel()
        settingsOpen = false
        val requestSnapshot = retryRequest ?: snapshotYouTubePageRequest(target, targetOwner, query, next, append)
        section = requestSnapshot.section; owner = requestSnapshot.owner
        failedRequest = null
        if (!requestSnapshot.append) { rowsJson = "[]"; next = ""; memoryState.routeLoaded = false }
        val currentGeneration = generation
        busy = true; message = "正在连接 YouTube…"
        request = scope.launch {
            try {
                val key = settings.apiKey()
                if (key.isBlank()) { settingsOpen = true; message = "请先配置 YouTube Data API；直接打开视频链接无需该密钥"; return@launch }
                catalogLoaded = true
                val page = repository.page(key, requestSnapshot.section, requestSnapshot.query, requestSnapshot.token, requestSnapshot.owner)
                if (currentGeneration == generation) {
                    rowsJson = encodeItems(((if (requestSnapshot.append) rows else emptyList()) + page.items).distinctBy { it.kind + it.id }.takeLast(200))
                    memoryState.routeLoaded = true
                    next = page.next.takeUnless { it == requestSnapshot.token }.orEmpty()
                    message = if (page.items.isEmpty()) "没有找到可用的公开内容" else "YouTube · ${page.items.size} 项已加载"
                    if (!requestSnapshot.append) list.scrollToItem(0)
                }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) { if (currentGeneration == generation) {
                message = if (failure is java.io.IOException || failure is IllegalArgumentException) failure.message.orEmpty() else "YouTube 配置读取失败，请重新录入"
                if (failure is java.io.IOException) failedRequest = requestSnapshot
            } }
            finally { if (currentGeneration == generation) busy = false }
        }
    }
    LaunchedEffect(firstAction, memoryState.restoreFocusKey) {
        val key = memoryState.restoreFocusKey
        if (key == null) {
            withFrameNanos { }
            firstAction.requestFocus()
        } else {
            val index = rows.indexOfFirst { "${it.kind}:${it.id}" == key }
            if (index >= 0 && list.layoutInfo.visibleItemsInfo.none { it.key == key }) list.scrollToItem(index)
            withFrameNanos { }
            val restored = index >= 0 && runCatching { itemFocusRequesters[key]?.requestFocus() == true }.getOrDefault(false)
            if (!restored) firstAction.requestFocus()
        }
    }
    LaunchedEffect(Unit) {
        if (!restorePending) return@LaunchedEffect
        restorePending = false
        if (section == "history") loadHistory() else load(section, owner)
    }
    DisposableEffect(memoryState) { onDispose { request?.cancel(); memoryState.restoreFocusKey = memoryState.focusedItemKey } }
    val clearItemFocusModifier = Modifier.onFocusChanged { if (it.isFocused) memoryState.focusedItemKey = null }
    BackHandler(enabled = settingsOpen) { settingsOpen = false }
    BackHandler(enabled = parents.isNotEmpty() && !settingsOpen && detail == null && playing == null) { restoreParent() }
    Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text("YouTube", color = Amber, fontSize = 28.sp)
        Text("公开内容 · 官方嵌入播放", color = Muted, fontSize = 15.sp)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TvAction("公开热门", Modifier.focusRequester(firstAction).then(clearItemFocusModifier)) { load("videos") }
            TvAction("本机记录", clearItemFocusModifier, onClick = ::loadHistory)
            TvAction("打开链接", clearItemFocusModifier) { directOpen = true }
            TvAction("模块设置", clearItemFocusModifier) { cancel(); settingsOpen = !settingsOpen }
        }
        if (settingsOpen) {
            LazyColumn(verticalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.weight(1f)) {
                item { Text("YouTube Data API 配置", fontSize = 21.sp) }
                item { Text("搜索与公开目录需要你自己的 API 项目。密钥仅在设备上加密保存，不会交给网页播放器或来源模块。请求发送给 Google；网络需可访问 YouTube。", color = Muted) }
                item { InputField(apiDraft, { apiDraft = it.take(200) }, "录入新的 API 密钥", Modifier.fillMaxWidth(), password = true) }
                item { TvAction("保存 API 配置") { configMessage = runCatching { settings.saveApiKey(apiDraft); apiDraft = ""; "配置已保存" }.getOrElse { "保存失败，请检查密钥格式和设备安全存储" } } }
                item { TvAction("移除 API 配置") { configMessage = runCatching { settings.clearApiKey(); apiDraft = ""; "已移除配置" }.getOrDefault("移除失败，请重试") } }
                item { TvAction("清除本机 YouTube 记录") { confirmHistoryClear = true } }
                item { Text(configMessage, color = Amber) }
                item { Text("官方播放器保留原有标识、控件与广告；部分内容禁止嵌入、未公开或受账号／地区限制。当前不提供账号登录或云端历史同步。", color = Muted) }
            }
        } else {
            Text(when (section) {
                "videos" -> "本机栏目：公开热门"
                "search" -> "本机栏目：搜索结果"
                "channel" -> "本机栏目：频道内容"
                "playlists" -> "本机栏目：频道播放列表"
                "playlistItems" -> "本机栏目：播放列表内容"
                "history" -> "本机播放记录"
                else -> "本机栏目：YouTube"
            }, color = Amber, fontSize = 16.sp)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                InputField(query, { query = it.take(200) }, "搜索 YouTube 视频、频道、播放列表", Modifier.weight(1f))
                TvAction("搜索", clearItemFocusModifier) { if (query.isNotBlank()) load("search") else message = "请输入关键词" }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(message, color = Muted, modifier = Modifier.weight(1f), maxLines = 2)
                if (parents.isNotEmpty()) TvAction("返回上一层", clearItemFocusModifier) { restoreParent() }
                if (!busy) failedRequest?.let { retry ->
                    TvAction("重试上次请求", clearItemFocusModifier) {
                        query = retry.query
                        load(retry.section, retry.owner, retry.append, retryRequest = retry)
                    }
                }
                if (busy) TvAction("取消请求", clearItemFocusModifier) { cancel(); message = "已取消，可重试" }
            }
            LazyVerticalGrid(
                columns = GridCells.Adaptive(260.dp), state = list, modifier = Modifier.weight(1f),
                horizontalArrangement = Arrangement.spacedBy(14.dp), verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                items(rows, key = { it.kind + ":" + it.id }) { item ->
                    val itemKey = item.kind + ":" + item.id
                    val focus = remember(itemKey) { FocusRequester() }
                    DisposableEffect(itemKey, focus) {
                        itemFocusRequesters[itemKey] = focus
                        onDispose { if (itemFocusRequesters[itemKey] === focus) itemFocusRequesters.remove(itemKey) }
                    }
                    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        if (item.thumbnail.isNotBlank()) {
                            coil.compose.AsyncImage(
                                item.thumbnail, item.title,
                                Modifier.fillMaxWidth().aspectRatio(16f / 9f).background(Raised),
                                contentScale = ContentScale.Crop,
                            )
                        } else {
                            Box(Modifier.fillMaxWidth().aspectRatio(16f / 9f).background(Raised), contentAlignment = androidx.compose.ui.Alignment.Center) {
                                Text(when (item.kind) { "channel" -> "YouTube 频道"; "playlist" -> "YouTube 播放列表"; else -> "YouTube 视频" }, color = Muted)
                            }
                        }
                        TvAction(
                            item.title,
                            Modifier.fillMaxWidth().focusRequester(focus).onFocusChanged { if (it.isFocused) memoryState.focusedItemKey = itemKey },
                            supportingText = "${item.channel} · ${when (item.kind) { "channel" -> "频道"; "playlist" -> "播放列表"; else -> "视频" }}",
                        ) {
                            when (item.kind) { "channel" -> load("channel", item.id, nested = true); "playlist" -> load("playlistItems", item.id, nested = true); else -> detail = item }
                        }
                    }
                }
                if (section == "channel" && owner.isNotBlank()) item(span = { GridItemSpan(maxLineSpan) }) { TvAction("该频道的播放列表") { load("playlists", owner, nested = true) } }
                if (!busy && next.isNotBlank()) item(span = { GridItemSpan(maxLineSpan) }) { TvAction("加载下一页", clearItemFocusModifier) { load(section, owner, true) } }
                if (!busy && rows.isEmpty()) item(span = { GridItemSpan(maxLineSpan) }) { Text(if (section == "history") "尚无本机播放记录" else "可选择公开热门、搜索，或直接打开允许嵌入的视频链接。", color = Muted) }
            }
        }
    }
    if (directOpen) TextDialog("打开 YouTube 视频", "https://www.youtube.com/watch?v=… 或视频ID", { directOpen = false }, { value ->
        val id = youtubeVideoId(value)
        if (id == null) message = "请输入有效的 HTTPS YouTube 视频链接或11位视频ID"
        else { directOpen = false; detail = YouTubeItem(id, "YouTube 视频 · $id") }
    }, action = "查看视频")
    detail?.let { video ->
        val playFocus = remember(video.id) { FocusRequester() }
        TvDialog({ detail = null }) {
            Column(Modifier.widthIn(max = 760.dp).background(Raised).padding(24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(video.title, fontSize = 24.sp, maxLines = 3)
                Text(video.channel, color = Muted)
                Text(video.description.ifBlank { "使用官方播放器播放；内容是否可播放由 YouTube 决定。" }, maxLines = 5, color = Muted)
                TvAction("使用官方播放器", Modifier.focusRequester(playFocus)) { yieldPlayback(); playing = video }
                if (video.channelId.matches(Regex("UC[A-Za-z0-9_-]{22}"))) TvAction("查看频道") { detail = null; load("channel", video.channelId, nested = true) }
                TvAction("返回结果") { detail = null }
            }
        }
        LaunchedEffect(video.id, playing) { if (playing == null) { withFrameNanos { }; playFocus.requestFocus() } }
    }
    playing?.let { video ->
        TvDialog({ playing = null }, properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false), constrainToViewport = false) {
            YouTubePlayer(video, onStarted = { settings.enqueueHistory(video) }, onClose = { playing = null })
        }
    }
    if (confirmHistoryClear) TvDialog({ confirmHistoryClear = false }) {
        Column(Modifier.background(Raised).padding(24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("清除本机 YouTube 记录？不会删除影视、直播或音乐记录。")
            TvAction("确认清除", enabled = !busy) {
                busy = true
                scope.launch {
                    try {
                        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { settings.clearHistory() }
                        if (section == "history") rowsJson = "[]"
                        confirmHistoryClear = false; configMessage = "已清除本机记录"
                    } catch (failure: CancellationException) { throw failure }
                    catch (_: Exception) { confirmHistoryClear = false; configMessage = "清除失败，请重试" }
                    finally { busy = false }
                }
            }
            TvAction("取消") { confirmHistoryClear = false }
        }
    }
}

private fun encodeItems(items: List<YouTubeItem>): String = JSONArray(items.map { JSONObject().put("id", it.id).put("title", it.title)
    .put("channel", it.channel).put("channelId", it.channelId).put("thumbnail", it.thumbnail).put("kind", it.kind).put("description", it.description) }).toString()
private fun decodeItems(value: String): List<YouTubeItem> = runCatching {
    val rows = JSONArray(value)
    (0 until rows.length()).map { val row = rows.getJSONObject(it); YouTubeItem(row.getString("id"), row.getString("title"), row.optString("channel"), row.optString("channelId"), row.optString("thumbnail"), row.optString("kind", "video"), row.optString("description")) }
}.getOrDefault(emptyList())
