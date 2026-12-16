package com.freedesk.tv

internal enum class LiveRouteStrategy(val label: String) {
    AUTOMATIC("自动优选"), FASTEST("最快起播"), QUALITY("画质优先");
}

private const val LIVE_EVIDENCE_MAX_AGE = 30 * 60_000L

internal data class LiveRouteEvidence(
    val updatedAt: Long,
    val starts: List<Long> = emptyList(),
    val lastStable: Long? = null,
    val bufferMs: Long = 0,
    val pixels: Long = 0,
    val height: Int = 0,
    val rendered: Boolean = false,
    val lastRenderedAt: Long = 0,
    val frameRate: Float = 0f,
    val bitrate: Long = 0,
    val throughput: Long = 0,
    val droppedFrames: Int = 0,
    val transport: Boolean = false,
    val probedAt: Long? = null,
    val declaredHeight: Int = 0,
    val failures: Int = 0,
    val retryAt: Long = 0
) {
    fun freshAt(now: Long): LiveRouteEvidence? {
        if (now - updatedAt >= LIVE_EVIDENCE_MAX_AGE) return null
        val recentFrame = rendered && now - lastRenderedAt < LIVE_EVIDENCE_MAX_AGE
        val recentStable = lastStable?.takeIf { now - it < LIVE_EVIDENCE_MAX_AGE }
        val recentProbe = probedAt?.takeIf { now - it < LIVE_EVIDENCE_MAX_AGE }
        return copy(lastStable = recentStable, rendered = recentFrame,
            starts = if (recentFrame || recentStable != null) starts else emptyList(),
            height = if (recentFrame || recentStable != null) height else 0,
            probedAt = recentProbe, transport = transport && (probedAt == null || recentProbe != null),
            declaredHeight = if (probedAt == null || recentProbe != null) declaredHeight else 0)
    }

    fun eligibleForQuality() = lastStable != null && pixels > 0 &&
        bitrate > 0 && throughput >= bitrate * 3 / 2
}

internal fun rankLiveRoutes(
    routes: List<Pair<PlayLine, Episode>>,
    evidence: (Episode) -> LiveRouteEvidence?,
    strategy: LiveRouteStrategy,
    now: Long,
    currentUrl: String? = null
): List<Pair<PlayLine, Episode>> {
    val heard = routes.map { it to evidence(it.second)?.freshAt(now) }
    val available = heard.filter { it.second?.retryAt?.let { until -> now >= until } != false }
    fun tier(row: LiveRouteEvidence?) = when {
        row?.lastStable != null -> 3
        row?.rendered == true -> 2
        row?.transport == true -> 1
        else -> 0
    }
    fun median(row: LiveRouteEvidence?): Long {
        val starts = row?.starts?.takeIf { it.size >= 3 && row.lastStable != null }?.sorted() ?: return Long.MAX_VALUE
        return (starts[(starts.size - 1) / 2] + starts[starts.size / 2]) / 2
    }
    val order = compareByDescending<Pair<Pair<PlayLine, Episode>, LiveRouteEvidence?>> { tier(it.second) }
    val byStrategy = when (strategy) {
        LiveRouteStrategy.AUTOMATIC -> order
            .thenBy { it.second?.bufferMs ?: 0L }.thenBy { it.second?.droppedFrames ?: 0 }.thenBy { median(it.second) }
            .thenByDescending { it.second?.takeIf(LiveRouteEvidence::eligibleForQuality)?.pixels ?: 0L }
        LiveRouteStrategy.FASTEST -> order
            .thenBy { median(it.second) }.thenBy { it.second?.bufferMs ?: 0L }
        LiveRouteStrategy.QUALITY -> order
            .thenByDescending { it.second?.takeIf(LiveRouteEvidence::eligibleForQuality)?.pixels ?: 0L }
            .thenByDescending { it.second?.takeIf(LiveRouteEvidence::eligibleForQuality)?.frameRate ?: 0f }
            .thenBy { it.second?.bufferMs ?: 0L }.thenBy { it.second?.droppedFrames ?: 0 }
    }
    return available.sortedWith(byStrategy
        .thenByDescending { it.first.second.url == currentUrl }
        .thenByDescending { if (strategy == LiveRouteStrategy.FASTEST && median(it.second) == Long.MAX_VALUE) it.second?.lastRenderedAt ?: 0 else 0 }
    ).map { it.first }
}

internal fun liveRouteEntries(media: Media): List<Pair<PlayLine, Episode>> =
    media.lines.flatMap { line -> line.episodes.map { line to it } }.distinctBy { it.second.url }

internal fun liveRouteSet(media: Media): String =
    stableId(media.sourceId, media.id, media.tvgId.trim(), media.liveIdentityConflict.toString(),
        *liveRouteEntries(media).map { it.second.url }.toTypedArray())

/** Only alternative URLs belonging to the current channel; never another channel. */
fun nextLiveFallback(media: Media, attempted: Set<String>): Pair<PlayLine, Episode>? =
    liveFallbackCandidates(media, attempted).firstOrNull()

internal fun liveFallbackCandidates(media: Media, attempted: Set<String>): List<Pair<PlayLine, Episode>> =
    if (media.domain != "live" || media.liveIdentityConflict || attempted.size >= 3) emptyList()
    else liveRouteEntries(media).filter { (_, episode) ->
        episode.url !in attempted && runCatching { CatalogParser.httpUrl(episode.url) }.isSuccess
    }

/**
 * 运行期极速多路线自动换线候选（对标影视仓容灾）：
 * - 放宽上限至最多尝试 8 条线路；
 * - 支持 HTTP / HTTPS / RTMP / RTSP / RTP·UDP 全协议备用线路；
 * - 不因同名频道轻微 tvg-id 差异而瘫痪同频道线路自动切换。
 */
internal fun liveRuntimeFallbackCandidates(
    media: Media,
    attempted: Set<String>,
    maxAttempts: Int = 8,
): List<Pair<PlayLine, Episode>> =
    if (media.domain != "live" || attempted.size >= maxAttempts) emptyList()
    else liveRouteEntries(media).filter { (_, episode) ->
        val u = episode.url
        u.isNotBlank() && u !in attempted && (
            runCatching { CatalogParser.httpUrl(u) }.isSuccess ||
                LiveCatchupAndProtocol.isRtmpUrl(u) ||
                LiveCatchupAndProtocol.isRtspUrl(u) ||
                LiveCatchupAndProtocol.isMulticastUrl(u)
            )
    }
