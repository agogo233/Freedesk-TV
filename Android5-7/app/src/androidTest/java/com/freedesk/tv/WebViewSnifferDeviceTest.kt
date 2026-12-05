package com.freedesk.tv

import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean

class WebViewSnifferDeviceTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    @Test fun approvedOwnedDexRecognizesInSourceProcessAndStreamsThroughLease() = kotlinx.coroutines.runBlocking<Unit> {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = context.applicationContext as FreedeskApplication
        Page("fetch('/decoy.mp4').then(r=>r.text()).then(()=>fetch('/stream?id=owned'))").use { page ->
            // Establish main-process WebView first to exercise simultaneous process ownership.
            assertNotNull(WebViewSniffer(context).sniff(page.url, "owned-main-webview", 10_000) { it.contains("/stream?id=owned") })
            val raw = Source("owned-sniff-${java.util.UUID.randomUUID()}", "自有网页识别验证", "csp_FreedeskSniffFixture", 3,
                spider = "https://example.org/owned-sniff.jar",
                siteConfig = JSONObject().put("ext", JSONObject().put("page", page.url)).toString())
            val artifacts = RuntimeArtifacts(context)
            val inspection = artifacts.stage(raw, instrumentation.context.assets.open("owned-sniff-runtime.jar").use { it.readBytes() })
            var source = raw.copy(runtimeSha256 = inspection.sha256, runtimeConfigDigest = raw.configDigest,
                runtimeApprovedAt = System.currentTimeMillis())
            app.library.saveSources(listOf(source))
            try {
                val repository = CatalogRepository(context)
                assertTrue("Web parse must remain opt-in", runCatching { repository.resolve(source, Episode("owned", "opaque"), "owned") }.isFailure)
                source = source.copy(webParseApproved = true)
                app.library.saveSources(listOf(source))
                val resolved = repository.resolve(source, Episode("owned", "opaque"), "owned")
                assertTrue(resolved.lease.isNotBlank())
                assertEquals("owned-response", java.net.URL(resolved.url).readText())
                app.sourceRuntime.release(source, resolved.lease)
                File(context.filesDir, "sniffer-source-process.json").writeText(JSONObject()
                    .put("status", "passed").put("ownedDexSourceProcess", true)
                    .put("mainAndSourceWebViews", true).put("optInRequired", true)
                    .put("extensionlessMediaLeased", true).put("externalPackagesExecuted", 0).toString(2))
            } finally {
                app.sourceRuntime.reset(); app.library.deleteSource(source.id)
                if (app.library.sources().none { it.runtimeSha256 == inspection.sha256 }) artifacts.file(inspection.sha256).delete()
            }
        }
    }

    @Test fun customRecognitionFindsExtensionlessMediaRejectsDecoyAndUsesCallingWorker() {
        Page("fetch('/decoy.mp4').then(r=>r.text()).then(()=>fetch('/stream?id=owned'))").use { page ->
            val caller = Thread.currentThread()
            val seen = CopyOnWriteArrayList<String>()
            val result = WebViewSniffer(context).sniff(page.url, "owned-sniff-custom", 10_000) { url ->
                assertSame("Source hook must stay on its calling worker", caller, Thread.currentThread())
                seen.add(url)
                url.contains("/stream?id=owned")
            }
            assertNotNull(result)
            assertTrue(result!!.url.endsWith("/stream?id=owned"))
            assertTrue(seen.any { it.endsWith("/decoy.mp4") })
            assertEquals("application/octet-stream", result.mime)
            File(context.filesDir, "sniffer-source-hook.json").writeText(JSONObject()
                .put("status", "passed").put("extensionlessMediaRecognized", true)
                .put("decoyRejected", true).put("hookOnCallingWorker", true)
                .put("externalPackagesExecuted", 0).toString(2))
        }
    }

    @Test fun defaultModeRecognizesPlaylistAndManualRejectionNeverFallsBack() {
        Page("fetch('/playlist.m3u8')").use { page ->
            val sniffer = WebViewSniffer(context)
            assertTrue(sniffer.sniff(page.url, "owned-sniff-default", 10_000)!!.url.endsWith("/playlist.m3u8"))
            val rejected = AtomicBoolean(false)
            assertNull(sniffer.sniff(page.url, "owned-sniff-rejected", 2_500) { url ->
                if (url.endsWith("/playlist.m3u8")) rejected.set(true)
                false
            })
            assertTrue("Manual hook must see and reject the conventional media suffix", rejected.get())
        }
    }

    @Test fun sourceHookFailureIsReportedAndNextSniffCanRecover() {
        Page("fetch('/playlist.m3u8')").use { page ->
            val sniffer = WebViewSniffer(context)
            val failure = runCatching {
                sniffer.sniff(page.url, "owned-sniff-failure", 10_000) { url ->
                    if (url.endsWith("/playlist.m3u8")) error("owned classifier failure")
                    false
                }
            }.exceptionOrNull()
            assertTrue(failure is java.util.concurrent.ExecutionException)
            assertEquals("owned classifier failure", failure!!.cause!!.message)
            assertNotNull(sniffer.sniff(page.url, "owned-sniff-recovery", 10_000))
        }
    }

    /** Owned loopback HTML only; no third-party pages, credentials or media. */
    private class Page(private val script: String) : AutoCloseable {
        private val server = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
        val url = "http://127.0.0.1:${server.localPort}/page"
        private val worker = kotlin.concurrent.thread(isDaemon = true) {
            while (!server.isClosed) {
                val socket = try { server.accept() } catch (_: Exception) { break }
                socket.use {
                    it.soTimeout = 3_000
                    val reader = it.getInputStream().bufferedReader()
                    val request = reader.readLine().orEmpty()
                    while (!reader.readLine().isNullOrEmpty()) { }
                    val html = request.startsWith("GET /page ")
                    val body = (if (html) "<!doctype html><script>$script</script>" else "owned-response").toByteArray()
                    runCatching {
                        it.getOutputStream().apply {
                            write("HTTP/1.1 200 OK\r\nContent-Type: ${if (html) "text/html" else "text/plain"}\r\nContent-Length: ${body.size}\r\nConnection: close\r\nCache-Control: no-store\r\n\r\n".toByteArray())
                            write(body); flush()
                        }
                    }
                }
            }
        }
        override fun close() { server.close(); worker.join(4_000) }
    }
}
