package com.freedesk.tv

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.DialogProperties
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionCommand
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.findViewTreeLifecycleOwner
import androidx.tv.material3.Text
import kotlinx.coroutines.*

@Composable internal fun LiveRoutesPanel(media: Media, source: Source?, controller: MediaController?, close: () -> Unit,
    startLine: ((PlayLine, Episode) -> Unit)? = null, inPlayer: Boolean = false) {
    val snapshot by LiveRouting.state.collectAsState()
    val routes = remember(media) { liveRouteSet(media) }
    val active = snapshot?.takeIf { it.channelId == media.id && it.routes == routes }
    val lines = remember(media) { liveRouteEntries(media) }
    val display = LocalTvDisplay.current
    val scope = rememberCoroutineScope()
    val first = remember { FocusRequester() }
    val advancedFocus = remember { FocusRequester() }
    val listState = rememberLazyListState()
    val inputMode = LocalInputModeManager.current.inputMode
    var advanced by remember { mutableStateOf(false) }
    var restoreAdvanced by remember { mutableStateOf(false) }
    var showSamples by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("") }
    fun action(operation: String, value: String = "") {
        val control = controller ?: return
        val itemId = active?.itemId ?: return
        scope.launch {
            message = ""
            try {
                val result = control.sendCustomCommand(SessionCommand(LIVE_ROUTE_ACTION, android.os.Bundle.EMPTY),
                    android.os.Bundle().apply {
                        putString("channel", media.id); putString("routes", routes); putString("itemId", itemId)
                        putString("operation", operation); putString("value", value)
                    })
                message = withContext(Dispatchers.IO) { result.get(6, java.util.concurrent.TimeUnit.SECONDS).extras.getString("message").orEmpty() }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { message = "线路操作未完成，请重试" }
        }
    }
    if (advanced) {
        LiveSpeedPanel(media, source, controller) { advanced = false; restoreAdvanced = true }
        return
    }
    LiveSidePanel(media.title, inPlayer, close, .42f) {
        Text("线路", color = Ink, fontSize = 28.sp)
        Text(media.title, color = Muted, fontSize = 16.sp, maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
        LazyColumn(Modifier.weight(1f).fillMaxWidth(), state = listState, verticalArrangement = Arrangement.spacedBy(8.dp)) {
            item {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("策略", color = Muted, fontSize = 15.sp)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        LiveRouteStrategy.entries.forEach { strategy ->
                            TvAction(strategy.label, if (active?.strategy == strategy) Modifier.focusRequester(first) else Modifier,
                                selected = active?.strategy == strategy, enabled = active != null, showIcon = false,
                                categoryChip = true) { action("strategy", strategy.name) }
                        }
                    }
                }
            }
            item {
                Text(when {
                    active?.locked == true -> "当前线路已锁定"
                    active == null -> "播放频道后可优选线路"
                    lines.size < 2 -> "当前频道只有一条线路"
                    else -> "自动检测 · 每 10 分钟"
                }, color = Muted, fontSize = 15.sp)
                if (media.liveIdentityConflict) Text("频道标识冲突 · 仅手动选择", color = Amber, fontSize = 15.sp)
            }
            itemsIndexed(lines, key = { index, _ -> index }) { index, (line, episode) ->
                val status = active?.lines?.getOrNull(index)
                val quality = when {
                    status != null && status.height > 0 -> "${status.height}p"
                    status != null && status.declaredHeight > 0 -> "标称 ${status.declaredHeight}p"
                    else -> "画质未知"
                }
                val probeMs = status?.probe?.firstByteMs
                val speedHint = probeMs?.let { ms -> "${classifyLatencyTier(ms).label} ${ms}ms" }
                TvAction(line.name.ifBlank { "线路 ${index + 1}" }, Modifier.fillMaxWidth().heightIn(min = 52.dp)
                    .then(if (active == null && index == 0 && startLine != null) Modifier.focusRequester(first) else Modifier),
                    selected = status?.current == true,
                    supportingText = listOfNotNull(quality, (if (active?.playing == true) "正在播放" else "当前线路")
                        .takeIf { status?.current == true }, status?.connection ?: "未测",
                        "下次选台优先".takeIf { status?.nextTunePreferred == true }).joinToString(" · "),
                    endLabel = speedHint,
                    enabled = active != null || startLine != null, contentAlignment = Alignment.CenterStart,
                    showIcon = status?.current == true, glyph = ActionGlyph.PLAY, listRow = true) {
                    if (active != null) action("select", index.toString()) else startLine?.invoke(line, episode)
                }
                if (showSamples) status?.probe?.let { sample ->
                    Text(if (sample.transferMs >= 50) "媒体样本 · 首字节 ${sample.firstByteMs} ms · ${sample.kibPerSecond} KiB/s"
                        else "媒体样本 · 首字节 ${sample.firstByteMs} ms", color = Muted, fontSize = 13.sp)
                }
            }
            if (active?.locked == true) item { TvAction("恢复自动选线") { action("unlock") } }
            if (active?.lines?.any { it.probe != null } == true) item { TvAction(if (showSamples) "隐藏检测详情" else "检测详情") { showSamples = !showSamples } }
            if (source != null) item { TvAction("完整测速", Modifier.focusRequester(advancedFocus)) { advanced = true } }
        }
        val status = message.ifBlank { active?.message.orEmpty() }
        if (status.isNotBlank()) Text(status, color = Amber, fontSize = 15.sp, maxLines = 2)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            TvAction(if (active?.detecting == true) "正在检测…" else "立即检测",
                enabled = active != null && lines.size > 1 && !media.liveIdentityConflict) {
                if (active?.detecting != true) action("probe")
            }
            if (!display.television || inputMode == androidx.compose.ui.input.InputMode.Touch) {
                TvAction("关闭线路", Modifier.then(if (active == null && startLine == null) Modifier.focusRequester(first) else Modifier), onClick = close)
            } else Text("返回键关闭", Modifier.align(Alignment.CenterVertically), fontSize = 14.sp, color = Muted)
        }
        LaunchedEffect(active != null, restoreAdvanced) {
            withFrameNanos { }
            if (restoreAdvanced) { advancedFocus.requestFocus(); restoreAdvanced = false }
            else if (active != null || startLine != null || !display.television) first.requestFocus()
        }
    }
}

@Composable internal fun LiveSpeedPanel(media: Media, source: Source?, controller: MediaController?, close: () -> Unit) {
    val context = LocalContext.current
    val library = (context.applicationContext as FreedeskApplication).library
    val repositories = remember(context) { context.getSharedPreferences("repository-scope", android.content.Context.MODE_PRIVATE) }
    val scope = rememberCoroutineScope()
    val lines = remember(media) { liveRouteEntries(media) }
    val routes = remember(media) { liveRouteSet(media) }
    var results by remember(media, source) { mutableStateOf<Map<Int, LiveSpeed.Result>>(emptyMap()) }
    var activeSet by remember(media, source) { mutableStateOf<Set<Int>>(emptySet()) }
    var message by remember { mutableStateOf("") }
    var job by remember { mutableStateOf<Job?>(null) }
    var playing by remember(controller) { mutableStateOf(controller?.playWhenReady == true) }
    val startFocus = remember { FocusRequester() }
    val lifecycle = LocalView.current.findViewTreeLifecycleOwner()?.lifecycle
    val inputMode = LocalInputModeManager.current.inputMode
    var testedRevision by remember(media, source) { mutableStateOf<Int?>(null) }
    suspend fun valid(revision: Int) = withContext(Dispatchers.IO) {
        source != null && source.enabled && source.kind == -1 && source.id == media.sourceId &&
            (repositories.getStringSet("enabled_origins", null)?.let { source.origin in it }
                ?: repositories.getString("origin", null)?.let { it == source.origin } ?: true) &&
            library.activeRevision(source.origin) == revision &&
            library.source(source.id)?.copy(health = "", checkedAt = 0) == source.copy(health = "", checkedAt = 0)
    }
    fun stop(reason: String) { job?.cancel(); message = reason }
    fun dismiss() { stop("已停止"); close() }
    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_STOP) stop("已离开前台，测速已停止") }
        lifecycle?.addObserver(observer)
        onDispose { lifecycle?.removeObserver(observer) }
    }
    DisposableEffect(controller, media, source) {
        val listener = object : Player.Listener {
            override fun onEvents(player: Player, events: Player.Events) {
                val wasPlaying = playing
                playing = player.playWhenReady
                if (!wasPlaying && playing && job?.isActive == true) stop("已恢复播放，测速已停止")
            }
        }
        controller?.addListener(listener)
        onDispose { controller?.removeListener(listener); job?.cancel() }
    }
    // Revocation also stops an in-flight read, rather than only preventing the next line.
    LaunchedEffect(job, media, source) {
        while (job?.isActive == true) {
            val revision = testedRevision
            if (revision != null && !valid(revision)) { stop("来源已变更或停用，请重新打开"); break }
            delay(100)
        }
    }
    TvDialog(::dismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        PlayerCinemaOverlay {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            TvGlassDialogSurface(Modifier.fillMaxWidth(0.85f).widthIn(max = 820.dp).fillMaxHeight(0.9f)) {
            Column(Modifier.fillMaxSize().padding(22.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("线路测速 · ${media.title}", color = Ink, fontSize = 23.sp, fontWeight = FontWeight.SemiBold)
                LazyColumn(Modifier.weight(1f).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    item { Text("4 路并发测速，每条最多 3.5 秒、全部响应最多 320 KiB。测速只判断连接和样本速率。", color = Muted, fontSize = 15.sp) }
                    item { Text("测速期间暂停播放；恢复播放或关闭面板即停止。结束后保持暂停，不自动换线。", color = Muted, fontSize = 15.sp) }
                    itemsIndexed(lines) { index, (line, episode) ->
                        val result = results[index]
                        var focused by remember { mutableStateOf(false) }
                        val showFocus = focused && LocalWindowInfo.current.isWindowFocused
                        val sample = result?.sample
                        val latencyBadge: Pair<String, Color>? = when {
                            index in activeSet -> "采样中…" to Amber
                            sample != null -> {
                                val tier = classifyLatencyTier(sample.firstByteMs)
                                val color = when (tier) {
                                    LatencyTier.FAST -> Success
                                    LatencyTier.MODERATE -> WarningText
                                    LatencyTier.SLOW -> ErrorText
                                }
                                "${tier.label} · ${sample.firstByteMs} ms" to color
                            }
                            result != null && result.message.isNotBlank() -> "超时/异常" to ErrorText
                            else -> null
                        }
                        Column(
                            Modifier.fillMaxWidth()
                                .clip(RoundedCornerShape(12.dp))
                                .background(if (showFocus) FocusedSurface else Surface)
                                .border(if (showFocus) 2.dp else 1.dp, if (showFocus) FocusOutline else SubtleOutline, RoundedCornerShape(12.dp))
                                .onFocusChanged { focused = it.isFocused }
                                .semantics(mergeDescendants = true) {}
                                .focusable()
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            val name = line.name.ifBlank { "线路 ${index + 1}" }
                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                Text("${index + 1}. $name · ${episode.name}", Modifier.weight(1f), color = Ink, fontSize = 17.sp, fontWeight = FontWeight.Medium, maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                                if (latencyBadge != null) {
                                    Text(
                                        latencyBadge.first,
                                        Modifier.clip(RoundedCornerShape(8.dp)).background(latencyBadge.second.copy(alpha = 0.16f)).padding(horizontal = 8.dp, vertical = 3.dp),
                                        color = latencyBadge.second,
                                        fontSize = 13.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        maxLines = 1,
                                    )
                                }
                            }
                            Text(if (index in activeSet) "正在并发采样…" else sample?.let {
                                "${if (it.segment) "HLS片段" else "HTTP内容"} · 采样 ${it.bytes / 1024} KiB / ${it.transferMs} ms · " +
                                    if (it.transferMs < 50) "样本过短，不估算速率" else "${it.kibPerSecond} KiB/s"
                            } ?: result?.message ?: "尚未测试", color = if (index in activeSet) Amber else Muted, fontSize = 14.sp)
                        }
                    }
                }
                if (message.isNotBlank()) Text(message, color = Amber, fontSize = 15.sp)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    TvAction(if (job?.isActive == true) "停止测速" else if (playing) "暂停并测速" else "开始测速", Modifier.focusRequester(startFocus)) {
                        if (job?.isActive == true) stop("已停止，保留已完成结果")
                        else if (lines.isEmpty()) message = "当前频道没有线路"
                        else {
                            testedRevision = null
                            job = scope.launch {
                                try {
                                    val revision = withContext(Dispatchers.IO) { source?.let { library.activeRevision(it.origin) } }
                                    if (revision == null || !valid(revision)) { message = "来源已变更或停用，请重新打开"; return@launch }
                                    testedRevision = revision
                                    controller?.pause(); results = emptyMap(); message = "4 路并发测速中 · ${lines.size} 条线路"
                                    if (withTimeoutOrNull(2000) { while (controller?.playWhenReady == true) delay(25); true } != true) {
                                        message = "未能暂停播放，测速已停止"; return@launch
                                    }
                                    val currentItem = controller?.currentMediaItem?.mediaId
                                    val startedAt = android.os.SystemClock.elapsedRealtime()
                                    val semaphore = kotlinx.coroutines.sync.Semaphore(4)
                                    val aborted = java.util.concurrent.atomic.AtomicBoolean(false)
                                    coroutineScope {
                                        lines.mapIndexed { index, entry ->
                                            launch {
                                                semaphore.acquire()
                                                try {
                                                    if (aborted.get()) return@launch
                                                    ensureActive()
                                                    if (!valid(revision)) { aborted.set(true); message = "来源已变更或停用，请重新打开"; return@launch }
                                                    if (controller?.currentMediaItem?.mediaId != currentItem) { aborted.set(true); message = "播放线路已变化，测速已停止"; return@launch }
                                                    if (controller?.playWhenReady == true) { aborted.set(true); message = "已恢复播放，测速已停止"; return@launch }
                                                    activeSet = activeSet + index
                                                    val url = entry.second.url
                                                    val result = if (!url.startsWith("http://", true) && !url.startsWith("https://", true))
                                                        LiveSpeed.Result(message = "此协议暂不支持HTTP采样")
                                                    else LiveSpeed.measure(url, SourceHttpRedirects.playbackHeaders(source, url), timeoutMs = 3_500L)
                                                    if (aborted.get() || !valid(revision)) { aborted.set(true); return@launch }
                                                    ensureActive()
                                                    if (controller?.currentMediaItem?.mediaId != currentItem) { aborted.set(true); return@launch }
                                                    results = results + (index to result)
                                                    if (controller != null && currentItem != null && controller.currentMediaItem?.mediaId == currentItem) {
                                                        controller.sendCustomCommand(SessionCommand(LIVE_ROUTE_ACTION, android.os.Bundle.EMPTY),
                                                            android.os.Bundle().apply {
                                                                putString("channel", media.id); putString("routes", routes)
                                                                putString("operation", "recordProbe"); putString("value", index.toString())
                                                                putString("itemId", currentItem)
                                                                result.writeTo(this)
                                                            })
                                                    }
                                                } finally {
                                                    activeSet = activeSet - index
                                                    semaphore.release()
                                                }
                                            }
                                        }.joinAll()
                                    }
                                    if (!aborted.get()) {
                                        val sec = String.format(java.util.Locale.US, "%.1f", (android.os.SystemClock.elapsedRealtime() - startedAt) / 1000.0)
                                        message = "${lines.size} 路并发测速完成（耗时 ${sec}s），保持暂停"
                                    }
                                } finally { activeSet = emptySet() }
                            }
                        }
                    }
                    TvAction("关闭测速", onClick = ::dismiss)
                }
            }
            }
        }
        }
        LaunchedEffect(inputMode) { withFrameNanos { }; startFocus.requestFocus() }
    }
}
