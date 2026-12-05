package com.freedesk.tv

import android.content.Context
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.*
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

internal data class MusicOnlineResponse(val code: Int, val bytes: ByteArray = byteArrayOf(), val location: String? = null)

/** Isolated metadata transport: no library credentials, cookies, or automatic redirects. */
internal object MusicOnlineHttp {
    const val AGENT = "Freedesk-TV/1.0.0 (https://github.com/cwe88108/Freedesk-TV)"
    private val client = OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
        .connectTimeout(8, TimeUnit.SECONDS).readTimeout(8, TimeUnit.SECONDS).callTimeout(12, TimeUnit.SECONDS).build()
    suspend fun read(context: Context, url: HttpUrl, limit: Int, retryKey: String, backoffOn503: Boolean = false): MusicOnlineResponse {
        val settings = context.getSharedPreferences("music-online", Context.MODE_PRIVATE)
        val until = settings.getLong(retryKey, 0)
        require(System.currentTimeMillis() >= until) { "服务退避中，请在 ${(until - System.currentTimeMillis()).coerceAtLeast(0) / 1000 + 1} 秒后重试" }
        return suspendCancellableCoroutine { continuation ->
            val call = client.newCall(Request.Builder().url(url).header("User-Agent", AGENT).build())
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) { if (continuation.isActive) continuation.resumeWithException(IOException("在线资源服务连接失败，请重试")) }
                override fun onResponse(call: Call, response: Response) {
                    try { response.use {
                        if (!continuation.isActive) return
                        if (it.code == 429 || it.code == 503 && (backoffOn503 || it.header("Retry-After") != null)) {
                            val retry = MusicLyricsOnline.retryAt(it.header("Retry-After"), System.currentTimeMillis())
                            check(settings.edit().putLong(retryKey, retry).commit())
                            throw IOException("在线资源服务限流，请稍后重试")
                        }
                        val data = when {
                            it.code in 300..399 || it.code == 404 -> MusicOnlineResponse(it.code, location = it.header("Location"))
                            it.isSuccessful -> MusicOnlineResponse(it.code, (it.body ?: error("服务返回空响应")).byteStream().use { input -> input.readBytesBounded(limit) })
                            else -> throw IOException("在线资源请求失败（HTTP ${it.code}）")
                        }
                        if (continuation.isActive) continuation.resume(data)
                    } } catch (failure: Exception) { if (continuation.isActive) continuation.resumeWithException(failure) }
                }
            })
        }
    }
}
