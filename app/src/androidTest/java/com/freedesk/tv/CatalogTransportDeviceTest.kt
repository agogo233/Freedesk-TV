package com.freedesk.tv

import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.GZIPOutputStream

/** Owned loopback servers only; no third-party runtime or user source requests. */
class CatalogTransportDeviceTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private fun proof(name: String, value: JSONObject) = File(context.filesDir, "catalog-transport-$name.json").writeText(
        value.put("status", "passed").put("thirdPartyCodeExecuted", false).toString(2))
    private fun request(socket: Socket): String? {
        val reader = socket.getInputStream().bufferedReader()
        val line = reader.readLine() ?: return null
        while (!reader.readLine().isNullOrEmpty()) { }
        return line.split(' ')[1]
    }
    @Test fun timeoutIsReportedButUserCancellationStaysSilent() = runBlocking {
        val model = withContext(Dispatchers.Main) { AppModel(context.applicationContext as FreedeskApplication) }
        val entry = AppModel::class.java.declaredMethods.single { it.name == "runRequest" }.apply { isAccessible = true }
        try {
            val expires: suspend (Long) -> Unit = { withTimeout(20) { awaitCancellation() } }
            withContext(Dispatchers.Main) { entry.invoke(model, expires) }
            withTimeout(2000) { while (model.state.value.busy) delay(20) }
            assertTrue(model.state.value.message.contains("超时"))
            val waits: suspend (Long) -> Unit = { awaitCancellation() }
            withContext(Dispatchers.Main) { entry.invoke(model, waits); model.cancel() }
            delay(50)
            assertFalse(model.state.value.busy); assertEquals("", model.state.value.message)
            proof("timeout-message", JSONObject().put("deadlineReported", true).put("userCancellationSilent", true))
        } finally { withContext(Dispatchers.Main) { androidx.lifecycle.ViewModelStore().apply { put("owned", model); clear() } } }
    }
    @Test fun cancelClosesSocketsWhileWaitingForHeadersAndBody() = runBlocking {
        val repository = CatalogRepository(context)
        val times = org.json.JSONArray()
        for (bodyStarted in listOf(false, true)) {
            val server = ServerSocket(0, 2, InetAddress.getByName("127.0.0.1"))
            val received = CountDownLatch(1); val closed = CountDownLatch(1)
            var peer: Socket? = null
            val worker = kotlin.concurrent.thread(isDaemon = true) {
                try { server.accept().use { socket ->
                    peer = socket; socket.soTimeout = 3000; request(socket)
                    if (bodyStarted) { socket.getOutputStream().write("HTTP/1.1 200 OK\r\nContent-Length: 1024\r\n\r\nx".toByteArray()); socket.getOutputStream().flush() }
                    received.countDown()
                    if (socket.getInputStream().read() == -1) closed.countDown()
                } } catch (_: Exception) { }
            }
            try {
                val job = launch { repository.fetch("http://127.0.0.1:${server.localPort}/stall"); fail("Stalled request unexpectedly completed") }
                assertTrue(withContext(Dispatchers.IO) { received.await(3, TimeUnit.SECONDS) })
                val start = android.os.SystemClock.elapsedRealtime()
                withTimeout(2000) { job.cancelAndJoin() }
                assertTrue("Peer must see actual socket closure", withContext(Dispatchers.IO) { closed.await(2, TimeUnit.SECONDS) })
                times.put(android.os.SystemClock.elapsedRealtime() - start)
            } finally { peer?.close(); server.close(); worker.join(1000) }
        }
        proof("cancel", JSONObject().put("headerAndBodySocketClosed", true).put("cancelAndPeerObservedMs", times))
    }
    @Test fun sharedPoolReusesConnectionsAndBoundsDecodedGzip() = runBlocking {
        val server = ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))
        val accepted = AtomicInteger(); val peers = java.util.concurrent.CopyOnWriteArrayList<Socket>()
        val payload = "自有压缩响应".repeat(100)
        val output = ByteArrayOutputStream(); GZIPOutputStream(output).use { it.write(payload.toByteArray()) }; val gzip = output.toByteArray()
        val worker = kotlin.concurrent.thread(isDaemon = true) {
            while (!server.isClosed) try { server.accept().use { socket ->
                accepted.incrementAndGet(); peers += socket; socket.soTimeout = 3000
                while (request(socket) != null) {
                    socket.getOutputStream().apply { write("HTTP/1.1 200 OK\r\nContent-Length: ${gzip.size}\r\nContent-Encoding: gzip\r\nConnection: keep-alive\r\n\r\n".toByteArray()); write(gzip); flush() }
                }
            } } catch (_: Exception) { }
        }
        try {
            val url = "http://127.0.0.1:${server.localPort}/gzip"
            assertEquals(payload, CatalogRepository(context).fetch(url))
            assertEquals(payload, CatalogRepository(context).fetch(url))
            assertEquals("Different repository instances must reuse the pool", 1, accepted.get())
            assertTrue(runCatching { CatalogRepository(context).fetch(url, limit = 64) }.isFailure)
            proof("pool", JSONObject().put("twoRequestsOneConnection", true).put("gzipDecoded", true).put("decodedSizeBounded", true))
        } finally { peers.forEach { runCatching { it.close() } }; server.close(); worker.join(1000) }
    }
    @Test fun aSourceTotalDeadlineKeepsSuccessfulSearchResults() = runBlocking {
        val app = context.applicationContext as FreedeskApplication
        val server = ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))
        val peers = java.util.concurrent.CopyOnWriteArrayList<Socket>()
        val workers = java.util.concurrent.CopyOnWriteArrayList<Thread>()
        val worker = kotlin.concurrent.thread(isDaemon = true) {
            while (!server.isClosed) try {
                val socket = server.accept(); peers += socket
                workers += kotlin.concurrent.thread(isDaemon = true) {
                    try { socket.use {
                        val slow = request(socket)!!.startsWith("/slow")
                        val stream = socket.getOutputStream()
                        if (slow) {
                            stream.write("HTTP/1.1 200 OK\r\nContent-Length: 1024\r\nConnection: close\r\n\r\n".toByteArray()); stream.flush()
                            repeat(200) { stream.write(' '.code); stream.flush(); Thread.sleep(200) }
                        } else {
                            val bytes = """{"list":[{"vod_id":"fast","vod_name":"自有快速结果"}]}""".toByteArray()
                            stream.write("HTTP/1.1 200 OK\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n".toByteArray()); stream.write(bytes); stream.flush()
                        }
                    } } catch (_: Exception) { }
                }
            } catch (_: Exception) { }
        }
        val keyword = "自有请求期限检查392"
        val name = "owned-search-deadline-${java.util.UUID.randomUUID()}"
        val library = LibraryStore(app, "$name.db")
        val prefs = app.getSharedPreferences(name, 0)
        val vod = app.getSharedPreferences("$name-vod", 0)
        val owner = androidx.lifecycle.ViewModelStore()
        try {
            val base = "http://127.0.0.1:${server.localPort}"
            library.saveSources(listOf(
                Source("owned-slow", "自有慢来源", "$base/slow", 1, origin = name),
                Source("owned-fast", "自有快来源", "$base/fast", 1, origin = name),
            ))
            prefs.edit().putString("origin", name).commit()
            val model = withContext(Dispatchers.Main) {
                AppModel(app, library, prefs, vod).also { owner.put("owned", it); it.page("搜索") }
            }
            withTimeout(10_000) { model.state.first { it.contentSources.size == 2 } }
            val start = android.os.SystemClock.elapsedRealtime()
            withContext(Dispatchers.Main) { model.search(keyword) }
            val early = withTimeout(3_000) { model.state.first { it.items.isNotEmpty() } }
            assertTrue(early.busy)
            val finished = withTimeout(28_000) { model.state.first { !it.busy } }
            val elapsed = android.os.SystemClock.elapsedRealtime() - start
            assertTrue(elapsed < 28_000)
            assertEquals(listOf("自有快速结果"), finished.items.map { it.title })
            assertEquals("done", finished.searchStatuses.single { it.sourceId == "owned-fast" }.state)
            assertEquals("failed", finished.searchStatuses.single { it.sourceId == "owned-slow" }.state)
            proof("deadline", JSONObject().put("elapsedMs", elapsed).put("successfulResultsRetained", true).put("slowSourceFailed", true).put("userSourcesEdited", false))
        } finally {
            withContext(Dispatchers.Main) { owner.clear() }
            library.close()
            app.deleteDatabase("$name.db")
            app.deleteSharedPreferences(name)
            app.deleteSharedPreferences("$name-vod")
            peers.forEach { runCatching { it.close() } }; server.close(); workers.forEach { it.interrupt(); it.join(1000) }; worker.join(1000)
        }
    }
}
