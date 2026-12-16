package com.freedesk.tv

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

internal data class SniffResult(val url: String, val headers: Map<String, String>, val mime: String)

/**
 * Host-controlled web play parsing (driven from the :sources process). One on-demand WebView
 * per sniff task, destroyed afterwards; media requests are detected by URL pattern and the
 * page request context (UA/referer/cookie) is carried into the pass-through lease.
 */
internal class WebViewSniffer(private val context: Context) : AutoCloseable {
    private val main = Handler(Looper.getMainLooper())
    // Bounded counters for the last sniff: request shapes only, never URLs.
    private val stats = java.util.concurrent.ConcurrentHashMap<String, Int>()
    fun report(): String = stats.entries
        .sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy { it.key })
        .take(12).joinToString(",") { "${it.key}=${it.value}" }

    @SuppressLint("SetJavaScriptEnabled")
    fun sniff(pageUrl: String, sourceId: String, timeoutMs: Long = 15_000, userAgent: String = "", headers: Map<String, String> = emptyMap(), videoCheck: ((String) -> Boolean)? = null): SniffResult? {
        require(userAgent.length <= 8192 && userAgent.none { it.isISOControl() }) { "网页UA格式无效" }
        stats.clear()
        val started = android.os.SystemClock.elapsedRealtime()
        val active = AtomicBoolean(true)
        val configured = WebPlayback.normalizeHeaders(headers + if (userAgent.isBlank()) emptyMap() else mapOf("user-agent" to userAgent), pageUrl)
        return try {
            val first = WebCookieSession.use(context, sourceId, pageUrl, onCancel = { active.set(false) }) {
                sniffWithSession(pageUrl, timeoutMs, videoCheck, configured, active, forceTransport = false)
            }
            // The browser never committed a single frame: retry the main document through the
            // host transport, which is also what makes the page's DOM exist for interactions.
            if (first != null || stats["pageStart"] != null) first
            else {
                active.set(true)
                val retryTimeoutMs = minOf(12_000L, timeoutMs).coerceAtLeast(3_000L)
                WebCookieSession.use(context, sourceId, pageUrl, onCancel = { active.set(false) }) {
                    sniffWithSession(pageUrl, retryTimeoutMs, videoCheck, configured, active, forceTransport = true)
                }
            }
        } finally {
            stats["elapsed"] = ((android.os.SystemClock.elapsedRealtime() - started) / 1000).toInt()
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun sniffWithSession(pageUrl: String, timeoutMs: Long, videoCheck: ((String) -> Boolean)?, configured: Map<String, String>, active: AtomicBoolean, forceTransport: Boolean): SniffResult? {
        check(Looper.myLooper() != Looper.getMainLooper()) { "网页嗅探不能阻塞主线程" }
        val found = AtomicReference<SniffResult?>(null)
        val candidates = ArrayBlockingQueue<FutureTask<Boolean>>(32)
        val startedAt = android.os.SystemClock.elapsedRealtime()
        val deadline = startedAt + timeoutMs
        var webView: WebView? = null
        val pageFailure = AtomicBoolean(false)
        val headerContext = WebHeaderContext(pageUrl, configured, forceTransport)
        // H1/H2 fork: only private headers route the main frame through the host transport.
        count(if (headerContext.needsTransport) "cfg:private" else "cfg:public")
        if (forceTransport) count("retry:transport")
        val pageTransport = WebPageTransport(headerContext, { active.get() }, { url -> main.post { if (active.get()) webView?.loadUrl(url, headerContext.browserHeaders()) } },
            { pageFailure.set(true); count("pageFailure"); active.set(false) },
            { count(it) })
        main.post {
            try {
                if (!active.get()) return@post
                val view = WebView(context)
                webView = view
                view.settings.javaScriptEnabled = true
                configured["user-agent"]?.let { view.settings.userAgentString = it }
                view.settings.domStorageEnabled = false
                view.settings.mediaPlaybackRequiresUserGesture = false
                view.settings.blockNetworkImage = true
                view.settings.cacheMode = android.webkit.WebSettings.LOAD_NO_CACHE
                CookieManager.getInstance().setAcceptThirdPartyCookies(view, false)
                view.webViewClient = object : WebViewClient() {
                    override fun onPageStarted(view: WebView, url: String, favicon: android.graphics.Bitmap?) { count("pageStart") }
                    override fun onPageFinished(view: WebView, url: String) {
                        count("finished")
                        // One-shot iframe census: answers "is the player inside a cross-origin
                        // frame?" without recording any URL or host.
                        if (stats["frames"] == null) view.evaluateJavascript(FRAMES_JS) { value ->
                            count("frames:" + (value?.trim('"', ' ')?.take(24) ?: "?"))
                        }
                    }
                    override fun onReceivedError(view: WebView, request: WebResourceRequest, error: android.webkit.WebResourceError) {
                        if (android.os.Build.VERSION.SDK_INT >= 23 && request.isForMainFrame) count("mainError:${error.errorCode}")
                    }
                    @Suppress("DEPRECATION")
                    override fun onReceivedError(view: WebView, errorCode: Int, description: String?, failingUrl: String?) {
                        if (android.os.Build.VERSION.SDK_INT < 23) count("mainError:$errorCode")
                    }
                    override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                        if (!active.get() || found.get() != null) return emptyResponse()
                        val url = request.url.toString()
                        if (request.isForMainFrame) { headerContext.observeMainFrame(url); count("main") }
                        else if (NetworkRulesStore.isAdHost(request.url.host)) {
                            count("adBlocked")
                            return emptyResponse()
                        }
                        val extension = url.substringBefore('?').substringAfterLast('/').substringAfterLast('.', "").lowercase().take(6)
                        count("req"); count("ext:${extension.ifBlank { "none" }}")
                        val mime = DrpyPdf.mimeOf(url)
                        // Source hooks run on the waiting source worker, never Chromium's
                        // concurrent intercept threads. Manual mode replaces the URL heuristic.
                        val candidate = FutureTask {
                            if (!active.get() || found.get() != null) return@FutureTask false
                            if (!(videoCheck?.invoke(url) ?: defaultVideoCheck(url))) return@FutureTask false
                            val headers = linkedMapOf<String, String>()
                            request.requestHeaders?.forEach { (key, value) ->
                                if (key.lowercase() in setOf("user-agent", "referer", "origin", "range", "accept") && value.isNotBlank()) headers[key.lowercase()] = value
                            }
                            headers.putAll(headerContext.forUrl(url))
                            if ("cookie" !in headers) CookieManager.getInstance().getCookie(url)?.takeIf(String::isNotBlank)?.let { headers["cookie"] = it }
                            if (found.compareAndSet(null, SniffResult(url, headers, mime))) count("found")
                            true
                        }
                        if (!candidates.offer(candidate)) return emptyResponse()
                        return try {
                            if (candidate.get((deadline - android.os.SystemClock.elapsedRealtime()).coerceAtLeast(1), TimeUnit.MILLISECONDS)) emptyResponse() else pageTransport.intercept(request)
                        } catch (_: Exception) { emptyResponse() }
                    }
                }
                view.loadUrl(pageUrl, headerContext.browserHeaders())
                scheduleInteractions(active) { webView }
            } catch (_: Throwable) { active.set(false) }
        }
        try {
            while (active.get() && found.get() == null) {
                val remaining = deadline - android.os.SystemClock.elapsedRealtime()
                if (remaining <= 0) break
                // Nothing committed after 6s: hand off to the host-transport retry instead of
                // burning the whole window on a frame that will never appear.
                if (!forceTransport && stats["pageStart"] == null &&
                    android.os.SystemClock.elapsedRealtime() - startedAt >= 6_000) break
                candidates.poll(minOf(remaining, 100), TimeUnit.MILLISECONDS)?.let { task ->
                    task.run()
                    // Propagate source failures instead of silently falling back to guessing.
                    task.get()
                }
            }
        } finally {
            active.set(false)
            pageTransport.close()
            while (true) (candidates.poll() ?: break).cancel(false)
            main.post { runCatching { webView?.stopLoading(); webView?.destroy() } }
        }
        check(!pageFailure.get()) { "网页请求头或页面读取失败 · ${report()}" }
        return found.get()
    }

    /**
     * Click → scroll → click, on a fixed schedule so it always finishes well inside the sniff
     * window. Purely best-effort: a page that already exposed media returns before the first
     * step (`active` goes false), so static pages and fixtures are never poked.
     */
    private fun scheduleInteractions(active: AtomicBoolean, webView: () -> WebView?) {
        INTERACTION_JS.forEachIndexed { index, script ->
            main.postDelayed({
                if (!active.get()) return@postDelayed
                val view = webView() ?: return@postDelayed
                count("act")
                runCatching {
                    view.evaluateJavascript(script) { value ->
                        val label = value?.trim('"', ' ')?.takeIf { it.isNotBlank() && it != "null" }
                        if (label != null) count("sel:" + label.take(12))
                    }
                }
            }, 2_000L + index * 2_500L)
        }
    }

    private fun count(key: String) { stats.merge(key, 1, Int::plus) }
    private fun emptyResponse() = WebResourceResponse("text/plain", "utf-8", java.io.ByteArrayInputStream(ByteArray(0)))
    override fun close() { }
    companion object {
        private const val CLICK_JS = """(function(){var s=['video','button','.play'];for(var i=0;i<s.length;i++){var e=document.querySelector(s[i]);if(e){try{e.click()}catch(x){};try{e.dispatchEvent(new MouseEvent('click',{bubbles:true,cancelable:true}))}catch(x){};return s[i]}}return ''})()"""
        private const val SCROLL_JS = """(function(){window.scrollBy(0,Math.max(window.innerHeight||400,400));return 'scroll'})()"""
        private val INTERACTION_JS = listOf(CLICK_JS, SCROLL_JS, CLICK_JS)
        // Returns "<total>/<cross-origin>" for the top document only. No URLs leave the page.
        private const val FRAMES_JS = """(function(){var f=document.querySelectorAll('iframe');var c=0;for(var i=0;i<f.length;i++){try{if(new URL(f[i].src,location.href).origin!==location.origin)c++}catch(e){}}return f.length+'/'+c})()"""
        internal fun defaultVideoCheck(url: String): Boolean = DrpyPdf.mimeOf(url) != "application/octet-stream" ||
            url.substringBefore('?').substringBefore('#').substringAfterLast('.', "").lowercase() in MEDIA_EXTENSIONS
        private val MEDIA_EXTENSIONS = setOf("mp4", "m3u8", "ts", "flv", "mp3", "aac", "mov", "webm", "mkv", "m4a")
    }
}
