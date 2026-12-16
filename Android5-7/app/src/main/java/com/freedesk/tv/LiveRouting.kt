package com.freedesk.tv

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Bundle
import android.os.SystemClock
import android.util.LruCache
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.exoplayer.ExoPlayer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

internal data class LiveLineView(val current: Boolean, val height: Int, val declaredHeight: Int,
    val connection: String, val probe: LiveSpeed.Sample?, val nextTunePreferred: Boolean)

internal data class LiveRoutingView(val channelId: String, val itemId: String, val routes: String, val strategy: LiveRouteStrategy, val locked: Boolean,
    val lines: List<LiveLineView>, val firstFrame: Boolean, val playing: Boolean, val detecting: Boolean, val message: String)

/** Main-thread state for the single native playback session. Network and source reads are suspending. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal class LiveRouting(
    private val context: Context,
    private val store: LibraryStore,
    private val player: ExoPlayer,
    private val scope: CoroutineScope,
    private val readDescription: (String) -> Media,
) {
    private val preferences = context.getSharedPreferences("live", Context.MODE_PRIVATE)
    private val repositories = context.getSharedPreferences("repository-scope", Context.MODE_PRIVATE)
    private val connectivity = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
    private fun currentNetwork(): Network? = if (android.os.Build.VERSION.SDK_INT >= 23) connectivity?.activeNetwork else null
    private data class Observation(val evidence: LiveRouteEvidence, val probe: LiveSpeed.Result? = null)
    private val memory = LruCache<String, Observation>(128)
    private val window = Timeline.Window()
    private var strategy = LiveRouteStrategy.entries.firstOrNull { it.name == preferences.getString("routeStrategy", "") }
        ?: LiveRouteStrategy.AUTOMATIC
    private data class Selection(val request: String, val media: Media, val digest: String, val revision: Int) {
        val lines = liveRouteEntries(media)
        val routes = liveRouteSet(media)
        val key = stableId(digest, revision.toString(), routes)
        val keys = lines.associate { (_, episode) -> episode.url to stableId(key, episode.url) }
        val attempts = mutableSetOf<String>()
        var itemId = ""
        var url = ""
        var locked = false
        var started = 0L
        var firstFrame = false
        var audioPlayed = false
        var reportedPlaying = false
        var invalidated = false
        var stableSince = 0L
        var bufferSince = 0L
        var bufferTotal = 0L
        var droppedFrames = 0
        var nextProbe = 0L
        var cursor = 0
        var message = ""
        val loadRates = ArrayDeque<Long>(5)
    }

    private var selection: Selection? = null
    private var network: Network? = null
    private var probeJob: Job? = null
    private var revisionWatch: Job? = null
    val attemptCount: Int get() = selection?.attempts?.size ?: 0
    private val repositoryListener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == "enabled_origins" || key == "origin") cancelProbe()
    }

    init { repositories.registerOnSharedPreferenceChangeListener(repositoryListener) }

    /** Initial ranking uses local observations only. Restoration and explicit manual selection keep their line. */
    fun initial(item: MediaItem, media: Media, source: Source, revision: Int): MediaItem {
        require(enabled(source)) { "直播来源已不在启用仓库内" }
        updateNetwork()
        val initial = Selection(item.mediaId, media, source.configDigest, revision)
        val choice = rank(initial, initial.lines).firstOrNull()
        val incoming = if (media.liveIdentityConflict || choice == null) item
            else playbackItem(media, choice.second, choice.first.name, queueId = item.mediaId)
        return bind(incoming, source.configDigest, revision)
    }

    fun observe(item: MediaItem?) {
        val extras = item?.mediaMetadata?.extras
        if (item == null || extras?.getString("domain") != "live") {
            if (selection != null) { cancelProbe(); selection = null; snapshots.value = null }
            return
        }
        val request = extras.getString("liveRequest") ?: item.mediaId
        var current = selection
        if (current?.request != request) {
            val payload = extras.getString("media") ?: return
            val media = runCatching { readDescription(payload) }.getOrNull() ?: return
            current = Selection(request, media, extras.getString("liveSourceDigest").orEmpty(), extras.getInt("liveRevision"))
            selection = current
            cancelProbe()
            updateNetwork()
        }
        if (current.itemId != item.mediaId) {
            cancelProbe()
            current.itemId = item.mediaId
            current.url = item.localConfiguration?.uri?.toString().orEmpty()
            current.attempts += current.url
            current.locked = extras.getBoolean("liveLocked")
            current.started = if (extras.getBoolean("processRestored")) 0 else SystemClock.elapsedRealtime()
            current.firstFrame = false
            current.audioPlayed = false
            current.stableSince = 0
            current.bufferSince = 0
            current.bufferTotal = 0
            current.droppedFrames = 0
            current.nextProbe = 0
            current.loadRates.clear()
            current.message = extras.getString("liveNotice").orEmpty()
            publish()
        }
        if (!player.isPlaying) {
            current.stableSince = 0
            cancelProbe()
        }
        if (player.playWhenReady && player.playbackState == Player.STATE_BUFFERING && current.firstFrame && current.bufferSince == 0L) {
            current.bufferSince = SystemClock.elapsedRealtime()
            current.stableSince = 0
        }
        if (player.isPlaying && current.bufferSince != 0L) {
            current.bufferTotal += SystemClock.elapsedRealtime() - current.bufferSince
            current.bufferSince = 0
        }
        if (player.isPlaying && player.currentTracks.isTypeSelected(C.TRACK_TYPE_AUDIO) &&
            !player.currentTracks.isTypeSelected(C.TRACK_TYPE_VIDEO)) current.audioPlayed = true
        if (!player.playWhenReady) { current.stableSince = 0; current.bufferSince = 0 }
        if (current.reportedPlaying != player.isPlaying) { current.reportedPlaying = player.isPlaying; publish() }
    }

    fun frame(itemId: String, renderTime: Long) {
        val current = selection?.takeIf { it.itemId == itemId && it.started <= renderTime } ?: return
        if (current.firstFrame) return
        current.firstFrame = true
        val recovering = current.message.startsWith("正在恢复直播")
        if (recovering) current.message = "已切换备用线路"
        remember(current, current.url) { row ->
            val duration = renderTime - current.started
            val starts = if (!recovering && current.started > 0 && duration in 1..60_000) (row.starts + duration).takeLast(5) else row.starts
            row.copy(starts = starts, rendered = true, lastRenderedAt = renderTime,
                height = player.videoFormat?.height?.coerceAtLeast(0) ?: 0)
        }
        publish()
    }

    fun loaded(itemId: String, bytes: Long, duration: Long) {
        val current = selection?.takeIf { it.itemId == itemId } ?: return
        if (bytes < 64 * 1024 || duration < 150) return
        if (current.loadRates.size == 5) current.loadRates.removeFirst()
        current.loadRates.addLast(bytes * 8000 / duration)
    }

    fun dropped(itemId: String, count: Int) {
        val current = selection?.takeIf { it.itemId == itemId && it.firstFrame && player.isPlaying } ?: return
        current.droppedFrames = (current.droppedFrames.toLong() + count.coerceAtLeast(0)).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
    }

    fun tick() {
        val current = selection ?: return
        if (!player.isPlaying || !current.firstFrame) return
        updateNetwork()
        val now = SystemClock.elapsedRealtime()
        if (current.stableSince == 0L) current.stableSince = now
        if (now - current.stableSince < 30_000 || now < current.nextProbe) return
        val video = player.videoFormat
        val bitrate = video?.let(::selectedVideoBitrate) ?: 0
        remember(current, current.url) {
            it.copy(lastStable = now, bufferMs = current.bufferTotal, height = video?.height?.coerceAtLeast(0) ?: it.height,
                pixels = (video?.width?.toLong()?.coerceAtLeast(0) ?: 0) * (video?.height?.coerceAtLeast(0) ?: 0),
                frameRate = video?.frameRate?.coerceAtLeast(0f) ?: 0f,
                bitrate = bitrate,
                throughput = current.loadRates.minOrNull()?.takeIf { current.loadRates.size >= 3 } ?: 0,
                droppedFrames = current.droppedFrames,
                failures = 0, retryAt = 0)
        }
        current.nextProbe = now + 10 * 60_000
        publish()
        if (!current.locked && blockingReason(current) == null) startProbe(current)
    }

    private fun selectedVideoBitrate(video: Format): Long {
        var bitrate = maxOf(0, video.averageBitrate, video.peakBitrate)
        for (group in player.currentTracks.groups) {
            if (group.type != C.TRACK_TYPE_VIDEO || !group.isSelected) continue
            for (index in 0 until group.length) {
                if (!group.isTrackSelected(index) || !group.isTrackSupported(index)) continue
                val track = group.getTrackFormat(index)
                if (track.width == video.width && track.height == video.height &&
                    track.sampleMimeType == video.sampleMimeType) {
                    bitrate = maxOf(bitrate, track.averageBitrate, track.peakBitrate)
                }
            }
        }
        return bitrate.toLong()
    }

    fun canResetWindow(item: MediaItem, stalled: Boolean): Boolean = player.isCurrentMediaItemLive && !shifted() &&
        (!stalled || selection?.let { it.itemId == item.mediaId && (it.firstFrame || it.audioPlayed) } == true)

    fun shouldRecoverStall(itemId: String, elapsedMs: Long): Boolean {
        val current = selection?.takeIf { it.itemId == itemId && !it.invalidated }
        val firstFramePending = current != null && !current.firstFrame && !current.audioPlayed
        if (firstFramePending && elapsedMs >= 4_500) return true
        if (elapsedMs >= 8_000) return true
        return false
    }

    fun fallback(item: MediaItem, denied: Boolean): MediaItem? {
        cancelProbe()
        val current = selection?.takeIf { it.itemId == item.mediaId } ?: return null
        val now = SystemClock.elapsedRealtime()
        remember(current, current.url) {
            val failures = (it.failures + 1).coerceAtMost(5)
            it.copy(lastStable = null, failures = failures, retryAt = now + (if (denied) 5 else failures) * 60_000L)
        }
        val shifted = shifted()
        val next = if (current.locked || shifted) null else
            rank(current, liveRuntimeFallbackCandidates(current.media, current.attempts)).firstOrNull()
        if (next == null) {
            current.message = when {
                denied -> "直播来源拒绝访问 · 请检查授权或刷新来源"
                current.locked -> "线路已锁定 · 可重试或恢复自动选线"
                shifted -> "时移中断 · 可选择回到直播"
                else -> "当前频道所有备用线路均不可用 · 请切换其他频道"
            }
            publish()
            return null
        }
        return lineItem(current, next, false, "正在自动切线 · ${next.first.name}")
    }

    suspend fun validCurrent(itemId: String): Boolean {
        val current = selection?.takeIf { it.itemId == itemId && !it.invalidated } ?: return false
        // Old queues can be restored without route evidence. Still check that a real source has not been disabled.
        val valid = withContext(Dispatchers.IO) {
            if (current.digest.isBlank()) {
                val source = store.source(current.media.sourceId)
                source?.let { enabled(it) } ?: current.media.sourceId.isBlank()
            } else source(current) != null
        }
        return valid && selection === current && current.itemId == itemId && !current.invalidated
    }

    suspend fun action(channelId: String, routes: String, action: String, value: String, arguments: Bundle): String {
        val current = selection?.takeIf { it.media.id == channelId && it.routes == routes } ?: return "线路已变化，请重新选择频道"
        val expectedItem = arguments.getString("itemId")
        if (expectedItem != current.itemId) return "播放线路已变化，请重试"
        if (action == "invalidate") {
            current.invalidated = true
            cancelProbe()
            current.message = "线路清单已更新 · 请重新选择频道"
            publish()
            return ""
        }
        when (action) {
            "strategy" -> {
                strategy = LiveRouteStrategy.entries.firstOrNull { it.name == value } ?: return "选线策略无效"
                preferences.edit().putString("routeStrategy", strategy.name).apply()
                publish()
            }
            "unlock" -> {
                current.locked = false
                current.attempts.clear()
                current.attempts += current.url
                current.message = "已恢复${strategy.label}"
                publish()
            }
            "validateReturnToLive" -> {
                if (!validCurrent(current.itemId)) return "来源已变更或停用，请重新选择频道"
                if (!player.isCurrentMediaItemLive || !player.isCurrentMediaItemSeekable) return "没有可用的直播窗口"
            }
            "probe" -> {
                updateNetwork()
                val reason = blockingReason(current)
                if (reason != null) return reason
                startProbe(current)
            }
            "recordProbe" -> {
                val line = value.toIntOrNull()?.let(current.lines::getOrNull) ?: return "线路已变化"
                val result = LiveSpeed.Result.fromBundle(arguments) ?: return "无效的线路检测结果"
                if (!validCurrent(current.itemId) || player.playWhenReady ||
                    currentNetwork() != network) return "播放状态已变化"
                recordProbe(current, line.second, result)
            }
            "select" -> {
                val next = value.toIntOrNull()?.let(current.lines::getOrNull) ?: return "线路已变化"
                if (!validCurrent(current.itemId)) return "来源已变更或停用，请重新选择频道"
                cancelProbe()
                if (next.second.url == current.url && player.playerError == null && player.playbackState == Player.STATE_READY) {
                    current.locked = true
                    current.message = "当前线路已锁定"
                    publish()
                } else {
                    val play = player.playWhenReady || player.playerError != null
                    val item = lineItem(current, next, true, "手动锁定 · ${next.first.name}")
                    player.setMediaItem(item)
                    if (play) { player.prepare(); player.play() }
                }
            }
            else -> return "线路操作无效"
        }
        return ""
    }

    fun shifted(): Boolean {
        val timeline = player.currentTimeline
        val index = player.currentMediaItemIndex
        if (!player.isCurrentMediaItemLive || !player.isCurrentMediaItemSeekable || index !in 0 until timeline.windowCount) return false
        val limit = timeline.getWindow(index, window).defaultPositionMs
        return limit == C.TIME_UNSET || limit - player.currentPosition > 6_000
    }

    private fun lineItem(current: Selection, route: Pair<PlayLine, Episode>, locked: Boolean, message: String): MediaItem {
        val item = bind(playbackItem(current.media, route.second, route.first.name), current.digest, current.revision)
        return item.buildUpon().setMediaMetadata(item.mediaMetadata.buildUpon().setExtras(Bundle(item.mediaMetadata.extras).apply {
            putString("liveRequest", current.request)
            putBoolean("liveLocked", locked)
            putString("liveNotice", message)
        }).build()).build()
    }

    private fun rank(current: Selection, lines: List<Pair<PlayLine, Episode>>) =
        rankLiveRoutes(lines, { episode -> evidence(current, episode.url)?.evidence }, strategy,
            SystemClock.elapsedRealtime(), current.url)

    private fun evidence(current: Selection, url: String) = current.keys[url]?.let(memory::get)

    private fun remember(current: Selection, url: String, probe: LiveSpeed.Result? = null,
        edit: (LiveRouteEvidence) -> LiveRouteEvidence) {
        val key = current.keys[url] ?: return
        val now = SystemClock.elapsedRealtime()
        val previous = memory.get(key)
        val fresh = previous?.evidence?.freshAt(now)
        memory.put(key, Observation(edit(fresh ?: LiveRouteEvidence(now)).copy(updatedAt = now),
            probe ?: previous?.probe?.takeIf { fresh?.probedAt != null }))
    }

    private fun blockingReason(current: Selection): String? = when {
        probeJob?.isActive == true -> "正在检测备用线路"
        current.invalidated -> "线路清单已更新，请重新选择频道"
        current.locked -> "线路已锁定，恢复自动选线后可检测备用线路"
        current.digest.isBlank() -> "请重新选择频道以校验来源"
        current.media.liveIdentityConflict -> "同名线路的频道标识冲突，只能手动选择"
        current.lines.size < 2 -> "当前频道没有备用线路"
        current.stableSince == 0L || SystemClock.elapsedRealtime() - current.stableSince < 30_000 ||
            !player.isPlaying || player.totalBufferedDuration < 6_000 -> "需要稳定播放 30 秒且缓冲余量至少 6 秒"
        shifted() -> "正在时移，暂不检测备用线路"
        !unmetered() -> "当前网络仅进行播放检测"
        else -> null
    }

    private fun enabled(source: Source) = source.enabled && source.kind == -1 &&
        (repositories.getStringSet("enabled_origins", null)?.let { source.origin in it }
            ?: repositories.getString("origin", null)?.let { it == source.origin } ?: true)

    private fun source(current: Selection): Source? = store.source(current.media.sourceId)?.takeIf {
        enabled(it) && it.configDigest == current.digest && store.activeRevision(it.origin) == current.revision
    }

    private fun unmetered(): Boolean {
        if (android.os.Build.VERSION.SDK_INT >= 23) {
            return network?.let { connectivity?.getNetworkCapabilities(it) }
                ?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) == true
        }
        return connectivity?.isActiveNetworkMetered == false
    }

    private fun updateNetwork() {
        val active = currentNetwork()
        if (active == network) return
        network = active
        memory.evictAll()
        cancelProbe()
        selection?.let { it.stableSince = 0; it.nextProbe = 0; it.bufferTotal = 0; it.droppedFrames = 0; it.loadRates.clear() }
        publish()
    }

    private fun startProbe(current: Selection) {
        val itemId = current.itemId
        val networkAtStart = network
        val candidates = rank(current, current.lines.filter { it.second.url != current.url })
        if (candidates.isEmpty()) return
        val start = current.cursor.mod(candidates.size)
        val batch = (candidates.drop(start) + candidates.take(start)).take(4)
        current.cursor = start + batch.size
        probeJob = scope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
            try {
                val source = withContext(Dispatchers.IO) { source(current) }
                ensureActive()
                if (source == null) { current.message = "来源已变更或停用"; return@launch }
                val restricted = source.headers.keys.any { it.equals("Authorization", true) || it.equals("Cookie", true) } ||
                    runCatching { JSONObject(source.siteConfig).optBoolean("singleConnection") }.getOrDefault(false)
                if (restricted) { current.message = "此来源仅进行播放检测"; return@launch }
                revisionWatch = scope.launch {
                    while (true) {
                        delay(250)
                        if (currentNetwork() != networkAtStart || !unmetered() || !player.isPlaying ||
                            shifted() || player.totalBufferedDuration < 6_000 || withContext(Dispatchers.IO) { source(current) } == null) {
                            cancelProbe()
                            break
                        }
                    }
                }
                val semaphore = kotlinx.coroutines.sync.Semaphore(4)
                val probeStart = SystemClock.elapsedRealtime()
                kotlinx.coroutines.coroutineScope {
                    batch.map { (_, episode) ->
                        launch {
                            semaphore.acquire()
                            try {
                                if (!probeStillValid(current, itemId, networkAtStart)) return@launch
                                val result = LiveSpeed.measure(episode.url, SourceHttpRedirects.playbackHeaders(source, episode.url), timeoutMs = 3_500L)
                                val sourceValid = withContext(Dispatchers.IO) { source(current) } != null
                                ensureActive()
                                if (!sourceValid || !probeStillValid(current, itemId, networkAtStart)) return@launch
                                recordProbe(current, episode, result)
                            } finally {
                                semaphore.release()
                            }
                        }
                    }.forEach { it.join() }
                }
                val elapsedSec = String.format(java.util.Locale.US, "%.1f", (SystemClock.elapsedRealtime() - probeStart) / 1000.0)
                current.message = "${batch.size} 路并发测速完成（${elapsedSec}s）"
            } finally {
                if (probeJob === kotlinx.coroutines.currentCoroutineContext()[Job]) {
                    revisionWatch?.cancel(); revisionWatch = null
                    probeJob = null
                    publish()
                }
            }
        }
        current.message = "正在检测备用线路"
        probeJob?.start()
        publish()
    }

    private fun probeStillValid(current: Selection, itemId: String, networkAtStart: Network?): Boolean =
        selection === current && current.itemId == itemId && !current.invalidated && !current.locked &&
            currentNetwork() == networkAtStart && unmetered() && player.isPlaying &&
            player.totalBufferedDuration >= 6_000 && !shifted()

    private fun recordProbe(current: Selection, episode: Episode, result: LiveSpeed.Result) {
        val denied = result.message == "HTTP 401" || result.message == "HTTP 403"
        remember(current, episode.url, result) {
            it.copy(transport = result.sample != null, probedAt = SystemClock.elapsedRealtime(), declaredHeight = result.sample?.declaredHeight ?: 0,
                retryAt = if (denied) SystemClock.elapsedRealtime() + 5 * 60_000 else it.retryAt)
        }
        publish()
    }

    private fun cancelProbe() {
        val job = probeJob ?: return
        probeJob = null
        revisionWatch?.cancel(); revisionWatch = null
        job.cancel()
        selection?.message = "检测已停止"
        publish()
    }

    private fun publish() {
        val current = selection ?: return
        val now = SystemClock.elapsedRealtime()
        val nextTune = if (current.lines.size > 1 && !current.locked && !current.invalidated && !current.media.liveIdentityConflict)
            rank(current, current.lines).firstOrNull()?.second?.url else null
        snapshots.value = LiveRoutingView(current.media.id, current.itemId, current.routes, strategy, current.locked, current.lines.map { (_, episode) ->
            val observation = evidence(current, episode.url)
            val row = observation?.evidence?.freshAt(now)
            val result = observation?.probe?.takeIf { row?.probedAt != null }
            val active = episode.url == current.url
            LiveLineView(active, row?.height ?: 0, row?.declaredHeight ?: 0, when {
                row != null && now < row.retryAt -> "冷却中"
                row?.rendered == true -> "出帧已验证"
                row?.transport == true -> "可连接"
                result != null -> result.message
                else -> "未测"
            }, result?.sample, !active && nextTune == episode.url && row?.lastStable != null)
        }, current.firstFrame, current.reportedPlaying, probeJob?.isActive == true, current.message)
    }

    fun close() {
        cancelProbe()
        repositories.unregisterOnSharedPreferenceChangeListener(repositoryListener)
        selection = null
        snapshots.value = null
    }

    companion object {
        private val snapshots = MutableStateFlow<LiveRoutingView?>(null)
        val state = snapshots.asStateFlow()
        fun bind(item: MediaItem, digest: String, revision: Int): MediaItem =
            item.buildUpon().setMediaMetadata(item.mediaMetadata.buildUpon().setExtras(Bundle(item.mediaMetadata.extras).apply {
                putString("liveSourceDigest", digest)
                putInt("liveRevision", revision)
            }).build()).build()
    }
}
