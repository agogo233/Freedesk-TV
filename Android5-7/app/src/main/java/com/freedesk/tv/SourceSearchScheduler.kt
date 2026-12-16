package com.freedesk.tv

import java.util.concurrent.ConcurrentHashMap

/**
 * 多源搜索自适应调度器与同名快搜归一化器（纯 Kotlin，线程安全，可单测）。
 *
 * 1. 按每源历史延迟 EWMA 优先调度快源，连续失败源进入 5 分钟短冷却降权（但不彻底屏蔽，仍可排在末尾兜底）。
 * 2. 提供片名归一化（自动剥离“第X季/4K/HDR/蓝光/国语/中字/高清”等修饰后缀），供详情页与播放器「快速换源」共享。
 */
internal object SourceSearchScheduler {
    private const val COOLDOWN_MS = 5 * 60_000L
    private const val DEFAULT_EWMA_MS = 1_800.0
    private const val EWMA_ALPHA = 0.35

    private data class SourceMetric(
        val ewmaMs: Double = DEFAULT_EWMA_MS,
        val consecutiveFailures: Int = 0,
        val cooldownUntilMs: Long = 0L,
    )

    private val metrics = ConcurrentHashMap<String, SourceMetric>()

    fun recordSuccess(sourceId: String, elapsedMs: Long) {
        val clamped = elapsedMs.coerceIn(50L, 15_000L).toDouble()
        val prev = metrics[sourceId]
        val nextEwma = if (prev == null) clamped else prev.ewmaMs * (1.0 - EWMA_ALPHA) + clamped * EWMA_ALPHA
        metrics[sourceId] = SourceMetric(ewmaMs = nextEwma, consecutiveFailures = 0, cooldownUntilMs = 0L)
    }

    fun recordFailure(sourceId: String, nowMs: Long = System.currentTimeMillis()) {
        val prev = metrics[sourceId] ?: SourceMetric()
        val fails = prev.consecutiveFailures + 1
        val cooldown = if (fails >= 2) nowMs + COOLDOWN_MS else prev.cooldownUntilMs
        metrics[sourceId] = prev.copy(
            ewmaMs = (prev.ewmaMs * 1.35).coerceAtMost(15_000.0),
            consecutiveFailures = fails,
            cooldownUntilMs = cooldown,
        )
    }

    /** 将待搜索来源按：当前偏好仓 → 非冷却态 → 历史响应最快（EWMA）排序。 */
    fun prioritize(
        sources: List<Source>,
        preferredOrigin: String = "",
        nowMs: Long = System.currentTimeMillis(),
    ): List<Source> {
        if (sources.size <= 1) return sources
        return sources.sortedWith(
            compareBy<Source>(
                { if (preferredOrigin.isNotBlank() && it.origin == preferredOrigin) 0 else 1 },
                {
                    val m = metrics[it.id]
                    if (m != null && m.cooldownUntilMs > nowMs) 1 else 0
                },
                { metrics[it.id]?.ewmaMs ?: DEFAULT_EWMA_MS },
            )
        )
    }

    internal fun clearForTest() {
        metrics.clear()
    }

    private val BRACKET_NOISE = Regex("[【\\[(（][^】\\])）]{1,24}[】\\])）]")
    private val SEASON_OR_QUALITY_SUFFIX = Regex(
        "(?:\\s*[-·_:|/]?\\s*(?:第[0-9一二三四五六七八九十百]+[季部集话期]|S\\d{1,2}(?:E\\d{1,3})?|4K|8K|2160P|1080P|720P|HDR10\\+?|HDR|DV|Dolby|杜比视界|杜比|蓝光|原盘|原画|超清|高清|标清|臻彩|高帧|60FPS|60帧|REMUX|ISO|HD|BD|TC|TS|抢先版|未删减|导演剪辑版|加长版|修复版|高码率|国粤双语|国语|粤语|英语|中字|中英双字|双语|字幕版|特效字幕|全\\d+集|更新至\\d+集))+$",
        RegexOption.IGNORE_CASE,
    )
    private val EXTRA_SPACES = Regex("\\s+")

    /** 剥离片名中的画质/季数/音轨等噪声后缀，用于跨源快速换源检索与片头片尾跨源共享记忆。 */
    fun normalizeMediaTitle(rawTitle: String): String {
        val step1 = rawTitle.trim().replace(BRACKET_NOISE, " ").trim()
        val step2 = step1.replace(SEASON_OR_QUALITY_SUFFIX, "").trim()
        val cleaned = step2.replace(EXTRA_SPACES, " ").trim(' ', '-', '·', '_', ':', '：', '|', '/')
        return cleaned.ifBlank { rawTitle.trim() }
    }

    /** 跨源共享片头/片尾跳过记忆使用的稳定归一化键（小写、去标点空格）。 */
    fun skipMemoryKey(rawTitle: String): String {
        val base = normalizeMediaTitle(rawTitle).lowercase()
        val stripped = base.replace(Regex("[\\s\\p{P}\\p{S}]"), "")
        return stripped.ifBlank { rawTitle.trim().lowercase() }
    }

    private val EPISODE_NUM_REGEX = Regex("(?:第\\s*0*(\\d+)|[Ee]\\s*0*(\\d+)|\\b0*(\\d{1,4})\\b)")
    private val CONTENT_RANGE_TOTAL_REGEX = Regex("bytes\\s+\\d+-\\d+/(\\d+)", RegexOption.IGNORE_CASE)

    fun extractEpisodeNumber(name: String): Int? {
        val m = EPISODE_NUM_REGEX.find(name) ?: return null
        val numStr = m.groupValues.drop(1).firstOrNull { it.isNotBlank() } ?: return null
        return numStr.toIntOrNull()
    }

    fun matchEpisodeForFastSwitch(
        target: Media,
        currentEpisodeName: String,
        preferredEpisodeIndex: Int = 0,
    ): Pair<PlayLine, Episode>? {
        val lines = target.lines.filter { it.episodes.isNotEmpty() }
        if (lines.isEmpty()) return null
        val cleanTarget = currentEpisodeName.trim()
        val targetNum = extractEpisodeNumber(cleanTarget)
        if (cleanTarget.isNotEmpty()) {
            for (line in lines) {
                line.episodes.firstOrNull { it.name.trim().equals(cleanTarget, ignoreCase = true) }?.let {
                    return line to it
                }
            }
        }
        if (targetNum != null) {
            for (line in lines) {
                line.episodes.firstOrNull { extractEpisodeNumber(it.name) == targetNum }?.let {
                    return line to it
                }
            }
        }
        val firstLine = lines.first()
        val byIndex = firstLine.episodes.getOrNull(preferredEpisodeIndex) ?: firstLine.episodes.first()
        return firstLine to byIndex
    }

    fun parseContentRangeTotal(header: String): Long? =
        CONTENT_RANGE_TOTAL_REGEX.find(header.trim())?.groupValues?.getOrNull(1)?.toLongOrNull()

    fun isEligibleSegmentedRangeUrl(url: String): Boolean {
        if (!url.startsWith("http://", true) && !url.startsWith("https://", true)) return false
        val lowerPath = url.substringBefore('?').substringBefore('#').lowercase()
        if (lowerPath.endsWith(".m3u8") || lowerPath.endsWith(".m3u") ||
            lowerPath.endsWith(".mpd") || lowerPath.endsWith(".ism") ||
            lowerPath.endsWith(".ts") || lowerPath.endsWith(".m2ts")
        ) return false
        val host = runCatching { java.net.URI(url).host?.lowercase() }.getOrNull().orEmpty()
        if (host == "127.0.0.1" || host == "localhost") return false
        return true
    }
}
