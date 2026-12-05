package com.freedesk.tv.youtube

import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Authenticator
import okhttp3.Call
import okhttp3.Callback
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONTokener
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

internal const val YOUTUBE_SUGGESTIONS_MAX_BYTES = 16 * 1024
private const val suggestionPrefix = ")]}'\n"

private fun validSuggestionQuery(value: String) = value.isNotEmpty() && value.length <= 200 && value.none(Char::isISOControl)

/** A fixed anonymous endpoint; no account, visitor, project key, or caller-supplied headers. */
internal fun youtubeSuggestionsRequest(query: String): Request {
    val input = query.trim()
    require(validSuggestionQuery(input))
    val url = HttpUrl.Builder().scheme("https").host("clients1.google.com").addPathSegments("complete/search")
        .addQueryParameter("client", "youtube-lr").addQueryParameter("ds", "yt").addQueryParameter("xhr", "t")
        .addQueryParameter("oe", "utf-8").addQueryParameter("xssi", "t").addQueryParameter("q", input).build()
    return Request.Builder().url(url).get().build()
}

internal fun youtubeSuggestionsHttp(): OkHttpClient = OkHttpClient.Builder()
    .cookieJar(CookieJar.NO_COOKIES).authenticator(Authenticator.NONE).proxyAuthenticator(Authenticator.NONE)
    .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false).cache(null)
    .callTimeout(3, TimeUnit.SECONDS).connectTimeout(3, TimeUnit.SECONDS)
    .readTimeout(3, TimeUnit.SECONDS).writeTimeout(3, TimeUnit.SECONDS).build()

/** Only the fixed non-executing prefix is removed; never evaluate JSONP or script. */
internal fun parseYouTubeSuggestions(text: String, query: String): List<String> {
    val input = query.trim()
    if (!validSuggestionQuery(input) || text.toByteArray(Charsets.UTF_8).size > YOUTUBE_SUGGESTIONS_MAX_BYTES) return emptyList()
    return runCatching {
        val payload = if (text.startsWith(suggestionPrefix)) text.removePrefix(suggestionPrefix) else text
        val reader = JSONTokener(payload)
        val root = reader.nextValue() as? JSONArray ?: return emptyList()
        if (reader.nextClean() != '\u0000' || root.opt(0) != input) return emptyList()
        val rows = root.optJSONArray(1) ?: return emptyList()
        val found = linkedMapOf<String, String>()
        for (index in 0 until rows.length().coerceAtMost(50)) {
            val value = (rows.optJSONArray(index)?.opt(0) as? String)?.trim() ?: continue
            if (value.isBlank() || value.any(Char::isISOControl)) continue
            val bounded = value.take(200)
            found.putIfAbsent(bounded.lowercase(Locale.ROOT), bounded)
            if (found.size == 6) break
        }
        found.values.toList()
    }.getOrDefault(emptyList())
}

/** Call is supplied separately so local tests can prove cancellation without an external service. */
internal suspend fun loadYouTubeSuggestions(call: Call, query: String): List<String> = suspendCancellableCoroutine { continuation ->
    continuation.invokeOnCancellation { call.cancel() }
    val callback = object : Callback {
        override fun onFailure(call: Call, e: IOException) {
            if (continuation.isActive) continuation.resumeWithException(IOException("Online suggestions unavailable", e))
        }
        override fun onResponse(call: Call, response: Response) {
            val result = runCatching { response.use {
                if (!it.isSuccessful) throw IOException("Suggestions HTTP ${it.code}")
                val body = it.body ?: throw IOException("Empty suggestions response")
                if (body.contentLength() > YOUTUBE_SUGGESTIONS_MAX_BYTES) throw IOException("Suggestions response exceeds limit")
                val bytes = body.byteStream().use { stream ->
                    val output = ByteArrayOutputStream(); val buffer = ByteArray(1024)
                    while (true) {
                        val count = stream.read(buffer, 0, minOf(buffer.size, YOUTUBE_SUGGESTIONS_MAX_BYTES - output.size() + 1))
                        if (count < 0) break
                        if (output.size() + count > YOUTUBE_SUGGESTIONS_MAX_BYTES) throw IOException("Suggestions response exceeds limit")
                        output.write(buffer, 0, count)
                    }
                    output.toByteArray()
                }
                val text = Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString()
                parseYouTubeSuggestions(text, query)
            } }
            if (continuation.isActive) result.fold(continuation::resume, continuation::resumeWithException)
        }
    }
    try { call.enqueue(callback) }
    catch (failure: Exception) { if (continuation.isActive) continuation.resumeWithException(IOException("Online suggestions unavailable", failure)) }
}

/** Owned by the module; results stay only in the current input's Compose state. */
internal class YouTubeSuggestions : Closeable {
    private val http = youtubeSuggestionsHttp()
    private val closed = AtomicBoolean(false)
    suspend fun suggest(query: String): List<String> {
        check(!closed.get())
        return loadYouTubeSuggestions(http.newCall(youtubeSuggestionsRequest(query)), query)
    }
    fun cancelPending() { http.dispatcher.cancelAll() }
    override fun close() {
        closed.set(true); closeYouTubeHttp(http)
    }
}
