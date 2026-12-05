@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
package com.freedesk.tv.youtube

import android.net.Uri
import android.os.SystemClock
import androidx.media3.common.C
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import java.io.IOException

internal fun youtubeLiveSequence(headers: Map<String, List<String>>): Long? = headers.entries
    .firstOrNull { it.key.equals("X-Sequence-Num", true) }?.value?.firstOrNull()?.toLongOrNull()?.takeIf { it in 0..1_000_000_000 }

internal fun youtubeLiveSequenceUrl(origin: HttpUrl, sequence: Long): HttpUrl {
    require(sequence in 0..1_000_000_000 && origin.scheme == "https" && origin.port == 443 &&
        origin.username.isEmpty() && origin.password.isEmpty() &&
        (origin.host == "googlevideo.com" || origin.host.endsWith(".googlevideo.com")) &&
        (origin.encodedPath == "/videoplayback" || origin.encodedPath.startsWith("/videoplayback/")))
    return origin.newBuilder().setQueryParameter("sq", sequence.toString()).build()
}

/** A Google live fMP4 response is one numbered fragment, not the end of the broadcast. */
internal class YouTubeLiveDataSource(http: OkHttpClient) : BaseDataSource(true) {
    private val upstream = OkHttpDataSource.Factory(http).setUserAgent(YouTubeTvProvider.TV_AGENT)
        .setDefaultRequestProperties(mapOf("Origin" to "https://www.youtube.com", "Referer" to "https://www.youtube.com/tv")).createDataSource()
    private var spec: DataSpec? = null
    private var next: Long? = null
    private var started = false
    @Volatile private var closed = true

    override fun open(dataSpec: DataSpec): Long {
        if (dataSpec.position != 0L) throw IOException("直播流已中断，请重新解析")
        val origin = dataSpec.uri.toString().toHttpUrl()
        youtubeLiveSequenceUrl(origin, 0) // Validate the original host/path without changing its signature.
        spec = dataSpec; next = null; closed = false
        transferInitializing(dataSpec)
        try {
            upstream.open(dataSpec.buildUpon().setLength(C.LENGTH_UNSET.toLong()).build())
            next = youtubeLiveSequence(upstream.responseHeaders)?.plus(1)
            started = true; transferStarted(dataSpec)
            return C.LENGTH_UNSET.toLong()
        } catch (failure: Exception) { close(); throw failure }
    }

    private fun advance(sequence: Long) {
        val original = requireNotNull(spec)
        val target = youtubeLiveSequenceUrl(original.uri.toString().toHttpUrl(), sequence)
        val deadline = SystemClock.elapsedRealtime() + 30_000
        while (!closed && !Thread.currentThread().isInterrupted) {
            upstream.close()
            try {
                upstream.open(original.buildUpon().setUri(target.toString()).setPosition(0).setLength(C.LENGTH_UNSET.toLong()).build())
                if (upstream.responseCode != 204) {
                    val actual = youtubeLiveSequence(upstream.responseHeaders)
                    if (actual != null && actual != sequence) throw IOException("直播分段序号不连续，请重新解析")
                    next = sequence + 1
                    return
                }
            } catch (failure: HttpDataSource.InvalidResponseCodeException) {
                if (failure.responseCode !in listOf(404, 425, 503)) throw failure
            }
            if (SystemClock.elapsedRealtime() >= deadline) throw IOException("直播下一分段暂不可用，请重新解析")
            try { Thread.sleep(500) } catch (failure: InterruptedException) { Thread.currentThread().interrupt(); throw IOException("直播读取已取消", failure) }
        }
        throw IOException("直播读取已取消")
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        while (!closed) {
            val count = upstream.read(buffer, offset, length)
            if (count != C.RESULT_END_OF_INPUT) { if (count > 0) bytesTransferred(count); return count }
            val sequence = next ?: return C.RESULT_END_OF_INPUT
            advance(sequence)
        }
        return C.RESULT_END_OF_INPUT
    }

    override fun getUri(): Uri? = spec?.uri
    override fun getResponseHeaders(): Map<String, List<String>> = upstream.responseHeaders
    override fun close() {
        closed = true
        try { upstream.close() } finally { if (started) { started = false; transferEnded() }; spec = null; next = null }
    }
}

internal fun youtubeLiveSourceFactory(http: OkHttpClient) = DataSource.Factory { YouTubeLiveDataSource(http) }
