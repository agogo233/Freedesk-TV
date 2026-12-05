package com.freedesk.tv

import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import okhttp3.Call
import okhttp3.Request
import okhttp3.Response
import java.io.ByteArrayInputStream
import java.io.FilterInputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Host-controlled main-frame GETs preserve supported headers and scope explicit credentials. */
internal class WebPageTransport(private val context: WebHeaderContext, private val active: () -> Boolean,
    private val reload: (String) -> Unit, private val failure: () -> Unit,
    private val diagnostics: ((String) -> Unit)? = null) : AutoCloseable {
    private val calls = ConcurrentHashMap.newKeySet<Call>()
    private val responses = ConcurrentHashMap.newKeySet<Response>()
    private val redirects = AtomicInteger()
    fun intercept(request: WebResourceRequest): WebResourceResponse? {
        if (!request.isForMainFrame || !context.needsTransport) return null
        try {
            require(request.method == "GET") { "网页自定义请求头暂不支持POST页面" }
            if (!active()) return empty()
            val url = CatalogParser.httpUrl(request.url.toString())
            context.observeMainFrame(url)
            val headers = context.forUrl(url)
            val forwarded = request.requestHeaders.entries.filter { it.key.lowercase() in WebPlayback.publicHeaders + setOf("accept-language", "cache-control") }
                .associate { it.key.lowercase() to it.value }.toMutableMap().apply { putAll(headers) }
            if ("cookie" !in forwarded) CookieManager.getInstance().getCookie(url)?.takeIf { it.isNotBlank() }?.let { forwarded["cookie"] = it }
            val builder = Request.Builder().url(url); forwarded.forEach { (name, value) -> builder.header(name, value) }
            val call = HostHttp.catalog.newCall(builder.build()); calls += call
            if (!active()) { call.cancel(); calls -= call; return empty() }
            diagnostics?.invoke("transport-start")
            val response = try { call.execute() } catch (error: Exception) { calls -= call; throw error }
            diagnostics?.invoke("transport-code:${response.code}")
            responses += response
            var handedOff = false
            try {
                if (!active()) return empty()
                val cookies = response.headers.values("Set-Cookie"); require(cookies.size <= 64)
                if (cookies.isNotEmpty()) {
                    val done = CountDownLatch(cookies.size)
                    android.os.Handler(android.os.Looper.getMainLooper()).post {
                        if (!active()) repeat(cookies.size) { done.countDown() }
                        else cookies.forEach { cookie -> CookieManager.getInstance().setCookie(url, cookie) { done.countDown() } }
                    }
                    check(done.await(3, TimeUnit.SECONDS))
                }
                if (response.code in 300..399 && response.code != 304) {
                    require(redirects.incrementAndGet() <= 5)
                    val next = SourceHttpRedirects.follow(url, response.header("Location"), response.code, headers)
                    context.observeMainFrame(next.url)
                    if (active()) reload(next.url)
                    return empty()
                }
                require(response.header("Content-Encoding").let { it.isNullOrBlank() || it.equals("identity", true) }) { "网页压缩格式尚未接入" }
                val type = response.body?.contentType()
                val body = response.body?.byteStream() ?: ByteArrayInputStream(ByteArray(0))
                val stream = object : FilterInputStream(body) { override fun close() { try { response.close() } finally { responses -= response; calls -= call } } }
                val returned = response.headers.toMultimap().filterKeys { it.lowercase() !in setOf("set-cookie", "connection", "transfer-encoding", "content-length", "content-encoding") }
                    .mapValues { it.value.joinToString(", ") }
                val result = WebResourceResponse(type?.let { "${it.type}/${it.subtype}" } ?: "text/html", type?.charset(Charsets.UTF_8)?.name() ?: "UTF-8",
                    response.code, response.message.ifBlank { "HTTP" }, returned, stream)
                handedOff = true
                return result
            } finally { if (!handedOff) { response.close(); responses -= response; calls -= call } }
        } catch (_: Exception) {
            if (active()) { diagnostics?.invoke("transport-error"); failure() } else diagnostics?.invoke("transport-cancelled")
            return empty()
        }
    }
    override fun close() { calls.toList().forEach { it.cancel() }; responses.toList().forEach { runCatching { it.close() } }; calls.clear(); responses.clear() }
    private fun empty() = WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream(ByteArray(0)))
}
