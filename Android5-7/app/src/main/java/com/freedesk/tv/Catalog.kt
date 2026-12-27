package com.freedesk.tv

import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

internal fun playbackFlags(raw: Any?): List<String> {
    if (raw == null || raw == JSONObject.NULL) return emptyList()
    require(raw is JSONArray && raw.length() <= 256) { "播放线路标识必须是最多256项的数组" }
    return (0 until raw.length()).map { index ->
        val flag = raw.get(index)
        require(flag is String && flag.isNotBlank() && flag.length <= 128 && flag.none { it.isISOControl() }) { "播放线路标识格式无效" }
        flag
    }
}

/** M3U permits comma-separated XMLTV mirrors; never send the entire list as one URL. */
internal fun epgUrlCandidates(value: String, base: String = ""): List<String> =
    value.split(Regex("\\s*,\\s*(?=https?://)|[\\r\\n]+", RegexOption.IGNORE_CASE))
        .filter { it.isNotBlank() }
        .mapNotNull { runCatching { CatalogParser.httpUrl(it.trim(), base) }.getOrNull() }
        .distinct().take(8)

internal fun Source.isJsApi(): Boolean = kind == 3 && runCatching {
    val uri = URI(url)
    uri.scheme in listOf("http", "https") && uri.path.orEmpty().endsWith(".js", ignoreCase = true)
}.getOrDefault(false)

internal fun Source.jsUsesSeparateApi(): Boolean = isJsApi() && (spider.isBlank() || runCatching {
    CatalogParser.httpUrl(spider.substringBefore(";md5;"), configBase.ifBlank { origin })
}.getOrNull() != url)

private val SHA256_HEX_REGEX = Regex("[0-9a-f]{64}")
private val LIVE_GROUP_REGEX = Regex("group-title=\"([^\"]*)\"")
private val LIVE_LOGO_REGEX = Regex("tvg-logo=\"([^\"]*)\"")
private val LIVE_TVG_ID_REGEX = Regex("tvg-id=\"([^\"]*)\"")
private val LIVE_TVG_NAME_REGEX = Regex("tvg-name=\"([^\"]*)\"")

@androidx.compose.runtime.Immutable
data class Source(val id: String, val name: String, val url: String, val kind: Int,
                  val enabled: Boolean = true, val origin: String = "", val headers: Map<String, String> = emptyMap(),
                  val health: String = "L0 · 配置已识别", val checkedAt: Long = 0,
                  val spider: String = "", val siteConfig: String = "", val epgUrl: String = "", val configBase: String = "",
                  val runtimeSha256: String = "", val runtimeConfigDigest: String = "", val runtimeApprovedAt: Long = 0,
                  val siteKey: String = "", val webParseApproved: Boolean = false,
                  val vipFlags: List<String> = emptyList()) {
    private val parsedSiteConfig: JSONObject? by lazy(LazyThreadSafetyMode.PUBLICATION) {
        if (siteConfig.isBlank()) null else runCatching { JSONObject(siteConfig) }.getOrNull()
    }
    val filterable: Boolean by lazy(LazyThreadSafetyMode.PUBLICATION) {
        parsedSiteConfig?.opt("filterable")?.let {
            it == true || it is Number && it.toInt() != 0 || it is String && (it == "1" || it.equals("true", true))
        } ?: false
    }
    val playerType: Int by lazy(LazyThreadSafetyMode.PUBLICATION) {
        parsedSiteConfig?.optInt("playerType", -1) ?: -1
    }
    val configDigest: String by lazy(LazyThreadSafetyMode.PUBLICATION) {
        val legacy = stableId(id, url, origin, configBase, spider, siteConfig, headers.toSortedMap().toString(), siteKey)
        val flagsBound = if (vipFlags.isEmpty()) legacy else stableId(legacy, JSONArray(vipFlags).toString())
        // Old builds incorrectly loaded spider instead of the JS api. Do not inherit those approvals.
        val jsBound = if (jsUsesSeparateApi()) stableId(flagsBound, "js-api-runtime-v1") else flagsBound
        val policy = RestrictedDexProfiles.policyTag(this).ifEmpty { EggpDexProfile.policyTag(this) }
        if (policy.isNotEmpty()) stableId(jsBound, policy) else jsBound
    }
    val runtimeApproved: Boolean by lazy(LazyThreadSafetyMode.PUBLICATION) {
        kind == 3 && runtimeSha256.matches(SHA256_HEX_REGEX) && runtimeConfigDigest == configDigest && runtimeApprovedAt > 0
    }
    val supported: Boolean get() = kind == 0 || kind == 1 || kind == 4 || kind == -1 || runtimeApproved || BuiltinRuleEngine.isBuiltinSupported(this)
    val searchable: Boolean by lazy(LazyThreadSafetyMode.PUBLICATION) {
        kind != -1 && (parsedSiteConfig?.optInt("searchable", 1) != 0)
    }
    val indexOnly: Boolean by lazy(LazyThreadSafetyMode.PUBLICATION) {
        parsedSiteConfig?.opt("indexs")?.let {
            it == true || it is Number && it.toInt() != 0 || it is String && (it == "1" || it.equals("true", true))
        } ?: false
    }
    fun visibleCategories(categories: List<Category>): List<Category> {
        require(categories.size <= 500) { "来源分类超过500项上限" }
        val raw = JSONObject(siteConfig.ifBlank { "{}" }).opt("categories")
        if (raw == null || raw == JSONObject.NULL) return categories
        require(raw is JSONArray && raw.length() <= 500) { "分类配置必须是最多500项的名称数组" }
        val names = (0 until raw.length()).map { index ->
            val value = raw.get(index)
            require(value is String && value.isNotBlank() && value.length <= 256 && value.none { it.isISOControl() }) { "分类名称格式无效" }
            value
        }.distinct()
        if (names.isEmpty() || categories.isEmpty()) return categories
        val byName = categories.groupBy { categoryGroup(it.name) }
        val matched = names.asSequence().map(::categoryGroup).distinct()
            .flatMap { byName[it].orEmpty().asSequence() }.distinctBy(Category::id).toList()
        if (matched.isEmpty()) return categories

        val children = categories.groupBy(Category::parentId)
        val visited = hashSetOf<String>()
        val included = matched.mapTo(hashSetOf(), Category::id)
        val visible = matched.toMutableList()
        for (root in matched) {
            if (root.id in visited || children[root.id].isNullOrEmpty()) continue
            visitCategoryDescendants(root.id, children, visited)
            // The configured roots come first. Descendants retain declaration order per root.
            categories.filterTo(visible) { it.id in visited && included.add(it.id) }
        }
        return visible
    }
    fun categoryWarning(categories: List<Category>): String {
        val configured = JSONObject(siteConfig.ifBlank { "{}" }).optJSONArray("categories").categoryNames()
        if (categories.isEmpty() || configured.isEmpty()) return ""
        val names = configured.mapTo(hashSetOf(), ::categoryGroup)
        return if (categories.none { categoryGroup(it.name) in names })
            "配置分类名称未匹配，已显示来源完整分类；请求仍使用原始分类 ID" else ""
    }
    fun json() = JSONObject().put("id", id).put("name", name).put("url", url)
        .put("kind", kind).put("enabled", enabled).put("origin", origin).put("headers", JSONObject(headers))
        .put("health", health).put("checkedAt", checkedAt).put("spider", spider).put("siteConfig", siteConfig).put("epgUrl", epgUrl).put("configBase", configBase)
        .put("runtimeSha256", runtimeSha256).put("runtimeConfigDigest", runtimeConfigDigest).put("runtimeApprovedAt", runtimeApprovedAt)
        .put("siteKey", siteKey).put("webParseApproved", webParseApproved).put("vipFlags", JSONArray(vipFlags))
    companion object {
        fun from(j: JSONObject) = Source(j.getString("id"), j.getString("name"), j.getString("url"),
            j.getInt("kind"), j.optBoolean("enabled", true), j.optString("origin"),
            j.optJSONObject("headers")?.let { h -> h.keys().asSequence().associateWith { h.getString(it) } } ?: emptyMap(),
            j.optString("health", "L0 · 配置已识别"), j.optLong("checkedAt"), j.optString("spider"), j.optString("siteConfig"), j.optString("epgUrl"), j.optString("configBase"),
            j.optString("runtimeSha256"), j.optString("runtimeConfigDigest"), j.optLong("runtimeApprovedAt"), j.optString("siteKey"),
            j.optBoolean("webParseApproved", false), playbackFlags(j.opt("vipFlags")))
    }
}
private fun JSONArray?.categoryNames(): List<String> = if (this == null) emptyList() else (0 until length()).mapNotNull { opt(it) as? String }

private val categoryNameDecoration = Regex("[\\s\\p{P}\\p{S}]")

internal fun categoryGroup(name: String): String = when (val normalized = java.text.Normalizer.normalize(name, java.text.Normalizer.Form.NFKC).replace(categoryNameDecoration, "").lowercase()) {
    "电影", "电影片", "影片" -> "电影"
    "连续剧", "电视剧", "剧集", "电视连续剧" -> "连续剧"
    "综艺", "综艺片", "综艺节目" -> "综艺"
    "动漫", "动漫片", "动画", "动画片" -> "动漫"
    else -> normalized
}
@androidx.compose.runtime.Immutable
data class Category(val id: String, val name: String, val parentId: String = "")

internal fun categoryDescendants(categories: List<Category>, parent: String): List<Category> {
    if (categories.none { it.parentId == parent && it.id != parent }) return emptyList()
    val ids = hashSetOf<String>()
    visitCategoryDescendants(parent, categories.groupBy(Category::parentId), ids)
    return categories.filter { it.id != parent && it.id in ids }
}

private fun visitCategoryDescendants(parent: String, children: Map<String, List<Category>>, visited: MutableSet<String>) {
    val pending = ArrayDeque<String>()
    visited.add(parent)
    pending.addLast(parent)
    while (pending.isNotEmpty()) {
        for (child in children[pending.removeLast()].orEmpty()) {
            if (visited.add(child.id)) pending.addLast(child.id)
        }
    }
}

internal fun categoryRoots(categories: List<Category>): List<Category> {
    val ids = categories.map { it.id }.toSet()
    return categories.filter { it.parentId.isBlank() || it.parentId !in ids }.ifEmpty { categories }
}

internal fun categoryRootId(categories: List<Category>, selected: String): String {
    val byId = categories.associateBy { it.id }; val visited = hashSetOf<String>()
    var current = selected
    while (visited.add(current)) {
        val parent = byId[current]?.parentId?.takeIf { it in byId } ?: return current
        current = parent
    }
    return selected
}

/** CMS parent IDs often have no direct videos; use an explicitly declared leaf, never guessed IDs. */
internal fun cmsCategoryTarget(categories: List<Category>, requested: String): String {
    if (requested.isBlank()) return requested
    val parents = categories.map { it.parentId }.toSet()
    return categoryDescendants(categories, requested).firstOrNull { it.id !in parents }?.id ?: requested
}
@androidx.compose.runtime.Immutable
data class CatalogFilterOption(val name: String, val value: String)
@androidx.compose.runtime.Immutable
data class CatalogFilter(val key: String, val name: String, val options: List<CatalogFilterOption>)
@androidx.compose.runtime.Immutable
data class Episode(val name: String, val url: String)
@androidx.compose.runtime.Immutable
data class PlayLine(val name: String, val episodes: List<Episode>)
@androidx.compose.runtime.Immutable
data class Media(val id: String, val sourceId: String, val remoteId: String, val title: String,
                 val poster: String = "", val summary: String = "", val remark: String = "",
                 val domain: String = "vod", val lines: List<PlayLine> = emptyList(), val tvgId: String = "", val tvgName: String = "", val locationPath: String = "",
                 val artist: String = "", val album: String = "", val albumArtist: String = "", val durationMs: Long = 0,
                 val discNumber: Int = 0, val trackNumber: Int = 0, val year: Int = 0, val format: String = "", val segment: CueSegment? = null,
                 val fileRevision: String = "", val musicDirectory: String = "",
                 val vodYear: String = "", val vodArea: String = "", val vodLang: String = "", val vodType: String = "",
                 val liveIdentityConflict: Boolean = false,
                 val vodTag: String = "",
                 val catchup: String = "",
                 val catchupSource: String = "",
                 val catchupDays: Int = 0) {
    fun json() = JSONObject().put("id", id).put("sourceId", sourceId).put("remoteId", remoteId)
        .put("title", title).put("poster", poster).put("summary", summary).put("remark", remark)
        .put("domain", domain).put("tvgId", tvgId).put("tvgName", tvgName).put("locationPath", locationPath)
        .put("artist", artist).put("album", album).put("albumArtist", albumArtist).put("durationMs", durationMs)
        .put("discNumber", discNumber).put("trackNumber", trackNumber).put("year", year).put("format", format).put("segment", segment?.json())
        .put("fileRevision", fileRevision).put("musicDirectory", musicDirectory)
        .put("vodYear", vodYear).put("vodArea", vodArea).put("vodLang", vodLang).put("vodType", vodType)
        .apply {
            if (liveIdentityConflict) put("liveIdentityConflict", true)
            if (vodTag.isNotBlank()) put("vodTag", vodTag)
            if (catchup.isNotBlank()) put("catchup", catchup)
            if (catchupSource.isNotBlank()) put("catchupSource", catchupSource)
            if (catchupDays > 0) put("catchupDays", catchupDays)
        }
        .put("lines", JSONArray(lines.map { line ->
            JSONObject().put("name", line.name).put("episodes", JSONArray(line.episodes.map {
                JSONObject().put("name", it.name).put("url", it.url)
            }))
        }))
    companion object {
        fun from(j: JSONObject) = Media(j.getString("id"), j.optString("sourceId"), j.optString("remoteId"),
            j.getString("title"), j.optString("poster"), j.optString("summary"), j.optString("remark"),
            j.optString("domain", "vod"), j.optJSONArray("lines").objects().map { line ->
                PlayLine(line.optString("name"), line.optJSONArray("episodes").objects().map {
                    Episode(it.getString("name"), it.getString("url"))
                })
            }, j.optString("tvgId"), j.optString("tvgName"), j.optString("locationPath"),
            j.optString("artist"), j.optString("album"), j.optString("albumArtist"), j.optLong("durationMs"),
            j.optInt("discNumber"), j.optInt("trackNumber"), j.optInt("year"), j.optString("format"),
            if (j.has("segment") && !j.isNull("segment")) CueSegment.from(j.getJSONObject("segment")) else null,
            j.optString("fileRevision"), j.optString("musicDirectory"),
            j.optString("vodYear"), j.optString("vodArea"), j.optString("vodLang"), j.optString("vodType"),
            j.optBoolean("liveIdentityConflict"), j.optString("vodTag"),
            j.optString("catchup"), j.optString("catchupSource"), j.optInt("catchupDays", 0))
    }
}
internal const val CATALOG_PAGE_COUNT_SENTINEL = 100_000

internal fun isSentinelPageCount(rawPageCount: Int, sourceKind: Int = -1, rawTotal: Int? = null): Boolean {
    if (rawPageCount <= 0) return true
    if (rawPageCount >= CATALOG_PAGE_COUNT_SENTINEL) return true
    if (sourceKind == 3 && (rawPageCount == 999 || rawPageCount == 9999)) {
        val totalUnreliable = rawTotal == null || rawTotal <= 0 || rawTotal == rawPageCount || rawTotal >= CATALOG_PAGE_COUNT_SENTINEL
        if (totalUnreliable) return true
    }
    return false
}

internal data class ResolvedPagination(val page: Int, val pageCount: Int, val pageCountKnown: Boolean)

internal fun parsePositiveLong(raw: Any?): Long? {
    if (raw == null || raw == JSONObject.NULL || raw is Boolean) return null
    return when (raw) {
        is Int -> raw.toLong().takeIf { it > 0L }
        is Long -> raw.takeIf { it > 0L }
        is Number -> {
            val value = raw.toDouble()
            if (!value.isFinite() || value <= 0.0 || value > Long.MAX_VALUE.toDouble()) null else value.toLong().takeIf { it > 0L }
        }
        is String -> {
            val cleaned = raw.trim().replace(",", "")
            if (cleaned.isEmpty()) null
            else cleaned.toLongOrNull()?.takeIf { it > 0L }
                ?: cleaned.toDoubleOrNull()?.takeIf { it.isFinite() && it > 0.0 && it <= Long.MAX_VALUE.toDouble() }?.toLong()?.takeIf { it > 0L }
        }
        else -> null
    }
}

internal fun resolvePagination(
    rawPage: Long?,
    rawPageCount: Long?,
    rawTotal: Long?,
    rawLimit: Long?,
    mediaSize: Int,
    requestedPage: Int,
    sourceKind: Int,
): ResolvedPagination {
    val page = rawPage?.coerceIn(1L, Int.MAX_VALUE.toLong())?.toInt() ?: requestedPage.coerceAtLeast(1)
    val totalInt = rawTotal?.takeIf { it in 1L until 10_000_000L }?.toInt()
    val limitInt = rawLimit?.takeIf { it in 1L..500L }?.toInt()

    val declaredCount = when {
        rawPageCount == null -> null
        rawPageCount >= CATALOG_PAGE_COUNT_SENTINEL.toLong() -> null
        else -> rawPageCount.toInt().takeUnless { isSentinelPageCount(it, sourceKind, totalInt) }
    }
    if (declaredCount != null) {
        // 请求第 N 页但上游仅返回 pagecount < N（常见于后续页省略/错填为 1）：若本页仍有内容，不误判为精确末尾，交由翻页状态机沿用前页总页数。
        if (declaredCount < page && mediaSize > 0) {
            return ResolvedPagination(page = page, pageCount = page, pageCountKnown = false)
        }
        return ResolvedPagination(page = page, pageCount = declaredCount.coerceAtLeast(1), pageCountKnown = true)
    }
    if (totalInt != null) {
        val derivedLimit = limitInt ?: if (page == 1 && mediaSize > 0) mediaSize else null
        if (derivedLimit != null && derivedLimit > 0) {
            val derived = ((totalInt.toLong() + derivedLimit - 1L) / derivedLimit)
                .coerceIn(1L, (CATALOG_PAGE_COUNT_SENTINEL - 1).toLong()).toInt()
            if (derived >= page || mediaSize == 0) {
                return ResolvedPagination(page = page, pageCount = derived.coerceAtLeast(1), pageCountKnown = true)
            }
        }
    }
    return ResolvedPagination(page = page, pageCount = page.coerceAtLeast(1), pageCountKnown = false)
}

@androidx.compose.runtime.Immutable
data class CatalogPage(val categories: List<Category>, val media: List<Media>, val page: Int, val pageCount: Int, val epgUrl: String = "",
                       val sourceFilters: Map<String, List<CatalogFilter>> = emptyMap(), val filtersProvided: Boolean = false,
                       val categoriesProvided: Boolean = false, val notice: String = "",
                       val detailUnsupported: Boolean = false, val pageCountKnown: Boolean = true)

internal fun isAggregateSearchMedia(source: Source, media: Media): Boolean {
    if (media.domain == "live" || media.lines.any { it.episodes.isNotEmpty() }) return false
    return source.indexOnly || media.remoteId.startsWith("msearch:", ignoreCase = true)
}

internal fun aggregateSearchQuery(media: Media): String {
    val title = media.title.trim()
    if (title.isNotEmpty()) return title
    if (media.remoteId.startsWith("msearch:", ignoreCase = true)) {
        val tagged = media.remoteId.substringAfter(':').trim()
        if (tagged.isNotEmpty() && !tagged.equals("true", ignoreCase = true) && !tagged.equals("false", ignoreCase = true) && !tagged.all(Char::isDigit)) {
            return tagged
        }
    }
    return ""
}
@androidx.compose.runtime.Immutable
data class ImportResult(val sources: List<Source>, val warehouses: List<Pair<String, String>>, val warnings: List<String>,
                        val origin: String = "", val revisionDiff: List<String> = emptyList(), val configBase: String = origin,
                        val networkRules: NetworkRuleBundle = NetworkRuleBundle())
@androidx.compose.runtime.Immutable
data class History(val media: Media, val episode: String, val position: Long, val duration: Long, val updated: Long, val line: String = "")
@androidx.compose.runtime.Immutable
data class SearchSourceStatus(val sourceId: String, val name: String, val state: String = "pending", val count: Int = 0, val error: String = "")

fun resumeSelection(media: Media, history: History?): Pair<Int, Int> {
    if (history == null) {
        // 首次打开未看过影片时：若首条线路/首集为 .iso 原盘镜像而同片提供非 .iso（如 .mkv/.mp4）流媒体版，优先默认选流媒体版。
        val firstLine = media.lines.firstOrNull()
        val firstEp = firstLine?.episodes?.firstOrNull()
        if (firstEp != null && IsoBlurayHint.looksLikeIso(firstEp.name, firstEp.url)) {
            media.lines.forEachIndexed { lineIdx, line ->
                val epIdx = line.episodes.indexOfFirst { !IsoBlurayHint.looksLikeIso(it.name, it.url) }
                if (epIdx >= 0) return lineIdx to epIdx
            }
        }
        return 0 to 0
    }
    val preferred = media.lines.indexOfFirst { it.name == history.line }
    val order = (listOf(preferred).filter { it >= 0 } + media.lines.indices.toList()).distinct()
    order.forEach { line ->
        val episode = media.lines[line].episodes.indexOfFirst { it.name == history.episode }
        if (episode >= 0) return line to episode
    }
    return -1 to -1
}

fun JSONArray?.objects(): List<JSONObject> = if (this == null) emptyList() else
    (0 until length()).mapNotNull { optJSONObject(it) }

object CatalogParser {
    private val htmlTag = Regex("<(?:!doctype\\s+html\\b|html\\b)", RegexOption.IGNORE_CASE)
    private val summaryBreakTag = Regex("<\\s*(?:br\\s*/?|/p|/div|/li)\\s*>", RegexOption.IGNORE_CASE)
    private val summaryTag = Regex("<[^>]+>")
    private val escapedHtmlTag = Regex("</?(?:p|br|div|span|b|i|strong|em|font|a|ul|ol|li|h[1-6])\\b[^>]*>", RegexOption.IGNORE_CASE)
    private val htmlEntityRegex = Regex("&(?:#(\\d{1,7})|#[xX]([0-9a-fA-F]{1,6})|([a-zA-Z]{2,12}));")
    private val horizontalBlankRegex = Regex("[ \\t\\u00A0\\u3000\\f]+")
    private val excessiveNewlineRegex = Regex("\\n{3,}")
    private val htmlNamedEntities = mapOf(
        "nbsp" to " ",
        "ensp" to " ",
        "emsp" to " ",
        "thinsp" to " ",
        "amp" to "&",
        "lt" to "<",
        "gt" to ">",
        "quot" to "\"",
        "apos" to "'",
        "ldquo" to "“",
        "rdquo" to "”",
        "lsquo" to "‘",
        "rsquo" to "’",
        "mdash" to "—",
        "ndash" to "–",
        "hellip" to "…",
        "middot" to "·",
        "bull" to "•",
        "copy" to "©",
        "reg" to "®",
    )

    private fun decodeHtmlEntitiesOnce(text: String): String {
        if ('&' !in text) return text
        return htmlEntityRegex.replace(text) { m ->
            val dec = m.groupValues[1]
            val hex = m.groupValues[2]
            val name = m.groupValues[3]
            when {
                dec.isNotEmpty() -> {
                    val cp = dec.toIntOrNull()
                    when {
                        cp == null -> m.value
                        cp == 0xA0 || cp == 0x3000 -> " "
                        cp == 0x09 || cp == 0x0A || (cp in 0x20..0x10FFFF && cp !in 0xD800..0xDFFF) -> String(Character.toChars(cp))
                        else -> m.value
                    }
                }
                hex.isNotEmpty() -> {
                    val cp = hex.toIntOrNull(16)
                    when {
                        cp == null -> m.value
                        cp == 0xA0 || cp == 0x3000 -> " "
                        cp == 0x09 || cp == 0x0A || (cp in 0x20..0x10FFFF && cp !in 0xD800..0xDFFF) -> String(Character.toChars(cp))
                        else -> m.value
                    }
                }
                else -> htmlNamedEntities[name.lowercase()] ?: m.value
            }
        }
    }

    internal fun summaryText(value: String): String {
        if (value.isBlank()) return ""
        val needsWork = '<' in value || '&' in value || '\r' in value || '\u00A0' in value ||
            '\u3000' in value || '\t' in value || "  " in value || "\n\n\n" in value
        if (!needsWork) return value.trim()
        var text = value.replace("\r\n", "\n").replace('\r', '\n')
        if ('<' in text) {
            text = text.replace(summaryBreakTag, "\n").replace(summaryTag, "")
        }
        if ('&' in text) {
            text = decodeHtmlEntitiesOnce(text)
            if ('&' in text) text = decodeHtmlEntitiesOnce(text)
            if ('<' in text) text = text.replace(summaryBreakTag, "\n").replace(escapedHtmlTag, "")
        }
        val lines = text.split('\n').map { line ->
            horizontalBlankRegex.replace(line, " ").trim()
        }
        return excessiveNewlineRegex.replace(lines.joinToString("\n"), "\n\n").trim()
    }

    fun isWebPage(text: String): Boolean {
        val start = text.trimStart().removePrefix("\uFEFF").trimStart()
        return start.startsWith('<') && htmlTag.containsMatchIn(start)
    }
    fun httpUrl(value: String, base: String = ""): String {
        val raw = value.trim()
        val trimmedBase = base.trim()
        require(raw.isNotEmpty() && '\\' !in raw && '\r' !in raw && '\n' !in raw && '\t' !in raw && '\\' !in trimmedBase) {
            "HTTP / HTTPS 地址格式无效"
        }
        val url = try {
            if (trimmedBase.isBlank()) URI(raw) else URI(trimmedBase).resolve(raw)
        } catch (err: Exception) {
            val syntaxError = err is java.net.URISyntaxException || err.cause is java.net.URISyntaxException
            if (!syntaxError) throw err
            // 仅对未百分比编码的中文路径或空格做 OkHttp 标准化回退，严禁反斜杠/控制字符，且保持仅 HTTP/HTTPS 与无内嵌凭证边界。
            val parsed = if (trimmedBase.isBlank()) raw.toHttpUrlOrNull() else trimmedBase.toHttpUrlOrNull()?.resolve(raw)
            require(parsed != null && parsed.scheme in listOf("http", "https") && parsed.username.isEmpty() && parsed.password.isEmpty() && '@' !in parsed.host) {
                "仅支持不含内嵌凭证的 HTTP / HTTPS 地址"
            }
            require(parsed.host.isNotBlank()) { "HTTP / HTTPS 域名无效" }
            return parsed.toString()
        }
        require(url.scheme in listOf("http", "https") && !url.rawAuthority.isNullOrBlank() && '@' !in url.rawAuthority && url.userInfo == null) {
            "仅支持不含内嵌凭证的 HTTP / HTTPS 地址"
        }
        // URI does not recognize Unicode DNS names; the existing HTTP client handles IDNA.
        val normalized = if (url.host.isNullOrBlank()) url.toString().toHttpUrlOrNull()?.toUri() else url
        require(normalized != null && !normalized.host.isNullOrBlank()) { "HTTP / HTTPS 域名无效" }
        return normalized.toASCIIString()
    }

    /**
     * 宽容解析影视海报地址：兼容 TVBox `@Referer=` / `@User-Agent=` 防盗链后缀、
     * 协议相对地址 `//...`、含空格/中文路径，以及 `type=3` 动态源的非 HTTP `source.url`（`csp_*`）。
     */
    fun posterUrl(raw: String, base: String = ""): String {
        val spec = PosterUrlPolicy.parse(raw)
        if (spec.url.isBlank()) return ""
        val candidate = when {
            spec.url.startsWith("//") -> "https:${spec.url}"
            else -> spec.url
        }
        val httpBase = base.trim().takeIf { it.startsWith("http://", true) || it.startsWith("https://", true) }.orEmpty()
        val normalizedUrl = runCatching { httpUrl(candidate, httpBase) }.getOrElse {
            val resolved = if (httpBase.isNotBlank()) httpBase.toHttpUrlOrNull()?.resolve(candidate) else candidate.toHttpUrlOrNull()
            if (resolved == null || resolved.scheme !in listOf("http", "https") || resolved.username.isNotEmpty() || resolved.password.isNotEmpty()) {
                return ""
            }
            resolved.toString()
        }
        if (spec.headers.isEmpty()) return normalizedUrl
        return buildString {
            append(normalizedUrl)
            spec.headers.forEach { (k, v) -> append('@').append(k).append('=').append(v) }
        }
    }

    fun requestHeaders(config: JSONObject): Map<String, String> {
        val header = config.optJSONObject("header")
        val result = header?.keys()?.asSequence()?.filter { it.lowercase() in listOf("user-agent", "referer", "origin", "accept") }
            ?.associateWith { header.getString(it).also { value -> require(!value.contains('\r') && !value.contains('\n')) { "请求头格式无效" } } }.orEmpty().toMutableMap()
        if (result.keys.none { it.equals("User-Agent", true) } && config.optString("ua").isNotBlank()) {
            val ua = config.getString("ua")
            require(!ua.contains('\r') && !ua.contains('\n')) { "请求头格式无效" }
            result["User-Agent"] = ua
        }
        return result
    }

    /** Removes trailing commas before closing braces/brackets, respecting string contexts. */
    private fun stripTrailingCommas(s: String): String {
        val sb = StringBuilder(s.length)
        var inString = false; var escaped = false
        for (i in s.indices) {
            val c = s[i]
            if (escaped) { escaped = false; sb.append(c); continue }
            when {
                c == '\\' && inString -> { escaped = true; sb.append(c) }
                c == '"' -> { inString = !inString; sb.append(c) }
                c == ',' && !inString -> {
                    var j = i + 1
                    while (j < s.length && s[j].isWhitespace()) j++
                    if (j < s.length && (s[j] == '}' || s[j] == ']')) continue
                    sb.append(c)
                }
                else -> sb.append(c)
            }
        }
        return sb.toString()
    }

    fun import(text: String, origin: String, base: String = origin): ImportResult {
        require(text.toByteArray().size <= 4 * 1024 * 1024) { "配置超过 4 MB（首版上限），请拆分后导入" }
        // 自动解包伪装图片/** Base64 或 TVBox AES-128-CBC 加密配置，同时保持非 JSON 直播文本原样透传。
        val envelope = ConfigEnvelopeDecoder.decode(text)
        val original = envelope.text.removePrefix("\uFEFF")
        val clean = if (original.trimStart().let { it.startsWith("{") || it.startsWith("//") || it.startsWith("/*") })
            configWithoutComments(original).takeIf { it.trimStart().startsWith("{") } ?: original else original
        if (!clean.trimStart().startsWith("{")) {
            val live = live(clean, "preview", origin)
            require(live.isNotEmpty()) { "不是可识别的 TVBox 配置、M3U 或分组直播文本" }
            // 直播列表既可以是远程地址，也可以是本地文件（Download / 应用配置目录 / 系统选择器）。
            // pairing:// 仍拒绝：它是手机推送配置的一次性通道，事后无法再次读取。
            val scheme = origin.substringBefore(':', "").lowercase()
            require(scheme in setOf("http", "https", "file", "content")) {
                "直播列表地址无效：仅支持 http(s)、file:// 或 content://"
            }
            return ImportResult(listOf(Source(stableId(origin), "直播列表", base, -1, origin = origin, configBase = base)), emptyList(), emptyList(), origin, configBase = base)
        }
        val j = JSONObject(stripTrailingCommas(clean))
        val warehouses = j.optJSONArray("urls").objects().map {
            it.optString("name", "仓库") to httpUrl(it.getString("url"), base)
        }
        require(warehouses.size <= 20) { "仓库引用超过 20 个上限" }
        val warnings = mutableListOf<String>()
        val networkRules = NetworkRuleParser.parse(j)
        if (envelope.format != "plain") {
            warnings += "已自动解包加密/伪装配置（${envelope.format}）"
        }
        val vipFlags = playbackFlags(j.opt("flags"))
        val sites = j.optJSONArray("sites").objects().mapNotNull { site ->
            val name = site.optString("name", site.optString("key", "未命名来源"))
            val type = site.optInt("type", 1)
            val raw = site.optString("api")
            if (raw.isBlank()) { warnings += "$name：没有接口地址"; null }
            else {
                val api = if (raw.startsWith("csp_") || raw.startsWith("class:")) raw else
                    runCatching { httpUrl(raw, site.optJSONObject("_freedesk")?.optString("configBase")?.takeIf { it.isNotBlank() }?.let { httpUrl(it) } ?: base) }.getOrElse { warnings += "$name：无效接口地址"; return@mapNotNull null }
                if (type == 3) warnings += "$name：动态代码待审核，当前不会执行"
                // Site identity is repositoryId + siteKey; a changed api must not break favorites, history or approvals.
                val storedKey = site.optString("key").ifBlank { name }
                val identity = MergedSourceIdentity.read(site, base, storedKey)
                val siteKey = identity.siteKey
                Source(stableId(origin, storedKey), name, api, type, origin = origin, headers = requestHeaders(site),
                    spider = site.optString("jar").ifBlank { j.optString("spider") }, siteConfig = site.toString(), configBase = identity.base, siteKey = siteKey, vipFlags = identity.flags ?: vipFlags)
            }
        }.toMutableList()
        require(sites.size <= 500) { "单仓站点超过 500 个上限" }
        j.optJSONArray("lives").objects().forEach { live ->
            val raw = live.optString("url")
            if (raw.isNotBlank()) runCatching { httpUrl(raw, base) }.onSuccess { url ->
                val epg = live.optString("epg").ifBlank { live.optString("epgUrl") }
                sites += Source(stableId(origin, url), live.optString("name", "直播"), url, -1, origin = origin, headers = requestHeaders(live), configBase = base,
                    epgUrl = epgUrlCandidates(epg, base).joinToString(","))
            }.onFailure { warnings += "直播配置地址无效" }
        }
        require(sites.isNotEmpty() || warehouses.isNotEmpty()) { "没有可导入的站点或仓库" }
        return ImportResult(sites.distinctBy { it.id }, warehouses, warnings, origin, configBase = base, networkRules = networkRules)
    }

    fun json(text: String, source: Source, requestedPage: Int = 1): CatalogPage {
        val outer = JSONObject(text)
        val nested = outer.optJSONObject("data")
        val j = if (nested != null && !outer.has("list") && !outer.has("class")) nested else outer
        if (!j.has("list") && outer.optJSONArray("data") != null) j.put("list", outer.getJSONArray("data"))
        require(j.has("list") || j.has("class") || j.has("filters")) { "来源未返回目录结构" }
        require(!j.has("list") || j.optJSONArray("list") != null) { "来源目录列表格式无效" }
        require(!j.has("class") || j.isNull("class") || j.optJSONArray("class") != null) { "来源分类列表格式无效" }
        val rawCategories = j.optJSONArray("class")
        require(rawCategories == null || rawCategories.length() <= 500) { "来源分类超过500项上限" }
        val declaredCategories = rawCategories.objects().mapNotNull {
            val id = it.optString("type_id").ifBlank { it.optString("id") }.trim()
            val name = it.optString("type_name").ifBlank { it.optString("name") }.trim()
            if (id.isEmpty() || name.isEmpty()) null else Category(
                id,
                name,
                it.optString("type_pid").ifBlank { it.optString("pid") }.trim().takeUnless { pid -> pid == "0" }.orEmpty()
            )
        }
        val categories = source.visibleCategories(declaredCategories).distinctBy { it.id }
        val media = j.optJSONArray("list").objects().map { row ->
            val id = row.optString("vod_id")
            val playback = row.optString("vod_play_url")
            val lines = if (playback.isBlank()) emptyList() else {
                val names = row.optString("vod_play_from").split("$$$")
                playback.split("$$$").mapIndexedNotNull { index, line ->
                    val episodes = line.split('#').filter { it.isNotBlank() }.map { raw ->
                        val cut = raw.indexOf('$')
                        if (cut < 0) Episode("播放", raw) else Episode(raw.substring(0, cut), raw.substring(cut + 1))
                    }
                    if (episodes.isEmpty()) null else PlayLine(names.getOrElse(index) { "线路 ${index + 1}" }, episodes)
                }
            }
            Media(stableId(source.id, id), source.id, id, row.optString("vod_name", "未命名"),
                row.optString("vod_pic").takeIf { it.isNotBlank() }?.let { posterUrl(it, source.url) }.orEmpty(), summaryText(row.optString("vod_content").ifBlank { row.optString("vod_blurb") }),
                row.optString("vod_remarks"), lines = lines,
                vodYear = row.optString("vod_year").trim(), vodArea = row.optString("vod_area").trim().replace('/', ',').split(',').firstOrNull()?.trim().orEmpty(),
                vodLang = row.optString("vod_lang").trim(), vodType = row.optString("vod_type").orEmpty().trim(),
                vodTag = row.optString("vod_tag").trim())
        }.distinctBy { it.id }
        val containers = buildList {
            add(j)
            if (j !== outer) add(outer)
            j.optJSONObject("pagination")?.let { add(it) }
            j.optJSONObject("pageInfo")?.let { add(it) }
            if (j !== outer) {
                outer.optJSONObject("pagination")?.let { add(it) }
                outer.optJSONObject("pageInfo")?.let { add(it) }
            }
        }
        fun firstLong(vararg keys: String): Long? {
            for (container in containers) {
                for (key in keys) {
                    if (!container.has(key) || container.isNull(key)) continue
                    parsePositiveLong(container.opt(key))?.let { return it }
                }
            }
            return null
        }
        val pagination = resolvePagination(
            rawPage = firstLong("page", "pg", "pageIndex", "page_index", "current", "currentPage", "current_page"),
            rawPageCount = firstLong("pagecount", "pageCount", "page_count", "total_pages", "totalPages", "pages", "maxPage", "max_page", "last_page", "lastPage"),
            rawTotal = firstLong("total", "recordcount", "recordCount", "total_count", "totalCount"),
            rawLimit = firstLong("limit", "pagesize", "pageSize", "page_size", "per_page", "perPage"),
            mediaSize = media.size,
            requestedPage = requestedPage,
            sourceKind = source.kind,
        )
        return CatalogPage(categories, media, pagination.page, pagination.pageCount,
            sourceFilters = filters(j), filtersProvided = j.has("filters"), categoriesProvided = j.has("class"), notice = source.categoryWarning(declaredCategories),
            detailUnsupported = j.optBoolean("_freedeskDetailUnsupported", false), pageCountKnown = pagination.pageCountKnown)
    }

    private fun filters(j: JSONObject): Map<String, List<CatalogFilter>> {
        if (!j.has("filters") || j.isNull("filters")) return emptyMap()
        val root = j.optJSONObject("filters") ?: return emptyMap()
        require(root.length() <= 500) { "来源筛选分类超过 500 个上限" }
        val result = linkedMapOf<String, List<CatalogFilter>>()
        val catKeys = root.keys()
        while (catKeys.hasNext()) {
            val category = catKeys.next()
            require(category.length in 1..128) { "来源筛选分类标识无效" }
            val rows = root.optJSONArray(category) ?: continue
            require(rows.length() <= 20) { "单分类筛选项超过 20 个上限" }
            val keys = hashSetOf<String>()
            val parsedRows = mutableListOf<CatalogFilter>()
            for (index in 0 until rows.length()) {
                val row = rows.optJSONObject(index) ?: continue
                val key = row.optString("key").trim()
                if (key.isEmpty() || !keys.add(key)) continue
                val name = row.optString("name").trim()
                    .ifBlank { row.optString("title").trim() }
                    .ifBlank { key }
                require(key.length in 1..128 && name.length in 1..128) { "来源筛选名称或标识无效、重复" }
                val values = row.optJSONArray("value") ?: continue
                if (values.length() == 0) continue
                require(values.length() <= 300) { "来源筛选选项数量须为 1 至 300" }
                val options = mutableListOf<CatalogFilterOption>()
                for (n in 0 until values.length()) {
                    val option = values.optJSONObject(n) ?: continue
                    val hasN = option.has("n") && !option.isNull("n")
                    val hasName = option.has("name") && !option.isNull("name")
                    val hasV = option.has("v") && !option.isNull("v")
                    val hasValue = option.has("value") && !option.isNull("value")
                    if (!hasN && !hasName && !hasV && !hasValue) continue
                    val label = if (hasN) option.optString("n") else option.optString("name")
                    val value = if (hasV) option.optString("v") else option.optString("value")
                    // Some sources ship an option with an empty label; the value is shown instead.
                    require(label.length in 0..128 && value.length <= 1024) { "来源筛选选项无效 · 标签${label.length}字 · 值${value.length}字" }
                    options += CatalogFilterOption(label, value)
                }
                val distinct = options.distinctBy { it.value }
                if (distinct.isNotEmpty()) parsedRows += CatalogFilter(key, name, distinct)
            }
            if (parsedRows.isNotEmpty()) result[category] = parsedRows
        }
        return result
    }

    fun live(text: String, sourceId: String, base: String): List<Media> {
        require(!isWebPage(text)) { "直播接口返回网页而非播放列表" }
        class ChannelAcc(
            val key: String,
            val label: String,
            val group: String,
            var logo: String,
            var tvgId: String,
            var tvgName: String,
            var conflict: Boolean,
            var catchup: String,
            var catchupSource: String,
            var catchupDays: Int,
        ) {
            val seenUrls = linkedSetOf<String>()
            val routes = mutableListOf<Pair<String, Episode>>()
        }
        val result = linkedMapOf<String, ChannelAcc>()
        var name = ""
        var group = "默认分组"
        var logo = ""
        var tvgId = ""
        var tvgName = ""
        var catchupSpec = LiveCatchupAndProtocol.CatchupSpec()
        var pendingHeaders = linkedMapOf<String, String>()
        fun normTvgId(v: String) = v.trim().lowercase().replace(Regex("[^a-z0-9\\u4e00-\\u9fa5]"), "")
        text.lineSequence().forEach { raw ->
            val line = raw.trim().removePrefix("\uFEFF")
            when {
                line.startsWith("#EXTINF:", ignoreCase = true) -> {
                    name = line.substringAfterLast(',').ifBlank { "未命名频道" }
                    group = LIVE_GROUP_REGEX.find(line)?.groupValues?.get(1)?.ifBlank { null } ?: group.ifBlank { "默认分组" }
                    logo = LIVE_LOGO_REGEX.find(line)?.groupValues?.get(1) ?: ""
                    tvgId = LIVE_TVG_ID_REGEX.find(line)?.groupValues?.get(1) ?: ""
                    tvgName = LIVE_TVG_NAME_REGEX.find(line)?.groupValues?.get(1) ?: ""
                    catchupSpec = LiveCatchupAndProtocol.parseCatchupFromExtinf(line)
                    pendingHeaders = linkedMapOf()
                }
                line.startsWith("#EXTGRP:", ignoreCase = true) -> {
                    val g = line.substringAfter(':').trim()
                    if (g.isNotBlank()) group = g
                }
                line.startsWith("#EXTVLCOPT:", ignoreCase = true) -> {
                    val opt = line.substringAfter(':').trim()
                    val eq = opt.indexOf('=')
                    if (eq > 0) {
                        val k = opt.substring(0, eq).trim().lowercase()
                        val v = opt.substring(eq + 1).trim()
                        if (v.isNotBlank()) when (k) {
                            "http-user-agent" -> pendingHeaders["User-Agent"] = v
                            "http-referrer", "http-referer" -> pendingHeaders["Referer"] = v
                            "http-origin" -> pendingHeaders["Origin"] = v
                        }
                    }
                }
                line.startsWith("#KODIPROP:", ignoreCase = true) -> {
                    val prop = line.substringAfter(':').trim()
                    if (prop.startsWith("inputstream.adaptive.stream_headers=", ignoreCase = true)) {
                        prop.substringAfter('=').split('&').forEach { kv ->
                            val eq = kv.indexOf('=')
                            if (eq > 0) {
                                val k = kv.substring(0, eq).trim()
                                val v = runCatching { java.net.URLDecoder.decode(kv.substring(eq + 1).trim(), "UTF-8") }.getOrElse { kv.substring(eq + 1).trim() }
                                if (k.isNotBlank() && v.isNotBlank()) pendingHeaders[k] = v
                            }
                        }
                    }
                }
                line.endsWith(",#genre#", true) -> group = line.substringBefore(',').ifBlank { "默认分组" }
                line.isNotBlank() && !line.startsWith('#') -> {
                    val lower = line.lowercase()
                    val startsWithProtocol = lower.startsWith("http://") || lower.startsWith("https://") ||
                        lower.startsWith("//") ||
                        lower.startsWith("rtmp://") || lower.startsWith("rtmps://") ||
                        lower.startsWith("rtsp://") || lower.startsWith("rtsps://") ||
                        lower.startsWith("rtp://") || lower.startsWith("udp://")
                    val hasName = line.contains(',') && !startsWithProtocol
                    if (!hasName && name.isBlank() && !startsWithProtocol) return@forEach
                    val label = if (hasName) line.substringBefore(',').trim() else name.ifBlank { "频道 ${result.size + 1}" }
                    val entries = (if (hasName) line.substringAfter(',') else line).split('#')
                        .mapNotNull { LiveCatchupAndProtocol.parseLiveEntry(it, base, pendingHeaders) }
                    if (entries.isNotEmpty()) {
                        val key = stableId(sourceId, group, label)
                        val acc = result.getOrPut(key) {
                            ChannelAcc(
                                key = key,
                                label = label,
                                group = group,
                                logo = logo,
                                tvgId = tvgId,
                                tvgName = tvgName,
                                conflict = false,
                                catchup = catchupSpec.mode,
                                catchupSource = catchupSpec.sourceTemplate,
                                catchupDays = catchupSpec.days,
                            )
                        }
                        if (acc.logo.isBlank() && logo.isNotBlank()) acc.logo = logo
                        val oldId = acc.tvgId
                        if (oldId.isNotBlank() && tvgId.isNotBlank() && normTvgId(oldId) != normTvgId(tvgId)) {
                            acc.conflict = true
                        }
                        if (acc.tvgId.isBlank() && tvgId.isNotBlank()) acc.tvgId = tvgId
                        if (acc.tvgName.isBlank() && tvgName.isNotBlank()) acc.tvgName = tvgName
                        if (acc.catchup.isBlank() && catchupSpec.mode.isNotBlank()) acc.catchup = catchupSpec.mode
                        if (acc.catchupSource.isBlank() && catchupSpec.sourceTemplate.isNotBlank()) acc.catchupSource = catchupSpec.sourceTemplate
                        if (catchupSpec.days > acc.catchupDays) acc.catchupDays = catchupSpec.days
                        entries.forEach { parsed ->
                            if (acc.seenUrls.add(parsed.url)) {
                                acc.routes += (parsed.label to Episode(label, parsed.url))
                            }
                        }
                    }
                    name = ""; logo = ""; tvgId = ""; tvgName = ""; catchupSpec = LiveCatchupAndProtocol.CatchupSpec()
                    pendingHeaders = linkedMapOf()
                }
            }
        }
        return result.values.map { acc ->
            Media(
                id = acc.key,
                sourceId = sourceId,
                remoteId = acc.key,
                title = acc.label,
                poster = acc.logo,
                remark = acc.group,
                domain = "live",
                lines = acc.routes.mapIndexed { i, (routeLabel, ep) ->
                    val lineName = if (routeLabel.isNotBlank()) "线路 ${i + 1} · $routeLabel" else "线路 ${i + 1}"
                    PlayLine(lineName, listOf(ep))
                },
                tvgId = acc.tvgId,
                tvgName = acc.tvgName,
                liveIdentityConflict = acc.conflict,
                catchup = acc.catchup,
                catchupSource = acc.catchupSource,
                catchupDays = acc.catchupDays,
            )
        }
    }
}



