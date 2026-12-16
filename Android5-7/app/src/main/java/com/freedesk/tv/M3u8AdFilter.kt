package com.freedesk.tv

import java.net.URI

/**
 * 轻量 M3U8 切片广告过滤器（纯 Kotlin，可单测，零外部依赖）。
 *
 * 依据配置 `rules` 中匹配当前 host 的正则列表，自动剔除 HLS 媒体清单中的插入广告切片
 * 及由此产生的孤立 `#EXT-X-DISCONTINUITY` 标记，并内置 60% 误删安全护栏保护正片。
 */
internal object M3u8AdFilter {
    data class FilterResult(
        val text: String,
        val removedSegments: Int,
    )

    private data class Segment(
        val metaLines: List<String>,
        val uriLine: String,
        val durationSec: Double?,
        val hasDiscontinuityBefore: Boolean,
    )

    private val EXTINF_DURATION = Regex("^#EXTINF:([0-9]+(?:\\.[0-9]+)?)", RegexOption.IGNORE_CASE)

    fun filter(playlist: String, playlistUrl: String, rules: List<PlaybackRule>): FilterResult {
        if (playlist.isBlank() || rules.isEmpty()) return FilterResult(playlist, 0)
        // 主清单（含 #EXT-X-STREAM-INF）不做切片剔除
        if (playlist.contains("#EXT-X-STREAM-INF", ignoreCase = true)) {
            return FilterResult(playlist, 0)
        }
        val host = runCatching { URI(playlistUrl).host.orEmpty() }.getOrDefault("")
        val matchedRules = if (host.isBlank()) rules else rules.filter { rule ->
            rule.hosts.any { NetworkRuleParser.hostMatchesPattern(host, it) }
        }
        val rawPatterns = matchedRules.flatMap { it.regex }.distinct()
        if (rawPatterns.isEmpty()) return FilterResult(playlist, 0)

        val compiledRegex = rawPatterns.mapNotNull { pat ->
            runCatching { Regex(pat, RegexOption.IGNORE_CASE) }.getOrNull()
        }
        val durationTargets = rawPatterns.mapNotNull { it.toDoubleOrNull() }
        if (compiledRegex.isEmpty() && durationTargets.isEmpty()) return FilterResult(playlist, 0)

        val lines = playlist.split('\n').map { it.trimEnd('\r') }
        val header = mutableListOf<String>()
        val footer = mutableListOf<String>()
        val segments = mutableListOf<Segment>()

        var seenSegment = false
        val pendingMeta = mutableListOf<String>()
        var pendingDiscontinuity = false

        for (line in lines) {
            val trimmed = line.trim()
            if (trimmed.isEmpty()) continue
            when {
                trimmed.equals("#EXT-X-ENDLIST", ignoreCase = true) -> {
                    footer += line
                }
                trimmed.startsWith("#EXT-X-DISCONTINUITY", ignoreCase = true) && !trimmed.startsWith("#EXT-X-DISCONTINUITY-SEQUENCE", ignoreCase = true) -> {
                    if (!seenSegment) header += line
                    else pendingDiscontinuity = true
                }
                trimmed.startsWith("#EXTINF:", ignoreCase = true) ||
                    trimmed.startsWith("#EXT-X-BYTERANGE:", ignoreCase = true) ||
                    trimmed.startsWith("#EXT-X-PROGRAM-DATE-TIME:", ignoreCase = true) -> {
                    seenSegment = true
                    pendingMeta += line
                }
                trimmed.startsWith("#EXT-X-KEY:", ignoreCase = true) -> {
                    if (!seenSegment) header += line else pendingMeta += line
                }
                trimmed.startsWith("#") -> {
                    if (!seenSegment) header += line else pendingMeta += line
                }
                else -> {
                    seenSegment = true
                    val duration = pendingMeta.firstNotNullOfOrNull { meta ->
                        EXTINF_DURATION.find(meta.trim())?.groupValues?.getOrNull(1)?.toDoubleOrNull()
                    }
                    segments += Segment(
                        metaLines = pendingMeta.toList(),
                        uriLine = line,
                        durationSec = duration,
                        hasDiscontinuityBefore = pendingDiscontinuity,
                    )
                    pendingMeta.clear()
                    pendingDiscontinuity = false
                }
            }
        }

        if (segments.isEmpty()) return FilterResult(playlist, 0)

        val kept = mutableListOf<Segment>()
        var removed = 0
        for (seg in segments) {
            val blockText = buildString {
                if (seg.hasDiscontinuityBefore) append("#EXT-X-DISCONTINUITY\n")
                seg.metaLines.forEach { append(it).append('\n') }
                append(seg.uriLine)
            }
            val hitByDuration = seg.durationSec != null && durationTargets.any { target ->
                kotlin.math.abs(seg.durationSec - target) < 0.005
            }
            val hitByRegex = compiledRegex.any { regex ->
                regex.containsMatchIn(seg.uriLine) || regex.containsMatchIn(blockText)
            }
            if (hitByDuration || hitByRegex) {
                removed++
            } else {
                kept += seg
            }
        }

        // 安全护栏：若移除 0 条或疑似过度误删（超过 60% 切片），原样退回
        if (removed == 0 || removed * 100 > segments.size * 60) {
            return FilterResult(playlist, 0)
        }

        val out = StringBuilder(playlist.length)
        header.forEach { out.append(it).append('\n') }
        kept.forEachIndexed { idx, seg ->
            if (seg.hasDiscontinuityBefore && idx > 0) {
                out.append("#EXT-X-DISCONTINUITY\n")
            }
            seg.metaLines.forEach { out.append(it).append('\n') }
            out.append(seg.uriLine).append('\n')
        }
        footer.forEach { out.append(it).append('\n') }
        return FilterResult(out.toString(), removed)
    }
}

/** 记录最近一次 M3U8 去广告命中计数，供播放器元数据栏展示“已过滤切片广告”徽章。 */
internal object M3u8AdFilterTelemetry {
    private val totalRemoved = java.util.concurrent.atomic.AtomicInteger(0)
    @Volatile
    private var lastRemovedAtMs: Long = 0L

    fun record(removed: Int) {
        if (removed <= 0) return
        totalRemoved.addAndGet(removed)
        lastRemovedAtMs = System.currentTimeMillis()
    }

    fun resetForMedia() {
        totalRemoved.set(0)
        lastRemovedAtMs = 0L
    }

    fun recentRemovedCount(windowMs: Long = 10 * 60_000L): Int {
        val count = totalRemoved.get()
        if (count <= 0) return 0
        return if (System.currentTimeMillis() - lastRemovedAtMs <= windowMs) count else 0
    }
}

