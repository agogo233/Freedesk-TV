package com.freedesk.tv

import android.util.Xml
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.xmlpull.v1.XmlPullParser
import java.net.URI
import java.net.URLEncoder
import kotlin.coroutines.coroutineContext
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.MediaType.Companion.toMediaType

class CatalogRepository(private val context: android.content.Context? = null) {
    private fun runtime() = (context?.applicationContext as? FreedeskApplication)?.sourceRuntime ?: error("动态来源需要 Android 应用上下文")
    data class Response(val bytes: ByteArray, val url: String) {
        val text get() = bytes.toString(Charsets.UTF_8).removePrefix("\uFEFF")
    }
    suspend fun fetch(url: String, limit: Int = 8 * 1024 * 1024, headers: Map<String, String> = emptyMap()): String =
        fetchResponse(url, limit, headers).text

    suspend fun fetchBytes(url: String, limit: Int = 8 * 1024 * 1024, headers: Map<String, String> = emptyMap()): ByteArray =
        fetchResponse(url, limit, headers).bytes

    // Several TVBox endpoints serve a landing page to browser/custom UAs and JSON
    // to the conventional OkHttp client. Keep this scoped to configuration import.
    suspend fun fetchConfiguration(url: String): Response {
        val headers = mapOf("User-Agent" to "okhttp/4.12.0")
        return try {
            fetchResponse(url, limit = 4 * 1024 * 1024, headers = headers, timeoutMs = 30_000, client = HostHttp.downloads)
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            if (cancelled !is kotlinx.coroutines.TimeoutCancellationException) throw cancelled
            coroutineContext.ensureActive()
            fetchResponse(url, limit = 4 * 1024 * 1024, headers = headers, timeoutMs = 35_000, client = HostHttp.downloadsSystemDns)
        } catch (io: java.io.IOException) {
            coroutineContext.ensureActive()
            fetchResponse(url, limit = 4 * 1024 * 1024, headers = headers, timeoutMs = 35_000, client = HostHttp.downloadsSystemDns)
        }
    }

    /** 读取本地直播列表（file:// 或 content://）。HTTP 分支仍然只走 fetchResponse。 */
    suspend fun readLocalText(url: String, limit: Int = 16 * 1024 * 1024): String =
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            val uri = android.net.Uri.parse(url)
            require(uri.scheme == "file" || uri.scheme == "content") { "本地直播列表地址无效" }
            val stream = try {
                if (uri.scheme == "content") context?.contentResolver?.openInputStream(uri)
                else uri.path?.let { java.io.File(it).inputStream() }
            } catch (failure: SecurityException) {
                error("本地直播列表不可读：请授予「所有文件访问权限」，或把文件放到应用配置目录")
            } catch (failure: java.io.FileNotFoundException) {
                error("本地直播列表已被移动或删除，请重新导入")
            }
            requireNotNull(stream) { "本地直播列表无法打开，请确认文件仍在原位置" }
            stream.use { it.readBytesBounded(limit).toString(Charsets.UTF_8).removePrefix("\uFEFF") }
        }

    /** Binary CatVod endpoints can select their response using the HTTP client User-Agent. */
    suspend fun fetchRuntime(source: Source, reference: RuntimeReference = RuntimeReference.from(source)): Response {
        val headers = source.headers.toMutableMap()
        if (reference.profile == Profile.DEX) {
            if (headers.keys.none { it.equals("User-Agent", true) }) headers["User-Agent"] = "okhttp/4.12.0"
            if (headers.keys.none { it.equals("Accept", true) }) headers["Accept"] = "*/*"
        }
        val limit = if (reference.profile == Profile.JS) JsPackage.MAX_BYTES else RuntimePackage.MAX_BYTES
        return try {
            fetchResponse(reference.url, limit, headers, timeoutMs = 60_000, client = HostHttp.downloads)
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            if (cancelled !is kotlinx.coroutines.TimeoutCancellationException) throw cancelled
            coroutineContext.ensureActive()
            // Cloudflare 等海外开源节点首 IPv4 偶发丢包超时时，切系统 DNS（支持 IPv6 / 节点切换）重试一次。
            fetchResponse(reference.url, limit, headers, timeoutMs = 75_000, client = HostHttp.downloadsSystemDns)
        } catch (io: java.io.IOException) {
            coroutineContext.ensureActive()
            fetchResponse(reference.url, limit, headers, timeoutMs = 75_000, client = HostHttp.downloadsSystemDns)
        }
    }

    private data class Hop(val code: Int, val url: String, val location: String?, val bytes: ByteArray)
    private companion object {
        // 延迟初始化 HostHttp.catalog：避免冷启动首帧提前触发 OkHttpClient/SSLContext/Dns 重类加载。
        val http by lazy(LazyThreadSafetyMode.PUBLICATION) { HostHttp.catalog }
    }
    private suspend fun read(request: okhttp3.Request, limit: Int, client: okhttp3.OkHttpClient = http): Hop = kotlinx.coroutines.suspendCancellableCoroutine { continuation ->
        val call = client.newCall(request)
        continuation.invokeOnCancellation { call.cancel() }
        call.enqueue(object : okhttp3.Callback {
            override fun onFailure(call: okhttp3.Call, failure: java.io.IOException) {
                if (continuation.isActive) continuation.resumeWithException(failure)
            }
            override fun onResponse(call: okhttp3.Call, response: okhttp3.Response) {
                try { response.use {
                    if (!continuation.isActive) return
                    val bytes = if (response.code in 300..399) byteArrayOf() else {
                        require(response.isSuccessful) { "接口返回 HTTP ${response.code}" }
                        val body = response.body ?: error("接口返回空响应")
                        require(body.contentLength() <= limit) { "响应体过大" }
                        body.byteStream().use { input -> input.readBytesBounded(limit) }
                    }
                    val hop = Hop(response.code, response.request.url.toString(), response.header("Location"), bytes)
                    if (continuation.isActive) continuation.resume(hop)
                } } catch (failure: Exception) { if (continuation.isActive) continuation.resumeWithException(failure) }
            }
        })
    }
    suspend fun fetchResponse(url: String, limit: Int = 8 * 1024 * 1024, headers: Map<String, String> = emptyMap(), form: Map<String, String>? = null,
        rawBody: String? = null, contentType: String = "application/octet-stream", timeoutMs: Long = 25_000, client: okhttp3.OkHttpClient = http,
        allowHttpsDowngrade: Boolean = false): Response = kotlinx.coroutines.withTimeout(timeoutMs) {
        require(limit >= 0)
        require(form == null || rawBody == null) { "请求体类型冲突" }
        var current = CatalogParser.httpUrl(url)
        var forwarded = headers
        var body = form?.let { RemoteSource.encode(it).toByteArray(Charsets.UTF_8) } ?: rawBody?.toByteArray(Charsets.UTF_8)
        val bodyType = if (form != null) "application/x-www-form-urlencoded; charset=UTF-8" else contentType
        for (hop in 0..5) {
            coroutineContext.ensureActive()
            val request = okhttp3.Request.Builder().url(current).header("User-Agent", "okhttp/4.12.0")
                .header("Accept", "application/json, application/xml, text/plain, */*")
            forwarded.forEach { (key, value) -> request.header(key, value) }
            body?.let { request.post(it.toRequestBody(bodyType.toMediaType())) }
            val result = read(request.build(), limit, client)
            if (result.code !in 300..399) return@withTimeout Response(result.bytes, result.url)
            require(hop < 5) { "重定向次数过多" }
            val next = SourceHttpRedirects.follow(result.url, result.location, result.code, forwarded, if (body == null) "GET" else "POST", allowHttpsDowngrade = allowHttpsDowngrade)
            current = next.url; forwarded = next.headers
            if (next.method == "GET") body = null
        }
        error("重定向次数过多")
    }

    suspend fun page(source: Source, category: String = "", page: Int = 1, query: String = "", detail: String = "",
        filters: Map<String, String> = emptyMap(), onRowsBeforeCategories: ((CatalogPage) -> Unit)? = null,
        bypassLiveCache: Boolean = false): CatalogPage {
        require(source.enabled) { "来源已停用" }
        if (!source.supported) {
            RuntimeAudit.record(source, "gate", if (source.kind == 3) "APPROVAL_REQUIRED" else "TYPE_UNSUPPORTED")
            error(if (source.kind == 3) "此动态源尚未批准执行：请到「来源」→「运行包预检」；若提示档案不匹配，需适配插件，不能直接播放" else "此来源类型尚未支持")
        }
        require(query.isBlank() || source.searchable) { "此来源已关闭搜索，可继续浏览分类" }
        require(filters.isEmpty() || (source.kind in listOf(3, 4) && category.isNotBlank() && query.isBlank() && detail.isBlank())) { "此请求不支持来源筛选" }
        if (source.kind == 3) {
            if (BuiltinRuleEngine.shouldHandle(source)) {
                return BuiltinRuleEngine.page(source, category = category, page = page, query = query, detail = detail)
            }
            val operation = when { detail.isNotBlank() -> "detail"; query.isNotBlank() -> "search"; category.isNotBlank() -> "category"; else -> "home" }
            val args = org.json.JSONObject().put("category", category).put("page", page).put("query", query).put("detail", detail).put("filters", org.json.JSONObject(filters))
            val response = runtime().call(source, operation, args)
            require(operation != "search" || response.isNotBlank()) { "来源未返回搜索数据，无法确认是否有匹配；请稍后重试或切换来源" }
            return withContext(Dispatchers.Default) { CatalogParser.json(response, source, requestedPage = page) }
        }
        if (source.kind == 4) {
            val response = remote(source, RemoteSource.parameters(source, category, page, query, detail, filters = filters))
            return withContext(Dispatchers.Default) { CatalogParser.json(response.text, source, requestedPage = page) }
        }
        if (source.kind == -1) {
            if (!bypassLiveCache) {
                val cached = withContext(Dispatchers.IO) { LiveCatalogCache.read(context, source) }
                if (cached != null) return cached
            }
            val local = source.url.startsWith("file://", true) || source.url.startsWith("content://", true)
            val text: String
            val baseUrl: String
            if (local) {
                text = readLocalText(source.url)
                baseUrl = source.url
            } else {
                val headers = if (bypassLiveCache) {
                    source.headers.filterKeys { !it.equals("Cache-Control", true) && !it.equals("Pragma", true) } +
                        mapOf("Cache-Control" to "no-cache")
                } else {
                    source.headers
                }
                val response = fetchResponse(
                    source.url,
                    limit = 16 * 1024 * 1024,
                    headers = headers,
                    timeoutMs = 15_000,
                    allowHttpsDowngrade = true,
                )
                text = LiveCatalogCache.decodeLivePlaylistBytes(response.bytes)
                baseUrl = response.url
            }
            val parsed = withContext(Dispatchers.Default) {
                val header = text.lineSequence().firstOrNull { it.trimStart().removePrefix("\uFEFF").startsWith("#EXTM3U", ignoreCase = true) }.orEmpty()
                val declared = Regex("(?:url-tvg|x-tvg-url)=\"([^\"]+)\"", RegexOption.IGNORE_CASE).find(header)?.groupValues?.get(1).orEmpty()
                val epg = epgUrlCandidates(source.epgUrl.ifBlank { declared }, baseUrl).joinToString(",")
                CatalogPage(emptyList(), CatalogParser.live(text, source.id, baseUrl), 1, 1, epg)
            }
            withContext(Dispatchers.IO) { LiveCatalogCache.write(context, source, parsed) }
            return parsed
        }
        fun url(parameters: Map<String, String>): String {
            val uri = URI(source.url)
            val existing = uri.rawQuery.orEmpty().split('&').filter { it.isNotBlank() && it.substringBefore('=') !in parameters.keys }
            val queryString = (existing + parameters.entries.map { (k, v) -> "$k=${URLEncoder.encode(v, "UTF-8")}" }).joinToString("&")
            return source.url.substringBefore('#').substringBefore('?') + "?" + queryString
        }
        suspend fun parse(text: String): CatalogPage = withContext(Dispatchers.Default) {
            val start = text.trimStart()
            require(!CatalogParser.isWebPage(text)) { "接口返回网页而非 CMS 数据，请检查地址或来源验证要求" }
            if (start.startsWith('<')) {
                require(Regex("<(rss|list|class)(?:[\\s>])", RegexOption.IGNORE_CASE).containsMatchIn(start)) { "来源未返回 CMS XML 结构" }
                xml(text, source, requestedPage = page)
            } else CatalogParser.json(text, source, requestedPage = page)
        }
        // 首次进入 CMS 首页时，并发拉取内容页与 ac=list 分类宣言，消除两次串行 RTT 叠加耗时。
        val prefetchCategories = detail.isBlank() && query.isBlank() && category.isBlank() && page == 1
        return coroutineScope {
            val categoryTask = if (prefetchCategories) {
                async(Dispatchers.IO) {
                    try { parse(fetch(url(mapOf("ac" to "list")), headers = source.headers)) }
                    catch (_: kotlinx.coroutines.TimeoutCancellationException) { coroutineContext.ensureActive(); null }
                    catch (e: kotlinx.coroutines.CancellationException) { throw e }
                    catch (_: Exception) { null }
                }
            } else null

            // Strategy lookup and HTTP enqueue share a worker so the next page can start during layout.
            val result = withContext(Dispatchers.IO) {
                val strategyKey = stableId(source.id, source.configDigest, "cms-strategy-v1")
                val preferences = context?.getSharedPreferences("cms-capabilities", android.content.Context.MODE_PRIVATE)
                val recent = System.currentTimeMillis() - (preferences?.getLong(strategyKey + "-time", 0) ?: 0) in 0 until 86_400_000
                val preferred = preferences?.getString(strategyKey, null)?.takeIf { recent && it in setOf("videolist", "detail") }
                    ?: if (source.kind == 0) "videolist" else "detail"
                val args = linkedMapOf("ac" to preferred, "pg" to page.toString())
                if (category.isNotBlank()) args["t"] = category
                if (query.isNotBlank()) args["wd"] = query
                if (detail.isNotBlank()) args["ids"] = detail
                // Retry only an unrecognized successful response shape.
                val firstText = fetch(url(args), headers = source.headers)
                try { parse(firstText) }
                catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
                catch (shape: Exception) {
                    if (shape !is IllegalArgumentException && shape !is org.json.JSONException && shape !is org.xmlpull.v1.XmlPullParserException) throw shape
                    val alternative = if (preferred == "videolist") "detail" else "videolist"
                    val alternate = parse(fetch(url(args + ("ac" to alternative)), headers = source.headers))
                    preferences?.edit()
                        ?.putString(strategyKey, alternative)?.putLong(strategyKey + "-time", System.currentTimeMillis())?.apply()
                    alternate
                }
            }
            if (result.categoriesProvided || result.categories.isNotEmpty() || !prefetchCategories) {
                categoryTask?.cancel()
                return@coroutineScope result
            }
            coroutineContext.ensureActive()
            if (result.media.isNotEmpty()) onRowsBeforeCategories?.invoke(result)
            val declaration = categoryTask?.await()
            val mergedPageCount = if (result.pageCountKnown || declaration?.pageCountKnown != true) result.pageCount else declaration.pageCount
            val mergedKnown = result.pageCountKnown || (declaration?.pageCountKnown == true)
            result.copy(
                categories = declaration?.categories.orEmpty(),
                categoriesProvided = declaration?.categoriesProvided ?: false,
                pageCount = mergedPageCount,
                pageCountKnown = mergedKnown,
            )
        }
    }

    internal suspend fun fetchEpg(declaration: String, timeWindowMs: Pair<Long, Long>? = null): ParsedEpg = kotlinx.coroutines.withTimeoutOrNull(25_000) load@ {
        for (url in epgUrlCandidates(declaration)) {
            val result = kotlinx.coroutines.withTimeoutOrNull(8_000) {
                try {
                    val bytes = fetchResponse(url, limit = EpgParser.MAX_BYTES, timeoutMs = 8_000, allowHttpsDowngrade = true).bytes
                    val parsed = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) { ParsedEpg.parse(bytes, timeWindowMs) }
                    require(parsed.guide.programmes.values.any { it.isNotEmpty() }) { "节目单没有节目" }
                    parsed
                } catch (failure: kotlinx.coroutines.CancellationException) { throw failure }
                catch (_: Exception) { null }
            }
            if (result != null) return@load result
        }
        null
    } ?: error("节目单地址均未返回有效 XMLTV 节目")

    private suspend fun remote(source: Source, args: Map<String, String>): Response {
        val post = RemoteSource.post(source)
        return fetchResponse(if (post) source.url else RemoteSource.url(source.url, args), headers = source.headers, form = if (post) args else null)
    }

    suspend fun action(source: Source, payload: String): String {
        require(source.enabled && source.supported && source.kind == 3) { "此来源不支持插件动作" }
        return runtime().call(source, "action", org.json.JSONObject().put("action", payload))
    }

    suspend fun proxyInfo(source: Source): PanConfigEndpoint {
        require(source.enabled && source.supported && source.kind == 3) { "此来源尚未批准执行" }
        val raw = runtime().call(source, "proxyInfo")
        val obj = org.json.JSONObject(raw.ifBlank { "{}" })
        return PanConfigEndpoint(
            localPort = obj.optInt("localPort", 0),
            lanHost = obj.optString("lanHost").trim(),
        )
    }

    suspend fun resolve(source: Source, episode: Episode, line: String): ResolvedPlayback {
        require(source.enabled) { "来源已停用" }
        if (source.kind == 3) {
            if (BuiltinRuleEngine.shouldHandle(source)) {
                val (url, headers) = BuiltinRuleEngine.resolvePlay(source, line, episode.url)
                return ResolvedPlayback(url, headers, "")
            }
            return ResolvedPlayback.parse(runtime().call(source, "player", org.json.JSONObject().put("line", line).put("url", episode.url)), source.configBase.ifBlank { source.origin }, runtimeLease = true)
        }
        require(source.kind == 4) { "此来源没有已接入的播放解析档案" }
        val response = remote(source, RemoteSource.parameters(source, play = episode.url, flag = line))
        val plans = context?.let { playbackParserPlans(it, source, response.text, line) }.orEmpty()
        suspend fun executeOne(plan: ParserPlan?, rawText: String, perParserTimeoutMs: Long): ResolvedPlayback {
            val text = plan?.text ?: rawText
            val json = JsonPlayback.requested(text)
            val task = if (json) resolveJsonPlaybackTask(source, text, response.url, plan?.parser?.headers.orEmpty(), timeoutMs = perParserTimeoutMs).toString() else text
            plan?.validate(context!!)
            val directMedia = if (!json && plan == null) {
                runCatching { org.json.JSONObject(task) }.getOrNull()
                    ?.takeIf { it.optInt("parse", 0) == 1 && it.optInt("jx", 0) == 0 && it.optString("playUrl").isBlank() }
                    ?.let { extractDirectMediaFallback(task, response.url) }
            } else null
            val web = if (directMedia != null) null else WebPlayback.request(task, response.url, if (json) emptyMap() else plan?.parser?.headers.orEmpty())
            val result = if (directMedia != null) ResolvedPlayback.parse(directMedia.toString(), response.url)
            else if (web == null) ResolvedPlayback.parse(task, response.url) else {
                val appContext = context ?: error("网页解析需要应用上下文")
                WebPlayback.validate(appContext, source)
                val sniffed = kotlinx.coroutines.runInterruptible(kotlinx.coroutines.Dispatchers.IO) {
                    WebViewSniffer(appContext).sniff(web.url, source.id, timeoutMs = perParserTimeoutMs, headers = web.headers)
                } ?: error("网页嗅探超时或未发现媒体")
                coroutineContext.ensureActive(); WebPlayback.validate(appContext, source)
                ResolvedPlayback(sniffed.url, sniffed.headers, sniffed.mime)
            }
            plan?.validate(context!!)
            return result
        }
        if (plans.isEmpty()) return executeOne(null, response.text, 25_000L)
        val multi = plans.size > 1
        val deadline = android.os.SystemClock.elapsedRealtime() + 22_000L
        var lastError: Exception? = null
        var attempted = 0
        for (plan in plans) {
            coroutineContext.ensureActive()
            plan.validate(context!!)
            val remaining = deadline - android.os.SystemClock.elapsedRealtime()
            if (multi && attempted > 0 && remaining < 2_000L) break
            val budget = if (multi) minOf(6_000L, remaining.coerceAtLeast(2_000L)) else 20_000L
            attempted++
            try {
                val resolved = executeOne(plan, response.text, budget)
                ParserHealthMemory.recordSuccess(source.origin, line, plan.parser.name)
                return resolved
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                if (cancelled !is kotlinx.coroutines.TimeoutCancellationException) throw cancelled
                coroutineContext.ensureActive()
                ParserHealthMemory.recordFailure(source.origin, plan.parser.name)
                lastError = IllegalStateException("解析器「${plan.parser.name}」超时")
            } catch (failure: Exception) {
                plan.validate(context!!)
                ParserHealthMemory.recordFailure(source.origin, plan.parser.name)
                lastError = failure
            }
        }
        extractDirectMediaFallback(response.text, response.url)?.let { direct ->
            return ResolvedPlayback.parse(direct.toString(), response.url)
        }
        throw lastError ?: IllegalStateException("已自动尝试 $attempted 个解析器均不可用，请更换线路或来源")
    }

    internal suspend fun resolveJsonPlaybackTask(
        source: Source,
        text: String,
        base: String,
        parserHeaders: Map<String, String> = emptyMap(),
        timeoutMs: Long = 25_000L,
    ): org.json.JSONObject {
        fun checkSource() {
            require(source.enabled) { "来源已停用" }
            val store = (context?.applicationContext as? FreedeskApplication)?.library ?: return
            val current = store.source(source.id)
            require(current?.copy(health = "", checkedAt = 0) == source.copy(health = "", checkedAt = 0)) { "来源配置已变化，请重新选择" }
        }
        checkSource()
        val request = JsonPlayback.request(source, text, base, parserHeaders)
        val response = fetchResponse(request.url, JsonPlayback.MAX_BYTES, request.headers, timeoutMs = timeoutMs)
        coroutineContext.ensureActive(); checkSource()
        return JsonPlayback.task(response.text, response.url, request, allowWeb = true)
    }

    private fun xml(text: String, source: Source, requestedPage: Int = 1): CatalogPage {
        require(!text.contains("<!DOCTYPE", true) && !text.contains("<!ENTITY", true)) { "不接受 XML 外部实体声明" }
        val parser = Xml.newPullParser()
        parser.setInput(text.reader())
        val categories = mutableListOf<Category>()
        val media = mutableListOf<Media>()
        var inTypes = false
        var categoriesProvided = false
        var fields = linkedMapOf<String, String>()
        var lines = mutableListOf<PlayLine>()
        var rawPage: Long? = null
        var rawPageCount: Long? = null
        var rawTotal: Long? = null
        var rawLimit: Long? = null
        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            if (event == XmlPullParser.START_TAG) when (parser.name) {
                "class" -> { inTypes = true; categoriesProvided = true }
                "ty" -> if (inTypes) {
                    val id = parser.getAttributeValue(null, "id") ?: ""
                    val parent = parser.getAttributeValue(null, "pid") ?: parser.getAttributeValue(null, "type_pid") ?: ""
                    categories += Category(id, parser.nextText(), parent.takeUnless { it == "0" }.orEmpty())
                }
                "list" -> {
                    for (index in 0 until parser.attributeCount) {
                        val attr = parser.getAttributeName(index)?.lowercase().orEmpty()
                        val value = parsePositiveLong(parser.getAttributeValue(index)) ?: continue
                        when (attr) {
                            "page", "pg", "pageindex", "current", "currentpage" -> if (rawPage == null) rawPage = value
                            "pagecount", "page_count", "totalpages", "total_pages", "pages", "maxpage" -> if (rawPageCount == null) rawPageCount = value
                            "recordcount", "total", "totalcount", "total_count" -> if (rawTotal == null) rawTotal = value
                            "pagesize", "page_size", "limit", "per_page" -> if (rawLimit == null) rawLimit = value
                        }
                    }
                }
                "video" -> { fields = linkedMapOf(); lines = mutableListOf() }
                "id", "name", "pic", "note", "des", "year", "area", "type", "lang", "language" -> fields[parser.name] = parser.nextText()
                "dd" -> {
                    val name = parser.getAttributeValue(null, "flag") ?: "默认线路"
                    val episodes = parser.nextText().split('#').filter { it.isNotBlank() }.map {
                        val cut = it.indexOf('$')
                        if (cut < 0) Episode("播放", it) else Episode(it.substring(0, cut), it.substring(cut + 1))
                    }
                    if (episodes.isNotEmpty()) lines += PlayLine(name, episodes)
                }
            }
            if (event == XmlPullParser.END_TAG) when (parser.name) {
                "class" -> inTypes = false
                "video" -> {
                    val id = fields["id"].orEmpty()
                    media += Media(stableId(source.id, id), source.id, id, fields["name"] ?: "未命名",
                        fields["pic"].orEmpty(), CatalogParser.summaryText(fields["des"].orEmpty()),
                        fields["note"].orEmpty(), lines = lines.toList(),
                        vodYear = fields["year"].orEmpty().trim(),
                        vodArea = fields["area"].orEmpty().trim().replace('/', ',').split(',').firstOrNull()?.trim().orEmpty(),
                        vodLang = fields["lang"].orEmpty().ifBlank { fields["language"].orEmpty() }.trim(), vodType = fields["type"].orEmpty().trim())
                }
            }
            event = parser.next()
        }
        val pagination = resolvePagination(
            rawPage = rawPage,
            rawPageCount = rawPageCount,
            rawTotal = rawTotal,
            rawLimit = rawLimit,
            mediaSize = media.size,
            requestedPage = requestedPage,
            sourceKind = source.kind,
        )
        return CatalogPage(source.visibleCategories(categories), media, pagination.page, pagination.pageCount,
            categoriesProvided = categoriesProvided, notice = source.categoryWarning(categories), pageCountKnown = pagination.pageCountKnown)
    }
}



