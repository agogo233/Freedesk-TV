package com.freedesk.tv

import org.json.JSONObject
import java.net.URI
import java.net.URLEncoder
import java.util.Base64

/** CatVod HTTP profile. Does not execute downloaded code or infer other dialects. */
object RemoteSource {
    fun parameters(source: Source, category: String = "", page: Int = 1, query: String = "", detail: String = "",
                   play: String = "", flag: String = "", filters: Map<String, String> = emptyMap()): Map<String, String> {
        val config = JSONObject(source.siteConfig.ifBlank { "{}" })
        val args = linkedMapOf<String, String>()
        val extend = config.opt("ext")?.takeUnless { it == JSONObject.NULL }?.toString().orEmpty()
        if (extend.isNotBlank()) args["extend"] = if (extend.startsWith("./") || extend.startsWith("../"))
            CatalogParser.httpUrl(extend, source.configBase.ifBlank { source.origin }) else extend
        when {
            play.isNotBlank() -> { args["play"] = play; args["flag"] = flag }
            detail.isNotBlank() -> { args["ac"] = "detail"; args["ids"] = detail }
            query.isNotBlank() -> { args["ac"] = "detail"; args["wd"] = query; args["quick"] = "false"; args["pg"] = page.toString() }
            category.isNotBlank() -> {
                args["ac"] = "detail"; args["t"] = category; args["pg"] = page.toString(); args["filter"] = "true"
                args["ext"] = Base64.getEncoder().encodeToString(JSONObject(filters).toString().toByteArray(Charsets.UTF_8))
            }
            else -> args["filter"] = "true"
        }
        return args
    }

    fun post(source: Source): Boolean = when (JSONObject(source.siteConfig.ifBlank { "{}" }).optString("freedeskProfile", "catvod-get-v1")) {
        "catvod-get-v1" -> false
        "catvod-post-v1" -> true
        else -> error("未支持的 T4 协议档案")
    }

    fun encode(args: Map<String, String>) = args.entries.joinToString("&") { (k, v) ->
        URLEncoder.encode(k, "UTF-8") + "=" + URLEncoder.encode(v, "UTF-8")
    }
    fun url(api: String, args: Map<String, String>): String {
        val existing = URI(api).rawQuery.orEmpty().split('&').filter { it.isNotBlank() && java.net.URLDecoder.decode(it.substringBefore('='), "UTF-8") !in args }
        return api.substringBefore('#').substringBefore('?') + "?" + (existing + encode(args).takeIf { it.isNotEmpty() }).filterNotNull().joinToString("&")
    }
}

data class PlaybackQualityCandidate(
    val label: String,
    val url: String,
    val rank: Int,
    val isLoopbackProxy: Boolean = false,
    val fallbackOnly: Boolean = false,
    val headers: Map<String, String> = emptyMap(),
)

private const val KEY_QUALITY_CANDIDATES = "freedeskQualityCandidates"

private fun looksLikePlaybackTarget(value: String): Boolean =
    value.startsWith("http://", true) || value.startsWith("https://", true) ||
        value.startsWith("proxy://", true) || value.startsWith("//") ||
        value.startsWith("./") || value.startsWith("../") || value.startsWith("/")

private fun qualityRankFor(label: String): Int {
    val lower = label.lowercase()
    return when {
        "原画" in label -> 100
        "4k" in lower || "2160" in lower -> 90
        "蓝光" in label || "bluray" in lower || "remux" in lower -> 85
        "臻彩" in label || "杜比" in label || "hdr" in lower -> 80
        "超清" in label || "1080" in lower || "fhd" in lower -> 60
        "高清" in label || "720" in lower || "hd" in lower -> 40
        "标清" in label || "480" in lower -> 20
        else -> 50
    }
}

internal fun isLoopbackProxyUrl(url: String): Boolean {
    if (url.startsWith("proxy://", true)) return true
    val uri = runCatching { URI(url) }.getOrNull() ?: return false
    val host = uri.host?.lowercase() ?: return false
    return host == "127.0.0.1" || host == "localhost" || host == "::1"
}

private fun isDisallowedDirectHost(host: String): Boolean {
    val lower = host.lowercase().trim('[', ']')
    if (lower.isBlank() || lower == "localhost" || lower.endsWith(".local")) return true
    if (lower == "::1" || lower.startsWith("fe80:") || lower.startsWith("fc") || lower.startsWith("fd")) return true
    val v4 = Regex("^(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})$").matchEntire(lower)
    if (v4 != null) {
        val a = v4.groupValues[1].toIntOrNull() ?: return true
        val b = v4.groupValues[2].toIntOrNull() ?: return true
        if (a == 127 || a == 10 || a == 0) return true
        if (a == 169 && b == 254) return true
        if (a == 172 && b in 16..31) return true
        if (a == 192 && b == 168) return true
        if (a == 100 && b in 64..127) return true
    }
    return false
}

/**
 * 仅对 `127.0.0.1:<port>/...?url=<上游直链>` 形态的本地多线程代理提取安全去壳兜底候选；
 * 严格拒绝非 http(s)、内嵌凭据、回环/内网地址（防 SSRF），并安全合并允许的请求头。
 */
internal fun unwrapLoopbackProxyFallback(
    proxyUrl: String,
    baseHeaders: Map<String, String> = emptyMap(),
): PlaybackQualityCandidate? {
    if (!isLoopbackProxyUrl(proxyUrl) || proxyUrl.startsWith("proxy://", true)) return null
    val uri = runCatching { URI(proxyUrl) }.getOrNull() ?: return null
    val rawQuery = uri.rawQuery ?: return null
    val queryMap = linkedMapOf<String, String>()
    for (part in rawQuery.split('&')) {
        if (part.isBlank()) continue
        val eq = part.indexOf('=')
        if (eq <= 0) continue
        val k = runCatching { java.net.URLDecoder.decode(part.substring(0, eq), "UTF-8") }.getOrNull()?.lowercase() ?: continue
        val v = runCatching { java.net.URLDecoder.decode(part.substring(eq + 1), "UTF-8") }.getOrNull() ?: continue
        queryMap[k] = v
    }
    val rawUpstream = queryMap["url"]?.trim().orEmpty()
    if (rawUpstream.isBlank()) return null
    val normalizedUpstream = if (rawUpstream.startsWith("//")) "https:$rawUpstream" else rawUpstream
    val target = runCatching { URI(normalizedUpstream) }.getOrNull() ?: return null
    val scheme = target.scheme?.lowercase() ?: return null
    if (scheme != "http" && scheme != "https") return null
    if (!target.userInfo.isNullOrBlank()) return null
    val host = target.host ?: return null
    if (isDisallowedDirectHost(host)) return null
    val validated = runCatching { CatalogParser.httpUrl(normalizedUpstream, "") }.getOrNull() ?: return null

    val mergedHeaders = linkedMapOf<String, String>()
    mergedHeaders.putAll(baseHeaders)
    val allowed = setOf("user-agent", "referer", "origin", "accept", "cookie", "authorization")
    queryMap["ua"]?.trim()?.takeIf { it.isNotBlank() && '\r' !in it && '\n' !in it }?.let { ua ->
        // 兼容 Android API 21（不使用 Map.putIfAbsent）且按大小写不敏感去重。
        if (mergedHeaders.keys.none { existingKey -> existingKey.equals("User-Agent", ignoreCase = true) }) {
            mergedHeaders["User-Agent"] = ua
        }
    }
    queryMap["header"]?.trim()?.takeIf { it.startsWith("{") }?.let { rawHeaderJson ->
        runCatching { JSONObject(rawHeaderJson) }.getOrNull()?.let { obj ->
            for (k in obj.keys().asSequence()) {
                if (k.lowercase() !in allowed || obj.isNull(k)) continue
                val v = obj.optString(k, "")
                if (v.isNotBlank() && v.length <= 8192 && '\r' !in v && '\n' !in v) {
                    mergedHeaders[k] = v
                }
            }
        }
    }
    return PlaybackQualityCandidate(
        label = "直链兜底",
        url = validated,
        rank = -1,
        isLoopbackProxy = false,
        fallbackOnly = true,
        headers = mergedHeaders,
    )
}

internal fun extractPlaybackQualityCandidates(j: JSONObject): List<PlaybackQualityCandidate> {
    val arr = j.optJSONArray(KEY_QUALITY_CANDIDATES) ?: return emptyList()
    val out = mutableListOf<PlaybackQualityCandidate>()
    for (i in 0 until arr.length()) {
        val item = arr.optJSONObject(i) ?: continue
        val url = item.optString("url").trim()
        if (url.isBlank()) continue
        val headerObj = item.optJSONObject("headers")
        val hdrs = linkedMapOf<String, String>()
        if (headerObj != null) {
            for (k in headerObj.keys().asSequence()) {
                val v = headerObj.optString(k, "")
                if (v.isNotBlank()) hdrs[k] = v
            }
        }
        out += PlaybackQualityCandidate(
            label = item.optString("label"),
            url = url,
            rank = item.optInt("rank", 50),
            isLoopbackProxy = item.optBoolean("isLoopbackProxy", false),
            fallbackOnly = item.optBoolean("fallbackOnly", false),
            headers = hdrs,
        )
    }
    return out
}

internal fun putQualityCandidates(j: JSONObject, candidates: List<PlaybackQualityCandidate>) {
    if (candidates.isEmpty()) {
        j.remove(KEY_QUALITY_CANDIDATES)
        return
    }
    val arr = org.json.JSONArray()
    val seen = hashSetOf<String>()
    for (c in candidates) {
        if (c.url.isBlank() || !seen.add(c.url)) continue
        val obj = JSONObject()
            .put("label", c.label)
            .put("url", c.url)
            .put("rank", c.rank)
            .put("isLoopbackProxy", c.isLoopbackProxy)
            .put("fallbackOnly", c.fallbackOnly)
        if (c.headers.isNotEmpty()) {
            val h = JSONObject()
            c.headers.forEach { (k, v) -> h.put(k, v) }
            obj.put("headers", h)
        }
        arr.put(obj)
    }
    j.put(KEY_QUALITY_CANDIDATES, arr)
}

/**
 * 兼容 CatVod/网盘源 `playerContent` 返回多画质 `url` JSONArray（如 `["原画","http://...","超清","http://..."]`）
 * 及协议相对地址 `//...`：默认首选 4K/原画写入 `url`，同时保留完整有序候选到 `freedeskQualityCandidates`。
 */
internal fun normalizePlaybackUrlField(j: JSONObject): String {
    val baseHeaders = runCatching { playbackHeaders(j) }.getOrDefault(emptyMap())
    val raw = j.opt("url")
    if (raw == null || raw == JSONObject.NULL) {
        j.put("url", "")
        j.remove(KEY_QUALITY_CANDIDATES)
        return ""
    }
    if (raw is String) {
        val trimmed = raw.trim()
        val normalized = if (trimmed.startsWith("//")) "https:$trimmed" else trimmed
        if (normalized != raw) j.put("url", normalized)
        val existing = extractPlaybackQualityCandidates(j)
        if (normalized.isNotBlank() && existing.any { it.url == normalized }) {
            return normalized
        }
        val candidates = mutableListOf<PlaybackQualityCandidate>()
        if (normalized.isNotBlank()) {
            val loopback = isLoopbackProxyUrl(normalized)
            candidates += PlaybackQualityCandidate("", normalized, 50, isLoopbackProxy = loopback)
            if (loopback) unwrapLoopbackProxyFallback(normalized, baseHeaders)?.let { candidates += it }
        }
        putQualityCandidates(j, candidates)
        return normalized
    }
    if (raw is org.json.JSONArray) {
        val pairs = mutableListOf<Pair<String, String>>()
        val firstObj = raw.optJSONObject(0)
        if (firstObj != null) {
            for (i in 0 until raw.length()) {
                val obj = raw.optJSONObject(i) ?: continue
                val label = obj.optString("name").ifBlank { obj.optString("label") }.trim()
                val target = obj.optString("url").trim()
                if (target.isNotEmpty()) pairs += label to target
            }
        } else {
            val first = raw.optString(0).trim()
            val isLabeledPairs = raw.length() >= 2 && !looksLikePlaybackTarget(first) &&
                (1 until raw.length() step 2).any { idx -> raw.optString(idx).trim().isNotEmpty() }
            if (isLabeledPairs) {
                var i = 0
                while (i + 1 < raw.length()) {
                    val label = raw.optString(i).trim()
                    val target = raw.optString(i + 1).trim()
                    if (target.isNotEmpty()) pairs += label to target
                    i += 2
                }
            } else {
                for (i in 0 until raw.length()) {
                    val target = raw.optString(i).trim()
                    if (target.isNotEmpty()) pairs += "" to target
                }
            }
        }
        val validPairs = pairs.filter { looksLikePlaybackTarget(it.second) }.ifEmpty { pairs }
        val ranked = validPairs.mapIndexed { idx, (label, target) ->
            val normalized = if (target.startsWith("//")) "https:$target" else target
            IndexedValue(
                idx,
                PlaybackQualityCandidate(
                    label = label,
                    url = normalized,
                    rank = qualityRankFor(label),
                    isLoopbackProxy = isLoopbackProxyUrl(normalized),
                )
            )
        }.sortedWith(compareByDescending<IndexedValue<PlaybackQualityCandidate>> { it.value.rank }.thenBy { it.index })
            .map { it.value }
            .toMutableList()

        // 仅为本地多线程代理候选追加末级去壳直链兜底（按出现顺序去重）
        val directFallbacks = ranked.filter { it.isLoopbackProxy }
            .mapNotNull { unwrapLoopbackProxyFallback(it.url, baseHeaders) }
        ranked += directFallbacks

        val selected = ranked.firstOrNull()?.url.orEmpty()
        j.put("url", selected)
        putQualityCandidates(j, ranked)
        return selected
    }
    return raw.toString().trim().also {
        j.put("url", it)
        j.remove(KEY_QUALITY_CANDIDATES)
    }
}

/** CatVod playUrl is an address prefix for direct and web play, not an implicit parse flag. */
internal fun playbackResult(text: String, base: String): JSONObject = JSONObject(text).apply {
    val normalizedUrl = normalizePlaybackUrlField(this)
    val rawPrefix = opt("playUrl")
    require(rawPrefix == null || rawPrefix == JSONObject.NULL || rawPrefix is String) { "播放地址前缀格式无效" }
    val prefix = (rawPrefix as? String).orEmpty().trim()
    if (prefix.isNotBlank()) {
        require(!prefix.startsWith("json:", true) && !prefix.startsWith("parse:", true)) { "JSON或命名解析器不能作为直接播放地址" }
        put("url", CatalogParser.httpUrl(prefix + normalizedUrl, base))
        val updated = extractPlaybackQualityCandidates(this).map { c ->
            if (c.fallbackOnly) c else c.copy(url = CatalogParser.httpUrl(prefix + c.url, base))
        }
        putQualityCandidates(this, updated)
    }
    remove("playUrl")
}

internal fun playbackHeaders(j: JSONObject): Map<String, String> {
    val raw = j.opt("header").takeUnless { it == null || it == JSONObject.NULL } ?: j.opt("headers")
    val header = when (raw) {
        is JSONObject -> raw
        is String -> if (raw.isBlank()) JSONObject() else JSONObject(raw)
        null, JSONObject.NULL -> JSONObject()
        else -> error("播放请求头格式无效")
    }
    require(header.length() <= 32) { "播放请求头过多" }
    val allowed = setOf("user-agent", "referer", "origin", "accept", "cookie", "authorization")
    val mapped = linkedMapOf<String, String>()
    for (key in header.keys().asSequence()) {
        if (key.lowercase() !in allowed || header.isNull(key)) continue
        val value = header.optString(key, "")
        if (value.isBlank()) continue
        require(value.length <= 8192 && '\r' !in value && '\n' !in value) { "播放请求头格式无效" }
        mapped[key] = value
    }
    return mapped
}

data class ResolvedPlayback(
    val url: String,
    val headers: Map<String, String>,
    val mime: String = "",
    val lease: String = "",
    val qualityCandidates: List<PlaybackQualityCandidate> = emptyList(),
    val danmakuUrl: String = "",
) {
    internal fun sourceResult() = JSONObject().put("parse", 0).put("jx", 0).put("url", url).put("header", JSONObject(headers)).put("mime", mime)
    companion object {
        private fun extractDanmakuUrl(j: JSONObject, base: String): String {
            for (key in listOf("danmaku", "danmu", "danmuku")) {
                val raw = j.opt(key) ?: continue
                val candidate = when (raw) {
                    is String -> raw.trim()
                    is JSONObject -> raw.optString("url").trim()
                    is org.json.JSONArray -> (0 until raw.length()).asSequence().mapNotNull { idx ->
                        when (val entry = raw.opt(idx)) {
                            is String -> entry.trim().takeIf { it.isNotBlank() }
                            is JSONObject -> entry.optString("url").trim().takeIf { it.isNotBlank() }
                            else -> null
                        }
                    }.firstOrNull().orEmpty()
                    else -> ""
                }
                if (candidate.isNotBlank()) {
                    val resolved = runCatching { CatalogParser.httpUrl(candidate, base) }.getOrNull()
                    if (!resolved.isNullOrBlank()) return resolved
                }
            }
            return ""
        }

        fun parse(text: String, base: String, runtimeLease: Boolean = false): ResolvedPlayback {
            val j = playbackResult(text, base)
            require(j.optInt("parse", 0) == 0 && j.optInt("jx", 0) == 0 && j.optString("playUrl").isBlank()) {
                "来源返回网页解析任务；网页解析运行时尚未接入"
            }
            val rawUrl = j.getString("url")
            require(rawUrl.isNotBlank()) { "来源没有返回播放地址" }
            val url = CatalogParser.httpUrl(rawUrl, base)
            val headers = playbackHeaders(j)
            val explicitMime = j.optString("mimeType").ifBlank { j.optString("mime") }
            val formatMime = j.optString("format").trim().substringBefore(';').trim()
                .takeIf { it.matches(Regex("[A-Za-z0-9.+-]+/[A-Za-z0-9.+-]+")) }.orEmpty()
            val mime = explicitMime.ifBlank { formatMime }
            require(mime.isBlank() || mime.matches(Regex("[A-Za-z0-9.+-]+/[A-Za-z0-9.+-]+"))) { "媒体类型无效" }
            val lease = if (runtimeLease) j.optString("freedeskLease") else ""
            require(lease.isBlank() || lease.matches(Regex("[a-f0-9-]{36}"))) { "代理会话标识无效" }
            val normalizedCandidates = extractPlaybackQualityCandidates(j).mapNotNull { candidate ->
                val resolvedCandidateUrl = runCatching { CatalogParser.httpUrl(candidate.url, base) }.getOrNull() ?: return@mapNotNull null
                candidate.copy(url = resolvedCandidateUrl, isLoopbackProxy = isLoopbackProxyUrl(resolvedCandidateUrl))
            }
            val finalCandidates = when {
                normalizedCandidates.isEmpty() -> listOf(
                    PlaybackQualityCandidate(label = "", url = url, rank = 50, isLoopbackProxy = isLoopbackProxyUrl(url))
                )
                normalizedCandidates.first().url == url -> normalizedCandidates
                else -> listOf(
                    PlaybackQualityCandidate(label = "", url = url, rank = 50, isLoopbackProxy = isLoopbackProxyUrl(url))
                ) + normalizedCandidates.filter { it.url != url }
            }
            val danmakuUrl = extractDanmakuUrl(j, base)
            // Media3's adaptive-source selection compares its HLS MIME constant exactly.
            return ResolvedPlayback(url, headers, if (ProxyPlaylist.isHls(mime)) "application/x-mpegURL" else mime, lease, finalCandidates, danmakuUrl)
        }
    }
}
