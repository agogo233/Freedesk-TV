package com.freedesk.tv

import android.os.Bundle
import android.os.Trace
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionResult
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.drop
import org.json.JSONObject

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class PlaybackService : MediaSessionService() {
    private var session: MediaSession? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val playbackPreferences by lazy { PlaybackPreferences(this) }
    // Drain final checkpoints independently of the UI/player cancellation below.
    private val persistenceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val persistenceJobs = mutableListOf<Job>()
    private lateinit var store: LibraryStore
    private data class MusicCheckpoint(val state: MusicSessionState, val savedAt: Long)
    private val snapshots = Channel<MusicCheckpoint>(Channel.CONFLATED)
    private val positionWriteSignal = Channel<Unit>(Channel.CONFLATED)
    private val pendingPositionWrites = ArrayDeque<PositionWrite>()
    private var videoExitQueued = false
    private var restoring = false
    private var changed = false
    private var savedMusic: MusicSessionState? = null
    private val musicReady = CompletableDeferred<Unit>()
    private var domain = ""
    private val playbackDescriptions = android.util.LruCache<String, Media>(2)
    private lateinit var musicPlayer: MusicPlayer
    private lateinit var equalizer: MusicEqualizer
    private var liveRequest = ""
    private val liveWindowRecoveries = mutableSetOf<String>()
    private var liveRouting: LiveRouting? = null
    private var liveRecovery: Job? = null
    private val resolvedPlayback = android.util.LruCache<String, ResolvedPlayback>(64)
    private val resolvedPlaybackByUrl = android.util.LruCache<String, ResolvedPlayback>(64)
    private val preparedSourceHeaders = android.util.LruCache<String, Map<String, String>>(64)
    private val cachedSources = android.util.LruCache<String, Source>(64)
    private data class PrefetchedResolve(val result: ResolvedPlayback, val digest: String, val at: Long)
    private val prefetchedPlayback = android.util.LruCache<String, PrefetchedResolve>(16)
    // 近期已成功解析的点播结果（3 分钟有效），避免退出或切回同一集时反复重走 4K 网盘 playerContent 解析。
    private val recentResolvedPlayback = android.util.LruCache<String, PrefetchedResolve>(32)
    private val inFlightPrefetch = java.util.concurrent.ConcurrentHashMap<String, CompletableDeferred<ResolvedPlayback?>>()
    private val vodAutoReconnectAttempts = java.util.concurrent.ConcurrentHashMap<String, Int>()
    private val vodFailedPlaybackLines = java.util.concurrent.ConcurrentHashMap<String, MutableSet<String>>()
    private val qualityCandidateIndices = java.util.concurrent.ConcurrentHashMap<String, Int>()
    private val leaseFailureCounts = java.util.concurrent.ConcurrentHashMap<String, Int>()
    private var vodRecoveryJob: Job? = null
    private val dvP7CircuitBrokenMediaIds = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private val dvP7RetriedToP8MediaIds = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private var dvFirstFrameWatchJob: Job? = null
    private var reloadDvAtCurrentPos: ((String) -> Unit)? = null
    private val loadTiming = PlaybackLoadTiming()
    private data class LeaseOwner(val source: Source, val created: Long, @Volatile var used: Boolean = false, @Volatile var retiredAt: Long = 0L)
    private val runtimeLeases = java.util.concurrent.ConcurrentHashMap<String, LeaseOwner>()
    private var pendingNext = ""
    private var nextJob: Job? = null
    private var failedNext = ""
    private var withoutNext = ""

    private fun queueNextEpisode(player: Player) {
        if (player.playbackState != Player.STATE_READY || player.mediaItemCount != 1 ||
            !playbackPreferences[PlaybackPreferences.autoNext]) return
        val item = player.currentMediaItem ?: return
        val id = item.mediaId
        if (id == failedNext || id == pendingNext || id == withoutNext) return
        if (pendingMediaChange?.let { change -> change.expected?.any { it.first == id } != true } == true) return
        val extras = item.mediaMetadata.extras ?: return
        val payload = extras.getString("media") ?: return
        val current = originalEpisode(item)
        val lineName = extras.getString("line")
        nextJob?.cancel()
        pendingNext = id
        nextJob = scope.launch {
            try {
                val prepared = withContext(Dispatchers.Default) {
                    val media = runCatching { readPlaybackMedia(payload) }.getOrNull() ?: return@withContext null
                    val line = media.lines.firstOrNull { it.name == lineName && current in it.episodes } ?: return@withContext null
                    val episode = followingEpisode(line, current) ?: return@withContext null
                    media to buildPlaybackItem(media, episode, line.name, payload)
                }
                if (prepared == null) { withoutNext = id; return@launch }
                val (media, next) = prepared
                val resolved = resolveItem(next, media)
                if (player.currentMediaItem?.mediaId == id && player.mediaItemCount == 1 &&
                    playbackPreferences[PlaybackPreferences.autoNext]) player.addMediaItem(resolved)
            } catch (failure: Exception) {
                if (failure is CancellationException && failure !is TimeoutCancellationException) throw failure
                currentCoroutineContext().ensureActive()
                if (player.currentMediaItem?.mediaId == id) {
                    failedNext = id
                    player.replaceMediaItem(player.currentMediaItemIndex, nextFailureNotice(player.currentMediaItem!!))
                }
            } finally {
                if (nextJob === currentCoroutineContext().job) { pendingNext = ""; nextJob = null }
            }
        }
    }

    private class MediaChange {
        var expected: List<Pair<String, String>>? = null
        var acknowledgementQueued = false
        val applied = CompletableDeferred<Unit>()
    }
    private var pendingMediaChange: MediaChange? = null
    private var pendingMediaJob: Job? = null
    private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private sealed interface PositionWrite
    private data class PositionCheckpoint(
        val payload: String,
        val episode: Episode,
        val line: String,
        val position: Long,
        val duration: Long,
        val itemId: String,
        val isPlaying: Boolean,
        val savedAt: Long,
    ) : PositionWrite {
        fun isSameEpisode(other: PositionCheckpoint) = episode == other.episode && line == other.line && payload == other.payload

        fun isSameState(other: PositionCheckpoint, live: Boolean) = itemId == other.itemId &&
            (live || position.coerceAtLeast(0) == other.position.coerceAtLeast(0)) &&
            duration.coerceAtLeast(0) == other.duration.coerceAtLeast(0) && isPlaying == other.isPlaying && isSameEpisode(other)
    }
    private data class SavedVideoCheckpoint(val value: PositionCheckpoint, val snapshot: PlaybackRestoreSnapshot,
        val historyRevision: Long, val sourceRevision: Long)
    private data class StopVideo(val checkpoint: PositionCheckpoint?, val stoppedAt: Long) : PositionWrite

    private fun queuePositionWrite(write: PositionWrite) {
        synchronized(pendingPositionWrites) {
            val previous = pendingPositionWrites.lastOrNull() as? PositionCheckpoint
            val latest = when (write) {
                is PositionCheckpoint -> write
                is StopVideo -> write.checkpoint
            }
            if (previous != null && latest != null && previous.isSameEpisode(latest)) pendingPositionWrites.removeLast()
            pendingPositionWrites.addLast(write)
        }
        positionWriteSignal.trySend(Unit)
    }

    private fun readPlaybackMedia(payload: String): Media = playbackDescriptions.get(payload) ?: run {
        Trace.beginSection("PlaybackService.decodeDescription")
        try { Media.from(JSONObject(payload)).also { playbackDescriptions.put(payload, it) } }
        finally { Trace.endSection() }
    }

    private fun restoreSnapshot(write: PositionCheckpoint, media: Media, saved: SavedVideoCheckpoint?): PlaybackRestoreSnapshot? {
        if (saved != null && saved.value.isSameEpisode(write)) {
            val position = if (media.domain == "live") 0L else write.position.coerceAtLeast(0)
            return saved.snapshot.copy(position = position, savedAt = write.savedAt)
        }
        Trace.beginSection("PlaybackService.checkpointEpisodeIndex")
        return try { PlaybackRestoreSnapshot.from(media, write.episode, write.line, write.position, savedAt = write.savedAt) }
        finally { Trace.endSection() }
    }
    private suspend fun awaitNativeMediaChange() = withTimeout(32_000) {
        while (true) { val change = pendingMediaChange ?: break; change.applied.await() }
    }

    private suspend fun resolveItem(item: MediaItem, prefetchedMedia: Media? = null, forceFreshResolve: Boolean = false): MediaItem = withContext(Dispatchers.IO) {
        val startedAt = android.os.SystemClock.elapsedRealtime()
        if (prefetchedMedia == null) {
            loadTiming.start(item.mediaId)
            loadTiming.resolved(item.mediaId, 0, false)
        }
        val extras = item.mediaMetadata.extras ?: return@withContext item
        val media = prefetchedMedia ?: extras.getString("media")?.let(::readPlaybackMedia) ?: return@withContext item
        val source = store.source(media.sourceId)?.also { cachedSources.put(it.id, it) }
        if (extras.containsKey("liveAutoSelect")) require(source?.kind == -1 && source.enabled) { "直播来源已变化，请重新选择" }
        if (source == null) return@withContext item
        if (media.domain == "live" && source.kind == -1) {
            require(source.enabled) { "直播来源已停用，请重新选择" }
            val revision = store.activeRevision(source.origin)
            val bound = if (extras.getBoolean("liveAutoSelect")) withContext(Dispatchers.Main.immediate) {
                liveRouting?.initial(item, media, source, revision) ?: LiveRouting.bind(item, source.configDigest, revision)
            } else LiveRouting.bind(item, source.configDigest, revision)
            val targetUrl = bound.localConfiguration?.uri?.toString().orEmpty()
            if (targetUrl.isNotBlank()) {
                val baseHeaders = SourceHttpRedirects.playbackHeaders(source, targetUrl)
                val entryHeaders = LiveCatchupAndProtocol.entryHeadersFor(targetUrl)
                preparedSourceHeaders.put(bound.mediaId, baseHeaders + entryHeaders)
                HostHttp.prefetchDns(targetUrl)
            }
            return@withContext bound
        }
        if (source.kind !in setOf(3, 4)) {
            val targetUrl = item.localConfiguration?.uri?.toString().orEmpty()
            preparedSourceHeaders.put(item.mediaId, SourceHttpRedirects.playbackHeaders(source, targetUrl))
            HostHttp.prefetchDns(targetUrl)
            return@withContext item
        }
        val episode = originalEpisode(item)
        val lineName = extras.getString("line").orEmpty()
        var effectiveEpisode = episode
        var effectiveLine = lineName
        var fallbackNotice = ""
        val prefetchKey = stableId(source.id, source.configDigest, lineName, episode.url)
        if (forceFreshResolve) {
            prefetchedPlayback.remove(prefetchKey)
            recentResolvedPlayback.remove(prefetchKey)
        }
        val nowMs = android.os.SystemClock.elapsedRealtime()
        val cachedPrefetch = if (forceFreshResolve) null else {
            prefetchedPlayback.remove(prefetchKey)?.takeIf {
                it.digest == source.configDigest && nowMs - it.at in 0..60_000L
            } ?: recentResolvedPlayback.get(prefetchKey)?.takeIf { entry ->
                entry.digest == source.configDigest &&
                    nowMs - entry.at in 0..180_000L &&
                    (entry.result.lease.isBlank() || runtimeLeases.containsKey(entry.result.lease))
            } ?: inFlightPrefetch[prefetchKey]?.let { inflight ->
                runCatching { withTimeoutOrNull(8_000) { inflight.await() } }.getOrNull()?.let {
                    prefetchedPlayback.remove(prefetchKey)
                    PrefetchedResolve(it, source.configDigest, android.os.SystemClock.elapsedRealtime())
                }
            }
        }
        loadTiming.start(item.mediaId, true)
        val repo = CatalogRepository(this@PlaybackService)
        val result = cachedPrefetch?.result ?: run {
            val primaryAttempt = runCatching {
                withTimeout(32_000) { repo.resolve(source, episode, lineName) }
            }
            primaryAttempt.getOrElse { primaryFailure ->
                if (primaryFailure is CancellationException && primaryFailure !is TimeoutCancellationException) throw primaryFailure
                val msg = primaryFailure.message.orEmpty()
                val blockedByPolicy = msg.contains("尚未批准") || msg.contains("已停用") || msg.contains("已变化") || msg.contains("默认解析器已变化")
                val fallbacks = if (!blockedByPolicy && media.domain == "vod") {
                    prioritizeVodFallbackLines(media, lineName, episode, maxCandidates = 4)
                } else emptyList()
                var recovered: ResolvedPlayback? = null
                val fallbackDeadline = android.os.SystemClock.elapsedRealtime() + if (panCloudFamily(lineName, episode.url).isNotBlank()) 16_000L else 26_000L
                for ((altLine, altEpisode) in fallbacks) {
                    ensureActive()
                    val remaining = fallbackDeadline - android.os.SystemClock.elapsedRealtime()
                    if (remaining < 3_000L) break
                    val altResult = runCatching {
                        withTimeout(minOf(8_000L, remaining)) { repo.resolve(source, altEpisode, altLine) }
                    }.onFailure { err ->
                        if (err is CancellationException && err !is TimeoutCancellationException) throw err
                    }.getOrNull()
                    if (altResult != null) {
                        android.util.Log.i("FreedeskParser", "vod line auto-fallback ok from=$lineName to=$altLine")
                        effectiveLine = altLine
                        effectiveEpisode = altEpisode
                        fallbackNotice = "原线路不可用，已自动切换至「$altLine」线路"
                        recovered = altResult
                        break
                    }
                }
                val mapped = sourcePlaybackFailure(source, primaryFailure as? Exception ?: IllegalStateException(msg))
                val safeReason = msg.take(80).replace(Regex("[A-Za-z][A-Za-z0-9+.-]*://\\S+"), "<url>")
                android.util.Log.w("FreedeskPlayback", "resolve fail kind=${source.kind} line=$lineName stage=${mapped.stage} cause=${primaryFailure.javaClass.simpleName} reason=$safeReason msg=${mapped.message}")
                recovered ?: throw mapped
            }
        }
        ensureActive()
        require(store.source(source.id)?.copy(health = "", checkedAt = 0) == source.copy(health = "", checkedAt = 0)) { "来源配置已变化，请重新选择" }
        val resolvedAt = android.os.SystemClock.elapsedRealtime()
        loadTiming.resolved(item.mediaId, resolvedAt - startedAt, true)
        val parsedUri = runCatching { java.net.URI(result.url) }.getOrNull()
        android.util.Log.i("FreedeskPlayback", "resolve ok src=${source.name.take(20)} line=$effectiveLine ms=${resolvedAt - startedAt} prefetched=${cachedPrefetch != null} scheme=${parsedUri?.scheme.orEmpty()} host=${parsedUri?.host.orEmpty()} port=${parsedUri?.port ?: -1} lease=${result.lease.isNotBlank()} hdrs=${result.headers.keys.joinToString(",")}")
        resolvedPlayback.put(item.mediaId, result)
        qualityCandidateIndices.remove(item.mediaId)
        if (result.url.isNotBlank()) resolvedPlaybackByUrl.put(result.url, result)
        val effectiveCacheKey = stableId(source.id, source.configDigest, effectiveLine, effectiveEpisode.url)
        recentResolvedPlayback.put(effectiveCacheKey, PrefetchedResolve(result, source.configDigest, resolvedAt))
        preparedSourceHeaders.put(item.mediaId, SourceHttpRedirects.playbackHeaders(source, result.url))
        HostHttp.prefetchDns(result.url)
        if (result.lease.isNotBlank()) {
            runtimeLeases.compute(result.lease) { _, prev ->
                if (prev != null) prev.apply { retiredAt = 0L } else LeaseOwner(source, resolvedAt)
            }
        }
        item.buildUpon().setUri(result.url).setMimeType(result.mime.takeIf { it.isNotBlank() })
            .setMediaMetadata(item.mediaMetadata.buildUpon().setExtras(Bundle(extras).apply {
                putString("episodeUrl", effectiveEpisode.url)
                putString("episode", effectiveEpisode.name)
                putString("line", effectiveLine)
                if (result.danmakuUrl.isNotBlank()) putString("danmakuUrl", result.danmakuUrl)
                if (fallbackNotice.isNotBlank()) putString("nextNotice", fallbackNotice)
            }).build()).build()
    }

    override fun onCreate() {
        super.onCreate()
        store = (application as FreedeskApplication).library
        ParserHealthMemory.attachStoreAsync(java.io.File(cacheDir, "parser-health-v1.json"))
        val sourceFactory = DefaultMediaSourceFactory(this)
        val perSourceFactory = object : androidx.media3.exoplayer.source.MediaSource.Factory by sourceFactory {
            override fun createMediaSource(mediaItem: MediaItem): androidx.media3.exoplayer.source.MediaSource {
                val media = mediaItem.mediaMetadata.extras?.getString("media")?.let { runCatching { readPlaybackMedia(it) }.getOrNull() }
                val musicPath = media?.locationPath?.takeIf(String::isNotBlank) ?: media?.remoteId?.takeIf { media.sourceId !in setOf("nas", "webdav") }
                val rawTargetUrl = mediaItem.localConfiguration?.uri?.toString().orEmpty()
                val prefs = PlaybackPreferences(this@PlaybackService)
                val targetUrl = if (LiveCatchupAndProtocol.isMulticastUrl(rawTargetUrl)) {
                    LiveCatchupAndProtocol.rewriteMulticastWithUdpxy(rawTargetUrl, prefs[PlaybackPreferences.udpxyUrl])
                } else rawTargetUrl
                val rewrittenItem = if (targetUrl != rawTargetUrl && targetUrl.isNotBlank()) {
                    mediaItem.buildUpon().setUri(targetUrl).build()
                } else mediaItem
                val isLiveDomain = media?.domain == "live"
                val sourceHeaders = preparedSourceHeaders.get(mediaItem.mediaId)
                    ?: SourceHttpRedirects.playbackHeaders(media?.takeIf { it.sourceId != "local" }?.let { cachedSources.get(it.sourceId) }, targetUrl)
                val entryHeaders = LiveCatchupAndProtocol.entryHeadersFor(targetUrl)
                val resolvedEntry = resolvedPlayback.get(mediaItem.mediaId) ?: resolvedPlaybackByUrl.get(targetUrl)
                val headers = sourceHeaders.entries.associate { it.key.lowercase() to it.value } +
                    entryHeaders.entries.associate { it.key.lowercase() to it.value } +
                    resolvedEntry?.headers.orEmpty().entries.associate { it.key.lowercase() to it.value }
                if (LiveCatchupAndProtocol.isRtspUrl(targetUrl)) {
                    val rtspFactory = androidx.media3.exoplayer.rtsp.RtspMediaSource.Factory()
                        .setForceUseRtpTcp(true)
                        .setTimeoutMs(5_000L)
                    headers["user-agent"]?.takeIf { it.isNotBlank() }?.let { rtspFactory.setUserAgent(it) }
                    return rtspFactory.createMediaSource(rewrittenItem)
                }
                val http = if (isLiveDomain) {
                    HostHttp.livePlaybackFactory(headers)
                } else {
                    HostHttp.playbackFactory(targetUrl, headers)
                }
                val episodeName = mediaItem.mediaMetadata.extras?.getString("episode").orEmpty()
                val episodeUrl = mediaItem.mediaMetadata.extras?.getString("episodeUrl").orEmpty()
                val isoTarget = IsoBlurayHint.looksLikeIso(episodeName, episodeUrl, targetUrl, media?.title.orEmpty())
                val useMultiThreadRange = !isoTarget && !isLiveDomain && media?.domain != "music" &&
                    prefs[PlaybackPreferences.multiThreadRange] && SegmentedRangeDataSource.isEligibleUrl(targetUrl)
                SegmentedRangeTelemetry.reset()
                M3u8AdFilterTelemetry.resetForMedia()
                val effectiveHttpFactory: DataSource.Factory = when {
                    LiveCatchupAndProtocol.isRtmpUrl(targetUrl) -> androidx.media3.datasource.rtmp.RtmpDataSource.Factory()
                    useMultiThreadRange -> SegmentedRangeDataSource.Factory(
                        client = HostHttp.playbackClient(targetUrl),
                        defaultHeaders = HostHttp.canonicalMediaHeaders(headers),
                        fallbackFactory = http,
                        threadCount = 4,
                    )
                    else -> http
                }
                val rawUpstreamFactory: () -> DataSource = {
                    RoutingDataSource(
                        DefaultDataSource.Factory(this@PlaybackService, effectiveHttpFactory).createDataSource(),
                        SmbDataSource(this@PlaybackService, media?.sourceId ?: "nas", musicPath),
                        WebDavDataSource(this@PlaybackService, media?.sourceId ?: "webdav", musicPath),
                    )
                }
                val dataSourceFactory = DataSource.Factory {
                    if (isoTarget) {
                        IsoBlurayDataSource(
                            upstreamFactory = rawUpstreamFactory,
                            cacheKey = stableId(mediaItem.mediaId, targetUrl, episodeName),
                            enabled = true,
                        )
                    } else rawUpstreamFactory()
                }
                val m2tsTarget = BlurayTsAudioUtil.looksLikeM2ts(episodeName, episodeUrl, targetUrl, media?.title.orEmpty())
                val tsFlags = androidx.media3.extractor.ts.DefaultTsPayloadReaderFactory.FLAG_ENABLE_HDMV_DTS_AUDIO_STREAMS or
                    androidx.media3.extractor.ts.DefaultTsPayloadReaderFactory.FLAG_ALLOW_NON_IDR_KEYFRAMES or
                    androidx.media3.extractor.ts.DefaultTsPayloadReaderFactory.FLAG_DETECT_ACCESS_UNITS
                val isMusicDomain = media?.domain == "music"
                val dvConfigProvider: (() -> DolbyVisionInterceptConfig)? = if (!isMusicDomain) {
                    val dvMediaId = mediaItem.mediaId
                    DvRuntimeTracker.reset(dvMediaId)
                    DvDynamicL1Bus.queue.clear()
                    val caps = queryDolbyVisionDeviceCaps(this@PlaybackService)
                    val p7Mode = DolbyVisionP7Mode.fromKey(prefs[PlaybackPreferences.dolbyVisionP7Mode])
                    val removeL5 = prefs[PlaybackPreferences.dolbyVisionRemoveL5]
                    val hdrMode = HdrColorMode.fromKey(prefs[PlaybackPreferences.hdrColorMode])
                    val hwHdrToSdr = isCurrentDeviceHardwareHdrToSdr()
                    val route = decideDolbyVisionP7Route(
                        caps = caps,
                        userP7Mode = p7Mode,
                        userHdrColorMode = hdrMode,
                        nativeRpuAvailable = DoviRpuEngine.isNativeAvailable,
                        isCircuitBroken = dvMediaId in dvP7CircuitBrokenMediaIds,
                        preferConvertAfterP7Retry = dvMediaId in dvP7RetriedToP8MediaIds,
                        hasHardwareHdrToSdr = hwHdrToSdr,
                    )
                    val snoopL1 = hdrMode == HdrColorMode.FORCE_SDR ||
                        (!hwHdrToSdr && !caps.displaySupportsDv && !caps.displaySupportsHdr10 && hdrMode != HdrColorMode.PASSTHROUGH)
                    val cfg = DolbyVisionInterceptConfig(
                        mediaId = dvMediaId,
                        route = route,
                        removeL5 = removeL5,
                        snoopL1ForSingleLayer = snoopL1,
                        backend = DoviRpuEngine,
                        l1Queue = DvDynamicL1Bus.queue,
                        onCircuitBreak = { reason ->
                            if (dvMediaId.isNotBlank() && dvP7CircuitBrokenMediaIds.add(dvMediaId)) {
                                scope.launch {
                                    reloadDvAtCurrentPos?.invoke("双层杜比异常（$reason），已自动切至 4K HDR10 基础层播放")
                                }
                            }
                        },
                    )
                    ({ cfg })
                } else null
                val extractorsFactory = if (isoTarget || m2tsTarget) {
                    buildBlurayExtractorsFactory(dvConfigProvider)
                } else {
                    val base = androidx.media3.extractor.DefaultExtractorsFactory().apply {
                        setTsExtractorFlags(tsFlags)
                        setTsExtractorTimestampSearchBytes(2 * 1024 * 1024)
                    }
                    if (dvConfigProvider != null) DolbyVisionExtractorsFactory(base, dvConfigProvider) else base
                }
                val effectiveItem = when {
                    isoTarget -> rewrittenItem.buildUpon().setMimeType(androidx.media3.common.MimeTypes.VIDEO_MP2T).build()
                    isLiveDomain -> rewrittenItem.buildUpon()
                        .setLiveConfiguration(
                            MediaItem.LiveConfiguration.Builder()
                                .setMinPlaybackSpeed(0.97f)
                                .setMaxPlaybackSpeed(1.05f)
                                .build()
                        ).build()
                    else -> rewrittenItem
                }
                if (isLiveDomain && (targetUrl.substringBefore('?').endsWith(".m3u8", true) ||
                        effectiveItem.localConfiguration?.mimeType == androidx.media3.common.MimeTypes.APPLICATION_M3U8)
                ) {
                    return androidx.media3.exoplayer.hls.HlsMediaSource.Factory(dataSourceFactory)
                        .setExtractorFactory(androidx.media3.exoplayer.hls.DefaultHlsExtractorFactory(tsFlags, true))
                        .setAllowChunklessPreparation(true)
                        .setLoadErrorHandlingPolicy(loadErrorPolicy(true))
                        .createMediaSource(effectiveItem)
                }
                val factory = DefaultMediaSourceFactory(dataSourceFactory, extractorsFactory)
                    .setLoadErrorHandlingPolicy(loadErrorPolicy(isLiveDomain))
                return factory.createMediaSource(effectiveItem)
            }
        }
        val selector = androidx.media3.exoplayer.trackselection.DefaultTrackSelector(this)
        selector.parameters = selector.buildUponParameters().setExceedRendererCapabilitiesIfNecessary(false).build()
        // 按用户所选缓冲档位构建缓冲策略，同时压低首帧起播阈值（400~450ms 秒出帧），让直播换台与 4K 点播均更快出画。
        val bufferPreset = PlaybackPreferences(this)[PlaybackPreferences.bufferPreset]
        val (minBufMs, maxBufMs, playBufMs, rebufMs, targetBytes) = when (bufferPreset) {
            "FAST" -> listOf(8_000, 18_000, 350, 900, 32 * 1024 * 1024)
            "LARGE" -> listOf(25_000, 60_000, 1_500, 3_000, 128 * 1024 * 1024)
            else -> listOf(15_000, 30_000, 450, 1_200, 64 * 1024 * 1024)
        }
        val loadControl = androidx.media3.exoplayer.DefaultLoadControl.Builder()
            .setBufferDurationsMs(minBufMs, maxBufMs, playBufMs, rebufMs)
            .setTargetBufferBytes(targetBytes)
            .setPrioritizeTimeOverSizeThresholds(false)
            .build()
        val initPrefs = PlaybackPreferences(this)
        AudioSyncController.setOffsetMs(initPrefs[PlaybackPreferences.audioOffsetMs])
        val decoderMode = initPrefs[PlaybackPreferences.audioDecoderMode]
        val extensionMode = if (decoderMode == "FFMPEG_PREFER") {
            androidx.media3.exoplayer.DefaultRenderersFactory.EXTENSION_RENDERER_MODE_PREFER
        } else {
            androidx.media3.exoplayer.DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON
        }
        val renderersFactory = object : androidx.media3.exoplayer.DefaultRenderersFactory(this) {
            override fun buildVideoRenderers(
                context: android.content.Context,
                extensionRendererMode: Int,
                mediaCodecSelector: androidx.media3.exoplayer.mediacodec.MediaCodecSelector,
                enableDecoderFallback: Boolean,
                eventHandler: android.os.Handler,
                eventListener: androidx.media3.exoplayer.video.VideoRendererEventListener,
                allowedVideoJoiningTimeMs: Long,
                out: java.util.ArrayList<androidx.media3.exoplayer.Renderer>,
            ) {
                out.add(
                    HdrAwareVideoRenderer(
                        context,
                        codecAdapterFactory,
                        mediaCodecSelector,
                        allowedVideoJoiningTimeMs,
                        enableDecoderFallback,
                        eventHandler,
                        eventListener,
                        MAX_DROPPED_VIDEO_FRAME_COUNT_TO_NOTIFY,
                    ),
                )
                // 硬件解码器首位优先；追加 FFmpeg 视频软解（内置 libdav1d AV1 软解）作为老/中端盒子无硬解兜底。
                val ffmpegVideoReady = runCatching {
                    io.github.anilbeesetti.nextlib.media3ext.ffdecoder.FfmpegLibrary.isAvailable()
                }.getOrDefault(false)
                if (ffmpegVideoReady) {
                    out.add(
                        io.github.anilbeesetti.nextlib.media3ext.ffdecoder.FfmpegVideoRenderer(
                            allowedVideoJoiningTimeMs,
                            eventHandler,
                            eventListener,
                            MAX_DROPPED_VIDEO_FRAME_COUNT_TO_NOTIFY,
                        ),
                    )
                }
                val av1Soft = if (ffmpegVideoReady) runCatching {
                    io.github.anilbeesetti.nextlib.media3ext.ffdecoder.FfmpegLibrary.supportsFormat("video/av01")
                }.getOrDefault(false) else false
                android.util.Log.i("FreedeskPlayback", "videoRenderers=${out.size} ffmpegVideoReady=$ffmpegVideoReady av1Dav1dSoftDecode=$av1Soft")
            }

            override fun buildAudioSink(
                context: android.content.Context,
                enableFloatOutput: Boolean,
                enableAudioTrackPlaybackParams: Boolean,
            ): androidx.media3.exoplayer.audio.AudioSink =
                androidx.media3.exoplayer.audio.DefaultAudioSink.Builder(context)
                    .setEnableFloatOutput(enableFloatOutput)
                    .setEnableAudioTrackPlaybackParams(enableAudioTrackPlaybackParams)
                    .setAudioProcessors(arrayOf(AudioDelayProcessor()))
                    .build()

            override fun buildAudioRenderers(
                context: android.content.Context,
                extensionRendererMode: Int,
                mediaCodecSelector: androidx.media3.exoplayer.mediacodec.MediaCodecSelector,
                enableDecoderFallback: Boolean,
                audioSink: androidx.media3.exoplayer.audio.AudioSink,
                eventHandler: android.os.Handler,
                eventListener: androidx.media3.exoplayer.audio.AudioRendererEventListener,
                out: java.util.ArrayList<androidx.media3.exoplayer.Renderer>,
            ) {
                super.buildAudioRenderers(
                    context, extensionRendererMode, mediaCodecSelector, enableDecoderFallback,
                    audioSink, eventHandler, eventListener, out,
                )
                val ffmpegAvailable = runCatching {
                    io.github.anilbeesetti.nextlib.media3ext.ffdecoder.FfmpegLibrary.isAvailable()
                }.getOrDefault(false)
                if (ffmpegAvailable && out.none { it is io.github.anilbeesetti.nextlib.media3ext.ffdecoder.FfmpegAudioRenderer }) {
                    val renderer = io.github.anilbeesetti.nextlib.media3ext.ffdecoder.FfmpegAudioRenderer(eventHandler, eventListener, audioSink)
                    if (extensionRendererMode == EXTENSION_RENDERER_MODE_PREFER) out.add(0, renderer) else out.add(renderer)
                }
                val hasFfmpegRenderer = out.any { it is io.github.anilbeesetti.nextlib.media3ext.ffdecoder.FfmpegAudioRenderer }
                val eac3Supported = if (ffmpegAvailable) runCatching {
                    io.github.anilbeesetti.nextlib.media3ext.ffdecoder.FfmpegLibrary.supportsFormat("audio/eac3")
                }.getOrDefault(false) else false
                android.util.Log.i(
                    "FreedeskPlayback",
                    "audioRenderers=${out.size} ffmpegAvailable=$ffmpegAvailable hasFfmpegRenderer=$hasFfmpegRenderer eac3SoftDecode=$eac3Supported version=${if (ffmpegAvailable) io.github.anilbeesetti.nextlib.media3ext.ffdecoder.FfmpegLibrary.getVersion() else "none"}",
                )
            }
        }
            .setExtensionRendererMode(extensionMode)
            .setEnableDecoderFallback(true)
        var downgradedMediaId = ""
        var containerFallbackMediaId = ""
        var containerFallbackStage = 0
        val player = ExoPlayer.Builder(this, renderersFactory)
            .setLoadControl(loadControl)
            .setTrackSelector(selector)
            .setMediaSourceFactory(perSourceFactory)
            .setAudioAttributes(AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MOVIE).build(), true)
            .setHandleAudioBecomingNoisy(true).build()
        fun reloadCurrentDvPipeline(noticeMsg: String) {
            val idx = player.currentMediaItemIndex
            val cur = player.currentMediaItem ?: return
            if (idx !in 0 until player.mediaItemCount) return
            val savedPos = player.currentPosition.coerceAtLeast(0L)
            val updated = if (noticeMsg.isNotBlank()) {
                cur.buildUpon().setMediaMetadata(
                    cur.mediaMetadata.buildUpon().setExtras(Bundle(cur.mediaMetadata.extras).apply {
                        putString("nextNotice", noticeMsg)
                    }).build(),
                ).build()
            } else cur
            val rebuiltQueue = (0 until player.mediaItemCount).map { pos ->
                if (pos == idx) updated else player.getMediaItemAt(pos)
            }
            player.setMediaItems(rebuiltQueue, idx, savedPos)
            player.prepare()
            player.play()
        }
        reloadDvAtCurrentPos = ::reloadCurrentDvPipeline
        fun liveRoutes(): LiveRouting = liveRouting
            ?: LiveRouting(this, store, player, scope, ::readPlaybackMedia).also { liveRouting = it }
        equalizer = MusicEqualizer(this)
        var pendingMusicNavigation: MusicNavigation? = null
        val videoFrames = java.util.concurrent.atomic.AtomicLong()
        var renderedMediaId = ""
        var renderedAt = 0L
        var audioInput: androidx.media3.common.Format? = null
        var audioInputId = ""
        var audioDecoder = ""
        var audioOutput: androidx.media3.exoplayer.audio.AudioSink.AudioTrackConfig? = null
        var audioTrackInitializations = 0
        var audioTrackReleases = 0
        val initializedAudioTracks = mutableListOf<androidx.media3.exoplayer.audio.AudioSink.AudioTrackConfig>()
        fun eventMediaId(event: androidx.media3.exoplayer.analytics.AnalyticsListener.EventTime) =
            if (!event.timeline.isEmpty && event.windowIndex in 0 until event.timeline.windowCount)
                event.timeline.getWindow(event.windowIndex, androidx.media3.common.Timeline.Window()).mediaItem.mediaId else ""
        player.setVideoFrameMetadataListener { _, _, _, _ -> videoFrames.incrementAndGet(); playbackStats.renderedFrames.incrementAndGet() }
        player.addAnalyticsListener(object : androidx.media3.exoplayer.analytics.AnalyticsListener {
            override fun onMediaItemTransition(eventTime: androidx.media3.exoplayer.analytics.AnalyticsListener.EventTime, mediaItem: MediaItem?, reason: Int) {
                loadTiming.selected(mediaItem?.mediaId.orEmpty(), eventTime.realtimeMs)
            }
            override fun onRenderedFirstFrame(eventTime: androidx.media3.exoplayer.analytics.AnalyticsListener.EventTime, output: Any, renderTimeMs: Long) {
                renderedMediaId = if (!eventTime.timeline.isEmpty && eventTime.windowIndex in 0 until eventTime.timeline.windowCount)
                    eventTime.timeline.getWindow(eventTime.windowIndex, androidx.media3.common.Timeline.Window()).mediaItem.mediaId else ""
                renderedAt = renderTimeMs
                dvFirstFrameWatchJob?.cancel()
                dvFirstFrameWatchJob = null
                loadTiming.frame(renderedMediaId, renderTimeMs)
                liveRouting?.frame(renderedMediaId, renderTimeMs)
            }
            override fun onLoadCompleted(eventTime: androidx.media3.exoplayer.analytics.AnalyticsListener.EventTime, loadEventInfo: androidx.media3.exoplayer.source.LoadEventInfo, mediaLoadData: androidx.media3.exoplayer.source.MediaLoadData) {
                val id = eventMediaId(eventTime)
                loadTiming.loaded(id, loadEventInfo.bytesLoaded, loadEventInfo.loadDurationMs)
                if (mediaLoadData.dataType == C.DATA_TYPE_MEDIA)
                    liveRouting?.loaded(id, loadEventInfo.bytesLoaded, loadEventInfo.loadDurationMs)
            }
            override fun onLoadError(eventTime: androidx.media3.exoplayer.analytics.AnalyticsListener.EventTime, loadEventInfo: androidx.media3.exoplayer.source.LoadEventInfo, mediaLoadData: androidx.media3.exoplayer.source.MediaLoadData, error: java.io.IOException, wasCanceled: Boolean) {
                loadTiming.error(eventMediaId(eventTime))
                val httpCode = liveHttpStatus(error)
                val root = generateSequence<Throwable>(error) { it.cause }.take(6).lastOrNull() ?: error
                android.util.Log.w("FreedeskPlayback", "load error host=${loadEventInfo.uri.host.orEmpty()} port=${loadEventInfo.uri.port} durMs=${loadEventInfo.loadDurationMs} bytes=${loadEventInfo.bytesLoaded} http=$httpCode canceled=$wasCanceled err=${error.javaClass.simpleName} root=${root.javaClass.simpleName}:${root.message?.take(100)?.replace(Regex("[A-Za-z][A-Za-z0-9+.-]*://\\S+"), "<url>")}")
            }
            override fun onAudioInputFormatChanged(eventTime: androidx.media3.exoplayer.analytics.AnalyticsListener.EventTime, format: androidx.media3.common.Format, decoderReuseEvaluation: androidx.media3.exoplayer.DecoderReuseEvaluation?) {
                audioInput = format; audioInputId = eventMediaId(eventTime)
            }
            override fun onAudioDecoderInitialized(eventTime: androidx.media3.exoplayer.analytics.AnalyticsListener.EventTime, decoderName: String, initializedTimestampMs: Long, initializationDurationMs: Long) { audioDecoder = decoderName }
            override fun onAudioDecoderReleased(eventTime: androidx.media3.exoplayer.analytics.AnalyticsListener.EventTime, decoderName: String) { if (audioDecoder == decoderName) audioDecoder = "" }
            override fun onAudioTrackInitialized(eventTime: androidx.media3.exoplayer.analytics.AnalyticsListener.EventTime, audioTrackConfig: androidx.media3.exoplayer.audio.AudioSink.AudioTrackConfig) {
                // ponytail: cap pending release records at 16; unmatched old releases may hide information, never invent it.
                if (initializedAudioTracks.size >= 16) initializedAudioTracks.removeAt(0)
                audioTrackInitializations++
                initializedAudioTracks.add(audioTrackConfig); audioOutput = audioTrackConfig
            }
            override fun onAudioTrackReleased(eventTime: androidx.media3.exoplayer.analytics.AnalyticsListener.EventTime, audioTrackConfig: androidx.media3.exoplayer.audio.AudioSink.AudioTrackConfig) {
                audioTrackReleases++
                val index = initializedAudioTracks.indexOfFirst { it.encoding == audioTrackConfig.encoding && it.sampleRate == audioTrackConfig.sampleRate && it.channelConfig == audioTrackConfig.channelConfig && it.bufferSize == audioTrackConfig.bufferSize && it.offload == audioTrackConfig.offload && it.tunneling == audioTrackConfig.tunneling }
                if (index >= 0) { val removed = initializedAudioTracks.removeAt(index); if (audioOutput === removed) audioOutput = null }
            }
            override fun onAudioDisabled(eventTime: androidx.media3.exoplayer.analytics.AnalyticsListener.EventTime, counters: androidx.media3.exoplayer.DecoderCounters) {
                audioInput = null; audioInputId = ""; audioDecoder = ""
                // Renderer disable may retain the AudioTrack for the next stream; its release callback owns output cleanup.
            }
            override fun onDroppedVideoFrames(eventTime: androidx.media3.exoplayer.analytics.AnalyticsListener.EventTime, droppedFrames: Int, elapsedMs: Long) {
                playbackStats.droppedFrames.addAndGet(droppedFrames.toLong())
                liveRouting?.dropped(eventMediaId(eventTime), droppedFrames)
            }
        })
        fun removeSong(id: String) {
            val index = (0 until player.mediaItemCount).firstOrNull { player.getMediaItemAt(it).mediaId == id } ?: return
            if (player.currentMediaItem?.mediaId == id) {
                val next = player.currentTimeline.getNextWindowIndex(index,
                    if (player.repeatMode == Player.REPEAT_MODE_ONE) Player.REPEAT_MODE_OFF else player.repeatMode, player.shuffleModeEnabled)
                if (next != C.INDEX_UNSET && next != index) player.seekToDefaultPosition(next)
                else { player.pause(); player.stop() }
            }
            player.removeMediaItem(index)
        }
        var nonVideoTrackParameters: androidx.media3.common.TrackSelectionParameters? = null
        musicPlayer = MusicPlayer(player) { incoming ->
            saveMusicQueue()
            val next = incoming.firstOrNull()?.mediaMetadata?.extras?.getString("domain").orEmpty()
            if (next in setOf("vod", "live")) {
                if (domain !in setOf("vod", "live")) nonVideoTrackParameters = player.trackSelectionParameters
                val audioLanguage = playbackPreferences[PlaybackPreferences.audioLanguage]
                val textLanguage = playbackPreferences[PlaybackPreferences.subtitleLanguage]
                player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
                    .clearOverridesOfType(C.TRACK_TYPE_AUDIO).clearOverridesOfType(C.TRACK_TYPE_TEXT).clearOverridesOfType(C.TRACK_TYPE_VIDEO)
                    .setPreferredAudioLanguage(audioLanguage.takeIf { it in setOf("zh", "en", "ja") })
                    .setPreferredTextLanguage(textLanguage.takeIf { it in setOf("zh", "en", "ja") })
                    .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, textLanguage == "off").build()
            } else if (next == "music") {
                nonVideoTrackParameters?.let { player.trackSelectionParameters = it }
                nonVideoTrackParameters = null
            }
            if (next != domain) {
                // Apply defaults before later controller mode commands, not in delayed onEvents.
                domain = next
                player.repeatMode = if (next == "music") savedMusic?.repeatMode ?: Player.REPEAT_MODE_OFF else Player.REPEAT_MODE_OFF
                player.shuffleModeEnabled = next == "music" && savedMusic?.shuffle == true
            }
            pendingMusicNavigation = if (next == "music" && incoming.map { it.mediaId }.toSet() == savedMusic?.queue?.map { it.id }?.toSet()) savedMusic?.navigation else null
        }
        session = MediaSession.Builder(this, musicPlayer).setCallback(object : MediaSession.Callback {
            override fun onAddMediaItems(session: MediaSession, controller: MediaSession.ControllerInfo, mediaItems: MutableList<MediaItem>): ListenableFuture<MutableList<MediaItem>> {
                if (controller.packageName != packageName) return Futures.immediateFailedFuture(SecurityException("仅允许本应用设置播放内容"))
                val change = MediaChange()
                nextJob?.cancel(); nextJob = null; pendingNext = ""; failedNext = ""; withoutNext = ""
                liveRecovery?.cancel()
                vodFailedPlaybackLines.clear()
                if (mediaItems.firstOrNull()?.mediaMetadata?.extras?.getString("domain") == "live") liveRoutes()
                val previousChange = pendingMediaChange
                pendingMediaJob?.cancel()
                pendingMediaChange = change
                previousChange?.applied?.complete(Unit)
                val result = com.google.common.util.concurrent.SettableFuture.create<MutableList<MediaItem>>()
                val job = scope.launch {
                    try {
                        val resolved = mutableListOf<MediaItem>()
                        // Start the selected episode without waiting for the next source parser.
                        // onEvents prefetches the following episode once current playback is ready.
                        val startupItems = if (mediaItems.firstOrNull()?.mediaMetadata?.extras?.getString("domain") == "vod") mediaItems.take(1) else mediaItems
                        for ((index, item) in startupItems.withIndex()) {
                            try { resolved += resolveItem(item) }
                            catch (e: Exception) {
                                if (index == 0 || e is CancellationException && e !is TimeoutCancellationException) throw e
                                val first = resolved.first()
                                failedNext = first.mediaId
                                resolved[0] = nextFailureNotice(first)
                            }
                        }
                        change.expected = resolved.map { it.mediaId to it.localConfiguration?.uri.toString() }
                        result.set(resolved)
                    }
                    catch (e: Exception) {
                        if (e is CancellationException && e !is TimeoutCancellationException) result.cancel(false)
                        else {
                            val errMsg = (e as? SourcePlaybackFailure)?.message ?: "PLAYER_CONTENT · 来源播放任务处理失败，请重试或更换线路"
                            android.util.Log.w("FreedeskPlayback", "session add fail cause=${e.javaClass.simpleName} msg=$errMsg")
                            session.sendError(controller, androidx.media3.session.SessionError(androidx.media3.session.SessionError.ERROR_NOT_SUPPORTED, errMsg))
                            // Replacing with an empty result prevents queued prepare/play
                            // commands from resuming the previous content on failure.
                            change.expected = emptyList()
                            result.set(mutableListOf())
                        }
                    }
                }
                pendingMediaJob = job
                result.addListener({ if (result.isCancelled) {
                    job.cancel()
                    scope.launch { if (pendingMediaChange === change) pendingMediaChange = null; change.applied.complete(Unit) }
                } }, com.google.common.util.concurrent.MoreExecutors.directExecutor())
                return result
            }
            override fun onConnectAsync(session: MediaSession, controller: MediaSession.ControllerInfo): ListenableFuture<MediaSession.ConnectionResult> {
                val result = MediaSession.ConnectionResult.AcceptedResultBuilder(session, controller).build()
                return Futures.immediateFuture(MediaSession.ConnectionResult.AcceptedResultBuilder(session, controller)
                    .setAvailableSessionCommands(result.availableSessionCommands.buildUpon().apply {
                        if (controller.packageName == packageName) {
                            add(SessionCommand(ENQUEUE_MUSIC, Bundle.EMPTY)); add(SessionCommand(RESTORE_MUSIC, Bundle.EMPTY))
                            add(SessionCommand(PLAYBACK_DIAGNOSTICS, Bundle.EMPTY))
                            add(SessionCommand(STOP_VIDEO_PLAYBACK, Bundle.EMPTY))
                            add(SessionCommand(PREFETCH_PLAYBACK, Bundle.EMPTY))
                            add(SessionCommand(EDIT_MUSIC_QUEUE, Bundle.EMPTY))
                            add(SessionCommand(LIVE_ROUTE_ACTION, Bundle.EMPTY))
                            add(SessionCommand(RELOAD_DV_PIPELINE, Bundle.EMPTY))
                            add(SessionCommand(MUSIC_EQUALIZER_STATUS, Bundle.EMPTY)); add(SessionCommand(MUSIC_EQUALIZER_SET, Bundle.EMPTY))
                        }
                    }.build()).setAvailablePlayerCommands(result.availablePlayerCommands).build())
            }
            override fun onCustomCommand(session: MediaSession, controller: MediaSession.ControllerInfo, command: SessionCommand, args: Bundle): ListenableFuture<SessionResult> {
                if (command.customAction !in setOf(ENQUEUE_MUSIC, RESTORE_MUSIC, PLAYBACK_DIAGNOSTICS, STOP_VIDEO_PLAYBACK, PREFETCH_PLAYBACK, EDIT_MUSIC_QUEUE, MUSIC_EQUALIZER_STATUS, MUSIC_EQUALIZER_SET, LIVE_ROUTE_ACTION, RELOAD_DV_PIPELINE) || controller.packageName != packageName)
                    return Futures.immediateFuture(SessionResult(SessionResult.RESULT_ERROR_NOT_SUPPORTED))
                if (command.customAction == PREFETCH_PLAYBACK) {
                    scope.launch(Dispatchers.IO) {
                        var ownedKey: String? = null
                        var ownedDeferred: CompletableDeferred<ResolvedPlayback?>? = null
                        try {
                            val sourceId = args.getString("sourceId").orEmpty()
                            val episodeUrl = args.getString("episodeUrl").orEmpty()
                            val episodeName = args.getString("episodeName").orEmpty()
                            val lineName = args.getString("line").orEmpty()
                            if (episodeUrl.startsWith("http://") || episodeUrl.startsWith("https://")) HostHttp.prefetchDns(episodeUrl)
                            val source = store.source(sourceId)?.also { cachedSources.put(it.id, it) }
                                ?.takeIf { it.enabled && it.supported && it.kind in setOf(3, 4) } ?: return@launch
                            if (shouldSkipAutoPrefetchPlayback(source, lineName, episodeUrl)) {
                                // 4K 网盘源不预调 playerContent 避免风控，但仍静默确保 :sources 保护壳与连接处于热态。
                                if (source.kind == 3) (application as FreedeskApplication).sourceRuntime.warmup(source)
                                return@launch
                            }
                            val key = stableId(source.id, source.configDigest, lineName, episodeUrl)
                            val existing = prefetchedPlayback.get(key)
                            if (existing != null && existing.digest == source.configDigest &&
                                android.os.SystemClock.elapsedRealtime() - existing.at in 0..45_000L) return@launch
                            val deferred = CompletableDeferred<ResolvedPlayback?>()
                            if (inFlightPrefetch.putIfAbsent(key, deferred) != null) return@launch
                            ownedKey = key
                            ownedDeferred = deferred
                            val resolved = withTimeout(12_000) {
                                CatalogRepository(this@PlaybackService).resolve(source, Episode(episodeName, episodeUrl), lineName)
                            }
                            prefetchedPlayback.put(key, PrefetchedResolve(resolved, source.configDigest, android.os.SystemClock.elapsedRealtime()))
                            HostHttp.prefetchDns(resolved.url)
                            deferred.complete(resolved)
                        } catch (_: Throwable) {
                            ownedDeferred?.complete(null)
                        } finally {
                            ownedKey?.let { key -> inFlightPrefetch.remove(key, ownedDeferred) }
                            ownedDeferred?.complete(null)
                        }
                    }
                    return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
                }
                val result = com.google.common.util.concurrent.SettableFuture.create<SessionResult>()
                scope.launch {
                    try {
                        musicReady.await()
                        if (command.customAction == RELOAD_DV_PIPELINE) {
                            val curId = player.currentMediaItem?.mediaId.orEmpty()
                            if (curId.isNotBlank()) {
                                dvP7CircuitBrokenMediaIds.remove(curId)
                                dvP7RetriedToP8MediaIds.remove(curId)
                            }
                            dvFirstFrameWatchJob?.cancel()
                            dvFirstFrameWatchJob = null
                            reloadCurrentDvPipeline("")
                            result.set(SessionResult(SessionResult.RESULT_SUCCESS))
                            return@launch
                        }
                        if (command.customAction == STOP_VIDEO_PLAYBACK) {
                            // 退出播放必须立即响应：立刻取消卡住的慢解析任务，绝不死等 awaitNativeMediaChange()。
                            pendingMediaJob?.cancel(); pendingMediaJob = null
                            nextJob?.cancel(); nextJob = null; pendingNext = ""; failedNext = ""; withoutNext = ""
                            liveRecovery?.cancel()
                            pendingMediaChange?.let { change ->
                                pendingMediaChange = null
                                change.applied.complete(Unit)
                            }
                            val item = player.currentMediaItem
                            val requestedId = args.getString("itemId").orEmpty()
                            val itemDomain = item?.mediaMetadata?.extras?.getString("domain").orEmpty()
                            if (item != null && itemDomain == "music") {
                                // 已切换至音乐队列时避免误停音乐，仍立刻放行界面退出。
                                result.set(SessionResult(SessionResult.RESULT_SUCCESS))
                                return@launch
                            }
                            if (item != null && (requestedId.isBlank() || item.mediaId == requestedId) && itemDomain in setOf("vod", "live")) {
                                val checkpoint = capturePosition(player, item)
                                videoExitQueued = true
                                queuePositionWrite(StopVideo(checkpoint, PlaybackRestoreStore.captureTime()))
                            }
                            player.pause()
                            player.stop()
                            player.clearMediaItems()
                            result.set(SessionResult(SessionResult.RESULT_SUCCESS))
                            return@launch
                        }
                        if (command.customAction !in setOf(PLAYBACK_DIAGNOSTICS, MUSIC_EQUALIZER_STATUS, MUSIC_EQUALIZER_SET)) awaitNativeMediaChange()
                        if (command.customAction == LIVE_ROUTE_ACTION) {
                            val message = liveRouting?.action(args.getString("channel").orEmpty(), args.getString("routes").orEmpty(),
                                args.getString("operation").orEmpty(), args.getString("value").orEmpty(), args)
                                ?: "请先选择并播放该频道"
                            result.set(SessionResult(SessionResult.RESULT_SUCCESS, Bundle().apply { putString("message", message) }))
                            return@launch
                        }
                        if (command.customAction in setOf(MUSIC_EQUALIZER_STATUS, MUSIC_EQUALIZER_SET)) {
                            result.set(SessionResult(SessionResult.RESULT_SUCCESS,
                                if (command.customAction == MUSIC_EQUALIZER_SET) equalizer.command(args) else equalizer.status()))
                            return@launch
                        }
                        if (command.customAction == EDIT_MUSIC_QUEUE) {
                            require(domain == "music" && player.mediaItemCount > 0) { "当前没有可编辑的音乐队列" }
                            val id = args.getString("id").orEmpty()
                            require(id.length <= 128) { "队列项标识无效" }
                            fun ids() = (0 until player.mediaItemCount).map { player.getMediaItemAt(it).mediaId }
                            val index = ids().indexOf(id)
                            when (args.getString("operation")) {
                                "clear-all" -> { player.pause(); player.stop(); player.clearMediaItems() }
                                "clear-waiting" -> {
                                    val current = player.currentMediaItem?.mediaId
                                    for (i in player.mediaItemCount - 1 downTo 0) if (player.getMediaItemAt(i).mediaId != current) player.removeMediaItem(i)
                                }
                                else -> {
                                    require(index >= 0) { "该队列项已经移除，请重新选择" }
                                    when (args.getString("operation")) {
                                        "play" -> { player.seekToDefaultPosition(index); player.prepare(); player.play() }
                                        "next" -> if (index != player.currentMediaItemIndex) {
                                            player.moveMediaItem(index, if (index < player.currentMediaItemIndex) player.currentMediaItemIndex else player.currentMediaItemIndex + 1)
                                            musicPlayer.playNext(id)
                                        }
                                        "remove" -> removeSong(id)
                                        "defer", "cancel-defer" -> {
                                            val item = player.getMediaItemAt(index)
                                            val metadata = item.mediaMetadata.buildUpon().setExtras(Bundle(item.mediaMetadata.extras).apply {
                                                putBoolean("removeAfterPlay", args.getString("operation") == "defer")
                                            }).build()
                                            player.replaceMediaItem(index, item.buildUpon().setMediaMetadata(metadata).build())
                                        }
                                        "duplicate" -> {
                                            require(player.mediaItemCount < 5000) { "队列最多 5000 项" }
                                            val item = player.getMediaItemAt(index)
                                            player.addMediaItem(item.buildUpon().setMediaId(java.util.UUID.randomUUID().toString())
                                                .setMediaMetadata(item.mediaMetadata.buildUpon().setExtras(Bundle(item.mediaMetadata.extras).apply { remove("removeAfterPlay") }).build()).build())
                                        }
                                        "move" -> {
                                            require(args.getStringArrayList("expected") == ids()) { "队列已经改变，请重新移动" }
                                            val target = args.getInt("target", -1)
                                            require(target in 0 until player.mediaItemCount) { "移动位置无效" }
                                            player.moveMediaItem(index, target)
                                        }
                                        else -> error("未知队列操作")
                                    }
                                }
                            }
                            saveMusicQueue()
                            result.set(SessionResult(SessionResult.RESULT_SUCCESS)); return@launch
                        }
                        if (command.customAction == PLAYBACK_DIAGNOSTICS) {
                            val current = player.currentMediaItem
                            result.set(SessionResult(SessionResult.RESULT_SUCCESS, Bundle().apply {
                                putString("nativeMediaId", current?.mediaId.orEmpty())
                                putAll(loadTiming.snapshot(current?.mediaId.orEmpty()))
                                val hasSelectedAudio = player.currentTracks.groups.any { it.type == C.TRACK_TYPE_AUDIO && it.isSelected }
                                val input = audioInput.takeIf { hasSelectedAudio && audioInputId == current?.mediaId && player.playbackState != Player.STATE_IDLE }
                                putBoolean("audioInputKnown", input != null)
                                if (input != null) {
                                    putString("audioInputMime", input.sampleMimeType); putString("audioInputCodecs", input.codecs)
                                    putInt("audioInputSampleRate", input.sampleRate); putInt("audioInputChannels", input.channelCount); putInt("audioInputEncoding", input.pcmEncoding)
                                }
                                val output = audioOutput.takeIf { hasSelectedAudio && player.playbackState != Player.STATE_IDLE && current != null }
                                putBoolean("audioOutputKnown", output != null)
                                putInt("audioTrackInitializations", audioTrackInitializations); putInt("audioTrackReleases", audioTrackReleases)
                                putString("audioDecoder", if (!hasSelectedAudio || player.playbackState == Player.STATE_IDLE) "" else audioDecoder)
                                if (output != null) {
                                    putInt("audioOutputSampleRate", output.sampleRate); putInt("audioOutputChannels", if (output.channelConfig > 1) Integer.bitCount(output.channelConfig) else -1)
                                    putInt("audioOutputEncoding", output.encoding); putInt("audioOutputBufferBytes", output.bufferSize)
                                    putBoolean("audioOutputOffload", output.offload); putBoolean("audioOutputTunneling", output.tunneling)
                                }
                                putLong("videoFrames", videoFrames.get()); putLong("nativePositionMs", player.currentPosition)
                                putString("firstFrameMediaId", renderedMediaId); putLong("firstFrameElapsedRealtimeMs", renderedAt)
                                putInt("nativeState", player.playbackState); putBoolean("nativePlaying", player.isPlaying)
                                putBoolean("nativePlayWhenReady", player.playWhenReady)
                                putString("nativeRequest", current?.mediaMetadata?.extras?.getString("liveRequest") ?: current?.mediaId)
                                putInt("liveUrlsTried", liveRouting?.attemptCount ?: 0); putInt("liveWindowResets", liveWindowRecoveries.size)
                                putInt("surfaceWidth", player.surfaceSize.width); putInt("surfaceHeight", player.surfaceSize.height)
                            }))
                            return@launch
                        }
                        if (command.customAction == RESTORE_MUSIC) {
                            val saved = savedMusic ?: error("暂无音乐队列")
                            require(saved.queue.isNotEmpty()) { "暂无音乐队列" }
                            if (player.currentMediaItem?.mediaMetadata?.extras?.getString("domain") != "music") {
                                restoring = true
                                try {
                                    player.pause()
                                    domain = "music"
                                    player.setMediaItems(saved.queue.map { playbackItem(it.media, it.episode, it.line, it.id, it.removeAfterPlay) }, saved.queue.indexOfFirst { it.id == saved.currentId }.coerceAtLeast(0), saved.position)
                                    player.repeatMode = saved.repeatMode; player.shuffleModeEnabled = saved.shuffle
                                    musicPlayer.restoreNavigation(saved.navigation)
                                } finally { restoring = false }
                                saveMusicQueue()
                            }
                            result.set(SessionResult(SessionResult.RESULT_SUCCESS))
                            return@launch
                        }
                        val json = args.getString("songs").orEmpty()
                        require(json.length <= 128 * 1024) { "本次队列数据过大，请改选较小目录" }
                        val rows = org.json.JSONArray(json)
                        require(rows.length() in 1..5000) { "请选择包含音频的目录" }
                        val additions = (0 until rows.length()).map { index ->
                            val media = Media.from(rows.getJSONObject(index))
                            val line = media.lines.single()
                            val episode = line.episodes.single()
                            require(media.domain == "music" && isMusicPlaybackUrl(episode.url)) { "无效的音乐地址" }
                            QueuedSong(java.util.UUID.randomUUID().toString(), media, episode, line.name)
                        }
                        val liveMusic = player.currentMediaItem?.mediaMetadata?.extras?.getString("domain") == "music"
                        if (liveMusic) {
                            require(player.mediaItemCount + additions.size <= 5000) { "队列最多 5000 项" }
                            player.addMediaItems(additions.map { playbackItem(it.media, it.episode, it.line, it.id, it.removeAfterPlay) })
                            saveMusicQueue()
                        } else {
                            val previous = savedMusic ?: MusicSessionState(emptyList(), "", 0, Player.REPEAT_MODE_OFF, false)
                            require(previous.queue.size + additions.size <= 5000) { "队列最多 5000 项" }
                            val next = previous.copy(queue = previous.queue + additions,
                                currentId = previous.currentId.ifBlank { additions.first().id })
                            savedMusic = next
                            snapshots.trySend(MusicCheckpoint(next, PlaybackRestoreStore.captureTime()))
                            if (player.mediaItemCount == 0) {
                                player.setMediaItems(next.queue.map { playbackItem(it.media, it.episode, it.line, it.id, it.removeAfterPlay) },
                                    next.queue.indexOfFirst { it.id == next.currentId }.coerceAtLeast(0), next.position)
                                player.playWhenReady = false
                            }
                        }
                        result.set(SessionResult(SessionResult.RESULT_SUCCESS))
                    } catch (e: Exception) {
                        result.set(SessionResult(SessionResult.RESULT_ERROR_BAD_VALUE, Bundle().apply { putString("message", e.message?.take(150) ?: "加入队列失败") }))
                    }
                }
                return result
            }
        }).build()
        persistenceJobs += persistenceScope.launch {
            for (checkpoint in snapshots) runCatching {
                store.saveMusicSession(checkpoint.state)
                PlaybackRestoreStore.saveLastDomain(this@PlaybackService, "music", checkpoint.savedAt)
            }
                .onFailure { android.util.Log.e("FreedeskMusic", "Queue persistence failed", it) }
        }
        persistenceJobs += persistenceScope.launch {
            var savedVideo: SavedVideoCheckpoint? = null
            for (signal in positionWriteSignal) while (true) {
                val write = synchronized(pendingPositionWrites) { pendingPositionWrites.removeFirstOrNull() } ?: break
                runCatching {
                    when (write) {
                        is PositionCheckpoint -> {
                            val media = readPlaybackMedia(write.payload)
                            if (media.domain != "vod" && media.domain != "live") {
                                store.saveHistory(media, write.episode.name, write.position, write.duration, write.line)
                                return@runCatching
                            }
                            val historyRevision = store.personalDataChanges.value.history
                            val sourceRevision = store.sourceDataVersion
                            val saved = savedVideo
                            val alreadySaved = saved != null && saved.historyRevision == historyRevision &&
                                saved.sourceRevision == sourceRevision && saved.value.isSameState(write, media.domain == "live") &&
                                saved.snapshot.fresh(write.savedAt) &&
                                PlaybackRestoreStore.lastDomain(this@PlaybackService) == media.domain
                            if (!alreadySaved) {
                                val snapshot = restoreSnapshot(write, media, saved) ?: return@runCatching
                                store.saveHistory(media, snapshot.episodeName, snapshot.position, write.duration.coerceAtLeast(0), snapshot.lineName)
                                val sourceId = media.sourceId
                                val digest = if (sourceId in setOf("local", "nas", "webdav")) "" else store.source(sourceId)?.configDigest.orEmpty()
                                if (PlaybackRestoreStore.saveSnapshot(this@PlaybackService, snapshot.copy(sourceDigest = digest))) {
                                    // Exactly one history revision belongs to this write. Concurrent edits force a recheck.
                                    savedVideo = SavedVideoCheckpoint(write, snapshot, historyRevision + 1, sourceRevision)
                                }
                            }
                        }
                        is StopVideo -> try {
                            val saved = savedVideo
                            savedVideo = null
                            val checkpoint = write.checkpoint ?: return@runCatching
                            val media = readPlaybackMedia(checkpoint.payload)
                            val snapshot = restoreSnapshot(checkpoint, media, saved) ?: return@runCatching
                            store.saveHistory(media, snapshot.episodeName, snapshot.position, checkpoint.duration.coerceAtLeast(0), snapshot.lineName)
                        } finally {
                            check(PlaybackRestoreStore.clearSession(this@PlaybackService, write.stoppedAt)) { "Could not persist playback stop" }
                        }
                    }
                }.onFailure { android.util.Log.e("FreedeskPlayback", "Video session persistence failed", it) }
            }
        }
        fun recoverLive(resetWindow: Boolean, stalled: Boolean = false, denied: Boolean = false, errorSummary: String = "") {
            val item = player.currentMediaItem ?: return
            val extras = item.mediaMetadata.extras ?: return
            if (extras.getString("domain") != "live" || !player.playWhenReady) return
            val request = extras.getString("liveRequest") ?: item.mediaId
            if (request != liveRequest) { liveRequest = request; liveWindowRecoveries.clear() }
            val url = item.localConfiguration?.uri?.toString().orEmpty()
            fun notice(text: String) {
                val metadata = item.mediaMetadata.buildUpon().setSubtitle(text).setExtras(Bundle(extras).apply { putString("liveNotice", text) }).build()
                player.replaceMediaItem(player.currentMediaItemIndex, item.buildUpon().setMediaMetadata(metadata).build())
            }
            val routes = liveRoutes()
            routes.observe(item)
            if (liveRecovery?.isActive == true) return
            liveRecovery = scope.launch {
                val valid = routes.validCurrent(item.mediaId)
                if (player.currentMediaItem?.mediaId != item.mediaId || !player.playWhenReady) return@launch
                if (stalled && player.playbackState != Player.STATE_BUFFERING) return@launch
                if (valid && !denied && resetWindow && routes.canResetWindow(item, stalled) && liveWindowRecoveries.add(url)) {
                    if (stalled) { notice("直播缓冲超时，正在重新定位直播窗口"); player.stop() }
                    player.seekToDefaultPosition(); player.prepare()
                    return@launch
                }
                val fallback = if (valid) routes.fallback(item, denied) else null
                if (fallback != null) {
                    val nextUrl = fallback.localConfiguration?.uri?.toString().orEmpty()
                    if (nextUrl.isNotBlank()) HostHttp.prefetchDns(nextUrl)
                    player.setMediaItem(fallback); player.prepare()
                } else {
                    if (errorSummary.isNotBlank()) {
                        session?.let { active -> active.connectedControllers.forEach { controller ->
                            active.sendError(controller, androidx.media3.session.SessionError(androidx.media3.session.SessionError.ERROR_NOT_SUPPORTED, errorSummary))
                        } }
                    }
                    if (stalled) {
                        val reason = if (valid) LiveRouting.state.value?.takeIf { it.itemId == item.mediaId }?.message
                            else "直播来源已变化 · 请重新选择频道"
                        notice(reason ?: "当前频道所有备用线路均不可用 · 请切换其他频道")
                        player.pause(); player.stop()
                    }
                }
            }
        }
        player.addListener(object : Player.Listener {
            override fun onAudioSessionIdChanged(audioSessionId: Int) { equalizer.attach(audioSessionId) }
            override fun onPositionDiscontinuity(oldPosition: Player.PositionInfo, newPosition: Player.PositionInfo, reason: Int) {
                val old = oldPosition.mediaItem
                if (reason == Player.DISCONTINUITY_REASON_AUTO_TRANSITION && old?.mediaMetadata?.extras?.getBoolean("removeAfterPlay") == true) removeSong(old.mediaId)
                if (reason == Player.DISCONTINUITY_REASON_AUTO_TRANSITION && old?.mediaMetadata?.extras?.getString("domain") == "music") musicPlayer.finishQueuedNext()
            }
            override fun onPlaybackStateChanged(state: Int) {
                if (state == Player.STATE_ENDED) player.currentMediaItem?.takeIf { it.mediaMetadata.extras?.getBoolean("removeAfterPlay") == true }?.let { removeSong(it.mediaId) }
                if (state == Player.STATE_READY && player.playWhenReady) {
                    val curId = player.currentMediaItem?.mediaId.orEmpty()
                    val dvSnap = DvRuntimeTracker.snapshot()
                    val userP7 = DolbyVisionP7Mode.fromKey(playbackPreferences[PlaybackPreferences.dolbyVisionP7Mode])
                    if (curId.isNotBlank() && dvSnap.mediaId == curId && dvSnap.activeRoute == DolbyVisionP7Route.PASSTHROUGH_P7 &&
                        userP7 == DolbyVisionP7Mode.AUTO && renderedMediaId != curId && dvFirstFrameWatchJob == null
                    ) {
                        dvFirstFrameWatchJob = scope.launch {
                            delay(3_000L)
                            if (player.currentMediaItem?.mediaId == curId && renderedMediaId != curId && player.playWhenReady) {
                                if (DoviRpuEngine.isNativeAvailable && dvP7RetriedToP8MediaIds.add(curId)) {
                                    reloadCurrentDvPipeline("设备不兼容原生 P7，已自动转为 P8.1 杜比视界")
                                } else if (dvP7CircuitBrokenMediaIds.add(curId)) {
                                    DvRuntimeTracker.update { it.copy(circuitBroken = true) }
                                    reloadCurrentDvPipeline("设备杜比硬解无画面，已自动切至 4K HDR10 基础层播放")
                                }
                            }
                        }
                    }
                } else if (state == Player.STATE_IDLE || state == Player.STATE_ENDED) {
                    dvFirstFrameWatchJob?.cancel()
                    dvFirstFrameWatchJob = null
                }
                syncRuntimePlaybackState(player)
            }
            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                vodRecoveryJob?.cancel()
                vodRecoveryJob = null
                dvFirstFrameWatchJob?.cancel()
                dvFirstFrameWatchJob = null
                if (downgradedMediaId.isNotBlank() && mediaItem?.mediaId != downgradedMediaId) {
                    downgradedMediaId = ""
                    selector.parameters = selector.buildUponParameters().clearOverridesOfType(C.TRACK_TYPE_VIDEO).clearVideoSizeConstraints().setMaxVideoBitrate(Int.MAX_VALUE).setExceedVideoConstraintsIfNecessary(true).setPreferredVideoMimeTypes().build()
                }
            }
            override fun onPlayerError(error: androidx.media3.common.PlaybackException) {
                val currentItem = player.currentMediaItem
                val currentId = currentItem?.mediaId.orEmpty()
                val itemDomain = currentItem?.mediaMetadata?.extras?.getString("domain").orEmpty()
                val unrecognizedContainer = error.errorCode == androidx.media3.common.PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED ||
                    generateSequence<Throwable>(error) { it.cause }.take(8).any {
                        it is androidx.media3.exoplayer.source.UnrecognizedInputFormatException
                    }
                if (unrecognizedContainer && currentItem != null && currentId.isNotBlank() &&
                    itemDomain in setOf("vod", "live")
                ) {
                    val stage = if (containerFallbackMediaId == currentId) containerFallbackStage else 0
                    val currentMime = currentItem.localConfiguration?.mimeType.orEmpty()
                    val nextMime = when {
                        stage == 0 && currentMime.isBlank() -> "application/x-mpegURL"
                        stage <= 1 && currentMime != "application/dash+xml" &&
                            (stage == 1 || currentMime.isBlank()) -> "application/dash+xml"
                        else -> ""
                    }
                    val index = player.currentMediaItemIndex
                    if (nextMime.isNotBlank() && index in 0 until player.mediaItemCount) {
                        containerFallbackMediaId = currentId
                        containerFallbackStage = if (nextMime == "application/x-mpegURL") 1 else 2
                        val fallbackItem = currentItem.buildUpon().setMimeType(nextMime).build()
                        android.util.Log.i("FreedeskPlayback", "unrecognized container; retrying mime=$nextMime stage=$containerFallbackStage mediaId=${currentId.take(12)}")
                        // Media3 replaceMediaItem() 在 URI 未变时会命中 ProgressiveMediaSource.canUpdateMediaItem() 复用旧源，
                        // 必须通过 setMediaItems 重建队列以强制创建 HlsMediaSource / DashMediaSource。
                        val rebuiltQueue = (0 until player.mediaItemCount).map { pos ->
                            if (pos == index) fallbackItem else player.getMediaItemAt(pos)
                        }
                        player.setMediaItems(rebuiltQueue, index, C.TIME_UNSET)
                        player.prepare()
                        player.play()
                        return
                    }
                }
                // 双层杜比视界 (Profile 7) 专属解码熔断：优先于 1080P 降级，保留 4K 原画先尝试 P8.1 再回退 4K HDR10 基础层。
                if (error.errorCode in 4000..4999 && error is androidx.media3.exoplayer.ExoPlaybackException &&
                    error.rendererFormat?.sampleMimeType?.startsWith("video/") == true &&
                    currentId.isNotBlank() && itemDomain == "vod"
                ) {
                    val dvSnap = DvRuntimeTracker.snapshot()
                    if (dvSnap.mediaId == currentId && dvSnap.activeRoute == DolbyVisionP7Route.PASSTHROUGH_P7 &&
                        DoviRpuEngine.isNativeAvailable && dvP7RetriedToP8MediaIds.add(currentId)
                    ) {
                        android.util.Log.w("FreedeskDv", "P7 passthrough decode error -> auto convert to P8.1 mediaId=${currentId.take(12)}")
                        reloadCurrentDvPipeline("设备不兼容原生 P7，已自动转为 P8.1 杜比视界")
                        return
                    }
                    if (dvSnap.mediaId == currentId &&
                        dvSnap.activeRoute in setOf(DolbyVisionP7Route.PASSTHROUGH_P7, DolbyVisionP7Route.CONVERT_P7_TO_P81) &&
                        dvP7CircuitBrokenMediaIds.add(currentId)
                    ) {
                        android.util.Log.w("FreedeskDv", "DV decode error -> circuit break to 4K HDR10 BL mediaId=${currentId.take(12)}")
                        DvRuntimeTracker.update { it.copy(circuitBroken = true) }
                        reloadCurrentDvPipeline("设备杜比解码异常，已自动切至 4K HDR10 基础层播放")
                        return
                    }
                }
                val lowerSupported = player.currentTracks.groups.filter { it.type == C.TRACK_TYPE_VIDEO }.flatMap { group ->
                    (0 until group.length).filter { index ->
                        val format = group.getTrackFormat(index)
                        group.isTrackSupported(index) && format.width in 1..1920 && format.height in 1..1080 &&
                            format.colorInfo?.colorTransfer !in setOf(C.COLOR_TRANSFER_ST2084, C.COLOR_TRANSFER_HLG)
                    }.map { group to it }
                }.maxByOrNull { (group, index) -> group.getTrackFormat(index).let { it.width * it.height } }
                if (error.errorCode in 4000..4999 && error is androidx.media3.exoplayer.ExoPlaybackException && error.rendererFormat?.sampleMimeType?.startsWith("video/") == true && currentId.isNotBlank() && downgradedMediaId != currentId && lowerSupported != null &&
                    itemDomain == "vod") {
                    downgradedMediaId = currentId
                    selector.parameters = selector.buildUponParameters().clearOverridesOfType(C.TRACK_TYPE_VIDEO)
                        .setOverrideForType(androidx.media3.common.TrackSelectionOverride(lowerSupported.first.mediaTrackGroup, listOf(lowerSupported.second)))
                        .setMaxVideoSize(1920, 1080).setMaxVideoBitrate(12_000_000).setExceedVideoConstraintsIfNecessary(false)
                        .setPreferredVideoMimeTypes("video/avc").build()
                    player.prepare()
                    return
                }
                val httpStatus = liveHttpStatus(error)
                // 若当前播放失败（过期直链/HTTP 错误/解封装异常），立即失效该条目的短期解析缓存，确保重试或重进重新解析。
                currentItem?.mediaMetadata?.extras?.let { errExtras ->
                    val errMedia = errExtras.getString("media")?.let { runCatching { readPlaybackMedia(it) }.getOrNull() }
                    val errSrc = errMedia?.let { cachedSources.get(it.sourceId) ?: store.source(it.sourceId) }
                    if (errSrc != null) {
                        val errLine = errExtras.getString("line").orEmpty()
                        val errEp = originalEpisode(currentItem)
                        recentResolvedPlayback.remove(stableId(errSrc.id, errSrc.configDigest, errLine, errEp.url))
                    }
                }
                // 同集画质阶梯降档（P0-2）：先在同集候选（4K 原画 -> 1080P -> 720P -> 回环代理去壳直链兜底）内降档，耗尽后再跨线路切换。
                val currentUri = currentItem?.localConfiguration?.uri?.toString().orEmpty()
                val baseResolved = if (currentId.isNotBlank()) {
                    resolvedPlayback.get(currentId) ?: resolvedPlaybackByUrl.get(currentUri)
                } else null
                if (itemDomain == "vod" && currentItem != null && player.playWhenReady &&
                    baseResolved != null && baseResolved.qualityCandidates.size > 1
                ) {
                    val curQualityIdx = qualityCandidateIndices[currentId] ?: 0
                    val nextQuality = selectNextQualityCandidate(
                        candidates = baseResolved.qualityCandidates,
                        currentIndex = curQualityIdx,
                        errorCode = error.errorCode,
                        httpStatus = httpStatus,
                        unrecognizedContainer = unrecognizedContainer,
                    )
                    val index = player.currentMediaItemIndex
                    if (nextQuality != null && index in 0 until player.mediaItemCount) {
                        val (nextIdx, nextCandidate) = nextQuality
                        qualityCandidateIndices[currentId] = nextIdx
                        containerFallbackMediaId = ""
                        containerFallbackStage = 0
                        val savedPos = player.currentPosition.coerceAtLeast(0L)
                        val mergedHeaders = if (nextCandidate.headers.isNotEmpty()) nextCandidate.headers else baseResolved.headers
                        val updatedResolved = baseResolved.copy(url = nextCandidate.url, headers = mergedHeaders)
                        resolvedPlayback.put(currentId, updatedResolved)
                        resolvedPlaybackByUrl.put(nextCandidate.url, updatedResolved)
                        val src = currentItem.mediaMetadata.extras?.getString("media")
                            ?.let { runCatching { readPlaybackMedia(it) }.getOrNull() }
                            ?.let { cachedSources.get(it.sourceId) ?: store.source(it.sourceId) }
                        preparedSourceHeaders.put(currentId, SourceHttpRedirects.playbackHeaders(src, nextCandidate.url))
                        val nextLabel = nextCandidate.label.ifBlank { if (nextCandidate.fallbackOnly) "直链兜底" else "备用画质" }
                        val noticedExtras = Bundle(currentItem.mediaMetadata.extras ?: Bundle()).apply {
                            putString("nextNotice", "当前画质不可用，已切换至「$nextLabel」")
                        }
                        val nextItem = currentItem.buildUpon()
                            .setUri(nextCandidate.url)
                            .setMimeType(null)
                            .setMediaMetadata(currentItem.mediaMetadata.buildUpon().setExtras(noticedExtras).build())
                            .build()
                        android.util.Log.i("FreedeskPlayback", "vod quality fallback idx=$curQualityIdx->$nextIdx label=$nextLabel fallbackOnly=${nextCandidate.fallbackOnly} code=${error.errorCodeName} mediaId=${currentId.take(12)}")
                        val rebuiltQueue = (0 until player.mediaItemCount).map { pos ->
                            if (pos == index) nextItem else player.getMediaItemAt(pos)
                        }
                        player.setMediaItems(rebuiltQueue, index, savedPos)
                        player.prepare()
                        player.play()
                        return
                    }
                }
                // 点播（VOD）网络/HTTP/代理瞬断或签名过期：自动原位重连 + 静默重新解析续播（最多 2 次）。
                val unresolvableHost = generateSequence<Throwable>(error) { it.cause }.take(8).any { it is java.net.UnknownHostException }
                val savedPos = player.currentPosition.coerceAtLeast(0L)
                val startupLineFallbackEligible = shouldTriggerVodStartupLineFallback(
                    errorCode = error.errorCode,
                    unrecognizedContainer = unrecognizedContainer,
                    httpStatus = httpStatus,
                    unresolvableHost = unresolvableHost,
                )
                val parsedSourceMedia = currentItem?.mediaMetadata?.extras?.getString("media")
                    ?.let { runCatching { readPlaybackMedia(it) }.getOrNull() }
                val hasFallbackLines = parsedSourceMedia != null && parsedSourceMedia.lines.size > 1
                val skipReconnectForLineFallback = shouldSkipVodReconnectForLineFallback(
                    currentPositionMs = savedPos,
                    hasFallbackLines = hasFallbackLines,
                    errorCode = error.errorCode,
                    unrecognizedContainer = unrecognizedContainer,
                    httpStatus = httpStatus,
                    unresolvableHost = unresolvableHost,
                )
                val fatalHttpNoReconnect = httpStatus in setOf(401, 403, 410) || (httpStatus == 404 && savedPos <= 0L)
                var reconnectExhausted = false
                if (itemDomain == "vod" && currentItem != null && player.playWhenReady &&
                    error.errorCode in 2000..2999 && !fatalHttpNoReconnect && !skipReconnectForLineFallback
                ) {
                    val attempts = vodAutoReconnectAttempts.compute(currentId) { _, prev -> (prev ?: 0) + 1 } ?: 1
                    if (attempts <= 2) {
                        val index = player.currentMediaItemIndex
                        android.util.Log.w("FreedeskPlayback", "vod network error code=${error.errorCodeName} http=$httpStatus attempt=$attempts/2 pos=$savedPos")
                        if (attempts == 1 && httpStatus == null) {
                            if (savedPos > 0L) player.seekTo(savedPos)
                            player.prepare()
                            player.play()
                            return
                        }
                        if (vodRecoveryJob?.isActive != true) {
                            val extras = currentItem.mediaMetadata.extras
                            val payload = extras?.getString("media")
                            val rawEpisode = originalEpisode(currentItem)
                            val lineName = extras?.getString("line").orEmpty()
                            vodRecoveryJob = scope.launch {
                                try {
                                    delay(if (attempts == 1) 400L else 800L)
                                    val sourceMedia = payload?.let { runCatching { readPlaybackMedia(it) }.getOrNull() }
                                    val rebuilt = if (sourceMedia != null) {
                                        // 必须复用当前 currentId 作为 queueId，否则每次重连都会生成新 UUID 导致重连计数器永远重置为 1/2 死循环。
                                        resolveItem(buildPlaybackItem(sourceMedia, rawEpisode, lineName, payload, queueId = currentId), sourceMedia, forceFreshResolve = true)
                                    } else currentItem
                                    if (player.currentMediaItem?.mediaId != currentId) return@launch
                                    val noticedExtras = Bundle(rebuilt.mediaMetadata.extras ?: Bundle()).apply {
                                        putString("nextNotice", "网络波动，已自动重连续播")
                                    }
                                    val updated = rebuilt.buildUpon()
                                        .setMediaMetadata(rebuilt.mediaMetadata.buildUpon().setExtras(noticedExtras).build())
                                        .build()
                                    if (index in 0 until player.mediaItemCount && player.getMediaItemAt(index).mediaId == currentId) {
                                        val rebuiltQueue = (0 until player.mediaItemCount).map { pos ->
                                            if (pos == index) updated else player.getMediaItemAt(pos)
                                        }
                                        player.setMediaItems(rebuiltQueue, index, savedPos)
                                    } else {
                                        player.setMediaItem(updated, savedPos)
                                    }
                                    player.prepare()
                                    player.play()
                                    return@launch
                                } catch (err: CancellationException) {
                                    throw err
                                } catch (_: Throwable) {
                                    // 静默重连失败则回落下方标准错误上报。
                                }
                            }
                            return
                        }
                    } else {
                        reconnectExhausted = true
                        vodAutoReconnectAttempts.remove(currentId)
                    }
                }
                // 点播（VOD）自动换线：
                // 1) 首帧即遇到不可解封装/畸形清单载荷、失效域名或 401/403/404/410 拒访时直接秒切下一条可用线路；
                // 2) 原位重连 2 次耗尽后（含超时/5xx/播放中途断流）自动携带当前进度切至备用线路续播。
                val lineFallbackEligible = shouldFallbackVodLineAfterError(
                    currentPositionMs = savedPos,
                    startupLineFallbackEligible = startupLineFallbackEligible,
                    reconnectExhausted = reconnectExhausted,
                    errorCode = error.errorCode,
                )
                if (itemDomain == "vod" && currentItem != null && player.playWhenReady &&
                    vodRecoveryJob?.isActive != true && lineFallbackEligible
                ) {
                    val extras = currentItem.mediaMetadata.extras
                    val payload = extras?.getString("media")
                    val rawEpisode = originalEpisode(currentItem)
                    val lineName = extras?.getString("line").orEmpty()
                    val sourceMedia = parsedSourceMedia
                    if (sourceMedia != null && payload != null && sourceMedia.lines.size > 1) {
                        val tried = vodFailedPlaybackLines.computeIfAbsent(sourceMedia.id) { java.util.Collections.synchronizedSet(mutableSetOf()) }
                        tried.add(lineName)
                        val candidates = prioritizeVodFallbackLines(sourceMedia, lineName, rawEpisode, triedLines = tried, maxCandidates = 3)
                        if (candidates.isNotEmpty() && tried.size <= 4) {
                            val index = player.currentMediaItemIndex
                            vodAutoReconnectAttempts.remove(currentId)
                            vodRecoveryJob = scope.launch {
                                for ((altLine, altEp) in candidates) {
                                    tried.add(altLine)
                                    val rebuilt = runCatching {
                                        resolveItem(buildPlaybackItem(sourceMedia, altEp, altLine, payload), sourceMedia)
                                    }.getOrNull() ?: continue
                                    if (player.currentMediaItem?.mediaId != currentId) return@launch
                                    val switchNotice = if (savedPos > 0L) {
                                        "原线路「$lineName」连接中断，已自动切换至「$altLine」续播"
                                    } else {
                                        "原线路「$lineName」无法播放，已自动切换至「$altLine」"
                                    }
                                    val noticedExtras = Bundle(rebuilt.mediaMetadata.extras ?: Bundle()).apply {
                                        putString("nextNotice", switchNotice)
                                    }
                                    val updated = rebuilt.buildUpon()
                                        .setMediaMetadata(rebuilt.mediaMetadata.buildUpon().setExtras(noticedExtras).build())
                                        .build()
                                    android.util.Log.i("FreedeskPlayback", "vod line fallback from=$lineName to=$altLine pos=$savedPos http=$httpStatus mediaId=${currentId.take(12)}")
                                    if (index in 0 until player.mediaItemCount && player.getMediaItemAt(index).mediaId == currentId) {
                                        val rebuiltQueue = (0 until player.mediaItemCount).map { pos ->
                                            if (pos == index) updated else player.getMediaItemAt(pos)
                                        }
                                        player.setMediaItems(rebuiltQueue, index, savedPos)
                                    } else {
                                        player.setMediaItem(updated, savedPos)
                                    }
                                    player.prepare()
                                    player.play()
                                    return@launch
                                }
                                // 全部备用线路也无法解析时，如实上报原始错误给播放器页面。
                                val fallbackStage = when (error.errorCode) {
                                    in 2000..2999 -> PlaybackFailureStage.MEDIA_HTTP
                                    in 3000..3999 -> PlaybackFailureStage.MANIFEST
                                    in 4000..4999 -> PlaybackFailureStage.DECODER
                                    else -> PlaybackFailureStage.PLAYER
                                }
                                val statusSuffix = httpStatus?.let { " · HTTP $it" }.orEmpty()
                                session?.let { active -> active.connectedControllers.forEach { controller ->
                                    active.sendError(controller, androidx.media3.session.SessionError(androidx.media3.session.SessionError.ERROR_NOT_SUPPORTED,
                                        "${fallbackStage.name} · ${fallbackStage.label} · ${error.errorCodeName}$statusSuffix"))
                                } }
                            }
                            return
                        }
                    }
                }
                val stage = when (error.errorCode) {
                    in 2000..2999 -> PlaybackFailureStage.MEDIA_HTTP
                    in 3000..3999 -> PlaybackFailureStage.MANIFEST
                    in 4000..4999 -> PlaybackFailureStage.DECODER
                    else -> PlaybackFailureStage.PLAYER
                }
                val statusSuffix = httpStatus?.let { " · HTTP $it" }.orEmpty()
                val summary = "${stage.name} · ${stage.label} · ${error.errorCodeName}$statusSuffix"
                val isLiveCurrent = player.currentMediaItem?.mediaMetadata?.extras?.getString("domain") == "live"
                if (isLiveCurrent) {
                    // 直播优先自动切入备选线路，仅当全部线路耗尽后才向 UI 发送错误提示，消除换线报错闪烁。
                    recoverLive(
                        resetWindow = error.errorCode == androidx.media3.common.PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW,
                        denied = httpStatus in setOf(401, 403),
                        errorSummary = summary,
                    )
                } else {
                    session?.let { active -> active.connectedControllers.forEach { controller ->
                        active.sendError(controller, androidx.media3.session.SessionError(androidx.media3.session.SessionError.ERROR_NOT_SUPPORTED, summary))
                    } }
                }
            }
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                if (isPlaying && player.playbackState == Player.STATE_READY) {
                    player.currentMediaItem?.let { item ->
                        vodAutoReconnectAttempts.remove(item.mediaId)
                        item.mediaMetadata.extras?.getString("mediaId")?.takeIf { it.isNotBlank() }?.let { vodFailedPlaybackLines.remove(it) }
                    }
                }
                savePosition()
                syncRuntimePlaybackState(player)
            }
            override fun onEvents(player: Player, events: Player.Events) {
                val observed = player.currentMediaItem
                if (nextJob != null && observed?.mediaId != pendingNext) {
                    nextJob?.cancel(); nextJob = null; pendingNext = ""
                }
                if (observed?.mediaMetadata?.extras?.getString("domain") == "live") liveRoutes().observe(observed)
                else liveRouting?.observe(null)
                pendingMediaChange?.let { change ->
                    val expected = change.expected
                    if (!change.acknowledgementQueued && expected != null && events.containsAny(Player.EVENT_TIMELINE_CHANGED, Player.EVENT_MEDIA_ITEM_TRANSITION, Player.EVENT_POSITION_DISCONTINUITY)) {
                        val actual = (0 until player.mediaItemCount).map { player.getMediaItemAt(it).let { item -> item.mediaId to item.localConfiguration?.uri.toString() } }
                        if (if (expected.isEmpty()) actual.isEmpty() else actual.containsAll(expected)) {
                            change.acknowledgementQueued = true
                            // Complete after this native event batch, including queued prepare/play.
                            mainHandler.post { if (pendingMediaChange === change) pendingMediaChange = null; change.applied.complete(Unit) }
                        }
                    }
                }
                syncRuntimeLeases()
                if (player.mediaItemCount == 0 && pendingMediaChange == null && pendingMediaJob?.isActive != true) {
                    resolvedPlayback.evictAll()
                    resolvedPlaybackByUrl.evictAll()
                    qualityCandidateIndices.clear()
                }
                if (restoring) return
                if (player.mediaItemCount == 0) {
                    if (!videoExitQueued && domain in setOf("vod", "live")) {
                        queuePositionWrite(StopVideo(null, PlaybackRestoreStore.captureTime()))
                    }
                    videoExitQueued = false
                }
                if (events.containsAny(Player.EVENT_TIMELINE_CHANGED, Player.EVENT_MEDIA_ITEM_TRANSITION,
                        Player.EVENT_PLAY_WHEN_READY_CHANGED, Player.EVENT_POSITION_DISCONTINUITY,
                        Player.EVENT_REPEAT_MODE_CHANGED, Player.EVENT_SHUFFLE_MODE_ENABLED_CHANGED)) changed = true
                if (events.containsAny(Player.EVENT_TIMELINE_CHANGED, Player.EVENT_MEDIA_ITEM_TRANSITION,
                        Player.EVENT_POSITION_DISCONTINUITY, Player.EVENT_PLAY_WHEN_READY_CHANGED, Player.EVENT_PLAYBACK_STATE_CHANGED)) savePosition()
                val nextDomain = player.currentMediaItem?.mediaMetadata?.extras?.getString("domain").orEmpty()
                if (domain == "music" && player.mediaItemCount == 0) saveMusicQueue()
                if (nextDomain != domain) {
                    domain = nextDomain
                    // Playback modes belong to music, never to a video or live stream.
                    player.repeatMode = if (domain == "music") savedMusic?.repeatMode ?: Player.REPEAT_MODE_OFF else Player.REPEAT_MODE_OFF
                    player.shuffleModeEnabled = domain == "music" && savedMusic?.shuffle == true
                    if (domain == "music") savedMusic?.let { saved ->
                        val ids = (0 until player.mediaItemCount).map { player.getMediaItemAt(it).mediaId }.toSet()
                        if (ids == saved.queue.map { it.id }.toSet()) musicPlayer.restoreNavigation(saved.navigation)
                    }
                }
                pendingMusicNavigation?.let { navigation ->
                    pendingMusicNavigation = null
                    if (domain == "music") musicPlayer.restoreNavigation(navigation)
                }
                if (domain == "vod") {
                    // Keep only the current and next episode: large source payloads must not
                    // be duplicated into an unbounded MediaSession/Binder playlist.
                    if (player.currentMediaItemIndex > 0) player.removeMediaItems(0, player.currentMediaItemIndex)
                    if (player.isPlaying) queueNextEpisode(player)
                }
                saveMusicQueue()
            }
        })
        scope.launch {
            PlaybackPreferences.autoNextRevision.drop(1).collect {
                if (domain == "vod" && player.currentMediaItem != null) {
                    if (playbackPreferences[PlaybackPreferences.autoNext]) {
                        queueNextEpisode(player)
                    } else {
                        nextJob?.cancel(); nextJob = null; pendingNext = ""; failedNext = ""; withoutNext = ""
                        val firstAfterCurrent = player.currentMediaItemIndex + 1
                        if (player.mediaItemCount > firstAfterCurrent) player.removeMediaItems(firstAfterCurrent, player.mediaItemCount)
                    }
                }
            }
        }
        scope.launch {
            val saved = withContext(Dispatchers.IO) { runCatching { store.musicSession() }.getOrNull() }
            if (savedMusic == null) savedMusic = saved
            val lastDomain = PlaybackRestoreStore.lastDomain(this@PlaybackService)
            if (!changed && lastDomain in setOf("vod", "live")) {
                val restore = withContext(Dispatchers.IO) {
                    val snapshot = PlaybackRestoreStore.snapshot(this@PlaybackService)
                    if (snapshot == null || snapshot.domain != lastDomain || !snapshot.fresh()) return@withContext null
                    val history = store.history(snapshot.mediaId) ?: return@withContext null
                    if (history.episode != snapshot.episodeName || history.line != snapshot.lineName) return@withContext null
                    val media = history.media
                    if (media.sourceId != snapshot.sourceId || media.domain != snapshot.domain) return@withContext null
                    var revision = 0
                    if (media.sourceId !in setOf("local", "nas", "webdav")) {
                        val source = store.source(media.sourceId) ?: return@withContext null
                        if (!source.enabled || !source.supported || source.configDigest != snapshot.sourceDigest) return@withContext null
                        if (snapshot.domain == "live" && source.kind != -1 || snapshot.domain == "vod" && source.kind == -1) return@withContext null
                        if (snapshot.domain == "live") revision = store.activeRevision(source.origin)
                    }
                    val episode = snapshot.episode(media) ?: return@withContext null
                    val item = restoredPlaybackItem(media, snapshot, episode)
                    item.mediaMetadata.extras?.getString("media")?.let { playbackDescriptions.put(it, media) }
                    snapshot to if (snapshot.domain == "live") LiveRouting.bind(item, snapshot.sourceDigest, revision) else item
                }
                if (!changed && restore != null) {
                    restoring = true
                    try {
                        val (snapshot, restored) = restore
                        domain = snapshot.domain
                        player.setMediaItem(restored,
                            if (snapshot.domain == "live") 0 else snapshot.position)
                        player.playWhenReady = false
                    } finally { restoring = false }
                } else if (!changed) {
                    queuePositionWrite(StopVideo(null, PlaybackRestoreStore.captureTime()))
                }
            } else if (!changed && lastDomain in setOf("music", "") && saved != null && saved.queue.isNotEmpty()) {
                restoring = true
                savedMusic = saved
                domain = "music"
                val index = saved.queue.indexOfFirst { it.id == saved.currentId }.coerceAtLeast(0)
                player.setMediaItems(saved.queue.map { playbackItem(it.media, it.episode, it.line, it.id, it.removeAfterPlay) }, index, saved.position)
                player.repeatMode = saved.repeatMode
                player.shuffleModeEnabled = saved.shuffle
                musicPlayer.restoreNavigation(saved.navigation)
                // Restore the selection only. Preparing or playing requires a user's command.
                player.playWhenReady = false
                restoring = false
            }
            musicReady.complete(Unit)
        }
        scope.launch { while (isActive) { delay(5000); savePosition(); saveMusicQueue() } }
        scope.launch {
            while (isActive) {
                syncRuntimeLeases()
                session?.player?.let(::syncRuntimePlaybackState)
                for ((lease, owner) in runtimeLeases.entries.toList()) {
                    try {
                        (application as FreedeskApplication).sourceRuntime.call(owner.source, "leaseKeep", JSONObject().put("lease", lease))
                        leaseFailureCounts.remove(lease)
                    } catch (failure: CancellationException) {
                        throw failure
                    } catch (_: Exception) {
                        val fails = leaseFailureCounts.compute(lease) { _, prev -> (prev ?: 0) + 1 } ?: 1
                        if (fails >= 2) {
                            leaseFailureCounts.remove(lease)
                            runtimeLeases.remove(lease, owner)
                        }
                    }
                }
                delay(20_000)
            }
        }
        scope.launch {
            var bufferingSince = 0L
            var bufferingItem = ""
            while (isActive) {
                delay(1000)
                liveRouting?.tick()
                val item = player.currentMediaItem
                if (item?.mediaMetadata?.extras?.getString("domain") != "live" || !player.playWhenReady || player.playbackState != Player.STATE_BUFFERING) {
                    bufferingSince = 0; bufferingItem = ""; continue
                }
                val now = android.os.SystemClock.elapsedRealtime()
                if (bufferingSince == 0L || bufferingItem != item.mediaId) { bufferingSince = now; bufferingItem = item.mediaId }
                val elapsed = now - bufferingSince
                if (liveRouting?.shouldRecoverStall(item.mediaId, elapsed) ?: (elapsed >= 15_000)) {
                    recoverLive(resetWindow = true, stalled = true)
                    bufferingSince = now
                }
            }
        }
    }

    private fun syncRuntimePlaybackState(player: Player) {
        val state = player.playbackState
        val item = player.currentMediaItem
        val uri = item?.localConfiguration?.uri?.toString().orEmpty()
        val resolved = item?.let { resolvedPlayback.get(it.mediaId) ?: resolvedPlaybackByUrl.get(uri) }
        val active = item != null &&
            player.playerError == null &&
            state in setOf(Player.STATE_BUFFERING, Player.STATE_READY) &&
            (resolved?.lease?.isNotBlank() == true || (resolved != null && isLoopbackProxyUrl(uri)))
        (application as FreedeskApplication).sourceRuntime.setPlaybackActive(active)
    }

    private fun syncRuntimeLeases() {
        val player = session?.player ?: return
        val active = if (player.playbackState == Player.STATE_ENDED || player.playerError != null) emptySet() else
            (0 until player.mediaItemCount).mapNotNull { resolvedPlayback.get(player.getMediaItemAt(it).mediaId)?.lease?.takeIf(String::isNotBlank) }.toSet()
        val now = android.os.SystemClock.elapsedRealtime()
        runtimeLeases.forEach { (lease, owner) ->
            if (lease in active) {
                owner.used = true
                owner.retiredAt = 0L
            } else if (owner.used) {
                if (owner.retiredAt == 0L) {
                    owner.retiredAt = now
                } else if (now - owner.retiredAt >= 60_000L) {
                    if (runtimeLeases.remove(lease, owner)) (application as FreedeskApplication).sourceRuntime.release(owner.source, lease)
                }
            } else if (now - owner.created >= 60_000L) {
                if (runtimeLeases.remove(lease, owner)) (application as FreedeskApplication).sourceRuntime.release(owner.source, lease)
            }
        }
    }

    private fun loadErrorPolicy(live: Boolean) = object : DefaultLoadErrorHandlingPolicy(if (live) 1 else 4) {
        override fun getRetryDelayMsFor(errorInfo: androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy.LoadErrorInfo): Long {
            if (live) {
                val http = liveHttpStatus(errorInfo.exception)
                if (http in setOf(401, 403, 404, 410, 451, 500, 502, 503)) return C.TIME_UNSET
                val fastFailNet = generateSequence<Throwable>(errorInfo.exception) { it.cause }.take(8).any {
                    it is java.net.UnknownHostException || it is javax.net.ssl.SSLHandshakeException
                }
                if (fastFailNet) return C.TIME_UNSET
                return if (errorInfo.errorCount <= 1) 300L else C.TIME_UNSET
            }
            val denied = generateSequence<Throwable>(errorInfo.exception) { it.cause }.take(10).any {
                it is com.hierynomus.mssmb2.SMBApiException && it.statusCode in setOf(0xc000006dL, 0xc0000022L, 0xc000006aL, 0xc0000234L)
            }
            return if (denied) C.TIME_UNSET else super.getRetryDelayMsFor(errorInfo)
        }
    }

    private fun liveHttpStatus(error: Throwable): Int? = generateSequence(error) { it.cause }.take(10)
        .filterIsInstance<androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException>().firstOrNull()?.responseCode
    private data class RawQueuedSong(val id: String, val payload: String, val episodeName: String, val episodeUrl: String, val line: String, val removeAfterPlay: Boolean)

    private fun saveMusicQueue() {
        val player = session?.player ?: return
        if (domain != "music") return
        val rawItems = (0 until player.mediaItemCount).mapNotNull { index ->
            val item = player.getMediaItemAt(index)
            val extras = item.mediaMetadata.extras ?: return@mapNotNull null
            if (extras.getString("domain") != "music") return@mapNotNull null
            val payload = extras.getString("media") ?: return@mapNotNull null
            RawQueuedSong(
                id = item.mediaId,
                payload = payload,
                episodeName = extras.getString("episode").orEmpty(),
                episodeUrl = item.localConfiguration?.uri?.toString().orEmpty(),
                line = extras.getString("line").orEmpty(),
                removeAfterPlay = extras.getBoolean("removeAfterPlay"),
            )
        }
        val currentId = player.currentMediaItem?.mediaId.orEmpty()
        val position = player.currentPosition.coerceAtLeast(0)
        val repeatMode = player.repeatMode
        val shuffle = player.shuffleModeEnabled
        val navigation = musicPlayer.navigationSnapshot()
        val capturedAt = PlaybackRestoreStore.captureTime()
        persistenceScope.launch {
            val queue = rawItems.mapNotNull { raw ->
                val media = runCatching { Media.from(JSONObject(raw.payload)) }.getOrNull() ?: return@mapNotNull null
                QueuedSong(raw.id, media, Episode(raw.episodeName, raw.episodeUrl), raw.line, raw.removeAfterPlay)
            }
            val snapshot = MusicSessionState(queue, currentId, position, repeatMode, shuffle, navigation)
            savedMusic = snapshot
            snapshots.trySend(MusicCheckpoint(snapshot, capturedAt))
        }
    }
    private fun capturePosition(player: Player, item: MediaItem): PositionCheckpoint? {
        val extras = item.mediaMetadata.extras ?: return null
        val payload = extras.getString("media") ?: return null
        return PositionCheckpoint(payload, originalEpisode(item), extras.getString("line").orEmpty(),
            player.currentPosition, player.duration, item.mediaId, player.isPlaying, PlaybackRestoreStore.captureTime())
    }
    private fun savePosition() {
        val player = session?.player ?: return
        val item = player.currentMediaItem ?: return
        if (!videoExitQueued || item.mediaMetadata.extras?.getString("domain") == "music") {
            capturePosition(player, item)?.let(::queuePositionWrite)
        }
    }
    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? =
        if (controllerInfo.packageName == packageName || controllerInfo.isTrusted) session else null
    override fun onDestroy() {
        // Read player state on its application thread before releasing it. Do not
        // block this thread waiting for disk; closing channels drains their last value.
        savePosition()
        saveMusicQueue()
        runtimeLeases.forEach { (lease, owner) -> (application as FreedeskApplication).sourceRuntime.release(owner.source, lease) }
        runtimeLeases.clear()
        (application as FreedeskApplication).sourceRuntime.setPlaybackActive(false)
        resolvedPlayback.evictAll()
        resolvedPlaybackByUrl.evictAll()
        qualityCandidateIndices.clear()
        if (::equalizer.isInitialized) equalizer.close()
        liveRecovery?.cancel()
        dvFirstFrameWatchJob?.cancel()
        dvFirstFrameWatchJob = null
        DvDynamicL1Bus.queue.clear()
        liveRouting?.close()
        session?.run { player.release(); release() }
        session = null
        scope.cancel()
        snapshots.close()
        positionWriteSignal.close()
        persistenceScope.launch {
            persistenceJobs.joinAll()
            persistenceScope.cancel()
        }
        super.onDestroy()
    }
    internal companion object {
        internal val playbackStats = PlaybackStats()
    }
}

/** Process-wide playback counters for the player info panel; values reset with the process. */
internal class PlaybackStats {
    val renderedFrames = java.util.concurrent.atomic.AtomicLong()
    val droppedFrames = java.util.concurrent.atomic.AtomicLong()
}

const val ENQUEUE_MUSIC = "com.freedesk.tv.ENQUEUE_MUSIC"
const val EDIT_MUSIC_QUEUE = "com.freedesk.tv.EDIT_MUSIC_QUEUE"
const val RESTORE_MUSIC = "com.freedesk.tv.RESTORE_MUSIC"
const val PLAYBACK_DIAGNOSTICS = "com.freedesk.tv.PLAYBACK_DIAGNOSTICS"
internal const val STOP_VIDEO_PLAYBACK = "com.freedesk.tv.STOP_VIDEO_PLAYBACK"
internal const val PREFETCH_PLAYBACK = "com.freedesk.tv.PREFETCH_PLAYBACK"
const val MUSIC_EQUALIZER_STATUS = "com.freedesk.tv.MUSIC_EQUALIZER_STATUS"
const val MUSIC_EQUALIZER_SET = "com.freedesk.tv.MUSIC_EQUALIZER_SET"
internal const val LIVE_ROUTE_ACTION = "com.freedesk.tv.LIVE_ROUTE_ACTION"
internal const val RELOAD_DV_PIPELINE = "com.freedesk.tv.RELOAD_DV_PIPELINE"

internal fun livePlaybackItem(media: Media, episode: Episode, line: String, automatic: Boolean = true): MediaItem {
    val item = playbackItem(media, episode, line)
    return item.buildUpon().setMediaMetadata(item.mediaMetadata.buildUpon().setExtras(Bundle(item.mediaMetadata.extras).apply {
        putBoolean("liveAutoSelect", automatic)
        putBoolean("liveLocked", !automatic)
    }).build()).build()
}

internal fun retryLiveItem(media: Media, episode: Episode, line: String): MediaItem =
    if (LiveRouting.state.value?.let { it.channelId == media.id && it.locked } == true)
        livePlaybackItem(media, episode, line, automatic = false)
    else playbackItem(media, episode, line)

fun playbackItem(media: Media, episode: Episode, line: String = "", queueId: String = java.util.UUID.randomUUID().toString(), removeAfterPlay: Boolean = false, restoredSession: Boolean = false): MediaItem =
    buildPlaybackItem(media, episode, line, media.json().toString(), queueId, removeAfterPlay, restoredSession)

private fun buildPlaybackItem(media: Media, episode: Episode, line: String, payload: String, queueId: String = java.util.UUID.randomUUID().toString(),
    removeAfterPlay: Boolean = false, restoredSession: Boolean = false): MediaItem = MediaItem.Builder()
    .setMediaId(queueId)
    .setUri(episode.url)
    .apply { media.segment?.let { segment ->
        require(media.domain == "music") { "CUE 片段仅可用于音乐" }
        setClippingConfiguration(MediaItem.ClippingConfiguration.Builder().setStartPositionMs(segment.startMs).setEndPositionMs(segment.endMs).build())
    } }
    .setMediaMetadata(MediaMetadata.Builder().setTitle(media.title).setSubtitle(episode.name)
        .setExtras(Bundle().apply {
            putString("media", payload)
            putString("libraryMediaId", media.id)
            putString("librarySourceId", media.sourceId)
            putString("episode", episode.name)
            putString("line", line)
            putString("domain", media.domain)
            putBoolean("removeAfterPlay", removeAfterPlay)
            putBoolean("processRestored", restoredSession)
        }).build())
    .build()

internal fun panCloudFamily(lineName: String, episodeUrl: String = ""): String {
    val combined = "${lineName.lowercase()} ${episodeUrl.lowercase()}"
    return when {
        "夸克" in combined || "夸夸" in combined || "誇克" in combined || "誇誇" in combined || "quark" in combined -> "quark"
        "uc" in combined || "优视" in combined || "优c" in combined -> "uc"
        "115" in combined -> "115"
        "百度" in combined || "百毒" in combined || "度盘" in combined || "baidu" in combined -> "baidu"
        "阿里" in combined || "阿狸" in combined || "ali" in combined -> "ali"
        "天翼" in combined || "189" in combined || "cloud189" in combined -> "tianyi"
        "迅雷" in combined || "讯雷" in combined || "讯蕾" in combined || "迅蕾" in combined || "xunlei" in combined -> "xunlei"
        "移动" in combined || "139" in combined || "caiyun" in combined -> "yidong"
        "pikpak" in combined -> "pikpak"
        else -> ""
    }
}

/**
 * 筛选并排优先级的点播备用容灾线路：
 * 当主线为网盘（含谐音/繁体变体）且失败时，跳过同网盘家族重复线路，优先尝试非网盘直连线路，
 * 且扫描全量线路避免排在多条网盘线之后的直连播放线（如第 5 条 BD5 播放）被提前截断。
 */
internal fun prioritizeVodFallbackLines(
    media: Media,
    currentLine: String,
    currentEpisode: Episode,
    triedLines: Set<String> = emptySet(),
    maxCandidates: Int = 4,
): List<Pair<String, Episode>> {
    val all = vodFallbackLineCandidates(media, currentLine, currentEpisode, maxCandidates = maxOf(media.lines.size, maxCandidates))
        .filter { (altLine, _) -> altLine !in triedLines }
    if (all.isEmpty()) return emptyList()
    val primaryFamily = panCloudFamily(currentLine, currentEpisode.url)
    if (primaryFamily.isBlank()) return all.take(maxCandidates)
    val directLines = mutableListOf<Pair<String, Episode>>()
    val otherCloudLines = mutableListOf<Pair<String, Episode>>()
    val seenFamilies = mutableSetOf(primaryFamily)
    for (entry in all) {
        val family = panCloudFamily(entry.first, entry.second.url)
        if (family.isBlank()) {
            directLines += entry
        } else if (seenFamilies.add(family)) {
            otherCloudLines += entry
        }
    }
    return (directLines + otherCloudLines).take(minOf(maxCandidates, 3))
}

internal fun selectNextQualityCandidate(
    candidates: List<PlaybackQualityCandidate>,
    currentIndex: Int,
    errorCode: Int,
    httpStatus: Int?,
    unrecognizedContainer: Boolean,
): Pair<Int, PlaybackQualityCandidate>? {
    if (candidates.size <= 1 || currentIndex !in candidates.indices) return null
    val current = candidates[currentIndex]
    val isDecoderError = errorCode in 4000..4999
    val isHttpError = errorCode == androidx.media3.common.PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS &&
        httpStatus in setOf(401, 403, 404, 410)
    val isProxyUnreachable = errorCode in setOf(
        androidx.media3.common.PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
        androidx.media3.common.PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT,
    ) || (httpStatus != null && httpStatus in 500..599) ||
        (current.isLoopbackProxy && errorCode in 2000..2999 && httpStatus !in setOf(401, 403, 404, 410))
    val isParsingError = unrecognizedContainer || errorCode in setOf(
        androidx.media3.common.PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED,
        androidx.media3.common.PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED,
        androidx.media3.common.PlaybackException.ERROR_CODE_PARSING_MANIFEST_MALFORMED,
        androidx.media3.common.PlaybackException.ERROR_CODE_PARSING_MANIFEST_UNSUPPORTED,
    )
    if (!isDecoderError && !isHttpError && !isParsingError && !isProxyUnreachable) return null
    for (idx in (currentIndex + 1) until candidates.size) {
        val candidate = candidates[idx]
        if (candidate.fallbackOnly) {
            // 安全门槛：去壳直链兜底仅在当前候选为回环代理且失败属于代理不可达/超时/5xx 时激活。
            if (current.isLoopbackProxy && isProxyUnreachable) return idx to candidate
            continue
        }
        return idx to candidate
    }
    return null
}

internal fun shouldTriggerVodStartupLineFallback(
    errorCode: Int,
    unrecognizedContainer: Boolean,
    httpStatus: Int?,
    unresolvableHost: Boolean,
): Boolean = unrecognizedContainer ||
    httpStatus in setOf(401, 403, 404, 410) ||
    unresolvableHost ||
    errorCode in setOf(
        androidx.media3.common.PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED,
        androidx.media3.common.PlaybackException.ERROR_CODE_PARSING_MANIFEST_MALFORMED,
        androidx.media3.common.PlaybackException.ERROR_CODE_PARSING_MANIFEST_UNSUPPORTED,
    )

/** 首帧即遇到明确坏链（401/403/404/410、域名失效、容器/清单畸形）且有备用线时，直接跳过原位重连秒切下一线路。 */
internal fun shouldSkipVodReconnectForLineFallback(
    currentPositionMs: Long,
    hasFallbackLines: Boolean,
    errorCode: Int,
    unrecognizedContainer: Boolean,
    httpStatus: Int?,
    unresolvableHost: Boolean,
): Boolean = currentPositionMs <= 0L && hasFallbackLines &&
    shouldTriggerVodStartupLineFallback(errorCode, unrecognizedContainer, httpStatus, unresolvableHost)

/** 触发跨线路自动容灾：首帧致命坏链立即换线；原位重连耗尽（超时/5xx/中途断流）则携带进度切备用线续播。 */
internal fun shouldFallbackVodLineAfterError(
    currentPositionMs: Long,
    startupLineFallbackEligible: Boolean,
    reconnectExhausted: Boolean,
    errorCode: Int,
): Boolean = (currentPositionMs <= 0L && startupLineFallbackEligible) ||
    (reconnectExhausted && (errorCode in 2000..2999 || errorCode in 3000..3999))

/** 4K 网盘原画线路的 playerContent 常需触发网盘转存与 GoProxy 预分配（耗时可达 15–25s），
 * 详情页静默自动预热反而会长期占满 :sources 线程并触发网盘并发风控，故仅对轻量直链/非网盘源自动预热。 */
internal fun shouldSkipAutoPrefetchPlayback(source: Source, lineName: String, episodeUrl: String): Boolean {
    if (source.kind != 3) return false
    if (panCloudFamily(lineName, episodeUrl).isNotBlank()) return true
    val lowerLine = lineName.lowercase()
    val lowerSrc = source.name.lowercase()
    return "原画" in lowerLine || "网盘" in lowerLine || "4k" in lowerLine ||
        "4k" in lowerSrc || "原盘" in lowerSrc || episodeUrl.endsWith(".iso", true)
}

internal data class PlaybackIdentity(val mediaId: String, val sourceId: String, val domain: String)

internal fun playbackIdentity(item: MediaItem?): PlaybackIdentity? {
    val extras = item?.mediaMetadata?.extras ?: return null
    val mediaId = extras.getString("libraryMediaId")
    val sourceId = extras.getString("librarySourceId")
    val domain = extras.getString("domain")
    if (mediaId != null && sourceId != null && domain != null) return PlaybackIdentity(mediaId, sourceId, domain)
    val payload = extras.getString("media") ?: return null
    return runCatching {
        val legacy = JSONObject(payload)
        PlaybackIdentity(legacy.getString("id"), legacy.optString("sourceId"), legacy.optString("domain", "vod"))
    }.getOrNull()
}

fun originalEpisode(item: MediaItem?): Episode = Episode(item?.mediaMetadata?.extras?.getString("episode").orEmpty(),
    item?.mediaMetadata?.extras?.getString("episodeUrl") ?: item?.localConfiguration?.uri?.toString().orEmpty())

private fun nextFailureNotice(item: MediaItem): MediaItem = item.buildUpon().setMediaMetadata(item.mediaMetadata.buildUpon()
    // MediaMetadata equality ignores extras; publish the visible status in a compared field too.
    .setSubtitle("${item.mediaMetadata.subtitle?.toString().orEmpty()} · 下一集解析失败")
    .setExtras(Bundle(item.mediaMetadata.extras).apply { putString("nextNotice", "下一集解析失败，当前集继续播放；可在选集重试") }).build()).build()

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
private class RoutingDataSource(private val standard: DataSource, private val smb: DataSource, private val webdav: DataSource) : DataSource {
    private var selected: DataSource = standard
    override fun addTransferListener(listener: TransferListener) { standard.addTransferListener(listener); smb.addTransferListener(listener); webdav.addTransferListener(listener) }
    override fun open(dataSpec: DataSpec): Long {
        selected = when (dataSpec.uri.scheme) { "smb" -> smb; "webdav+http", "webdav+https" -> webdav; else -> standard }
        return selected.open(dataSpec)
    }
    override fun read(buffer: ByteArray, offset: Int, length: Int) = selected.read(buffer, offset, length)
    override fun getUri() = selected.uri
    override fun getResponseHeaders() = selected.responseHeaders
    override fun close() = selected.close()
}


