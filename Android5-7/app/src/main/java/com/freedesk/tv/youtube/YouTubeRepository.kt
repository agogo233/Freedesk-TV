package com.freedesk.tv.youtube

import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import java.io.IOException
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume

internal const val YOUTUBE_API_PROBE_URL = "https://www.googleapis.com/youtube/v3/videos?part=id&id=M7lc1UVf-VE"
private val youtubeApiBase = "https://www.googleapis.com/youtube/v3/".toHttpUrl()
private val youtubeProcessPageCache = YouTubePageCache()

internal enum class YouTubeConnectionPhase { REQUEST, DNS, TCP, TLS, HTTP }

/** Tracks only the connection phase; never retains host addresses, request URLs, or response data. */
internal class YouTubeConnectionTrace : EventListener() {
    @Volatile var phase = YouTubeConnectionPhase.REQUEST
        private set

    override fun dnsStart(call: Call, domainName: String) { phase = YouTubeConnectionPhase.DNS }
    override fun dnsEnd(call: Call, domainName: String, inetAddressList: List<java.net.InetAddress>) { phase = YouTubeConnectionPhase.TCP }
    override fun connectStart(call: Call, inetSocketAddress: InetSocketAddress, proxy: Proxy) { phase = YouTubeConnectionPhase.TCP }
    override fun secureConnectStart(call: Call) { phase = YouTubeConnectionPhase.TLS }
    override fun secureConnectEnd(call: Call, handshake: Handshake?) { phase = YouTubeConnectionPhase.HTTP }
    override fun connectEnd(call: Call, inetSocketAddress: InetSocketAddress, proxy: Proxy, protocol: Protocol?) { phase = YouTubeConnectionPhase.HTTP }
    override fun responseHeadersStart(call: Call) { phase = YouTubeConnectionPhase.HTTP }
}

internal fun youtubeConnectionFailureReason(error: IOException, phase: YouTubeConnectionPhase): String = when {
    error is UnknownHostException -> "域名解析失败"
    error is SSLException -> "TLS 握手失败"
    error is ConnectException -> "TCP 建连失败"
    error is SocketTimeoutException || error is InterruptedIOException -> when (phase) {
        YouTubeConnectionPhase.DNS -> "域名解析超时"
        YouTubeConnectionPhase.TCP -> "TCP 建连超时"
        YouTubeConnectionPhase.TLS -> "TLS 握手超时"
        YouTubeConnectionPhase.HTTP -> "等待 HTTP 响应超时"
        YouTubeConnectionPhase.REQUEST -> "请求超时"
    }
    else -> "连接失败（${when (phase) {
        YouTubeConnectionPhase.REQUEST -> "请求"
        YouTubeConnectionPhase.DNS -> "域名解析"
        YouTubeConnectionPhase.TCP -> "TCP 建连"
        YouTubeConnectionPhase.TLS -> "TLS 握手"
        YouTubeConnectionPhase.HTTP -> "HTTP 响应"
    }}阶段）"
}

internal fun youtubeApiError(code: Int, reason: String): String = when {
    reason in setOf("quotaExceeded", "dailyLimitExceeded", "rateLimitExceeded") || code == 429 -> "YouTube 配额或请求频率已达上限，请稍后重试"
    reason in setOf("keyInvalid", "accessNotConfigured", "ipRefererBlocked", "API_KEY_INVALID") || code in setOf(401, 403) -> "YouTube API 配置无效、未启用或受限，请检查模块设置"
    code == 404 -> "该频道、播放列表或视频不存在，或未公开"
    else -> "YouTube 请求失败（HTTP $code），请重试"
}

/** Builds only official Data API requests; kept pure so endpoint and paging rules can be tested offline. */
internal fun youtubeApiUrl(apiKey: String, section: String, query: String = "", token: String = "", owner: String = "",
    apiBase: HttpUrl = youtubeApiBase): HttpUrl {
    require(apiKey.matches(Regex("[A-Za-z0-9_-]{20,200}"))) { "请在 YouTube 设置中录入有效的 Data API 密钥" }
    require(section in setOf("search", "videos", "channel", "playlists", "playlistItems"))
    require(query.length <= 200 && token.length <= 1024)
    val endpoint = if (section == "channel") "search" else section
    val url = apiBase.newBuilder().addPathSegment(endpoint)
        .addQueryParameter("part", "snippet").addQueryParameter("maxResults", "20").addQueryParameter("key", apiKey)
    when (section) {
        "search" -> url.addQueryParameter("q", query).addQueryParameter("type", "video,channel,playlist")
        "videos" -> url.addQueryParameter("chart", "mostPopular").addQueryParameter("regionCode", "US")
        "channel" -> { require(owner.matches(Regex("UC[A-Za-z0-9_-]{22}"))); url.addQueryParameter("channelId", owner).addQueryParameter("type", "video").addQueryParameter("order", "date") }
        "playlists" -> { require(owner.matches(Regex("UC[A-Za-z0-9_-]{22}"))); url.addQueryParameter("channelId", owner) }
        "playlistItems" -> { require(owner.matches(Regex("[A-Za-z0-9_-]{10,100}"))); url.addQueryParameter("playlistId", owner) }
    }
    if (token.isNotBlank()) url.addQueryParameter("pageToken", token)
    return url.build()
}

/** Module boundary used by the screen; tests can supply an offline catalog without changing host code. */
internal interface YouTubeCatalog {
    suspend fun page(apiKey: String, section: String, query: String = "", token: String = "", owner: String = ""): YouTubePage
}

/** Only official metadata endpoints. This module never hands a YouTube stream URL to Media3. */
internal class YouTubeRepository(
    private val client: OkHttpClient = defaultClient,
    private val apiBase: HttpUrl = youtubeApiBase,
    private val cache: YouTubePageCache = youtubeProcessPageCache,
    private val pageLoader: YouTubePageLoader = OkHttpYouTubePageLoader(client),
) : YouTubeCatalog {
    companion object {
        private val defaultClient = OkHttpClient.Builder().connectTimeout(12, TimeUnit.SECONDS).readTimeout(15, TimeUnit.SECONDS)
            .callTimeout(20, TimeUnit.SECONDS).followRedirects(false).followSslRedirects(false).build()
    }

    /** No credentials, response bodies or user URLs enter the diagnostic result. */
    suspend fun checkPlayerConnection(): String = coroutineScope {
        val dataApi = async { checkEndpoint("Data API", YOUTUBE_API_PROBE_URL, keylessApiProbe = true) }
        val player = async { checkEndpoint("IFrame", "https://www.youtube.com/iframe_api") }
        "${dataApi.await()}；${player.await()}"
    }

    private suspend fun checkEndpoint(label: String, url: String, keylessApiProbe: Boolean = false): String = suspendCancellableCoroutine { continuation ->
        val trace = YouTubeConnectionTrace()
        val probeClient = client.newBuilder().eventListener(trace).build()
        val call = probeClient.newCall(Request.Builder().url(url).get().build())
        continuation.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                val reason = youtubeConnectionFailureReason(e, trace.phase)
                if (!continuation.isCancelled) continuation.resume("$label：$reason")
            }
            override fun onResponse(call: Call, response: Response) {
                val status = response.use {
                    "$label：HTTPS 可达（HTTP ${it.code}${if (keylessApiProbe) "，无密钥探测，授权未验证" else "，网页加载与播放器就绪未验证"}）"
                }
                if (!continuation.isCancelled) continuation.resume(status)
            }
        })
    }

    override suspend fun page(apiKey: String, section: String, query: String, token: String, owner: String): YouTubePage {
        val cacheKey = YouTubePageCacheKey.create(apiKey, section, query, token, owner)
        cache.get(cacheKey)?.let { return it }
        val url = youtubeApiUrl(apiKey, section, query, token, owner, apiBase)
        val page = pageLoader.load(url, section)
        cache.put(cacheKey, page)
        return page
    }
}

