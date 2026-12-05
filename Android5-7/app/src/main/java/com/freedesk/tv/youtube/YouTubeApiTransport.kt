package com.freedesk.tv.youtube

import com.freedesk.tv.readBytesBounded
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.json.JSONObject
import java.io.IOException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** Network boundary for the YouTube catalog. Production uses only the official HTTPS API client. */
internal fun interface YouTubePageLoader {
    suspend fun load(url: HttpUrl, section: String): YouTubePage
}

internal class OkHttpYouTubePageLoader(private val client: OkHttpClient) : YouTubePageLoader {
    override suspend fun load(url: HttpUrl, section: String): YouTubePage {
        val call = client.newCall(Request.Builder().url(url).get().build())
        return suspendCancellableCoroutine { continuation ->
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (!continuation.isCancelled) continuation.resumeWithException(IOException("无法连接 YouTube 数据服务，请检查网络后重试"))
                }

                override fun onResponse(call: Call, response: Response) {
                    val result = runCatching {
                        response.use {
                            val body = it.body ?: error("YouTube 返回空响应")
                            val bytes = body.byteStream().use { stream -> stream.readBytesBounded(1024 * 1024) }
                            val json = runCatching { JSONObject(String(bytes, Charsets.UTF_8)) }
                                .getOrElse { throw IOException("YouTube 返回无法识别的响应") }
                            if (!it.isSuccessful) {
                                val reason = json.optJSONObject("error")?.optJSONArray("errors")
                                    ?.optJSONObject(0)?.optString("reason").orEmpty()
                                throw IOException(youtubeApiError(it.code, reason))
                            }
                            parseYouTubePage(json, section)
                        }
                    }
                    if (!continuation.isCancelled) result.fold(continuation::resume, continuation::resumeWithException)
                }
            })
        }
    }
}
