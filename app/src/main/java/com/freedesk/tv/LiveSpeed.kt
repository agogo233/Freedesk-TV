package com.freedesk.tv

import android.os.Bundle
import android.os.SystemClock
import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.ParserException
import androidx.media3.exoplayer.hls.playlist.HlsMediaPlaylist
import androidx.media3.exoplayer.hls.playlist.HlsMultivariantPlaylist
import androidx.media3.exoplayer.hls.playlist.HlsPlaylistParser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.*
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** A bounded transport sample, not a decoding check or a prediction of sustained bandwidth. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal object LiveSpeed {
    const val SAMPLE_BYTES = 256 * 1024
    const val TOTAL_BYTES = 320 * 1024
    private val http = HostHttp.catalog.newBuilder().connectTimeout(2, TimeUnit.SECONDS)
        .readTimeout(2, TimeUnit.SECONDS).callTimeout(5, TimeUnit.SECONDS).build()
    data class Sample(val firstByteMs: Long, val transferMs: Long, val bytes: Int, val segment: Boolean,
        val declaredHeight: Int = 0) {
        val kibPerSecond: Long get() = bytes.toLong() * 1000 / (1024 * transferMs.coerceAtLeast(1))
    }
    data class Result(val sample: Sample? = null, val message: String = "") {
        fun writeTo(bundle: Bundle) {
            bundle.putString("probeMessage", message)
            sample?.let {
                bundle.putLong("firstByte", it.firstByteMs)
                bundle.putLong("transfer", it.transferMs)
                bundle.putInt("bytes", it.bytes)
                bundle.putBoolean("segment", it.segment)
                bundle.putInt("height", it.declaredHeight)
            }
        }

        companion object {
            fun fromBundle(bundle: Bundle): Result? {
                val message = bundle.getString("probeMessage") ?: return null
                if (!bundle.containsKey("bytes")) return Result(message = message)
                val size = bundle.getInt("bytes")
                val firstByte = bundle.getLong("firstByte")
                val transfer = bundle.getLong("transfer")
                val height = bundle.getInt("height")
                if (size !in 1..SAMPLE_BYTES || firstByte !in 0..5_000 || transfer !in 1..5_000 || height < 0) return null
                return Result(Sample(firstByte, transfer, size, bundle.getBoolean("segment"), height))
            }
        }
    }
    private data class Response(val code: Int, val url: String, val headers: Map<String, String>,
        val location: String?, val body: ByteArray, val firstByte: Long, val transfer: Long)

    suspend fun measure(url: String, headers: Map<String, String> = emptyMap(), timeoutMs: Long = 3_500L): Result =
        withTimeoutOrNull(timeoutMs.coerceIn(1_500L, 5_000L)) {
            try { withContext(Dispatchers.IO) { Result(sample(url, headers)) } }
            catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
            catch (failure: IllegalArgumentException) { Result(message = "地址或重定向不受支持") }
            catch (failure: ParserException) { Result(message = "无法读取 HLS 播放列表") }
            catch (failure: IOException) { Result(message = failure.message?.takeIf { it.startsWith("HTTP ") } ?: "连接失败或读取超时") }
            catch (failure: IllegalStateException) { Result(message = "播放列表没有可测速的媒体地址") }
        } ?: Result(message = "超过${timeoutMs / 1000.0}秒，已停止")

    private suspend fun sample(url: String, headers: Map<String, String>): Sample {
        var current = CatalogParser.httpUrl(url)
        var forwarded = headers
        var segment: HlsMediaPlaylist.SegmentBase? = null
        var budget = TOTAL_BYTES
        var declaredHeight = 0
        repeat(4) { depth ->
            val rangeLength = segment?.byteRangeLength?.takeIf { it != C.LENGTH_UNSET.toLong() }
            val limit = minOf(SAMPLE_BYTES, budget, rangeLength?.coerceIn(0, SAMPLE_BYTES.toLong())?.toInt() ?: SAMPLE_BYTES)
            require(limit > 0) { "response budget used" }
            val rangeStart = segment?.byteRangeOffset?.takeIf { rangeLength != null || it > 0 }
            val response = response(current, forwarded, limit, rangeStart)
            budget -= response.body.size
            require(response.body.isNotEmpty()) { "empty" }
            val text = response.body.decodeToString(endIndex = minOf(1024, response.body.size)).removePrefix("\uFEFF").trimStart()
            if (!text.startsWith("#EXTM3U")) {
                // HTML error pages can also have status 200; they are not media samples.
                require(!CatalogParser.isWebPage(text)) { "web page" }
                return Sample(response.firstByte, response.transfer, response.body.size, segment != null, declaredHeight)
            }
            require(segment == null && depth < 3 && response.body.size < limit) { "playlist too large or deep" }
            val child = when (val playlist = HlsPlaylistParser().parse(Uri.parse(response.url), response.body.inputStream())) {
                is HlsMultivariantPlaylist -> {
                    val variant = playlist.variants.minByOrNull { it.format.peakBitrate.takeIf { rate -> rate > 0 } ?: Int.MAX_VALUE }
                        ?: error("无测速变体")
                    declaredHeight = variant.format.height.coerceAtLeast(0)
                    variant.url.toString()
                }
                is HlsMediaPlaylist -> {
                    val media = playlist.segments.lastOrNull { !it.hasGapTag }
                        ?: playlist.trailingParts.lastOrNull { !it.hasGapTag && !it.isPreload }
                        ?: error("无可用分片")
                    segment = media
                    media.url
                }
                else -> error("无媒体地址")
            }
            val next = CatalogParser.httpUrl(child, response.url)
            forwarded = SourceHttpRedirects.scopedHeaders(response.url, next, response.headers, "GET", allowHttpsDowngrade = true)
            current = next
        }
        error("playlist depth")
    }

    private suspend fun response(url: String, headers: Map<String, String>, limit: Int, rangeStart: Long?): Response {
        var current = url; var forwarded = headers
        repeat(6) { hop ->
            val request = Request.Builder().url(current).header("User-Agent", "okhttp/4.12.0")
            forwarded.forEach { (name, value) -> request.header(name, value) }
            if (rangeStart != null) {
                require(rangeStart in 0..Long.MAX_VALUE - (limit - 1))
                request.header("Range", "bytes=$rangeStart-${rangeStart + (limit - 1)}")
                request.header("Accept-Encoding", "identity")
            }
            val result = read(request.build(), forwarded, limit, rangeStart)
            if (result.code !in listOf(301, 302, 303, 307, 308)) return result
            require(hop < 5)
            val next = SourceHttpRedirects.follow(result.url, result.location, result.code, forwarded, allowHttpsDowngrade = true)
            current = next.url; forwarded = next.headers
        }
        error("redirect depth")
    }

    private suspend fun read(request: Request, headers: Map<String, String>, limit: Int, rangeStart: Long?): Response = suspendCancellableCoroutine { continuation ->
        val started = SystemClock.elapsedRealtime(); val call = http.newCall(request)
        continuation.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) { if (continuation.isActive) continuation.resumeWithException(e) }
            override fun onResponse(call: Call, response: okhttp3.Response) {
                try { response.use {
                    val redirect = response.code in listOf(301, 302, 303, 307, 308)
                    if (!redirect && !response.isSuccessful) throw IOException("HTTP ${response.code}")
                    var firstByte = 0L; var finished = 0L
                    val output = java.io.ByteArrayOutputStream()
                    if (!redirect) {
                        if (rangeStart != null && (response.code != 206 ||
                                response.header("Content-Range")?.startsWith("bytes $rangeStart-") != true))
                            throw IOException("服务器未返回请求的媒体字节范围")
                        val stream = response.body?.byteStream() ?: throw IOException("empty")
                        val buffer = ByteArray(8192)
                        while (continuation.isActive && output.size() < limit) {
                            val count = stream.read(buffer, 0, minOf(buffer.size, limit - output.size()))
                            if (count < 0) break
                            if (count > 0) {
                                if (firstByte == 0L) firstByte = SystemClock.elapsedRealtime()
                                output.write(buffer, 0, count)
                                finished = SystemClock.elapsedRealtime()
                            }
                        }
                    }
                    if (continuation.isActive) continuation.resume(Response(response.code, request.url.toString(), headers,
                        response.header("Location"), output.toByteArray(), (firstByte - started).coerceAtLeast(0), (finished - firstByte).coerceAtLeast(1)))
                } } catch (e: Exception) { if (continuation.isActive) continuation.resumeWithException(e) }
            }
        })
    }
}
