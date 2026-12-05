package com.freedesk.tv

import android.content.Context
import org.json.JSONObject

/** A web task stays explicit; private headers are scoped by WebHeaderContext. */
internal object WebPlayback {
    val publicHeaders = setOf("user-agent", "referer", "origin", "accept")
    val supportedHeaders = publicHeaders + setOf("authorization", "cookie")
    data class Request(val url: String, val headers: Map<String, String>) { val userAgent get() = headers["user-agent"].orEmpty() }
    fun validateHeaders(raw: Any?) {
        val declared = when (raw) { is JSONObject -> raw; is String -> if (raw.isBlank()) JSONObject() else JSONObject(raw); null, JSONObject.NULL -> JSONObject(); else -> error("网页请求头格式无效") }
        require(declared.length() <= 32 && declared.keys().asSequence().all { it.lowercase() in supportedHeaders }) { "网页解析不支持此自定义请求头" }
        declared.keys().forEach { key -> val value = declared.get(key); require(value is String && value.length <= 8192 && value.none { it.isISOControl() }) { "网页请求头格式无效" } }
    }
    fun normalizeHeaders(headers: Map<String, String>, url: String): Map<String, String> {
        validateHeaders(JSONObject(headers))
        return headers.entries.filter { it.value.isNotBlank() }.associate { (name, value) -> name.lowercase() to when (name.lowercase()) {
            "referer" -> CatalogParser.httpUrl(value, url).substringBefore('#')
            "origin" -> if (value == "null") value else {
                val uri = java.net.URI(CatalogParser.httpUrl(value))
                require(uri.rawPath.orEmpty() in setOf("", "/") && uri.rawQuery == null && uri.rawFragment == null) { "网页Origin必须是源地址" }
                WebSessions.origin(value)
            }
            else -> value
        } }
    }
    fun request(text: String, base: String, parserHeaders: Map<String, String> = emptyMap()): Request? {
        val result = playbackResult(text, base)
        if (result.optInt("parse", 0) != 1 || result.optInt("jx", 0) != 0) return null
        validateHeaders(result.opt("header"))
        val headers = playbackHeaders(result).entries.associate { it.key.lowercase() to it.value } + parserHeaders.entries.associate { it.key.lowercase() to it.value }
        val url = CatalogParser.httpUrl(result.getString("url"), base)
        return Request(url, normalizeHeaders(headers, url))
    }
    fun validate(context: Context, source: Source) {
        val active = (context.applicationContext as FreedeskApplication).library.source(source.id)
        require(WebSessions.allowed(source) && active?.copy(health = "", checkedAt = 0) == source.copy(health = "", checkedAt = 0)) { "来源配置或网页解析批准已变化" }
    }
}
