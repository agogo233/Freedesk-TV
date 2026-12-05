package com.freedesk.tv

import org.json.JSONObject
import java.net.URLEncoder
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** One bounded JSON response may produce direct media or an explicit web task; never recursive parsers. */
internal object JsonPlayback {
    const val MAX_BYTES = 256 * 1024
    data class Request(val url: String, val headers: Map<String, String>, val originalUrl: String, val originalHeaders: Map<String, String>)
    fun requested(text: String): Boolean = JSONObject(text).optString("playUrl").trim().startsWith("json:", true)
    fun request(source: Source, text: String, base: String, parserHeaders: Map<String, String> = emptyMap()): Request {
        val result = JSONObject(text)
        require(result.optInt("parse", 0) == 1 && result.optInt("jx", 0) == 0) { "JSON解析需要parse=1且不能同时选择全局解析器" }
        val prefix = result.getString("playUrl").trim()
        require(prefix.startsWith("json:", true)) { "不是已接入的JSON解析档案" }
        val target = result.getString("url")
        val url = CatalogParser.httpUrl(prefix.substring(5) + URLEncoder.encode(target, "UTF-8"), base)
        val original = base.toHttpUrlOrNull()?.resolve(target) ?: target.toHttpUrlOrNull()
        val anchor = original?.let { runCatching { CatalogParser.httpUrl(it.toString()) }.getOrDefault("") }.orEmpty()
        val playerHeaders = playbackHeaders(result)
        val headers = SourceHttpRedirects.playbackHeaders(source, url).entries.associate { it.key.lowercase() to it.value } +
            SourceHttpRedirects.handoffHeaders(anchor, url, playerHeaders).entries.associate { it.key.lowercase() to it.value } +
            parserHeaders.entries.associate { it.key.lowercase() to it.value }
        return Request(url, headers, anchor, playerHeaders)
    }
    fun result(text: String, base: String, request: Request): ResolvedPlayback = ResolvedPlayback.parse(task(text, base, request).toString(), base)
    fun task(text: String, base: String, request: Request, allowWeb: Boolean = false): JSONObject = try {
        val root = JSONObject(text)
        val payload = root.optJSONObject("data") ?: root
        val normalized = JSONObject(payload.toString()).apply { remove("freedeskLease") }
        for (name in listOf("parse", "jx", "playUrl")) {
            if (!normalized.has(name) && root.has(name) && root.opt(name) != JSONObject.NULL) normalized.put(name, root.get(name))
        }
        val mimeFields = listOf("mimeType", "mime")
        mimeFields.filter { normalized.opt(it) == JSONObject.NULL }.forEach(normalized::remove)
        if (mimeFields.all { normalized.optString(it).isBlank() }) {
            mimeFields.filter { root.has(it) && root.opt(it) != JSONObject.NULL }.forEach { normalized.put(it, root.get(it)) }
        }
        val headers = linkedMapOf<String, String>()
        for (part in if (payload === root) listOf(root) else listOf(root, payload)) {
            for (name in listOf("user-agent", "referer")) {
                val value = part.opt(name)
                if (value != null && value != JSONObject.NULL) {
                    require(value is String) { "JSON解析请求头格式无效" }
                    if (value.isNotBlank()) headers[name] = value
                }
            }
            playbackHeaders(part).forEach { (name, value) -> headers[name.lowercase()] = value }
        }
        normalized.put("header", JSONObject(headers))
        if (allowWeb && normalized.optInt("parse", 0) == 1 && normalized.optInt("jx", 0) == 0) {
            (if (payload === root) listOf(root) else listOf(root, payload)).forEach { WebPlayback.validateHeaders(it.opt("header")) }
            // Media credentials refer to the original resource, not this next webpage.
            // The page gets its explicit response UA and the source's saved browser session.
            val ua = request.originalHeaders.entries.firstOrNull { it.key.equals("user-agent", true) }?.value
            if ("user-agent" !in headers && ua != null) headers["user-agent"] = ua
            normalized.put("header", JSONObject(headers))
            val web = WebPlayback.request(normalized.toString(), base) ?: error("无效网页任务")
            JSONObject().put("parse", 1).put("jx", 0).put("url", web.url).put("header", JSONObject(web.headers))
        } else {
            val resolved = ResolvedPlayback.parse(normalized.toString(), base)
            val inherited = SourceHttpRedirects.handoffHeaders(request.originalUrl, resolved.url, request.originalHeaders)
                .entries.associate { it.key.lowercase() to it.value }
            resolved.copy(headers = inherited + resolved.headers.entries.associate { it.key.lowercase() to it.value }).sourceResult()
        }
    } catch (_: Exception) {
        throw IllegalArgumentException("JSON解析器未返回有效播放结果")
    }
}
