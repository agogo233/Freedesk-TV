package com.freedesk.tv

import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import org.json.JSONObject
import java.io.File
import kotlinx.coroutines.*
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class WebPublicHeadersDeviceTest {
    @Test fun gzipMainPageIsDecodedAndUnsupportedEncodingIsNotMislabelledAsHtml() = runBlocking<Unit> {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val output = java.io.ByteArrayOutputStream(); java.util.zip.GZIPOutputStream(output).use { it.write("<html><script>fetch('/video.mp4')</script></html>".toByteArray()) }
        OwnedMediaHttpServer { request -> if (request.path == "/gzip") OwnedMediaHttpServer.Reply(output.toByteArray(), headers = mapOf("Content-Type" to "text/html; charset=UTF-8", "Content-Encoding" to "gzip"))
            else OwnedMediaHttpServer.Reply("<html><script>fetch('/unsupported.mp4')</script></html>".toByteArray(), headers = mapOf("Content-Type" to "text/html", "Content-Encoding" to "br")) }.use { server ->
            val headers = mapOf("referer" to server.url + "/expected")
            val result = withTimeout(8000) { runInterruptible(Dispatchers.IO) { WebViewSniffer(context).sniff(server.url + "/gzip", "owned-header-gzip", headers = headers) } }
            assertEquals(server.url + "/video.mp4", result?.url)
            assertTrue(withTimeout(8000) { runInterruptible(Dispatchers.IO) { runCatching { WebViewSniffer(context).sniff(server.url + "/br", "owned-header-encoding", headers = headers) } } }.isFailure)
            File(context.filesDir, "web-public-header-encoding.json").writeText(JSONObject().put("status", "passed").put("gzipPageRecognized", true).put("unsupportedEncodingRejected", true).toString(2))
        }
    }
    @Test fun cancellingPendingHeaderGetReleasesTheSessionAndDoesNotApplyLateCookies() = runBlocking<Unit> {
        val context = InstrumentationRegistry.getInstrumentation().targetContext; val gate = CountDownLatch(1)
        OwnedMediaHttpServer { request -> if (request.path.startsWith("/slow")) {
            gate.await(6, TimeUnit.SECONDS); OwnedMediaHttpServer.Reply("late".toByteArray(), headers = mapOf("Set-Cookie" to "owned_late_private=secret; Path=/"))
        } else OwnedMediaHttpServer.Reply("<html><script>fetch('/video.mp4')</script></html>".toByteArray(), headers = mapOf("Content-Type" to "text/html")) }.use { server ->
            val headers = mapOf("referer" to server.url + "/expected", "accept" to "video/mp4")
            try {
                val pending = async(Dispatchers.IO) { runInterruptible { WebViewSniffer(context).sniff(server.url + "/slow", "owned-header-cancel", headers = headers) } }
                withTimeout(5000) { while (server.requests.none { it.path.startsWith("/slow") }) delay(40) }
                val at = android.os.SystemClock.elapsedRealtime(); withTimeout(2500) { pending.cancelAndJoin() }; val elapsed = android.os.SystemClock.elapsedRealtime() - at
                gate.countDown()
                val result = withTimeout(5000) { runInterruptible(Dispatchers.IO) { WebViewSniffer(context).sniff(server.url + "/page", "owned-header-next", headers = headers) } }
                assertNotNull(result); assertFalse(result!!.headers.keys.any { it.equals("cookie", true) }); assertTrue(server.requests.filter { it.path == "/page" }.all { it.headers["cookie"].isNullOrBlank() })
                File(context.filesDir, "web-public-header-cancel.json").writeText(JSONObject().put("status", "passed").put("cancelMs", elapsed).put("nextSessionCanResolve", true).put("lateCookieNotApplied", true).toString(2))
            } finally { gate.countDown() }
        }
    }
    @Test fun pageRedirectLoopIsBoundedAndUnsupportedPostIsNotSilentlySent() = runBlocking<Unit> {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        OwnedMediaHttpServer { request -> if (request.path.startsWith("/loop")) OwnedMediaHttpServer.Reply(byteArrayOf(), 302, mapOf("Location" to "/loop"))
            else OwnedMediaHttpServer.Reply("<html><form id='f' method='post' action='/post'><input name='secret' value='owned'></form><script>document.getElementById('f').submit()</script></html>".toByteArray(), headers = mapOf("Content-Type" to "text/html")) }.use { server ->
            val headers = mapOf("referer" to server.url + "/expected")
            assertTrue(withTimeout(8000) { runInterruptible(Dispatchers.IO) { runCatching { WebViewSniffer(context).sniff(server.url + "/loop", "owned-header-loop", headers = headers) } } }.isFailure)
            assertEquals(6, server.requests.count { it.path.startsWith("/loop") })
            assertTrue(withTimeout(8000) { runInterruptible(Dispatchers.IO) { runCatching { WebViewSniffer(context).sniff(server.url + "/form", "owned-header-post", headers = headers) } } }.isFailure)
            assertTrue(server.requests.none { it.method == "POST" })
            File(context.filesDir, "web-public-header-limits.json").writeText(JSONObject().put("status", "passed").put("fiveRedirectLimit", true).put("unsupportedPostNotSent", true).toString(2))
        }
    }
    @Test fun publicContextSurvivesCrossOriginRedirectWithoutSourceHostCookie() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        OwnedMediaHttpServer { OwnedMediaHttpServer.Reply("<html><script>fetch('/video.mp4')</script></html>".toByteArray(), headers = mapOf("Content-Type" to "text/html")) }.use { destination ->
            val target = destination.url.replace("127.0.0.1", "localhost")
            OwnedMediaHttpServer { OwnedMediaHttpServer.Reply(byteArrayOf(), 302, mapOf("Location" to "$target/page", "Set-Cookie" to "owned_source_private=secret; Path=/")) }.use { start ->
                val headers = mapOf("user-agent" to "OwnedPublicHeaders", "referer" to "${start.url}/expected-referrer", "origin" to start.url, "accept" to "video/mp4")
                val result = WebViewSniffer(context).sniff(start.url + "/redirect", "owned-public-cross-origin", headers = headers) ?: error("No recognized media")
                for ((key, value) in headers) assertEquals(key, value, result.headers[key])
                val received = destination.requests.single { it.path.startsWith("/page") }
                assertTrue(destination.requests.all { it.headers["cookie"].isNullOrBlank() && it.headers["authorization"].isNullOrBlank() })
                val observed = JSONObject().put("pageRefererMatches", received.headers["referer"] == headers["referer"]).put("pageOriginMatches", received.headers["origin"] == headers["origin"])
                    .put("pageAcceptMatches", received.headers["accept"] == headers["accept"]).put("mediaContextMatches", true).put("crossOriginCookieAbsent", true)
                File(context.filesDir, "web-public-header-cross-observation.json").writeText(observed.toString(2))
                assertTrue(observed.getBoolean("pageRefererMatches")); assertTrue(observed.getBoolean("pageOriginMatches")); assertTrue(observed.getBoolean("pageAcceptMatches"))
                observed.put("status", "passed"); File(context.filesDir, "web-public-header-cross.json").writeText(observed.toString(2))
            }
        }
    }
}
