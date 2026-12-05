package com.freedesk.tv

import android.content.ComponentName
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.TimeUnit

class SourceCompatibilityTest {
    @Test fun redirectsKeepPublicHeadersAndFinalBaseButStripCredentialsAcrossOrigins() = runBlocking {
        val server = ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))
        val requests = java.util.Collections.synchronizedList(mutableListOf<String>())
        val worker = kotlin.concurrent.thread(isDaemon = true) {
            repeat(6) { index -> server.accept().use { socket ->
                socket.soTimeout = 5000
                val reader = socket.getInputStream().bufferedReader()
                val lines = generateSequence { reader.readLine()?.takeIf { it.isNotEmpty() } }.toList()
                requests += lines.joinToString("\n")
                val body = if (index < 3) """{"class":[{"type_id":"7","type_name":"电影"}],"list":[{"vod_id":"1","vod_name":"XML契约"}]}"""
                    else "#EXTM3U url-tvg=\"./epg.xml\"\n#EXTINF:-1,相对地址\n./stream.m3u8"
                val response = when (index % 3) {
                    0 -> "HTTP/1.1 302 Found\r\nLocation: /folder/config.json\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                    1 -> "HTTP/1.1 302 Found\r\nLocation: http://localhost:${server.localPort}/final.xml\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                    else -> "HTTP/1.1 200 OK\r\nContent-Length: ${body.toByteArray().size}\r\nConnection: close\r\n\r\n$body"
                }
                socket.getOutputStream().apply { write(response.toByteArray()); flush() }
            } }
        }
        try {
            val response = CatalogRepository().fetchResponse("http://127.0.0.1:${server.localPort}/start", headers = mapOf(
                "Referer" to "https://example.org/", "Origin" to "https://example.org", "Accept" to "application/json", "Cookie" to "private-fixture=1", "Authorization" to "fixture-token"))
            assertEquals("http://localhost:${server.localPort}/final.xml", response.url)
            assertTrue(response.text.contains("XML契约"))
            assertEquals(3, requests.size)
            assertTrue(requests[1].contains("Cookie: private-fixture=1", true))
            assertTrue(requests[2].contains("Referer: https://example.org/", true))
            assertTrue(requests[2].contains("Origin: https://example.org", true))
            assertFalse(requests[2].contains("private-fixture"))
            assertFalse(requests[2].contains("fixture-token"))
            val live = CatalogRepository().page(Source("relative-live-fixture", "直播", "http://127.0.0.1:${server.localPort}/start", -1))
            assertEquals("http://localhost:${server.localPort}/stream.m3u8", live.media.single().lines.single().episodes.single().url)
            assertEquals("http://localhost:${server.localPort}/epg.xml", live.epgUrl)
            worker.join(5000)
            assertEquals(6, requests.size)
        } finally { server.close(); worker.join(1000) }
    }

    @Test fun xmlUsesVideolistAndPlaybackUsesOnlyItsOwnSourceHeaders() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val store = (context.applicationContext as FreedeskApplication).library
        val audio = MusicDeviceTest().tone().readBytes()
        val server = ServerSocket(0, 10, InetAddress.getByName("127.0.0.1"))
        val requests = java.util.Collections.synchronizedList(mutableListOf<String>())
        val worker = kotlin.concurrent.thread(isDaemon = true) {
            while (!server.isClosed) try { server.accept().use { socket ->
                socket.soTimeout = 5000
                val reader = socket.getInputStream().bufferedReader()
                val lines = generateSequence { reader.readLine()?.takeIf { it.isNotEmpty() } }.toList()
                requests += lines.joinToString("\n")
                val xml = """<rss><class><ty id="1">电影</ty></class><list page="1" pagecount="1"><video><id>1</id><name>验证</name><dl><dd flag="测试">播放${'$'}http://127.0.0.1:${server.localPort}/tone.wav</dd></dl></video></list></rss>""".toByteArray()
                val body = if (lines.first().contains("/tone.wav")) audio else xml
                socket.getOutputStream().apply {
                    write("HTTP/1.1 200 OK\r\nContent-Type: ${if (body === audio) "audio/wav" else "application/xml"}\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n".toByteArray())
                    write(body); flush()
                }
            } } catch (_: Exception) { }
        }
        val source = Source("compatibility-private-fixture", "兼容契约", "http://127.0.0.1:${server.localPort}/cms", 0,
            headers = mapOf("User-Agent" to "Fixture-TV", "Referer" to "https://example.org/fixture"))
        val future = withContext(Dispatchers.Main) { MediaController.Builder(context, SessionToken(context, ComponentName(context, PlaybackService::class.java))).buildAsync() }
        val controller = withContext(Dispatchers.IO) { future.get(10, TimeUnit.SECONDS) }
        try {
            store.saveSources(listOf(source))
            val page = CatalogRepository().page(source)
            assertEquals("电影", page.categories.single().name)
            assertTrue(requests.first().contains("ac=videolist"))
            val media = page.media.single()
            withContext(Dispatchers.Main) { controller.setMediaItem(playbackItem(media, media.lines.single().episodes.single())); controller.prepare(); controller.play() }
            withTimeout(10_000) { while (!withContext(Dispatchers.Main) { controller.isPlaying && controller.currentPosition >= 200 }) delay(50) }
            val first = requests.first { it.startsWith("GET /tone.wav") }
            assertTrue(first.contains("User-Agent: Fixture-TV", true))
            assertTrue(first.contains("Referer: https://example.org/fixture", true))
            requests.clear()
            withContext(Dispatchers.Main) { controller.setMediaItem(playbackItem(media.copy(sourceId = "local"), media.lines.single().episodes.single())); controller.prepare(); controller.play() }
            withTimeout(10_000) { while (!withContext(Dispatchers.Main) { controller.isPlaying && controller.currentPosition >= 200 }) delay(50) }
            assertFalse(requests.any { it.contains("Fixture-TV") || it.contains("https://example.org/fixture") })
        } finally {
            withContext(Dispatchers.Main) { controller.pause(); controller.stop(); controller.clearMediaItems(); controller.release() }
            store.deleteSource(source.id); server.close(); worker.join(1000)
        }
    }
}
