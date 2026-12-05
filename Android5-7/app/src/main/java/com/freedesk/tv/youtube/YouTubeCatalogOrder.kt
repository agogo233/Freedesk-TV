package com.freedesk.tv.youtube

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.Locale

private fun dateFormat(pattern: String) =
    DateTimeFormatter.ofPattern(pattern, Locale.ENGLISH).withResolverStyle(java.time.format.ResolverStyle.STRICT)

private val youtubeDashedDate = dateFormat("uuuu-MM-dd")
private val youtubeSlashDate = dateFormat("uuuu/M/d")
private val youtubeChineseDate = dateFormat("uuuu年M月d日")
private val youtubeEnglishDate = dateFormat("MMM d, uuuu")

private val youtubeChineseRelativeDate = Regex("^(?:(?:直播于|首播于|发布于)\\s*)?(\\d{1,6})\\s*(秒|分钟|小时|天|周|个月|月|年)前$")
private val youtubeEnglishRelativeDate = Regex("^(?:(?:Streamed|Premiered)\\s+)?(\\d{1,6})\\s+(second|minute|hour|day|week|month|year)s?\\s+ago$", RegexOption.IGNORE_CASE)

private data class YouTubePublicationDate(
    val absolute: Instant? = null,
    val amount: Long = 0,
    val unit: ChronoUnit? = null,
) {
    fun at(now: Instant): Instant? =
        absolute ?: unit?.let { runCatching { now.atZone(ZoneOffset.UTC).minus(amount, it).toInstant() }.getOrNull() }
}

private val unknownPublicationDate = YouTubePublicationDate()

/** The supported absolute formats have distinct required delimiters. Keep strict calendar validation. */
private fun parseYouTubeAbsoluteDate(value: String): Instant? {
    if (':' in value) return runCatching { Instant.parse(value) }.getOrNull()
    val format = when {
        '/' in value -> youtubeSlashDate
        '年' in value && '日' in value -> youtubeChineseDate
        ',' in value -> youtubeEnglishDate
        '-' in value -> youtubeDashedDate
        else -> return null
    }
    return runCatching {
        LocalDate.parse(value, format).atStartOfDay().toInstant(ZoneOffset.UTC)
    }.getOrNull()
}

/** Prefer exact API timestamps; relative TV labels are only a fallback when exact metadata is absent. */
private fun parseYouTubePublicationDate(item: YouTubeItem): YouTubePublicationDate {
    val absolute = parseYouTubeAbsoluteDate(item.publishedAt) ?: parseYouTubeAbsoluteDate(item.published)
    if (absolute != null) return YouTubePublicationDate(absolute = absolute)
    val label = item.published.trim().removeSuffix("（已修改）").removeSuffix("(edited)").trim()
    val match = youtubeChineseRelativeDate.matchEntire(label)
        ?: youtubeEnglishRelativeDate.matchEntire(label)
        ?: return unknownPublicationDate
    val amount = match.groupValues[1].toLongOrNull()?.takeIf { it <= 10_000 } ?: return unknownPublicationDate
    val unit = when (match.groupValues[2].lowercase(Locale.ROOT)) {
        "秒", "second" -> ChronoUnit.SECONDS
        "分钟", "minute" -> ChronoUnit.MINUTES
        "小时", "hour" -> ChronoUnit.HOURS
        "天", "day" -> ChronoUnit.DAYS
        "周", "week" -> ChronoUnit.WEEKS
        "个月", "月", "month" -> ChronoUnit.MONTHS
        "年", "year" -> ChronoUnit.YEARS
        else -> return unknownPublicationDate
    }
    return YouTubePublicationDate(amount = amount, unit = unit)
}

internal fun youtubePublishedInstant(item: YouTubeItem, now: Instant = Instant.now()): Instant? =
    parseYouTubePublicationDate(item).at(now)

/** Stable order for ties/unknown dates; channel cards retain their positions in mixed search results. */
private inline fun sortYouTubeVideos(items: List<YouTubeItem>, resolve: (YouTubeItem) -> Instant?): List<YouTubeItem> {
    val videos = items.filter { it.kind == "video" }.map { it to resolve(it) }
        .sortedWith(compareByDescending { it.second ?: Instant.MIN }).map { it.first }.iterator()
    return items.map { if (it.kind == "video") videos.next() else it }
}

internal fun youtubeNewestFirst(items: List<YouTubeItem>, now: Instant = Instant.now()): List<YouTubeItem> =
    sortYouTubeVideos(items) { youtubePublishedInstant(it, now) }

/** One catalog request owns these labels. Relative dates are resolved using each publication's current clock. */
internal class YouTubeCatalogDateCache {
    private val dates = HashMap<Pair<String, String>, YouTubePublicationDate>()

    fun merge(previous: List<YouTubeItem>, incoming: List<YouTubeItem>, now: Instant = Instant.now()): List<YouTubeItem> =
        sortYouTubeVideos(mergeYouTubeCatalog(previous, incoming, newestFirst = false)) { item ->
            dates.getOrPut(item.publishedAt to item.published) { parseYouTubePublicationDate(item) }.at(now)
        }
}

internal fun mergeYouTubeCatalog(previous: List<YouTubeItem>, incoming: List<YouTubeItem>, newestFirst: Boolean,
    now: Instant = Instant.now()): List<YouTubeItem> {
    val records = linkedMapOf<String, YouTubeItem>()
    for (page in listOf(previous, incoming)) {
        for (item in page) {
            val key = item.kind + ":" + item.id
            val old = records[key]
            records[key] = if (old == null) item else item.copy(publishedAt = item.publishedAt.ifBlank { old.publishedAt },
                published = item.published.ifBlank { old.published })
        }
    }
    val merged = records.values.toList().takeLast(1200)
    return if (newestFirst) youtubeNewestFirst(merged, now) else merged
}
