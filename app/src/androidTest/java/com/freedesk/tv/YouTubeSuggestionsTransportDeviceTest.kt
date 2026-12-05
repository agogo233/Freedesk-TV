package com.freedesk.tv

import androidx.test.platform.app.InstrumentationRegistry
import com.freedesk.tv.youtube.*
import kotlinx.coroutines.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.Proxy
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/** Loopback-only transport checks; no account or external suggestions service is used. */
class YouTubeSuggestionsTransportDeviceTest {
    // Exercise the production transport without adding an application network override.
    private val requestMethod by lazy {
        YouTubeTvProvider::class.java.getDeclaredMethod("requestWithClient",
            okhttp3.Request::class.java, okhttp3.OkHttpClient::class.java, kotlin.coroutines.Continuation::class.java)
            .apply { isAccessible = true }
    }

    private suspend fun request(provider: YouTubeTvProvider, http: okhttp3.OkHttpClient, port: Int): String =
        kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn { continuation ->
            requestMethod.invoke(provider, okhttp3.Request.Builder().url("http://127.0.0.1:$port/owned").build(), http, continuation)
        }

    @Test fun cachedPlaybackSelectionCancelsOlderLoopbackPreparation() = runBlocking<Unit> {
        val started = CountDownLatch(1)
        val closed = AtomicBoolean(false)
        val cachedKey = YouTubePrepareKey("ownedcache0", 720, false, 1)
        val previousFocus = cachedKey.copy(videoId = "ownedfocus0")
        OwnedSuggestionServer { socket ->
            socket.getOutputStream().apply {
                write("HTTP/1.1 200 OK\r\nContent-Length: 1024\r\nConnection: close\r\n\r\n{".toByteArray(Charsets.US_ASCII))
                flush()
            }
            started.countDown()
            try { closed.set(socket.getInputStream().read() == -1) }
            catch (_: java.net.SocketException) { closed.set(true) }
        }.use { server ->
            val provider = YouTubeTvProvider()
            val http = okhttp3.OkHttpClient.Builder().proxy(Proxy.NO_PROXY).build()
            val local = TvPlayback("http://127.0.0.1:${server.port}/video.mp4")
            var cachedResolves = 0
            val preparation = YouTubePlaybackPreparation(this) { key ->
                if (key == previousFocus) request(provider, http, server.port)
                else cachedResolves++
                local
            }
            try {
                assertSame(local, preparation.get(cachedKey))
                preparation.prefetch(previousFocus)
                assertTrue("The previous focus must already be waiting for its response body",
                    withContext(Dispatchers.IO) { started.await(1500, TimeUnit.MILLISECONDS) })
                val selectedAt = System.nanoTime()
                assertSame(local, preparation.get(cachedKey))
                assertEquals(1, cachedResolves)
                val retired = withTimeoutOrNull(1200) {
                    while (!closed.get() || http.dispatcher.runningCallsCount() != 0) delay(10)
                    true
                } == true
                val proof = JSONObject().put("oldRequestRetired", retired).put("socketClosed", closed.get())
                    .put("runningRequests", http.dispatcher.runningCallsCount()).put("wireRequests", server.requests.get())
                    .put("selectedResolves", cachedResolves).put("observationMs", (System.nanoTime() - selectedAt) / 1_000_000)
                File(InstrumentationRegistry.getInstrumentation().targetContext.filesDir, "owned-youtube-preparation-priority.json")
                    .writeText(proof.toString(2))
                assertTrue("Cached click must close the unrelated pending HTTP body", retired)
                assertEquals(1, server.requests.get())
                assertEquals(0, http.dispatcher.queuedCallsCount())
                assertNull(server.failure.get()?.javaClass?.simpleName)
            } finally {
                preparation.close()
                provider.close()
                http.dispatcher.executorService.shutdownNow()
                http.connectionPool.evictAll()
            }
        }
    }

    @Test fun cancellingTvCatalogClosesHeaderAndBodyWaitsAndReleasesDispatcher() = runBlocking<Unit> {
        val provider = YouTubeTvProvider()
        val http = okhttp3.OkHttpClient.Builder().proxy(Proxy.NO_PROXY).build()
        try {
            for (sendHeaders in listOf(false, true)) {
                val started = CountDownLatch(1)
                val closed = AtomicBoolean(false)
                OwnedSuggestionServer { socket ->
                    if (sendHeaders) socket.getOutputStream().apply {
                        write("HTTP/1.1 200 OK\r\nContent-Length: 1024\r\nConnection: close\r\n\r\n{".toByteArray(Charsets.US_ASCII))
                        flush()
                    }
                    started.countDown()
                    try { closed.set(socket.getInputStream().read() == -1) }
                    catch (_: java.net.SocketException) { closed.set(true) }
                }.use { server ->
                    val pending = async(Dispatchers.IO) { request(provider, http, server.port) }
                    assertTrue(withContext(Dispatchers.IO) { started.await(1500, TimeUnit.MILLISECONDS) })
                    assertFalse(pending.isCompleted)
                    withTimeout(1500) { pending.cancelAndJoin() }
                    withTimeout(1500) {
                        while (!closed.get() || http.dispatcher.runningCallsCount() != 0) delay(10)
                    }
                    assertTrue(pending.isCancelled)
                    assertEquals(0, http.dispatcher.queuedCallsCount())
                    assertEquals(1, server.requests.get())
                    assertNull(server.failure.get()?.javaClass?.simpleName)
                }
            }
            // The shared dispatcher remains usable after cancelling either response phase.
            OwnedSuggestionServer { socket -> socket.getOutputStream().apply {
                write("HTTP/1.1 200 OK\r\nContent-Length: 2\r\nConnection: close\r\n\r\n{}".toByteArray(Charsets.US_ASCII))
                flush()
            } }.use { server -> assertEquals("{}", withTimeout(4000) { request(provider, http, server.port) }) }
        } finally {
            provider.close()
            http.dispatcher.executorService.shutdownNow()
            http.connectionPool.evictAll()
        }
    }

    @Test fun cancellingSuggestionsClosesTheActualBlockedHttpCall() = runBlocking<Unit> {
        val responseStarted = CountDownLatch(1); val clientClosed = AtomicBoolean(false)
        OwnedSuggestionServer { socket ->
            socket.getOutputStream().apply {
                write("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: 1024\r\nConnection: close\r\n\r\n[".toByteArray(Charsets.US_ASCII)); flush()
            }
            responseStarted.countDown()
            try { clientClosed.set(socket.getInputStream().read() == -1) }
            catch (_: java.net.SocketException) { clientClosed.set(true) }
        }.use { server ->
            val http = youtubeSuggestionsHttp().newBuilder().proxy(Proxy.NO_PROXY).build()
            try {
                val call = http.newCall(okhttp3.Request.Builder().url("http://127.0.0.1:${server.port}/owned").build())
                val pending = async(Dispatchers.IO) { loadYouTubeSuggestions(call, "NASA") }
                assertTrue(withContext(Dispatchers.IO) { responseStarted.await(1500, TimeUnit.MILLISECONDS) })
                assertTrue(call.isExecuted()); assertFalse(pending.isCompleted)
                withTimeout(1500) { pending.cancelAndJoin() }
                assertTrue(call.isCanceled()); assertTrue(pending.isCancelled)
                withTimeout(1500) { while (!clientClosed.get()) delay(10) }
                assertNull(server.failure.get()?.javaClass?.simpleName)
            } finally { http.dispatcher.executorService.shutdownNow(); http.connectionPool.evictAll() }
        }
    }

    @Test fun suggestionsRejectOversizedChunkedBodiesAndDoNotFollowRedirects() = runBlocking<Unit> {
        OwnedSuggestionServer { socket -> socket.getOutputStream().apply {
            val body = ")]}'\n[\"NASA\",[[\"太空任务\"],[\"nasa live\"]]]".toByteArray(Charsets.UTF_8)
            write("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n".toByteArray(Charsets.US_ASCII)); write(body); flush()
        } }.use { server ->
            val http = youtubeSuggestionsHttp().newBuilder().proxy(Proxy.NO_PROXY).build()
            try {
                val call = http.newCall(okhttp3.Request.Builder().url("http://127.0.0.1:${server.port}/owned").build())
                assertEquals(listOf("太空任务", "nasa live"), withTimeout(4000) { loadYouTubeSuggestions(call, "NASA") })
                assertEquals(1, server.requests.get()); assertNull(server.failure.get()?.javaClass?.simpleName)
            } finally { http.dispatcher.executorService.shutdownNow(); http.connectionPool.evictAll() }
        }
        val oversized = ("[\"NASA\",[[\"must not be accepted\"]]]" + " ".repeat(YOUTUBE_SUGGESTIONS_MAX_BYTES)).toByteArray(Charsets.UTF_8)
        OwnedSuggestionServer { socket -> socket.getOutputStream().apply {
            write("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nTransfer-Encoding: chunked\r\nConnection: close\r\n\r\n".toByteArray(Charsets.US_ASCII))
            write((oversized.size.toString(16) + "\r\n").toByteArray(Charsets.US_ASCII)); write(oversized)
            write("\r\n0\r\n\r\n".toByteArray(Charsets.US_ASCII)); flush()
        } }.use { server ->
            val http = youtubeSuggestionsHttp().newBuilder().proxy(Proxy.NO_PROXY).build()
            try {
                val call = http.newCall(okhttp3.Request.Builder().url("http://127.0.0.1:${server.port}/owned").build())
                val result = runCatching { withTimeout(4000) { loadYouTubeSuggestions(call, "NASA") } }
                assertTrue("Oversized HTTP body must fail before accepting suggestions", result.exceptionOrNull() is IOException)
            } finally { http.dispatcher.executorService.shutdownNow(); http.connectionPool.evictAll() }
        }
        OwnedSuggestionServer { socket -> socket.getOutputStream().apply {
            val body = "[\"NASA\",[[\"must not be followed\"]]]".toByteArray(Charsets.UTF_8)
            write("HTTP/1.1 200 OK\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n".toByteArray(Charsets.US_ASCII)); write(body); flush()
        } }.use { redirected ->
            OwnedSuggestionServer { socket -> socket.getOutputStream().apply {
                write("HTTP/1.1 302 Found\r\nLocation: http://127.0.0.1:${redirected.port}/forbidden\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray(Charsets.US_ASCII)); flush()
            } }.use { origin ->
                val http = youtubeSuggestionsHttp().newBuilder().proxy(Proxy.NO_PROXY).build()
                try {
                    val call = http.newCall(okhttp3.Request.Builder().url("http://127.0.0.1:${origin.port}/owned").build())
                    val result = runCatching { withTimeout(4000) { loadYouTubeSuggestions(call, "NASA") } }
                    assertTrue(result.isFailure); assertEquals(1, origin.requests.get()); assertEquals(0, redirected.requests.get())
                } finally { http.dispatcher.executorService.shutdownNow(); http.connectionPool.evictAll() }
            }
        }
    }

    /** One bounded loopback connection; neither the test seam nor the server can reach an external host. */
    private class OwnedSuggestionServer(reply: (Socket) -> Unit) : Closeable {
        private val listener = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        @Volatile private var connection: Socket? = null
        val port get() = listener.localPort
        val requests = AtomicInteger()
        val failure = AtomicReference<Throwable?>()
        private val worker = thread(name = "owned-youtube-suggestions", isDaemon = true) {
            try {
                listener.accept().use { socket ->
                    connection = socket; socket.soTimeout = 2500
                    val input = socket.getInputStream().bufferedReader(Charsets.US_ASCII)
                    var complete = false
                    repeat(64) {
                        if (!complete) {
                            val line = input.readLine() ?: throw IOException("Owned request ended before headers")
                            require(line.length <= 4096)
                            if (line.isEmpty()) complete = true
                        }
                    }
                    require(complete); requests.incrementAndGet(); reply(socket)
                }
            } catch (error: Throwable) { if (!listener.isClosed) failure.set(error) }
        }
        override fun close() {
            listener.close(); connection?.close(); worker.join(1500)
        }
    }

}
