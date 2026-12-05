package com.github.catvod.crawler

import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeout
import okhttp3.*
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import java.net.URI
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** Shared host transport, with no application database, playback or UI dependency. */
internal object CatVodHttp {
    private val client = Spider.client().newBuilder().followRedirects(false).followSslRedirects(false).build()
    private val publicHeaders = setOf("user-agent", "accept", "accept-language", "accept-encoding", "referer", "origin", "range", "cache-control")
    private val bodyHeaders = setOf("content-type", "content-length", "transfer-encoding", "content-encoding")
    private const val LIMIT = 256 * 1024

    fun httpUrl(value: String, base: String = ""): String {
        val uri = if (base.isBlank()) URI(value.trim()) else URI(base).resolve(value.trim())
        require(uri.scheme in setOf("http", "https") && !uri.rawAuthority.isNullOrBlank() && '@' !in uri.rawAuthority && uri.userInfo == null) { "仅支持不含内嵌凭证的 HTTP / HTTPS 地址" }
        val normalized = if (uri.host.isNullOrBlank()) uri.toString().toHttpUrlOrNull()?.toUri() else uri
        require(normalized != null && !normalized.host.isNullOrBlank()) { "HTTP / HTTPS 域名无效" }
        return normalized.toASCIIString()
    }

    private fun sameOrigin(left: String, right: String): Boolean {
        val a = URI(left); val b = URI(right)
        fun port(uri: URI) = if (uri.port >= 0) uri.port else if (uri.scheme == "https") 443 else 80
        return a.scheme.equals(b.scheme, true) && a.host.equals(b.host, true) && port(a) == port(b)
    }

    private data class Hop(val code: Int, val url: String, val location: String?, val bytes: ByteArray)
    private suspend fun read(request: Request): Hop = suspendCancellableCoroutine { continuation ->
        val call = client.newCall(request)
        continuation.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, failure: java.io.IOException) {
                if (continuation.isActive) continuation.resumeWithException(failure)
            }
            override fun onResponse(call: Call, response: Response) {
                try { response.use {
                    if (!continuation.isActive) return
                    val bytes = if (response.code in 300..399) byteArrayOf() else {
                        require(response.isSuccessful) { "接口返回 HTTP ${response.code}" }
                        val body = response.body ?: error("接口返回空响应")
                        require(body.contentLength() <= LIMIT) { "响应体过大" }
                        body.byteStream().use { input ->
                            val output = java.io.ByteArrayOutputStream()
                            val buffer = ByteArray(8192)
                            while (true) {
                                val count = input.read(buffer)
                                if (count < 0) break
                                require(output.size() + count <= LIMIT) { "响应体过大" }
                                output.write(buffer, 0, count)
                            }
                            output.toByteArray()
                        }
                    }
                    if (continuation.isActive) continuation.resume(Hop(response.code, response.request.url.toString(), response.header("Location"), bytes))
                } } catch (failure: Exception) {
                    if (continuation.isActive) continuation.resumeWithException(failure)
                }
            }
        })
    }

    suspend fun fetch(url: String, headers: Map<String, String>, form: Map<String, String>?, rawBody: String?): String = withTimeout(25_000) {
        require(form == null || rawBody == null)
        var current = httpUrl(url)
        var forwarded = headers.toMap()
        var body = form?.entries?.joinToString("&") { (key, value) ->
            java.net.URLEncoder.encode(key, "UTF-8") + "=" + java.net.URLEncoder.encode(value, "UTF-8")
        }?.toByteArray(Charsets.UTF_8)?.toRequestBody("application/x-www-form-urlencoded; charset=UTF-8".toMediaType())
            ?: rawBody?.toByteArray(Charsets.UTF_8)?.toRequestBody((headers.entries.firstOrNull { it.key.equals("Content-Type", true) }?.value ?: "application/octet-stream").toMediaType())
        for (hop in 0..5) {
            val request = Request.Builder().url(current).header("User-Agent", "Freedesk-TV/1.0.0")
                .header("Accept", "application/json, application/xml, text/plain, */*")
            forwarded.forEach { (key, value) -> request.header(key, value) }
            body?.let { request.post(it) }
            val result = read(request.build())
            if (result.code !in 300..399) return@withTimeout result.bytes.toString(Charsets.UTF_8).removePrefix("\uFEFF")
            require(hop < 5 && result.code in setOf(301, 302, 303, 307, 308)) { "重定向次数或状态无效" }
            val next = httpUrl(requireNotNull(result.location), result.url)
            require(!(URI(result.url).scheme == "https" && URI(next).scheme == "http")) { "拒绝 HTTPS 降级重定向" }
            val wasPost = body != null
            if (result.code in setOf(301, 302, 303)) body = null
            val same = sameOrigin(result.url, next)
            require(same || body == null) { "拒绝向其他来源重发 POST 内容" }
            forwarded = forwarded.filterKeys { (same || it.lowercase() in publicHeaders) && (!wasPost || body != null || it.lowercase() !in bodyHeaders) }
            current = next
        }
        error("重定向次数过多")
    }
}
