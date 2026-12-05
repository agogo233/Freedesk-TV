package com.freedesk.tv

import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeout
import okhttp3.Authenticator
import okhttp3.Call
import okhttp3.Callback
import okhttp3.CookieJar
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okio.Buffer
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** Manual anonymous protocol observation; never reads the app's provider or account state. */
class YouTubeSuggestionsProtocolDeviceTest {
    @Test fun anonymousFixedQueryProtocolProbe() = runBlocking<Unit> {
        assumeTrue(InstrumentationRegistry.getArguments().getString("youtubeAnonymousSuggestionsProbe") == "true")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val client = OkHttpClient.Builder()
            .cookieJar(CookieJar.NO_COOKIES)
            .authenticator(Authenticator.NONE)
            .proxyAuthenticator(Authenticator.NONE)
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .callTimeout(5, TimeUnit.SECONDS)
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(5, TimeUnit.SECONDS)
            .build()
        val request = Request.Builder()
            .url("https://clients1.google.com/complete/search?client=youtube-lr&ds=yt&xhr=t&oe=utf-8&xssi=t&q=NASA&gl=us")
            .header("Accept-Encoding", "identity")
            .build()
        val call = client.newCall(request)
        val httpCode = AtomicInteger(0)
        val bytes = AtomicInteger(0)
        val started = SystemClock.elapsedRealtime()
        var report = JSONObject()
            .put("status", "observed")
            .put("outcome", "not_completed")
            .put("echoMatched", JSONObject.NULL)
            .put("shape", "not_observed")
            .put("count", 0)
            .put("examples", JSONArray())
            .put("bodyLimitReached", false)
            .put("protocolUsable", JSONObject.NULL)
        try {
            report = withTimeout(5_000) {
                suspendCancellableCoroutine { continuation ->
                    continuation.invokeOnCancellation { call.cancel() }
                    call.enqueue(object : Callback {
                        override fun onFailure(call: Call, e: IOException) {
                            if (continuation.isActive) continuation.resumeWithException(e)
                        }

                        override fun onResponse(call: Call, response: Response) {
                            try {
                                response.use {
                                    httpCode.set(response.code)
                                    val buffer = Buffer()
                                    val source = response.body?.source()
                                    while (continuation.isActive && buffer.size < BODY_LIMIT_BYTES) {
                                        val read = source?.read(buffer, BODY_LIMIT_BYTES - buffer.size) ?: -1L
                                        if (read == -1L) break
                                        bytes.set(buffer.size.toInt())
                                    }
                                    val observed = inspectResponse(response.isSuccessful, buffer)
                                    if (continuation.isActive) continuation.resume(observed)
                                }
                            } catch (e: Exception) {
                                if (continuation.isActive) continuation.resumeWithException(e)
                            }
                        }
                    })
                }
            }
        } catch (e: TimeoutCancellationException) {
            report.put("outcome", "timeout").put("exception", e.javaClass.simpleName)
        } catch (e: CancellationException) {
            report.put("outcome", "cancelled").put("exception", e.javaClass.simpleName)
            throw e
        } catch (e: Exception) {
            report.put("outcome", "network_failure").put("exception", e.javaClass.simpleName)
        } finally {
            call.cancel()
            client.dispatcher.cancelAll()
            client.connectionPool.evictAll()
            client.dispatcher.executorService.shutdownNow()
            report.put("httpCode", httpCode.get().takeIf { it != 0 } ?: JSONObject.NULL)
                .put("bytes", bytes.get())
                .put("durationMs", SystemClock.elapsedRealtime() - started)
            File(context.filesDir, "youtube-suggestions-anonymous-740.json").writeText(report.toString(2))
        }
    }

    private fun inspectResponse(successful: Boolean, buffer: Buffer): JSONObject {
        val limitReached = buffer.size >= BODY_LIMIT_BYTES
        val report = JSONObject()
            .put("status", "observed")
            .put("outcome", if (limitReached) "body_limit_reached" else "http_response")
            .put("echoMatched", JSONObject.NULL)
            .put("shape", if (limitReached) "not_parsed_at_limit" else "not_json_array")
            .put("count", 0)
            .put("examples", JSONArray())
            .put("bodyLimitReached", limitReached)
            .put("protocolUsable", JSONObject.NULL)
        if (limitReached) return report
        val payload = buffer.readUtf8().removePrefix(")]}'\n")
        val array = try { JSONArray(payload) } catch (e: JSONException) {
            return report.put("outcome", "invalid_response").put("exception", e.javaClass.simpleName)
                .put("protocolUsable", false)
        }
        val echoedQuery = array.opt(0) as? String
        val rows = array.optJSONArray(1)
        val echoMatched = echoedQuery == "NASA"
        val examples = JSONArray()
        var count = 0
        var exampleCharactersLeft = 200
        if (rows != null) repeat(rows.length()) { index ->
            val text = (rows.optJSONArray(index)?.opt(0) as? String)?.trim().orEmpty()
            if (text.isNotBlank()) {
                count++
                if (examples.length() < 6 && exampleCharactersLeft > 0 && !text.contains("://") && !text.startsWith("//")) {
                    val example = text.filterNot { it.isISOControl() }.take(exampleCharactersLeft)
                    if (example.isNotBlank()) {
                        examples.put(example)
                        exampleCharactersLeft -= example.length
                    }
                }
            }
        }
        return report.put("echoMatched", echoMatched)
            .put("shape", if (echoedQuery != null && rows != null) "query_and_suggestion_arrays" else "other_json_array")
            .put("count", count)
            .put("examples", examples)
            .put("protocolUsable", successful && echoMatched && rows != null && count > 0)
    }

    private companion object {
        const val BODY_LIMIT_BYTES = 16L * 1024
    }
}
