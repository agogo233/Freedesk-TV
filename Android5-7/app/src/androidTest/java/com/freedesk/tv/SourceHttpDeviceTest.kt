package com.freedesk.tv

import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CopyOnWriteArrayList

class SourceHttpDeviceTest {
    @Test fun binaryRuntimeHeadersMatchClientProtocolRespectExplicitOverridesAndStripRedirectCredentials() = kotlinx.coroutines.runBlocking<Unit> {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val repository = CatalogRepository(context)
        Server { Response(body = "owned-redirect-runtime") }.use { other ->
            Server { request -> when (request.path) {
                "/redirect" -> Response(302, "${other.base}/runtime", "")
                else -> Response(body = if (request.headers["user-agent"] == "okhttp/4.12.0") "owned-binary-response" else "owned-other-response")
            } }.use { first ->
                val source = Source("owned-runtime-headers", "自有请求头验证", "csp_Owned", 3, spider = "${first.base}/runtime")
                assertEquals("owned-other-response", repository.fetchResponse(source.spider).text)
                assertEquals("Freedesk-TV/1.0.0", first.seen.last().headers["user-agent"])
                assertEquals("owned-binary-response", repository.fetchRuntime(source).text)
                assertEquals("*/*", first.seen.last().headers["accept"])
                val overridden = source.copy(headers = mapOf("user-agent" to "Owned-Explicit", "accept" to "application/owned"))
                repository.fetchRuntime(overridden)
                assertEquals("Owned-Explicit", first.seen.last().headers["user-agent"])
                assertEquals("application/owned", first.seen.last().headers["accept"])
                val js = source.copy(url = "${first.base}/owned.js", spider = "${first.base}/owned.js")
                repository.fetchRuntime(js)
                assertEquals("Freedesk-TV/1.0.0", first.seen.last().headers["user-agent"])
                repository.fetchRuntime(source.copy(spider = "${first.base}/redirect", headers = mapOf("Cookie" to "owned-secret", "Authorization" to "owned-auth")))
                val redirected = other.seen.single()
                assertEquals("okhttp/4.12.0", redirected.headers["user-agent"])
                assertFalse(redirected.headers.containsKey("cookie")); assertFalse(redirected.headers.containsKey("authorization"))
                File(context.filesDir, "runtime-download-headers.json").writeText(JSONObject().put("status", "passed")
                    .put("binaryDefaultApplied", true).put("explicitHeadersPreservedCaseInsensitively", true)
                    .put("ordinaryAndJsRequestsPreserved", true).put("redirectCredentialsStripped", true)
                    .put("thirdPartyCodeExecuted", false).put("generatedAtMs", System.currentTimeMillis()).toString(2))
            }
        }
    }
    private data class Request(val method: String, val path: String, val headers: Map<String, String>, val body: String)
    private data class Response(val code: Int = 200, val location: String = "", val body: String = "owned")
    private class Server(private val respond: (Request) -> Response) : AutoCloseable {
        private val socket = ServerSocket(0, 10, InetAddress.getByName("127.0.0.1"))
        val base = "http://127.0.0.1:${socket.localPort}"
        val seen = CopyOnWriteArrayList<Request>()
        private val worker = kotlin.concurrent.thread(isDaemon = true) {
            while (!socket.isClosed) try { socket.accept().use { client ->
                client.soTimeout = 5000
                val reader = client.getInputStream().bufferedReader()
                val first = reader.readLine().split(' ')
                val headers = generateSequence { reader.readLine()?.takeIf(String::isNotEmpty) }
                    .associate { it.substringBefore(':').lowercase() to it.substringAfter(':').trim() }
                val length = headers["content-length"]?.toInt() ?: 0
                require(length in 0..8192)
                val body = CharArray(length)
                for (index in body.indices) body[index] = reader.read().also { require(it >= 0) }.toChar()
                val request = Request(first[0], first[1], headers, String(body)); seen += request
                val response = respond(request)
                val location = if (response.location.isBlank()) "" else "Location: ${response.location}\r\n"
                val bytes = response.body.toByteArray()
                client.getOutputStream().apply {
                    write("HTTP/1.1 ${response.code} Owned\r\n${location}Content-Type: text/plain\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n".toByteArray())
                    write(bytes); flush()
                }
            } } catch (_: Exception) { }
        }
        override fun close() { socket.close(); worker.join(1000) }
    }

    @Test fun jsRedirectsPreserveSameOriginPostButDoNotRestoreCredentialsAfterCrossOrigin() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        var firstBase = ""
        Server { Response(302, "$firstBase/final", "") }.use { other ->
            Server { request -> when (request.path) {
                "/start" -> Response(307, "/same", "")
                "/same" -> Response(303, "${other.base}/cross", "")
                "/cross-post" -> Response(307, "${other.base}/forbidden", "")
                "/bad" -> Response(305, "${other.base}/forbidden", "")
                "/missing" -> Response(302, body = "")
                "/loop" -> Response(302, "/loop", "")
                else -> Response(body = "owned-final")
            } }.use { first ->
                firstBase = first.base
                val script = """
                    var opts = {method:'POST',body:'owned-private-body',cookie:'owned-cookie',headers:{'Authorization':'owned-auth','X-Api-Key':'owned-api-key','Content-Type':'text/plain','User-Agent':'Owned-JS'}};
                    function home() { var r=req('${first.base}/start',opts); return {list:[{vod_id:r.url,vod_name:r.content}]}; }
                    function search(key) { return req('${first.base}/'+key,opts); }
                """.trimIndent()
                val spider = JsSpider(script, "owned-redirects")
                try {
                    spider.init(context, "")
                    val row = JSONObject(spider.homeContent(false)).getJSONArray("list").getJSONObject(0)
                    assertEquals("owned-final", row.getString("vod_name"))
                    assertEquals("${first.base}/final", row.getString("vod_id"))
                    assertEquals("POST", first.seen[1].method)
                    assertEquals("owned-private-body", first.seen[1].body)
                    assertEquals("owned-cookie", first.seen[1].headers["cookie"])
                    for (request in listOf(other.seen.single(), first.seen.last())) {
                        assertEquals("GET", request.method); assertEquals("", request.body)
                        assertEquals("Owned-JS", request.headers["user-agent"])
                        for (header in listOf("cookie", "authorization", "x-api-key", "content-type")) assertFalse(request.headers.containsKey(header))
                    }
                    for (path in listOf("cross-post", "bad", "missing", "loop")) {
                        assertTrue("Must reject $path", runCatching { spider.searchContent(path, false) }.isFailure)
                    }
                    assertEquals(1, other.seen.size)
                    assertEquals(6, first.seen.count { it.path == "/loop" })
                    File(context.filesDir, "source-http-js-verification.json").writeText(JSONObject()
                        .put("status", "passed").put("generatedAtMs", System.currentTimeMillis())
                        .put("sameOriginPostBodyPreserved", true).put("crossOriginPostReplayRejected", true)
                        .put("credentialsNotRestoredOnReturn", true).put("unknownHeadersRemoved", true)
                        .put("unsupportedStatusMissingLocationAndLoopsRejected", true).toString(2))
                } finally { spider.destroy() }
            }
        }
    }

    @Test fun mediaRedirectsKeepRangeButStripPrivateHeadersAcrossOrigins() {
        var firstBase = ""
        Server { Response(302, "$firstBase/media", "") }.use { other ->
            Server { request -> when(request.path) {
                "/start" -> Response(302, "/media", "")
                "/cross" -> Response(302, "${other.base}/forbidden", "")
                "/error" -> Response(500)
                else -> Response(body = "owned-media")
            } }.use { first ->
                firstBase = first.base
                val headers = JSONObject().put("Cookie", "owned-cookie").put("Authorization", "owned-auth")
                    .put("X-Api-Key", "owned-api-key").put("User-Agent", "Owned-Media")
                val opened = MediaStream.open("${first.base}/start", headers, "bytes=2-")
                assertEquals("owned-media", opened.stream.use { it.readBytes().toString(Charsets.UTF_8) })
                assertEquals("bytes=2-", first.seen.last().headers["range"])
                assertEquals("owned-cookie", first.seen.last().headers["cookie"])
                assertEquals("owned-auth", first.seen.last().headers["authorization"])
                assertEquals("owned-media", MediaStream.open("${first.base}/cross", headers, "bytes=2-").stream.use { it.readBytes().toString(Charsets.UTF_8) })
                for (request in listOf(other.seen.single(), first.seen.last())) {
                    assertEquals("bytes=2-", request.headers["range"])
                    assertEquals("Owned-Media", request.headers["user-agent"])
                    for (header in listOf("cookie", "authorization", "x-api-key")) assertFalse(request.headers.containsKey(header))
                }
                assertTrue(runCatching { MediaStream.open("${first.base}/error", headers, null) }.isFailure)
                assertEquals("owned-media", MediaStream.open("${first.base}/media", headers, null).stream.use { it.readBytes().toString(Charsets.UTF_8) })
            }
        }
    }

    @Test fun continuouslyReadableMediaIsNotCutOffByFormerTwentyFiveSecondCallTimeout() {
        val server = ServerSocket(0, 2, InetAddress.getByName("127.0.0.1"))
        val worker = kotlin.concurrent.thread(isDaemon = true) {
            try { server.accept().use { client ->
                client.soTimeout = 5000
                val reader = client.getInputStream().bufferedReader()
                while (!reader.readLine().isNullOrEmpty()) { }
                client.getOutputStream().apply {
                    write("HTTP/1.1 200 OK\r\nContent-Type: application/octet-stream\r\nContent-Length: 28\r\nConnection: close\r\n\r\n".toByteArray())
                    repeat(28) { index -> if (index > 0) Thread.sleep(1000); write(index); flush() }
                }
            } } catch (_: Exception) { }
        }
        try {
            val start = SystemClock.elapsedRealtime()
            val body = MediaStream.open("http://127.0.0.1:${server.localPort}/owned", JSONObject(), null).stream.use { it.readBytes() }
            val elapsed = SystemClock.elapsedRealtime() - start
            assertArrayEquals(ByteArray(28) { it.toByte() }, body)
            assertTrue(elapsed >= 26_000)
            File(InstrumentationRegistry.getInstrumentation().targetContext.filesDir, "source-http-media-verification.json").writeText(JSONObject()
                .put("status", "passed").put("generatedAtMs", System.currentTimeMillis())
                .put("elapsedMs", elapsed).put("bytes", body.size).put("continuousReadPast25Seconds", true).toString(2))
        } finally { server.close(); worker.join(2000) }
    }
}
