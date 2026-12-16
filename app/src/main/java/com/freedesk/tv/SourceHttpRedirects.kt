package com.freedesk.tv

import java.net.URI

/** Host-owned HTTP only; same-UID plugins that open their own sockets are outside this policy. */
internal object SourceHttpRedirects {
    data class Next(val url: String, val headers: Map<String, String>, val method: String)
    private val publicHeaders = setOf("user-agent", "accept", "accept-language", "accept-encoding", "referer", "origin", "range", "cache-control")
    private val bodyHeaders = setOf("content-type", "content-length", "transfer-encoding", "content-encoding")
    // Explicit parser/media handoffs can change origin; redirects keep their stricter downgrade policy below.
    fun handoffHeaders(anchor: String, target: String, headers: Map<String, String>): Map<String, String> {
        val same = runCatching { sameOrigin(anchor, target) }.getOrDefault(false)
        return headers.filterKeys { same || it.lowercase() in publicHeaders }
    }
    fun playbackHeaders(source: Source?, target: String): Map<String, String> = if (source == null) emptyMap() else
        handoffHeaders(if (source.url.startsWith("http")) source.url else source.configBase.ifBlank { source.origin }, target, source.headers)
    fun sameOrigin(left: String, right: String): Boolean {
        val a = URI(CatalogParser.httpUrl(left)); val b = URI(CatalogParser.httpUrl(right))
        fun port(uri: URI) = if (uri.port >= 0) uri.port else if (uri.scheme.equals("https", true)) 443 else 80
        return a.scheme.equals(b.scheme, true) && a.host.equals(b.host, true) && port(a) == port(b)
    }
    fun follow(
        current: String,
        location: String?,
        status: Int,
        headers: Map<String, String>,
        method: String = "GET",
        allowHttpsDowngrade: Boolean = false,
    ): Next {
        require(status in setOf(301, 302, 303, 307, 308)) { "不支持的重定向状态" }
        require(!location.isNullOrBlank()) { "重定向地址缺失" }
        val next = CatalogParser.httpUrl(location, current)
        val nextMethod = if (method == "POST" && status in setOf(301, 302, 303)) "GET" else method
        val forwarded = scopedHeaders(current, next, headers, nextMethod, allowHttpsDowngrade).filterKeys { nextMethod == method || it.lowercase() !in bodyHeaders }
        return Next(next, forwarded, nextMethod)
    }
    fun scopedHeaders(
        current: String,
        next: String,
        headers: Map<String, String>,
        method: String = "GET",
        allowHttpsDowngrade: Boolean = false,
    ): Map<String, String> {
        val isDowngrade = URI(current).scheme.equals("https", true) && URI(next).scheme.equals("http", true)
        if (!allowHttpsDowngrade) {
            require(!isDowngrade) { "拒绝 HTTPS 降级重定向" }
        }
        val same = sameOrigin(current, next)
        require(same || method != "POST") { "拒绝向其他来源重发 POST 内容" }
        return headers.filterKeys { same || it.lowercase() in publicHeaders }
    }
}
