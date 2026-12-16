package com.freedesk.tv

import android.os.Process
import android.os.SystemClock
import org.json.JSONObject
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.net.URLDecoder
import java.util.UUID
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/** Bounded local/LAN HTTP streaming and CatVod plugin proxy. Media bytes never travel through Binder. */
class SourceProxy internal constructor(
    private val invoke: (Source, Map<String, String>) -> Array<*>,
    private val directInvoke: ((Map<String, String>) -> Array<*>?)? = null,
    private val clock: () -> Long,
    private val leaseTtlMs: Long,
    private val stallTimeoutMs: Long,
    private val killGraceMs: Long,
    private val onHardStall: () -> Unit,
    preferredPorts: IntRange = TVBOX_PROXY_PORT_RANGE,
    private val hasExternalActivePlayback: () -> Boolean = { false },
) : AutoCloseable {
    constructor(
        invoke: (Source, Map<String, String>) -> Array<*>,
        directInvoke: ((Map<String, String>) -> Array<*>?)? = null,
        hasExternalActivePlayback: () -> Boolean = { false },
    ) : this(
        invoke = invoke,
        directInvoke = directInvoke,
        clock = { SystemClock.elapsedRealtime() },
        leaseTtlMs = TTL,
        stallTimeoutMs = STALL_TIMEOUT_MS,
        killGraceMs = KILL_GRACE_MS,
        // 单连接停滞不再暴力杀掉整个 :sources 进程，避免冲毁同仓保护壳与已连接的 4K 子源实例。
        onHardStall = {
            try { android.util.Log.w("FreedeskProxy", "proxy single connection hard stall; aborting connection without killing :sources") } catch (_: Throwable) { }
        },
        preferredPorts = TVBOX_PROXY_PORT_RANGE,
        hasExternalActivePlayback = hasExternalActivePlayback,
    )

    private data class Lease(val source: Source, val params: Map<String, String>, val expires: AtomicLong,
        val resources: MutableMap<String, Map<String, String>> = object : LinkedHashMap<String, Map<String, String>>(32, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Map<String, String>>?): Boolean = size > 2048
        })
    private val leases = ConcurrentHashMap<String, Lease>()
    private val connections = ConcurrentHashMap<Socket, String>()
    private val lastGlobalStreamProgress = AtomicLong(0L)

    internal fun hasRecentStreamProgress(): Boolean =
        connections.isNotEmpty() && (clock() - lastGlobalStreamProgress.get()) < stallTimeoutMs

    private fun touchLease(lease: Lease, now: Long) {
        val target = now + leaseTtlMs
        val current = lease.expires.get()
        if (target - current >= (leaseTtlMs / 4).coerceAtLeast(1L)) {
            lease.expires.compareAndSet(current, target)
        }
    }
    // 优先绑定 TVBox/CatVodSpider 标准回环探测端口 9978..9999，全部被占用时回退系统动态端口；
    // 仍监听所有网卡以便局域网手机打开插件配置页（serve 入口严格校验仅放行回环与私有局域网）。
    private val server = openLocalProxyServer(preferredPorts)
    internal val localPort: Int get() = server.localPort
    private val watchdogs = ScheduledThreadPoolExecutor(1) { task ->
        Thread(task, "source-proxy-watchdog").apply { isDaemon = true }
    }.apply { removeOnCancelPolicy = true }
    private val pool = ThreadPoolExecutor(8, 20, 30, TimeUnit.SECONDS, ArrayBlockingQueue<Runnable>(48)).apply {
        allowCoreThreadTimeOut(true)
    }
    private val accept = kotlin.concurrent.thread(name = "source-proxy", isDaemon = true) {
        while (!server.isClosed) try {
            val socket = server.accept()
            val remote = socket.inetAddress
            if (remote == null || (!remote.isLoopbackAddress && !remote.isSiteLocalAddress)) {
                runCatching { socket.close() }
                continue
            }
            connections[socket] = ""
            try { pool.execute { serve(socket) } } catch (_: java.util.concurrent.RejectedExecutionException) { connections.remove(socket); socket.close() }
        } catch (_: java.io.IOException) { }
    }
    init {
        com.github.catvod.Proxy.set(server.localPort)
        com.github.catvod.Proxy.setLanHost(runCatching { PairingServer().lanAddress() }.getOrDefault(""))
    }

    fun wrap(source: Source, text: String): String {
        val result = playbackResult(text, source.configBase.ifBlank { source.origin }).apply { remove("freedeskLease") }
        val url = result.optString("url")
        val local = "http://127.0.0.1:${server.localPort}/proxy"
        val mainQuery = extractLocalProxyQuery(url, server.localPort)
        val rawCandidates = extractPlaybackQualityCandidates(result)
        val hasCandidateProxy = rawCandidates.any { extractLocalProxyQuery(it.url, server.localPort) != null }
        if (mainQuery == null && !hasCandidateProxy) return result.toString()
        if (mainQuery != null) {
            require(result.optInt("parse", 0) == 0 && result.optInt("jx", 0) == 0 && result.optString("playUrl").isBlank()) { "代理结果仍需要网页解析" }
        }
        prune()
        require(leases.size < 16) { "来源代理会话已满" }
        val mainParams = if (mainQuery != null) {
            parameters(mainQuery).also { params ->
                require(params["go"] != "SuperParse") { "此代理任务需要尚未接入的网页解析" }
                val existingFormat = result.optString("format").trim().substringBefore(';').trim()
                if (result.optString("mimeType").isBlank() && result.optString("mime").isBlank() &&
                    !existingFormat.matches(Regex("[A-Za-z0-9.+-]+/[A-Za-z0-9.+-]+"))
                ) {
                    val inferred = inferProxyMediaMime(params)
                    if (inferred.isNotBlank()) result.put("mime", inferred)
                }
            }
        } else emptyMap()
        val token = UUID.randomUUID().toString()
        val lease = Lease(source, mainParams, AtomicLong(clock() + leaseTtlMs))
        val wrappedMainUrl = if (mainQuery != null) "$local/$token" else url
        if (rawCandidates.isNotEmpty()) {
            val updatedCandidates = rawCandidates.mapNotNull { candidate ->
                val q = extractLocalProxyQuery(candidate.url, server.localPort)
                if (q == null) {
                    candidate
                } else if (mainQuery != null && q == mainQuery) {
                    candidate.copy(url = wrappedMainUrl, isLoopbackProxy = true)
                } else {
                    val subParams = runCatching { parameters(q) }.getOrNull() ?: return@mapNotNull null
                    if (subParams["go"] == "SuperParse") return@mapNotNull null
                    val resId = synchronized(lease.resources) {
                        lease.resources.entries.firstOrNull { it.value == subParams }?.key ?: run {
                            UUID.randomUUID().toString().also { lease.resources[it] = subParams }
                        }
                    }
                    candidate.copy(url = "$local/$token/$resId", isLoopbackProxy = true)
                }
            }
            putQualityCandidates(result, updatedCandidates)
        }
        leases[token] = lease
        if (mainQuery != null) result.put("url", wrappedMainUrl)
        return result.put("freedeskLease", token).toString()
    }

    // Lease for the host-controlled web sniffer: the sniffed media URL and the page request
    // headers travel in the lease, never in the player-visible URL.
    fun leaseRaw(source: Source, url: String, headers: Map<String, String>, mime: String): String {
        prune()
        require(leases.size < 16) { "来源代理会话已满" }
        require(mime.matches(Regex("[A-Za-z0-9.+-]+/[A-Za-z0-9.+-]+"))) { "嗅探媒体类型无效" }
        val encoded = java.util.Base64.getUrlEncoder().withoutPadding()
        val params = linkedMapOf(
            "do" to "raw",
            "url" to encoded.encodeToString(url.toByteArray(Charsets.UTF_8)),
            "h" to encoded.encodeToString(JSONObject(headers).toString().toByteArray(Charsets.UTF_8)))
        val token = UUID.randomUUID().toString()
        leases[token] = Lease(source, params, AtomicLong(clock() + leaseTtlMs))
        return JSONObject().put("parse", 0).put("jx", 0).put("url", "http://127.0.0.1:${server.localPort}/proxy/$token")
            .put("freedeskLease", token).put("mime", mime).toString()
    }
    fun keep(source: Source, token: String) {
        val lease = leases[token] ?: error("来源代理会话已释放")
        val now = clock()
        require(same(source, lease.source) && lease.expires.get() > now) { "来源代理会话失效" }
        lease.expires.set(now + leaseTtlMs)
    }
    fun release(source: Source, token: String) {
        if (leases[token]?.source?.id == source.id) remove(token)
    }
    fun releaseSource(id: String) { leases.entries.filter { it.value.source.id == id }.forEach { remove(it.key) } }
    fun hasLease(id: String): Boolean { prune(); return leases.values.any { it.source.id == id } }
    private fun same(a: Source, b: Source) = a.id == b.id && a.configDigest == b.configDigest && a.runtimeSha256 == b.runtimeSha256
    private fun prune() { val now = clock(); leases.entries.filter { it.value.expires.get() <= now }.forEach { remove(it.key) } }
    private fun remove(token: String) {
        leases.remove(token)
        connections.entries.filter { it.value == token }.forEach { runCatching { it.key.close() } }
    }
    private fun parameters(query: String): Map<String, String> {
        require(query.length <= 8192) { "代理参数超限" }
        val pieces = query.split('&').filter(String::isNotBlank)
        require(pieces.size <= 32) { "代理参数过多" }
        return pieces.associate { raw -> URLDecoder.decode(raw.substringBefore('='), "UTF-8") to URLDecoder.decode(raw.substringAfter('=', ""), "UTF-8") }
    }
    private fun resource(lease: Lease, token: String, parent: Map<String, String>, reference: String): String {
        require(reference.length <= 8192 && reference.isNotBlank()) { "代理子资源地址无效" }
        shouldPassThroughExternalHlsReference(reference, parent, server.localPort)?.let { return it }
        val local = URI("http://127.0.0.1:${server.localPort}/proxy")
        val directProxyQuery = extractLocalProxyQuery(reference, server.localPort)
        val params = if (directProxyQuery != null) {
            parameters(directProxyQuery)
        } else {
            val ref = URI(reference)
            val resolved = local.resolve(ref)
            if (resolved.scheme == local.scheme && resolved.rawAuthority == local.rawAuthority && resolved.path == "/proxy" && resolved.rawQuery != null) {
                parameters(resolved.rawQuery)
            } else {
                val base = URI(parent["url"] ?: error("相对子资源缺少原始媒体地址"))
                val target = base.resolve(ref)
                // The source's private headers must never be forwarded to another origin.
                require(base.scheme in setOf("http", "https") && target.scheme == base.scheme && target.rawAuthority == base.rawAuthority && target.userInfo == null && target.fragment == null) { "代理子资源跨来源或协议未获支持" }
                parent + ("url" to target.toASCIIString())
            }
        }
        require(params["go"] != "SuperParse") { "代理子资源需要网页解析" }
        val id = synchronized(lease.resources) {
            lease.resources.entries.firstOrNull { it.value == params }?.key ?: run {
                UUID.randomUUID().toString().also { lease.resources[it] = params }
            }
        }
        return "$local/$token/$id"
    }
    private fun serve(socket: Socket) {
        val progress = AtomicLong(clock())
        val inClientWrite = AtomicBoolean(false)
        val activeLease = AtomicReference<Pair<String, Lease>?>(null)
        val activeInput = AtomicReference<InputStream?>(null)
        val abortTriggeredAt = AtomicLong(0L)
        val checkIntervalMs = minOf(5_000L, (stallTimeoutMs / 4).coerceAtLeast(25L))
        val watchdogTask = runCatching {
            watchdogs.scheduleWithFixedDelay({
                val now = clock()
                val bound = activeLease.get()
                val hasLease = bound != null
                val leaseAlive = bound != null && leases[bound.first] === bound.second && bound.second.expires.get() > now
                when (decideProxyWatchdogAction(
                    nowMs = now,
                    lastProgressMs = progress.get(),
                    inClientWrite = inClientWrite.get(),
                    hasBoundLease = hasLease,
                    leaseAlive = leaseAlive,
                    abortTriggeredAtMs = abortTriggeredAt.get(),
                    stallTimeoutMs = stallTimeoutMs,
                    killGraceMs = killGraceMs,
                )) {
                    ProxyWatchdogAction.REFRESH_PROGRESS -> progress.set(now)
                    ProxyWatchdogAction.WAIT -> Unit
                    ProxyWatchdogAction.ABORT_CONNECTION -> {
                        abortTriggeredAt.set(now)
                        runCatching { socket.close() }
                        runCatching { activeInput.get()?.close() }
                    }
                    ProxyWatchdogAction.KILL_PROCESS -> {
                        runCatching { socket.close() }
                        runCatching { activeInput.get()?.close() }
                        onHardStall()
                    }
                }
            }, checkIntervalMs, checkIntervalMs, TimeUnit.MILLISECONDS)
        }.getOrNull()
        var input: InputStream? = null
        var headersSent = false
        try {
            socket.soTimeout = 10_000
            val rawInput = java.io.BufferedInputStream(socket.getInputStream(), 4096)
            fun line(): String {
                val text = StringBuilder()
                while (true) {
                    val value = rawInput.read(); require(value >= 0) { "代理请求不完整" }
                    if (value == 10) return text.toString().removeSuffix("\r")
                    require(text.length < 8192) { "代理请求行超限" }; text.append(value.toChar())
                }
            }
            val first = line().split(' ')
            require(first.size == 3 && first[0] in setOf("GET", "HEAD", "POST", "OPTIONS") && first[2] in setOf("HTTP/1.0", "HTTP/1.1")) { "不支持的代理请求" }
            val method = first[0]
            val uri = URI(first[1]); require(!uri.isAbsolute && uri.fragment == null) { "代理请求地址无效" }
            var budget = 0
            val allHeaders = linkedMapOf<String, String>()
            val requestHeaders = linkedMapOf<String, String>()
            while (true) {
                val header = line(); if (header.isBlank()) break
                budget += header.length; require(budget <= 16 * 1024) { "代理请求头超限" }
                require(':' in header) { "代理请求头无效" }
                val key = header.substringBefore(':').lowercase()
                val value = header.substringAfter(':').trim()
                allHeaders[key] = value
                if (key in setOf("range", "user-agent", "referer", "origin", "accept", "cookie", "authorization", "content-type")) requestHeaders[key] = value
            }

            // 路由 2A：TVBox/CatVodSpider 标准本地代理端口探活（/proxy?do=ck -> "ok"）
            if (uri.path == "/proxy" && method in setOf("GET", "HEAD") && !uri.rawQuery.isNullOrBlank()) {
                val probeParams = runCatching { parameters(uri.rawQuery) }.getOrNull()
                if (probeParams?.get("do") == "ck") {
                    val replyHead = "HTTP/1.1 200 OK\r\nContent-Type: text/plain; charset=utf-8\r\nContent-Length: 2\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n"
                    val output = socket.getOutputStream()
                    output.write(replyHead.toByteArray(Charsets.US_ASCII))
                    headersSent = true
                    if (method != "HEAD") output.write("ok".toByteArray(Charsets.US_ASCII))
                    output.flush()
                    return
                }
            }

            // 路由 2：CatVod 插件配置中心 / 局域网网页代理（/proxy?do=... 或带 query 的 /proxy）
            if (uri.path == "/proxy" && directInvoke != null) {
                if (method == "OPTIONS") {
                    val cors = "HTTP/1.1 204 No Content\r\nAccess-Control-Allow-Origin: *\r\nAccess-Control-Allow-Methods: GET, POST, OPTIONS\r\nAccess-Control-Allow-Headers: *\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                    socket.getOutputStream().apply { write(cors.toByteArray(Charsets.US_ASCII)); flush() }
                    headersSent = true
                    return
                }
                val params = linkedMapOf<String, String>()
                if (!uri.rawQuery.isNullOrBlank()) params.putAll(parameters(uri.rawQuery))
                params.putAll(requestHeaders)
                params["method"] = method
                if (method == "POST") {
                    val contentLength = allHeaders["content-length"]?.toIntOrNull() ?: 0
                    require(contentLength in 0..(2 * 1024 * 1024)) { "代理提交体超限" }
                    if (contentLength > 0) {
                        val bodyBytes = ByteArray(contentLength)
                        var offset = 0
                        while (offset < contentLength) {
                            val n = rawInput.read(bodyBytes, offset, contentLength - offset)
                            require(n > 0) { "代理提交体不完整" }
                            offset += n
                        }
                        val bodyText = bodyBytes.toString(Charsets.UTF_8)
                        params["post"] = bodyText
                        params["body"] = bodyText
                        if (allHeaders["content-type"]?.contains("application/x-www-form-urlencoded", ignoreCase = true) == true) {
                            runCatching { parameters(bodyText) }.getOrNull()?.forEach { (k, v) -> params.putIfAbsent(k, v) }
                        }
                    }
                }
                val response = directInvoke.invoke(params) ?: run { errorReply(socket, 404); headersSent = true; return }
                progress.set(clock())
                require(response.size in 3..4) { "代理响应格式无效" }
                val status = response[0] as? Int ?: 200
                val mime = (response[1] as? String).orEmpty().ifBlank { "text/html; charset=utf-8" }
                val payloadStream: InputStream = when (val raw = response[2]) {
                    is InputStream -> raw
                    is ByteArray -> raw.inputStream()
                    is String -> raw.toByteArray(Charsets.UTF_8).inputStream()
                    null -> ByteArray(0).inputStream()
                    else -> raw.toString().toByteArray(Charsets.UTF_8).inputStream()
                }
                input = payloadStream
                activeInput.set(payloadStream)
                val bodyBytes = if (method == "HEAD" || status in setOf(204, 304)) ByteArray(0) else payloadStream.readBytesBounded(4 * 1024 * 1024)
                val extraHeaders = linkedMapOf<String, String>()
                (response.getOrNull(3) as? Map<*, *>)?.forEach { (rk, rv) ->
                    val k = rk as? String ?: return@forEach
                    val v = rv as? String ?: return@forEach
                    if (k.matches(Regex("[A-Za-z0-9-]+")) && '\r' !in v && '\n' !in v &&
                        !k.equals("transfer-encoding", true) && !k.equals("connection", true) && !k.equals("content-length", true)
                    ) {
                        extraHeaders[k] = v
                    }
                }
                val headBuilder = StringBuilder()
                    .append("HTTP/1.1 ").append(status).append(" OK\r\n")
                    .append("Content-Type: ").append(mime).append("\r\n")
                    .append("Content-Length: ").append(bodyBytes.size).append("\r\n")
                    .append("Cache-Control: no-store\r\n")
                    .append("Connection: close\r\n")
                extraHeaders.forEach { (k, v) -> headBuilder.append(k).append(": ").append(v).append("\r\n") }
                headBuilder.append("\r\n")
                val output = socket.getOutputStream()
                inClientWrite.set(true)
                try {
                    output.write(headBuilder.toString().toByteArray(Charsets.US_ASCII))
                    headersSent = true
                    if (bodyBytes.isNotEmpty()) output.write(bodyBytes)
                    output.flush()
                } finally {
                    inClientWrite.set(false)
                    progress.set(clock())
                }
                return
            }

            // 路由 1：既有受租约保护的媒体流代理（/proxy/<uuid>[/<uuid>]）
            require(method in setOf("GET", "HEAD") && uri.rawQuery == null) { "代理请求地址无效" }
            val path = uri.path.removePrefix("/proxy/").split('/')
            val token = path.first()
            require(uri.path.startsWith("/proxy/") && path.size in 1..2 && path.all { it.matches(Regex("[a-f0-9-]{36}")) }) { "代理令牌缺失" }
            val now = clock()
            val lease = leases[token]
            if (lease == null || lease.expires.get() <= now) { errorReply(socket, 410); return }
            touchLease(lease, now)
            connections[socket] = token
            activeLease.set(token to lease)
            val resourceParams = if (path.size == 1) lease.params else synchronized(lease.resources) { lease.resources[path[1]] }
            if (resourceParams == null) { errorReply(socket, 410); return }
            val params = resourceParams + requestHeaders + mapOf("siteKey" to lease.source.id, "method" to method)
            val startedMs = clock()
            val response = invoke(lease.source, params)
            val invokeMs = clock() - startedMs
            progress.set(clock())
            require(response.size in 3..4) { "代理响应格式无效" }
            val status = response[0] as? Int ?: error("代理状态无效")
            val mime = (response[1] as? String).orEmpty().ifBlank { "application/octet-stream" }
            runCatching { android.util.Log.i("FreedeskProxy", "lease do=${params["do"].orEmpty()} method=$method range=${requestHeaders["range"].orEmpty()} status=$status mime=${mime.take(40)} invokeMs=$invokeMs") }
            val isRedirect = status in setOf(301, 302, 303, 307, 308)
            val rawInputObj = response[2]
            if (!isRedirect) {
                input = rawInputObj as? InputStream ?: error("代理必须返回输入流")
                activeInput.set(input)
            } else if (rawInputObj is InputStream) {
                input = rawInputObj
                activeInput.set(input)
            }
            require(status in 200..599 && (status !in 300..399 || status == 304 || isRedirect)) { "代理状态无效或需要未支持的重定向档案" }
            require(mime.matches(Regex("[A-Za-z0-9.+-]+/[A-Za-z0-9.+-]+(?:;[ A-Za-z0-9=.+_-]+)?"))) { "代理媒体类型无效" }
            val rawHeaders = response.getOrNull(3) as? Map<*, *>
            require(rawHeaders == null || rawHeaders.size <= 32) { "代理返回头超限" }
            val headers = linkedMapOf<String, String>()
            rawHeaders?.forEach { (rawKey, rawValue) ->
                val key = rawKey as? String ?: error("代理头名称无效")
                val value = rawValue as? String ?: error("代理头值无效")
                require(key.matches(Regex("[A-Za-z0-9-]+")) && value.length <= 8192 && '\r' !in value && '\n' !in value) { "代理响应头无效" }
                require(!key.equals("content-encoding", true) || value.equals("identity", true)) { "代理压缩响应未获支持" }
                val lower = key.lowercase()
                if (lower in setOf("content-length", "content-range", "accept-ranges", "cache-control", "etag", "last-modified")) {
                    headers[lower] = value
                } else if (isRedirect && lower == "location") {
                    val target = URI(value.trim())
                    require(target.isAbsolute && target.scheme?.lowercase() in setOf("http", "https") && !target.rawAuthority.isNullOrBlank() && target.userInfo == null && target.fragment == null) { "代理重定向地址不安全" }
                    headers["location"] = target.toASCIIString()
                }
            }
            if (isRedirect) {
                require(!headers["location"].isNullOrBlank()) { "代理重定向缺少目标地址" }
                headers["content-length"] = "0"
            }
            var length = headers["content-length"]?.toLongOrNull()
            require(headers["content-length"] == null || length != null && length >= 0) { "代理长度无效" }
            val hls = !isRedirect && (ProxyPlaylist.isHls(mime) ||
                resourceParams["url"]?.substringBefore('?')?.endsWith(".m3u8", true) == true)
            require(!hls || status != 206) { "代理 HLS 清单不支持部分响应" }
            if (hls) {
                headers.remove("etag"); headers.remove("content-range"); headers.remove("accept-ranges")
                if (first[0] == "HEAD") headers.remove("content-length")
            }
            if (hls && status == 200 && first[0] != "HEAD") {
                require(length == null || length <= 1024 * 1024) { "代理清单过大" }
                val bytes = requireNotNull(input).readBytesBounded(1024 * 1024)
                val upstreamUrl = resourceParams["url"].orEmpty()
                val adFiltered = M3u8AdFilter.filter(
                    bytes.toString(Charsets.UTF_8),
                    upstreamUrl,
                    NetworkRulesStore.rulesForHost(runCatching { URI(upstreamUrl).host }.getOrNull()),
                )
                if (adFiltered.removedSegments > 0) M3u8AdFilterTelemetry.record(adFiltered.removedSegments)
                val rewritten = ProxyPlaylist.rewrite(adFiltered.text) { resource(lease, token, resourceParams, it) }.toByteArray(Charsets.UTF_8)
                input.close(); input = rewritten.inputStream()
                activeInput.set(input)
                length = rewritten.size.toLong(); headers["content-length"] = length.toString()
                headers.remove("etag"); headers.remove("content-range"); headers.remove("accept-ranges")
            }
            require(leases[token] === lease && lease.expires.get() > clock()) { "代理已释放" }
            val output = socket.getOutputStream()
            val head = "HTTP/1.1 $status Source\r\nContent-Type: ${if (hls) "application/vnd.apple.mpegurl" else mime}\r\nConnection: close\r\n" + headers.entries.joinToString("") { "${it.key}: ${it.value}\r\n" } + "\r\n"
            inClientWrite.set(true)
            try {
                output.write(head.toByteArray(Charsets.US_ASCII)); headersSent = true; output.flush()
            } finally {
                inClientWrite.set(false)
                progress.set(clock())
            }
            val bodyStream = input
            if (!isRedirect && bodyStream != null && first[0] != "HEAD" && status !in setOf(204, 304)) {
                val buffer = ByteArray(64 * 1024); var remaining = length ?: Long.MAX_VALUE
                while (remaining > 0 && leases[token] === lease && lease.expires.get() > clock()) {
                    val n = bodyStream.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt()); if (n < 0) break
                    if (n == 0) continue
                    inClientWrite.set(true)
                    try {
                        output.write(buffer, 0, n)
                    } finally {
                        inClientWrite.set(false)
                        val writeNow = clock()
                        progress.set(writeNow)
                        lastGlobalStreamProgress.set(writeNow)
                        touchLease(lease, writeNow)
                    }
                    remaining -= n
                }
                inClientWrite.set(true)
                try { output.flush() } finally {
                    inClientWrite.set(false)
                    val flushNow = clock()
                    progress.set(flushNow)
                    lastGlobalStreamProgress.set(flushNow)
                    touchLease(lease, flushNow)
                }
            }
        } catch (err: Throwable) {
            runCatching { android.util.Log.w("FreedeskProxy", "serve fail headersSent=$headersSent err=${err.javaClass.simpleName}:${err.message?.take(100)?.replace(Regex("[A-Za-z][A-Za-z0-9+.-]*://\\S+"), "<url>")}") }
            if (!headersSent) runCatching { errorReply(socket, 502) }
        }
        finally {
            watchdogTask?.cancel(false)
            activeInput.set(null)
            runCatching { input?.close() }; runCatching { socket.close() }
            connections.remove(socket)
        }
    }
    private fun errorReply(socket: Socket, status: Int) { socket.getOutputStream().write("HTTP/1.0 $status Source\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray(Charsets.US_ASCII)) }
    override fun close() {
        watchdogs.shutdownNow()
        server.close(); connections.keys.forEach { runCatching { it.close() } }; connections.clear(); leases.clear(); pool.shutdownNow()
        com.github.catvod.Proxy.set(0)
    }
    companion object {
        internal val TVBOX_PROXY_PORT_RANGE = 9978..9999
        private const val TTL = 120_000L
        private const val STALL_TIMEOUT_MS = 30_000L
        private const val KILL_GRACE_MS = 10_000L
    }
}

/** 优先按 TVBox/CatVodSpider 标准探测区间 9978..9999 顺序绑定，全部被占用时回退系统动态端口。 */
internal fun openLocalProxyServer(preferredPorts: IntRange = SourceProxy.TVBOX_PROXY_PORT_RANGE): ServerSocket {
    for (port in preferredPorts) {
        if (port !in 1..65535) continue
        try {
            return ServerSocket(port, 16)
        } catch (_: java.io.IOException) {
            // 端口被其他进程或并发实例占用，尝试下一端口。
        }
    }
    return ServerSocket(0, 16)
}

/**
 * 识别插件返回的本地代理地址并提取 query：
 * - `proxy://...`
 * - `http://127.0.0.1:<localPort>/proxy?...` 或 `http://localhost:<localPort>/proxy?...`
 * - 兜底兼容端口探测失败/硬编码回环代理 `http://127.0.0.1:-1/proxy?do=...` 或 `http://127.0.0.1:9978/proxy?do=...`
 */
internal fun extractLocalProxyQuery(rawUrl: String, localPort: Int): String? {
    val trimmed = rawUrl.trim()
    if (trimmed.isEmpty()) return null
    if (trimmed.startsWith("proxy://", ignoreCase = true)) {
        return trimmed.substring(8).removePrefix("?")
    }
    if (!trimmed.startsWith("http://", ignoreCase = true)) return null
    val withoutScheme = trimmed.substring(7)
    val authority = withoutScheme.substringBefore('/').lowercase()
    val pathAndQuery = "/" + withoutScheme.substringAfter('/', "")
    val path = pathAndQuery.substringBefore('?')
    if (path != "/proxy") return null
    val host = authority.substringBefore(':')
    if (host !in setOf("127.0.0.1", "localhost")) return null
    val portText = authority.substringAfter(':', "")
    val port = portText.toIntOrNull() ?: return null
    val query = pathAndQuery.substringAfter('?', "")
    if (port == localPort) return query
    if (port in setOf(-1, 9978) && query.isNotBlank() &&
        (query.startsWith("do=") || query.contains("&do="))
    ) {
        return query
    }
    return null
}

/**
 * 推断本地代理租约的自适应清单 MIME 类型（DASH / HLS）：
 * 由于租约对外暴露路径为 `/proxy/<uuid>`（不含 `.mpd`/`.m3u8` 扩展名），Media3 不会仅凭 HTTP Content-Type 切换媒体源。
 */
internal fun inferProxyMediaMime(params: Map<String, String>): String {
    val type = params["type"]?.trim()?.lowercase().orEmpty()
    val format = params["format"]?.trim()?.lowercase().orEmpty()
    val ext = params["ext"]?.trim()?.lowercase().orEmpty()
    val action = params["do"]?.trim()?.lowercase().orEmpty()
    if (type in setOf("mpd", "dash") ||
        format in setOf("mpd", "dash", "application/dash+xml") ||
        ext == "mpd" ||
        (action in setOf("bili", "biliys") && type !in setOf("hls", "m3u8", "mp4", "flv"))
    ) {
        return "application/dash+xml"
    }
    val rawUrl = params["url"]?.trim().orEmpty()
    if (rawUrl.isNotBlank()) {
        val plainPath = rawUrl.substringBefore('?').substringBefore('#').lowercase()
        if (plainPath.endsWith(".mpd")) return "application/dash+xml"
        if (!rawUrl.startsWith("http://", true) && !rawUrl.startsWith("https://", true) && rawUrl.length in 12..4096) {
            val decoded = runCatching {
                val cleaned = rawUrl.replace('-', '+').replace('_', '/')
                val padded = cleaned + "=".repeat((4 - cleaned.length % 4) % 4)
                String(java.util.Base64.getDecoder().decode(padded), Charsets.UTF_8).trim()
            }.getOrNull()
            if (!decoded.isNullOrBlank() &&
                (decoded.startsWith("http://", true) || decoded.startsWith("https://", true)) &&
                decoded.substringBefore('?').substringBefore('#').lowercase().endsWith(".mpd")
            ) {
                return "application/dash+xml"
            }
        }
    }
    return inferProxyHlsMime(params)
}

/**
 * 推断本地代理租约的 HLS MIME 类型：
 * 由于租约对外暴露路径为 `/proxy/<uuid>`（不含 `.m3u8` 扩展名），Media3 不会仅凭 HTTP Content-Type 切换到 HlsMediaSource。
 * 识别显式参数（`type=hls|m3u8|mp4list|plist`、`format=hls|m3u8`、`ext=m3u8`）以及明文/Base64 编码的 `.m3u8` URL，提前告知 Media3。
 */
internal fun inferProxyHlsMime(params: Map<String, String>): String {
    val type = params["type"]?.trim()?.lowercase().orEmpty()
    if (type in setOf("hls", "m3u8", "mp4list", "plist")) return "application/x-mpegURL"
    val format = params["format"]?.trim()?.lowercase().orEmpty()
    if (format in setOf("hls", "m3u8")) return "application/x-mpegURL"
    if (params["ext"]?.trim()?.equals("m3u8", ignoreCase = true) == true) return "application/x-mpegURL"
    val action = params["do"]?.trim()?.lowercase().orEmpty()
    if ((action == "hxq" || "m3u8" in action || "hls" in action) && type !in setOf("mp4", "flv", "mpd", "dash")) {
        return "application/x-mpegURL"
    }
    val rawUrl = params["url"]?.trim().orEmpty()
    if (rawUrl.isBlank()) return ""
    fun looksLikeM3u8Url(u: String): Boolean {
        val path = u.substringBefore('?').substringBefore('#').lowercase()
        return path.endsWith(".m3u8") || "/m3u8/" in path
    }
    if (looksLikeM3u8Url(rawUrl)) return "application/x-mpegURL"
    if (!rawUrl.startsWith("http://", true) && !rawUrl.startsWith("https://", true) && rawUrl.length in 12..4096) {
        val decoded = runCatching {
            val cleaned = rawUrl.replace('-', '+').replace('_', '/')
            val padded = cleaned + "=".repeat((4 - cleaned.length % 4) % 4)
            String(java.util.Base64.getDecoder().decode(padded), Charsets.UTF_8).trim()
        }.getOrNull()
        if (!decoded.isNullOrBlank() &&
            (decoded.startsWith("http://", true) || decoded.startsWith("https://", true)) &&
            looksLikeM3u8Url(decoded)
        ) {
            return "application/x-mpegURL"
        }
    }
    return ""
}

/**
 * 插件 M3U8 代理（非宿主 `do=raw` 嗅探私有头模式）中若已输出完整公网 HTTP/HTTPS 分片地址，
 * 应由播放器直接下载，避免将二进制 `.ts`/`.m4s` 切片再次灌回仅做 M3U8 文本重写的插件导致数据损坏。
 */
internal fun shouldPassThroughExternalHlsReference(
    reference: String,
    parent: Map<String, String>,
    localPort: Int,
): String? {
    if (parent["do"] == "raw") return null
    val trimmed = reference.trim()
    if (trimmed.isEmpty() || extractLocalProxyQuery(trimmed, localPort) != null) return null
    val ref = runCatching { URI(trimmed) }.getOrNull() ?: return null
    val scheme = ref.scheme?.lowercase() ?: return null
    if (!ref.isAbsolute || scheme !in setOf("http", "https")) return null
    val host = ref.host?.lowercase().orEmpty()
    if (host in setOf("127.0.0.1", "localhost") && ref.port == localPort && ref.path == "/proxy") return null
    require(!ref.rawAuthority.isNullOrBlank() && ref.userInfo == null && ref.fragment == null) { "代理子资源地址不安全或无效" }
    return ref.toASCIIString()
}

internal enum class ProxyWatchdogAction {
    REFRESH_PROGRESS,
    WAIT,
    ABORT_CONNECTION,
    KILL_PROCESS,
}

/**
 * 代理单连接看门狗决策：
 * - 播放器暂停导致的写阻塞，只要租约仍由播放服务续租，刷新活跃时间绝不断流或杀进程；
 * - 租约失效或上游读超时，先优雅关闭单连接与上游流；
 * - 仅当优雅关闭超过宽限期仍无法退出（插件内部死锁）才触发进程兜底重启。
 */
internal fun decideProxyWatchdogAction(
    nowMs: Long,
    lastProgressMs: Long,
    inClientWrite: Boolean,
    hasBoundLease: Boolean,
    leaseAlive: Boolean,
    abortTriggeredAtMs: Long,
    stallTimeoutMs: Long = 30_000L,
    killGraceMs: Long = 10_000L,
): ProxyWatchdogAction {
    if (abortTriggeredAtMs > 0L) {
        return if (nowMs - abortTriggeredAtMs >= killGraceMs) ProxyWatchdogAction.KILL_PROCESS
        else ProxyWatchdogAction.WAIT
    }
    if (inClientWrite && leaseAlive) return ProxyWatchdogAction.REFRESH_PROGRESS
    val leaseExpired = hasBoundLease && !leaseAlive
    if (leaseExpired || nowMs - lastProgressMs >= stallTimeoutMs) return ProxyWatchdogAction.ABORT_CONNECTION
    return ProxyWatchdogAction.WAIT
}
