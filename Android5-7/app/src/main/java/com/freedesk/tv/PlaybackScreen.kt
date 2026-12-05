package com.freedesk.tv

import android.view.ViewGroup
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.border
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.*
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.platform.LocalContext
import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.session.MediaController
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import androidx.tv.material3.Text
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.launch
import org.json.JSONObject

fun timeLabel(ms: Long): String {
    if (ms < 0 || ms == C.TIME_UNSET) return "--:--"
    val seconds = ms / 1000
    return if (seconds >= 3600) "%d:%02d:%02d".format(seconds / 3600, seconds / 60 % 60, seconds % 60)
    else "%02d:%02d".format(seconds / 60, seconds % 60)
}

private fun Player.canSeekInCurrentItem(): Boolean =
    duration > 0 && isCurrentMediaItemSeekable && isCommandAvailable(Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM)

internal suspend fun readPlaybackDescription(payload: String): Media? = withContext(Dispatchers.Default) {
    android.os.Trace.beginSection("PlaybackScreen.decodeDescription")
    try { runCatching { Media.from(JSONObject(payload)) }.getOrNull() }
    finally { android.os.Trace.endSection() }
}

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
@Composable internal fun PlaybackScreen(controller: MediaController, pickLyrics: (String) -> Unit, lyricsRevision: Int, onExit: () -> Unit, onChannelStep: (Int) -> Unit, safeInset: Int = 0, pickArtwork: (String) -> Unit = {}, artworkRevision: Int = 0, lyricsOnline: MusicLyricsOnline? = null, artworkOnline: MusicArtworkOnline? = null, pickSubtitle: (String) -> Unit = {}, subtitleRevision: Int = 0, liveSources: List<Source> = emptyList(), liveChannels: List<Media> = emptyList(), requestNotifications: () -> Unit = {}, sessionError: String = "", onClearSessionError: () -> Unit = {}) {
    var visible by rememberSaveable { mutableStateOf(controller.currentMediaItem?.mediaMetadata?.extras?.getString("domain") != "live") }
    var panel by rememberSaveable { mutableStateOf("") }
    var panelParents by rememberSaveable { mutableStateOf<List<String>>(emptyList()) }
    var moreAnchor by rememberSaveable { mutableStateOf("") }
    val moreListState = rememberLazyListState()
    var position by remember { mutableLongStateOf(0) }
    var duration by remember { mutableLongStateOf(0) }
    var playing by remember { mutableStateOf(controller.isPlaying) }
    var seekButtonsEnabled by remember(controller) { mutableStateOf(controller.canSeekInCurrentItem()) }
    var liveWindowSeekable by remember(controller) {
        mutableStateOf(controller.isCurrentMediaItemLive && controller.isCurrentMediaItemSeekable)
    }
    var status by remember { mutableStateOf("") }
    var channelNotice by remember { mutableStateOf("") }
    var resize by rememberSaveable { mutableIntStateOf(AspectRatioFrameLayout.RESIZE_MODE_FIT) }
    var queueVersion by remember { mutableIntStateOf(0) }
    var currentItem by remember(controller) { mutableStateOf(controller.currentMediaItem) }
    var seekPreview by remember(currentItem?.mediaId) { mutableStateOf<Long?>(null) }
    var lastInteraction by remember { mutableLongStateOf(0) }
    val playbackPreferences = rememberPlaybackPreferences()
    val playbackEdit = rememberPlaybackPreferenceEditor(playbackPreferences)
    val preferenceRevision by PlaybackPreferences.revision.collectAsState()
    val seekStep = remember(playbackPreferences, preferenceRevision) { playbackPreferences[PlaybackPreferences.seekStep].takeIf { it in listOf(5, 10, 30) } ?: 10 }
    val hideSeconds = remember(playbackPreferences, preferenceRevision) { playbackPreferences[PlaybackPreferences.hideSeconds].takeIf { it in listOf(0, 3, 5, 10) } ?: 5 }
    val progressFocus = remember { FocusRequester() }
    var playbackInfo by remember { mutableStateOf<android.os.Bundle?>(null) }
    var equalizerDraft by remember { mutableStateOf<android.os.Bundle?>(null) }
    var equalizerBusy by remember { mutableStateOf(false) }
    var equalizerMessage by remember { mutableStateOf("") }
    val uiScope = rememberCoroutineScope()
    var sourceAction by remember(controller) { mutableStateOf<Job?>(null) }
    val controlRow = rememberLazyListState()
    var returnRowIndex by remember { mutableIntStateOf(0) }; var returnRowOffset by remember { mutableIntStateOf(0) }
    val pauseFocus = remember { FocusRequester() }
    val canvasFocus = remember { FocusRequester() }
    val queueFocus = remember { FocusRequester() }
    val channelFocus = remember { FocusRequester() }
    val liveLineFocus = remember { FocusRequester() }
    val moreFocus = remember { FocusRequester() }
    val programmeFocus = remember { FocusRequester() }
    val audioFocus = remember { FocusRequester() }
    val subtitleFocus = remember { FocusRequester() }
    val qualityFocus = remember { FocusRequester() }
    val controlTargets = remember { mapOf("pause" to pauseFocus, "canvas" to canvasFocus, "queue" to queueFocus,
        "channel" to channelFocus, "liveLine" to liveLineFocus, "more" to moreFocus, "programme" to programmeFocus,
        "audio" to audioFocus, "subtitle" to subtitleFocus, "quality" to qualityFocus) }
    var controlsAnchor by rememberSaveable { mutableStateOf("") }
    val controlsFocus = controlTargets[controlsAnchor]
    fun openPanel(name: String, origin: FocusRequester) {
        returnRowIndex = controlRow.firstVisibleItemIndex; returnRowOffset = controlRow.firstVisibleItemScrollOffset
        controlsAnchor = controlTargets.entries.firstOrNull { it.value === origin }?.key.orEmpty()
        panelParents = emptyList(); panel = name; moreAnchor = ""
    }
    fun openSubPanel(name: String) { moreAnchor = name; panelParents = panelParents + panel; panel = name }
    fun closePanel() {
        if (panel == "均衡器" && equalizerBusy) return
        sourceAction?.cancel()
        moreAnchor = panel; panel = panelParents.lastOrNull().orEmpty(); panelParents = panelParents.dropLast(1)
    }
    fun equalizer(action: String, args: android.os.Bundle = android.os.Bundle.EMPTY) {
        if (equalizerBusy) return
        equalizerBusy = true; equalizerMessage = ""
        uiScope.launch {
            try {
                val future = controller.sendCustomCommand(androidx.media3.session.SessionCommand(action, android.os.Bundle.EMPTY), args)
                val result = withContext(Dispatchers.IO) { future.get(5, java.util.concurrent.TimeUnit.SECONDS) }
                if (result.resultCode == androidx.media3.session.SessionResult.RESULT_SUCCESS) {
                    equalizerDraft = android.os.Bundle(result.extras)
                    if (action == MUSIC_EQUALIZER_SET) equalizerMessage = "已应用并保存"
                } else equalizerMessage = result.extras.getString("message") ?: "设置未应用，请重新读取后重试"
            } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
            catch (_: Exception) { equalizerMessage = "读取或保存失败，请重试" }
            finally { equalizerBusy = false }
        }
    }
    fun editEqualizer(edit: android.os.Bundle.() -> Unit) {
        if (!equalizerBusy) { equalizerDraft = equalizerDraft?.let { android.os.Bundle(it).apply(edit) }; equalizerMessage = "尚未应用" }
    }
    var playbackDomain by remember { mutableStateOf(controller.currentMediaItem?.mediaMetadata?.extras?.getString("domain").orEmpty()) }
    val live = playbackDomain == "live"
    val liveSidePanelOpen = live && panel in setOf("直播线路", "节目单")
    val music = playbackDomain == "music"
    val showSeekControls = !music && (!live || seekButtonsEnabled)
    val context = LocalContext.current
    val screenLifecycle = androidx.lifecycle.compose.LocalLifecycleOwner.current.lifecycle
    val preferences = remember(context) { context.getSharedPreferences("lyrics", android.content.Context.MODE_PRIVATE) }
    val assets = remember(context) { MusicAssets(context) }
    var assetRevision by remember { mutableIntStateOf(0) }
    val compatibilityOutput = remember(playbackPreferences, preferenceRevision) { playbackPreferences[PlaybackPreferences.compatibilityOutput] }
    val autoNext = remember(playbackPreferences, preferenceRevision) { playbackPreferences[PlaybackPreferences.autoNext] }
    val payload = currentItem?.mediaMetadata?.extras?.getString("media")
    var retryItem by remember(controller) { mutableStateOf(currentItem) }
    val library = (context.applicationContext as FreedeskApplication).library
    var retrySourceDigest by remember(controller) { mutableStateOf<Deferred<String>?>(null) }
    val retryPayload = retryItem?.mediaMetadata?.extras?.getString("media")
    val description = remember(controller, retryPayload) { CompletableDeferred<Media?>().apply { if (retryPayload == null) complete(null) } }
    var retryMedia by remember(description) { mutableStateOf<Media?>(null) }
    var descriptionReady by remember(description) { mutableStateOf(retryPayload == null) }
    LaunchedEffect(description) {
        if (retryPayload != null) {
            retryMedia = readPlaybackDescription(retryPayload)
            descriptionReady = true
            description.complete(retryMedia)
        }
    }
    DisposableEffect(description) { onDispose { description.cancel() } }
    val currentMedia = retryMedia.takeIf { payload != null && payload == retryPayload }
    val liveRoute = if (live) {
        val route by LiveRouting.state.collectAsState()
        route?.takeIf { it.itemId == currentItem?.mediaId }
    } else null
    suspend fun readPlaybackSource(id: String): Source? = withContext(Dispatchers.IO) { library.source(id) }
    fun <T> checkPlaybackSource(check: suspend () -> T, onChecked: (T) -> Unit) {
        val mediaId = controller.currentMediaItem?.mediaId
        val activePanel = panel
        sourceAction?.cancel()
        sourceAction = uiScope.launch {
            val result = check()
            if (controller.currentMediaItem?.mediaId == mediaId && panel == activePanel) onChecked(result)
        }
    }
    val parserSourceId = retryMedia?.sourceId
    val showParserControls = !music && !live && (panel == "更多" || panel == "解析器")
    var parserSource by remember(parserSourceId, showParserControls) { mutableStateOf<Source?>(null) }
    LaunchedEffect(parserSourceId, showParserControls) {
        if (showParserControls && parserSourceId != null) parserSource = readPlaybackSource(parserSourceId)
    }
    // A transient empty queue may retain the directory, but only a current live item can use it.
    val directoryItem = currentItem ?: retryItem
    val directoryIdentity = remember(directoryItem, live) {
        if (live) playbackIdentity(directoryItem)?.takeIf { it.domain == "live" } else null
    }
    val currentLiveIdentity = directoryIdentity.takeIf { currentItem != null }
    val directorySource = remember(liveSources, directoryIdentity?.sourceId) {
        liveSources.firstOrNull { it.id == directoryIdentity?.sourceId && it.kind == -1 && it.enabled && it.supported }
    }
    val liveSource = directorySource.takeIf { currentLiveIdentity != null }
    var loadedLiveChannels by remember(directorySource?.id, directorySource?.configDigest) { mutableStateOf<List<Media>>(emptyList()) }
    var liveChannelsBusy by remember(directorySource?.id, directorySource?.configDigest) { mutableStateOf(false) }
    var liveChannelsMessage by remember(directorySource?.id, directorySource?.configDigest) { mutableStateOf("") }
    var liveChannelsRetry by remember(directorySource?.id, directorySource?.configDigest) { mutableIntStateOf(0) }
    val suppliedChannels = remember(liveChannels, liveSource?.id) { playableLiveChannels(liveChannels, liveSource?.id.orEmpty()) }
    val availableChannels = if (liveSource == null) emptyList() else if (loadedLiveChannels.isNotEmpty()) loadedLiveChannels else suppliedChannels
    LaunchedEffect(panel == "频道", liveSource?.id, liveSource?.configDigest, liveChannelsRetry) {
        if (panel != "频道") return@LaunchedEffect
        liveChannelsBusy = false
        if (liveSource == null) { liveChannelsMessage = "当前来源已停用、移除或尚未加载，请返回直播列表"; return@LaunchedEffect }
        if (loadedLiveChannels.isNotEmpty() || (liveChannelsRetry == 0 && suppliedChannels.isNotEmpty())) return@LaunchedEffect
        liveChannelsBusy = true; liveChannelsMessage = ""
        try {
            val before = readPlaybackSource(liveSource.id)
            check(before?.enabled == true && before.kind == -1 && before.supported && before.configDigest == liveSource.configDigest) { "直播来源已变化" }
            val result = kotlinx.coroutines.withTimeout(20_000) { CatalogRepository(context).page(liveSource).media }
            val actual = readPlaybackSource(liveSource.id)
            check(actual?.enabled == true && actual.kind == -1 && actual.supported && actual.configDigest == liveSource.configDigest) { "直播来源已变化，请重新打开频道列表" }
            loadedLiveChannels = playableLiveChannels(result, liveSource.id)
            if (loadedLiveChannels.isEmpty()) liveChannelsMessage = "当前来源没有可用频道"
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            if (cancelled is kotlinx.coroutines.TimeoutCancellationException) liveChannelsMessage = "读取频道超时，请重试" else throw cancelled
        } catch (_: Exception) { liveChannelsMessage = "读取频道失败，请重试或返回直播列表" }
        finally { liveChannelsBusy = false }
    }
    fun selectLiveChannel(channel: Media) {
        val selection = liveChannelEpisode(channel)
        val actual = playbackIdentity(controller.currentMediaItem)
        if (selection == null || actual == null || actual != currentLiveIdentity || channel.sourceId != actual.sourceId || liveSource == null) {
            liveChannelsMessage = "频道来源已变化，请重新读取后选择"; return
        }
        checkPlaybackSource({
            val source = readPlaybackSource(channel.sourceId)
            source?.enabled == true && source.supported && source.kind == -1 && source.configDigest == liveSource.configDigest
        }) { allowed ->
            if (!allowed) { liveChannelsMessage = "频道来源已变化，请重新读取后选择"; return@checkPlaybackSource }
            if (channel.id != actual.mediaId || controller.playerError != null || controller.playbackState in setOf(Player.STATE_IDLE, Player.STATE_ENDED)) {
                controller.setMediaItem(livePlaybackItem(channel, selection.second, selection.first.name)); controller.prepare(); controller.play()
            }
            panelParents = emptyList(); panel = ""; visible = false; controlsAnchor = ""; channelNotice = "频道 · ${channel.title}"
        }
    }
    val currentEpisode = originalEpisode(currentItem)
    val currentLine = currentItem?.mediaMetadata?.extras?.getString("line").orEmpty()
    val songId = currentMedia?.id.orEmpty()
    var refreshAsset by remember(payload) { mutableStateOf("") }
    var artwork by remember(payload) { mutableStateOf("") }
    var artworkStatus by remember(payload) { mutableStateOf("正在读取封面…") }
    var lyrics by remember(songId) { mutableStateOf<Lyrics?>(null) }
    var lyricsStatus by remember(songId) { mutableStateOf("尚未绑定歌词，可在“更多”中导入") }
    var lyricsOffset by remember(songId) { mutableLongStateOf(preferences.getLong("offset:$songId", 0).coerceIn(-10_000, 10_000)) }
    var lyricTimeBase by remember(songId) { mutableStateOf(preferences.getString("cueTimeBase:$songId", "file") ?: "file") }
    val subtitlePreferences = remember(context) { context.getSharedPreferences("subtitle", android.content.Context.MODE_PRIVATE) }
    val subtitleSize = remember(playbackPreferences, preferenceRevision) { playbackPreferences[PlaybackPreferences.subtitleSize].takeIf { it in listOf(20, 24, 27, 32) } ?: 27 }
    val subtitleBottom = remember(playbackPreferences, preferenceRevision) { playbackPreferences[PlaybackPreferences.subtitleBottom].takeIf { it in listOf(48, 80, 120, 150, 240) } ?: 150 }
    val subtitleFileKey = if (songId.isEmpty()) "" else subtitleKey(songId, currentEpisode.name)
    var subtitleFile by remember(subtitleFileKey) { mutableStateOf<SubtitleFile?>(null) }
    var subtitleStatus by remember(subtitleFileKey) { mutableStateOf("未挂载外挂字幕") }
    var subtitleOffset by remember(subtitleFileKey) { mutableLongStateOf(if (subtitleFileKey.isEmpty()) 0 else subtitlePreferences.getLong("offset:$subtitleFileKey", 0).coerceIn(-10_000, 10_000)) }
    var videoSurface by remember { mutableStateOf<android.view.View?>(null) }
    LaunchedEffect(subtitleFileKey, subtitleRevision) {
        if (subtitleFileKey.isEmpty()) return@LaunchedEffect
        val binding = withContext(Dispatchers.IO) { subtitleBinding(subtitlePreferences, subtitleFileKey) }
        if (binding == null) { subtitleFile = null; subtitleStatus = "未挂载外挂字幕"; return@LaunchedEffect }
        subtitleFile = null; subtitleStatus = "正在读取 ${binding.second}…"
        val loaded = withContext(Dispatchers.IO) {
            runCatching {
                val bytes = context.contentResolver.openInputStream(android.net.Uri.parse(binding.first))?.use { it.readBytesBounded(1024 * 1024) } ?: error("字幕文件不可读，请重新选择")
                SubtitleFile.parse(binding.second, bytes)
            }
        }
        subtitleFile = loaded.getOrNull()
        subtitleStatus = loaded.fold({ "已挂载 · ${it.cues.size} 条 · 偏移 $subtitleOffset ms" }, { it.message?.take(120) ?: "字幕读取失败，请重新选择" })
    }
    LaunchedEffect(payload, descriptionReady, lyricsRevision, artworkRevision, assetRevision, music) {
        lyrics = null
        artwork = ""
        if (music && currentMedia != null) {
            lyricsStatus = "正在读取歌词…"
            try {
                val result = assets.load(currentMedia, refresh = refreshAsset) { value, label ->
                    withContext(Dispatchers.Main) { lyrics = value; lyricsStatus = label }
                }
                lyrics = result.lyrics; lyricsStatus = result.lyricsStatus
                artwork = result.cover; artworkStatus = result.coverStatus
                refreshAsset = ""
            } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
            catch (_: Exception) { lyricsStatus = "音乐身份或授权已变化，请刷新曲库"; artworkStatus = lyricsStatus }
        }
    }
    fun editAsset(action: suspend (Media) -> Unit) {
        val target = currentMedia ?: return
        uiScope.launch {
            try {
                withContext(Dispatchers.IO) { action(target) }
                lyricTimeBase = preferences.getString("cueTimeBase:$songId", "file") ?: "file"
                assetRevision++
            }
            catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
            catch (_: Exception) { status = "资源操作失败，请重试" }
        }
    }
    var canvasGesture by remember { mutableStateOf<Int?>(null) }
    var stoppingForExit by remember { mutableStateOf(false) }
    fun exitPlayback(stop: Boolean) {
        val itemId = controller.currentMediaItem?.mediaId.orEmpty()
        if (!stop) { onExit(); return }
        if (stoppingForExit) {
            // 用户在退出等待期间再次按返回键：立即本地停播并强制退出，绝不锁死在黑屏。
            runCatching { controller.pause(); controller.stop() }
            onExit()
            return
        }
        stoppingForExit = true
        uiScope.launch {
            try {
                val future = controller.sendCustomCommand(androidx.media3.session.SessionCommand(STOP_VIDEO_PLAYBACK, android.os.Bundle.EMPTY),
                    android.os.Bundle().apply { putString("itemId", itemId) })
                withContext(Dispatchers.IO) { future.get(2, java.util.concurrent.TimeUnit.SECONDS) }
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                runCatching { controller.pause(); controller.stop() }
            } finally {
                stoppingForExit = false
                onExit()
            }
        }
    }
    fun goBack() {
        sourceAction?.cancel()
        // 若点播尚未进入播放（获取不到时长/解析中/解析失败），单次返回直接中断并退出，不再先隐藏控制条留纯黑屏。
        if (panel.isBlank() && seekPreview == null && !music && !live && (currentItem == null || (!playing && duration <= 0L))) {
            exitPlayback(stop = true)
            return
        }
        when (playerBackLayer(panel.isNotBlank(), seekPreview != null, visible)) {
            PlayerBackLayer.PANEL -> closePanel()
            PlayerBackLayer.PREVIEW -> { seekPreview = null; lastInteraction++ }
            PlayerBackLayer.CONTROLS -> { visible = false; controlsAnchor = "" }
            PlayerBackLayer.EXIT -> exitPlayback(stop = !music && !live)
        }
    }
    BackHandler { goBack() }
    DisposableEffect(controller) {
        var lastLiveNotice = controller.currentMediaItem?.mediaMetadata?.extras?.getString("liveNotice").orEmpty()
        fun trackRetryItem(item: androidx.media3.common.MediaItem) {
            if (retrySourceDigest == null || item.mediaId != retryItem?.mediaId) {
                retrySourceDigest?.cancel()
                val media = item.mediaMetadata.extras?.getString("media")
                retrySourceDigest = uiScope.async(Dispatchers.IO) {
                    runCatching { media?.let { JSONObject(it).optString("sourceId") }
                        ?.takeIf(String::isNotBlank)?.let { library.source(it)?.configDigest } }.getOrNull().orEmpty()
                }
            }
            retryItem = item
        }
        controller.currentMediaItem?.let(::trackRetryItem)
        val listener = object : Player.Listener {
            override fun onIsPlayingChanged(isPlaying: Boolean) { playing = isPlaying }
            override fun onEvents(player: Player, events: Player.Events) {
                currentItem = player.currentMediaItem
                if (player.mediaItemCount > 0 && currentItem != null &&
                    player.playbackState in setOf(Player.STATE_BUFFERING, Player.STATE_READY)
                ) {
                    onClearSessionError()
                }
                liveWindowSeekable = player.isCurrentMediaItemLive && player.isCurrentMediaItemSeekable
                seekButtonsEnabled = player.canSeekInCurrentItem()
                player.currentMediaItem?.let(::trackRetryItem)
                player.currentMediaItem?.mediaMetadata?.extras?.getString("domain")?.let { playbackDomain = it }
                val notice = player.currentMediaItem?.mediaMetadata?.extras?.let { it.getString("liveNotice").orEmpty().ifBlank { it.getString("nextNotice").orEmpty() } }.orEmpty()
                if (notice.isNotBlank() && notice != lastLiveNotice) {
                    if (notice.startsWith("正在恢复直播")) channelNotice = notice
                    else if (notice.startsWith("直播未能") || notice.startsWith("时移中断") ||
                        notice.startsWith("线路已锁定") || notice.startsWith("直播来源已变化")) visible = true
                    else if (player.currentMediaItem?.mediaMetadata?.extras?.getString("domain") != "live") visible = true
                }
                lastLiveNotice = notice
                queueVersion++
            }
            override fun onPlaybackStateChanged(state: Int) {
                status = when {
                    state == Player.STATE_BUFFERING -> "缓冲中…"
                    state == Player.STATE_ENDED && controller.mediaItemCount > 0 && controller.currentMediaItem != null && sessionError.isBlank() -> "播放结束"
                    else -> ""
                }
            }
            override fun onPlayerError(error: PlaybackException) { status = playbackFailureMessage(error); visible = true }
        }
        controller.addListener(listener)
        onDispose { controller.removeListener(listener); retrySourceDigest?.cancel(); sourceAction?.cancel() }
    }
    // Lyrics and external captions use the same clock even when the controls are hidden.
    val needsPlaybackProgress = (visible && !liveSidePanelOpen) || music || subtitleFile != null
    LaunchedEffect(controller, needsPlaybackProgress) {
        if (!needsPlaybackProgress) return@LaunchedEffect
        while (true) {
            position = controller.currentPosition
            duration = controller.duration
            liveWindowSeekable = controller.isCurrentMediaItemLive && controller.isCurrentMediaItemSeekable
            seekButtonsEnabled = controller.canSeekInCurrentItem()
            delay(500)
        }
    }
    LaunchedEffect(visible, panel, playing, lastInteraction, seekPreview, status, hideSeconds, music) {
        if (!music && visible && panel.isBlank() && playing && seekPreview == null && status.isBlank() && hideSeconds > 0) {
            delay(hideSeconds * 1000L); visible = false
        }
    }
    // Switching from touch to remote must not steal focus from a timeline already being operated.
    LaunchedEffect(visible, panel) {
        if (panel.isNotBlank()) return@LaunchedEffect
        if (visible) {
            if (controlsAnchor.isNotBlank()) controlRow.scrollToItem(returnRowIndex, returnRowOffset)
            else controlRow.scrollToItem(0)
        }
        withFrameNanos { }
        if (!visible) {
            canvasFocus.requestFocus()
            return@LaunchedEffect
        }
        val target = controlsFocus?.takeUnless { it === canvasFocus } ?: pauseFocus
        if (!runCatching { target.requestFocus() }.getOrDefault(false)) {
            // At large text scales the pause button may start outside the small viewport.
            controlRow.scrollToItem(if (showSeekControls) 1 else 0)
            withFrameNanos { }
            runCatching { pauseFocus.requestFocus() }
        }
    }
    LaunchedEffect(panel) { if (panel == "均衡器") { equalizerDraft = null; equalizer(MUSIC_EQUALIZER_STATUS) } }
    LaunchedEffect(panel, controller, currentItem?.mediaId) {
        playbackInfo = null
        if (panel == "播放信息") while (true) {
            val future = controller.sendCustomCommand(androidx.media3.session.SessionCommand(PLAYBACK_DIAGNOSTICS, android.os.Bundle.EMPTY), android.os.Bundle.EMPTY)
            try {
                val result = withContext(Dispatchers.IO) { future.get(3, java.util.concurrent.TimeUnit.SECONDS) }
                playbackInfo = result.extras.takeIf { result.resultCode == androidx.media3.session.SessionResult.RESULT_SUCCESS }
            } catch (cancelled: kotlinx.coroutines.CancellationException) { future.cancel(true); throw cancelled }
            catch (_: Exception) { playbackInfo = null }
            delay(1000)
        }
    }
    LaunchedEffect(channelNotice) { if (channelNotice.isNotBlank()) { delay(3000); channelNotice = "" } }
    LaunchedEffect(payload) { if (panel in setOf("在线歌词候选", "在线封面候选")) closePanel() }
    Box(Modifier.fillMaxSize().background(Color.Black).focusRequester(canvasFocus).onPreviewKeyEvent { event ->
        if (event.type == KeyEventType.KeyDown) lastInteraction++
        // Handle physical TV Back before focused controls consume it to clear focus.
        if (canvasGesture == event.nativeKeyEvent.keyCode) {
            if (event.type == KeyEventType.KeyDown && event.nativeKeyEvent.repeatCount > 0 && event.key in listOf(Key.DirectionLeft, Key.DirectionRight) && controller.isCurrentMediaItemSeekable) {
                val multiplier = if (event.nativeKeyEvent.repeatCount >= 15) 6 else if (event.nativeKeyEvent.repeatCount >= 5) 3 else 1
                seekPreview = playbackSeekTarget(seekPreview ?: controller.currentPosition, seekStep * 1000L * multiplier * if (event.key == Key.DirectionLeft) -1 else 1, controller.duration)
            }
            if (event.type == KeyEventType.KeyUp) { canvasGesture = null; if (seekPreview != null) progressFocus.requestFocus() }
            true
        } else if (event.key == Key.Back) {
            if (event.type == KeyEventType.KeyUp) goBack()
            true
        } else if (event.nativeKeyEvent.keyCode in listOf(android.view.KeyEvent.KEYCODE_MEDIA_FAST_FORWARD, android.view.KeyEvent.KEYCODE_MEDIA_REWIND)) {
            if (event.type == KeyEventType.KeyDown) {
                visible = true
                if (controller.isCurrentMediaItemSeekable && controller.isCommandAvailable(Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM)) {
                    playbackSeekTarget(controller.currentPosition, seekStep * 1000L * if (event.nativeKeyEvent.keyCode == android.view.KeyEvent.KEYCODE_MEDIA_REWIND) -1 else 1, controller.duration)?.let { controller.seekTo(it) }
                }
            }
            true
        } else if (live && visible && panel.isBlank() && liveWindowSeekable &&
            event.type == KeyEventType.KeyDown && event.key == Key.DirectionUp) {
            progressFocus.requestFocus()
        } else if (!visible && live && event.type == KeyEventType.KeyDown && event.key in listOf(Key.DirectionUp, Key.DirectionDown)) {
            val step = if (event.key == Key.DirectionUp) -1 else 1
            if (availableChannels.isNotEmpty()) {
                val index = availableChannels.indexOfFirst { it.id == currentLiveIdentity?.mediaId }
                val next = if (index >= 0) availableChannels.getOrNull(index + step) else null
                if (next != null) selectLiveChannel(next) else channelNotice = if (step < 0) "已到第一个可用频道" else "已到最后一个可用频道"
            } else if (liveSources.isEmpty()) onChannelStep(step) else openPanel("频道", canvasFocus)
            true
        } else if (!visible && live && event.type == KeyEventType.KeyDown && event.key == Key.DirectionLeft) {
            openPanel("频道", canvasFocus)
            true
        } else if (!visible && live && event.type == KeyEventType.KeyDown && event.key == Key.DirectionRight) {
            openPanel("线路", canvasFocus)
            true
        } else if (!visible && live && event.key in listOf(Key.DirectionCenter, Key.Enter)) {
            if (event.type == KeyEventType.KeyUp) { visible = true; lastInteraction++ }
            true
        } else if (!visible && event.type == KeyEventType.KeyDown && event.key in listOf(Key.DirectionUp, Key.DirectionDown, Key.DirectionLeft, Key.DirectionRight, Key.DirectionCenter, Key.Enter)) {
            canvasGesture = event.nativeKeyEvent.keyCode
            if (event.key in listOf(Key.DirectionLeft, Key.DirectionRight) && controller.isCurrentMediaItemSeekable) {
                playbackSeekTarget(controller.currentPosition, seekStep * 1000L * if (event.key == Key.DirectionLeft) -1 else 1, controller.duration)?.let(controller::seekTo)
            } else if (event.key in listOf(Key.DirectionCenter, Key.Enter)) {
                if (controller.isPlaying) controller.pause() else { if (controller.playbackState == Player.STATE_IDLE) controller.prepare(); controller.play() }
            }
            visible = true; true
        } else false
    }.focusable()) {
        key(compatibilityOutput && !music) { AndroidView(factory = { context -> videoPlayerView(context, compatibilityOutput && !music).apply {
            useController = false; player = controller; isFocusable = false
            descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
        } }, modifier = Modifier.fillMaxSize(), update = { view ->
            if (view.player !== controller) view.player = controller
            if (view.resizeMode != resize) view.resizeMode = resize
            if (videoSurface !== view.videoSurfaceView) videoSurface = view.videoSurfaceView
        }, onRelease = { if (videoSurface === it.videoSurfaceView) videoSurface = null; it.player = null }) }
        Box(Modifier.matchParentSize().semantics { contentDescription = "播放画面，轻点显示或隐藏控件" }
            .pointerInput(Unit) { detectTapGestures { lastInteraction++; visible = !visible } })
        if (live && !visible && !liveSidePanelOpen && channelNotice.isNotBlank()) Text(channelNotice, Modifier.align(Alignment.TopStart).padding(24.dp), color = Amber, fontSize = 20.sp)
        if (music) Row(Modifier.align(Alignment.Center).padding(start = 40.dp, end = 40.dp, bottom = 100.dp), horizontalArrangement = Arrangement.spacedBy(32.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.width(240.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            if (artwork.isNotBlank()) coil.compose.AsyncImage(model = artwork, contentDescription = "当前曲目封面", modifier = Modifier.size(144.dp))
            else Text("♫", fontSize = 48.sp, color = Amber)
            Text(currentItem?.mediaMetadata?.title?.toString().orEmpty(), fontSize = 34.sp, color = Amber)
            currentMedia?.let { media -> Text(listOf(media.artist, media.album).filter(String::isNotBlank).joinToString(" · "), fontSize = 18.sp, color = Muted) }
            val sourceId = currentMedia?.sourceId
            var musicSourceLabel by remember(sourceId) { mutableStateOf(if (sourceId == "local") "本地音乐" else "") }
            LaunchedEffect(sourceId) {
                if (!sourceId.isNullOrEmpty() && sourceId != "local") musicSourceLabel = withContext(Dispatchers.IO) {
                    runCatching { MusicLocations(context).get(sourceId).let { "${it.name} · ${it.kindLabel}" } }.getOrDefault("网络音乐")
                }
            }
            Text(if (musicSourceLabel.isEmpty()) "正在播放" else "正在播放 · $musicSourceLabel", fontSize = 20.sp, color = Muted, maxLines = 2)
            }
            Column(Modifier.widthIn(max = 550.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            val currentLyrics = lyrics
            if (currentLyrics == null) Text(lyricsStatus, color = Muted, fontSize = 18.sp)
            else if (currentLyrics.lines.isEmpty()) LazyColumn(Modifier.heightIn(max = 220.dp).widthIn(max = 700.dp)) {
                item { Text(currentLyrics.plain, color = Ink, fontSize = 23.sp) }
            } else {
                val active = currentLyrics.active(musicLyricPosition(position, currentMedia?.segment, lyricTimeBase), lyricsOffset)
                val rows = if (active < 0) currentLyrics.lines.take(3) else currentLyrics.lines.subList((active - 1).coerceAtLeast(0), (active + 3).coerceAtMost(currentLyrics.lines.size))
                rows.forEach { line -> Text(line.text, fontSize = if (active >= 0 && line.time == currentLyrics.lines[active].time) 26.sp else 21.sp,
                    color = if (active >= 0 && line.time == currentLyrics.lines[active].time) Amber else Muted) }
            }
            }
        }
        val activeSubtitle = if (music || subtitleFile == null) null else if (controller.isCurrentMediaItemLive) null else subtitleFile?.active(position, subtitleOffset)
        if (activeSubtitle != null) Box(Modifier.align(Alignment.BottomCenter).padding(start = 72.dp, end = 72.dp, bottom = (if (visible) maxOf(subtitleBottom, 200) else subtitleBottom).dp)) {
            Text(activeSubtitle.text, color = Color.White, fontSize = subtitleSize.sp, fontWeight = FontWeight.Medium,
                modifier = Modifier.background(Color(0xAA000000), RoundedCornerShape(8.dp)).padding(horizontal = 16.dp, vertical = 8.dp))
        }
        PlayerChrome(Modifier.align(Alignment.BottomCenter).fillMaxWidth(), visible && !liveSidePanelOpen, safeInset) {
            val item = currentItem ?: retryItem
            val title = (item?.mediaMetadata?.title?.toString() ?: "正在播放") +
                if (playbackDomain == "vod") " · ${originalEpisode(item).name}" else ""
            val badge = if (!music && currentItem != null) {
                val size = controller.videoSize
                val tracks = controller.currentTracks
                remember(size, tracks) { currentVideoBadge(size.width, size.height, selectedPlaybackFormat(tracks, C.TRACK_TYPE_VIDEO)) }
            } else ""
            PlayerHeading(title, badge, position, duration)
            if (sessionError.isNotBlank() && (currentItem == null || controller.mediaItemCount == 0 || controller.playbackState == Player.STATE_IDLE)) {
                Text(sessionError, color = Amber)
            } else if (currentItem == null && retryMedia != null && !music && !live) {
                Text("尚未进入播放，系统已自动轮询可用解析器，可重试或更换线路", color = Amber)
            }
            if (status.isNotBlank() && !(status == "播放结束" && (sessionError.isNotBlank() || currentItem == null))) {
                Text(status, fontSize = 16.sp, color = Amber)
            }
            val originalNotice = currentItem?.mediaMetadata?.extras?.getString("liveNotice").orEmpty()
            val liveNotice = when {
                controller.playbackState == Player.STATE_IDLE -> liveRoute?.message?.ifBlank { originalNotice } ?: originalNotice
                originalNotice.startsWith("正在恢复直播") && liveRoute?.firstFrame == true -> "已切换备用线路"
                else -> originalNotice
            }
            if (liveNotice.isNotBlank()) Text(liveNotice, fontSize = 16.sp, color = Amber)
            currentItem?.mediaMetadata?.extras?.getString("nextNotice")?.let { Text(it, fontSize = 16.sp, color = Amber) }
            PlaybackTimeline(controller, position, duration, seekStep * 1000L, live, seekPreview,
                { seekPreview = it }, progressFocus, pauseFocus) { lastInteraction++ }
            fun retryCurrentPlayback() {
                val target = retryItem
                val sourceDigest = retrySourceDigest
                onClearSessionError()
                status = "正在重试解析…"
                checkPlaybackSource({
                    val media = if (music) null else description.await()
                    val digest = if (media != null) sourceDigest?.await().orEmpty() else ""
                    val allowed = digest.isBlank() || media?.let { readPlaybackSource(it.sourceId) }?.let {
                        it.enabled && it.supported && it.configDigest == digest
                    } == true
                    allowed to media
                }) { (allowed, media) ->
                    if (!allowed) { status = "来源或批准已变化，请返回列表重新打开"; return@checkPlaybackSource }
                    if (retryItem?.mediaId != target?.mediaId) return@checkPlaybackSource
                    if (media != null) {
                        val episode = originalEpisode(target); val line = target?.mediaMetadata?.extras?.getString("line").orEmpty()
                        if (live) controller.setMediaItem(retryLiveItem(media, episode, line))
                        else controller.setMediaItem(playbackItem(media, episode, line),
                            if (currentItem == null) 0 else controller.currentPosition.coerceAtLeast(0))
                    }
                    controller.prepare(); controller.play()
                }
            }
            LazyRow(state = controlRow, contentPadding = PaddingValues(8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (showSeekControls) item { TvAction("快退${seekStep}秒", enabled = seekButtonsEnabled) {
                    if (controller.canSeekInCurrentItem()) playbackSeekTarget(controller.currentPosition, -seekStep * 1000L, controller.duration)?.let(controller::seekTo)
                    lastInteraction++
                } }
                item { TvAction(if (playing) "暂停" else "播放", Modifier.focusRequester(pauseFocus).focusProperties { up = progressFocus }, primary = true) {
                    if (controller.isPlaying) controller.pause()
                    else if (currentItem == null && retryItem != null && !music) {
                        retryCurrentPlayback()
                    } else {
                        // A process-restored video is intentionally idle. Re-submit it through
                        // MediaController so dynamic sources are resolved only after this action.
                        if (controller.playbackState == Player.STATE_IDLE && !music) {
                            val item = currentItem
                            checkPlaybackSource({ if (payload != null && payload == retryPayload) description.await() else null }) { media ->
                                if (controller.currentMediaItem?.mediaId != item?.mediaId || controller.playbackState != Player.STATE_IDLE) return@checkPlaybackSource
                                if (media != null) {
                                    val episode = originalEpisode(item)
                                    if (live) controller.setMediaItem(retryLiveItem(media, episode, currentLine))
                                    else controller.setMediaItem(playbackItem(media, episode, currentLine), controller.currentPosition.coerceAtLeast(0))
                                }
                                controller.prepare(); controller.play()
                            }
                        } else {
                            if (controller.playbackState == Player.STATE_IDLE) controller.prepare()
                            controller.play()
                        }
                    }
                } }
                if (showSeekControls) item { TvAction("快进${seekStep}秒", enabled = seekButtonsEnabled) {
                    if (controller.canSeekInCurrentItem()) playbackSeekTarget(controller.currentPosition, seekStep * 1000L, controller.duration)?.let(controller::seekTo)
                    lastInteraction++
                } }
                if (!music && live) item { TvAction("回到直播", enabled = liveWindowSeekable) {
                    if (controller.isCurrentMediaItemLive && controller.isCurrentMediaItemSeekable) {
                        val item = controller.currentMediaItem
                        val route = liveRoute
                        if (controller.playbackState != Player.STATE_IDLE) controller.seekToDefaultPosition()
                        else if (route != null && currentMedia != null && item != null) uiScope.launch {
                            val result = controller.sendCustomCommand(androidx.media3.session.SessionCommand(LIVE_ROUTE_ACTION, android.os.Bundle.EMPTY),
                                android.os.Bundle().apply {
                                    putString("channel", route.channelId); putString("routes", route.routes)
                                    putString("itemId", item.mediaId); putString("operation", "validateReturnToLive")
                                })
                            val message = withContext(Dispatchers.IO) {
                                runCatching {
                                    val reply = result.get(5, java.util.concurrent.TimeUnit.SECONDS)
                                    check(reply.resultCode == androidx.media3.session.SessionResult.RESULT_SUCCESS)
                                    reply.extras.getString("message").orEmpty()
                                }
                                    .getOrDefault("返回直播未完成，请重试")
                            }
                            if (controller.currentMediaItem?.mediaId == item.mediaId && controller.playbackState == Player.STATE_IDLE &&
                                screenLifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)) {
                                if (message.isNotBlank()) status = message
                                else {
                                    controller.setMediaItem(retryLiveItem(currentMedia, originalEpisode(item), currentLine))
                                    controller.prepare(); controller.play()
                                }
                            }
                        }
                        lastInteraction++
                    }
                } }
                if (live) {
                    item { TvAction("频道", Modifier.focusRequester(channelFocus)) { openPanel("频道", channelFocus) } }
                    item { TvAction("线路", Modifier.focusRequester(liveLineFocus)) { openPanel("直播线路", liveLineFocus) } }
                    item { TvAction("节目单", Modifier.focusRequester(programmeFocus)) { openPanel("节目单", programmeFocus) } }
                }
                if (music) {
                    item { TvAction("上一曲") { controller.seekToPrevious() } }
                    item { TvAction("下一曲") { if (controller.hasNextMediaItem()) controller.seekToNext() else status = "已到队列末尾" } }
                    item { TvAction("队列", Modifier.focusRequester(queueFocus)) { openPanel("队列", queueFocus) } }
                }
                if (!music) {
                    item { TvAction("画质", Modifier.focusRequester(qualityFocus).focusProperties { up = progressFocus }, glyph = ActionGlyph.FILM) {
                        openPanel("画质", qualityFocus)
                    } }
                    item { TvAction("字幕", Modifier.focusRequester(subtitleFocus)) { openPanel("字幕", subtitleFocus) } }
                    item { TvAction("音轨", Modifier.focusRequester(audioFocus)) { openPanel("音轨", audioFocus) } }
                }
                item { TvAction("更多", Modifier.focusRequester(moreFocus)) { openPanel("更多", moreFocus) } }
                if (controller.playerError != null || currentItem == null || live && controller.playbackState == Player.STATE_IDLE) item {
                    TvAction("重试") { retryCurrentPlayback() }
                }
                item { TvAction("退出播放", enabled = !stoppingForExit) { exitPlayback(stop = !music) } }
            }
        }
    }
    if (panel == "节目单") key(currentMedia?.id) { LiveProgrammePanel(currentMedia, ::closePanel, requestNotifications, inPlayer = true) }
    else if (panel == "直播线路" && currentMedia != null && live) key(currentMedia.id, liveSource) { LiveRoutesPanel(currentMedia, liveSource, controller, ::closePanel, inPlayer = true) }
    else if (panel == "解析器") PlaybackParserPanel(parserSource, ::closePanel)
    else if (panel == "频道") LiveChannelPanel(availableChannels, currentLiveIdentity, liveChannelsBusy, liveChannelsMessage,
        { loadedLiveChannels = emptyList(); liveChannelsRetry++ }, ::closePanel, ::selectLiveChannel)
    else if (panel == "队列") MusicQueuePanel(controller, queueVersion, ::closePanel)
    else if (panel == "在线封面候选" && currentMedia != null) key(payload) {
        ArtworkMatchPanel(currentMedia, ::closePanel, { assetRevision++; closePanel() }, online = artworkOnline)
    }
    else if (panel == "在线歌词候选" && currentMedia != null) key(payload) {
        LyricsMatchPanel(currentMedia, ::closePanel, {
            assetRevision++
            lyricTimeBase = preferences.getString("cueTimeBase:$songId", "file") ?: "file"
            closePanel()
        }, online = lyricsOnline)
    }
    else if (panel in listOf("选集", "线路") && currentMedia != null) VodPanel(panel, currentMedia, currentEpisode, currentLine, ::closePanel) { line, episode, preservePosition ->
        checkPlaybackSource({
            val remote = readPlaybackSource(currentMedia.sourceId)?.let { it.kind in setOf(3, 4) && it.supported && it.enabled } == true
            remote || episode.url.startsWith("content:") || runCatching { CatalogParser.httpUrl(episode.url) }.isSuccess
        }) { allowed ->
            if (!allowed) { status = "此剧集需要额外解析运行时，请返回选择其他线路"; return@checkPlaybackSource }
            val start = if (preservePosition && !live) controller.currentPosition.coerceAtLeast(0) else 0
            val keepPlaying = !preservePosition || controller.playWhenReady
            controller.setMediaItem(playbackItem(currentMedia, episode, line.name), start)
            controller.prepare(); controller.playWhenReady = keepPlaying
            panelParents = emptyList(); panel = ""
        }
    }
    else if (panel.isNotBlank()) androidx.compose.runtime.key(panel) { TvSidePanel({ closePanel() }) {
        val panelFocus = remember { FocusRequester() }
        val listState = if (panel == "更多") moreListState else rememberLazyListState()
        val infoReturn = remember { FocusRequester() }
        val panelScope = rememberCoroutineScope()
        fun focusInfoReturn() { panelScope.launch {
            listState.scrollToItem((listState.layoutInfo.totalItemsCount - 1).coerceAtLeast(0))
            withFrameNanos { }
            infoReturn.requestFocus()
        } }
        var infoBodyFocused by remember { mutableStateOf(false) }
        val staticInfo = LocalReduceMotion.current
        val infoBody = if (panel != "播放信息") Modifier else Modifier.heightIn(max = 600.dp)
            .border(if (infoBodyFocused) 2.dp else 0.dp, if (infoBodyFocused) FocusOutline else Color.Transparent, RoundedCornerShape(16.dp))
            .focusRequester(panelFocus).onFocusChanged { infoBodyFocused = it.isFocused }
            .semantics { contentDescription = "播放信息内容" }
            .onPreviewKeyEvent { event ->
                if (!infoBodyFocused || event.key !in listOf(Key.DirectionUp, Key.DirectionDown, Key.DirectionRight)) false
                else {
                    if (event.type == KeyEventType.KeyDown) when (event.key) {
                        Key.DirectionRight -> focusInfoReturn()
                        Key.DirectionUp -> if (listState.canScrollBackward) panelScope.launch { if (staticInfo) listState.scrollBy(-listState.layoutInfo.viewportSize.height * 0.7f) else listState.animateScrollBy(-listState.layoutInfo.viewportSize.height * 0.7f) }
                        else -> if (listState.canScrollForward) panelScope.launch { if (staticInfo) listState.scrollBy(listState.layoutInfo.viewportSize.height * 0.7f) else listState.animateScrollBy(listState.layoutInfo.viewportSize.height * 0.7f) } else focusInfoReturn()
                    }
                    true
                }
            }.focusable()
        val audioGroups = controller.currentTracks.groups.filter { it.type == C.TRACK_TYPE_AUDIO }
        val firstAudio = audioGroups.firstNotNullOfOrNull { group -> (0 until group.length).firstOrNull { group.isTrackSupported(it) && group.isTrackSelected(it) }?.let { group to it } }
            ?: audioGroups.firstNotNullOfOrNull { group -> (0 until group.length).firstOrNull { group.isTrackSupported(it) }?.let { group to it } }
        LaunchedEffect(Unit) {
            if (panel == "更多" && moreAnchor.isEmpty()) listState.scrollToItem(0)
            if (panel == "音轨" && firstAudio != null) {
                val rows = audioGroups.flatMap { group -> (0 until group.length).filter { group.isTrackSupported(it) }.map { group to it } }
                listState.scrollToItem(rows.indexOf(firstAudio).coerceAtLeast(0) + 1)
            }
            withFrameNanos { }
            panelFocus.requestFocus()
        }
        fun first(enabled: Boolean = true) = if (enabled) Modifier.focusRequester(panelFocus) else Modifier
        LazyColumn(Modifier.fillMaxSize().then(infoBody).background(Raised, RoundedCornerShape(16.dp)).padding(24.dp), state = listState, verticalArrangement = Arrangement.spacedBy(12.dp)) {
            item {
                Column {
                    Text(panel, fontSize = 25.sp, color = Ink)
                    if (playbackEdit.status.isNotBlank()) Text(playbackEdit.status, color = Amber)
                }
            }
            if (panel == "更多") {
                item { Text(if (music) "音乐与队列" else "画面与声音", color = Muted, fontSize = 17.sp) }
                if (music) {
                    item { TvAction("播放模式", first(moreAnchor.isEmpty() || moreAnchor == "播放模式")) { openSubPanel("播放模式") } }
                    item { TvAction("歌词", first(moreAnchor == "歌词")) { openSubPanel("歌词") } }
                    item { TvAction("均衡器", first(moreAnchor == "均衡器")) { openSubPanel("均衡器") } }
                    item { TvAction("封面", first(moreAnchor == "封面")) { openSubPanel("封面") } }
                    item { TvAction("停止音乐，保留队列") { controller.stop(); panel = ""; onExit() } }
                }
                item { TvAction("倍速 ${controller.playbackParameters.speed}×", first(moreAnchor == "倍速" || !music && moreAnchor.isEmpty())) { openSubPanel("倍速") } }
                if (!music) item { TvAction("控制设置", first(moreAnchor == "控制设置")) { openSubPanel("控制设置") } }
                if (!music) item { TvAction("画质", first(moreAnchor == "画质")) { openSubPanel("画质") } }
                if (!music && currentMedia != null) {
                    item { Text("内容与线路", color = Muted, fontSize = 17.sp) }
                    if (!live) item { TvAction("选集", first(moreAnchor == "选集")) { openSubPanel("选集") } }
                    item { TvAction("线路", first(moreAnchor == "线路")) { openSubPanel("线路") } }
                    if (!live) item { TvAction(if (autoNext) "自动下一集：开" else "自动下一集：关") {
                        playbackEdit.toggle(PlaybackPreferences.autoNext)
                    } }
                }
                item { TvAction(if (resize == AspectRatioFrameLayout.RESIZE_MODE_FIT) "画面比例：适应" else "画面比例：裁切") { resize = if (resize == AspectRatioFrameLayout.RESIZE_MODE_FIT) AspectRatioFrameLayout.RESIZE_MODE_ZOOM else AspectRatioFrameLayout.RESIZE_MODE_FIT } }
                item { Text("高级工具与诊断", color = Muted, fontSize = 17.sp) }
                item { TvAction("播放信息", first(moreAnchor == "播放信息")) { openSubPanel("播放信息") } }
                if (parserSource?.kind in listOf(3, 4)) {
                    item { TvAction("解析器", first(moreAnchor == "解析器")) { openSubPanel("解析器") } }
                }
                if (!music) {
                    item { TvAction("截图保存") { captureVideoFrame(context, videoSurface) { status = it } } }
                    item { TvAction("画中画") { enterPictureInPicture(context) { status = it } } }
                    item { TvAction(if (compatibilityOutput) "兼容显示：开" else "兼容显示：关", selected = compatibilityOutput) {
                        playbackEdit.toggle(PlaybackPreferences.compatibilityOutput)
                    } }
                }
            } else if (panel == "播放信息") {
                val videoFormat = selectedPlaybackFormat(controller.currentTracks, C.TRACK_TYPE_VIDEO)
                val audioFormat = selectedPlaybackFormat(controller.currentTracks, C.TRACK_TYPE_AUDIO)
                val textTracks = controller.currentTracks.groups.count { it.type == C.TRACK_TYPE_TEXT }
                val buffered = controller.bufferedPosition
                val total = controller.duration
                val stateLabel = when (controller.playbackState) {
                    Player.STATE_IDLE -> "空闲"; Player.STATE_BUFFERING -> "缓冲中"
                    Player.STATE_READY -> if (controller.isPlaying) "播放中" else "已暂停"; Player.STATE_ENDED -> "已结束"; else -> "未知"
                }
                item { Text("播放信息 · 上下键或滑动浏览，右键到返回", fontSize = 19.sp, color = Muted) }
                item { Text("状态 · $stateLabel · 倍速 ${controller.playbackParameters.speed}×", color = Ink) }
                val actualVideoSize = controller.videoSize
                val hasVideo = controller.currentTracks.groups.any { it.type == C.TRACK_TYPE_VIDEO && it.isSelected }
                item { Text(if (hasVideo && actualVideoSize.width > 0 && actualVideoSize.height > 0) "播放器报告视频尺寸 · ${actualVideoSize.width}×${actualVideoSize.height}" else "播放器报告视频尺寸 · 未报告", color = Ink) }
                item { Text(declaredVideoInfo(videoFormat), color = Ink) }
                item { Text(declaredAudioInfo(audioFormat), color = Ink) }
                measuredAudioInfo(playbackInfo, currentItem?.mediaId.orEmpty()).forEach { line -> item { Text(line, color = Ink) } }
                measuredLoadInfo(playbackInfo, currentItem?.mediaId.orEmpty()).forEach { line -> item { Text(line, color = Ink) } }
                item { Text("字幕轨道 · $textTracks 条${subtitleFile?.let { " · 外挂 ${it.cues.size} 条（偏移 $subtitleOffset ms）" }.orEmpty()}", color = Ink) }
                item { Text("缓冲 · ${timeLabel(buffered)} / ${timeLabel(total)}${if (total > 0) "（${(buffered * 100 / total).coerceIn(0, 100)}%）" else ""}", color = Ink) }
                item { Text("丢帧 · ${PlaybackService.playbackStats.droppedFrames.get()} 帧 · 已渲染 ${PlaybackService.playbackStats.renderedFrames.get()} 帧（进程累计）", color = Ink) }
                item { Text("可跳转 · ${if (controller.isCurrentMediaItemSeekable) "是" else "否"} · 比例 · ${if (resize == AspectRatioFrameLayout.RESIZE_MODE_FIT) "适应" else "裁切"}", color = Ink) }
                item { Text("地址 · ${redactedPlaybackUrl(currentEpisode.url)}", color = Muted) }
            } else if (panel == "封面") {
                item { TvAction("选择本地封面", first(moreAnchor != "在线封面候选")) { if (songId.isNotBlank()) pickArtwork(songId); closePanel() } }
                item { Text(artworkStatus, color = Muted) }
                item { TvAction("移除手工封面") { editAsset { assets.removeCover(it) } } }
                item { TvAction("撤销封面绑定操作") { editAsset { assets.undoCover(it) } } }
                item { TvAction("重新读取封面") { refreshAsset = "cover"; assetRevision++ } }
                item { TvAction("在线专辑封面候选", first(moreAnchor == "在线封面候选")) { openSubPanel("在线封面候选") } }
            } else if (panel == "歌词") {
                item { TvAction("选择 LRC／文本歌词", first(moreAnchor != "在线歌词候选")) { if (songId.isNotBlank()) pickLyrics(songId); closePanel() } }
                if (currentMedia?.segment != null) item {
                    TvAction(if (lyricTimeBase == "file") "CUE 歌词时间基准：整轨文件" else "CUE 歌词时间基准：当前分轨") {
                        lyricTimeBase = if (lyricTimeBase == "file") "track" else "file"
                        preferences.edit().putString("cueTimeBase:$songId", lyricTimeBase).apply()
                    }
                }
                item { Text("歌词提前 ${lyricsOffset} ms · 正数提前，负数延后", color = Muted) }
                listOf("提前 100 ms" to 100L, "延后 100 ms" to -100L, "恢复默认" to 0L).forEach { (label, delta) -> item {
                    TvAction(label) {
                        lyricsOffset = (if (delta == 0L) 0 else lyricsOffset + delta).coerceIn(-10_000, 10_000)
                        preferences.edit().putLong("offset:$songId", lyricsOffset).apply()
                    }
                } }
                item { TvAction("移除手工歌词") { editAsset { assets.removeLyrics(it) } } }
                item { TvAction("撤销歌词绑定操作") { editAsset { assets.undoLyrics(it) } } }
                item { TvAction("重新读取歌词") { refreshAsset = "lyrics"; assetRevision++ } }
                item { Text(lyricsStatus, color = Muted) }
                item { TvAction("在线歌词候选", first(moreAnchor == "在线歌词候选")) { openSubPanel("在线歌词候选") } }
            } else if (panel == "播放模式") {
                listOf("顺序", "列表循环", "单曲循环", "随机").forEachIndexed { index, mode -> item { TvAction(mode, first(index == 0)) {
                    controller.shuffleModeEnabled = mode == "随机"
                    controller.repeatMode = when (mode) { "列表循环", "随机" -> Player.REPEAT_MODE_ALL; "单曲循环" -> Player.REPEAT_MODE_ONE; else -> Player.REPEAT_MODE_OFF }
                    closePanel()
                } } }
            } else if (panel == "均衡器") {
                val state = equalizerDraft
                item { Text("编辑后选择应用；返回会放弃未应用的修改。", color = Muted) }
                item { if (equalizerMessage.isNotBlank()) Text(equalizerMessage, color = Amber) }
                item { TvAction(if (equalizerBusy) "正在读取或保存…" else "重新读取当前设置", first()) { equalizer(MUSIC_EQUALIZER_STATUS) } }
                if (state == null) item { Text("正在读取当前设备音效能力…", color = Muted) }
                else if (!state.getBoolean("supported")) item { Text(state.getString("reason") ?: "当前设备不支持均衡器，正常播放不受影响", color = Muted) }
                else {
                    val enabled = state.getBoolean("enabled")
                    val frequencies = state.getIntArray("frequencies") ?: intArrayOf()
                    val levels = state.getIntArray("levels") ?: intArrayOf()
                    val range = state.getIntArray("range") ?: intArrayOf(0, 0)
                    val presets = state.getStringArray("presets") ?: emptyArray()
                    val selectedPreset = state.getInt("preset", -1)
                    item { TvAction(if (enabled) "均衡器：开" else "均衡器：关") {
                        editEqualizer { putBoolean("enabled", !enabled) }
                    } }
                    presets.forEachIndexed { index, name -> item { TvAction("预设 · ${name.ifBlank { "预设 ${index + 1}" }}${if (selectedPreset == index) " · 当前" else ""}") {
                        editEqualizer { putInt("preset", index) }
                    } } }
                    item { TvAction("自定义当前频段${if (selectedPreset < 0) " · 当前" else ""}") { editEqualizer { putInt("preset", -1) } } }
                    if (selectedPreset >= 0) item { Text("预设将在应用时生效；自定义从已读取的频段开始。", color = Muted) }
                    if (selectedPreset < 0) frequencies.indices.forEach { band -> item {
                        val hz = frequencies[band] / 1000
                        val frequency = if (hz >= 1000) "${hz / 1000f} kHz" else "$hz Hz"
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text("$frequency · ${levels.getOrElse(band) { 0 } / 100f} dB", color = Ink)
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                for ((label, delta) in listOf("降低" to -100, "提高" to 100)) TvAction(label) {
                                    editEqualizer { putIntArray("levels", levels.copyOf().apply { this[band] = (this[band] + delta).coerceIn(range[0], range[1]) }) }
                                }
                            }
                        }
                    } }
                    item { TvAction(if (equalizerBusy) "正在应用…" else "应用均衡器设置") {
                        if (!equalizerBusy) equalizer(MUSIC_EQUALIZER_SET, android.os.Bundle(state).apply { putString("operation", "apply") })
                    } }
                    item { Text("设备范围 ${range.getOrElse(0) { 0 } / 100f} 至 ${range.getOrElse(1) { 0 } / 100f} dB；频段和范围来自当前音频会话。", color = Muted) }
                }
            } else if (panel == "控制设置") {
                item { Text("快进／快退步长", color = Ink) }
                listOf(5, 10, 30).forEachIndexed { index, seconds -> item {
                    TvAction("${seconds}秒", first(index == 0), selected = seekStep == seconds) {
                        playbackEdit.set(PlaybackPreferences.seekStep, seconds)
                    }
                } }
                item { Text("控件自动隐藏", color = Ink) }
                listOf(0, 3, 5, 10).forEach { seconds -> item {
                    TvAction(if (seconds == 0) "保持显示" else "${seconds}秒后隐藏", selected = hideSeconds == seconds) {
                        playbackEdit.set(PlaybackPreferences.hideSeconds, seconds)
                    }
                } }
            } else if (panel == "倍速") {
                listOf(0.5f, 0.75f, 1f, 1.25f, 1.5f, 2f).forEachIndexed { index, speed -> item { TvAction("${speed}×", first(index == 0)) { controller.setPlaybackSpeed(speed); closePanel() } } }
            } else {
                val type = when (panel) { "音轨" -> C.TRACK_TYPE_AUDIO; "画质" -> C.TRACK_TYPE_VIDEO; else -> C.TRACK_TYPE_TEXT }
                val groups = controller.currentTracks.groups.filter { it.type == type }
                if (panel == "画质") item { TvAction("自动画质", first()) {
                    controller.trackSelectionParameters = controller.trackSelectionParameters.buildUpon().clearOverridesOfType(type).setTrackTypeDisabled(type, false).build()
                    closePanel()
                } }
                if (panel == "字幕") {
                    item { TvAction("选择外挂字幕文件（SRT／ASS／SSA）", first(), enabled = subtitleFileKey.isNotEmpty()) { pickSubtitle(subtitleFileKey); closePanel() } }
                    item { Text("外挂字幕字号", color = Ink) }
                    item { LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) { itemsIndexed(listOf(20, 24, 27, 32)) { _, value ->
                        TvAction("$value", selected = subtitleSize == value) { playbackEdit.set(PlaybackPreferences.subtitleSize, value) }
                    } } }
                    item { Text("外挂字幕距底部", color = Ink) }
                    item { LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) { itemsIndexed(listOf(48, 80, 120, 150, 240)) { _, value ->
                        TvAction("$value", selected = subtitleBottom == value) { playbackEdit.set(PlaybackPreferences.subtitleBottom, value) }
                    } } }
                    item { Text(subtitleStatus, color = Muted) }
                    item { Text("字幕偏移 $subtitleOffset ms · 正数提前，负数延后", color = Muted) }
                    listOf("提前 100 ms" to 100L, "延后 100 ms" to -100L, "字幕偏移恢复默认" to 0L).forEach { (label, delta) -> item {
                        TvAction(label, enabled = subtitleFileKey.isNotEmpty()) {
                            subtitleOffset = (if (delta == 0L) 0 else subtitleOffset + delta).coerceIn(-10_000, 10_000)
                            subtitlePreferences.edit().putLong("offset:$subtitleFileKey", subtitleOffset).apply()
                        }
                    } }
                    if (subtitleFile != null) item { TvAction("移除外挂字幕") {
                        subtitlePreferences.edit().remove(subtitleFileKey).apply(); subtitleFile = null; subtitleStatus = "已移除外挂字幕"
                    } }
                    item { Text("外挂字幕由本应用按当前播放位置渲染；内嵌轨道在下方选择。直播流位置不适用字幕偏移。", color = Muted, fontSize = 15.sp) }
                }
                if (groups.isEmpty()) item { Text("此媒体没有可选${panel}", color = Muted) }
                if (type == C.TRACK_TYPE_TEXT) item { TvAction("关闭字幕显示") { controller.trackSelectionParameters = controller.trackSelectionParameters.buildUpon().setTrackTypeDisabled(type, true).build(); closePanel() } }
                groups.forEach { group -> (0 until group.length).forEach { index ->
                    if (group.isTrackSupported(index)) item {
                        val format = group.getTrackFormat(index)
                        val label = if (type == C.TRACK_TYPE_VIDEO) listOfNotNull(
                            "${format.width}×${format.height}".takeIf { format.width > 0 && format.height > 0 },
                            format.codecs, "${format.bitrate / 1000} kbps".takeIf { format.bitrate > 0 }).joinToString(" · ").ifBlank { "视频轨道 ${index + 1}" }
                        else format.label ?: format.language ?: "轨道 ${index + 1}"
                        TvAction("$label${if (group.isTrackSelected(index)) " · 已选" else ""}", first(type == C.TRACK_TYPE_AUDIO && firstAudio?.first == group && firstAudio.second == index)) {
                            controller.trackSelectionParameters = controller.trackSelectionParameters.buildUpon().setTrackTypeDisabled(type, false).setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup, index)).build()
                            closePanel()
                        }
                    }
                } }
            }
            item { TvAction("返回", first(panel == "音轨" && firstAudio == null).then(if (panel == "播放信息") Modifier.focusRequester(infoReturn).focusProperties { up = panelFocus } else Modifier)) { closePanel() } }
        }
    } }
}

// Only the video surface is captured; a protected or missing surface fails with an explanation.
private val screenshotExecutor = java.util.concurrent.Executors.newSingleThreadExecutor { r -> Thread(r, "freedesk-screenshot").apply { isDaemon = true } }

private fun captureVideoFrame(context: android.content.Context, surface: android.view.View?, report: (String) -> Unit) {
    if (surface == null || surface.width <= 0 || surface.height <= 0) { report("当前画面不可截图，请确认视频正在显示"); return }
    val appContext = context.applicationContext
    val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())
    fun saveAsync(bitmap: android.graphics.Bitmap) {
        screenshotExecutor.execute {
            val saved = try { runCatching { savePlaybackScreenshot(appContext, bitmap) } } finally { bitmap.recycle() }
            mainHandler.post { report(saved.fold({ "截图已保存 · $it" }, { "截图保存失败：${it.message?.take(60) ?: "请检查存储空间"}" })) }
        }
    }
    if (surface is android.view.TextureView) {
        val bitmap = surface.bitmap
        if (bitmap == null) report("当前画面尚未就绪") else saveAsync(bitmap)
    } else if (surface is android.view.SurfaceView) {
        if (android.os.Build.VERSION.SDK_INT < 24) { report("Android 5/6 系统请先开启「兼容显示」后再截图"); return }
        val bitmap = android.graphics.Bitmap.createBitmap(surface.width, surface.height, android.graphics.Bitmap.Config.ARGB_8888)
        runCatching { android.view.PixelCopy.request(surface, bitmap, { result ->
            if (result == android.view.PixelCopy.SUCCESS) saveAsync(bitmap)
            else { bitmap.recycle(); report("截图失败，可尝试开启兼容显示") }
        }, android.os.Handler(android.os.Looper.getMainLooper())) }.onFailure { bitmap.recycle(); report("当前画面尚未就绪") }
    } else report("当前显示方式不支持截图")
}

private fun savePlaybackScreenshot(context: android.content.Context, bitmap: android.graphics.Bitmap): String {
    val name = "Freedesk-TV-" + java.text.SimpleDateFormat("yyyyMMdd-HHmmss", java.util.Locale.US).format(java.util.Date()) + ".png"
    if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
        val values = android.content.ContentValues().apply {
            put(android.provider.MediaStore.Images.Media.DISPLAY_NAME, name)
            put(android.provider.MediaStore.Images.Media.MIME_TYPE, "image/png")
            put(android.provider.MediaStore.Images.Media.RELATIVE_PATH, "Pictures/Freedesk-TV")
        }
        val uri = context.contentResolver.insert(android.provider.MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: error("无法创建截图文件")
        context.contentResolver.openOutputStream(uri)?.use { bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) } ?: error("无法写入截图")
        return "相册／Freedesk-TV/$name"
    }
    val directory = java.io.File(context.getExternalFilesDir(android.os.Environment.DIRECTORY_PICTURES), "Freedesk-TV").apply { mkdirs() }
    val file = java.io.File(directory, name)
    file.outputStream().use { bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
    return "应用图片目录/${file.name}"
}

private fun enterPictureInPicture(context: android.content.Context, report: (String) -> Unit) {
    val activity = context as? android.app.Activity
    if (activity == null) { report("当前上下文不支持画中画"); return }
    if (android.os.Build.VERSION.SDK_INT < 26 || !activity.packageManager.hasSystemFeature(android.content.pm.PackageManager.FEATURE_PICTURE_IN_PICTURE)) {
        report("当前设备不支持画中画，播放继续在全屏进行"); return
    }
    runCatching { activity.enterPictureInPictureMode(android.app.PictureInPictureParams.Builder().build()) }
        .onFailure { report("画中画启动失败：${it.message?.take(60) ?: "系统拒绝"}") }
}

// Never show credentials, tokens or query parameters in the info panel.
private fun redactedPlaybackUrl(url: String): String = when {
    url.isBlank() -> "未知"
    url.startsWith("content:") -> "本地文件（路径已隐藏）"
    url.startsWith("http://") || url.startsWith("https://") -> runCatching { android.net.Uri.parse(url).host.orEmpty() }.getOrDefault("").ifBlank { "远程地址（主机已隐藏）" }
    else -> url.substringBefore(':') + " 地址（详情已隐藏）"
}
