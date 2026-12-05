@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
package com.freedesk.tv.youtube

import android.view.ViewGroup
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.*
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.input.key.*
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.semantics.contentDescription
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
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.MergingMediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.session.MediaSession
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.tv.material3.Text
import coil.ImageLoader
import com.freedesk.tv.*
import kotlinx.coroutines.*
import okhttp3.OkHttpClient

@Composable internal fun rememberYouTubePlaybackImages(http: OkHttpClient): ImageLoader {
    val context = LocalContext.current.applicationContext
    val images = remember(context, http) {
        ImageLoader.Builder(context).okHttpClient(http)
            .memoryCache { coil.memory.MemoryCache.Builder(context).maxSizeBytes(4 * 1024 * 1024).build() }
            .diskCache(null).build()
    }
    DisposableEffect(images) { onDispose { images.shutdown() } }
    return images
}

/** Local engine and TV focus controls; the Android video view never owns remote focus. */
@Composable internal fun NativeYouTubePlayer(media: TvPlayback, title: String, onStarted: () -> Unit = {},
    switchQuality: (suspend (TvStreamOption) -> TvPlayback)? = null, playbackSettings: YouTubeSettings? = null,
    mediaHttp: okhttp3.OkHttpClient? = null, onPlaybackError: () -> Unit = {}, initialPlayer: ExoPlayer? = null,
    switchAudio: (suspend (TvPlayback, TvAudioOption) -> TvPlayback)? = null,
    switchCurrentQuality: (suspend (TvPlayback, TvStreamOption) -> TvPlayback)? = null,
    refreshPlayback: (suspend () -> TvPlayback)? = null, initialPosition: Long = 0, startPaused: Boolean = false,
    queue: List<YouTubeItem> = emptyList(), onQueueSelect: (YouTubeItem) -> Unit = {}, externalStatus: String = "",
    onQueueChange: ((List<YouTubeItem>) -> Unit)? = null,
    loadChannelAvatar: (suspend (String) -> String)? = null, onOpenChannel: ((String) -> Unit)? = null,
    loadChapters: (suspend () -> List<TvChapter>)? = null, sleepDeadline: MutableLongState? = null,
    loadRecommendations: (suspend () -> List<YouTubeItem>)? = null,
    onRecommendationSelect: (YouTubeItem) -> Unit = {}, startupDiagnostics: Boolean = false,
    playbackScope: YouTubePlaybackScope? = null, playbackImages: ImageLoader? = null,
    onExitRequested: () -> Unit = {}, back: () -> Unit) {
    val context = LocalContext.current; val owner = LocalLifecycleOwner.current
    val windowFocused = LocalWindowInfo.current.isWindowFocused
    val inputModes = LocalInputModeManager.current
    val inputMode = inputModes.inputMode
    val preferences = remember { playbackSettings ?: YouTubeSettings(context.applicationContext) }
    val startingPreference = remember { preferences.playbackPreference(media.channelId) }
    val showSeek = remember { preferences.controlVisible("seek") }
    val showNext = remember { preferences.controlVisible("next") }
    val scope = rememberCoroutineScope()
    val controlsRow = androidx.compose.foundation.lazy.rememberLazyListState()
    val canvasFocus = remember { FocusRequester() }; val pauseFocus = remember { FocusRequester() }
    val progressFocus = remember { FocusRequester() }; val settingsFocus = remember { FocusRequester() }
    val rewindFocus = remember { FocusRequester() }; val forwardFocus = remember { FocusRequester() }
    val avatarFocus = remember { FocusRequester() }
    val recommendationGesture = remember(media) { YouTubeRecommendationsDownGesture() }
    var current by remember(media) { mutableStateOf(media) }
    val checkpointWriter = remember(media, preferences) {
        PositionCheckpoint { position, duration -> preferences.enqueuePosition(media.videoId, position, duration) }
    }
    var visible by remember { mutableStateOf(true) }; var interaction by remember { mutableIntStateOf(0) }
    var wakeKey by remember { mutableStateOf<Int?>(null) }
    val settingsGroups = listOf("画面与画质", "声音与速度", "字幕设置", "内容与队列", "控制与诊断")
    var settingsGroup by remember { mutableStateOf("画面与画质") }
    var panel by remember { mutableStateOf("") }; var error by remember { mutableStateOf("") }
    var notice by remember { mutableStateOf("") }; var switching by remember { mutableStateOf(false) }
    var qualityJob by remember { mutableStateOf<Job?>(null) }
    var savingExit by remember(media) { mutableStateOf(false) }
    var exitCommitted by remember(media) { mutableStateOf(false) }
    var position by remember { mutableLongStateOf(0) }; var duration by remember { mutableLongStateOf(0) }
    var playing by remember { mutableStateOf(false) }; var preview by remember { mutableStateOf<Long?>(null) }
    var speed by remember { mutableFloatStateOf(startingPreference.speed) }
    var aspect by remember { mutableStateOf(preferences.aspect()) }
    var repeat by remember { mutableStateOf(preferences.repeatVideo()) }; var muted by remember { mutableStateOf(false) }
    var wantsPlay by remember { mutableStateOf(!startPaused) }; var buffering by remember { mutableStateOf(false) }
    var controlsFocusRequest by remember { mutableIntStateOf(0) }
    var controlsFocusTarget by remember { mutableStateOf("play") }
    val settingsShortcuts = remember {
        linkedMapOf("清晰度" to FocusRequester(), "字幕" to FocusRequester(), "音轨" to FocusRequester())
    }
    var caption by remember(media) { mutableStateOf(tvPreferredCaption(media.captions, startingPreference.captions, startingPreference.languages, preferences.allowAutomaticCaptions())) }
    var subtitleSize by remember { mutableIntStateOf(preferences.subtitleSize()) }
    var seekSeconds by remember { mutableIntStateOf(preferences.seekSeconds()) }
    var hideSeconds by remember { mutableIntStateOf(preferences.hideSeconds()) }
    var autoNext by remember { mutableStateOf(preferences.autoNext()) }
    var queueMode by remember { mutableStateOf(preferences.queueMode()) }
    var keepPlayed by remember { mutableStateOf(preferences.keepPlayed()) }
    val localSleepDeadline = remember { mutableLongStateOf(0) }
    var stopAt by (sleepDeadline ?: localSleepDeadline)
    var stats by remember { mutableStateOf("") }
    var channelAvatar by remember(media.channelId) { mutableStateOf("") }
    var avatarFocused by remember { mutableStateOf(false) }
    var compact by remember { mutableStateOf(preferences.compactControls()) }
    var subtitleStyle by remember { mutableStateOf(preferences.subtitleStyle()) }
    var subtitleBottom by remember { mutableIntStateOf(preferences.subtitleBottom()) }
    var volume by remember { mutableFloatStateOf(1f) }
    var pitch by remember { mutableFloatStateOf(1f) }
    val queueCallback by rememberUpdatedState(onQueueSelect)
    val queueEditCallback by rememberUpdatedState(onQueueChange)
    val currentQueue by rememberUpdatedState(queue)
    val startedCallback by rememberUpdatedState(onStarted)
    val backCallback by rememberUpdatedState(back)
    val exitRequestCallback by rememberUpdatedState(onExitRequested)
    val startupDiagnosticsEnabled by rememberUpdatedState(startupDiagnostics)
    val failedCallback by rememberUpdatedState(onPlaybackError)
    val qualityCallback by rememberUpdatedState(switchQuality)
    val recommendationLoader by rememberUpdatedState(loadRecommendations)
    val recommendationCallback by rememberUpdatedState(onRecommendationSelect)
    val http = remember(mediaHttp) { mediaHttp ?: okhttp3.OkHttpClient.Builder().followRedirects(false).followSslRedirects(false).build() }
    val images = playbackImages ?: rememberYouTubePlaybackImages(http)
    DisposableEffect(http) { onDispose { if (mediaHttp == null) closeYouTubeHttp(http) } }
    val sabrPlayback = remember(media) { YouTubeSabrPlayback(context.applicationContext, http) }
    val factory = remember(http) { youtubeSourceFactory(http) }
    fun source(value: TvPlayback): androidx.media3.exoplayer.source.MediaSource {
        val liveTime = androidx.media3.common.util.TimestampAdjuster(0)
        fun part(url: String, mime: String = ""): androidx.media3.exoplayer.source.MediaSource {
            val item = MediaItem.Builder().setUri(url).apply { if (mime.isNotBlank()) setMimeType(mime) }.build()
            if (!url.startsWith("sabr:")) {
                // Live fMP4 carries an absolute broadcast timestamp, shared by audio and video.
                // Rebase both tracks together rather than waiting hours for a VOD clock to catch up.
                if (value.live && value.mime == "video/mp4") {
                    val extractors = androidx.media3.extractor.ExtractorsFactory { arrayOf(
                        androidx.media3.extractor.mp4.FragmentedMp4Extractor(androidx.media3.extractor.text.DefaultSubtitleParserFactory(), 0, liveTime, null, emptyList(), null)) }
                    // Low-bitrate audio needs frequent callbacks to resume its paired live loader.
                    return ProgressiveMediaSource.Factory(youtubeLiveSourceFactory(http), extractors)
                        .setContinueLoadingCheckIntervalBytes(32 * 1024).createMediaSource(item)
                }
                return factory.createMediaSource(item)
            }
            val config = requireNotNull(value.sabr)
            val key = android.net.Uri.parse(url).lastPathSegment
            val format = config.formats.first { it.key == key }
            val pairedKey = android.net.Uri.parse(if (format.height > 0) value.audio else value.video).lastPathSegment
            val paired = config.formats.firstOrNull { it.key == pairedKey }
            return ProgressiveMediaSource.Factory(sabrPlayback.factory(config, format, paired)).createMediaSource(item)
        }
        val parts = mutableListOf(part(value.video, value.mime))
        if (value.audio.isNotBlank()) parts += part(value.audio)
        caption?.let { track ->
            val subtitle = androidx.media3.common.Format.Builder()
                .setSampleMimeType(androidx.media3.common.MimeTypes.TEXT_VTT).setLanguage(track.language)
                .setSelectionFlags(androidx.media3.common.C.SELECTION_FLAG_DEFAULT).build()
            val parsers = androidx.media3.extractor.text.DefaultSubtitleParserFactory()
            val extractors = androidx.media3.extractor.ExtractorsFactory { arrayOf(androidx.media3.extractor.text.SubtitleExtractor(parsers.create(subtitle), subtitle)) }
            parts += ProgressiveMediaSource.Factory(OkHttpDataSource.Factory(http), extractors).createMediaSource(MediaItem.fromUri(track.url))
        }
        return if (parts.size == 1) parts.single() else MergingMediaSource(*parts.toTypedArray())
    }
    fun releasePlayer(value: ExoPlayer) { if (playbackScope != null) playbackScope.release(value) else value.release() }
    fun checkpoint(activePlayer: Player) {
        if (!current.live && !savingExit && !exitCommitted)
            checkpointWriter.submit(activePlayer.currentPosition, activePlayer.duration, activePlayer.playWhenReady)
    }
    fun commitExit(activePlayer: Player, finished: () -> Unit) {
        if (savingExit || exitCommitted) return
        savingExit = true
        panel = ""
        exitRequestCallback()
        qualityJob?.cancel()
        activePlayer.pause()
        val savedPosition = activePlayer.currentPosition
        val savedDuration = if (current.live) 0L else activePlayer.duration
        val pending = preferences.enqueuePlayerExit(media.videoId, savedPosition, savedDuration)
        scope.launch {
            try {
                runInterruptible(Dispatchers.IO) { pending.get(10, java.util.concurrent.TimeUnit.SECONDS) }
                exitCommitted = true
                finished()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                notice = "播放进度保存失败，请重新返回"
                visible = true
                interaction++
            } finally { savingExit = false }
        }
    }
    val player = remember(media, playbackScope) {
      val reused = initialPlayer?.takeIf { caption == null }
      if (reused == null) initialPlayer?.let(::releasePlayer)
      (reused ?: playbackScope?.createPlayer(context) ?: ExoPlayer.Builder(context).setLoadControl(youtubeLoadControl()).build()).apply {
        playbackScope?.claim(this)
        val activePlayer = this
        setAudioAttributes(androidx.media3.common.AudioAttributes.DEFAULT, true)
        setPlaybackSpeed(speed); repeatMode = if (repeat) Player.REPEAT_MODE_ONE else Player.REPEAT_MODE_OFF
        if (reused == null) setMediaSource(source(media))
        addListener(object : Player.Listener {
            private var recorded = false
            private val startedAt = System.nanoTime()
            override fun onRenderedFirstFrame() { if (!recorded) { recorded = true
                youtubeStartupMetrics(context, enabled = startupDiagnosticsEnabled)
                if (context.applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE != 0)
                    android.util.Log.d("FreedeskYouTubePrep", "nativeFirstFrameMs=${(System.nanoTime() - startedAt) / 1_000_000}")
                startedCallback() } }
            override fun onIsPlayingChanged(isPlaying: Boolean) { playing = isPlaying }
            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                wantsPlay = playWhenReady
                if (!playWhenReady) checkpoint(activePlayer)
                else if (savingExit) activePlayer.pause()
                if (!playWhenReady && panel.isBlank()) { visible = true; controlsFocusTarget = "play"; controlsFocusRequest++ }
            }
            override fun onPlaybackStateChanged(state: Int) {
                buffering = state == Player.STATE_BUFFERING
                duration = activePlayer.duration.coerceAtLeast(0); position = activePlayer.currentPosition
                if (state == Player.STATE_ENDED && !repeat && !savingExit && !exitCommitted) {
                    val index = currentQueue.indexOfFirst { it.id == media.videoId }
                    val next = tvNextQueueIndex(index, currentQueue.size, queueMode, kotlin.random.Random.nextInt())?.let { currentQueue.getOrNull(it) }
                    if (!keepPlayed && index >= 0) queueEditCallback?.invoke(currentQueue.filterNot { it.id == media.videoId })
                    if (autoNext && (stopAt == 0L || stopAt > android.os.SystemClock.elapsedRealtime())) {
                        if (queueMode == "exit") commitExit(activePlayer, backCallback) else next?.let(queueCallback)
                    }
                }
            }
            override fun onPositionDiscontinuity(oldPosition: Player.PositionInfo, newPosition: Player.PositionInfo, reason: Int) {
                sabrPlayback.playerTime.set(newPosition.positionMs.coerceAtLeast(0))
            }
            override fun onPlayerError(failure: androidx.media3.common.PlaybackException) {
                failedCallback()
                val http = generateSequence(failure as Throwable?) { it.cause }
                    .filterIsInstance<androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException>().firstOrNull()
                error = if (http != null) "YouTube 视频流 HTTP ${http.responseCode}" else "播放失败：${failure.errorCodeName}"
                visible = true
            }
        })
        if (playbackState == Player.STATE_IDLE) prepare()
        if (initialPosition > 0) seekTo(initialPosition)
        playWhenReady = !startPaused && (stopAt == 0L || stopAt > android.os.SystemClock.elapsedRealtime())
    } }
    val canSeek = duration > 0 && (!current.live || player.isCurrentMediaItemSeekable)
    val session = remember(player) { MediaSession.Builder(context, player).setId("freedesk-youtube-${java.util.UUID.randomUUID()}").build() }
    val options = remember(current.options, current.selectedId) {
        current.options.filter { it.id == current.selectedId || supportedTvQuality(it, context, preferences) }.groupBy(::tvQualityGroup).values.map { rows ->
            rows.firstOrNull { it.id == current.selectedId } ?: rows.first()
        }.sortedByDescending { it.height }
    }
    val qualityLabel = options.firstOrNull { it.id == current.selectedId }?.label ?: "来源默认"
    fun interact() { interaction++; visible = true }
    fun primaryFocus() { controlsFocusTarget = "play"; controlsFocusRequest++; interact() }
    fun seek(delta: Long) { if (current.live && !player.isCurrentMediaItemSeekable) { interact(); return }; playbackSeekTarget(player.currentPosition, delta, player.duration)?.let(player::seekTo); interact() }
    fun closeSettings() {
        if (controlsFocusTarget !in settingsShortcuts) controlsFocusTarget = "settings"
        controlsFocusRequest++; panel = ""; interact()
    }
    fun backSettings() {
        when {
            panel == "设置" || panel == controlsFocusTarget && panel in settingsShortcuts -> closeSettings()
            panel in settingsGroups -> panel = "设置"
            else -> panel = settingsGroup
        }
    }
    fun closeRecommendations() {
        recommendationGesture.reset()
        // Restore remote focus before the next key, including after a touch selection.
        inputModes.requestInputMode(androidx.compose.ui.input.InputMode.Keyboard)
        panel = ""; primaryFocus()
    }
    fun openRecommendations() {
        if (recommendationLoader != null) { recommendationGesture.reset(); preview = null; panel = "推荐"; interact() }
    }
    fun goBack() {
        if (savingExit || exitCommitted) return
        when (playerBackLayer(panel.isNotBlank(), preview != null, visible)) {
            PlayerBackLayer.PANEL -> if (panel == "推荐") closeRecommendations() else backSettings()
            PlayerBackLayer.PREVIEW -> { preview = null; progressFocus.requestFocus(); interact() }
            PlayerBackLayer.CONTROLS -> { visible = false }
            PlayerBackLayer.EXIT -> commitExit(player, backCallback)
        }
    }
    fun select(option: TvStreamOption) {
        checkpoint(player)
        val returnTarget = controlsFocusTarget.takeIf { it in settingsShortcuts } ?: "settings"
        val previous = qualityJob
        previous?.cancel(); panel = ""; switching = true; interact(); notice = "正在切换至 ${option.label}…"
        qualityJob = scope.launch {
            previous?.join()
            val old = current; var replaced = false; var start = 0L; var resume = false
            fun restore() { if (replaced && !player.isReleased) { player.stop(); player.setMediaSource(source(old), start); player.prepare(); player.playWhenReady = resume; current = old; error = "" } }
            try {
                var prepared = switchCurrentQuality?.invoke(old, option) ?: requireNotNull(qualityCallback) { "当前入口不支持切换清晰度" }(option)
                val audioKey = android.net.Uri.parse(old.audio).lastPathSegment
                if (prepared.video.startsWith("sabr:") && old.audioOptions.any { it.id == audioKey }) prepared = prepared.copy(audio = "sabr://${prepared.sabr!!.id}/$audioKey")
                prepared = prepared.copy(videoId = old.videoId, captions = old.captions, audioOptions = old.audioOptions, chapters = old.chapters, description = old.description, channelId = old.channelId, channelTitle = old.channelTitle, storyboard = old.storyboard, live = old.live)
                start = if (old.live) androidx.media3.common.C.TIME_UNSET else player.currentPosition.coerceAtLeast(0); resume = player.playWhenReady
                sabrPlayback.playerTime.set(start.coerceAtLeast(0))
                val preparedSource = source(prepared)
                // Reset the previous codec; keep the saved pause state and position.
                player.stop(); replaced = true
                player.setMediaSource(preparedSource, start); player.prepare(); player.playWhenReady = resume
                withTimeout(40_000) { while (player.playbackState != Player.STATE_READY || (option.height > 0 && player.videoSize.height != option.height) ||
                    !tvColorTransferMatches(option.hdr, player.videoFormat?.colorInfo?.colorTransfer)) {
                    player.playerError?.let { throw java.io.IOException("${it.errorCodeName}") }; delay(100)
                } }
                current = prepared
                preferences.savePreferredHeight(option.height); preferences.savePreferredFormat(option); error = ""; notice = "已切换至 ${option.label}"
            } catch (e: TimeoutCancellationException) { restore(); notice = "该画质响应超时，已恢复原画质" }
            catch (e: CancellationException) { restore(); throw e }
            catch (e: Exception) { restore(); notice = "切换未成功，已恢复原画质：${e.message?.take(100)}" }
            finally { switching = false; controlsFocusTarget = returnTarget; controlsFocusRequest++; interact() }
        }
    }
    fun replace(label: String, subtitle: TvCaption? = caption, preserveAudio: Boolean = true, loader: suspend () -> TvPlayback) {
        if (switching) return
        checkpoint(player)
        val returnTarget = controlsFocusTarget.takeIf { it in settingsShortcuts } ?: "settings"
        val old = current; val oldCaption = caption; val start = if (old.live) androidx.media3.common.C.TIME_UNSET else player.currentPosition.coerceAtLeast(0); val resume = player.playWhenReady
        panel = ""; switching = true; notice = "正在加载$label…"; interact()
        qualityJob = scope.launch {
            var replaced = false
            try {
                val value = loader()
                var prepared = if (value.videoId.isNotBlank()) value else value.copy(videoId = old.videoId, captions = old.captions,
                    audioOptions = old.audioOptions, chapters = old.chapters, description = old.description, channelId = old.channelId, channelTitle = old.channelTitle, storyboard = old.storyboard, live = old.live)
                val oldAudioKey = android.net.Uri.parse(old.audio).lastPathSegment
                val oldTrack = old.audioOptions.firstOrNull { it.id == oldAudioKey }
                val sameAudio = if (oldTrack == null) null else prepared.audioOptions.firstOrNull { it.id == oldTrack.id }
                    ?: tvPreferredLanguage(prepared.audioOptions, listOf(oldTrack.language)) { it.language }
                if (preserveAudio && sameAudio != null && switchAudio != null) prepared = switchAudio(prepared, sameAudio).withInfoFrom(prepared)
                caption = tvMatchingCaption(prepared.captions, subtitle)
                sabrPlayback.playerTime.set(start.coerceAtLeast(0)); player.setMediaSource(source(prepared), start); player.prepare(); player.playWhenReady = resume; replaced = true
                withTimeout(40_000) { while (player.playbackState != Player.STATE_READY) { player.playerError?.let { throw it }; delay(100) } }
                current = prepared; error = ""; notice = "$label 已应用"
            } catch (e: Exception) {
                caption = oldCaption
                if (replaced && !player.isReleased) { player.setMediaSource(source(old), start); player.prepare(); player.playWhenReady = resume }
                if (e is CancellationException && e !is TimeoutCancellationException) throw e
                notice = "$label 未成功，已恢复原播放设置"
            } finally { switching = false; controlsFocusTarget = returnTarget; controlsFocusRequest++; interact() }
        }
    }
    fun checkpoint() { checkpoint(player) }
    fun chooseQueue(item: YouTubeItem) { checkpoint(); player.pause(); queueCallback(item); interact() }
    DisposableEffect(player, owner) {
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_STOP) {
            if (panel == "推荐") closeRecommendations()
            checkpoint(); player.pause()
        } }
        owner.lifecycle.addObserver(observer)
        onDispose { checkpoint(); qualityJob?.cancel(); owner.lifecycle.removeObserver(observer); session.release(); sabrPlayback.close(); releasePlayer(player) }
    }
    LaunchedEffect(player) { while (isActive) { position = player.currentPosition; sabrPlayback.playerTime.set(position); duration = player.duration.coerceAtLeast(0); playing = player.isPlaying; delay(400) } }
    LaunchedEffect(player) { while (isActive) {
        delay(5000); if (!switching) checkpoint()
        val v = player.videoFormat; val a = player.audioFormat; val counters = player.videoDecoderCounters
        stats = "画面 ${player.videoSize.width}×${player.videoSize.height} · ${v?.frameRate ?: 0f}fps\n视频 ${v?.codecs.orEmpty()} · HDR传输 ${v?.colorInfo?.colorTransfer ?: 0}\n音频 ${a?.sampleMimeType.orEmpty()} · ${a?.sampleRate ?: 0}Hz · ${a?.channelCount ?: 0}声道\n缓冲 ${(player.bufferedPosition - player.currentPosition).coerceAtLeast(0) / 1000}秒 · 输出帧 ${counters?.renderedOutputBufferCount ?: 0} · 掉帧 ${counters?.droppedBufferCount ?: 0}"
    } }
    LaunchedEffect(stopAt) { if (stopAt > 0) { delay((stopAt - android.os.SystemClock.elapsedRealtime()).coerceAtLeast(0)); player.pause(); stopAt = 0; notice = "睡眠定时已暂停播放"; interact() } }
    LaunchedEffect(visible, controlsFocusRequest, controlsFocusTarget, windowFocused, panel, inputMode) {
        if (!windowFocused || panel.isNotBlank()) return@LaunchedEffect
        val target = when {
            !visible -> canvasFocus
            controlsFocusTarget == "settings" -> settingsFocus
            else -> settingsShortcuts[controlsFocusTarget] ?: pauseFocus
        }
        if (visible) {
            val playIndex = if (showSeek) 1 else 0
            val settingsIndex = if (showSeek) 3 else 1
            val targetIndex = when (target) {
                pauseFocus -> playIndex
                settingsFocus -> settingsIndex
                else -> settingsIndex + 1 + settingsShortcuts.keys.indexOf(controlsFocusTarget)
            }
            // An off-screen item must be composed before its requester can receive focus.
            if (target == pauseFocus && (controlsRow.firstVisibleItemIndex != 0 || controlsRow.firstVisibleItemScrollOffset != 0)) {
                controlsRow.scrollToItem(0)
                withFrameNanos { }
                if (runCatching { pauseFocus.requestFocus() }.getOrDefault(false)) return@LaunchedEffect
            }
            val layout = controlsRow.layoutInfo
            if (layout.visibleItemsInfo.none { it.index == targetIndex &&
                    it.offset >= layout.viewportStartOffset && it.offset + it.size <= layout.viewportEndOffset }) {
                controlsRow.scrollToItem(targetIndex)
            }
        }
        repeat(8) { withFrameNanos { }; if (runCatching { target.requestFocus() }.getOrDefault(false)) return@LaunchedEffect }
    }
    LaunchedEffect(visible, interaction, playing, panel, preview, switching, error) {
        if (visible && playing && panel.isBlank() && preview == null && !switching && error.isBlank() && hideSeconds > 0) { delay(hideSeconds * 1000L); visible = false }
    }
    LaunchedEffect(notice) { if (notice.isNotBlank() && !switching) { delay(5000); notice = "" } }
    LaunchedEffect(externalStatus) { if (externalStatus.isNotBlank()) interact() }
    LaunchedEffect(media, loadRecommendations != null) {
        recommendationGesture.reset()
        if (panel == "推荐") closeRecommendations()
    }
    LaunchedEffect(visible, panel) { if (!visible || panel.isNotBlank()) recommendationGesture.reset() }
    LaunchedEffect(media.channelId) {
        if (media.channelId.isNotBlank() && loadChannelAvatar != null) {
            try { channelAvatar = tvChannelAvatar(loadChannelAvatar(media.channelId)) }
            catch (e: CancellationException) { throw e } catch (_: Exception) { channelAvatar = "" }
        }
    }
    LaunchedEffect(panel) {
        if (panel == "章节" && current.chapters.isEmpty() && loadChapters != null) {
            try { current = current.copy(chapters = loadChapters()) }
            catch (e: CancellationException) { throw e } catch (_: Exception) { notice = "章节暂时无法获取" }
        }
    }
    BackHandler { goBack() }
    val resize = when (aspect) { "fill" -> AspectRatioFrameLayout.RESIZE_MODE_FILL; "zoom" -> AspectRatioFrameLayout.RESIZE_MODE_ZOOM; else -> AspectRatioFrameLayout.RESIZE_MODE_FIT }
    Box(Modifier.fillMaxSize().background(Color.Black).onPreviewKeyEvent { savingExit }) {
    Box(Modifier.fillMaxWidth().fillMaxHeight(if (panel == "推荐") .45f else 1f).focusRequester(canvasFocus).focusProperties { canFocus = panel.isBlank() }.onPreviewKeyEvent { event ->
        val nativeKey = event.nativeKeyEvent
        if (event.type == KeyEventType.KeyDown && nativeKey.keyCode != android.view.KeyEvent.KEYCODE_DPAD_DOWN) recommendationGesture.reset()
        if (recommendationLoader != null && panel.isBlank() && nativeKey.keyCode == android.view.KeyEvent.KEYCODE_DPAD_DOWN) {
            if (event.type == KeyEventType.KeyDown) when (recommendationGesture.down(nativeKey.repeatCount)) {
                YouTubeRecommendationsDownGesture.Result.ARM -> primaryFocus()
                YouTubeRecommendationsDownGesture.Result.OPEN -> openRecommendations()
                YouTubeRecommendationsDownGesture.Result.IGNORE -> Unit
            } else if (event.type == KeyEventType.KeyUp) recommendationGesture.up()
            true
        }
        else if (wakeKey == nativeKey.keyCode) {
            if (event.type == KeyEventType.KeyDown && nativeKey.repeatCount > 0 && canSeek && event.key in listOf(Key.DirectionLeft, Key.DirectionRight)) {
                val multiplier = if (nativeKey.repeatCount >= 15) 6 else if (nativeKey.repeatCount >= 5) 3 else 1
                preview = playbackSeekTarget(preview ?: player.currentPosition, seekSeconds * 1000L * multiplier * if (event.key == Key.DirectionLeft) -1 else 1, duration)
            }
            if (event.type == KeyEventType.KeyUp) { wakeKey = null; if (preview != null) progressFocus.requestFocus() }
            true
        }
        else if (panel.isNotBlank()) false
        else if (event.key == Key.Back) { if (event.type == KeyEventType.KeyUp) goBack(); true }
        else {
            if (event.type == KeyEventType.KeyDown) interaction++
            when (event.nativeKeyEvent.keyCode) {
                android.view.KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> { if (event.type == KeyEventType.KeyDown) { if (player.playWhenReady) player.pause() else player.play(); primaryFocus() }; true }
                android.view.KeyEvent.KEYCODE_MEDIA_PLAY -> { if (event.type == KeyEventType.KeyDown) { player.play(); primaryFocus() }; true }
                android.view.KeyEvent.KEYCODE_MEDIA_PAUSE -> { if (event.type == KeyEventType.KeyDown) { player.pause(); primaryFocus() }; true }
                android.view.KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> { if (event.type == KeyEventType.KeyDown) seek(seekSeconds * 1000L); true }
                android.view.KeyEvent.KEYCODE_MEDIA_REWIND -> { if (event.type == KeyEventType.KeyDown) seek(-seekSeconds * 1000L); true }
                android.view.KeyEvent.KEYCODE_MEDIA_NEXT, android.view.KeyEvent.KEYCODE_MEDIA_PREVIOUS -> {
                    if (event.type == KeyEventType.KeyDown) { val index = queue.indexOfFirst { it.id == media.videoId }; if (index >= 0) queue.getOrNull(index + if (event.nativeKeyEvent.keyCode == android.view.KeyEvent.KEYCODE_MEDIA_NEXT) 1 else -1)?.let(::chooseQueue) }; true
                }
                else -> if (!visible && event.key in listOf(Key.DirectionLeft, Key.DirectionRight, Key.DirectionUp, Key.DirectionDown, Key.DirectionCenter, Key.Enter)) {
                    if (event.type == KeyEventType.KeyDown) {
                        wakeKey = event.nativeKeyEvent.keyCode
                        when (event.key) {
                            Key.DirectionLeft -> if (canSeek) seek(-seekSeconds * 1000L)
                            Key.DirectionRight -> if (canSeek) seek(seekSeconds * 1000L)
                            else -> Unit
                        }
                        primaryFocus()
                    }; true
                } else false
            }
        }
    }.focusable()) {
        AndroidView(factory = { ctx -> videoPlayerView(ctx, false).apply {
            this.player = player; useController = false; isFocusable = false; isFocusableInTouchMode = false
            descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS; resizeMode = resize
        } }, update = { view -> view.player = player; view.resizeMode = resize; view.keepScreenOn = wantsPlay; view.subtitleView?.apply {
            setFixedTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, subtitleSize.toFloat()); setBottomPaddingFraction(subtitleBottom / 100f)
            setApplyEmbeddedStyles(false)
            setStyle(androidx.media3.ui.CaptionStyleCompat(if (subtitleStyle == "yellow") android.graphics.Color.YELLOW else android.graphics.Color.WHITE,
                if (subtitleStyle == "outline") android.graphics.Color.TRANSPARENT else 0x99000000.toInt(), android.graphics.Color.TRANSPARENT,
                androidx.media3.ui.CaptionStyleCompat.EDGE_TYPE_OUTLINE, android.graphics.Color.BLACK, android.graphics.Typeface.DEFAULT_BOLD))
        } }, modifier = Modifier.fillMaxSize(), onRelease = { it.keepScreenOn = false; it.player = null })
        Box(Modifier.matchParentSize().semantics { contentDescription = "播放画面，轻点显示或隐藏控件" }
            .pointerInput(recommendationGesture) { detectTapGestures { recommendationGesture.reset(); interaction++; visible = !visible } })
        if (savingExit) Text("正在保存播放进度…", Modifier.align(Alignment.BottomCenter).background(Raised).padding(12.dp), color = Ink)
        else PlayerChrome(Modifier.align(Alignment.BottomCenter).fillMaxWidth(), visible && panel != "推荐") {
            val videoSize = player.videoSize
            val videoFormat = player.videoFormat
            val badge = remember(videoSize, videoFormat) { currentVideoBadge(videoSize.width, videoSize.height, videoFormat) }
            PlayerHeading(title, badge, position, duration)
            if (error.isNotBlank()) Text(error, color = Amber)
            if (notice.isNotBlank()) Text(notice, color = Amber)
            if (externalStatus.isNotBlank()) Text(externalStatus, color = Amber)
            if (buffering && wantsPlay) Text("正在缓冲…", color = Muted)
            val frame = preview?.let { current.storyboard?.frame(it) }
            if (frame != null) coil.compose.AsyncImage(coil.request.ImageRequest.Builder(context).data(frame.url).size(1600, 900)
                .transformations(YouTubeStoryboardCrop(frame)).build(), "定位画面预览", imageLoader = images, modifier = Modifier.width(180.dp).height(102.dp), contentScale = ContentScale.Fit)
            PlaybackTimeline(player, position, duration, seekSeconds * 1000L, false, preview, { preview = it }, progressFocus, pauseFocus, ::interact)
            val chapterColor = Amber
            if (canSeek && current.chapters.isNotEmpty()) androidx.compose.foundation.Canvas(Modifier.fillMaxWidth().height(4.dp)) {
                current.chapters.filter { it.position <= duration }.forEach { chapter ->
                    val x = size.width * chapter.position / duration
                    drawLine(chapterColor, androidx.compose.ui.geometry.Offset(x, 0f), androidx.compose.ui.geometry.Offset(x, size.height), 2.dp.toPx())
                }
            }
          Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
            LazyRow(Modifier.weight(1f), state = controlsRow, contentPadding = PaddingValues(8.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                if (showSeek) item { TvAction("快退${seekSeconds}秒", Modifier.focusRequester(rewindFocus).focusProperties { up = progressFocus }, enabled = canSeek, compact = compact, glyph = ActionGlyph.REWIND) { seek(-seekSeconds * 1000L) } }
                item { TvAction(if (wantsPlay) "暂停" else "播放", Modifier.focusRequester(pauseFocus).focusProperties { up = progressFocus }, glyph = if (wantsPlay) ActionGlyph.PAUSE else ActionGlyph.PLAY, compact = compact, primary = true) {
                    if (player.playWhenReady) player.pause() else { if (player.playbackState == Player.STATE_IDLE) player.prepare(); player.play() }; interact()
                } }
                if (showSeek) item { TvAction("快进${seekSeconds}秒", Modifier.focusRequester(forwardFocus).focusProperties { up = progressFocus }, enabled = canSeek, compact = compact, glyph = ActionGlyph.FORWARD) { seek(seekSeconds * 1000L) } }
                item { TvAction("播放设置", Modifier.focusRequester(settingsFocus).focusProperties {
                    up = progressFocus
                }, glyph = ActionGlyph.SETTINGS, compact = compact) { controlsFocusTarget = "settings"; panel = "设置"; interact() } }
                settingsShortcuts.forEach { (label, requester) ->
                    item(key = label) {
                        val glyph = when (label) {
                            "清晰度" -> ActionGlyph.FILM
                            "字幕" -> ActionGlyph.SUBTITLE
                            else -> ActionGlyph.AUDIO
                        }
                        TvAction(label, Modifier.focusRequester(requester).focusProperties { up = progressFocus },
                            compact = compact, glyph = glyph, enabled = !switching) {
                            controlsFocusTarget = label; panel = label; interact()
                        }
                    }
                }
                if (queue.isNotEmpty() && showNext) {
                    val index = queue.indexOfFirst { it.id == media.videoId }
                    item { TvAction("上一个", enabled = !switching && index > 0, compact = compact, glyph = ActionGlyph.PREVIOUS) { queue.getOrNull(index - 1)?.let(::chooseQueue) } }
                    item { TvAction("下一个", enabled = !switching && index >= 0 && index + 1 < queue.size, compact = compact, glyph = ActionGlyph.NEXT) { queue.getOrNull(index + 1)?.let(::chooseQueue) } }
                }
                if (error.isNotBlank()) item { TvAction("重试") { if (refreshPlayback != null) replace("重新解析", loader = refreshPlayback) else { error = ""; player.prepare(); player.play(); interact() } } }
            }
                if (media.channelId.isNotBlank() && onOpenChannel != null) {
                    val shape = androidx.compose.foundation.shape.CircleShape
                    Box(Modifier.size(48.dp).focusRequester(avatarFocus).focusProperties {
                        up = progressFocus

                    }.onFocusChanged { avatarFocused = it.isFocused }
                        .background(Raised, shape).border(if (avatarFocused) 2.dp else 1.dp, if (avatarFocused) FocusOutline else Muted, shape)
                        .clip(shape).semantics(mergeDescendants = true) { contentDescription = "进入${media.channelTitle.ifBlank { "视频博主" }}的频道" }
                        .clickable(role = androidx.compose.ui.semantics.Role.Button) {
                            commitExit(player) { onOpenChannel(media.channelId) }
                        }, contentAlignment = Alignment.Center) {
                        ActionIcon(ActionGlyph.USER, if (avatarFocused) Amber else Ink)
                        if (channelAvatar.isNotBlank()) coil.compose.AsyncImage(channelAvatar, null, imageLoader = images,
                            modifier = Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
                    }
                }
          }
        }
    }
    if (panel == "推荐") {
        if (recommendationLoader != null) YouTubePlayerRecommendations(media.videoId, images,
            load = { requireNotNull(recommendationLoader).invoke() }, close = ::closeRecommendations,
            select = { item -> checkpoint(); player.pause(); closeRecommendations(); recommendationCallback(item) })
    }
    else if (panel == "频道设置") YouTubeModuleSettings(preferences, close = ::closeSettings, channelId = current.channelId, channelTitle = current.channelTitle)
    else if (panel.isNotBlank()) {
        val first = remember(panel) { FocusRequester() }
        val menuBackFocus = remember(panel) { FocusRequester() }
        val queueFocus = remember { mutableMapOf<String, FocusRequester>() }
        var queueAnchor by remember { mutableStateOf("") }
        val queueIds = queue.map { it.id }
        queueFocus.keys.retainAll(queueIds.toSet())
        queueIds.forEach { queueFocus.getOrPut(it) { FocusRequester() } }
        val queueList = remember(panel) { androidx.compose.foundation.lazy.LazyListState() }
        LaunchedEffect(queueIds, queueAnchor) {
            if (panel == "待播队列" && queueAnchor.isNotBlank()) {
                val index = queueIds.indexOf(queueAnchor)
                if (index >= 0) { queueList.scrollToItem(index + 1); withFrameNanos { }; queueFocus[queueAnchor]?.requestFocus() }
                queueAnchor = ""
            }
        }
        val directSettings = panel == controlsFocusTarget && panel in settingsShortcuts
        TvSidePanel(onDismissRequest = ::backSettings, dismissesPanel = panel == "设置" || directSettings) {
            val dialogFocused = LocalWindowInfo.current.isWindowFocused
            val selectedIndex = when (panel) {
                "设置" -> settingsGroups.indexOf(settingsGroup)
                "清晰度" -> options.indexOfFirst { it.id == current.selectedId }
                "音轨" -> current.audioOptions.indexOfFirst { it.id == android.net.Uri.parse(current.audio).lastPathSegment }
                "字幕" -> if (caption == null) 0 else current.captions.indexOfFirst { it.id == caption?.id } + 1
                else -> 0
            }.coerceAtLeast(0)
            LaunchedEffect(panel, dialogFocused) {
                if (dialogFocused) {
                    queueList.scrollToItem(selectedIndex + 1)
                    repeat(8) { withFrameNanos { }; if (runCatching { first.requestFocus() }.getOrDefault(false)) return@LaunchedEffect }
                    runCatching { menuBackFocus.requestFocus() }
                }
            }
            LazyColumn(Modifier.fillMaxSize().background(Raised).padding(24.dp), state = queueList, verticalArrangement = Arrangement.spacedBy(10.dp)) {
                item { Text(if (panel == "设置") "播放设置" else panel, fontSize = 24.sp, color = Amber) }
                when (panel) {
                    "清晰度" -> {
                        if (options.isEmpty()) item { Text("当前来源未提供可切换清晰度", color = Muted) }
                        else if (options.size == 1) item { Text("此视频当前仅提供 ${options.single().label}，暂无其他可切换画质", color = Muted) }
                        for ((index, option) in options.withIndex()) item(key = option.id) {
                            TvAction(option.label, Modifier.fillMaxWidth().then(if (index == selectedIndex) Modifier.focusRequester(first) else Modifier), selected = option.id == current.selectedId, enabled = !switching && (qualityCallback != null || switchCurrentQuality != null)) { select(option) }
                        }
                    }
                    "播放速度" -> for ((index, value) in listOf(.5f, .75f, 1f, 1.25f, 1.5f, 2f).withIndex()) item {
                        TvAction("${value}×", Modifier.fillMaxWidth().then(if (index == 0) Modifier.focusRequester(first) else Modifier), selected = speed == value, glyph = ActionGlyph.SPEED) { speed = value; player.setPlaybackSpeed(value); panel = settingsGroup }
                    }
                    "画面比例" -> for ((index, pair) in listOf("fit" to "完整显示 · 居中", "fill" to "拉伸铺满", "zoom" to "等比放大裁边").withIndex()) item {
                        TvAction(pair.second, Modifier.fillMaxWidth().then(if (index == 0) Modifier.focusRequester(first) else Modifier), selected = aspect == pair.first, glyph = ActionGlyph.ASPECT) { aspect = pair.first; preferences.saveAspect(pair.first); panel = settingsGroup }
                    }
                    "字幕" -> {
                        item { TvAction("关闭字幕", Modifier.fillMaxWidth().then(if (caption == null) Modifier.focusRequester(first) else Modifier), selected = caption == null, enabled = !switching) { replace("字幕", null) { current } } }
                        if (current.captions.isEmpty()) item { Text("此视频未提供可用字幕", color = Muted) }
                        for (track in current.captions) item(key = track.id) {
                            TvAction(track.label, Modifier.fillMaxWidth().then(if (caption?.id == track.id) Modifier.focusRequester(first) else Modifier), selected = caption?.id == track.id, enabled = !switching) { replace("字幕", track) { current } }
                        }
                    }
                    "视频编码" -> {
                        val formats = current.options.filter { it.id == current.selectedId || supportedTvQuality(it, context, preferences) }.distinctBy(::tvFormatPreference)
                        for ((index, option) in formats.withIndex()) item(key = option.id) {
                            TvAction("${option.label} · ${option.codecs.ifBlank { option.mime }}", Modifier.fillMaxWidth().then(if (index == 0) Modifier.focusRequester(first) else Modifier),
                                selected = option.id == current.selectedId, enabled = !switching && (qualityCallback != null || switchCurrentQuality != null)) { select(option) }
                        }
                    }
                    "音轨" -> {
                        if (current.audioOptions.isEmpty()) item { Text("此视频未提供独立音轨", color = Muted) }
                        for ((index, track) in current.audioOptions.withIndex()) item(key = track.id) {
                            TvAction(track.label + if (track.language.isBlank()) "" else " · ${track.language}", Modifier.fillMaxWidth().then(if (index == selectedIndex) Modifier.focusRequester(first) else Modifier),
                                selected = android.net.Uri.parse(current.audio).lastPathSegment == track.id, enabled = !switching && switchAudio != null) {
                                replace("音轨", preserveAudio = false) { requireNotNull(switchAudio)(current, track) }
                            }
                        }
                    }
                    "章节" -> {
                        if (current.chapters.isEmpty()) item { Text("此视频未提供章节", color = Muted) }
                        for ((index, chapter) in current.chapters.withIndex()) item(key = chapter.position) {
                            TvAction("${chapter.position / 60_000}:${(chapter.position / 1000 % 60).toString().padStart(2, '0')} ${chapter.title}",
                                Modifier.fillMaxWidth().then(if (index == 0) Modifier.focusRequester(first) else Modifier), enabled = canSeek) { player.seekTo(chapter.position.coerceAtMost(duration)); closeSettings() }
                        }
                    }
                    "待播队列" -> {
                        for ((index, item) in queue.withIndex()) item(key = item.id) {
                            // Focus can query this row until its lazy composition detaches.
                            val itemFocus = queueFocus.getOrPut(item.id) { FocusRequester() }
                            val editFocus = remember(item.id) { List(3) { FocusRequester() } }
                            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                TvAction(item.title, Modifier.fillMaxWidth().focusRequester(itemFocus).then(if (index == 0) Modifier.focusRequester(first) else Modifier).focusProperties {
                                    if (onQueueChange != null) down = editFocus[if (index > 0) 0 else if (index < queue.lastIndex) 1 else 2]
                                }, selected = item.id == media.videoId) { chooseQueue(item) }
                                if (onQueueChange != null) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    TvAction("上移", Modifier.focusRequester(editFocus[0]).focusProperties { up = itemFocus }, enabled = index > 0, glyph = ActionGlyph.UP, compact = true) { queueAnchor = item.id; onQueueChange(youtubeMoveQueue(queue, item.id, -1)) }
                                    TvAction("下移", Modifier.focusRequester(editFocus[1]).focusProperties { up = itemFocus }, enabled = index < queue.lastIndex, glyph = ActionGlyph.DOWN, compact = true) { queueAnchor = item.id; onQueueChange(youtubeMoveQueue(queue, item.id, 1)) }
                                    TvAction("移除", Modifier.focusRequester(editFocus[2]).focusProperties { up = itemFocus }, glyph = ActionGlyph.DELETE, compact = true) {
                                        queueAnchor = queue.getOrNull(index + 1)?.id ?: queue.getOrNull(index - 1)?.id.orEmpty()
                                        onQueueChange(queue.filterNot { it.id == item.id }); if (queue.size == 1) panel = settingsGroup
                                    }
                                }
                            }
                        }
                        if (onQueueChange != null && queue.isNotEmpty()) item { TvAction("清空待播队列", glyph = ActionGlyph.DELETE, modifier = Modifier.fillMaxWidth()) { onQueueChange(emptyList()); panel = settingsGroup } }
                    }
                    "快进步长" -> for ((index, value) in listOf(5, 10, 15, 30, 60).withIndex()) item {
                        TvAction("${value}秒", Modifier.fillMaxWidth().then(if (index == 0) Modifier.focusRequester(first) else Modifier), selected = seekSeconds == value) { seekSeconds = value; preferences.saveSeekSeconds(value); panel = settingsGroup }
                    }
                    "自动隐藏" -> for ((index, value) in listOf(0, 3, 4, 5, 10).withIndex()) item {
                        TvAction(if (value == 0) "保持显示" else "${value}秒", Modifier.fillMaxWidth().then(if (index == 0) Modifier.focusRequester(first) else Modifier), selected = hideSeconds == value) { hideSeconds = value; preferences.saveHideSeconds(value); panel = settingsGroup }
                    }
                    "字幕大小" -> for ((index, value) in listOf(16, 18, 22, 26, 32, 40).withIndex()) item {
                        TvAction("${value}sp", Modifier.fillMaxWidth().then(if (index == 0) Modifier.focusRequester(first) else Modifier), selected = subtitleSize == value) { subtitleSize = value; preferences.saveSubtitleSize(value); panel = settingsGroup }
                    }
                    "字幕样式" -> for ((index, value) in listOf("standard" to "白字黑底", "yellow" to "黄字黑底", "outline" to "白字描边").withIndex()) item {
                        TvAction(value.second, Modifier.fillMaxWidth().then(if (index == 0) Modifier.focusRequester(first) else Modifier), selected = subtitleStyle == value.first) {
                            subtitleStyle = value.first; preferences.saveSubtitleStyle(value.first); panel = settingsGroup
                        }
                    }
                    "字幕位置" -> for ((index, value) in listOf(8, 18, 28).withIndex()) item {
                        TvAction("距离底部 ${value}%", Modifier.fillMaxWidth().then(if (index == 0) Modifier.focusRequester(first) else Modifier), selected = subtitleBottom == value) {
                            subtitleBottom = value; preferences.saveSubtitleBottom(value); panel = settingsGroup
                        }
                    }
                    "播放器音量" -> for ((index, value) in listOf(0, 25, 50, 75, 100).withIndex()) item {
                        TvAction("$value%", Modifier.fillMaxWidth().then(if (index == 0) Modifier.focusRequester(first) else Modifier), selected = (volume * 100).toInt() == value) {
                            volume = value / 100f; muted = value == 0; player.volume = volume; panel = settingsGroup
                        }
                    }
                    "音高" -> for ((index, value) in listOf(.75f, 1f, 1.25f).withIndex()) item {
                        TvAction("${value}×", Modifier.fillMaxWidth().then(if (index == 0) Modifier.focusRequester(first) else Modifier), selected = pitch == value) {
                            pitch = value; player.playbackParameters = androidx.media3.common.PlaybackParameters(speed, pitch); panel = settingsGroup
                        }
                    }
                    "睡眠定时" -> for ((index, value) in listOf(0, 15, 30, 60, 90).withIndex()) item {
                        TvAction(if (value == 0) "关闭定时" else "${value}分钟后暂停", Modifier.fillMaxWidth().then(if (index == 0) Modifier.focusRequester(first) else Modifier)) {
                            stopAt = if (value == 0) 0 else android.os.SystemClock.elapsedRealtime() + value * 60_000L; panel = settingsGroup
                        }
                    }
                    "队列播放模式" -> for ((index, pair) in listOf("next" to "顺序播放，到末尾停止", "loop" to "列表循环", "reverse" to "倒序播放", "random" to "随机播放", "exit" to "播完返回列表").withIndex()) item {
                        TvAction(pair.second, Modifier.fillMaxWidth().then(if (index == 0) Modifier.focusRequester(first) else Modifier), selected = queueMode == pair.first) {
                            queueMode = pair.first; autoNext = true; preferences.saveQueueMode(pair.first); preferences.saveAutoNext(true); panel = settingsGroup
                        }
                    }
                    "视频信息" -> item { Text(current.description.ifBlank { "此视频未提供简介" }, color = Ink) }
                    "技术统计" -> item { Text(stats.ifBlank { "正在读取播放器信息…" }, color = Ink) }
                    "设置" -> {
                        for (group in settingsGroups) item(key = group) {
                            TvAction(group, Modifier.fillMaxWidth().then(if (group == settingsGroup) Modifier.focusRequester(first) else Modifier), glyph = ActionGlyph.SETTINGS) { settingsGroup = group; panel = group }
                        }
                    }
                    else -> {
                        if (panel == "画面与画质") {
                        item { TvAction("清晰度：$qualityLabel", Modifier.fillMaxWidth().focusRequester(first), glyph = ActionGlyph.FILM) { panel = "清晰度" } }
                        item { TvAction("画面比例：${when (aspect) { "fill" -> "铺满"; "zoom" -> "放大裁边"; else -> "居中完整显示" }}", Modifier.fillMaxWidth(), glyph = ActionGlyph.ASPECT) { panel = "画面比例" } }
                        item { TvAction("视频编码与格式", Modifier.fillMaxWidth(), enabled = current.options.isNotEmpty()) { panel = "视频编码" } }
                        }
                        if (panel == "声音与速度") {
                        item { TvAction("播放速度：${speed}×（本次）", Modifier.fillMaxWidth().focusRequester(first), glyph = ActionGlyph.SPEED) { panel = "播放速度" } }
                        item { TvAction(if (muted) "播放器静音：开启" else "播放器静音：关闭", Modifier.fillMaxWidth(), glyph = ActionGlyph.VOLUME) { muted = !muted; player.volume = if (muted) 0f else volume.takeIf { it > 0 } ?: 1f } }
                        item { TvAction("音轨：${current.audioOptions.firstOrNull { it.id == android.net.Uri.parse(current.audio).lastPathSegment }?.label ?: "默认"}", Modifier.fillMaxWidth()) { panel = "音轨" } }
                        item { TvAction("播放器音量", Modifier.fillMaxWidth(), glyph = ActionGlyph.VOLUME) { panel = "播放器音量" } }
                        item { TvAction("音高", Modifier.fillMaxWidth(), glyph = ActionGlyph.AUDIO) { panel = "音高" } }
                        }
                        if (panel == "字幕设置") {
                        item { TvAction("字幕：${caption?.label ?: "关闭"}", Modifier.fillMaxWidth().focusRequester(first)) { panel = "字幕" } }
                        item { TvAction("字幕大小：${subtitleSize}sp", Modifier.fillMaxWidth()) { panel = "字幕大小" } }
                        item { TvAction("字幕样式", Modifier.fillMaxWidth(), glyph = ActionGlyph.SUBTITLE) { panel = "字幕样式" } }
                        item { TvAction("字幕位置", Modifier.fillMaxWidth(), glyph = ActionGlyph.SUBTITLE) { panel = "字幕位置" } }
                        }
                        if (panel == "内容与队列") {
                        item { TvAction(if (repeat) "单个视频循环：开启" else "单个视频循环：关闭", Modifier.fillMaxWidth().focusRequester(first), glyph = ActionGlyph.REPEAT) { repeat = !repeat; player.repeatMode = if (repeat) Player.REPEAT_MODE_ONE else Player.REPEAT_MODE_OFF; preferences.saveRepeatVideo(repeat) } }
                        item { TvAction("章节（${current.chapters.size}）", Modifier.fillMaxWidth()) { panel = "章节" } }
                        item { TvAction("待播队列（${queue.size}）", Modifier.fillMaxWidth(), enabled = queue.isNotEmpty()) { panel = "待播队列" } }
                        item { TvAction("自动下一视频：${if (autoNext) "开启" else "关闭"}", Modifier.fillMaxWidth()) { autoNext = !autoNext; preferences.saveAutoNext(autoNext) } }
                        if (onQueueChange != null) item { TvAction("播放后保留队列项目：${if (keepPlayed) "开启" else "关闭"}", Modifier.fillMaxWidth()) { keepPlayed = !keepPlayed; preferences.saveKeepPlayed(keepPlayed) } }
                        item { TvAction("队列播放模式", Modifier.fillMaxWidth(), glyph = ActionGlyph.EPISODES) { panel = "队列播放模式" } }
                        }
                        if (panel == "控制与诊断") {
                        item { TvAction("快进步长：${seekSeconds}秒", Modifier.fillMaxWidth().focusRequester(first)) { panel = "快进步长" } }
                        item { TvAction("自动隐藏：${if (hideSeconds == 0) "关闭" else "${hideSeconds}秒"}", Modifier.fillMaxWidth()) { panel = "自动隐藏" } }
                        item { TvAction("睡眠定时：${if (stopAt == 0L) "关闭" else "剩余${((stopAt - android.os.SystemClock.elapsedRealtime()).coerceAtLeast(0) + 59_999) / 60_000}分钟"}", Modifier.fillMaxWidth()) { panel = "睡眠定时" } }
                        item { TvAction("视频信息", Modifier.fillMaxWidth()) { panel = "视频信息" } }
                        item { TvAction("技术统计", Modifier.fillMaxWidth()) { panel = "技术统计" } }
                        item { TvAction("重新解析播放地址", Modifier.fillMaxWidth(), enabled = refreshPlayback != null && !switching) { replace("重新解析", loader = requireNotNull(refreshPlayback)) } }
                        item { TvAction("控制条：${if (compact) "紧凑图标" else "图标与文字"}", Modifier.fillMaxWidth()) { compact = !compact; preferences.saveCompactControls(compact) } }
                        if (current.channelId.isNotBlank()) item { TvAction("本频道播放设置", Modifier.fillMaxWidth(), glyph = ActionGlyph.SETTINGS) { panel = "频道设置" } }
                        }
                    }
                }
                item { TvAction(if (panel == "设置") "关闭设置" else if (directSettings) "关闭$panel" else if (panel in settingsGroups) "返回设置分类" else "返回$settingsGroup", Modifier.fillMaxWidth().focusRequester(menuBackFocus).then(if ((panel == "清晰度" && options.isEmpty()) || (panel == "音轨" && current.audioOptions.isEmpty()) || (panel == "章节" && current.chapters.isEmpty()) || (panel == "待播队列" && queue.isEmpty()) || panel in listOf("视频信息", "技术统计")) Modifier.focusRequester(first) else Modifier)) {
                    backSettings()
                } }
            }
        }
    }
    }
}
