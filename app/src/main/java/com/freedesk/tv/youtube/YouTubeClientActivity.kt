@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
package com.freedesk.tv.youtube

import android.graphics.Bitmap
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.ui.focus.*
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.gestures.LocalBringIntoViewSpec
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.focused
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.MergingMediaSource
import androidx.media3.ui.PlayerView
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import coil.compose.AsyncImage
import com.freedesk.tv.*
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.collectLatest

/** Only this explicit, non-exported Activity starts the :youtube process. */
class YouTubeClientActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Compose handles inner navigation; Back must never fall through to Activity.finish().
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) { override fun handleOnBackPressed() = Unit })
        setContent {
            val display = rememberTvDisplay()
            if (display != null) TvDisplayTheme(display) {
                @OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
                CompositionLocalProvider(LocalBringIntoViewSpec provides TvPivotBringIntoViewSpec) {
                    val store = remember { YouTubeAccountStore(applicationContext) }
                    YouTubeAccountHost(store) { finish() }
                }
            }
            else YouTubeOpening("正在读取界面设置…") { finish() }
        }
    }
}

@Composable internal fun YouTubeAccountHost(store: YouTubeAccountStore, exit: () -> Unit) {
    var active by remember { mutableStateOf(store.activeAccountId()) }
    var accountEntry by remember { mutableStateOf(false) }
    key(active) { YouTubeClient(store, accountEntry, { id -> accountEntry = true; active = id }, exit) }
}

@Composable internal fun YouTubeClient(store: YouTubeAccountStore, accountEntry: Boolean, accountChanged: (String) -> Unit, exit: () -> Unit) {
    val context = LocalContext.current.applicationContext
    val startup by produceState<YouTubeStartup?>(null, context, store, accountEntry) {
        value = withContext(Dispatchers.IO) {
            android.os.Trace.beginSection("YouTube.restoreCatalog")
            try {
                val accountId = store.activeAccountId()
                val history = YouTubeSettings(context, youtubeAccountStorage(accountId))
                val route = when {
                    accountEntry -> YouTubeRouteState(section = "账号")
                    history.hasRoute() -> history.route()
                    else -> YouTubeRouteState(section = history.startSection())
                }
                YouTubeStartup(accountId, history, route, history.queue(), history.queueIsManual(),
                    if (accountEntry) "" else history.lastVideo(),
                    runCatching { store.authorization(accountId) != null }.getOrDefault(false))
            } finally {
                android.os.Trace.endSection()
            }
        }
    }
    val initial = startup
    if (initial == null) YouTubeOpening("正在恢复页面…", exit)
    else YouTubeClientContent(store, initial, accountChanged, exit)
}

private data class YouTubeStartup(val accountId: String, val history: YouTubeSettings, val route: YouTubeRouteState,
    val queue: List<YouTubeItem>, val manualQueue: Boolean, val resumeVideo: String, val signed: Boolean)

@Composable private fun YouTubeOpening(message: String, exit: () -> Unit) {
    val exitFocus = remember { FocusRequester() }
    Box(Modifier.fillMaxSize().background(Back).tvControlPadding(LocalTvDisplay.current), contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(message, color = Ink)
            TvAction("返回 Freedesk", Modifier.focusRequester(exitFocus), onClick = exit)
        }
    }
    LaunchedEffect(Unit) { exitFocus.requestFocus() }
}

@Composable private fun YouTubeClientContent(store: YouTubeAccountStore, startup: YouTubeStartup, accountChanged: (String) -> Unit, exit: () -> Unit) {
    val context = LocalContext.current
    var startupDiagnostics by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        if (com.freedesk.tv.BuildConfig.DEBUG) startupDiagnostics = withContext(Dispatchers.IO) {
            context.getSharedPreferences("youtube-diagnostics", 0).getBoolean("startupMetrics", false)
        }
    }
    val display = LocalTvDisplay.current
    val auth = remember { YouTubeDeviceAuth(store) }
    val history = startup.history
    val provider = remember { YouTubeTvProvider(context.applicationContext, playbackSettings = history) { auth.accessToken() } }
    val suggestions = remember { YouTubeSuggestions() }
    val savedRoute = startup.route
    val images = remember(display.lowPower) { coil.ImageLoader.Builder(context.applicationContext)
        .memoryCache { coil.memory.MemoryCache.Builder(context).maxSizePercent(if (display.lowPower) 0.04 else 0.08).build() }.diskCache(null).build() }
    DisposableEffect(images) { onDispose { images.shutdown() } }
    val scope = rememberCoroutineScope()
    val owner = LocalLifecycleOwner.current
    var job by remember { mutableStateOf<Job?>(null) }
    var generation by remember { mutableIntStateOf(0) }
    var busy by remember { mutableStateOf(false) }
    var signingOut by remember { mutableStateOf(false) }
    var openingVideoKey by remember { mutableStateOf<YouTubePrepareKey?>(null) }
    var message by remember { mutableStateOf("") }
    var section by remember { mutableStateOf(savedRoute.section) }
    var query by remember { mutableStateOf(savedRoute.query) }
    var searchDraft by remember { mutableStateOf(savedRoute.query) }
    var searchFilter by remember { mutableStateOf(savedRoute.searchFilter) }
    var dramaTopic by rememberSaveable { mutableStateOf(savedRoute.dramaTopic) }
    var dramaRegion by rememberSaveable { mutableStateOf(savedRoute.dramaRegion) }
    var dramaPlaylists by rememberSaveable { mutableStateOf(savedRoute.dramaPlaylists) }
    var searchFilterOpen by remember { mutableStateOf(false) }
    var searchHistoryOpen by remember { mutableStateOf(false) }
    var searchSuggestions by remember { mutableStateOf(emptyList<String>()) }
    var searchSuggestionSource by remember { mutableStateOf("本机建议") }
    var channel by remember { mutableStateOf(savedRoute.channel) }
    var channelTitle by remember { mutableStateOf(savedRoute.channelTitle) }
    var playlist by remember { mutableStateOf(savedRoute.playlist) }
    var playlistTitle by remember { mutableStateOf(savedRoute.playlistTitle) }
    var playlistParent by remember { mutableStateOf(savedRoute.playlistParent) }
    var playlistParentAnchor by remember { mutableStateOf(savedRoute.playlistParentAnchor) }
    var playlistParentRows by remember { mutableStateOf(savedRoute.playlistParentItems) }
    var playlistParentNext by remember { mutableStateOf("") }
    var rows by remember { mutableStateOf(savedRoute.items) }
    var next by remember { mutableStateOf("") }
    var code by remember { mutableStateOf<YouTubeDeviceCode?>(null) }
    var codePlaybackAccess by remember { mutableStateOf(false) }
    var codeRemaining by remember { mutableIntStateOf(0) }
    var authRetryEpoch by remember { mutableIntStateOf(0) }
    var authNeedsRetry by remember { mutableStateOf(false) }
    var accountsOpen by remember { mutableStateOf(false) }
    var media by remember { mutableStateOf<TvPlayback?>(null) }
    var title by remember { mutableStateOf("") }
    var playingItem by remember { mutableStateOf<YouTubeItem?>(null) }
    var playingPreparationKey by remember { mutableStateOf<YouTubePrepareKey?>(null) }
    var playbackQueue by remember { mutableStateOf(startup.queue) }
    var manualQueue by remember { mutableStateOf(startup.manualQueue) }
    var restoredVideo by rememberSaveable { mutableStateOf(startup.resumeVideo) }
    var resumeAt by remember { mutableLongStateOf(0) }
    var restorePaused by remember { mutableStateOf(false) }
    val sleepDeadline = remember { mutableLongStateOf(0) }
    var homeTopic by rememberSaveable { mutableStateOf(savedRoute.topic) }
    var musicTopic by remember { mutableStateOf(savedRoute.musicTopic) }
    var liveTopic by remember { mutableStateOf(savedRoute.liveTopic) }
    var musicFilter by remember { mutableStateOf(savedRoute.musicFilter) }
    var musicFilterOpen by remember { mutableStateOf(false) }
    var subscriptionChannels by rememberSaveable { mutableStateOf(savedRoute.subscriptionChannels) }
    var parentSection by remember { mutableStateOf(savedRoute.parent) }
    var playbackConsentNeeded by remember { mutableStateOf(false) }
    var configOpen by remember { mutableStateOf(false) }
    var settingsOpen by remember { mutableStateOf(false) }
    var sortAtSettingsOpen by remember { mutableStateOf(history.newestFirst()) }
    var anchor by remember { mutableStateOf(savedRoute.anchor) }
    val grid = rememberLazyGridState()
    val catalogRestoreFocus = remember { FocusRequester() }
    var restoreFocus by remember { mutableStateOf(savedRoute.anchor.isNotBlank()) }
    var signed by remember { mutableStateOf(startup.signed) }
    var accountEpoch by remember { mutableIntStateOf(0) }
    var channelParentPage by remember(accountEpoch) { mutableStateOf<YouTubePage?>(null) }
    var channelParentAnchor by remember { mutableStateOf(savedRoute.channelParentAnchor) }
    val catalogCache = remember(accountEpoch) { YouTubePageCache(clock = android.os.SystemClock::elapsedRealtime) }
    val catalogBatcher = remember(accountEpoch) { YouTubeCatalogBatcher() }
    val tailAttempts = remember(section, query, channel, playlist, homeTopic, musicTopic, liveTopic, musicFilter, searchFilter, subscriptionChannels, accountEpoch) { mutableSetOf<String>() }
    DisposableEffect(catalogCache) { onDispose { catalogCache.clear() } }
    DisposableEffect(catalogBatcher) { onDispose { catalogBatcher.clear() } }
    var preparingId by remember { mutableStateOf("") }
    var preparationPaused by remember { mutableStateOf(false) }
    val preparation = remember(provider) { YouTubePlaybackPreparation(scope) { key ->
        provider.playback(key.videoId, if (key.authenticated) auth.accessToken() else "", key.height, key.format)
    } }
    val playbackScope = remember(provider) { YouTubePlaybackScope() }
    val initialBuffer = remember(provider) { YouTubeInitialBuffer(context.applicationContext, provider.mediaHttp(), playbackScope) }
    var initialPlayer by remember { mutableStateOf<ExoPlayer?>(null) }
    var foreground by remember { mutableStateOf(owner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) }
    var exitRequested by remember { mutableStateOf(false) }
    var confirmBlockedUntil by remember { mutableLongStateOf(0) }
    val blockedConfirmKeys = remember { mutableSetOf<Int>() }
    fun trace(value: String) { if (context.applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE != 0)
        android.util.Log.d("FreedeskYouTubePrep", value) }
    fun prepareKey(id: String) = YouTubePrepareKey(id, history.preferredHeight(), signed, accountEpoch, history.preferredFormat())
    val first = remember { FocusRequester() }
    val exitFocus = remember { FocusRequester() }
    val manageAccountsFocus = remember { FocusRequester() }
    val signOutFocus = remember { FocusRequester() }
    val navigationNames = listOf("首页", "直播", "音乐", "短剧", "短视频", "订阅", "搜索", "历史", "账号")
    val navigationTargets = remember { navigationNames.associateWith { if (it == "首页") first else FocusRequester() } }
    val navigationList = androidx.compose.foundation.lazy.rememberLazyListState()
    val contentRegion = remember { FocusRequester() }
    val parentTab = if (section == "频道") parentSection else section
    val navigationSection = (if (parentTab == "播放列表") playlistParent else parentTab)
        .takeIf { it in navigationNames } ?: "首页"
    fun cancel(clearAuth: Boolean = true, keepPreparation: YouTubePrepareKey? = null) {
        generation++; job?.cancel(); job = null; busy = false; openingVideoKey = null
        preparation.cancelPendingUnless(keepPreparation)
        if (clearAuth) { auth.cancelPendingAuthorization(); code = null }
    }
    fun stopSuggestions() { suggestions.cancelPending(); searchSuggestions = emptyList(); searchSuggestionSource = "本机建议" }
    fun suggestionsAllowed() = !exitRequested && section == "搜索" && foreground && media == null && code == null &&
        !searchHistoryOpen && !searchFilterOpen && !musicFilterOpen && !settingsOpen && !configOpen
    fun clearPlaylistRoute() {
        playlist = ""; playlistTitle = ""; playlistParent = "搜索"; playlistParentAnchor = ""
        playlistParentRows = emptyList(); playlistParentNext = ""
    }
    fun clearChannelRoute() {
        channel = ""; channelTitle = ""; channelParentPage = null; channelParentAnchor = ""
    }
    fun signOut() {
        if (signingOut) return
        val expectedRevision = store.revision()
        signingOut = true
        message = "正在退出账号…"
        stopSuggestions(); cancel(); preparation.clear(); initialBuffer.clear()
        scope.launch {
            try {
                val clearedRoute = withContext(Dispatchers.IO + NonCancellable) {
                    if (!store.clearAccountIfCurrent(startup.accountId, expectedRevision)) return@withContext null
                    runCatching { history.clearRoute(); history.saveLastVideo("") }.isSuccess
                }
                if (clearedRoute == null) {
                    val active = store.activeAccountId()
                    if (active != startup.accountId) {
                        accountChanged(active)
                        return@launch
                    }
                    signed = store.hasAuthorization(active)
                    message = "授权状态已变化，请重新操作"
                } else {
                    clearPlaylistRoute(); clearChannelRoute(); rows = emptyList(); next = ""; anchor = ""
                    restoredVideo = ""; accountEpoch++; signed = false
                    message = if (clearedRoute) "已清除本机授权" else "已退出账号，本机页面恢复记录清理失败"
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                message = (failure as? java.io.IOException)?.message ?: "本机授权保存失败，请重试退出"
            } finally {
                signingOut = false
            }
            withFrameNanos { }
            if (section == "账号" && !accountsOpen && !settingsOpen) {
                if (signed) signOutFocus.requestFocus() else manageAccountsFocus.requestFocus()
            }
        }
    }
    fun launch(opening: YouTubePrepareKey? = null, block: suspend () -> Unit) {
        cancel(keepPreparation = opening); val current = generation; openingVideoKey = opening; busy = true; message = ""
        job = scope.launch {
            try { block() } catch (e: CancellationException) { throw e }
            catch (e: Exception) { if (current == generation) {
                if (e is YouTubeOAuthFailure) {
                    if (e.reason in setOf("invalid_grant", "CLIENT_CHANGED")) { signed = false; preparation.clear(); accountEpoch++ }
                }
                message = e.message?.take(260) ?: "操作失败，请重试"
                if (e is YouTubeHttpFailure && e.needsPlaybackAuthorization) playbackConsentNeeded = true
                if (e is YouTubeOAuthFailure) store.recordStatus(e.stage, e.reason)
            } }
            finally { if (current == generation) { openingVideoKey = null; busy = false } }
        }
    }
    fun openVideo(item: YouTubeItem, paused: Boolean = false) {
        if (item.kind != "video" || youtubeVideoId(item.id) != item.id) return
        stopSuggestions()
        val key = prepareKey(item.id)
        launch(opening = key) {
            val clicked = System.nanoTime()
            var playback = preparation.get(key); var audioNotice = ""
            val preferredAudio = tvPreferredLanguage(playback.audioOptions, history.audioLanguages()) { it.language }
            if (preferredAudio != null && android.net.Uri.parse(playback.audio).lastPathSegment != preferredAudio.id) {
                try { playback = provider.selectAudio(playback, preferredAudio).withInfoFrom(playback) }
                catch (e: CancellationException) { throw e }
                catch (_: Exception) { audioNotice = "优选音轨暂不可用，使用来源默认音轨" }
            }
            val savedPosition = if (playback.live) 0L else withContext(Dispatchers.IO) { history.resumePosition(item.id) }
            trace("catalogClickResolveMs=${(System.nanoTime() - clicked) / 1_000_000}")
            playbackScope.discardIfUnclaimed(initialPlayer)
            initialPlayer = initialBuffer.take(key, playback)
            youtubeStartupMetrics(context, (System.nanoTime() - clicked) / 1_000_000, initialPlayer != null, startupDiagnostics)
            resumeAt = savedPosition; restorePaused = paused
            playingItem = item; playingPreparationKey = key; title = item.title
            restoredVideo = item.id; history.enqueueLastVideo(item.id); message = audioNotice; media = playback
        }
    }
    fun closeVideo() { restoreFocus = true; media = null; playbackScope.discardIfUnclaimed(initialPlayer); initialPlayer = null; restoredVideo = "" }
    fun load(append: Boolean = false, refresh: Boolean = false) {
        if (refresh) {
            tailAttempts.clear()
            rows = emptyList(); next = ""; anchor = ""
        }
        if (refresh && section == "音乐") musicFilter = musicFilter.refreshedDate()
        if (refresh && section == "搜索") searchFilter = searchFilter.refreshed()
        if (!append) { preparationPaused = false; preparingId = "" }
        val selected = section; val input = query; val channelId = channel; val playlistId = playlist; val token = if (append) next else ""
        val topic = homeTopic; val channels = subscriptionChannels
        val selectedMusic = musicTopic; val selectedLive = liveTopic; val filter = musicFilter
        val selectedSearch = searchFilter
        val dramaQuery = youtubeDramaQuery(dramaTopic, dramaRegion, dramaPlaylists)
        val catalogBackend = when (selected) {
            "短剧" -> "tv-drama-v1"
            "音乐" -> youtubeMusicBackend(selectedMusic, filter)
            "直播" -> youtubeLiveBackend(selectedLive)
            "首页" -> if (channelId.isNotBlank()) "existing-v1" else youtubeCatalogBackend(selected, selectedSearch, signed)
            else -> youtubeCatalogBackend(selected, selectedSearch, signed)
        }
        val newest = youtubeCatalogNewestFirst(selected, selectedSearch, history.newestFirst())
        val catalogKind = if (selected == "短剧" && dramaPlaylists) "playlist" else if (selected == "搜索") selectedSearch.type else if (selected == "订阅" && channels) "channel" else "video"
        val requestGeneration = generation + 1
        val cacheKey = YouTubePageCacheKey.create("$signed:$accountEpoch", "$selected|$catalogBackend|$topic|$channels|$selectedMusic|$selectedLive|$filter|$selectedSearch|${if (selected == "短剧") dramaQuery + dramaPlaylists else ""}", input, token,
            if (selected == "播放列表") playlistId else channelId)
        if (refresh) {
            catalogCache.clearRoute(cacheKey)
            catalogBatcher.clearScope(cacheKey.copy(token = "").toString())
        }
        launch {
            var lastMergedInput: List<YouTubeItem>? = null
            var lastPublishedRows: List<YouTubeItem>? = null
            val dates = if (newest) YouTubeCatalogDateCache() else null
            fun finishFocusRestore() {
                if (append || rows.isEmpty()) return
                val lostAnchor = restoreFocus && anchor.isNotBlank() && rows.none { it.kind + it.id == anchor }
                if (lostAnchor || (anchor.isBlank() && selected in listOf("频道", "播放列表"))) {
                    val firstCard = if (selected == "频道" || selected == "播放列表") {
                        rows.firstOrNull { it.kind == "video" } ?: rows.first()
                    } else rows.first()
                    anchor = firstCard.kind + firstCard.id
                    restoreFocus = true
                }
            }
            suspend fun mergeRows(incoming: List<YouTubeItem>): Boolean {
                if (generation != requestGeneration) return false
                if (incoming === lastMergedInput && rows === lastPublishedRows) return true
                val previous = if (append) rows else emptyList()
                val merged = withContext(Dispatchers.Default) {
                    dates?.merge(previous, incoming) ?: mergeYouTubeCatalog(previous, incoming, newestFirst = false)
                }
                if (generation != requestGeneration) return false
                rows = merged
                lastMergedInput = incoming
                lastPublishedRows = rows
                return true
            }
            val cached = if (!refresh && selected != "历史") catalogCache.get(cacheKey) else null
            if (cached != null) {
                if (!mergeRows(cached.items)) return@launch
                next = cached.next; message = "已读取近期缓存，可刷新更新" + if (cached.notice.isNotBlank()) " · ${cached.notice.take(120)}" else ""
                finishFocusRestore()
                return@launch
            }
            val priorRows = if (append) rows else emptyList()
            val previousIds = if (priorRows.isEmpty()) emptySet() else withContext(Dispatchers.Default) {
                priorRows.mapTo(HashSet(priorRows.size)) { it.id }
            }
            val page = if (selected == "历史") YouTubePage(history.readHistory(), "") else catalogBatcher.load(
                scope = cacheKey.copy(token = "").toString(), continuation = token,
                previous = previousIds, kind = catalogKind,
                onPage = { partial -> if (generation == requestGeneration) {
                    if (mergeRows(partial.items)) {
                        // A cancelled 20-card preview must not become a completed 100-card cache hit.
                        next = partial.next
                    }
                } }) { cursor -> when (selected) {
                "音乐", "直播" -> provider.topicVideos(selected, if (selected == "音乐") selectedMusic else selectedLive, if (selected == "音乐") filter else YouTubeMusicFilter(), cursor, if (signed && !catalogBackend.startsWith("tv-")) auth.accessToken() else "")
                "短剧" -> provider.search(dramaQuery, YouTubeSearchFilter(type = if (dramaPlaylists) "playlist" else "video", order = "relevance"), cursor, "")
                "短视频" -> provider.category(selected, cursor, "")
                "订阅" -> if (!signed) YouTubePage(emptyList(), "", "请先在账号页扫码登录") else if (channels) provider.subscriptions(auth.accessToken(), cursor) else provider.category(selected, cursor, auth.accessToken())
                "搜索" -> provider.search(input, selectedSearch, cursor, if (signed && !catalogBackend.startsWith("tv-")) auth.accessToken() else "")
                "播放列表" -> provider.tvPlaylistVideos(playlistId, cursor)
                else -> if (selected == "首页" && channelId.isBlank()) provider.homeVideos(topic, cursor, "")
                else if (channelId.isNotBlank() && signed) provider.channelVideos(channelId, cursor, auth.accessToken()) else provider.page(if (selected == "搜索") input else "", cursor,
                    channelId.ifBlank { if (selected == "首页") topic else "" },
                    accessToken = "")
            } }
            if (generation != requestGeneration) return@launch
            if (!mergeRows(page.items)) return@launch
            next = page.next
            var metadataNotice = ""
            val items = if (signed && selected != "历史" && !catalogBackend.startsWith("tv-") && page.items.any { it.kind == "video" }) {
                try { provider.metadata(page.items, auth.accessToken()) }
                catch (e: CancellationException) { throw e }
                catch (e: Exception) { metadataNotice = "补充视频信息暂不可用：${e.message?.take(120)}"; page.items }
            } else page.items
            if (generation != requestGeneration) return@launch
            if (selected != "历史" && metadataNotice.isBlank() && (page.notice.isBlank() || items.size == 100)) catalogCache.put(cacheKey, page.copy(items = items))
            if (items != page.items && !mergeRows(items)) return@launch
            finishFocusRestore()
            next = page.next
            val catalogNotice = listOf(page.notice, metadataNotice).filter { it.isNotBlank() }.joinToString(" · ")
            if (catalogNotice.isNotBlank()) message = catalogNotice
            else if (rows.isEmpty()) message = "服务未返回可展示内容，可搜索或重试"
        }
    }
    fun openChannel(id: String, name: String) {
        confirmBlockedUntil = android.os.SystemClock.uptimeMillis() + 500
        if (media != null) closeVideo()
        if (section == "频道" && channel == id) return
        if (section != "频道") {
            parentSection = section
            channelParentPage = YouTubePage(rows, next)
            channelParentAnchor = anchor
        }
        section = "频道"; channel = id; channelTitle = name
        rows = emptyList(); next = ""; anchor = ""; restoreFocus = false
        load()
    }
    fun submitSearch(value: String) {
        val input = value.trim().take(200)
        if (input.isBlank()) { message = "请输入搜索词"; return }
        stopSuggestions(); query = input; searchDraft = input; history.rememberSearch(input)
        rows = emptyList(); next = ""; anchor = ""; load(refresh = true)
    }
    val voiceSearch = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == android.app.Activity.RESULT_OK) result.data?.getStringArrayListExtra(android.speech.RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()?.let(::submitSearch)
    }
    LaunchedEffect(searchDraft, query, section, foreground, busy, searchHistoryOpen, searchFilterOpen, musicFilterOpen, settingsOpen, configOpen, media, code, accountEpoch, exitRequested) {
        searchSuggestions = emptyList()
        searchSuggestionSource = "本机建议"
        if (suggestionsAllowed()) {
            val input = searchDraft.trim(); val epoch = accountEpoch
            if (input.isNotBlank() && input == query) return@LaunchedEffect
            val local = if (history.searchHistoryEnabled()) history.searchHistory().filter { input.isBlank() || it.contains(input, true) }.take(6) else emptyList()
            searchSuggestions = local
            if (input.isNotBlank() && !busy && history.onlineSearchSuggestionsEnabled()) {
                delay(300)
                if (busy || !suggestionsAllowed() || !history.onlineSearchSuggestionsEnabled() ||
                    accountEpoch != epoch || searchDraft.trim() != input || query == input) return@LaunchedEffect
                val remote = try { suggestions.suggest(input) }
                catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) { emptyList() }
                currentCoroutineContext().ensureActive()
                if (remote.isNotEmpty() && !busy && suggestionsAllowed() && history.onlineSearchSuggestionsEnabled() &&
                    accountEpoch == epoch && searchDraft.trim() == input && query != input) {
                    val merged = (remote + local).distinctBy { it.lowercase(java.util.Locale.ROOT) }.take(6)
                    searchSuggestions = merged
                    searchSuggestionSource = if (merged.any { value -> remote.none { it.equals(value, true) } }) "本机 / 在线建议" else "在线建议"
                }
            }
        }
    }
    LaunchedEffect(section, homeTopic, musicTopic, liveTopic, musicFilter, searchFilter, query, channel, playlist, subscriptionChannels, accountEpoch, next, busy, rows.size, media, foreground, settingsOpen, configOpen, musicFilterOpen, searchFilterOpen, searchHistoryOpen) {
        snapshotFlow { grid.firstVisibleItemIndex to (grid.layoutInfo.visibleItemsInfo.maxOfOrNull { it.index } ?: -1) }.collect { (firstVisible, lastVisible) ->
            if (foreground && media == null && !busy && !settingsOpen && !configOpen && !musicFilterOpen && !searchFilterOpen && !searchHistoryOpen && history.autoLoad() && section != "短剧" && rows.size in 1 until 1200 && firstVisible > 0 &&
                lastVisible >= rows.size - 8 && next.isNotBlank() && tailAttempts.size < 12 && tailAttempts.add(next)) load(append = true)
        }
    }
    fun routeSnapshot() = if (exitRequested || section == "账号") null else
        YouTubeRouteState(section, homeTopic, query, channel, channelTitle, parentSection, subscriptionChannels, anchor, rows, musicTopic, liveTopic, musicFilter, searchFilter,
            playlist, playlistTitle, playlistParent, playlistParentAnchor, playlistParentRows, dramaTopic, dramaRegion, dramaPlaylists,
            channelParentAnchor = if (section == "频道") channelParentAnchor else "")
    fun saveRoute() { routeSnapshot()?.let(history::enqueueRoute) }
    LaunchedEffect(history) {
        snapshotFlow { routeSnapshot() }.collectLatest { snapshot ->
            if (snapshot != null) {
                delay(300)
                if (!exitRequested) history.enqueueRoute(snapshot)
            }
        }
    }
    DisposableEffect(Unit) {
        onDispose { try { job?.cancel(); suggestions.close(); initialBuffer.clear(); preparation.close(); provider.close(); auth.close() }
            finally { playbackScope.close() } }
    }
    DisposableEffect(owner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_START) { auth.resumeAuthorization(); foreground = true }
            if (event == Lifecycle.Event.ON_STOP) { auth.pauseAuthorization(); saveRoute(); history.enqueueQueue(playbackQueue, manualQueue); foreground = false; stopSuggestions(); cancel(clearAuth = false); initialBuffer.clear(); preparation.clear() }
        }
        owner.lifecycle.addObserver(observer)
        onDispose { owner.lifecycle.removeObserver(observer) }
    }
    var initialNavigationPending by remember { mutableStateOf(true) }
    LaunchedEffect(foreground) {
        if (!foreground || !initialNavigationPending) return@LaunchedEffect
        val revision = generation
        navigationList.scrollToItem(navigationNames.indexOf(navigationSection))
        withFrameNanos { }; if (savedRoute.anchor.isBlank()) navigationTargets.getValue(navigationSection).requestFocus()
        val item = restoredVideo.takeIf(String::isNotBlank)?.let { restore ->
            val matches: (YouTubeItem) -> Boolean = { it.id == restore && it.kind == "video" }
            val saved = try { history.readHistory().firstOrNull(matches) }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { null }
            saved ?: playbackQueue.firstOrNull(matches) ?: rows.firstOrNull(matches)
        }
        if (exitRequested || !foreground) return@LaunchedEffect
        initialNavigationPending = false
        if (generation != revision) return@LaunchedEffect
        if (item != null) {
            if (!manualQueue && playbackQueue.none { it.id == item.id }) playbackQueue = listOf(item)
            openVideo(item, paused = true)
        } else if (rows.isEmpty() && section != "账号" && section != "搜索") load()
    }
    LaunchedEffect(code, foreground, section, authRetryEpoch) {
        val pending = code ?: return@LaunchedEffect
        if (!foreground || section != "账号") return@LaunchedEffect
        authNeedsRetry = false
        try {
            auth.await(pending)
            ensureActive()
            if (code == pending) {
                code = null; preparation.clear(); accountEpoch++; signed = true
                if (codePlaybackAccess) playbackConsentNeeded = false
                message = "登录成功，已保存本设备授权；播放兼容仍需单独验证"
            }
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (failure: Exception) {
            if (code == pending) {
                val retryable = failure is YouTubeOAuthFailure && failure.reason == "NETWORK" && pending.remainingSeconds(android.os.SystemClock.elapsedRealtime()) > 0
                if (retryable) authNeedsRetry = true else code = null
                message = (failure as? YouTubeOAuthFailure)?.message ?: "授权轮询失败，请重新生成二维码"
                if (failure is YouTubeOAuthFailure) store.recordStatus(failure.stage, failure.reason)
            }
        }
    }
    LaunchedEffect(code) {
        val pending = code ?: return@LaunchedEffect
        while (code == pending) {
            codeRemaining = pending.remainingSeconds(android.os.SystemClock.elapsedRealtime())
            if (codeRemaining == 0) {
                auth.cancelPendingAuthorization(); code = null; message = "授权码已过期，请重新生成二维码"
                store.recordStatus(OAuthStage.POLL, "expired_token")
                break
            }
            delay(1000)
        }
    }
    LaunchedEffect(playbackQueue, manualQueue) { history.enqueueQueue(playbackQueue, manualQueue) }
    val candidate = preparingId.ifBlank { rows.firstOrNull { it.kind == "video" }?.id.orEmpty() }
    val canPrepareVideo = foreground && !exitRequested && media == null && section != "账号" && !settingsOpen && !accountsOpen && !configOpen && !preparationPaused
    LaunchedEffect(candidate, signed, accountEpoch, section, canPrepareVideo, busy, openingVideoKey) {
        val opening = openingVideoKey
        if (opening != null) {
            initialBuffer.retainOnly(opening)
            return@LaunchedEffect
        }
        initialBuffer.clear()
        if (busy || !canPrepareVideo || candidate.isBlank()) {
            preparation.cancelPending()
            return@LaunchedEffect
        }
        delay(400)
        val key = prepareKey(candidate)
        try {
            initialBuffer.prepare(key, preparation.get(key))
            // Keep the resolved stream warm without holding an unused decoder indefinitely.
            delay(15_000L)
            if (openingVideoKey == null && media == null) initialBuffer.clear()
        }
        catch (e: CancellationException) { throw e }
        catch (_: Exception) { initialBuffer.clear() }
    }
    val restoreAnchor = if (restoreFocus) anchor else ""
    val catalogWindowFocused = LocalWindowInfo.current.isWindowFocused
    LaunchedEffect(media, rows, restoreAnchor, catalogWindowFocused) {
        if (media == null && catalogWindowFocused && restoreAnchor.isNotBlank()) {
            val index = rows.indexOfFirst { it.kind + it.id == restoreAnchor }
            if (index >= 0) {
                if (grid.layoutInfo.visibleItemsInfo.none { it.key == restoreAnchor }) grid.scrollToItem(index)
                repeat(8) {
                    withFrameNanos { }
                    if (runCatching { catalogRestoreFocus.requestFocus() }.getOrDefault(false)) {
                        restoreFocus = false; return@LaunchedEffect
                    }
                }
            }
        }
    }
    fun closeModuleSettings() {
        settingsOpen = false; preparation.clear(); initialBuffer.clear()
        val resetTopic = homeTopic !in history.homeTopicIds()
        if (resetTopic) homeTopic = "default"
        if ((resetTopic && section == "首页" || sortAtSettingsOpen != history.newestFirst()) && section !in listOf("账号", "历史") && (section != "搜索" || query.isNotBlank())) load()
    }
    BackHandler(enabled = media == null) { if (signingOut) return@BackHandler
    if (searchFilterOpen) searchFilterOpen = false else if (searchHistoryOpen) searchHistoryOpen = false else if (musicFilterOpen) musicFilterOpen = false else if (configOpen) configOpen = false else if (settingsOpen) closeModuleSettings() else {
        if (section == "首页" && homeTopic == "default" && channel.isBlank()) {
            exitFocus.requestFocus()
            return@BackHandler
        }
        cancel()
        if (channel.isNotBlank()) {
            val parent = channelParentPage
            section = parentSection; anchor = channelParentAnchor; restoreFocus = anchor.isNotBlank()
            rows = parent?.items.orEmpty(); next = parent?.next.orEmpty()
            clearChannelRoute(); preparingId = ""; initialBuffer.clear(); message = ""
            if (rows.isEmpty()) load()
        }
        else if (section == "播放列表") {
            section = playlistParent; rows = playlistParentRows; next = playlistParentNext; anchor = playlistParentAnchor; restoreFocus = true
            clearPlaylistRoute(); preparingId = ""; initialBuffer.clear(); message = ""
            if (rows.isEmpty()) load()
        }
        else if (section != "首页" || homeTopic != "default") { section = "首页"; homeTopic = "default"; rows = emptyList(); next = ""; anchor = ""; load(); first.requestFocus() }
    } }
    if (media != null) {
      val playback = requireNotNull(media)
      val playedItem = playingItem?.takeIf { it.id == playback.videoId }
      val mediaHttp = provider.mediaHttp()
      // Playback UI resets for each video. Its image cache belongs to the whole playback visit.
      val playbackImages = rememberYouTubePlaybackImages(mediaHttp)
      key(playback) {
        NativeYouTubePlayer(playback.let { if (it.channelTitle.isBlank()) it.copy(channelTitle = playedItem?.channel.orEmpty()) else it }, title, onStarted = { playedItem?.let(history::enqueueHistory) }, startupDiagnostics = startupDiagnostics,
            switchQuality = { option -> provider.selectQuality(option, requireNotNull(media).options, requireNotNull(media).sabr) },
            switchAudio = { value, track -> provider.selectAudio(value, track) },
            switchCurrentQuality = { value, option -> provider.selectQuality(option, value.options, value.sabr) },
            refreshPlayback = { playingPreparationKey?.let(preparation::invalidate); provider.playback(requireNotNull(playingItem).id, if (signed) auth.accessToken() else "", history.preferredHeight(), history.preferredFormat()) },
            playbackSettings = history, initialPosition = resumeAt, startPaused = restorePaused, sleepDeadline = sleepDeadline,
            queue = playbackQueue, onQueueSelect = { if (!busy) openVideo(it) },
            onQueueChange = { playbackQueue = it; manualQueue = it.isNotEmpty() },
            externalStatus = if (busy) "正在准备下一个视频…" else message,
            loadChannelAvatar = { id -> if (signed) provider.channelAvatar(id, auth.accessToken()) else "" },
            loadChapters = { provider.chapters(requireNotNull(playingItem).id, if (signed) auth.accessToken() else "") },
            loadRecommendations = { val id = requireNotNull(playingItem).id; loadYouTubeRecommendations(id) { cursor -> provider.recommendedVideos(id, cursor) } },
            onRecommendationSelect = { if (!busy) openVideo(it) },
            onOpenChannel = { id -> openChannel(id, playback.channelTitle.ifBlank { playingItem?.channel.orEmpty() }) },
            mediaHttp = mediaHttp, onPlaybackError = { playingPreparationKey?.let(preparation::invalidate) }, initialPlayer = initialPlayer,
            playbackScope = playbackScope, playbackImages = playbackImages,
            onExitRequested = { if (openingVideoKey != null) cancel(clearAuth = false) }, back = ::closeVideo)
      }
        return
    }
    val catalogCardWidth = televisionCardWidth(if (display.denseTv) 210f else 224f, display.layoutTextScale).dp
    val catalogGap = if (display.denseTv) 8.dp else 12.dp
    TvThemeBackdrop(Modifier.fillMaxSize(), lowPower = display.lowPower) {
    Row(Modifier.fillMaxSize().tvControlPadding(display).onPreviewKeyEvent { event ->
        val key = event.nativeKeyEvent
        when (key.keyCode) {
            android.view.KeyEvent.KEYCODE_DPAD_CENTER, android.view.KeyEvent.KEYCODE_ENTER, android.view.KeyEvent.KEYCODE_NUMPAD_ENTER -> when {
                key.keyCode in blockedConfirmKeys -> {
                    if (key.action == android.view.KeyEvent.ACTION_UP) blockedConfirmKeys.remove(key.keyCode)
                    true
                }
                android.os.SystemClock.uptimeMillis() < confirmBlockedUntil -> {
                    if (key.action == android.view.KeyEvent.ACTION_DOWN) blockedConfirmKeys.add(key.keyCode)
                    true
                }
                else -> false
            }
            else -> false
        }
    }, horizontalArrangement = Arrangement.spacedBy(if (display.denseTv) 16.dp else 24.dp)) {
        Column(Modifier.width(if (display.largeText) (144f * display.layoutTextScale / 100f).coerceAtMost(220f).dp else 132.dp)
            .fillMaxHeight(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("YouTube", color = Amber, fontSize = 18.sp)
            LazyColumn(Modifier.weight(1f).focusRestorer(), state = navigationList, contentPadding = PaddingValues(horizontal = 4.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)) {
              for (name in listOf("首页", "直播", "音乐", "短剧", "短视频", "订阅", "搜索", "历史", "账号")) item(key = name) {
                TvAction(name, Modifier.fillMaxWidth().focusRequester(navigationTargets.getValue(name)).onPreviewKeyEvent { event ->
                    if (event.nativeKeyEvent.keyCode == android.view.KeyEvent.KEYCODE_DPAD_RIGHT && event.nativeKeyEvent.action == android.view.KeyEvent.ACTION_DOWN) contentRegion.requestFocus() else false
                }, enabled = !signingOut, selected = navigationSection == name, uiScale = 1f, navigationItem = true,
                    glyph = when (name) {
                        "短剧" -> ActionGlyph.FILM
                        "短视频" -> ActionGlyph.YOUTUBE
                        "账号" -> ActionGlyph.USER
                        "订阅" -> ActionGlyph.STAR
                        else -> actionGlyph(name)
                    }) {
                    if (name == "账号") saveRoute()
                    stopSuggestions(); cancel(); preparingId = ""; clearPlaylistRoute(); clearChannelRoute(); message = ""; section = name; rows = emptyList(); next = ""; anchor = ""
                    if (name != "账号" && name != "搜索") load()
                }
              }
              item { TvAction("模块设置", Modifier.fillMaxWidth(), enabled = !signingOut, glyph = ActionGlyph.SETTINGS, navigationItem = true) { stopSuggestions(); cancel(); sortAtSettingsOpen = history.newestFirst(); settingsOpen = true } }
              item { TvAction("网络检查", Modifier.fillMaxWidth(), enabled = !busy && !signingOut, navigationItem = true) { launch { message = provider.connections() } } }
            }
            TvAction("返回 Freedesk", Modifier.fillMaxWidth().focusRequester(exitFocus), enabled = !signingOut, uiScale = .85f, showIcon = false) {
                exitRequested = true; stopSuggestions(); cancel()
                scope.launch {
                    try {
                        withContext(Dispatchers.IO) { history.saveLastVideo(""); history.clearRoute(); history.awaitSnapshots() }
                        exit()
                    } catch (failure: kotlinx.coroutines.CancellationException) { throw failure }
                    catch (_: Exception) { exitRequested = false; message = "本机状态保存失败，请重试退出" }
                }
            }
        }
        Column(Modifier.weight(1f).focusRequester(contentRegion).focusRestorer().focusProperties {
            onExit = { if (requestedFocusDirection == androidx.compose.ui.focus.FocusDirection.Left) {
                cancelFocusChange()
                scope.launch { navigationList.scrollToItem(navigationNames.indexOf(navigationSection)); withFrameNanos { }; navigationTargets.getValue(navigationSection).requestFocus() }
            } }
        }.focusGroup(), verticalArrangement = Arrangement.spacedBy(if (display.denseTv) 8.dp else 12.dp)) {
            if (section == "账号") {
              Column(Modifier.weight(1f).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("当前档案：" + (store.accounts().firstOrNull { it.id == store.activeAccountId() }?.label ?: "游客"), color = Muted, fontSize = 18.sp)
                TvAction("管理与切换账号", Modifier.focusRequester(manageAccountsFocus), enabled = !signingOut) { cancel(); accountsOpen = true }
                val loginConfigured by produceState(false, store, accountEpoch) {
                    value = withContext(Dispatchers.IO) { runCatching { store.clientConfiguration() != null }.getOrDefault(false) }
                }
                Text(if (signed) "本机已保存 Google 授权" else "游客 · 扫码登录 YouTube", fontSize = 24.sp, color = Amber)
                if (message.isNotBlank()) Text(message, color = Ink)
                Text("仅在手机的 Google 授权页面登录；本应用不收集 Google 密码。", color = Muted)
                Text(if (com.freedesk.tv.BuildConfig.YOUTUBE_OAUTH_CLIENT_ID.isNotBlank() && com.freedesk.tv.BuildConfig.YOUTUBE_OAUTH_CLIENT_SECRET.isNotBlank()) "本安装包带有发行客户端配置；每台设备独立扫码授权" else "当前安装包暂未配置发行登录，可继续游客使用；测试覆盖配置位于模块设置。", color = Muted, fontSize = 16.sp)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    TvAction(if (code == null) "生成登录二维码" else "重新生成二维码", enabled = !signingOut && !busy && loginConfigured && store.activeAccountId().isNotBlank()) { launch {
                        codePlaybackAccess = false; code = auth.begin(); codeRemaining = code!!.seconds; message = "请扫描当前二维码并输入电视上显示的授权码"
                    } }
                    if (signed) TvAction("退出账号", Modifier.focusRequester(signOutFocus), enabled = !signingOut, onClick = ::signOut)
                }
                if (!loginConfigured) TvAction("查看登录设置", enabled = !signingOut) { settingsOpen = true }
                if (code != null) TvAction("取消本次授权") { cancel(); message = "已取消本次授权，已有账号授权保持不变" }
                if (authNeedsRetry && code != null) TvAction("重试授权状态") { authRetryEpoch++ }
                code?.let { session ->
                    val bitmap = remember(session) { deviceLoginQr(session.url) }
                    DisposableEffect(bitmap) { onDispose { bitmap.recycle() } }
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(24.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                        Image(bitmap.asImageBitmap(), "手机扫描 Google 授权地址", Modifier.size(200.dp))
                        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            Text(session.url, color = Ink, fontSize = 20.sp)
                            Text("授权码：${session.user}", fontSize = 30.sp, color = Amber)
                            Text("扫描后输入此授权码；剩余 ${codeRemaining / 60}分${codeRemaining % 60}秒。", color = Muted)
                            Text("手机网页若无法打开，请使用上方同一地址；不要继续使用旧二维码。", color = Muted)
                        }
                    }
                }
                Text("只读登录用于查看订阅。电视播放若提示授权范围不足，可选择下方扩展授权；Google 将请求管理 YouTube 账号的广泛权限，应用当前仅使用读取与播放功能。授权不保证所有视频均可播放，可在手机授权页拒绝。", color = Muted, fontSize = 16.sp)
                TvAction("电视播放授权（扩展权限）", enabled = !signingOut && !busy && loginConfigured && store.activeAccountId().isNotBlank()) { launch {
                    codePlaybackAccess = true; code = auth.begin(playbackAccess = true); codeRemaining = code!!.seconds; message = "请在手机上确认本次申请的扩展权限"
                } }

              }
            } else {
                Row(Modifier.heightIn(min = 24.dp), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                    if (section == "搜索") InputField(searchDraft, { searchDraft = it.take(200) }, "搜索 YouTube 视频、频道或播放列表", Modifier.weight(1f), uiScale = 1f, imeAction = androidx.compose.ui.text.input.ImeAction.Search, onDone = { submitSearch(searchDraft) })
                    else Text(if (section == "播放列表") "播放列表 · ${playlistTitle.ifBlank { "视频目录" }}" else if (channel.isNotBlank()) "${channelTitle.ifBlank { "博主频道" }} · 视频"
                        else if (section == "首页") "首页 · ${youtubeHomeTopics.first { it.id == homeTopic }.label}" else section,
                        Modifier.weight(1f), color = Ink, fontSize = 24.sp, fontWeight = FontWeight.SemiBold,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                    TvAction(if (section == "搜索") "搜索" else "刷新", enabled = !busy, uiScale = 1f) { if (section == "搜索") submitSearch(searchDraft) else load(refresh = true) }
                }
            }
            if (section == "搜索") {
                LazyRow(Modifier.focusRestorer(), contentPadding = PaddingValues(horizontal = 4.dp, vertical = 2.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    item("filter") { TvAction("搜索筛选", glyph = ActionGlyph.FILTER, uiScale = 1f) { stopSuggestions(); cancel(); searchFilterOpen = true } }
                    item("voice") { TvAction("语音搜索", glyph = ActionGlyph.SEARCH, uiScale = 1f) {
                        stopSuggestions(); cancel()
                        try { voiceSearch.launch(android.content.Intent(android.speech.RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                            .putExtra(android.speech.RecognizerIntent.EXTRA_LANGUAGE_MODEL, android.speech.RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                            .putExtra(android.speech.RecognizerIntent.EXTRA_LANGUAGE, java.util.Locale.getDefault().toLanguageTag())
                            .putExtra(android.speech.RecognizerIntent.EXTRA_MAX_RESULTS, 1)) }
                        catch (_: android.content.ActivityNotFoundException) { message = "本机没有系统语音识别服务，请使用输入框" }
                        catch (_: SecurityException) { message = "系统语音服务不可用，请使用输入框" }
                    } }
                    item("history") { TvAction("搜索历史", glyph = ActionGlyph.HISTORY, uiScale = 1f) { stopSuggestions(); cancel(); searchHistoryOpen = true } }
                    item("status") { Text(searchFilter.badge(), color = Muted, fontSize = 16.sp, maxLines = 1) }
                }
                if (searchSuggestions.isNotEmpty() && (searchDraft.isBlank() || searchDraft.trim() != query)) LazyRow(Modifier.focusRestorer(), contentPadding = PaddingValues(8.dp), horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                    item { Text(searchSuggestionSource, color = Muted, fontSize = 16.sp) }
                    for (suggestion in searchSuggestions) item(key = suggestion) { TvAction(suggestion, showIcon = false, uiScale = 1f) { submitSearch(suggestion) } }
                }
            }
            if (section == "首页" && channel.isBlank()) YouTubeTopicRow(display.denseTv, display.lowPower) {
                for (topic in history.homeTopicIds().mapNotNull { id -> youtubeHomeTopics.firstOrNull { it.id == id } }) item(key = topic.id) {
                    TvAction(topic.label, selected = homeTopic == topic.id, showIcon = false, categoryChip = true) {
                        homeTopic = topic.id; rows = emptyList(); next = ""; anchor = ""; load()
                    }
                }
            }
            if (section in listOf("直播", "音乐") && channel.isBlank()) YouTubeTopicRow(display.denseTv, display.lowPower) {
                for (topic in if (section == "音乐") youtubeMusicTopics else youtubeLiveTopics) item(key = topic.id) {
                    TvAction(topic.label, selected = topic.id == if (section == "音乐") musicTopic else liveTopic, showIcon = false, categoryChip = true) {
                        if (section == "音乐") musicTopic = topic.id else liveTopic = topic.id
                        rows = emptyList(); next = ""; anchor = ""; load()
                    }
                }
            }
            if (section == "短剧" && channel.isBlank()) {
                YouTubeTopicRow(display.denseTv, display.lowPower) {
                    for (topic in youtubeDramaTopics.keys) item(key = topic) {
                        TvAction(topic, selected = dramaTopic == topic, showIcon = false, categoryChip = true) {
                            dramaTopic = topic; rows = emptyList(); next = ""; anchor = ""; load(refresh = true)
                        }
                    }
                }
                YouTubeTopicRow(display.denseTv, display.lowPower) {
                    for (region in youtubeDramaRegions) item(key = region) {
                        TvAction(region, selected = dramaRegion == region, showIcon = false, categoryChip = true) {
                            dramaRegion = region; rows = emptyList(); next = ""; anchor = ""; load(refresh = true)
                        }
                    }
                    item { TvAction(if (dramaPlaylists) "形式：分集播放列表" else "形式：全集视频", glyph = ActionGlyph.FILTER, categoryChip = true) {
                        dramaPlaylists = !dramaPlaylists; rows = emptyList(); next = ""; anchor = ""; load(refresh = true)
                    } }
                }
                Text("每页目标 100 项 · 短剧是否完整由发布者决定", color = Muted, fontSize = 14.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
            if (section == "音乐") Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                TvAction("音乐筛选", selected = musicFilter.active(), glyph = ActionGlyph.FILTER, uiScale = 1f) { musicFilterOpen = true }
                Text(if (musicTopic == "default" && !musicFilter.active()) "音乐推荐" else "最新发布优先",
                    Modifier.weight(1f), color = Muted, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            if (section == "订阅") FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                for ((label, channels) in listOf("最新视频" to false, "订阅频道" to true)) TvAction(label, selected = subscriptionChannels == channels, uiScale = 1f) { subscriptionChannels = channels; rows = emptyList(); next = ""; load() }
            }
            if (section == "历史" && rows.isNotEmpty()) TvAction("清空本机历史", uiScale = 1f) {
                scope.launch {
                    try { withContext(Dispatchers.IO) { history.clearHistory() }; load() }
                    catch (failure: kotlinx.coroutines.CancellationException) { throw failure }
                    catch (_: Exception) { message = "清空本机历史失败，请重试" }
                }
            }
            if (section != "账号" && message.isNotBlank()) {
                val isErrorMsg = message.contains("失败") || message.contains("无法") || message.contains("超时") || message.contains("错误") || message.contains("QUOTA")
                TvSurfaceCard(focused = false, modifier = Modifier.fillMaxWidth(), cornerRadius = 14.dp) {
                    Row(
                        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        ActionIcon(if (isErrorMsg) ActionGlyph.INFO else ActionGlyph.CHECK, if (isErrorMsg) ErrorText else Amber, Modifier.size(22.dp))
                        Text(
                            message,
                            color = if (isErrorMsg) ErrorText else Ink,
                            fontSize = (if (display.denseTv && rows.isNotEmpty()) 14 else 16).sp,
                            lineHeight = 21.sp,
                            modifier = Modifier.weight(1f),
                        )
                        if (isErrorMsg && !busy) {
                            TvAction("重试", primary = true, categoryChip = true, glyph = ActionGlyph.REFRESH) { load() }
                        }
                    }
                }
            }
            if (section == "搜索" && !busy && youtubeSearchBackend(searchFilter, signed) == "data-api-v1" &&
                (message.contains("QUOTA_EXCEEDED") || message.contains("RESOURCE_EXHAUSTED") || message.contains("需要先在账号页扫码登录"))) {
                TvAction("改用相关性搜索（清除附加筛选）", glyph = ActionGlyph.SEARCH, uiScale = 1f) {
                    searchFilter = YouTubeSearchFilter(type = searchFilter.type, order = "relevance")
                    submitSearch(searchDraft)
                }
            }
            if (playbackConsentNeeded && section != "账号") TvAction("前往账号检查播放授权") {
                cancel(); clearPlaylistRoute(); clearChannelRoute(); section = "账号"; rows = emptyList(); next = ""; message = "现有只读授权不满足播放解析请求。可选择扩展权限重新扫码；取消时保留现有授权。"
            }
            if (busy) TvSurfaceCard(focused = false, modifier = Modifier.fillMaxWidth(), cornerRadius = 12.dp) {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Text(if (code != null) "等待手机授权…" else "正在连接 YouTube…", color = Ink, fontSize = 15.sp, modifier = Modifier.weight(1f))
                    TvAction("取消", categoryChip = true, uiScale = 1f) { preparationPaused = true; cancel(); initialBuffer.clear(); message = "已取消" }
                }
            }
            if (section != "账号") LazyVerticalGrid(TvGridColumns(catalogCardWidth, 4), Modifier.weight(1f), state = grid,
                contentPadding = PaddingValues(catalogGap),
                horizontalArrangement = Arrangement.spacedBy(catalogGap), verticalArrangement = Arrangement.spacedBy(catalogGap)) {
                items(rows, key = { it.kind + it.id }) { item ->
                    val itemKey = item.kind + item.id
                    var focused by remember(itemKey) { mutableStateOf(false) }
                    val interaction = remember { androidx.compose.foundation.interaction.MutableInteractionSource() }
                    val pressed by interaction.collectIsPressedAsState()
                    val activeFocus = focused && LocalWindowInfo.current.isWindowFocused
                    val cardModifier = if (itemKey == restoreAnchor) Modifier.focusRequester(catalogRestoreFocus) else Modifier
                    TvSurfaceCard(
                        focused = activeFocus || pressed,
                        modifier = cardModifier
                            .onFocusChanged {
                                focused = it.isFocused
                                if (it.isFocused) { anchor = itemKey; if (item.kind == "video") { preparationPaused = false; preparingId = item.id } }
                            }
                            .semantics(mergeDescendants = true) { this.focused = activeFocus }
                            .clickable(interactionSource = interaction, indication = null, role = Role.Button) {
                                anchor = itemKey
                                if (item.kind == "channel") {
                                    openChannel(item.id, item.title)
                                }
                                else if (item.kind == "playlist") {
                                    confirmBlockedUntil = android.os.SystemClock.uptimeMillis() + 500
                                    playlistParent = section; playlistParentAnchor = anchor; playlistParentRows = rows; playlistParentNext = next
                                    playlist = item.id; playlistTitle = item.title; section = "播放列表"; channel = ""; rows = emptyList(); next = ""; anchor = ""; load()
                                }
                                else if (item.kind == "video") {
                                    playbackQueue = youtubeQueueForSelection(playbackQueue, manualQueue, rows, item.id)
                                    openVideo(item)
                                }
                            },
                        cornerRadius = 12.dp,
                    ) {
                    Column(Modifier.fillMaxWidth().padding(if (display.denseTv) 6.dp else 8.dp),
                        verticalArrangement = Arrangement.spacedBy(if (display.denseTv) 4.dp else 6.dp)) {
                        Box(Modifier.align(Alignment.CenterHorizontally)
                            .then(if (display.largeText) Modifier.widthIn(max = 224.dp) else Modifier)
                            .fillMaxWidth().aspectRatio(16f / 9f).clip(RoundedCornerShape(8.dp)).background(Raised), contentAlignment = Alignment.Center) {
                            ActionIcon(when (item.kind) { "channel" -> ActionGlyph.USER; "playlist" -> ActionGlyph.SOURCES; else -> ActionGlyph.FILM }, Muted)
                            if (item.thumbnail.isNotBlank()) {
                                val width = if (display.lowPower) 240 else 640
                                val motion = !display.staticMotion
                                val cover = remember(context, item.thumbnail, width, motion) {
                                    coil.request.ImageRequest.Builder(context).data(item.thumbnail)
                                        .size(width, if (width == 240) 135 else 360).crossfade(motion).build()
                                }
                                AsyncImage(cover, null, imageLoader = images, modifier = Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
                            }
                        }
                        Text(item.title, color = Ink, fontSize = if (display.denseTv) 16.sp else 18.sp,
                            lineHeight = if (display.denseTv) 20.sp else TextUnit.Unspecified,
                            minLines = 2, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        val stats = remember(item) {
                            if (item.kind == "video") listOf(item.published, item.views).filter(String::isNotBlank)
                                .joinToString(" · ").ifBlank { item.metadataText } else ""
                        }
                        if (display.denseTv) {
                            val metadata = when {
                                stats.isBlank() -> item.channel
                                item.channel.isBlank() -> stats
                                else -> "$stats · ${item.channel}"
                            }
                            if (metadata.isNotBlank()) Text(metadata, fontSize = 14.sp, lineHeight = 18.sp,
                                color = Muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        } else {
                            if (item.channel.isNotBlank()) Text(item.channel, fontSize = 14.sp,
                                color = Muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            if (stats.isNotBlank()) Text(stats, fontSize = 14.sp, color = Muted,
                                maxLines = 2, overflow = TextOverflow.Ellipsis)
                        }
                    }
                    }
                }
            }
            if (section != "账号" && (next.isNotBlank() || rows.isNotEmpty())) FlowRow(Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp),
                itemVerticalAlignment = Alignment.CenterVertically) {
                val videoCount = remember(rows) { rows.count { it.kind == "video" } }
                Text(when {
                    (section == "搜索" && searchFilter.type == "playlist" || section == "短剧" && dramaPlaylists) -> "${rows.count { it.kind == "playlist" }}个播放列表"
                    section == "搜索" && searchFilter.type == "channel" || section == "订阅" && subscriptionChannels -> "${rows.count { it.kind == "channel" }}个频道"
                    section == "播放列表" -> "${videoCount}个视频（有效且已去重）"
                    videoCount != rows.size -> "${rows.size}项"
                    else -> "${videoCount}个视频"
                }, Modifier.then(if (display.denseTv) Modifier.weight(1f) else Modifier), color = Muted,
                    fontSize = (if (display.denseTv) 14 else 16).sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (next.isNotBlank()) TvAction("加载下一页", enabled = !busy, categoryChip = true) { load(true) }
                if (videoCount > 0) TvAction("加入队列", enabled = !busy, categoryChip = true) {
                    val previous = playbackQueue.size
                    playbackQueue = youtubeAppendQueue(playbackQueue, rows); manualQueue = playbackQueue.isNotEmpty()
                    message = "新增${playbackQueue.size - previous}个，共${playbackQueue.size}个，剩余${100 - playbackQueue.size}个位置"
                }
            }
        }
    }
    }
    if (settingsOpen) YouTubeModuleSettings(history, close = ::closeModuleSettings, oauthConfigOpen = configOpen, openOAuth = { configOpen = true }, openAccount = { saveRoute(); settingsOpen = false; cancel(); clearPlaylistRoute(); clearChannelRoute(); section = "账号"; rows = emptyList(); next = "" },
        checkNetwork = { provider.connections() }, cachedItems = { catalogCache.itemCount() }, clearCache = { catalogCache.clear(); preparation.clear(); initialBuffer.clear() },
        clearQueue = { playbackQueue = emptyList(); manualQueue = false; history.enqueueQueue(emptyList(), false) })
    if (accountsOpen) YouTubeAccountsDialog(store, close = { accountsOpen = false }, select = { id, preserveCurrent ->
        cancel(); preparation.clear(); initialBuffer.clear()
        if (preserveCurrent) {
            history.enqueueQueue(playbackQueue, manualQueue)
            withContext(Dispatchers.IO) {
                android.os.Trace.beginSection("YouTube.selectAccount")
                try { store.selectAccount(id) }
                finally { android.os.Trace.endSection() }
            }
        }
        accountsOpen = false
        accountChanged(id)
    })
    if (configOpen) OAuthConfigDialog(store, dismiss = { configOpen = false }, saved = {
        cancel(); preparation.clear()
        if (playlist.isNotBlank()) { section = "账号"; channel = ""; rows = emptyList(); next = "" }
        clearPlaylistRoute(); accountEpoch++; signed = false; configOpen = false; message = "客户端配置已保存，所有账号档案需重新授权；选择账号后生成二维码"
    })
    if (musicFilterOpen) YouTubeMusicFilterDialog(musicFilter, close = { musicFilterOpen = false }, apply = {
        musicFilter = it; musicFilterOpen = false; rows = emptyList(); next = ""; anchor = ""; load(refresh = true)
    })
    if (searchFilterOpen) YouTubeSearchFilterDialog(searchFilter, close = { searchFilterOpen = false }, apply = {
        searchFilter = it; searchFilterOpen = false; rows = emptyList(); next = ""; anchor = ""
        if (searchDraft.isNotBlank()) submitSearch(searchDraft)
    })
    if (searchHistoryOpen) YouTubeSearchHistoryDialog(history, close = { searchHistoryOpen = false }, select = { searchHistoryOpen = false; submitSearch(it) })
}

@Composable
private fun YouTubeTopicRow(
    denseTv: Boolean,
    lowPower: Boolean,
    content: LazyListScope.() -> Unit,
) {
    val listState = rememberLazyListState()
    val showStartFade by remember(listState) { derivedStateOf { listState.canScrollBackward } }
    val showEndFade by remember(listState) { derivedStateOf { listState.canScrollForward } }
    val contentPadding = if (denseTv) {
        PaddingValues(start = 6.dp, end = 44.dp, top = 4.dp, bottom = 4.dp)
    } else {
        PaddingValues(start = 8.dp, end = 48.dp, top = 6.dp, bottom = 6.dp)
    }
    val edgeFadeModifier = if (!lowPower && (showStartFade || showEndFade)) {
        Modifier
            .graphicsLayer(compositingStrategy = CompositingStrategy.Offscreen)
            .drawWithContent {
                drawContent()
                if (showStartFade) {
                    val startWidth = 24.dp.toPx().coerceAtMost(size.width * 0.12f)
                    drawRect(
                        brush = Brush.horizontalGradient(
                            colors = listOf(Color.Transparent, Color.Black),
                            startX = 0f,
                            endX = startWidth,
                        ),
                        topLeft = Offset.Zero,
                        size = Size(startWidth, size.height),
                        blendMode = BlendMode.DstIn,
                    )
                }
                if (showEndFade) {
                    val endWidth = 48.dp.toPx().coerceAtMost(size.width * 0.20f)
                    val startX = (size.width - endWidth).coerceAtLeast(0f)
                    drawRect(
                        brush = Brush.horizontalGradient(
                            colors = listOf(Color.Black, Color.Transparent),
                            startX = startX,
                            endX = size.width,
                        ),
                        topLeft = Offset(startX, 0f),
                        size = Size(endWidth, size.height),
                        blendMode = BlendMode.DstIn,
                    )
                }
            }
    } else {
        Modifier
    }
    Box(Modifier.fillMaxWidth()) {
        LazyRow(
            state = listState,
            modifier = Modifier.fillMaxWidth().then(edgeFadeModifier).focusRestorer(),
            contentPadding = contentPadding,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            content = content,
        )
        if (lowPower && showEndFade) {
            Box(
                Modifier.align(Alignment.CenterEnd).padding(end = 6.dp),
                contentAlignment = Alignment.Center,
            ) {
                TvLabel("›", color = Muted, fontSize = 16.sp, maxLines = 1)
            }
        }
    }
}

internal fun deviceLoginQr(url: String): Bitmap {
    val matrix = QRCodeWriter().encode(url, BarcodeFormat.QR_CODE, 320, 320, mapOf(EncodeHintType.MARGIN to 4))
    return Bitmap.createBitmap(320, 320, Bitmap.Config.ARGB_8888).apply {
        setPixels(IntArray(320 * 320) { i -> if (matrix[i % 320, i / 320]) android.graphics.Color.BLACK else android.graphics.Color.WHITE }, 0, 320, 0, 0, 320, 320)
    }
}

@Composable internal fun OAuthConfigDialog(store: YouTubeAccountStore, dismiss: () -> Unit, saved: () -> Unit) {
    var id by remember { mutableStateOf("") }; var secret by remember { mutableStateOf("") }; var error by remember { mutableStateOf("") }
    TvDialog(onDismissRequest = dismiss) {
        LazyColumn(Modifier.widthIn(max = 700.dp).heightIn(max = 480.dp).background(Raised).padding(24.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            item { Text("电视设备 OAuth 配置", fontSize = 24.sp, color = Amber) }
            item { Text("发行版由管理员构建时统一配置，普通新安装即可扫码；本机配置用于测试或覆盖发行配置，仅对这台设备生效。更换配置会清除所有档案的本机令牌，历史保留。客户端类型必须为“电视和输入受限设备”。", color = Muted) }
            item { InputField(id, { id = it.trim().take(250) }, "OAuth Client ID") }
            item { Text("Client secret（加密保存）", color = Muted) }
            item { InputField(secret, { secret = it.trim().take(300) }, "OAuth Client secret", Modifier.fillMaxWidth(), password = true, imeAction = androidx.compose.ui.text.input.ImeAction.Done) }
            item { if (error.isNotBlank()) Text(error, color = Amber) }
            item { FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                TvAction("保存配置") { runCatching { store.configure(id, secret) }.onSuccess { secret = ""; saved() }.onFailure { error = it.message ?: "保存失败" } }
                if (com.freedesk.tv.BuildConfig.YOUTUBE_OAUTH_CLIENT_ID.isNotBlank() && com.freedesk.tv.BuildConfig.YOUTUBE_OAUTH_CLIENT_SECRET.isNotBlank())
                    TvAction("使用发行配置") { runCatching { store.useDistributionClient() }.onSuccess { saved() }.onFailure { error = "切换失败，请重试" } }
                TvAction("取消", onClick = dismiss)
            } }
        }
    }
}


