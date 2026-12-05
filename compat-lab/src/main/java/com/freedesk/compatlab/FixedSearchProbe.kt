package com.freedesk.compatlab

import android.content.Context
import android.util.AtomicFile
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.io.File
import java.io.IOException
import java.lang.reflect.Field
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter

/** Research-only, bounded observations. No request query, headers, payload, or exception messages are retained. */
internal class SearchHttpTrace(private val host: String, private val path: String, private val inspectRequest: ((okhttp3.Request) -> JSONObject)? = null,
    private val persist: (JSONObject) -> Unit) : Interceptor {
    private val events = mutableListOf<JSONObject>()
    private var excluded = 0
    @Synchronized fun snapshot(): JSONObject = JSONObject().put("scope", "fixed search endpoint; final OkHttp calls, not every network hop")
        .put("events", JSONArray(events.toList())).put("excludedCalls", excluded).put("maxPreviewBytes", MAX_PREVIEW)
    @Synchronized private fun save(event: JSONObject?) {
        if (event == null) excluded++ else if (events.size < 32) events += event
        runCatching { persist(snapshot()) }
    }
    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        if (request.url.host != host || request.url.encodedPath != path) {
            save(null); return chain.proceed(request)
        }
        val start = System.nanoTime()
        val event = JSONObject().put("method", request.method)
        inspectRequest?.let { inspect -> runCatching { inspect(request) }.onSuccess { event.put("requestShape", it) } }
        try {
            val response = chain.proceed(request)
            val responseObservedAt = System.currentTimeMillis()
            event.put("status", response.code).put("elapsedToResponseMs", (System.nanoTime() - start) / 1_000_000)
                .put("declaredBodyBytes", response.body?.contentLength() ?: -1)
                .put("redirected", response.priorResponse != null)
                .put("finalSameOrigin", response.request.url.scheme == request.url.scheme && response.request.url.host == request.url.host && response.request.url.port == request.url.port)
            val date = response.header("Date")
            val serverMs = runCatching { ZonedDateTime.parse(date, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli() }.getOrNull()
            if (serverMs != null) {
                event.put("serverEpochMs", serverMs).put("deviceMinusServerMs", responseObservedAt - serverMs)
                event.optJSONObject("requestShape")?.takeIf { it.optBoolean("embeddedClockPresent") }?.let {
                    event.put("requestTimestampMinusServerMs", it.getLong("embeddedClockMs") - serverMs)
                }
            }
            try {
                val bytes = response.peekBody(MAX_PREVIEW + 1L).bytes()
                event.put("previewBytes", bytes.size).put("previewComplete", bytes.size <= MAX_PREVIEW)
                if (bytes.size > MAX_PREVIEW) event.put("shape", "truncated")
                else if (bytes.isEmpty()) event.put("shape", "empty")
                else {
                    val tokener = JSONTokener(bytes.toString(Charsets.UTF_8))
                    val value = runCatching { tokener.nextValue().also { require(tokener.nextClean() == '\u0000') } }.getOrNull()
                    when (value) {
                        is JSONArray -> event.put("shape", "array").put("arrayCount", value.length())
                        is JSONObject -> {
                            event.put("shape", "object")
                            value.optJSONArray("list")?.let { event.put("listCount", it.length()) }
                        }
                        null -> event.put("shape", "non-json")
                        else -> event.put("shape", "scalar")
                    }
                }
            } catch (failure: Exception) { event.put("previewFailureType", failure.javaClass.name) }
            return response
        } catch (failure: IOException) {
            event.put("failureType", failure.javaClass.name); throw failure
        } finally {
            event.put("observedElapsedMs", (System.nanoTime() - start) / 1_000_000)
            save(event)
        }
    }
    companion object { const val MAX_PREVIEW = 64 * 1024 }
}

/** This helper is already on the fixed Duboku search path; no other station or runtime is invoked. */
internal class FixedSearchProbe private constructor(private val holder: Any, private val field: Field,
    private val original: OkHttpClient, private val observed: OkHttpClient, private val trace: SearchHttpTrace,
    private val persist: (JSONObject) -> Unit) : AutoCloseable {
    override fun close() {
        val unchanged = field.get(holder) === observed
        if (unchanged) field.set(holder, original)
        persist(trace.snapshot().put("clientRestored", unchanged))
    }
    companion object {
        private const val ROOT = "bbf12b041cafe5203221ab7ed985fe859ea726cd67bb1b09e8bfbfec62edec68"
        private const val CONFIG = "cffab365e4351b52cb6c733b5e18d5b9ea39b0ba89b68c1b1a7fb5f0d5adf934"
        fun matches(prepared: LabRuntime.Prepared, keyword: String): Boolean = prepared.sha256 == ROOT &&
            prepared.site.runtime == "http://47.120.41.246:8025/vip/jar/lubin.php" && prepared.site.configHash == CONFIG &&
            prepared.site.className == "com.github.catvod.spider.Duboku" && prepared.site.key == "独播影视" && keyword == "斯图尔特未能拯救世界"
        fun install(context: Context, loader: ClassLoader, prepared: LabRuntime.Prepared, keyword: String): FixedSearchProbe? {
            if (!matches(prepared, keyword)) return null
            require(LabRuntime.hash(prepared.bytes) == ROOT)
            val store = AtomicFile(File(context.filesDir, "fixed-source-http.json"))
            val clock = LabClock.observe()
            val persist: (JSONObject) -> Unit = { json ->
                json.put("clockState", clock).put("runtimeSha256", prepared.sha256).put("configSha256", prepared.site.configHash)
                    .put("siteClass", prepared.site.className).put("siteKey", prepared.site.key)
                val output = store.startWrite()
                try { output.write(json.toString(2).toByteArray(Charsets.UTF_8)); store.finishWrite(output) }
                catch (failure: Throwable) { store.failWrite(output); throw failure }
            }
            val type = loader.loadClass("com.github.catvod.spider.merge.k.b")
            require(type.classLoader === loader)
            val method = type.getMethod("a")
            require(java.lang.reflect.Modifier.isStatic(method.modifiers) && method.returnType == OkHttpClient::class.java)
            val original = method.invoke(null) as OkHttpClient
            val singleton = loader.loadClass("com.github.catvod.spider.merge.k.b\$a")
            require(singleton.classLoader === loader)
            val holder = singleton.getDeclaredField("a").apply { isAccessible = true }.get(null)
            require(holder.javaClass === type)
            val field = type.getDeclaredField("a").apply { isAccessible = true }
            require(field.type == OkHttpClient::class.java && field.get(holder) === original)
            val trace = SearchHttpTrace("api.dbokutv.com", "/vodsearch", FixedRequestShape::observe, persist)
            val builder = original.newBuilder()
            builder.interceptors().add(0, trace)
            val observed = builder.build()
            persist(trace.snapshot().put("installed", true))
            field.set(holder, observed)
            return FixedSearchProbe(holder, field, original, observed, trace, persist)
        }
    }
}
