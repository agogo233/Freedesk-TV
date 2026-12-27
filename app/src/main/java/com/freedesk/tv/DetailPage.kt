package com.freedesk.tv

import android.annotation.SuppressLint
import android.view.ViewGroup
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.focusable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.focusRestorer
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.tv.material3.*
import coil.compose.AsyncImage
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

@Composable internal fun DetailPage(state: AppState, model: AppModel, focus: FocusRequester, play: (Media, Episode, String) -> Unit, controller: androidx.media3.session.MediaController? = null, onClose: () -> Unit = model::closeDetail) {
    val media = state.detail ?: return
    val history = state.history.firstOrNull { it.media.id == media.id }
    val resume = remember(media.lines, history?.line, history?.episode) { resumeSelection(media, history) }
    var lineName by rememberSaveable(media.id) { mutableStateOf(media.lines.getOrNull(resume.first.coerceAtLeast(0))?.name.orEmpty()) }
    var lineFirstEpisode by rememberSaveable(media.id) { mutableStateOf(media.lines.getOrNull(resume.first.coerceAtLeast(0))?.episodes?.firstOrNull()?.let(::episodeKey).orEmpty()) }
    val line = remember(media.lines, lineName, lineFirstEpisode) {
        media.lines.firstOrNull { it.name == lineName && it.episodes.firstOrNull()?.let(::episodeKey) == lineFirstEpisode }
            ?: media.lines.firstOrNull { it.name == lineName } ?: media.lines.firstOrNull()
    }
    val episodes = line?.episodes.orEmpty()
    val prefetchEpisode = remember(episodes, history?.episode) {
        history?.let { saved -> episodes.firstOrNull { it.name == saved.episode } } ?: episodes.firstOrNull()
    }
    // 停留详情页 250ms 后静默预热首集/续播集链接解析与 DNS，点击播放即刻出帧。
    LaunchedEffect(controller, media.id, media.sourceId, line?.name, prefetchEpisode?.url) {
        val target = prefetchEpisode ?: return@LaunchedEffect
        val activeController = controller ?: return@LaunchedEffect
        kotlinx.coroutines.delay(250)
        runCatching {
            activeController.sendCustomCommand(
                androidx.media3.session.SessionCommand(PREFETCH_PLAYBACK, android.os.Bundle.EMPTY),
                android.os.Bundle().apply {
                    putString("sourceId", media.sourceId)
                    putString("episodeUrl", target.url)
                    putString("episodeName", target.name)
                    putString("line", line?.name.orEmpty())
                },
            )
        }
    }
    var descending by rememberSaveable(media.id) { mutableStateOf(false) }
    var section by rememberSaveable(media.id) { mutableIntStateOf(resume.second.coerceAtLeast(0) / EPISODES_PER_PAGE) }
    var restoreKey by rememberSaveable(media.id) { mutableStateOf("") }
    var lastEpisode by rememberSaveable(media.id) { mutableStateOf("") }
    var lastEpisodeIndex by rememberSaveable(media.id) { mutableIntStateOf(-1) }
    var summaryOpen by rememberSaveable(media.id) { mutableStateOf(false) }
    var fastSwitchOpen by rememberSaveable(media.id) { mutableStateOf(false) }
    var configWebOpen by rememberSaveable(media.id) { mutableStateOf(false) }
    var configQrOpen by rememberSaveable(media.id) { mutableStateOf(false) }
    val localConfigUrl = remember(media.summary, media.title) {
        extractLocalConfigUrl(media.summary) ?: extractLocalConfigUrl(media.title)
    }
    if (localConfigUrl != null) {
        val app = LocalContext.current.applicationContext as? FreedeskApplication
        DisposableEffect(localConfigUrl, app) {
            val releaseKeepAlive = app?.sourceRuntime?.acquireKeepAlive()
            onDispose { releaseKeepAlive?.invoke() }
        }
    }
    var titleTruncated by remember(media.title) { mutableStateOf(false) }
    var summaryTruncated by remember(media.summary) { mutableStateOf(false) }
    var restoreSummaryFocus by remember { mutableStateOf(false) }
    val display = LocalTvDisplay.current
    val availableWidth = display.layoutWidth - 96f
    val episodesPerRow = when {
        display.userLargeText || availableWidth < 460f -> 2
        availableWidth < 680f -> 3
        availableWidth < 940f -> 4
        else -> 5
    }
    val window = remember(episodes, descending, section) { episodeWindow(episodes, descending, section) }
    val episodeRows = remember(window, episodesPerRow) { window.entries.chunked(episodesPerRow) }
    val list = rememberLazyListState()
    val scope = rememberCoroutineScope()
    val firstEpisodeFocus = remember { FocusRequester() }
    val sortFocus = remember { FocusRequester() }
    val previousSectionFocus = remember { FocusRequester() }
    val nextSectionFocus = remember { FocusRequester() }
    val summaryFocus = remember { FocusRequester() }
    val windowFocused = LocalWindowInfo.current.isWindowFocused
    var pagerAnchor by remember { mutableStateOf(sortFocus) }
    val restoreEpisode = remember(window, restoreKey) {
        if (restoreKey.isEmpty()) null else window.entries.firstOrNull { episodeKey(it) == restoreKey }
    }
    // Keep the overview slot stable when text measurement reveals a reading action.
    val summaryRows = (if (history != null && resume.second < 0) 1 else 0) + (if (localConfigUrl != null) 1 else 0)
    LaunchedEffect(Unit) {
        snapshotFlow { list.layoutInfo.totalItemsCount }.first { it > 0 }
        if (restoreEpisode != null) {
            val row = window.entries.indexOf(restoreEpisode) / episodesPerRow
            list.scrollToItem(3 + summaryRows + row)
        } else if (list.layoutInfo.visibleItemsInfo.none { it.index == 0 }) {
            list.scrollToItem(0)
        }
        withFrameNanos { }
        focus.requestFocus()
    }
    LaunchedEffect(summaryOpen, windowFocused) {
        if (!summaryOpen && restoreSummaryFocus && windowFocused) {
            withFrameNanos { }
            summaryFocus.requestFocus()
            restoreSummaryFocus = false
        }
    }
    LazyColumn(state = list, contentPadding = PaddingValues(6.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item {
            val current = remember(episodes, history?.episode) {
                history?.let { saved -> episodes.firstOrNull { it.name == saved.episode } } ?: episodes.firstOrNull()
            }
            val action = when {
                current == null -> "暂无可播放剧集"
                history == null -> "立即播放"
                resume.second < 0 -> "从首集播放"
                current.name.length > 12 -> "继续播放"
                else -> "继续 ${current.name}"
            }
            val canCrossSearch = media.domain != "live" && media.title.isNotBlank() &&
                state.contentSources.any { it.enabled && it.supported && it.searchable && it.id != media.sourceId }
            val panConfigSource = remember(state.sources, media.sourceId) {
                val mediaOrigin = state.sources.firstOrNull { it.id == media.sourceId }?.origin.orEmpty()
                findPanConfigSource(state.sources, preferredOrigin = mediaOrigin)
            }
            val isConfigOnlyDetail = localConfigUrl != null && current == null
            val sourceName = remember(media.sourceId, state.sources) {
                cleanSourceTitleForDisplay(state.sources.firstOrNull { it.id == media.sourceId }?.name.orEmpty())
            }
            val badges = remember(media, sourceName) {
                listOf(sourceName, media.vodYear, media.vodArea, media.vodType, media.remark)
                    .map(String::trim).filter(String::isNotBlank).distinct()
            }
            TvSurfaceCard(focused = false, modifier = Modifier.fillMaxWidth(), cornerRadius = 16.dp) {
                val narrowDetail = availableWidth < 520f
                Row(
                    Modifier.fillMaxWidth().padding(if (narrowDetail) 14.dp else 18.dp),
                    horizontalArrangement = Arrangement.spacedBy(if (narrowDetail) 12.dp else 20.dp),
                    verticalAlignment = Alignment.Top,
                ) {
                    val context = LocalContext.current
                    if (media.poster.isNotBlank()) {
                        val size = if (display.lowPower) 192 else 360
                        val poster = remember(context, media.poster, size) {
                            buildPosterImageRequest(context, media.poster, size, size * 3 / 2)
                        }
                        var posterLoaded by remember(media.poster) { mutableStateOf(false) }
                        val placeholderBg = if (LocalTvPalette.current.isDark) Raised else Color(0xFFDCE6F0)
                        Box(
                            Modifier
                                .width(if (display.largeText || narrowDetail) 112.dp else 184.dp)
                                .aspectRatio(2f / 3f)
                                .clip(RoundedCornerShape(12.dp))
                                .background(placeholderBg)
                                .border(1.dp, SubtleOutline, RoundedCornerShape(12.dp)),
                            contentAlignment = Alignment.Center,
                        ) {
                            if (!posterLoaded) {
                                ActionIcon(ActionGlyph.FILM, Muted, Modifier.size(34.dp))
                            }
                            AsyncImage(
                                model = poster,
                                contentDescription = null,
                                modifier = Modifier.fillMaxSize(),
                                contentScale = ContentScale.Crop,
                                onSuccess = { posterLoaded = true },
                            )
                        }
                    }
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text(
                            media.title,
                            color = Ink,
                            fontSize = if (display.largeText) 26.sp else 30.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            onTextLayout = { titleTruncated = it.hasVisualOverflow },
                        )
                        if (badges.isNotEmpty()) {
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                badges.forEach { tag ->
                                    val highlight = tag.contains("4K", true) || tag.contains("HDR", true) ||
                                        tag.contains("原盘") || tag.contains("臻彩") || tag.contains("杜比")
                                    TvBadgePill(tag, tint = if (highlight) Amber else Muted, solidTint = highlight)
                                }
                            }
                        }
                        if (history != null) {
                            Text(
                                "上次看到 ${history.episode} · ${timeLabel(history.position)}",
                                color = Amber,
                                fontSize = 15.sp,
                                fontWeight = FontWeight.Medium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        val cleanSummary = remember(media.summary) { CatalogParser.summaryText(media.summary) }
                        val compactSummary = remember(cleanSummary) {
                            if ('\n' in cleanSummary) cleanSummary.replace('\n', ' ').replace(Regex(" {2,}"), " ").trim()
                            else cleanSummary
                        }
                        if (compactSummary.isNotBlank()) {
                            Text(
                                compactSummary,
                                color = Muted,
                                fontSize = 15.sp,
                                lineHeight = 22.sp,
                                maxLines = 3,
                                overflow = TextOverflow.Ellipsis,
                                onTextLayout = { summaryTruncated = it.hasVisualOverflow },
                            )
                        }
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            if (!isConfigOnlyDetail) {
                                TvAction(
                                    action,
                                    if (restoreEpisode == null && current != null) Modifier.focusRequester(focus) else Modifier,
                                    enabled = current != null,
                                    primary = true,
                                    glyph = ActionGlyph.PLAY,
                                ) { current?.let { restoreKey = ""; play(media, it, line?.name.orEmpty()) } }
                            }
                            if (localConfigUrl != null) {
                                if (panConfigSource != null) {
                                    TvAction("原生网盘扫码配置", if (restoreEpisode == null && current == null) Modifier.focusRequester(focus) else Modifier, primary = current == null, glyph = ActionGlyph.QR) {
                                        model.openPanConfigCenter(
                                            source = panConfigSource,
                                            initialProvider = inferInitialPanProvider(media.title),
                                            fallbackWebUrl = localConfigUrl,
                                        )
                                    }
                                }
                                TvAction("打开网页配置中心", if (restoreEpisode == null && current == null && panConfigSource == null) Modifier.focusRequester(focus) else Modifier, primary = current == null && panConfigSource == null) { configWebOpen = true }
                                TvAction("扫码配置", glyph = ActionGlyph.QR) { configQrOpen = true }
                            }
                            if (canCrossSearch && !isConfigOnlyDetail) {
                                TvAction(
                                    "快速换源",
                                    if (restoreEpisode == null && current == null && localConfigUrl == null) Modifier.focusRequester(focus) else Modifier,
                                    primary = current == null && localConfigUrl == null,
                                ) { fastSwitchOpen = true }
                                TvAction("全站搜索") {
                                    val origin = state.sources.firstOrNull { it.id == media.sourceId }?.origin.orEmpty()
                                    model.searchMediaAcrossSources(media.title, preferredOrigin = origin)
                                }
                            }
                            if (!isConfigOnlyDetail) {
                                TvAction(if (state.favorites.any { it.id == media.id }) "取消收藏" else "收藏", if (restoreEpisode == null && episodes.isEmpty() && localConfigUrl == null && !canCrossSearch) Modifier.focusRequester(focus) else Modifier) { model.favorite(media) }
                            }
                            if (titleTruncated || summaryTruncated) {
                                TvAction(if (cleanSummary.isBlank()) "完整片名" else "展开简介", Modifier.focusRequester(summaryFocus)) { summaryOpen = true }
                            }
                            TvAction("返回列表", onClick = onClose)
                        }
                    }
                }
            }
        }
        if (localConfigUrl != null) item {
            TvSurfaceCard(focused = false, modifier = Modifier.fillMaxWidth(), cornerRadius = 14.dp) {
                Row(
                    Modifier.fillMaxWidth().padding(16.dp),
                    horizontalArrangement = Arrangement.spacedBy(18.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    PairingQrCodeCard(localConfigUrl, sizeDp = 156.dp)
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text("网页版配置中心（局域网扫码 / 电视直开）", color = Ink, fontSize = 20.sp, fontWeight = FontWeight.SemiBold)
                        Text(localConfigUrl, color = Amber, fontSize = 16.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        Text("由于插件运行在独立安全进程，无法直接弹出系统窗口。请用手机微信／浏览器扫描左侧二维码打开配置中心，或点击上方「打开网页配置中心」直接在电视内完成设置。", color = Muted, fontSize = 14.sp)
                    }
                }
            }
        }
        if (history != null && resume.second < 0) item {
            TvBadgePill("上次的 ${history.episode} 已不可用，请重新选择剧集。", tint = Amber, solidTint = true)
        }
        if (!(localConfigUrl != null && episodes.isEmpty())) item(key = "detail-lines", contentType = "lines") { LazyRow(modifier = Modifier.focusRestorer(), contentPadding = PaddingValues(horizontal = 4.dp, vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) { items(media.lines, key = { it.name }, contentType = { "line-tab" }) { candidate ->
            TvAction(candidate.name, selected = candidate == line, tabStyle = true) { lineName = candidate.name; lineFirstEpisode = candidate.episodes.firstOrNull()?.let(::episodeKey).orEmpty(); section = 0; restoreKey = ""; lastEpisode = ""; lastEpisodeIndex = -1 }
        } } }
        if (!(localConfigUrl != null && episodes.isEmpty())) item { Row(Modifier.onPreviewKeyEvent { event ->
            if (event.type == KeyEventType.KeyDown && event.key == Key.DirectionDown && window.entries.isNotEmpty()) {
                scope.launch { list.scrollToItem(3 + summaryRows); withFrameNanos { }; firstEpisodeFocus.requestFocus() }; true
            } else false
        }.horizontalScroll(rememberScrollState()).padding(horizontal = 4.dp, vertical = 3.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
            TvAction(if (descending) "剧集：倒序" else "剧集：正序", Modifier.focusRequester(sortFocus).onFocusChanged { if (it.isFocused) pagerAnchor = sortFocus }) {
                descending = !descending
                section = episodePageFor(episodes, descending, lastEpisode, indexHint = lastEpisodeIndex)
            }
            TvAction("上一段", Modifier.focusRequester(previousSectionFocus).onFocusChanged { if (it.isFocused) pagerAnchor = previousSectionFocus }) { section = (window.page - 1).coerceAtLeast(0) }
            TvAction("下一段", Modifier.focusRequester(nextSectionFocus).onFocusChanged { if (it.isFocused) pagerAnchor = nextSectionFocus }) { section = (window.page + 1).coerceAtMost(window.pageCount - 1) }
            TvBadgePill("${window.page + 1} / ${window.pageCount} 段 · 共 ${episodes.size} 集", tint = Ink)
        } }
        if (episodes.isEmpty() && localConfigUrl == null) item {
            StatusPanel(
                if (state.busy && media.lines.isEmpty()) "正在加载播放线路与剧集列表，请稍候…" else "此线路没有可播放剧集",
                loading = state.busy && media.lines.isEmpty(),
            )
        }
        itemsIndexed(episodeRows, key = { _, row -> episodeKey(row.first()) }, contentType = { _, _ -> "ep-row" }) { rowIndex, row -> Row(Modifier.fillMaxWidth().onPreviewKeyEvent { event ->
            if (row.first() == window.entries.firstOrNull() && event.type == KeyEventType.KeyDown && event.key == Key.DirectionUp) {
                scope.launch { list.scrollToItem(2 + summaryRows); withFrameNanos { }; pagerAnchor.requestFocus() }; true
            } else false
        }, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            row.forEachIndexed { column, episode ->
                val key = remember(episode) { episodeKey(episode) }
                TvAction(episode.name, Modifier.weight(1f).then(if (episode == window.entries.firstOrNull()) Modifier.focusRequester(firstEpisodeFocus) else Modifier).then(if (key == restoreKey) Modifier.focusRequester(focus) else Modifier).onFocusChanged {
                    if (it.isFocused) {
                        val offset = window.page * EPISODES_PER_PAGE + rowIndex * episodesPerRow + column
                        lastEpisodeIndex = if (descending) episodes.lastIndex - offset else offset
                        lastEpisode = key
                    }
                }, selected = episode.name == history?.episode && line?.name == history.line, showIcon = false) {
                    restoreKey = key; play(media, episode, line?.name.orEmpty())
                }
            }
            repeat(episodesPerRow - row.size) { Spacer(Modifier.weight(1f)) }
        } }
    }
    if (summaryOpen) DetailSummaryDialog(media) { restoreSummaryFocus = true; summaryOpen = false }
    if (fastSwitchOpen) {
        FastSwitchPanel(
            currentMedia = media,
            currentEpisodeName = prefetchEpisode?.name.orEmpty(),
            currentPositionMs = history?.position ?: 0L,
            inPlayer = false,
            onClose = { fastSwitchOpen = false },
            onSelect = { targetMedia, targetLine, targetEpisode, _ ->
                fastSwitchOpen = false
                play(targetMedia, targetEpisode, targetLine.name)
            },
        )
    }
    if (configQrOpen && localConfigUrl != null) LocalConfigQrDialog(localConfigUrl) { configQrOpen = false }
    if (configWebOpen && localConfigUrl != null) LocalConfigWebDialog(localConfigUrl) { configWebOpen = false }
}

@Composable private fun LocalConfigQrDialog(url: String, close: () -> Unit) {
    val closeFocus = remember { FocusRequester() }
    val compactHeight = LocalTvDisplay.current.compactHeight
    TvDialog(onDismissRequest = close) {
        TvGlassDialogSurface(Modifier.fillMaxWidth().widthIn(max = 560.dp)) {
            Column(
                Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text("手机扫码打开配置中心", color = Ink, fontSize = 22.sp, fontWeight = FontWeight.SemiBold)
                PairingQrCodeCard(url, sizeDp = if (compactHeight) 168.dp else 248.dp)
                Text(url, color = Amber, fontSize = 16.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text("请确保手机与电视处于同一局域网；完成设置后关闭弹窗并刷新页面即可生效。", color = Muted, fontSize = 14.sp)
                TvAction("关闭", Modifier.focusRequester(closeFocus), primary = true, onClick = close)
            }
        }
        LaunchedEffect(Unit) { closeFocus.requestFocus() }
    }
}

@SuppressLint("SetJavaScriptEnabled")
@Composable internal fun LocalConfigWebDialog(url: String, close: () -> Unit) {
    val closeFocus = remember { FocusRequester() }
    var webView by remember { mutableStateOf<WebView?>(null) }
    var currentUrl by remember(url) { mutableStateOf(url) }
    val display = LocalTvDisplay.current
    TvDialog(onDismissRequest = close, properties = androidx.compose.ui.window.DialogProperties(usePlatformDefaultWidth = false), constrainToViewport = false) {
        Box(Modifier.fillMaxSize().tvControlPadding(display), contentAlignment = Alignment.Center) {
            TvGlassDialogSurface(Modifier.fillMaxSize()) {
            Column(
                Modifier.fillMaxSize().padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Column(Modifier.weight(1f)) {
                        Text("配置中心网页", color = Ink, fontSize = 22.sp, fontWeight = FontWeight.SemiBold)
                        Text(currentUrl, color = Muted, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    TvAction("刷新") { webView?.reload() }
                    TvAction("关闭", Modifier.focusRequester(closeFocus), primary = true, onClick = close)
                }
                AndroidView(
                    modifier = Modifier.fillMaxWidth().weight(1f).clip(RoundedCornerShape(10.dp)).background(Color.White),
                    factory = { context ->
                        WebView(context).apply {
                            layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
                            settings.javaScriptEnabled = true
                            settings.domStorageEnabled = true
                            settings.useWideViewPort = true
                            settings.loadWithOverviewMode = true
                            settings.cacheMode = android.webkit.WebSettings.LOAD_NO_CACHE
                            webViewClient = object : WebViewClient() {
                                override fun onPageFinished(view: WebView, finished: String) { currentUrl = finished }
                            }
                            loadUrl(url)
                        }.also { webView = it }
                    },
                    onRelease = { view ->
                        runCatching { view.stopLoading(); view.destroy() }
                        webView = null
                    },
                )
            }
            }
        }
        LaunchedEffect(Unit) { closeFocus.requestFocus() }
    }
}

@Composable private fun DetailSummaryDialog(media: Media, close: () -> Unit) {
    val body = remember { FocusRequester() }
    val dismiss = remember { FocusRequester() }
    val scroll = rememberScrollState()
    val scope = rememberCoroutineScope()
    var reading by remember { mutableStateOf(false) }
    val display = LocalTvDisplay.current
    val cleanSummary = remember(media.summary) { CatalogParser.summaryText(media.summary) }
    TvDialog(close, properties = androidx.compose.ui.window.DialogProperties(usePlatformDefaultWidth = false)) {
        Box(Modifier.fillMaxSize().tvControlPadding(display), contentAlignment = Alignment.Center) {
            TvGlassDialogSurface(Modifier.widthIn(max = 620.dp).heightIn(max = 540.dp).fillMaxWidth()) {
            Column(Modifier.fillMaxWidth().padding(24.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(if (cleanSummary.isBlank()) "完整片名" else "影视简介", color = Ink, fontSize = 22.sp, fontWeight = FontWeight.SemiBold)
                Column(Modifier.weight(1f, fill = false).fillMaxWidth().focusRequester(body).onFocusChanged { reading = it.isFocused }
                    .border(2.dp, if (reading) FocusOutline else Color.Transparent, RoundedCornerShape(8.dp))
                    .onPreviewKeyEvent { event ->
                        if (event.key != Key.DirectionUp && event.key != Key.DirectionDown) false else {
                            if (event.type == KeyEventType.KeyDown) {
                                if (event.key == Key.DirectionDown && !scroll.canScrollForward) dismiss.requestFocus()
                                else scope.launch {
                                    val step = (scroll.viewportSize * .75f).toInt()
                                    val offset = if (event.key == Key.DirectionDown) step else -step
                                    scroll.scrollTo((scroll.value + offset).coerceIn(0, scroll.maxValue))
                                }
                            }
                            true
                        }
                    }.focusable().verticalScroll(scroll).padding(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(media.title, color = Ink, fontSize = 20.sp, fontWeight = FontWeight.SemiBold)
                    if (cleanSummary.isNotBlank()) Text(cleanSummary, color = Muted, fontSize = 17.sp)
                }
                TvAction("关闭", Modifier.focusRequester(dismiss).focusProperties { up = body }, onClick = close)
            }
            }
        }
        LaunchedEffect(Unit) { body.requestFocus() }
    }
}
