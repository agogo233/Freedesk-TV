package com.freedesk.tv

import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.net.Socket
import java.net.URLEncoder
import java.util.concurrent.atomic.AtomicLong

/** Own loopback clients only. No real phone, third-party config or source runtime is executed. */
class PairingDeviceTest {
    private data class Reply(val status: Int, val body: String)
    private fun reply(socket: Socket): Reply {
        val input = socket.getInputStream()
        val head = StringBuilder()
        while (!head.endsWith("\r\n\r\n")) {
            val value = input.read(); check(value >= 0 && head.length < 8192); head.append(value.toChar())
        }
        val length = Regex("Content-Length: (\\d+)").find(head)!!.groupValues[1].toInt()
        val bytes = ByteArray(length)
        var offset = 0
        while (offset < length) { val count = input.read(bytes, offset, length - offset); check(count > 0); offset += count }
        return Reply(head.toString().substringBefore("\r\n").split(' ')[1].toInt(), bytes.toString(Charsets.UTF_8))
    }
    private fun readWasClosed(socket: Socket): Boolean = try { socket.getInputStream().read() < 0 }
        catch (_: java.net.SocketTimeoutException) { false }
        catch (_: java.net.SocketException) { true }
    private fun request(port: Int, body: String? = null, headers: String = "", fragment: Boolean = false, path: String = "/"): Reply =
        Socket("127.0.0.1", port).use { socket ->
            socket.soTimeout = 3000
            val bytes = body?.toByteArray(Charsets.UTF_8)
            val head = "${if (bytes == null) "GET" else "POST"} $path HTTP/1.1\r\nHost: 127.0.0.1:$port\r\n" +
                (if (bytes == null) "" else "Content-Type: application/x-www-form-urlencoded\r\nContent-Length: ${bytes.size}\r\n") + headers + "\r\n"
            socket.getOutputStream().apply {
                write(head.toByteArray(Charsets.US_ASCII))
                if (bytes != null) {
                    if (fragment) { write(bytes, 0, 1); flush(); Thread.sleep(60); write(bytes, 1, bytes.size - 1) }
                    else write(bytes)
                }
                flush()
            }
            reply(socket)
        }
    private fun form(server: PairingServer, code: String = server.shortCode, session: String = server.nonce, config: String = "{\"sites\":[]}") =
        listOf("session" to session, "code" to code, "config" to config).joinToString("&") {
            URLEncoder.encode(it.first, "UTF-8") + "=" + URLEncoder.encode(it.second, "UTF-8")
        }
    private inline fun server(block: (PairingServer, Int) -> Unit) {
        val server = PairingServer()
        try { block(server, server.start()) } finally { server.stop() }
    }
    private fun proof(name: String, values: JSONObject) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        File(context.filesDir, "pairing-$name.json").writeText(values.put("status", "passed")
            .put("loopbackOnly", true).put("thirdPartyCodeExecuted", false).toString(2))
    }

    @Test fun fragmentedUnicodeFormIsCompleteAndOnlyQueuedWithPeerAddress() = server { server, port ->
        val page = request(port)
        assertEquals(200, page.status)
        assertTrue(page.body.contains("name=\"session\" value=\"${server.nonce}\""))
        assertFalse(request(port, path = "/status").body.contains(server.nonce))
        val config = JSONObject().put("sites", org.json.JSONArray()).put("name", "电视 中文 & + % " + "曲".repeat(300)).toString()
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val store = (context.applicationContext as FreedeskApplication).library
        val before = store.sources().map { it.json().toString() }
        assertEquals(200, request(port, form(server, config = config), fragment = true, path = "/submit").status)
        assertEquals(config, server.pending.single().config)
        assertEquals("127.0.0.1", server.pending.single().sourceAddress)
        assertEquals(before, store.sources().map { it.json().toString() })
        val id = server.pending.single().id
        assertEquals(config, server.takeRequest(id)!!.config)
        assertNull(server.takeRequest(id))
        proof("unicode", JSONObject().put("fragmentedUtf8Preserved", true).put("peerAddressShownToConfirmation", true).put("noAutomaticImport", true))
    }

    @Test fun wrongOriginDuplicateLengthsTruncatedAndOverlargeBodiesAreRejected() = server { server, port ->
        assertEquals(403, request(port, form(server), headers = "Origin: http://other.invalid\r\n", path = "/submit").status)
        assertEquals(400, request(port, form(server), headers = "Content-Length: 1\r\n", path = "/submit").status)
        assertEquals(400, request(port, form(server) + "&code=000000", path = "/submit").status)
        Socket("127.0.0.1", port).use { socket ->
            socket.soTimeout = 3000
            socket.getOutputStream().write(("POST /submit HTTP/1.1\r\nHost: 127.0.0.1:$port\r\n" +
                "Content-Type: application/x-www-form-urlencoded\r\nContent-Length: 100\r\n\r\nx").toByteArray())
            socket.shutdownOutput()
            assertEquals(400, reply(socket).status)
        }
        Socket("127.0.0.1", port).use { socket ->
            socket.soTimeout = 3000
            socket.getOutputStream().write(("POST /submit HTTP/1.1\r\nHost: 127.0.0.1:$port\r\n" +
                "Content-Type: application/x-www-form-urlencoded\r\nContent-Length: 524289\r\n\r\n").toByteArray())
            assertEquals(400, reply(socket).status)
        }
        assertTrue(server.pending.isEmpty())
        proof("framing", JSONObject().put("crossOriginRejected", true).put("duplicateHeadersAndFieldsRejected", true)
            .put("truncatedAndOversizeRejected", true))
    }

    @Test fun shortCodeLockExpiresOnMonotonicClockAndPendingQueueIsBounded() {
        val now = AtomicLong(1000)
        val server = PairingServer { now.get() }
        try {
            val port = server.start()
            repeat(5) { assertEquals(429, request(port, form(server, code = "wrong"), path = "/submit").status) }
            assertEquals(429, request(port, form(server), path = "/submit").status)
            now.addAndGet(60_001)
            repeat(8) { assertEquals(200, request(port, form(server), path = "/submit").status) }
            assertEquals(429, request(port, form(server), path = "/submit").status)
            assertEquals(8, server.pending.size)
            proof("limits", JSONObject().put("fiveFailuresLockCorrectCode", true).put("monotonicLockExpiry", true).put("pendingMaximum", 8))
        } finally { server.stop() }
    }

    @Test fun stopClosesActiveReadAndRestartRejectsPreviousSession() = server { server, port ->
        val oldSession = server.nonce
        assertEquals(200, request(port, form(server), path = "/submit").status)
        val oldId = server.pending.single().id
        val slow = Socket("127.0.0.1", port)
        try {
            slow.soTimeout = 3000
            slow.getOutputStream().write("POST /submit HTTP/1.1\r\n".toByteArray())
            Thread.sleep(80)
            server.stop()
            assertFalse(server.isRunning()); assertTrue(server.pending.isEmpty())
            assertNull(server.takeRequest(oldId))
            assertTrue(readWasClosed(slow))
            val newPort = server.start()
            assertNotEquals(oldSession, server.nonce)
            assertNull(server.takeRequest(oldId))
            assertEquals(401, request(newPort, form(server, session = oldSession), path = "/submit").status)
            assertEquals(200, request(newPort, form(server), path = "/submit").status)
            proof("restart", JSONObject().put("activeReadClosed", true).put("previousSessionRejected", true)
                .put("staleConfirmationRejected", true).put("freshSessionWorks", true))
        } finally { slow.close() }
    }

    @Test fun expiryActivelyClosesListenerAndActiveReadWithoutUiPolling() {
        val server = PairingServer()
        try {
            val port = server.start(300)
            Socket("127.0.0.1", port).use { slow ->
                slow.soTimeout = 3000
                slow.getOutputStream().write("GET / HTTP/1.1\r\n".toByteArray())
                Thread.sleep(550)
                assertFalse(server.isRunning()); assertEquals(0L, server.remainingMs())
                assertTrue(readWasClosed(slow))
                assertTrue(runCatching { Socket("127.0.0.1", port).close() }.isFailure)
            }
            proof("expiry", JSONObject().put("activeReadClosed", true).put("listenerClosedWithoutUi", true))
        } finally { server.stop() }
    }

    @Test fun urlPushAndFileUploadQueueWithoutAutomaticImport() = server { server, port ->
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val store = (context.applicationContext as FreedeskApplication).library
        val before = store.sources().map { it.json().toString() }

        val urlBody = listOf("session" to server.nonce, "mode" to "url", "code" to server.shortCode, "config" to "https://example.org/demo.json")
            .joinToString("&") { URLEncoder.encode(it.first, "UTF-8") + "=" + URLEncoder.encode(it.second, "UTF-8") }
        assertEquals(200, request(port, urlBody, path = "/submit").status)

        val uploadJson = JSONObject()
            .put("session", server.nonce)
            .put("code", server.shortCode)
            .put("filename", "phone-live.m3u")
            .put("content", "#EXTM3U\n#EXTINF:-1,测试频道\nhttps://example.org/stream.m3u8\n")
            .toString()
        val uploadReply = Socket("127.0.0.1", port).use { socket ->
            socket.soTimeout = 3000
            val bytes = uploadJson.toByteArray(Charsets.UTF_8)
            val head = "POST /upload HTTP/1.1\r\nHost: 127.0.0.1:$port\r\nContent-Type: application/json\r\nContent-Length: ${bytes.size}\r\n\r\n"
            socket.getOutputStream().apply { write(head.toByteArray(Charsets.US_ASCII)); write(bytes); flush() }
            reply(socket)
        }
        assertEquals(200, uploadReply.status)
        assertEquals(2, server.pending.size)
        val items = server.pending.toList()
        assertEquals(PairingPayloadKind.URL, items[0].kind)
        assertEquals("https://example.org/demo.json", items[0].config)
        assertEquals(PairingPayloadKind.FILE, items[1].kind)
        assertEquals("phone-live.m3u", items[1].fileName)
        assertEquals(before, store.sources().map { it.json().toString() })
        proof("url-file", JSONObject().put("urlPushQueued", true).put("fileUploadQueued", true).put("noAutomaticImport", true))
    }
}
