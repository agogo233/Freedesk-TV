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

private fun looksLikePlaybackTarget(value: String): Boolean =
    value.startsWith("http://", true) || value.startsWith("https://", true) ||
        value.startsWith("proxy://", true) || value.startsWith("//") ||
        value.startsWith("./") || value.startsWith("../") || value.startsWith("/")

/**
 * 兼容 CatVod/网盘源 `playerContent` 返回多画质 `url` JSONArray（如 `["原画","http://...","超清","http://..."]`）
 * 及协议相对地址 `//...`，将其归一化为宿主机统一处理的单地址字符串。
 */
internal fun normalizePlaybackUrlField(j: JSONObject): String {
    val raw = j.opt("url")
    if (raw == null || raw == JSONObject.NULL) {
        j.put("url", "")
        return ""
    }
    if (raw is String) {
        val trimmed = raw.trim()
        val normalized = if (trimmed.startsWith("//")) "https:$trimmed" else trimmed
        if (normalized != raw) j.put("url", normalized)
        return normalized
    }
    if (raw is org.json.JSONArray) {
        val pairs = mutableListOf<Pair<String, String>>()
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
        val validPairs = pairs.filter { looksLikePlaybackTarget(it.second) }.ifEmpty { pairs }
        val preferred = validPairs.firstOrNull { (label, _) ->
            val lower = label.lowercase()
            "原画" in label || "4k" in lower || "2160" in lower || "蓝光" in label || "臻彩" in label || "hdr" in lower
        } ?: validPairs.firstOrNull()
        val rawSelected = preferred?.second.orEmpty()
        val selected = if (rawSelected.startsWith("//")) "https:$rawSelected" else rawSelected
        j.put("url", selected)
        return selected
    }
    return raw.toString().trim().also { j.put("url", it) }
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

data class ResolvedPlayback(val url: String, val headers: Map<String, String>, val mime: String = "", val lease: String = "") {
    internal fun sourceResult() = JSONObject().put("parse", 0).put("jx", 0).put("url", url).put("header", JSONObject(headers)).put("mime", mime)
    companion object {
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
            // Media3's adaptive-source selection compares its HLS MIME constant exactly.
            return ResolvedPlayback(url, headers, if (ProxyPlaylist.isHls(mime)) "application/x-mpegURL" else mime, lease)
        }
    }
}
