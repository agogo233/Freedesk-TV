package com.freedesk.tv

import androidx.media3.datasource.okhttp.OkHttpDataSource
import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.Dns
import okhttp3.OkHttpClient
import java.io.EOFException
import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.SocketException
import java.net.URI
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

internal data class PosterRequestSpec(val url: String, val headers: Map<String, String>)

internal object PosterUrlPolicy {
    private val headerTag = Regex("@(Referer|User-Agent|Origin|Cookie|Accept)=", RegexOption.IGNORE_CASE)
    const val BROWSER_USER_AGENT = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

    /** 拆分 TVBox/CatVod 海报地址附带的 @Referer= / @User-Agent= / @Origin= / @Cookie= 请求头。 */
    fun parse(raw: String): PosterRequestSpec {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return PosterRequestSpec("", emptyMap())
        val matches = headerTag.findAll(trimmed).toList()
        if (matches.isEmpty()) return PosterRequestSpec(trimmed, emptyMap())
        val baseUrl = trimmed.substring(0, matches.first().range.first).trim()
        val headers = linkedMapOf<String, String>()
        matches.forEachIndexed { index, match ->
            val name = canonicalHeaderName(match.groupValues[1])
            val valueStart = match.range.last + 1
            val valueEnd = matches.getOrNull(index + 1)?.range?.first ?: trimmed.length
            val value = trimmed.substring(valueStart, valueEnd).trim()
            if (value.isNotEmpty() && '\r' !in value && '\n' !in value) {
                headers[name] = value
            }
        }
        return PosterRequestSpec(baseUrl, headers)
    }

    private fun canonicalHeaderName(raw: String): String = when (raw.lowercase()) {
        "referer" -> "Referer"
        "user-agent" -> "User-Agent"
        "origin" -> "Origin"
        "cookie" -> "Cookie"
        "accept" -> "Accept"
        else -> raw
    }

    /** 常见影视海报防盗链图床的默认 Referer 映射。 */
    fun defaultRefererForHost(host: String): String? {
        val lower = host.lowercase()
        return when {
            lower == "doubanio.com" || lower.endsWith(".doubanio.com") -> "https://movie.douban.com/"
            lower == "hdslb.com" || lower.endsWith(".hdslb.com") -> "https://www.bilibili.com/"
            lower == "qpic.cn" || lower.endsWith(".qpic.cn") -> "https://v.qq.com/"
            lower == "gtimg.cn" || lower.endsWith(".gtimg.cn") -> "https://v.qq.com/"
            lower == "iqiyipic.com" || lower.endsWith(".iqiyipic.com") -> "https://www.iqiyi.com/"
            lower == "ykimg.com" || lower.endsWith(".ykimg.com") -> "https://www.youku.com/"
            lower == "mgtv.com" || lower.endsWith(".mgtv.com") -> "https://www.mgtv.com/"
            lower == "sinaimg.cn" || lower.endsWith(".sinaimg.cn") -> "https://weibo.com/"
            lower == "byteimg.com" || lower.endsWith(".byteimg.com") -> "https://www.toutiao.com/"
            lower == "pstatp.com" || lower.endsWith(".pstatp.com") -> "https://www.toutiao.com/"
            else -> null
        }
    }
}

/**
 * 智能 DNS 解析器（双进程共享）：
 * 解析顺序：配置 hosts 映射 → 进程内 120s 缓存 → 配置/内置 RFC 8484 DoH 安全 DNS → IPv4 优先系统 DNS 兜底。
 */
internal object Ipv4FirstDns : Dns {
    private const val POSITIVE_TTL_MS = 300_000L
    private const val NEGATIVE_TTL_MS = 3_000L
    private data class CacheEntry(val addresses: List<InetAddress>, val expiresAt: Long, val failure: Throwable? = null)
    private val cache = ConcurrentHashMap<String, CacheEntry>()
    private val hostLocks = ConcurrentHashMap<String, Any>()

    fun clearCache() {
        cache.clear()
    }

    override fun lookup(hostname: String): List<InetAddress> = lookupInternal(hostname, depth = 0)

    private fun hostLock(key: String): Any {
        hostLocks[key]?.let { return it }
        if (hostLocks.size > 512) hostLocks.clear()
        val created = Any()
        return hostLocks.putIfAbsent(key, created) ?: created
    }

    private fun lookupInternal(hostname: String, depth: Int): List<InetAddress> {
        val key = hostname.trim().lowercase().trimEnd('.')
        if (key.isEmpty()) return Dns.SYSTEM.lookup(hostname)

        // 1. 配置 hosts 精确/通配映射（优先级最高，支持 IP 或别名域名递归解析）
        if (depth < 3) {
            val mappedTargets = NetworkRulesStore.lookupHostMappings(key)
            if (mappedTargets.isNotEmpty()) {
                val resolved = mutableListOf<InetAddress>()
                for (target in mappedTargets) {
                    if (NetworkRuleParser.isLiteralIp(target)) {
                        runCatching { InetAddress.getByName(target) }.getOrNull()?.let { resolved += it }
                    } else if (!target.equals(key, ignoreCase = true)) {
                        runCatching { lookupInternal(target, depth + 1) }.getOrNull()?.let { resolved += it }
                    }
                }
                if (resolved.isNotEmpty()) return orderIpv4First(resolved.distinct())
            }
        }

        val now = android.os.SystemClock.elapsedRealtime()
        val cached = cache[key]
        if (cached != null && now < cached.expiresAt) {
            cached.failure?.let { throw it }
            return cached.addresses
        }

        // 同域名并发解析去重：避免页面同时加载多张同域海报时重复触发 DNS / DoH 解析风暴
        return synchronized(hostLock(key)) {
            val nowLocked = android.os.SystemClock.elapsedRealtime()
            val fresh = cache[key]
            if (fresh != null && nowLocked < fresh.expiresAt) {
                fresh.failure?.let { throw it }
                return@synchronized fresh.addresses
            }

            val dohEnabled = NetworkRulesStore.isDohEnabled()
            val configuredDoh = if (dohEnabled) NetworkRulesStore.dohEndpoints() else emptyList()
            val canUseDoh = dohEnabled && '.' in key && !key.endsWith(".local") && !key.endsWith(".lan") && !NetworkRuleParser.isLiteralIp(key)

            // 2. 始终以本地系统 DNS（5~20ms）作为第一快路径，彻底避免订阅中的国外被墙 DoH 节点拖死正常国内域名；
            //    仅当系统 DNS 返回污染黑洞 IP 或解析失败时，才自动启用阿里/DNSPod 双路竞速安全 DoH 兜底！
            try {
                val all = Dns.SYSTEM.lookup(hostname)
                val valid = all.filterNot { isSinkholeAddress(it) }
                if (valid.isEmpty() && canUseDoh) {
                    val fallback = LightweightDohResolver.resolve(key, configuredDoh)
                    if (fallback.isNotEmpty()) {
                        val ordered = orderIpv4First(fallback)
                        rememberPositive(key, ordered, nowLocked)
                        return@synchronized ordered
                    }
                }
                val ordered = orderIpv4First(valid.ifEmpty { all })
                rememberPositive(key, ordered, nowLocked)
                ordered
            } catch (error: Throwable) {
                if (canUseDoh) {
                    val fallback = LightweightDohResolver.resolve(key, configuredDoh)
                    if (fallback.isNotEmpty()) {
                        val ordered = orderIpv4First(fallback)
                        rememberPositive(key, ordered, nowLocked)
                        return@synchronized ordered
                    }
                }
                if (fresh != null && fresh.addresses.isNotEmpty()) return@synchronized fresh.addresses
                if (error is java.net.UnknownHostException) {
                    cache[key] = CacheEntry(emptyList(), nowLocked + NEGATIVE_TTL_MS, error)
                }
                throw error
            }
        }
    }

    private fun orderIpv4First(all: List<InetAddress>): List<InetAddress> {
        if (all.size <= 1) return all
        val v4 = all.filterIsInstance<Inet4Address>()
        return if (v4.isEmpty() || v4.size == all.size) all else v4 + all.filterNot { it is Inet4Address }
    }

    private fun isSinkholeAddress(address: InetAddress): Boolean {
        if (address !is Inet4Address) return false
        val b = address.address
        return b.size == 4 && b[0].toInt() == 0 && b[1].toInt() == 0 && b[2].toInt() == 0 && b[3].toInt() == 0
    }

    private fun rememberPositive(key: String, ordered: List<InetAddress>, now: Long) {
        if (cache.size > 256) cache.clear()
        cache[key] = CacheEntry(ordered, now + POSITIVE_TTL_MS)
    }
}

internal fun buildPosterImageRequest(
    context: android.content.Context,
    rawPoster: String,
    width: Int,
    height: Int,
): coil.request.ImageRequest {
    val spec = PosterUrlPolicy.parse(rawPoster)
    return coil.request.ImageRequest.Builder(context)
        .data(spec.url)
        .apply { spec.headers.forEach { (k, v) -> addHeader(k, v) } }
        .size(width, height)
        .crossfade(false)
        .build()
}

/** Main-process metadata and media share a connection pool, never a cookie jar or mutable headers. */
internal object HostHttp {
    init {
        runCatching { System.setProperty("java.net.preferIPv6Addresses", "false") }
    }
    private val pool = ConnectionPool(24, 5, TimeUnit.MINUTES)
    private val mediaPool = ConnectionPool(16, 3, TimeUnit.MINUTES)
    private val imagePool = ConnectionPool(16, 2, TimeUnit.MINUTES)
    private val learnedPosterReferers = ConcurrentHashMap<String, String>()
    private val dnsCounter = java.util.concurrent.atomic.AtomicInteger(1)
    private val dnsPrefetcher = Executors.newFixedThreadPool(3) { task ->
        Thread(task, "freedesk-dns-${dnsCounter.getAndIncrement()}").apply { isDaemon = true }
    }

    val catalog = OkHttpClient.Builder()
        .connectionPool(pool)
        .dns(Ipv4FirstDns)
        .followRedirects(false)
        .followSslRedirects(false)
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(12, TimeUnit.SECONDS)
        .callTimeout(25, TimeUnit.SECONDS)
        .build()

    /** 运行包（1~32 MiB）与海外/Cloudflare 慢速仓库下载专用客户端：放宽连接与读取超时，仍严格经由 SourceHttpRedirects 控制重定向。 */
    val downloads = OkHttpClient.Builder()
        .connectionPool(pool)
        .dns(Ipv4FirstDns)
        .followRedirects(false)
        .followSslRedirects(false)
        .retryOnConnectionFailure(true)
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .callTimeout(75, TimeUnit.SECONDS)
        .build()

    /** 当首选 IPv4 节点（如 Cloudflare 部分劣化段）握手或读取超时时，重试自动切换系统 DNS（允许盒子直连更快的 IPv6/轮换节点）。 */
    val downloadsSystemDns = downloads.newBuilder()
        .dns(Dns.SYSTEM)
        .build()

    /** 海报/封面专用高并发客户端：独立连接池、开启 301/302 跳转、桌面 UA、域名级学习 Referer 与精确重置重试。 */
    val images = OkHttpClient.Builder()
        .connectionPool(imagePool)
        .dispatcher(Dispatcher().apply {
            // 32 位盒子并发上限收口，避免海报墙快速滚动时大量并发解码抢占 UI 线程
            maxRequests = 20
            maxRequestsPerHost = 6
        })
        .dns(Ipv4FirstDns)
        .followRedirects(true)
        .followSslRedirects(true)
        .retryOnConnectionFailure(true)
        .connectTimeout(6, TimeUnit.SECONDS)
        .readTimeout(12, TimeUnit.SECONDS)
        .callTimeout(18, TimeUnit.SECONDS)
        .addInterceptor { chain ->
            val original = chain.request()
            val hostKey = original.url.host.lowercase()
            val builder = original.newBuilder()
            if (original.header("User-Agent").isNullOrBlank()) {
                builder.header("User-Agent", PosterUrlPolicy.BROWSER_USER_AGENT)
            }
            if (original.header("Accept").isNullOrBlank()) {
                // Android 11（API 30）及以下 BitmapFactory 不支持 AVIF，避免诱导 CDN 下发 AVIF 导致解码返回 null。
                val accept = if (android.os.Build.VERSION.SDK_INT >= 31) {
                    "image/avif,image/webp,image/apng,image/*,*/*;q=0.8"
                } else {
                    "image/webp,image/apng,image/jpeg,image/png,*/*;q=0.8"
                }
                builder.header("Accept", accept)
            }
            val explicitReferer = !original.header("Referer").isNullOrBlank()
            if (!explicitReferer) {
                val learned = learnedPosterReferers[hostKey]
                if (learned != null) {
                    if (learned.isNotEmpty()) builder.header("Referer", learned)
                } else {
                    PosterUrlPolicy.defaultRefererForHost(hostKey)?.let { builder.header("Referer", it) }
                }
            }
            val firstReq = builder.build()
            val response = try {
                chain.proceed(firstReq)
            } catch (firstFailure: IOException) {
                val transientReset = firstFailure is EOFException ||
                    firstFailure is SocketException ||
                    firstFailure is okhttp3.internal.http2.StreamResetException
                if (!transientReset || chain.call().isCanceled()) throw firstFailure
                // 仅当偶发长连接复用被图床 CDN 重置（Connection reset / EOF）时换短连接重试一次，不对超时/DNS失败重试翻倍耗时。
                chain.proceed(firstReq.newBuilder().header("Connection", "close").build())
            }
            if (response.code in setOf(403, 418) && !explicitReferer) {
                response.close()
                val alternateReferer = if (firstReq.header("Referer").isNullOrBlank()) {
                    "${firstReq.url.scheme}://${firstReq.url.host}/"
                } else {
                    ""
                }
                val retryBuilder = firstReq.newBuilder()
                if (alternateReferer.isNotEmpty()) retryBuilder.header("Referer", alternateReferer)
                else retryBuilder.removeHeader("Referer")
                val retried = chain.proceed(retryBuilder.build())
                if (retried.isSuccessful) {
                    if (learnedPosterReferers.size > 256) learnedPosterReferers.clear()
                    learnedPosterReferers[hostKey] = alternateReferer
                }
                return@addInterceptor retried
            }
            response
        }
        .build()

    fun prefetchDns(url: String) {
        val host = runCatching { URI(url).host }.getOrNull()?.takeIf { it.isNotBlank() } ?: return
        if (host == "127.0.0.1" || host == "localhost") return
        runCatching { dnsPrefetcher.execute { runCatching { Ipv4FirstDns.lookup(host) } } }
    }

    private val mediaPublicHeaders = setOf("user-agent", "accept", "accept-language", "accept-encoding", "referer", "origin", "range", "cache-control")
    private val mediaBodyHeaders = setOf("content-type", "content-length", "transfer-encoding", "content-encoding")
    private val canonicalHeaderNames = mapOf(
        "user-agent" to "User-Agent",
        "referer" to "Referer",
        "origin" to "Origin",
        "accept" to "Accept",
        "accept-language" to "Accept-Language",
        "accept-encoding" to "Accept-Encoding",
        "range" to "Range",
        "cache-control" to "Cache-Control",
        "cookie" to "Cookie",
        "authorization" to "Authorization",
        "content-type" to "Content-Type",
        "content-length" to "Content-Length",
        "transfer-encoding" to "Transfer-Encoding",
        "content-encoding" to "Content-Encoding",
    )

    internal fun canonicalMediaHeaders(headers: Map<String, String>): Map<String, String> {
        val merged = linkedMapOf<String, String>()
        headers.forEach { (k, v) ->
            val key = canonicalHeaderNames[k.lowercase()] ?: k
            merged[key] = v
        }
        return merged
    }
    private val cookieDomainFamilies = setOf(
        "quark.cn",
        "uc.cn",
        "115.com",
        "115cdn.net",
        "baidupcs.com",
        "baidu.com",
        "alipan.com",
        "aliyundrive.com",
        "aliyundrive.net",
        "189.cn",
        "ctyunxs.cn",
        "xunlei.com",
        "caiyun.139.com",
        "139.com",
    )

    internal fun sameSecureCookieFamily(leftUrl: String, rightUrl: String): Boolean {
        val left = runCatching { URI(CatalogParser.httpUrl(leftUrl)) }.getOrNull() ?: return false
        val right = runCatching { URI(CatalogParser.httpUrl(rightUrl)) }.getOrNull() ?: return false
        if (!left.scheme.equals("https", true) || !right.scheme.equals("https", true)) return false
        val leftHost = left.host?.lowercase()?.trimEnd('.').orEmpty()
        val rightHost = right.host?.lowercase()?.trimEnd('.').orEmpty()
        if (leftHost.isBlank() || rightHost.isBlank()) return false
        if (leftHost == rightHost) return true
        return cookieDomainFamilies.any { suffix ->
            (leftHost == suffix || leftHost.endsWith(".$suffix")) &&
                (rightHost == suffix || rightHost.endsWith(".$suffix"))
        }
    }

    internal fun mediaScopedHeaders(anchor: String, target: String, headers: Map<String, String>, method: String = "GET"): Map<String, String> {
        val anchorUri = runCatching { URI(CatalogParser.httpUrl(anchor)) }.getOrNull()
        val targetUri = runCatching { URI(CatalogParser.httpUrl(target)) }.getOrNull()
        val same = runCatching { SourceHttpRedirects.sameOrigin(anchor, target) }.getOrDefault(false)
        if (same) return headers
        require(method != "POST") { "拒绝向其他来源重发 POST 内容" }
        val sameHttpsFamily = anchorUri != null && targetUri != null && sameSecureCookieFamily(anchor, target)
        return headers.filterKeys { key ->
            val lower = key.lowercase()
            lower in mediaPublicHeaders || (sameHttpsFamily && lower == "cookie")
        }
    }

    internal fun mediaFollowRedirect(current: String, location: String?, status: Int, headers: Map<String, String>, method: String = "GET"): SourceHttpRedirects.Next {
        require(status in setOf(301, 302, 303, 307, 308)) { "不支持的重定向状态" }
        require(!location.isNullOrBlank()) { "重定向地址缺失" }
        val sanitizedLoc = location.trim().replace(" ", "%20")
        val next = CatalogParser.httpUrl(sanitizedLoc, current)
        val nextMethod = if (method == "POST" && status in setOf(301, 302, 303)) "GET" else method
        // 播放媒体 GET/HEAD 允许网盘 CDN / 直播反代从 HTTPS 302 至运营商 HTTP 加速节点，但严格剥离全部 Cookie/Authorization 等敏感头。
        val forwarded = mediaScopedHeaders(current, next, headers, nextMethod)
            .filterKeys { nextMethod == method || it.lowercase() !in mediaBodyHeaders }
        return SourceHttpRedirects.Next(next, forwarded, nextMethod)
    }

    /**
     * 直播流专用共享 OkHttpClient 单例（严禁每次换台重建 Client 与 Dispatcher）：
     * - 快速失败超时：connect=4.5s / read=7s，确保死链极速切入备选线路；
     * - 强制 HTTP/1.1：避免国内老旧广电/反代网关 HTTP/2 长推流触发 PROTOCOL_ERROR 断流；
     * - 独立宽松 TLS：仅限直播媒体播放，兼容自签/过期/IP 直连节点（与主业务/更新接口严格隔离）。
     */
    private val livePlaybackSingleton: OkHttpClient by lazy {
        val builder = OkHttpClient.Builder()
            .connectionPool(mediaPool)
            .dns(Ipv4FirstDns)
            .protocols(listOf(okhttp3.Protocol.HTTP_1_1))
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(true)
            .connectTimeout(4500, TimeUnit.MILLISECONDS)
            .readTimeout(7000, TimeUnit.MILLISECONDS)
            .writeTimeout(7000, TimeUnit.MILLISECONDS)
            .callTimeout(0, TimeUnit.SECONDS)
        runCatching {
            val trustAll = object : javax.net.ssl.X509TrustManager {
                override fun checkClientTrusted(chain: Array<out java.security.cert.X509Certificate>?, authType: String?) = Unit
                override fun checkServerTrusted(chain: Array<out java.security.cert.X509Certificate>?, authType: String?) = Unit
                override fun getAcceptedIssuers(): Array<java.security.cert.X509Certificate> = emptyArray()
            }
            val sslCtx = javax.net.ssl.SSLContext.getInstance("TLS")
            sslCtx.init(null, arrayOf<javax.net.ssl.TrustManager>(trustAll), java.security.SecureRandom())
            builder.sslSocketFactory(sslCtx.socketFactory, trustAll)
            builder.hostnameVerifier { _, _ -> true }
        }
        builder.addInterceptor { chain ->
            var request = chain.request()
            try {
                var hops = 0
                while (true) {
                    val response = chain.proceed(request)
                    if (response.code !in setOf(301, 302, 303, 307, 308)) return@addInterceptor response
                    val next = try {
                        if (++hops > 8) throw IOException("直播重定向过多")
                        mediaFollowRedirect(request.url.toString(), response.header("Location"), response.code, request.headers.toMap(), request.method)
                    } finally { response.close() }
                    val nextHeaders = canonicalMediaHeaders(next.headers)
                    request = request.newBuilder().url(next.url)
                        .headers(okhttp3.Headers.headersOf(*nextHeaders.flatMap { listOf(it.key, it.value) }.toTypedArray()))
                        .method(next.method, if (next.method in setOf("GET", "HEAD")) null else request.body).build()
                }
                @Suppress("UNREACHABLE_CODE") error("Unreachable")
            } catch (failure: IllegalArgumentException) { throw IOException(failure.message, failure) }
        }.build()
    }

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    fun livePlaybackFactory(headers: Map<String, String>): OkHttpDataSource.Factory {
        val normalizedDefaults = canonicalMediaHeaders(headers)
        val defaultUserAgent = normalizedDefaults["User-Agent"]?.takeIf { it.isNotBlank() } ?: "okhttp/4.12.0"
        val defaultProperties = normalizedDefaults.filterKeys { !it.equals("User-Agent", ignoreCase = true) }
        return OkHttpDataSource.Factory(livePlaybackSingleton)
            .setUserAgent(defaultUserAgent)
            .setDefaultRequestProperties(defaultProperties)
    }

    internal fun playbackClient(rootUrl: String): OkHttpClient {
        val anchor = runCatching { CatalogParser.httpUrl(rootUrl) }.getOrNull()
        // 4K 原盘/网盘多线程本地代理（如 GoProxy）首包缓冲或跨文件尾寻址 moov 常需 15–30 秒，
        // 绝不可复用目录客户端 12 秒 readTimeout 导致每隔 12 秒误杀连接循环重试。
        return OkHttpClient.Builder()
            .connectionPool(mediaPool)
            .dns(Ipv4FirstDns)
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(true)
            .connectTimeout(12, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .callTimeout(0, TimeUnit.SECONDS)
            .addInterceptor { chain ->
                var request = chain.request()
                try {
                    val scoped = canonicalMediaHeaders(
                        mediaScopedHeaders(anchor ?: request.url.toString(), request.url.toString(), request.headers.toMap(), request.method)
                    )
                    request = request.newBuilder().headers(okhttp3.Headers.headersOf(*scoped.flatMap { listOf(it.key, it.value) }.toTypedArray())).build()
                    var hops = 0
                    while (true) {
                        val hopStart = runCatching { android.os.SystemClock.elapsedRealtime() }.getOrDefault(0L)
                        val response = chain.proceed(request)
                        val hopMs = if (hopStart > 0L) runCatching { android.os.SystemClock.elapsedRealtime() - hopStart }.getOrDefault(0L) else 0L
                        if (response.code !in setOf(301, 302, 303, 307, 308)) {
                            if (hopMs >= 1500L || response.code >= 400 || hops > 0) {
                                runCatching { android.util.Log.i("FreedeskHttp", "media host=${request.url.host} port=${request.url.port} range=${request.header("Range").orEmpty()} code=${response.code} len=${response.header("Content-Length").orEmpty()} hops=$hops ms=$hopMs hdrs=${request.headers.names().joinToString(",")}") }
                            }
                            return@addInterceptor response
                        }
                        val next = try {
                            if (++hops > 10) throw IOException("播放重定向过多")
                            mediaFollowRedirect(request.url.toString(), response.header("Location"), response.code, request.headers.toMap(), request.method)
                        } finally { response.close() }
                        val nextHeaders = canonicalMediaHeaders(next.headers)
                        runCatching { android.util.Log.i("FreedeskHttp", "media redirect hop=$hops code=${response.code} from=${request.url.host} to=${runCatching { URI(next.url).host }.getOrNull().orEmpty()} hdrs=${nextHeaders.keys.joinToString(",")}") }
                        request = request.newBuilder().url(next.url)
                            .headers(okhttp3.Headers.headersOf(*nextHeaders.flatMap { listOf(it.key, it.value) }.toTypedArray()))
                            .method(next.method, if (next.method in setOf("GET", "HEAD")) null else request.body).build()
                    }
                    @Suppress("UNREACHABLE_CODE") error("Unreachable")
                } catch (failure: IllegalArgumentException) { throw IOException(failure.message, failure) }
            }.build()
    }

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    fun playbackFactory(rootUrl: String, headers: Map<String, String>): OkHttpDataSource.Factory {
        val normalizedDefaults = canonicalMediaHeaders(headers)
        val defaultUserAgent = normalizedDefaults["User-Agent"]?.takeIf { it.isNotBlank() } ?: "Freedesk-TV/1.0.0"
        val defaultProperties = normalizedDefaults.filterKeys { !it.equals("User-Agent", ignoreCase = true) }
        val client = playbackClient(rootUrl)
        return OkHttpDataSource.Factory(client)
            .setUserAgent(defaultUserAgent)
            .setDefaultRequestProperties(defaultProperties)
    }
}
