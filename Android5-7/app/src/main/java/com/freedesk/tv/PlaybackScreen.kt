package com.freedesk.tv

import android.view.ViewGroup
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.core.tween
import androidx.compose.foundation.border
import androidx.compose.foundation.background
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectDragGestures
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
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.input.key.*
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.media.AudioManager
import android.net.Uri
import android.provider.Settings
import android.view.WindowManager
import kotlin.math.abs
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

private tailrec fun Context.findHostActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findHostActivity()
    else -> null
}

/**
 * 播放期间同时维持 View.keepScreenOn 与宿主 Activity Window 的 FLAG_KEEP_SCREEN_ON，
 * 防止电视/盒子系统在无遥控操作十余分钟后自动变暗或进入屏保；暂停或退出即刻释放，避免 OLED 烧屏。
 */
@Composable
internal fun KeepScreenOnEffect(enabled: Boolean) {
    val view = LocalView.current
    val context = LocalContext.current
    val activity = remember(context) { context.findHostActivity() }
    DisposableEffect(view, activity, enabled) {
        view.keepScreenOn = enabled
        val window = activity?.window
        if (enabled) {
            window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
        onDispose {
            view.keepScreenOn = false
            window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }
}

internal suspend fun readPlaybackDescription(payload: String): Media? = withContext(Dispatchers.Default) {
    android.os.Trace.beginSection("PlaybackScreen.decodeDescription")
    try { runCatching { Media.from(JSONObject(payload)) }.getOrNull() }
    finally { android.os.Trace.endSection() }
}

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
@Composable internal fun PlaybackScreen(controller: MediaController, pickLyrics: (String) -> Unit, lyricsRevision: Int, onExit: () -> Unit, onChannelStep: (Int) -> Unit, safeInset: Int = 0, pickArtwork: (String) -> Unit = {}, artworkRevision: Int = 0, lyricsOnline: MusicLyricsOnline? = null, artworkOnline: MusicArtworkOnline? = null, pickSubtitle: (String) -> Unit = {}, subtitleRevision: Int = 0, liveSources: List<Source> = emptyList(), liveChannels: List<Media> = emptyList(), requestNotifications: () -> Unit = {}, sessionError: String = "", onClearSessionError: () -> Unit = {}) {
    // 点播与直播起播默认保持纯净无打扰画面（按遥控任意键唤出控制条，解析失败时自动弹出）；仅音乐界面默认展示控制区。
    var visible by rememberSaveable { mutableStateOf(controller.currentMediaItem?.mediaMetadata?.extras?.getString("domain") == "music") }
    var panel by rememberSaveable { mutableStateOf("") }
    var panConfigState by remember { mutableStateOf<Pair<PanConfigRequest, () -> Unit>?>(null) }
    var panelParents by rememberSaveable { mutableStateOf<List<String>>(emptyList()) }
    var moreAnchor by rememberSaveable { mutableStateOf("") }
    val moreListState = rememberLazyListState()
    var position by remember { mutableLongStateOf(0) }
    var duration by remember { mutableLongStateOf(0) }
    val leafProgressFlow = remember(controller) { kotlinx.coroutines.flow.MutableStateFlow(PlaybackTick()) }
    var playing by remember { mutableStateOf(controller.isPlaying) }
    var seekButtonsEnabled by remember(controller) { mutableStateOf(controller.canSeekInCurrentItem()) }
    var liveWindowSeekable by remember(controller) {
        mutableStateOf(controller.isCurrentMediaItemLive && controller.isCurrentMediaItemSeekable)
    }
    var status by remember { mutableStateOf("") }
    var channelNotice by remember { mutableStateOf("") }
    var topBannerText by remember { mutableStateOf("") }
    var topBannerKey by remember { mutableIntStateOf(0) }
    LaunchedEffect(topBannerKey) {
        if (topBannerText.isNotBlank()) {
            delay(TOP_BANNER_DURATION_MS)
            topBannerText = ""
        }
    }
    val playbackPreferences = rememberPlaybackPreferences()
    val playbackEdit = rememberPlaybackPreferenceEditor(playbackPreferences)
    val preferenceRevision by PlaybackPreferences.revision.collectAsState()
    val seekStep = remember(playbackPreferences, preferenceRevision) { playbackPreferences[PlaybackPreferences.seekStep].takeIf { it in listOf(5, 10, 30) } ?: 10 }
    val hideSeconds = remember(playbackPreferences, preferenceRevision) { playbackPreferences[PlaybackPreferences.hideSeconds].takeIf { it in listOf(0, 3, 5, 6, 10) } ?: 6 }
    val aspectMode = remember(playbackPreferences, preferenceRevision) { PlaybackAspectMode.fromKey(playbackPreferences[PlaybackPreferences.aspectMode]) }
    val bufferPreset = remember(playbackPreferences, preferenceRevision) { PlaybackBufferPreset.fromKey(playbackPreferences[PlaybackPreferences.bufferPreset]) }
    val multiThreadRange = remember(playbackPreferences, preferenceRevision) { playbackPreferences[PlaybackPreferences.multiThreadRange] }
    val showSpeedHudWhenHidden = remember(playbackPreferences, preferenceRevision) { playbackPreferences[PlaybackPreferences.showSpeedHudWhenHidden] }
    val showMiniProgressWhenHidden = remember(playbackPreferences, preferenceRevision) { playbackPreferences[PlaybackPreferences.showMiniProgressWhenHidden] }
    val danmakuEnabled = remember(playbackPreferences, preferenceRevision) { playbackPreferences[PlaybackPreferences.danmakuEnabled] }
    val danmakuArea = remember(playbackPreferences, preferenceRevision) { DanmakuArea.fromKey(playbackPreferences[PlaybackPreferences.danmakuArea]) }
    val danmakuAlpha = remember(playbackPreferences, preferenceRevision) { playbackPreferences[PlaybackPreferences.danmakuAlpha].coerceIn(50, 100) }
    val danmakuFontSize = remember(playbackPreferences, preferenceRevision) { playbackPreferences[PlaybackPreferences.danmakuFontSize].coerceIn(18, 36) }
    val danmakuSpeedPct = remember(playbackPreferences, preferenceRevision) { playbackPreferences[PlaybackPreferences.danmakuSpeedPct].coerceIn(60, 160) }
    val danmakuFilterSpecial = remember(playbackPreferences, preferenceRevision) { playbackPreferences[PlaybackPreferences.danmakuFilterSpecial] }
    val audioOffsetMs = remember(playbackPreferences, preferenceRevision) { playbackPreferences[PlaybackPreferences.audioOffsetMs].coerceIn(-2000, 2000) }
    val audioDecoderMode = remember(playbackPreferences, preferenceRevision) { playbackPreferences[PlaybackPreferences.audioDecoderMode] }
    val hdrColorMode = remember(playbackPreferences, preferenceRevision) { HdrColorMode.fromKey(playbackPreferences[PlaybackPreferences.hdrColorMode]) }
    val dolbyVisionP7Mode = remember(playbackPreferences, preferenceRevision) { DolbyVisionP7Mode.fromKey(playbackPreferences[PlaybackPreferences.dolbyVisionP7Mode]) }
    val dolbyVisionRemoveL5 = remember(playbackPreferences, preferenceRevision) { playbackPreferences[PlaybackPreferences.dolbyVisionRemoveL5] }
    val subtitleStylePreset = remember(playbackPreferences, preferenceRevision) { SubtitleStylePreset.fromKey(playbackPreferences[PlaybackPreferences.subtitleStylePreset]) }
    LaunchedEffect(audioOffsetMs) { AudioSyncController.setOffsetMs(audioOffsetMs) }
    var skipWebDavStatus by remember { mutableStateOf("") }
    var danmakuItems by remember { mutableStateOf<List<DanmakuItem>>(emptyList()) }
    var danmakuSummary by remember { mutableStateOf("") }
    var danmakuSearching by remember { mutableStateOf(false) }
    var danmakuSearchTrigger by remember { mutableIntStateOf(0) }
    var danmakuLoadedKey by remember { mutableStateOf("") }
    val skipRevision by SkipMemoryStore.revision.collectAsState()
    var skipToastIntroMs by remember { mutableLongStateOf(0L) }
    var skipToastKey by remember { mutableIntStateOf(0) }
    var skippedIntroItemId by remember { mutableStateOf("") }
    var skippedOutroItemId by remember { mutableStateOf("") }
    LaunchedEffect(skipToastKey) {
        if (skipToastIntroMs > 0L) {
            delay(4_000L)
            skipToastIntroMs = 0L
        }
    }
    var queueVersion by remember { mutableIntStateOf(0) }
    var currentItem by remember(controller) { mutableStateOf(controller.currentMediaItem) }
    var seekPreview by remember(currentItem?.mediaId) { mutableStateOf<Long?>(null) }
    var lastInteraction by remember { mutableLongStateOf(0) }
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
    val episodesFocus = remember { FocusRequester() }
    val fastSwitchFocus = remember { FocusRequester() }
    val speedFocus = remember { FocusRequester() }
    val skipFocus = remember { FocusRequester() }
    val danmakuFocus = remember { FocusRequester() }
    val aspectFocus = remember { FocusRequester() }
    val controlTargets = remember { mapOf("pause" to pauseFocus, "canvas" to canvasFocus, "queue" to queueFocus,
        "channel" to channelFocus, "liveLine" to liveLineFocus, "more" to moreFocus, "programme" to programmeFocus,
        "audio" to audioFocus, "subtitle" to subtitleFocus, "quality" to qualityFocus, "episodes" to episodesFocus,
        "fastSwitch" to fastSwitchFocus, "speed" to speedFocus, "skip" to skipFocus, "danmaku" to danmakuFocus,
        "aspect" to aspectFocus) }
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
    val skipMemory = remember(currentMedia?.title, live, music, skipRevision) {
        if (!live && !music && currentMedia != null) SkipMemoryStore.get(currentMedia.title) else null
    }
    val activeIntroMs = if (skipMemory?.enabled == true) skipMemory.introMs else 0L
    val activeOutroMs = if (skipMemory?.enabled == true) skipMemory.outroMs else 0L
    val currentLineObj = remember(currentMedia, currentLine) {
        currentMedia?.lines?.firstOrNull { it.name == currentLine } ?: currentMedia?.lines?.firstOrNull()
    }
    val currentEpisodeIdx = remember(currentLineObj, currentEpisode) {
        currentLineObj?.episodes?.indexOfFirst { it.url == currentEpisode.url && it.name == currentEpisode.name }
            ?.takeIf { it >= 0 }
            ?: currentLineObj?.episodes?.indexOfFirst { it.name == currentEpisode.name }
            ?: -1
    }
    val prevEpisode = if (!live && !music && currentEpisodeIdx > 0) currentLineObj?.episodes?.getOrNull(currentEpisodeIdx - 1) else null
    val nextEpisode = if (!live && !music && currentEpisodeIdx >= 0) currentLineObj?.episodes?.getOrNull(currentEpisodeIdx + 1) else null
    fun switchVodEpisode(targetMedia: Media, targetLine: PlayLine, targetEpisode: Episode, startPosMs: Long = 0L) {
        checkPlaybackSource({
            val remote = readPlaybackSource(targetMedia.sourceId)?.let { it.kind in setOf(3, 4) && it.supported && it.enabled } == true
            remote || targetEpisode.url.startsWith("content:") || runCatching { CatalogParser.httpUrl(targetEpisode.url) }.isSuccess
        }) { allowed ->
            if (!allowed) { status = "此剧集需要额外解析运行时，请返回选择其他线路"; return@checkPlaybackSource }
            controller.setMediaItem(playbackItem(targetMedia, targetEpisode, targetLine.name), startPosMs.coerceAtLeast(0L))
            controller.prepare(); controller.play()
            panelParents = emptyList(); panel = ""
        }
    }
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
        if (panel.isBlank() && skipToastIntroMs > 0L) {
            skipToastIntroMs = 0L
            if (controller.canSeekInCurrentItem()) controller.seekTo(0L)
            topBannerText = "已撤销片头跳过，回到 00:00"
            topBannerKey++
            return
        }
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
        var lastAudioFallbackNotice = ""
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
                    else if (player.currentMediaItem?.mediaMetadata?.extras?.getString("domain") != "live") {
                        // 自动换线、画质平滑降档、网络静默重连均静默完成，不弹出打扰观影的资源提示条；仅明确失败时才提示。
                        if (notice.contains("失败") || notice.contains("无法播放")) {
                            visible = true
                            topBannerText = notice
                            topBannerKey++
                        }
                    }
                }
                lastLiveNotice = notice
                if (events.contains(Player.EVENT_TRACKS_CHANGED) &&
                    player.currentMediaItem?.mediaMetadata?.extras?.getString("domain") != "music"
                ) {
                    val mediaId = player.currentMediaItem?.mediaId.orEmpty()
                    val audioFallback = detectHighSpecAudioNotice(player.currentTracks)
                    // 若已自动切换至可用音轨（有声），完全静默不弹窗；仅当全部音轨均不支持（真正无声）时才提示。
                    val silentAudioOnly = audioFallback.contains("保持画面播放")
                    val audioNoticeKey = "$mediaId|$audioFallback"
                    if (silentAudioOnly && audioFallback.isNotBlank() && audioNoticeKey != lastAudioFallbackNotice) {
                        lastAudioFallbackNotice = audioNoticeKey
                        topBannerText = audioFallback
                        topBannerKey++
                    }
                }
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
    // 弹幕按需检索：默认关闭态不发网络请求、不占内存；仅开启弹幕或点击「手动搜弹幕」时触发。
    val embeddedDanmakuUrl = currentItem?.mediaMetadata?.extras?.getString("danmakuUrl").orEmpty()
    LaunchedEffect(danmakuEnabled, currentMedia?.id, currentEpisode.name, embeddedDanmakuUrl, danmakuSearchTrigger, live, music) {
        val media = currentMedia
        if (!danmakuEnabled || live || music || media == null) {
            danmakuItems = emptyList()
            danmakuSummary = ""
            danmakuLoadedKey = ""
            danmakuSearching = false
            return@LaunchedEffect
        }
        val key = "${media.id}|${currentEpisode.name}|$embeddedDanmakuUrl"
        if (danmakuLoadedKey == key && danmakuSearchTrigger == 0 && danmakuItems.isNotEmpty()) return@LaunchedEffect
        // 自动弹幕检索错峰至首帧起播后（避免与视频首帧解码/建连争抢 CPU 与 GC）；手动搜弹幕立即执行。
        if (danmakuSearchTrigger == 0) {
            var waited = 0L
            while (!controller.isPlaying && waited < 450L) {
                delay(50L)
                waited += 50L
            }
            delay(350L)
        }
        danmakuSearching = true
        try {
            val result = DanmakuRepository.searchByTitle(
                rawTitle = media.title,
                episodeName = currentEpisode.name,
                durationMs = controller.duration.coerceAtLeast(0L),
                embeddedDanmakuUrl = embeddedDanmakuUrl,
            )
            danmakuItems = result.items
            danmakuSummary = result.label
            danmakuLoadedKey = key
            if (result.items.isNotEmpty()) {
                leafProgressFlow.value = PlaybackTick(controller.currentPosition, controller.duration)
            }
        } catch (c: kotlinx.coroutines.CancellationException) {
            throw c
        } catch (e: Throwable) {
            danmakuSummary = e.message?.take(60) ?: "弹幕检索失败，可稍后点击手动搜弹幕重试"
        } finally {
            danmakuSearching = false
        }
    }
    // 纯净观影零轮询守卫：弹幕由内部 60fps VSync 时钟独立驱动，不触发 PlaybackScreen 全屏重组；
    // 控条隐藏且默认微 HUD/迷你进度条/片尾跳过均未启用时，完全零轮询。
    val displayHdrCaps = remember(context) { queryDisplayHdrSupport(context) }
    val selectedVideoFormat = remember(queueVersion, controller) {
        selectedPlaybackFormat(controller.currentTracks, C.TRACK_TYPE_VIDEO)
    }
    val activeColorTransform = remember(music, selectedVideoFormat, displayHdrCaps, hdrColorMode) {
        if (music) VideoColorTransform.NONE
        else decideVideoColorTransform(selectedVideoFormat, displayHdrCaps, hdrColorMode)
    }
    val useGlColorCorrection = !music && activeColorTransform != VideoColorTransform.NONE
    val danmakuActive = !live && !music && danmakuEnabled && danmakuItems.isNotEmpty()
    val needsTopProgress = (visible && !liveSidePanelOpen) || music || panel == "片头片尾" || panel == "快速换源"
    val needsLeafProgress = !needsTopProgress && !music && (subtitleFile != null || (!live && showMiniProgressWhenHidden))
    val needsSkipWatcher = !live && !music && (activeIntroMs > 0L || (autoNext && activeOutroMs > 0L))
    // 顶部玻璃胶囊网速与时钟仅在控制条可见时在顶层订阅；隐藏态网速下沉至独立叶子组件，消除顶层周期重组。
    val needsTopTelemetry = !music && !liveSidePanelOpen && visible
    val (speedLabel, clockLabel) = rememberPlayerTelemetry(needsTopTelemetry)
    // 1. 顶层进度：仅在控制条展开、音乐歌词页或片头片尾/快速换源抽屉打开时更新顶层状态。
    LaunchedEffect(controller, needsTopProgress) {
        if (!needsTopProgress) return@LaunchedEffect
        while (true) {
            val pos = controller.currentPosition
            val dur = controller.duration
            position = pos
            duration = dur
            leafProgressFlow.value = PlaybackTick(pos, dur)
            liveWindowSeekable = controller.isCurrentMediaItemLive && controller.isCurrentMediaItemSeekable
            seekButtonsEnabled = controller.canSeekInCurrentItem()
            delay(500L)
        }
    }
    // 2. 隐藏控制条时的叶子进度：仅写入 StateFlow，由迷你进度条/外挂字幕独立叶子组件消费，顶层 0 重组。
    LaunchedEffect(controller, needsLeafProgress) {
        if (!needsLeafProgress) return@LaunchedEffect
        while (true) {
            leafProgressFlow.value = PlaybackTick(controller.currentPosition, controller.duration)
            delay(500L)
        }
    }
    // 3. 片头/片尾自动跳过守护：纯协程局部变量读取，不触碰任何 Compose 状态，全屏观影 0 重组。
    LaunchedEffect(controller, needsSkipWatcher, activeIntroMs, activeOutroMs, autoNext, currentMedia?.id, nextEpisode?.url) {
        if (!needsSkipWatcher) return@LaunchedEffect
        while (true) {
            val itemId = controller.currentMediaItem?.mediaId.orEmpty()
            val dur = controller.duration
            val pos = controller.currentPosition
            if (itemId.isNotBlank() && controller.isPlaying && dur > 30_000L) {
                if (activeIntroMs > 0L && activeIntroMs < dur - 10_000L && pos in 0L until (activeIntroMs - 1_500L) && skippedIntroItemId != itemId) {
                    skippedIntroItemId = itemId
                    controller.seekTo(activeIntroMs)
                    skipToastIntroMs = activeIntroMs
                    skipToastKey++
                }
                if (autoNext && activeOutroMs > 0L && dur > 60_000L && pos >= dur - activeOutroMs && skippedOutroItemId != itemId) {
                    val media = currentMedia
                    val line = currentLineObj
                    val next = nextEpisode
                    if (media != null && line != null && next != null) {
                        skippedOutroItemId = itemId
                        switchVodEpisode(media, line, next, 0L)
                    }
                }
            }
            delay(500L)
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
            controlRow.scrollToItem(if (!music && !live && prevEpisode != null) 1 else 0)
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
    LaunchedEffect(sessionError) {
        if (sessionError.isNotBlank()) visible = true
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
        } else if (event.nativeKeyEvent.keyCode == android.view.KeyEvent.KEYCODE_MENU) {
            if (event.type == KeyEventType.KeyUp && panel.isBlank()) {
                openPanel("更多", canvasFocus)
            }
            true
        } else if (!visible && !live && !music && event.type == KeyEventType.KeyDown && event.key == Key.DirectionUp && currentMedia != null) {
            openPanel("选集", canvasFocus)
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
        val keepScreenAwake = !music && (playing || status == "缓冲中…")
        KeepScreenOnEffect(keepScreenAwake)
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            if (useGlColorCorrection) {
                key("gl-hdr-correct") {
                    AndroidView(
                        factory = { ctx ->
                            HdrColorCorrectingVideoView(ctx).apply {
                                keepScreenOn = keepScreenAwake
                                attachPlayer(controller)
                            }
                        },
                        modifier = Modifier.fillMaxSize(),
                        update = { view ->
                            if (view.keepScreenOn != keepScreenAwake) view.keepScreenOn = keepScreenAwake
                            view.attachPlayer(controller)
                            view.updateConfig(
                                transform = activeColorTransform,
                                aspectMode = aspectMode,
                                videoSize = controller.videoSize,
                                colorSpace = selectedVideoFormat?.colorInfo?.colorSpace ?: androidx.media3.common.Format.NO_VALUE,
                                colorRange = selectedVideoFormat?.colorInfo?.colorRange ?: androidx.media3.common.Format.NO_VALUE,
                            )
                            if (videoSurface !== view) videoSurface = view
                        },
                        onRelease = { view ->
                            view.keepScreenOn = false
                            if (videoSurface === view) videoSurface = null
                            view.releaseResources()
                        },
                    )
                }
            } else {
                key(compatibilityOutput && !music) { AndroidView(factory = { context -> videoPlayerView(context, compatibilityOutput && !music).apply {
                    useController = false; player = controller; isFocusable = false
                    keepScreenOn = keepScreenAwake
                    descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
                } }, modifier = aspectModeContainerModifier(aspectMode), update = { view ->
                    if (view.keepScreenOn != keepScreenAwake) view.keepScreenOn = keepScreenAwake
                    if (view.player !== controller) view.player = controller
                    applyPlaybackAspectMode(view, aspectMode)
                    if (videoSurface !== view.videoSurfaceView) videoSurface = view.videoSurfaceView
                }, onRelease = { it.keepScreenOn = false; if (videoSurface === it.videoSurfaceView) videoSurface = null; it.player = null }) }
            }
        }
        if (danmakuActive) {
            DanmakuOverlay(
                enabled = true,
                items = danmakuItems,
                playing = playing,
                playbackSpeed = controller.playbackParameters.speed,
                positionProvider = { controller.currentPosition },
                area = danmakuArea,
                alphaPercent = danmakuAlpha,
                fontSizeSp = danmakuFontSize,
                speedPercent = danmakuSpeedPct,
                filterSpecial = danmakuFilterSpecial,
                modifier = Modifier.align(Alignment.TopStart).padding(top = safeInset.dp),
            )
        }
        val topItem = currentItem ?: retryItem
        val topTitle = (topItem?.mediaMetadata?.title?.toString() ?: "正在播放") +
            if (playbackDomain == "vod" && currentEpisode.name.isNotBlank()) " · ${currentEpisode.name}" else ""
        val topSub = if (live) {
            liveRoute?.message?.takeIf(String::isNotBlank) ?: currentLine.ifBlank { "实时直播" }
        } else {
            listOfNotNull(currentLine.takeIf(String::isNotBlank), aspectMode.takeIf { it != PlaybackAspectMode.FIT }?.label).joinToString(" · ")
        }
        val topVideoBadge = if (!music && currentItem != null) {
            val size = controller.videoSize
            val tracks = controller.currentTracks
            val dvSnap = DvRuntimeTracker.snapshot().takeIf { it.mediaId == currentItem?.mediaId }
            remember(size, tracks, activeColorTransform, dvSnap) {
                currentVideoBadge(size.width, size.height, selectedPlaybackFormat(tracks, C.TRACK_TYPE_VIDEO), activeColorTransform, dvSnap)
            }
        } else ""
        val topAudioBadge = if (!music && currentItem != null) {
            val tracks = controller.currentTracks
            remember(tracks) {
                val fmt = selectedPlaybackFormat(tracks, C.TRACK_TYPE_AUDIO)
                val codec = when {
                    fmt?.sampleMimeType?.contains("eac3", true) == true -> "E-AC3"
                    fmt?.sampleMimeType?.contains("ac3", true) == true -> "AC-3"
                    fmt?.sampleMimeType?.contains("truehd", true) == true -> "TrueHD"
                    fmt?.sampleMimeType?.contains("dts", true) == true -> "DTS"
                    fmt?.sampleMimeType?.contains("mp4a", true) == true -> "AAC"
                    fmt?.sampleMimeType?.contains("opus", true) == true -> "Opus"
                    else -> ""
                }
                val ch = when (fmt?.channelCount) { 6 -> "5.1"; 8 -> "7.1"; 2 -> "2.0"; else -> "" }
                listOf(codec, ch).filter(String::isNotBlank).joinToString(" ")
            }
        } else ""
        val bufferedAheadSec = if (duration > 0L) ((controller.bufferedPosition - position).coerceAtLeast(0L) / 1000L) else 0L
        var touchGestureHud by remember { mutableStateOf("") }
        var touchGestureDragging by remember { mutableStateOf(false) }
        var touchGestureSeq by remember { mutableIntStateOf(0) }
        LaunchedEffect(touchGestureSeq, touchGestureDragging) {
            if (!touchGestureDragging && touchGestureHud.isNotBlank()) {
                delay(750L)
                touchGestureHud = ""
            }
        }
        val latestDuration by rememberUpdatedState(duration)
        val latestLive by rememberUpdatedState(live)
        val latestLiveSeekable by rememberUpdatedState(liveWindowSeekable)
        Box(
            Modifier.matchParentSize()
                .semantics { contentDescription = "播放画面，轻点显示或隐藏控件，滑动调节亮度、音量或进度" }
                .pointerInput(Unit) { detectTapGestures { lastInteraction++; visible = !visible } }
                .then(
                    if (!music) Modifier.pointerInput(controller) {
                        var mode = 0 // 0=undecided, 1=seek, 2=brightness, 3=volume
                        var startX = 0f
                        var totalDx = 0f
                        var totalDy = 0f
                        var startPosMs = 0L
                        var pendingSeekMs = -1L
                        var startBrightness = 0.5f
                        var startVolume = 0f
                        var maxVolume = 15
                        val audioMgr = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
                        val hostActivity = context.findHostActivity()
                        detectDragGestures(
                            onDragStart = { offset ->
                                mode = 0
                                startX = offset.x
                                totalDx = 0f
                                totalDy = 0f
                                startPosMs = controller.currentPosition.coerceAtLeast(0L)
                                pendingSeekMs = -1L
                                val lp = hostActivity?.window?.attributes
                                val curWinBright = lp?.screenBrightness ?: -1f
                                startBrightness = if (curWinBright in 0f..1f) curWinBright else {
                                    runCatching { Settings.System.getInt(context.contentResolver, Settings.System.SCREEN_BRIGHTNESS) / 255f }
                                        .getOrDefault(0.5f).coerceIn(0.05f, 1f)
                                }
                                maxVolume = (audioMgr?.getStreamMaxVolume(AudioManager.STREAM_MUSIC) ?: 15).coerceAtLeast(1)
                                startVolume = (audioMgr?.getStreamVolume(AudioManager.STREAM_MUSIC) ?: 0).toFloat()
                                touchGestureDragging = true
                            },
                            onDragEnd = {
                                if (mode == 1 && pendingSeekMs >= 0L && controller.canSeekInCurrentItem()) {
                                    controller.seekTo(pendingSeekMs)
                                    lastInteraction++
                                }
                                touchGestureDragging = false
                                touchGestureSeq++
                            },
                            onDragCancel = {
                                touchGestureDragging = false
                                touchGestureSeq++
                            },
                            onDrag = { change, dragAmount ->
                                totalDx += dragAmount.x
                                totalDy += dragAmount.y
                                if (mode == 0 && (abs(totalDx) > 22f || abs(totalDy) > 22f)) {
                                    mode = if (abs(totalDx) > abs(totalDy)) {
                                        if ((!latestLive || latestLiveSeekable) && latestDuration > 0L && controller.canSeekInCurrentItem()) 1 else -1
                                    } else {
                                        if (startX < size.width / 2f) 2 else 3
                                    }
                                }
                                when (mode) {
                                    1 -> {
                                        change.consume()
                                        val dur = latestDuration
                                        if (dur > 0L) {
                                            val spanMs = dur.coerceAtMost(120_000L).coerceAtLeast(20_000L)
                                            val deltaMs = (totalDx / size.width.coerceAtLeast(1) * spanMs).toLong()
                                            val target = (startPosMs + deltaMs).coerceIn(0L, dur)
                                            pendingSeekMs = target
                                            val sign = if (deltaMs >= 0L) "+" else "-"
                                            touchGestureHud = "进度 ${timeLabel(target)} / ${timeLabel(dur)}（$sign${abs(deltaMs) / 1000}s）"
                                        }
                                    }
                                    2 -> {
                                        change.consume()
                                        val w = hostActivity?.window
                                        if (w != null) {
                                            val next = (startBrightness - totalDy / (size.height.coerceAtLeast(1) * 0.65f)).coerceIn(0.02f, 1f)
                                            val attrs = w.attributes
                                            attrs.screenBrightness = next
                                            w.attributes = attrs
                                            touchGestureHud = "亮度 ${(next * 100).toInt()}%"
                                        }
                                    }
                                    3 -> {
                                        change.consume()
                                        if (audioMgr != null) {
                                            val nextVol = (startVolume - (totalDy / (size.height.coerceAtLeast(1) * 0.65f)) * maxVolume).coerceIn(0f, maxVolume.toFloat())
                                            val volInt = nextVol.toInt().coerceIn(0, maxVolume)
                                            if (audioMgr.getStreamVolume(AudioManager.STREAM_MUSIC) != volInt) {
                                                audioMgr.setStreamVolume(AudioManager.STREAM_MUSIC, volInt, 0)
                                            }
                                            touchGestureHud = "音量 ${(volInt * 100 / maxVolume)}%"
                                        }
                                    }
                                }
                            },
                        )
                    } else Modifier,
                ),
        )
        if (!music) {
            PlayerTopGlassCapsules(
                visible = visible && !liveSidePanelOpen && panel.isBlank(),
                title = topTitle,
                subtitle = topSub,
                videoBadge = topVideoBadge,
                audioBadge = topAudioBadge,
                live = live,
                speedLabel = speedLabel,
                bufferedAheadSec = bufferedAheadSec,
                clockLabel = clockLabel,
                safeInset = safeInset,
                modifier = Modifier.align(Alignment.TopCenter),
                onBack = { exitPlayback(stop = !live) },
            )
            if (!visible && !liveSidePanelOpen && panel.isBlank() && (showSpeedHudWhenHidden || (!live && showMiniProgressWhenHidden))) {
                PlayerHiddenMinimalHudSlot(
                    showSpeedHud = showSpeedHudWhenHidden,
                    showMiniProgress = !live && showMiniProgressWhenHidden,
                    progressFlow = leafProgressFlow,
                    safeInset = safeInset,
                )
            }
            SkipIntroUndoToast(
                introMs = skipToastIntroMs,
                visible = skipToastIntroMs > 0L && panel.isBlank(),
                controlsVisible = visible && !liveSidePanelOpen,
                safeInset = safeInset,
                onUndo = {
                    skipToastIntroMs = 0L
                    if (controller.canSeekInCurrentItem()) controller.seekTo(0L)
                    topBannerText = "已撤销片头跳过，回到 00:00"
                    topBannerKey++
                },
            )
        }
        if (touchGestureHud.isNotBlank() && !liveSidePanelOpen && panel.isBlank()) {
            Box(
                Modifier
                    .align(Alignment.Center)
                    .clip(RoundedCornerShape(16.dp))
                    .background(Color(0xCC14110E))
                    .border(1.dp, Color(0x7AE5B358), RoundedCornerShape(16.dp))
                    .padding(horizontal = 20.dp, vertical = 10.dp),
            ) {
                Text(touchGestureHud, color = Color(0xFFFAF6EE), fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
            }
        }
        // 起播解析或缓冲且未展开控制条时，仅显示极简无弹窗感的居中轻量文字，出帧即隐、零静置重绘。
        if (!music && !visible && !liveSidePanelOpen && panel.isBlank() && sessionError.isBlank() &&
            (currentItem == null || status == "缓冲中…")
        ) {
            Text(
                "缓冲中…",
                Modifier
                    .align(Alignment.Center)
                    .clip(RoundedCornerShape(16.dp))
                    .background(Color(0x8812100E))
                    .padding(horizontal = 18.dp, vertical = 8.dp),
                color = Color(0xFFEAE1D3),
                fontSize = 15.sp,
                fontWeight = FontWeight.Medium,
            )
        }
        if (live && !visible && !liveSidePanelOpen && channelNotice.isNotBlank()) Text(channelNotice, Modifier.align(Alignment.TopStart).padding(24.dp), color = Amber, fontSize = 20.sp)
        AnimatedVisibility(
            visible = topBannerText.isNotBlank() && !liveSidePanelOpen,
            modifier = Modifier.align(Alignment.TopCenter).padding(top = 24.dp, start = 36.dp, end = 36.dp),
            enter = if (LocalReduceMotion.current) EnterTransition.None else fadeIn(tween(180)),
            exit = if (LocalReduceMotion.current) ExitTransition.None else fadeOut(tween(220)),
        ) {
            Row(
                Modifier
                    .clip(RoundedCornerShape(24.dp))
                    .background(Color(0xE014110E))
                    .border(1.dp, Color(0xFFE5A93C).copy(alpha = 0.65f), RoundedCornerShape(24.dp))
                    .padding(horizontal = 18.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                ActionIcon(ActionGlyph.INFO, Color(0xFFF3C669), Modifier.size(18.dp))
                Text(topBannerText, color = Color(0xFFF7F4EE), fontSize = 15.sp, fontWeight = FontWeight.Medium, maxLines = 2)
            }
        }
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
        if (!music && subtitleFile != null && !live) {
            ExternalSubtitleOverlay(
                subtitleFile = subtitleFile!!,
                subtitleOffset = subtitleOffset,
                subtitleSize = subtitleSize,
                subtitleBottom = if (visible) maxOf(subtitleBottom, 200) else subtitleBottom,
                subtitleStylePreset = subtitleStylePreset,
                progressFlow = leafProgressFlow,
                modifier = Modifier.align(Alignment.BottomCenter),
            )
        }
        PlayerChrome(Modifier.align(Alignment.BottomCenter).fillMaxWidth(), visible && panel.isBlank() && !liveSidePanelOpen, safeInset) {
            val item = currentItem ?: retryItem
            val title = (item?.mediaMetadata?.title?.toString() ?: "正在播放") +
                if (playbackDomain == "vod" && currentEpisode.name.isNotBlank()) " · ${currentEpisode.name}" else ""
            val badge = if (!music && currentItem != null) {
                val size = controller.videoSize
                val tracks = controller.currentTracks
                val dvSnap = DvRuntimeTracker.snapshot().takeIf { it.mediaId == currentItem?.mediaId }
                remember(size, tracks, activeColorTransform, dvSnap) {
                    currentVideoBadge(size.width, size.height, selectedPlaybackFormat(tracks, C.TRACK_TYPE_VIDEO), activeColorTransform, dvSnap)
                }
            } else ""
            if (music) {
                PlayerHeading(title, badge, position, duration)
            } else {
                // 对齐概念图 01 / 06 底部控制舱元数据行：左徽章 + 右时间 / 直播状态
                val filteredAds = remember(visible, currentItem?.mediaId) { M3u8AdFilterTelemetry.recentRemovedCount() }
                val multiThreadActive = remember(visible, currentItem?.mediaId) { SegmentedRangeTelemetry.isRecentlyActive() }
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Row(
                        Modifier.weight(1f),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        if (badge.isNotBlank()) {
                            Text(
                                badge,
                                Modifier.clip(RoundedCornerShape(999.dp)).background(Color(0x33D8A24A)).border(1.dp, Color(0x7AE5B358), RoundedCornerShape(999.dp)).padding(horizontal = 9.dp, vertical = 3.dp),
                                color = Color(0xFFF8DDA0), fontSize = 12.sp, fontWeight = FontWeight.SemiBold, maxLines = 1,
                            )
                        }
                        if (!live && multiThreadActive) {
                            Text(
                                "多线程 4× 加速",
                                Modifier.clip(RoundedCornerShape(999.dp)).background(Color(0x1AFFF8E8)).border(1.dp, Color(0x38FFF3D1), RoundedCornerShape(999.dp)).padding(horizontal = 9.dp, vertical = 3.dp),
                                color = Color(0xFFEAE1D3), fontSize = 12.sp, maxLines = 1,
                            )
                        }
                        if (!live && filteredAds > 0) {
                            Text(
                                "已过滤 $filteredAds 段广告",
                                Modifier.clip(RoundedCornerShape(999.dp)).background(Color(0x2E4AC48A)).border(1.dp, Color(0x7062E0A4), RoundedCornerShape(999.dp)).padding(horizontal = 9.dp, vertical = 3.dp),
                                color = Color(0xFFA6F4CC), fontSize = 12.sp, maxLines = 1,
                            )
                        }
                        if (!live) {
                            val isTv = LocalTvDisplay.current.television
                            Text(if (isTv) "左右键快退/快进 ${seekStep} 秒" else "横滑调进度 · 左滑亮度 · 右滑音量", color = Muted, fontSize = 13.sp, maxLines = 1)
                        } else {
                            Text(liveRoute?.message?.ifBlank { "多路并发优选就绪" } ?: "多路并发优选就绪", color = Muted, fontSize = 13.sp, maxLines = 1)
                        }
                    }
                    if (live) {
                        Text("● 实时直播中", color = Color(0xFFA6F4CC), fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                    } else {
                        Text("${timeLabel(position)} / ${timeLabel(duration)}", color = Ink, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
                    }
                }
            }
            if (sessionError.isNotBlank() && (currentItem == null || controller.mediaItemCount == 0 || controller.playbackState == Player.STATE_IDLE)) {
                Text(sessionError, color = Amber)
            }
            if (status.isNotBlank() && !(status == "播放结束" && (sessionError.isNotBlank() || currentItem == null))) {
                Text(status, fontSize = 15.sp, color = Amber)
            }
            val originalNotice = currentItem?.mediaMetadata?.extras?.getString("liveNotice").orEmpty()
            val liveNotice = when {
                controller.playbackState == Player.STATE_IDLE -> liveRoute?.message?.ifBlank { originalNotice } ?: originalNotice
                originalNotice.startsWith("正在恢复直播") && liveRoute?.firstFrame == true -> "已切换备用线路"
                else -> originalNotice
            }
            if (liveNotice.isNotBlank()) Text(liveNotice, fontSize = 15.sp, color = Amber)
            currentItem?.mediaMetadata?.extras?.getString("nextNotice")
                ?.takeIf { it.contains("失败") || it.contains("无法播放") }
                ?.let { Text(it, fontSize = 15.sp, color = Amber) }
            if (!live || liveWindowSeekable) {
                PlaybackTimeline(controller, position, duration, seekStep * 1000L, live, seekPreview,
                    { seekPreview = it }, progressFocus, pauseFocus, { lastInteraction++ },
                    introSkipMs = activeIntroMs, outroSkipMs = activeOutroMs)
            }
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
            val playbackFailed = controller.playerError != null || currentItem == null ||
                sessionError.isNotBlank() || status.contains("网盘") || status.contains("PLAYER_CONTENT")
            val panConfigSource = remember(liveSources, currentMedia?.sourceId, playbackFailed) {
                if (!music && !live && playbackFailed) {
                    val origin = liveSources.firstOrNull { it.id == currentMedia?.sourceId }?.origin.orEmpty()
                    findPanConfigSource(liveSources, preferredOrigin = origin)
                } else null
            }
            val liveRouteCount = remember(currentMedia) { if (live && currentMedia != null) liveRouteEntries(currentMedia).size else 0 }
            val currentSpeed = controller.playbackParameters.speed
            val speedText = if (currentSpeed == currentSpeed.toInt().toFloat()) "${currentSpeed.toInt()}.0×" else "${currentSpeed}×"
            LazyRow(
                state = controlRow,
                contentPadding = PaddingValues(horizontal = 4.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                // 1. 点播一级 11 键直达（对齐定稿概念图 01 与用户拍板：左右键直控快进/快退，返回键退出）
                if (!music && !live) {
                    item {
                        TvAction("上一集", enabled = prevEpisode != null, showIcon = false, categoryChip = true) {
                            val media = currentMedia; val line = currentLineObj; val prev = prevEpisode
                            if (media != null && line != null && prev != null) switchVodEpisode(media, line, prev, 0L)
                        }
                    }
                    item { TvAction(if (playing) "暂停" else "播放", Modifier.focusRequester(pauseFocus).focusProperties { up = progressFocus }, primary = true, categoryChip = true) {
                        if (controller.isPlaying) controller.pause()
                        else if (currentItem == null && retryItem != null) {
                            retryCurrentPlayback()
                        } else {
                            if (controller.playbackState == Player.STATE_IDLE) {
                                val item = currentItem
                                checkPlaybackSource({ if (payload != null && payload == retryPayload) description.await() else null }) { media ->
                                    if (controller.currentMediaItem?.mediaId != item?.mediaId || controller.playbackState != Player.STATE_IDLE) return@checkPlaybackSource
                                    if (media != null) {
                                        val episode = originalEpisode(item)
                                        controller.setMediaItem(playbackItem(media, episode, currentLine), controller.currentPosition.coerceAtLeast(0))
                                    }
                                    controller.prepare(); controller.play()
                                }
                            } else {
                                controller.play()
                            }
                        }
                    } }
                    item {
                        TvAction("下一集", enabled = nextEpisode != null, showIcon = false, categoryChip = true) {
                            val media = currentMedia; val line = currentLineObj; val next = nextEpisode
                            if (media != null && line != null && next != null) switchVodEpisode(media, line, next, 0L)
                        }
                    }
                    item {
                        TvAction("选集", Modifier.focusRequester(episodesFocus), enabled = currentMedia != null, showIcon = false, categoryChip = true) {
                            openPanel("选集", episodesFocus)
                        }
                    }
                    item {
                        TvAction("快速换源", Modifier.focusRequester(fastSwitchFocus), primary = true, enabled = currentMedia != null, showIcon = false, categoryChip = true) {
                            openPanel("快速换源", fastSwitchFocus)
                        }
                    }
                    item {
                        TvAction(speedText, Modifier.focusRequester(speedFocus), selected = currentSpeed != 1.0f, showIcon = false, categoryChip = true) {
                            openPanel("倍速", speedFocus)
                        }
                    }
                    item {
                        TvAction("片头/尾", Modifier.focusRequester(skipFocus), selected = skipMemory?.active == true, enabled = currentMedia != null, showIcon = false, categoryChip = true) {
                            openPanel("片头片尾", skipFocus)
                        }
                    }
                    item {
                        TvAction(if (danmakuEnabled) "弹幕 开" else "弹幕 关", Modifier.focusRequester(danmakuFocus), selected = danmakuEnabled, showIcon = false, categoryChip = true) {
                            openPanel("弹幕", danmakuFocus)
                        }
                    }
                    item { TvAction("字幕", Modifier.focusRequester(subtitleFocus), selected = subtitleFile != null, showIcon = false, categoryChip = true) { openPanel("字幕", subtitleFocus) } }
                    item { TvAction("音轨", Modifier.focusRequester(audioFocus), showIcon = false, categoryChip = true) { openPanel("音轨", audioFocus) } }
                    item { TvAction("更多", Modifier.focusRequester(moreFocus), showIcon = false, categoryChip = true) { openPanel("更多", moreFocus) } }
                }
                // 2. 直播精简 6 键控制舱（对齐概念图 06）
                if (!music && live) {
                    item { TvAction("频道列表", Modifier.focusRequester(pauseFocus).focusRequester(channelFocus), categoryChip = true) { openPanel("频道", channelFocus) } }
                    item { TvAction(if (liveRouteCount > 0) "线路 ($liveRouteCount)" else "线路", Modifier.focusRequester(liveLineFocus), primary = true, categoryChip = true) { openPanel("直播线路", liveLineFocus) } }
                    item { TvAction("节目单", Modifier.focusRequester(programmeFocus), categoryChip = true) { openPanel("节目单", programmeFocus) } }
                    item {
                        TvAction(aspectMode.label, Modifier.focusRequester(aspectFocus), selected = aspectMode != PlaybackAspectMode.FIT, showIcon = false, categoryChip = true) {
                            val entries = PlaybackAspectMode.entries
                            val next = entries[(entries.indexOf(aspectMode) + 1) % entries.size]
                            playbackEdit.set(PlaybackPreferences.aspectMode, next.key)
                        }
                    }
                    item { TvAction("音轨", Modifier.focusRequester(audioFocus), showIcon = false, categoryChip = true) { openPanel("音轨", audioFocus) } }
                    if (liveWindowSeekable) item { TvAction("回到直播", categoryChip = true) {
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
                                    }.getOrDefault("返回直播未完成，请重试")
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
                    item { TvAction("更多", Modifier.focusRequester(moreFocus), showIcon = false, categoryChip = true) { openPanel("更多", moreFocus) } }
                }
                // 3. 音乐模式保持原完整控制栏
                if (music) {
                    item { TvAction(if (playing) "暂停" else "播放", Modifier.focusRequester(pauseFocus).focusProperties { up = progressFocus }, primary = true) {
                        if (controller.isPlaying) controller.pause() else {
                            if (controller.playbackState == Player.STATE_IDLE) controller.prepare()
                            controller.play()
                        }
                    } }
                    item { TvAction("上一曲") { controller.seekToPrevious() } }
                    item { TvAction("下一曲") { if (controller.hasNextMediaItem()) controller.seekToNext() else status = "已到队列末尾" } }
                    item { TvAction("队列", Modifier.focusRequester(queueFocus)) { openPanel("队列", queueFocus) } }
                    item { TvAction("更多", Modifier.focusRequester(moreFocus)) { openPanel("更多", moreFocus) } }
                    item { TvAction("退出播放", enabled = !stoppingForExit) { exitPlayback(stop = false) } }
                }
                // 4. 条件容错入口（网盘扫码 / 失败重试）
                if (panConfigSource != null) item {
                    TvAction("网盘扫码登录", primary = true, glyph = ActionGlyph.QR, categoryChip = true) {
                        val provider = inferInitialPanProvider("", lineName = currentLine)
                        panConfigState = PanConfigRequest(
                            source = panConfigSource,
                            initialProvider = provider,
                            autoStartQr = provider != PAN_TAB_PROXY && provider != PAN_TAB_WEB,
                        ) to ::retryCurrentPlayback
                    }
                }
                if (controller.playerError != null || currentItem == null || live && controller.playbackState == Player.STATE_IDLE) item {
                    TvAction("重试", categoryChip = true) { retryCurrentPlayback() }
                }
            }
        }
    }
    panConfigState?.let { (req, onRetry) ->
        PanConfigCenterDialog(req) { loggedInChanged ->
            panConfigState = null
            if (loggedInChanged && !music && !live) {
                onRetry()
            }
        }
    }
    if (panel == "节目单") key(currentMedia?.id) {
        LiveProgrammePanel(
            media = currentMedia,
            close = ::closePanel,
            requestNotifications = requestNotifications,
            inPlayer = true,
            onPlayCatchup = { programme, catchupUrl ->
                val base = currentMedia
                if (base != null && catchupUrl.isNotBlank()) {
                    val catchupEp = Episode("${programme.title}（回看）", catchupUrl)
                    val catchupMedia = base.copy(
                        domain = "vod",
                        title = "${base.title} · ${programme.title}",
                        lines = listOf(PlayLine("EPG回看", listOf(catchupEp))),
                    )
                    controller.setMediaItem(playbackItem(catchupMedia, catchupEp, "EPG回看"), 0L)
                    controller.prepare(); controller.play()
                    panelParents = emptyList(); panel = ""
                    topBannerText = "正在回看：${programme.title}（可拖拽进度条）"
                    topBannerKey++
                }
            },
        )
    }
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
    else if (panel == "片头片尾" && currentMedia != null && !live && !music) {
        SkipIntroOutroDrawer(
            title = currentMedia.title,
            currentPositionMs = position,
            durationMs = duration,
            syncStatus = skipWebDavStatus,
            onSyncWebDav = {
                skipWebDavStatus = "正在同步至 WebDAV…"
                uiScope.launch {
                    val creds = withContext(Dispatchers.IO) { runCatching { WebDavBackupService.settings(context).load() }.getOrNull() }
                    if (creds == null || creds.address.isBlank()) {
                        skipWebDavStatus = "尚未配置 WebDAV，请前往「设置 → 存储 → WebDAV 云端备份」"
                    } else {
                        skipWebDavStatus = runCatching { WebDavBackupService.uploadSnapshot(context, creds) }
                            .getOrElse { it.message?.take(70) ?: "WebDAV 备份同步失败" }
                    }
                }
            },
            onClose = ::closePanel,
        )
    }
    else if (panel == "快速换源" && currentMedia != null && !live && !music) {
        FastSwitchPanel(
            currentMedia = currentMedia,
            currentEpisodeName = currentEpisode.name,
            currentPositionMs = position,
            inPlayer = true,
            onClose = ::closePanel,
            onSelect = { targetMedia, targetLine, targetEpisode, keepPos ->
                switchVodEpisode(targetMedia, targetLine, targetEpisode, keepPos)
                topBannerText = "已无缝换源并保留 ${timeLabel(keepPos)} 续播"
                topBannerKey++
            },
        )
    }
    else if (panel == "弹幕" && !live && !music) {
        DanmakuSettingsDrawer(
            danmakuEnabled = danmakuEnabled,
            area = danmakuArea,
            alphaPercent = danmakuAlpha,
            fontSizeSp = danmakuFontSize,
            speedPercent = danmakuSpeedPct,
            filterSpecial = danmakuFilterSpecial,
            matchedSummary = danmakuSummary,
            searching = danmakuSearching,
            onToggle = { playbackEdit.toggle(PlaybackPreferences.danmakuEnabled) },
            onArea = { playbackEdit.set(PlaybackPreferences.danmakuArea, it.key) },
            onAlpha = { playbackEdit.set(PlaybackPreferences.danmakuAlpha, it) },
            onFontSize = { playbackEdit.set(PlaybackPreferences.danmakuFontSize, it) },
            onSpeed = { playbackEdit.set(PlaybackPreferences.danmakuSpeedPct, it) },
            onToggleFilterSpecial = { playbackEdit.toggle(PlaybackPreferences.danmakuFilterSpecial) },
            onManualSearch = {
                if (!danmakuEnabled) playbackEdit.set(PlaybackPreferences.danmakuEnabled, true)
                danmakuLoadedKey = ""
                danmakuSearchTrigger++
            },
            onClose = ::closePanel,
        )
    }
    else if (panel == "在线字幕" && currentMedia != null && !live && !music) {
        OnlineSubtitleSearchDrawer(
            mediaTitle = currentMedia.title,
            episodeName = currentEpisode.name,
            bindingKey = subtitleFileKey,
            onBound = { sub ->
                subtitleFile = sub
                subtitleStatus = "已在线挂载 · ${sub.cues.size} 条 · 偏移 $subtitleOffset ms"
                topBannerText = "已自动下载并挂载中文字幕（${sub.cues.size} 条）"
                topBannerKey++
                closePanel()
            },
            onClose = ::closePanel,
        )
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
        TvGlassDrawerSurface(Modifier.fillMaxSize()) {
        LazyColumn(Modifier.fillMaxSize().then(infoBody).padding(22.dp), state = listState, verticalArrangement = Arrangement.spacedBy(10.dp)) {
            item {
                Column {
                    Text(panel, fontSize = 24.sp, fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold, color = Ink)
                    if (playbackEdit.status.isNotBlank()) Text(playbackEdit.status, color = Amber, fontSize = 14.sp)
                }
            }
            if (panel == "更多") {
                item { Text(if (music) "音乐与队列" else "画面与声音", color = Amber, fontSize = 15.sp, fontWeight = androidx.compose.ui.text.font.FontWeight.Medium) }
                if (music) {
                    item { TvAction("播放模式", Modifier.fillMaxWidth().then(first(moreAnchor.isEmpty() || moreAnchor == "播放模式")), contentAlignment = Alignment.CenterStart) { openSubPanel("播放模式") } }
                    item { TvAction("歌词", Modifier.fillMaxWidth().then(first(moreAnchor == "歌词")), contentAlignment = Alignment.CenterStart) { openSubPanel("歌词") } }
                    item { TvAction("均衡器", Modifier.fillMaxWidth().then(first(moreAnchor == "均衡器")), contentAlignment = Alignment.CenterStart) { openSubPanel("均衡器") } }
                    item { TvAction("封面", Modifier.fillMaxWidth().then(first(moreAnchor == "封面")), contentAlignment = Alignment.CenterStart) { openSubPanel("封面") } }
                    item { TvAction("停止音乐，保留队列", Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterStart) { controller.stop(); panel = ""; onExit() } }
                }
                item { TvAction("倍速 ${controller.playbackParameters.speed}×", Modifier.fillMaxWidth().then(first(moreAnchor == "倍速" || !music && moreAnchor.isEmpty())), contentAlignment = Alignment.CenterStart) { openSubPanel("倍速") } }
                if (!music) item { TvAction("控制设置", Modifier.fillMaxWidth().then(first(moreAnchor == "控制设置")), contentAlignment = Alignment.CenterStart) { openSubPanel("控制设置") } }
                if (!music) item { TvAction("画质", Modifier.fillMaxWidth().then(first(moreAnchor == "画质")), contentAlignment = Alignment.CenterStart) { openSubPanel("画质") } }
                if (!music && currentMedia != null) {
                    item { Text("内容与线路", color = Amber, fontSize = 15.sp, fontWeight = androidx.compose.ui.text.font.FontWeight.Medium) }
                    if (!live) item { TvAction("选集", Modifier.fillMaxWidth().then(first(moreAnchor == "选集")), contentAlignment = Alignment.CenterStart) { openSubPanel("选集") } }
                    item { TvAction("线路", Modifier.fillMaxWidth().then(first(moreAnchor == "线路")), contentAlignment = Alignment.CenterStart) { openSubPanel("线路") } }
                    if (!live) item { TvAction(if (autoNext) "自动下一集：开" else "自动下一集：关", Modifier.fillMaxWidth(), selected = autoNext, contentAlignment = Alignment.CenterStart) {
                        playbackEdit.toggle(PlaybackPreferences.autoNext)
                    } }
                }
                if (!music) {
                    item {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text("画面比例（6 档全兼容）", color = Amber, fontSize = 15.sp, fontWeight = FontWeight.Medium)
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                PlaybackAspectMode.entries.forEach { mode ->
                                    val isCurrent = aspectMode == mode
                                    TvAction(
                                        if (isCurrent) "✓ ${mode.label}" else mode.label,
                                        selected = isCurrent,
                                        showIcon = false,
                                        categoryChip = true,
                                    ) { playbackEdit.set(PlaybackPreferences.aspectMode, mode.key) }
                                }
                            }
                        }
                    }
                    item {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text("网络加速与缓冲模式", color = Amber, fontSize = 15.sp, fontWeight = FontWeight.Medium)
                            TvAction(
                                if (multiThreadRange) "多线程分片加速：开（4 线程）" else "多线程分片加速：关",
                                Modifier.fillMaxWidth(),
                                selected = multiThreadRange,
                                contentAlignment = Alignment.CenterStart,
                            ) { playbackEdit.toggle(PlaybackPreferences.multiThreadRange) }
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                PlaybackBufferPreset.entries.forEach { preset ->
                                    val isCurrent = bufferPreset == preset
                                    TvAction(
                                        if (isCurrent) "✓ ${preset.label}" else preset.label,
                                        selected = isCurrent,
                                        showIcon = false,
                                        categoryChip = true,
                                    ) { playbackEdit.set(PlaybackPreferences.bufferPreset, preset.key) }
                                }
                            }
                        }
                    }
                    item {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            val offsetLabel = if (audioOffsetMs > 0) "+${audioOffsetMs}ms" else "${audioOffsetMs}ms"
                            Text("音画同步偏移（实时热生效：$offsetLabel）", color = Amber, fontSize = 15.sp, fontWeight = FontWeight.Medium)
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                TvAction("−50ms", showIcon = false, categoryChip = true) {
                                    playbackEdit.set(PlaybackPreferences.audioOffsetMs, (audioOffsetMs - 50).coerceIn(-2000, 2000))
                                }
                                TvAction(offsetLabel, selected = audioOffsetMs != 0, showIcon = false, categoryChip = true) {
                                    playbackEdit.set(PlaybackPreferences.audioOffsetMs, 0)
                                }
                                TvAction("+50ms", showIcon = false, categoryChip = true) {
                                    playbackEdit.set(PlaybackPreferences.audioOffsetMs, (audioOffsetMs + 50).coerceIn(-2000, 2000))
                                }
                                TvAction("归零", showIcon = false, categoryChip = true) {
                                    playbackEdit.set(PlaybackPreferences.audioOffsetMs, 0)
                                }
                            }
                        }
                    }
                    item {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            val hdrModeHint = if (activeColorTransform != VideoColorTransform.NONE) {
                                "HDR／杜比视界色彩（当前：${activeColorTransform.badgeLabel}）"
                            } else {
                                "HDR／杜比视界色彩（实时热生效）"
                            }
                            Text(hdrModeHint, color = Amber, fontSize = 15.sp, fontWeight = FontWeight.Medium)
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                HdrColorMode.entries.forEach { mode ->
                                    val isCur = hdrColorMode == mode
                                    TvAction(
                                        if (isCur) "✓ ${mode.label}" else mode.label,
                                        selected = isCur,
                                        showIcon = false,
                                        categoryChip = true,
                                    ) { playbackEdit.set(PlaybackPreferences.hdrColorMode, mode.key) }
                                }
                            }
                        }
                    }
                    item {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            val dvSnapNow = DvRuntimeTracker.snapshot().takeIf { it.mediaId == currentItem?.mediaId }
                            val dvP7Hint = dvSnapNow?.activeRoute?.let {
                                "双层杜比视界 P7（当前：${it.displayLabel}）"
                            } ?: "双层杜比视界 P7（切换立即重载）"
                            Text(dvP7Hint, color = Amber, fontSize = 15.sp, fontWeight = FontWeight.Medium)
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                DolbyVisionP7Mode.entries.forEach { mode ->
                                    val isCur = dolbyVisionP7Mode == mode
                                    TvAction(
                                        if (isCur) "✓ ${mode.label}" else mode.label,
                                        selected = isCur,
                                        showIcon = false,
                                        categoryChip = true,
                                    ) {
                                        playbackEdit.set(PlaybackPreferences.dolbyVisionP7Mode, mode.key)
                                        uiScope.launch {
                                            delay(120)
                                            runCatching {
                                                controller.sendCustomCommand(
                                                    androidx.media3.session.SessionCommand(RELOAD_DV_PIPELINE, android.os.Bundle.EMPTY),
                                                    android.os.Bundle.EMPTY,
                                                )
                                            }
                                        }
                                    }
                                }
                                TvAction(
                                    if (dolbyVisionRemoveL5) "移除 L5 裁剪：开" else "移除 L5 裁剪：关",
                                    selected = dolbyVisionRemoveL5,
                                    showIcon = false,
                                    categoryChip = true,
                                ) {
                                    playbackEdit.toggle(PlaybackPreferences.dolbyVisionRemoveL5)
                                    uiScope.launch {
                                        delay(120)
                                        runCatching {
                                            controller.sendCustomCommand(
                                                androidx.media3.session.SessionCommand(RELOAD_DV_PIPELINE, android.os.Bundle.EMPTY),
                                                android.os.Bundle.EMPTY,
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                    item {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text("音频解码策略（重播生效）", color = Amber, fontSize = 15.sp, fontWeight = FontWeight.Medium)
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                listOf("AUTO" to "硬解+FFmpeg自动", "FFMPEG_PREFER" to "音频软解优先").forEach { (key, label) ->
                                    val isCur = audioDecoderMode == key
                                    TvAction(
                                        if (isCur) "✓ $label" else label,
                                        selected = isCur,
                                        showIcon = false,
                                        categoryChip = true,
                                    ) {
                                        playbackEdit.set(PlaybackPreferences.audioDecoderMode, key)
                                    }
                                }
                            }
                        }
                    }
                    item {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text("屏显（控条隐藏后）", color = Amber, fontSize = 15.sp, fontWeight = FontWeight.Medium)
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                TvAction(
                                    if (showSpeedHudWhenHidden) "网速常驻：开" else "网速常驻：关",
                                    selected = showSpeedHudWhenHidden,
                                    showIcon = false,
                                    categoryChip = true,
                                ) { playbackEdit.toggle(PlaybackPreferences.showSpeedHudWhenHidden) }
                                TvAction(
                                    if (showMiniProgressWhenHidden) "迷你进度条：开" else "迷你进度条：关",
                                    selected = showMiniProgressWhenHidden,
                                    showIcon = false,
                                    categoryChip = true,
                                ) { playbackEdit.toggle(PlaybackPreferences.showMiniProgressWhenHidden) }
                            }
                        }
                    }
                }
                item { Text("高级工具与诊断", color = Amber, fontSize = 15.sp, fontWeight = androidx.compose.ui.text.font.FontWeight.Medium) }
                item { TvAction("播放信息", Modifier.fillMaxWidth().then(first(moreAnchor == "播放信息")), contentAlignment = Alignment.CenterStart) { openSubPanel("播放信息") } }
                if (parserSource?.kind in listOf(3, 4)) {
                    item { TvAction("解析器", Modifier.fillMaxWidth().then(first(moreAnchor == "解析器")), contentAlignment = Alignment.CenterStart) { openSubPanel("解析器") } }
                }
                if (!music) {
                    item { TvAction("截图保存", Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterStart) { captureVideoFrame(context, videoSurface) { status = it } } }
                    item { TvAction("画中画", Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterStart) { enterPictureInPicture(context) { status = it } } }
                    item { TvAction(if (compatibilityOutput) "兼容显示：开" else "兼容显示：关", Modifier.fillMaxWidth(), selected = compatibilityOutput, contentAlignment = Alignment.CenterStart) {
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
                dolbyVisionDiagnosticLines(
                    caps = queryDolbyVisionDeviceCaps(context),
                    dvState = DvRuntimeTracker.snapshot().takeIf { it.mediaId == currentItem?.mediaId } ?: DvPlaybackRuntimeState(),
                    engineVersion = DoviRpuEngine.version,
                ).forEach { line -> item { Text(line, color = Ink) } }
                item { Text(declaredAudioInfo(audioFormat), color = Ink) }
                measuredAudioInfo(playbackInfo, currentItem?.mediaId.orEmpty()).forEach { line -> item { Text(line, color = Ink) } }
                measuredLoadInfo(playbackInfo, currentItem?.mediaId.orEmpty()).forEach { line -> item { Text(line, color = Ink) } }
                item { Text("字幕轨道 · $textTracks 条${subtitleFile?.let { " · 外挂 ${it.cues.size} 条（偏移 $subtitleOffset ms）" }.orEmpty()}", color = Ink) }
                item { Text("缓冲 · ${timeLabel(buffered)} / ${timeLabel(total)}${if (total > 0) "（${(buffered * 100 / total).coerceIn(0, 100)}%）" else ""}", color = Ink) }
                item { Text("丢帧 · ${PlaybackService.playbackStats.droppedFrames.get()} 帧 · 已渲染 ${PlaybackService.playbackStats.renderedFrames.get()} 帧（进程累计）", color = Ink) }
                item { Text("可跳转 · ${if (controller.isCurrentMediaItemSeekable) "是" else "否"} · 比例 · ${aspectMode.label} · 缓冲 · ${bufferPreset.label}", color = Ink) }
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
                    item { TvAction(if (enabled) "均衡器：开" else "均衡器：关", selected = enabled) {
                        editEqualizer { putBoolean("enabled", !enabled) }
                    } }
                    item {
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text("预设风格", color = Muted, fontSize = 14.sp)
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                presets.forEachIndexed { index, name ->
                                    TvAction(
                                        name.ifBlank { "预设 ${index + 1}" },
                                        selected = selectedPreset == index,
                                        showIcon = false,
                                        categoryChip = true,
                                    ) { editEqualizer { putInt("preset", index) } }
                                }
                                TvAction(
                                    "自定义",
                                    selected = selectedPreset < 0,
                                    showIcon = false,
                                    categoryChip = true,
                                ) { editEqualizer { putInt("preset", -1) } }
                            }
                        }
                    }
                    if (selectedPreset >= 0) item { Text("预设将在应用时生效；切换「自定义」可手动精细微调各频段增益。", color = Muted, fontSize = 14.sp) }
                    if (selectedPreset < 0) frequencies.indices.forEach { band -> item {
                        val hz = frequencies[band] / 1000
                        val frequency = if (hz >= 1000) "${hz / 1000f} kHz" else "$hz Hz"
                        val levelMb = levels.getOrElse(band) { 0 }
                        val fraction = equalizerGainFraction(levelMb, range.getOrElse(0) { -1500 }, range.getOrElse(1) { 1500 })
                        Column(
                            Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(Surface)
                                .border(1.dp, SubtleOutline, RoundedCornerShape(12.dp)).padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                                Text(frequency, color = Ink, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
                                Text(formatEqualizerGainDb(levelMb), color = if (levelMb == 0) Muted else Amber, fontSize = 15.sp, fontWeight = FontWeight.Medium)
                            }
                            // 零点居中双向可视化增益条
                            Row(Modifier.fillMaxWidth().height(8.dp).clip(RoundedCornerShape(4.dp)).background(ControlOutline.copy(alpha = 0.45f)), verticalAlignment = Alignment.CenterVertically) {
                                Box(Modifier.weight(1f).fillMaxHeight(), contentAlignment = Alignment.CenterEnd) {
                                    if (fraction < 0f) Box(Modifier.fillMaxWidth(-fraction).fillMaxHeight().background(InfoText))
                                }
                                Box(Modifier.width(2.dp).fillMaxHeight().background(Ink.copy(alpha = 0.7f)))
                                Box(Modifier.weight(1f).fillMaxHeight(), contentAlignment = Alignment.CenterStart) {
                                    if (fraction > 0f) Box(Modifier.fillMaxWidth(fraction).fillMaxHeight().background(Amber))
                                }
                            }
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                for ((label, delta) in listOf("-1 dB" to -100, "+1 dB" to 100)) {
                                    TvAction(label, Modifier.weight(1f), showIcon = false, categoryChip = true) {
                                        editEqualizer { putIntArray("levels", levels.copyOf().apply { this[band] = (this[band] + delta).coerceIn(range[0], range[1]) }) }
                                    }
                                }
                            }
                        }
                    } }
                    item { TvAction(if (equalizerBusy) "正在应用…" else "应用均衡器设置", primary = true) {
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
                    if (!live && !music) {
                        item {
                            TvAction(
                                "在线搜索字幕（自动下载绑定）",
                                first(),
                                primary = true,
                                enabled = subtitleFileKey.isNotEmpty(),
                            ) { openSubPanel("在线字幕") }
                        }
                    }
                    item {
                        TvAction(
                            "选择外挂字幕文件（SRT／ASS／SSA）",
                            first(live || music),
                            enabled = subtitleFileKey.isNotEmpty(),
                        ) { pickSubtitle(subtitleFileKey); closePanel() }
                    }
                    item { Text("外挂字幕外观预设", color = Ink) }
                    item {
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            SubtitleStylePreset.entries.forEach { preset ->
                                val isCur = subtitleStylePreset == preset
                                TvAction(
                                    if (isCur) "✓ ${preset.label}" else preset.label,
                                    selected = isCur,
                                    showIcon = false,
                                    categoryChip = true,
                                ) { playbackEdit.set(PlaybackPreferences.subtitleStylePreset, preset.key) }
                            }
                        }
                    }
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
            item { TvAction("返回", Modifier.fillMaxWidth().then(first(panel == "音轨" && firstAudio == null)).then(if (panel == "播放信息") Modifier.focusRequester(infoReturn).focusProperties { up = panelFocus } else Modifier)) { closePanel() } }
        }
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

@Immutable
private data class PlaybackTick(val positionMs: Long = 0L, val durationMs: Long = 0L)

/** 隐藏控制条期间的极简网速/迷你进度条叶子容器：仅自身响应时间与网速变化，阻断顶层 PlaybackScreen 周期重组。 */
@Composable
private fun BoxScope.PlayerHiddenMinimalHudSlot(
    showSpeedHud: Boolean,
    showMiniProgress: Boolean,
    progressFlow: kotlinx.coroutines.flow.StateFlow<PlaybackTick>,
    safeInset: Int,
) {
    val (speedLabel, clockLabel) = rememberPlayerTelemetry(showSpeedHud)
    val tick = if (showMiniProgress) progressFlow.collectAsState().value else PlaybackTick()
    PlayerHiddenMinimalHud(
        showSpeedHud = showSpeedHud,
        showMiniProgress = showMiniProgress,
        speedLabel = speedLabel,
        clockLabel = clockLabel,
        position = tick.positionMs,
        duration = tick.durationMs,
        safeInset = safeInset,
    )
}

/** 外挂字幕叶子浮层：仅自身订阅播放进度，避免字幕渲染触发整页 PlaybackScreen 重组。 */
@Composable
private fun ExternalSubtitleOverlay(
    subtitleFile: SubtitleFile,
    subtitleOffset: Long,
    subtitleSize: Int,
    subtitleBottom: Int,
    subtitleStylePreset: SubtitleStylePreset,
    progressFlow: kotlinx.coroutines.flow.StateFlow<PlaybackTick>,
    modifier: Modifier = Modifier,
) {
    val tick by progressFlow.collectAsState()
    val activeSubtitle = subtitleFile.active(tick.positionMs, subtitleOffset) ?: return
    val (subBg, subColor, subShadow) = remember(subtitleStylePreset) {
        when (subtitleStylePreset) {
            SubtitleStylePreset.OUTLINE -> Triple(
                Color.Transparent,
                Color.White,
                Shadow(color = Color.Black.copy(alpha = 0.95f), offset = Offset(2.5f, 2.5f), blurRadius = 6f),
            )
            SubtitleStylePreset.CINEMA_GOLD -> Triple(
                Color(0x66000000),
                Color(0xFFF8DDA0),
                Shadow(color = Color.Black.copy(alpha = 0.92f), offset = Offset(2f, 2f), blurRadius = 5f),
            )
            SubtitleStylePreset.BOX -> Triple(
                Color(0xA6000000),
                Color.White,
                Shadow(color = Color.Black.copy(alpha = 0.7f), offset = Offset(1f, 1f), blurRadius = 2f),
            )
        }
    }
    Box(modifier.padding(start = 72.dp, end = 72.dp, bottom = subtitleBottom.dp)) {
        Text(
            activeSubtitle.text,
            style = TextStyle(
                color = subColor,
                fontSize = subtitleSize.sp,
                fontWeight = FontWeight.SemiBold,
                shadow = subShadow,
            ),
            modifier = Modifier
                .background(subBg, RoundedCornerShape(10.dp))
                .padding(horizontal = 18.dp, vertical = 8.dp),
        )
    }
}
