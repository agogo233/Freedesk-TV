package com.freedesk.tv

import android.content.Context
import com.dokar.quickjs.QuickJs
import com.dokar.quickjs.binding.function
import com.github.catvod.crawler.Spider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withContext
import kotlinx.coroutines.NonCancellable
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.InputStream
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * drpy profile v1: the script runs inside a host-provided QuickJS instance with only the
 * whitelisted bridge below; no files, processes, modules or timers are reachable. The script
 * contract is CatVod JSON (home/category/detail/search/play) — not the full desktop drpy API.
 */
internal class JsSpider(private val script: String, private val tag: String) : Spider() {
    private val executor = Executors.newSingleThreadExecutor { runnable -> Thread(runnable, "js-source-$tag").apply { isDaemon = true } }
    private val dispatcher = executor.asCoroutineDispatcher()
    private val http = Spider.client().newBuilder().connectTimeout(10, TimeUnit.SECONDS).readTimeout(15, TimeUnit.SECONDS)
        .callTimeout(25, TimeUnit.SECONDS).followRedirects(false).followSslRedirects(false).build()
    private var quickJs: QuickJs? = null
    private var completion: CompletableDeferred<String>? = null
    private var nextInvocation = 0L
    private var activeInvocation: String? = null
    private var extend = ""

    private var storage: JsScopedStorage = JsScopedStorage(null)

    override fun init(context: Context, extend: String) {
        this.extend = extend
        this.storage = JsScopedStorage.forSource(context, tag)
        try { runBlocking(dispatcher) { initializeEngine() } }
        catch (failure: Throwable) { destroy(); throw failure }
    }

    private suspend fun initializeEngine() {
        try {
            val instance = QuickJs.create(dispatcher)
            quickJs = instance
            instance.memoryLimit = 32L * 1024 * 1024
            instance.maxStackSize = 512L * 1024
            instance.evaluationTimeoutMillis = 20_000
            instance.function("__req") { args -> req(args.getOrNull(0) as? String ?: "{}") }
            instance.function("__getHeaders") { args -> DrpyPdf.headers(args.getOrNull(0) as? String ?: "").toString() }
            instance.function("__setResult") { args -> args.getOrNull(0) as? String ?: "null" }
            instance.function("__pdfa") { args -> DrpyPdf.elements(args.getOrNull(0) as? String ?: "", args.getOrNull(1) as? String ?: "").toString() }
            instance.function("__pdfh") { args -> DrpyPdf.value(args.getOrNull(0) as? String ?: "", args.getOrNull(1) as? String ?: "") }
            instance.function("__pd") { args -> DrpyPdf.absolute(args.getOrNull(0) as? String ?: "", args.getOrNull(1) as? String ?: "", args.getOrNull(2) as? String ?: "") }
            instance.function("__local") { args -> localUrl(args.getOrNull(0) as? String ?: "{}") }
            instance.function("__storage") { args -> storage.handle(args.getOrNull(0) as? String ?: "{}") }
            instance.function("__crypto") { args -> JsCryptoBridge.handle(args.getOrNull(0) as? String ?: "{}") }
            instance.function("__complete") { args ->
                if (args.getOrNull(0) == activeInvocation) completion?.complete(args.getOrNull(1) as? String ?: "null")
                null
            }
            instance.function("__failed") { args ->
                if (args.getOrNull(0) == activeInvocation) completion?.completeExceptionally(IllegalStateException("JS 调用失败"))
                null
            }
            instance.evaluate<Any?>(BOOTSTRAP, "freedesk-profile-v1.js", false)
            instance.evaluate<Any?>(JsBootstrapV2.SCRIPT, "freedesk-profile-v2.js", false)
            instance.evaluate<Any?>(JsModulePreprocessor.preprocess(script), "$tag.js", false)
            invoke("init", listOf(extend), true)
        } catch (failure: Throwable) {
            val failed = quickJs; quickJs = null
            withContext(NonCancellable) { runCatching { failed?.close() } }
            throw failure
        }
    }

    override fun homeContent(filter: Boolean): String = call("home", listOf(filter))
    override fun homeVideoContent(): String = callOptional("homeVod").takeUnless { it == "null" }.orEmpty()
    override fun categoryContent(tid: String, pg: String, filter: Boolean, extend: HashMap<String, String>): String =
        call("category", listOf(tid, pg.toIntOrNull() ?: 1, filter, extend))
    override fun detailContent(ids: List<String>): String = call("detail", listOf(ids.firstOrNull().orEmpty()))
    override fun searchContent(key: String, quick: Boolean): String = searchContent(key, quick, "1")
    override fun searchContent(key: String, quick: Boolean, pg: String): String =
        call("search", listOf(key, quick, pg.toIntOrNull()?.takeIf { it > 0 } ?: 1))
    override fun playerContent(flag: String, id: String, vipFlags: List<String>): String {
        val result = JSONObject(call("play", listOf(flag, id, vipFlags)))
        if (!result.has("parse")) result.put("parse", 0)
        if (!result.has("jx")) result.put("jx", 0)
        return result.toString()
    }

    // Stateful pass-through streaming for local(): the lease carries the script-provided
    // private headers; redirects keep them within the original origin only.
    override fun proxy(params: Map<String, String>): Array<Any> {
        require(params["do"] == "local") { "未支持的 JS 代理任务" }
        val target = String(java.util.Base64.getUrlDecoder().decode(params["url"].orEmpty()))
        val headers = runCatching { JSONObject(String(java.util.Base64.getUrlDecoder().decode(params["h"].orEmpty()))) }.getOrDefault(JSONObject())
        val opened = MediaStream.open(target, headers, params["range"])
        return arrayOf(opened.code, opened.mime, opened.stream, opened.headers)
    }

    override fun destroy() {
        runCatching { runBlocking(dispatcher) { quickJs?.close() } }
        quickJs = null
        dispatcher.close(); executor.shutdownNow()
    }

    private fun call(name: String, args: List<Any?>): String = runBlocking(dispatcher) {
        if (quickJs == null) initializeEngine()
        val result = invoke(name, args)
        require(result.toByteArray(Charsets.UTF_8).size <= MAX_RESULT_BYTES) { "脚本返回超限" }
        result
    }
    private fun callOptional(name: String): String = runBlocking(dispatcher) {
        if (quickJs == null) initializeEngine()
        invoke(name, emptyList(), true)
    }

    private suspend fun invoke(name: String, args: List<Any?>, optional: Boolean = false): String {
        val instance = quickJs ?: error("JS 运行时已关闭")
        val pending = CompletableDeferred<String>()
        val invocation = (++nextInvocation).toString()
        activeInvocation = invocation
        completion = pending
        try {
            return withTimeout(20_000) {
                // Promise is a JS object, not Kotlin Unit/String. Resolve through an explicit bridge.
                instance.evaluate<Any?>("__call(${quote(name)}, ${argsJson(args)}, $optional).then(function(value) { __complete(${quote(invocation)}, value); }, function() { __failed(${quote(invocation)}); })")
                pending.await()
            }
        } catch (failure: Throwable) {
            // Invocation IDs protect completion callbacks, but cannot identify a late global setResult.
            // Discard failed contexts so pending JS jobs cannot mutate a later request's result.
            completion = null; activeInvocation = null; quickJs = null
            withContext(NonCancellable) { runCatching { instance.close() } }
            throw failure
        } finally { if (activeInvocation == invocation) { completion = null; activeInvocation = null } }
    }

    private fun req(payload: String): String {
        val args = JSONArray(payload)
        val target = CatalogParser.httpUrl(args.getString(0))
        val options = args.optJSONObject(1) ?: JSONObject()
        var current = target
        var forwarded = DrpyPdf.headerMap(options.optJSONObject("headers") ?: JSONObject())
        if (options.optString("cookie").isNotBlank()) forwarded = forwarded.filterKeys { !it.equals("cookie", true) } + ("Cookie" to options.optString("cookie"))
        var method = options.optString("method", "GET").uppercase()
        require(method in setOf("GET", "POST")) { "未支持的请求方法" }
        var hops = 0
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15)
        while (true) {
            val builder = Request.Builder().url(current)
            forwarded.forEach { (key, value) -> builder.header(key, value) }
            if (method == "POST") {
                val body = options.optString("body")
                val type = (forwarded.entries.firstOrNull { it.key.equals("Content-Type", true) }?.value ?: "text/plain").toMediaTypeOrNull()
                builder.post(body.toRequestBody(type))
            }
            val remaining = deadline - System.nanoTime()
            require(remaining > 0) { "请求超时" }
            val call = http.newCall(builder.build())
            call.timeout().timeout(remaining, TimeUnit.NANOSECONDS)
            call.execute().use { active ->
                if (active.code in 300..399) {
                    require(++hops <= 5) { "请求重定向次数过多" }
                    val next = SourceHttpRedirects.follow(current, active.header("Location"), active.code, forwarded, method)
                    current = next.url; forwarded = next.headers; method = next.method
                } else {
                    require(active.code in 200..299) { "请求响应 ${active.code}" }
                    val content = active.body?.byteStream()?.use { it.readBytesBounded(2 * 1024 * 1024) }?.toString(Charsets.UTF_8) ?: ""
                    val headers = JSONObject()
                    active.headers.toMultimap().forEach { (key, values) -> if (values.isNotEmpty()) headers.put(key.lowercase(), values.first()) }
                    return JSONObject().put("content", content).put("headers", headers).put("url", current).toString()
                }
            }
        }
        @Suppress("UNREACHABLE_CODE") error("unreachable")
    }

    private fun localUrl(payload: String): String {
        val params = JSONObject(payload)
        val target = CatalogParser.httpUrl(params.getString("url"))
        val headerJson = params.optJSONObject("header") ?: params.optJSONObject("headers") ?: JSONObject()
        val encoded = java.util.Base64.getUrlEncoder().withoutPadding()
        val query = "do=local&url=${java.net.URLEncoder.encode(encoded.encodeToString(target.toByteArray(Charsets.UTF_8)), "UTF-8")}" +
            "&h=${java.net.URLEncoder.encode(encoded.encodeToString(headerJson.toString().toByteArray(Charsets.UTF_8)), "UTF-8")}"
        return "proxy://$query"
    }

    private fun argsJson(args: List<Any?>): String {
        val array = JSONArray()
        args.forEach { value -> when (value) {
            is Map<*, *> -> array.put(JSONObject(value.mapValues { it.value?.toString() }))
            is Collection<*> -> array.put(JSONArray(value))
            else -> array.put(value ?: JSONObject.NULL)
        } }
        return array.toString()
    }
    private fun quote(value: String) = JSONObject().put("v", value).toString().let { it.substring(it.indexOf(':') + 1, it.length - 1) }

    companion object {
        private const val MAX_RESULT_BYTES = 256 * 1024
        private val BOOTSTRAP = """
            // CommonJS exports are an in-memory entry table, not a Node module loader.
            var module = { exports: {} }; var exports = module.exports;
            var __result; var __optional = { init: true, homeVod: true, proxy: true };
            async function __call(name, args, optional) {
                var owner = globalThis;
                var fn = globalThis[name];
                if (typeof fn !== 'function' && module.exports != null) {
                    owner = module.exports; fn = owner[name];
                }
                if (typeof fn !== 'function') { if (optional || __optional[name]) return 'null'; throw new Error('脚本未实现 ' + name); }
                __result = undefined;
                var returned = fn.apply(owner, args);
                if (returned && typeof returned.then === 'function') returned = await returned;
                var out = __result !== undefined ? __result : returned;
                if (out && typeof out.then === 'function') out = await out;
                if (out === undefined || out === null) return 'null';
                if (typeof out === 'string') return out;
                return JSON.stringify(out);
            }
            function __callOptional(name, argsJson) { return __call(name, argsJson, true); }
            globalThis.req = function(url, options) {
                if (typeof url === 'object' && url !== null) options = url;
                if (options && typeof options.header === 'object' && typeof options.headers !== 'object') options.headers = options.header;
                return JSON.parse(__req(JSON.stringify([typeof url === 'object' ? url.url : url, options || {}])));
            };
            globalThis.getHeaders = function(text) { return JSON.parse(__getHeaders(String(text == null ? '' : text))); };
            globalThis.setResult = function(value) { __result = value; return value; };
            globalThis.local = function(params) { return __local(JSON.stringify(params || {})); };
            globalThis.pdfa = function(html, rule) { return JSON.parse(__pdfa(html == null ? '' : String(html), rule == null ? '' : String(rule))); };
            globalThis.pdfh = function(html, rule) { return __pdfh(html == null ? '' : String(html), rule == null ? '' : String(rule)); };
            globalThis.pd = function(html, rule, base) { return __pd(html == null ? '' : String(html), rule == null ? '' : String(rule), base == null ? '' : String(base)); };
        """.trimIndent()
    }
}

/** Bounded HTML selectors for drpy profile v1; parse nested markup with a real DOM. */
internal object DrpyPdf {
    private val ATTRIBUTES = setOf("href", "src", "text", "Text", "html", "title", "alt", "style", "value", "content")
    fun headerMap(record: JSONObject): Map<String, String> {
        require(record.length() <= 32) { "请求头数量超限" }
        val result = linkedMapOf<String, String>()
        record.keys().asSequence().forEach { key ->
            val value = record.optString(key)
            require(key.isNotBlank() && key.length <= 128 && value.length <= 8192 && !value.contains('\r') && !value.contains('\n')) { "请求头无效" }
            result[key] = value
        }
        return result
    }
    fun headers(text: String): JSONObject {
        val result = JSONObject()
        text.lineSequence().map { it.trim() }.filter { it.contains(':') }.take(32).forEach { line ->
            val key = line.substringBefore(':').trim(); val value = line.substringAfter(':').trim()
            if (key.isNotBlank() && value.isNotBlank()) result.put(key, value)
        }
        return result
    }
    fun elements(html: String, rule: String): JSONArray {
        val steps = rule.split("&&").map(String::trim).filter(String::isNotEmpty)
        require(steps.isNotEmpty()) { "选择规则无效" }
        val nodes = select(html, steps)
        return JSONArray(nodes.map { it.outerHtml() })
    }
    fun value(html: String, rule: String): String {
        val steps = rule.split("&&").map(String::trim).filter(String::isNotEmpty)
        require(steps.isNotEmpty()) { "选择规则无效" }
        val last = steps.last()
        val attr = if (last in ATTRIBUTES || '@' in last) last else ""
        val selectors = if (attr.isBlank()) steps else steps.dropLast(1)
        val nodes = select(html, selectors)
        val node = nodes.firstOrNull() ?: return ""
        return when {
            '@' in attr -> node.attr(attr.substringAfter('@'))
            attr == "html" -> node.html()
            attr == "text" || attr == "Text" || attr.isBlank() -> node.text()
            else -> node.attr(attr)
        }
    }
    fun absolute(html: String, rule: String, base: String): String {
        val raw = value(html, rule)
        if (raw.isBlank()) return ""
        val resolved = when {
            raw.startsWith("//") -> base.substringBefore(':', "") + ":" + raw
            raw.startsWith("http://") || raw.startsWith("https://") -> raw
            base.startsWith("http") -> runCatching { java.net.URI(base).resolve(raw).toASCIIString() }.getOrElse { raw }
            else -> raw
        }
        return CatalogParser.httpUrl(resolved)
    }
    private fun select(html: String, selectors: List<String>): List<org.jsoup.nodes.Element> {
        require(html.length <= 2 * 1024 * 1024 && selectors.size <= 16 && selectors.all { it.length <= 1024 }) { "HTML 或选择规则超限" }
        var current = org.jsoup.select.Elements(org.jsoup.Jsoup.parse(html))
        selectors.forEach { selector ->
            current = current.select(selector)
            require(current.size <= 2000) { "选择结果超限" }
        }
        return current.toList()
    }
    fun mimeOf(url: String): String = when (url.substringBefore('?').substringAfterLast('.').lowercase()) {
        "mp4", "m4v" -> "video/mp4"; "ts" -> "video/mp2t"; "webm" -> "video/webm"
        "mp3" -> "audio/mpeg"; "aac" -> "audio/aac"; "flac" -> "audio/flac"; "wav" -> "audio/x-wav"
        "m3u8" -> "application/x-mpegURL"; else -> "application/octet-stream"
    }
}

/** Media streaming with read-stall timeout and origin-scoped headers; shared by local() and web sniffing. */
internal object MediaStream {
    private val http = Spider.client().newBuilder().connectTimeout(10, TimeUnit.SECONDS).readTimeout(15, TimeUnit.SECONDS)
        .followRedirects(false).followSslRedirects(false).build()
    data class Opened(val code: Int, val mime: String, val stream: InputStream, val headers: Map<String, String>)
    fun open(url: String, headers: JSONObject, range: String?): Opened {
        var current = CatalogParser.httpUrl(url)
        var forwarded = DrpyPdf.headerMap(headers)
        var hops = 0
        while (true) {
            val builder = Request.Builder().url(current)
            forwarded.forEach { (key, value) -> builder.header(key, value) }
            range?.takeIf { it.isNotBlank() }?.let { builder.header("Range", it) }
            val active = http.newCall(builder.build()).execute()
            var transferred = false
            try {
                if (active.code in 300..399 && active.code != 304) {
                    require(++hops <= 5) { "媒体地址重定向次数过多" }
                    val next = SourceHttpRedirects.follow(current, active.header("Location"), active.code, forwarded)
                    current = next.url; forwarded = next.headers
                    continue
                }
                require(active.code in 200..299 || active.code == 304) { "媒体响应 ${active.code}" }
                val mime = active.header("Content-Type")?.substringBefore(';')?.trim()
                    ?.takeIf { it.matches(Regex("[A-Za-z0-9.+-]+/[A-Za-z0-9.+-]+")) } ?: DrpyPdf.mimeOf(current)
                val passthrough = linkedMapOf<String, String>()
                listOf("content-length", "content-range", "accept-ranges").forEach { key -> active.header(key)?.let { passthrough[key] = it } }
                val body = active.body?.byteStream() ?: error("媒体响应为空")
                val stream = object : java.io.FilterInputStream(body) { override fun close() { active.close() } }
                transferred = true
                return Opened(active.code, mime, stream, passthrough)
            } finally { if (!transferred) active.close() }
        }
    }
}
