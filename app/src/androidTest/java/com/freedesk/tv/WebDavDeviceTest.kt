package com.freedesk.tv

import android.content.ComponentName
import android.content.Intent
import android.net.Uri
import android.view.KeyEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.lifecycle.ViewModelProvider
import androidx.media3.common.Player
import androidx.media3.datasource.DataSpec
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket
import java.net.URI
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class WebDavDeviceTest {
    @Test fun davBrowseRangeNoRangeCancellationAndActualMusicPlayback() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val settings = WebDav.settings(context)
        val previousLocation = MusicLocations(context).get("webdav")
        val previous = settings.load()
        val audio = java.io.File(context.filesDir, "queue-test.wav").readBytes()
        val server = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        val base = "http://127.0.0.1:${server.localPort}"
        val credentials = NasCredentials("$base/dav/", "owned-user", "owned-password")
        val cancelledSocket = AtomicBoolean()
        val privateHeaderSeen = AtomicBoolean()
        val executor = java.util.concurrent.Executors.newFixedThreadPool(3)
        val sockets = java.util.concurrent.ConcurrentHashMap.newKeySet<java.net.Socket>()
        fun row(href: String, name: String = "", folder: Boolean = false, status: String = "200 OK") =
            "<d:response><d:href>$href</d:href><d:propstat><d:prop><d:displayname>$name</d:displayname><d:resourcetype>${if (folder) "<d:collection/>" else ""}</d:resourcetype></d:prop><d:status>HTTP/1.1 $status</d:status></d:propstat></d:response>"
        val xml = "<d:multistatus xmlns:d=\"DAV:\">" + row("/dav/", folder = true) + row("/dav/%E4%B8%AD%E6%96%87", "中文", true) +
            row("/dav/%E6%AD%8C%20%E6%9B%B2%25.wav", "歌 曲%.wav") + row("/dav/no-range.wav", "no-range.wav") +
            row("/dav/private.wav", "不应出现", status = "403 Forbidden") + row("/outside/leak.wav") + row("https://elsewhere.example/leak.wav") + "</d:multistatus>"
        val accept = kotlin.concurrent.thread(isDaemon = true) {
            while (!server.isClosed) try {
                val socket = server.accept(); sockets += socket
                executor.execute {
                    try { socket.use {
                        socket.soTimeout = 5000
                        val input = socket.getInputStream()
                        fun line(): String {
                            val text = StringBuilder()
                            while (true) { val value = input.read(); if (value < 0 || value == 10) return text.toString().trimEnd('\r'); text.append(value.toChar()) }
                        }
                        val request = line().split(' '); val headers = linkedMapOf<String, String>()
                        while (true) { val value = line(); if (value.isBlank()) break; headers[value.substringBefore(':').lowercase()] = value.substringAfter(':').trim() }
                        repeat(headers["content-length"]?.toIntOrNull() ?: 0) { input.read() }
                        val path = URI(request[1]).path
                        val authenticated = headers["authorization"] == okhttp3.Credentials.basic(credentials.username, credentials.password, Charsets.UTF_8)
                        privateHeaderSeen.set(privateHeaderSeen.get() || authenticated)
                        if (path == "/dav/hang/") { cancelledSocket.set(input.read() < 0); return@execute }
                        val code: Int; val data: ByteArray; var extra = ""
                        when {
                            !authenticated -> { code = 401; data = byteArrayOf() }
                            path == "/dav/redirect/" -> { code = 302; data = byteArrayOf(); extra = "Location: https://elsewhere.example/\r\n" }
                            request[0] == "PROPFIND" -> { code = 207; data = if (path == "/dav/") xml.toByteArray() else ("<d:multistatus xmlns:d=\"DAV:\">" + row(request[1], folder = true) + "</d:multistatus>").toByteArray() }
                            else -> {
                                val start = if (path.endsWith("no-range.wav")) 0 else headers["range"]?.substringAfter("bytes=")?.substringBefore('-')?.toInt() ?: 0
                                code = if (start > 0) 206 else 200; data = audio.copyOfRange(start, audio.size)
                                if (code == 206) extra = "Content-Range: bytes $start-${audio.size - 1}/${audio.size}\r\n"
                            }
                        }
                        socket.getOutputStream().apply { write("HTTP/1.1 $code Owned\r\nContent-Length: ${data.size}\r\nContent-Type: ${if (request[0] == "PROPFIND") "application/xml" else "audio/wav"}\r\n${extra}Connection: close\r\n\r\n".toByteArray()); write(data); flush() }
                    } } catch (_: Exception) { } finally { sockets -= socket }
                }
            } catch (_: Exception) { }
        }
        var controller: MediaController? = null
        var activity: MainActivity? = null
        try {
            val root = WebDav.location(credentials.address)
            val rows = WebDav.list(credentials, root)
            assertEquals(3, rows.size); assertTrue(rows.first().directory); assertEquals("中文", rows.first().name)
            assertEquals(0, WebDav.list(credentials, rows.first().uri).size)
            assertTrue(runCatching { WebDav.list(credentials.copy(password = "wrong"), root) }.exceptionOrNull()?.message.orEmpty().contains("验证失败"))
            assertTrue(runCatching { WebDav.list(credentials, URI("$base/dav/redirect/")) }.exceptionOrNull()?.message.orEmpty().contains("重定向"))
            val hung = launch { WebDav.list(credentials, URI("$base/dav/hang/")) }
            delay(300); hung.cancelAndJoin()
            withTimeout(3000) { while (!cancelledSocket.get()) delay(30) }
            settings.save(credentials)
            val song = rows.first { it.name == "歌 曲%.wav" }
            withContext(Dispatchers.IO) {
                WebDavDataSource(context).use { source ->
                    assertEquals((audio.size - 100).toLong(), source.open(DataSpec.Builder().setUri(WebDav.mediaUrl(song.uri)).setPosition(100).build()))
                    val buffer = ByteArray(100); assertEquals(100, source.read(buffer, 0, 100)); assertArrayEquals(audio.copyOfRange(100, 200), buffer)
                }
                WebDavDataSource(context).use { source ->
                    val error = runCatching { source.open(DataSpec.Builder().setUri(WebDav.mediaUrl(URI("$base/dav/no-range.wav"))).setPosition(100).build()) }.exceptionOrNull()
                    assertTrue(error?.message.orEmpty().contains("不支持 Range"))
                }
            }
            val future = withContext(Dispatchers.Main) { MediaController.Builder(context, SessionToken(context, ComponentName(context, PlaybackService::class.java))).buildAsync() }
            val player = withContext(Dispatchers.IO) { future.get(15, TimeUnit.SECONDS) }; controller = player
            val media = song.media(); val episode = media.lines.first().episodes.first()
            withContext(Dispatchers.Main) { player.setMediaItem(playbackItem(media, episode, "WebDAV")); player.repeatMode = Player.REPEAT_MODE_OFF; player.shuffleModeEnabled = false; player.prepare(); player.play() }
            withTimeout(20_000) { while (!withContext(Dispatchers.Main) { player.isPlaying && player.currentPosition > 100 }) delay(50) }
            withContext(Dispatchers.Main) { player.pause(); player.seekTo(6000) }
            withTimeout(10_000) { while (!withContext(Dispatchers.Main) { player.currentPosition >= 5900 && player.playbackState == Player.STATE_READY }) delay(50) }
            withContext(Dispatchers.Main) {
                assertFalse(player.currentMediaItem!!.mediaMetadata.toString().contains(credentials.password))
                player.play(); player.seekTo(player.duration - 100)
            }
            withTimeout(10_000) { while (!withContext(Dispatchers.Main) { player.playbackState == Player.STATE_ENDED }) delay(50) }
            val instrumentation = InstrumentationRegistry.getInstrumentation()
            val screen = instrumentation.startActivitySync(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
            activity = screen
            fun label(node: AccessibilityNodeInfo?): String = if (node == null) "" else buildString {
                node.text?.let { append(it); append(' ') }; repeat(node.childCount) { append(label(node.getChild(it))) }
            }.trim()
            fun window(): AccessibilityNodeInfo? { if (android.os.Build.VERSION.SDK_INT >= 33) instrumentation.uiAutomation.clearCache(); return instrumentation.uiAutomation.rootInActiveWindow }
            fun focused(): String {
                fun find(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
                    if (node == null || node.isFocused) return node
                    repeat(node.childCount) { find(node.getChild(it))?.let { return it } }; return null
                }
                return label(find(window()))
            }
            suspend fun keys(vararg codes: Int) { codes.forEach { instrumentation.sendKeyDownUpSync(it); delay(180) } }
            suspend fun focus(text: String) { withTimeoutOrNull(12_000) { while (focused() != text) delay(80) } ?: error("WebDAV remote expected $text; focus ${focused()}") }
            withContext(Dispatchers.Main) { player.pause(); player.clearMediaItems(); ViewModelProvider(screen)[AppModel::class.java].page("音乐") }
            focus("添加本地媒体")
            keys(KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_DPAD_CENTER)
            delay(600); keys(KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_DPAD_DOWN); focus("连接并保存")
            keys(KeyEvent.KEYCODE_DPAD_CENTER); focus("目录 · 中文")
            keys(KeyEvent.KEYCODE_DPAD_CENTER)
            withTimeout(10_000) { while (!label(window()).contains("0 项 · 可浏览")) delay(80) }
            keys(KeyEvent.KEYCODE_BACK); focus("目录 · 中文")
            keys(KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_DPAD_DOWN); focus("播放 · 歌 曲%.wav")
            keys(KeyEvent.KEYCODE_DPAD_CENTER)
            withTimeout(12_000) { while (!withContext(Dispatchers.Main) { player.isPlaying && player.currentPosition > 100 }) delay(80) }
            keys(KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_BACK); focus("播放 · 歌 曲%.wav")
            withContext(Dispatchers.Main) { player.pause() }
            repeat(15) { if (focused() != "播放当前目录") keys(KeyEvent.KEYCODE_DPAD_UP) }
            focus("播放当前目录"); keys(KeyEvent.KEYCODE_DPAD_RIGHT); focus("当前目录加入队列")
            keys(KeyEvent.KEYCODE_DPAD_CENTER)
            withTimeout(10_000) { while (!withContext(Dispatchers.Main) { player.mediaItemCount == 3 }) delay(80) }
            withContext(Dispatchers.Main) { assertFalse(player.playWhenReady) }
            keys(KeyEvent.KEYCODE_BACK); focus("本地音乐")
            assertTrue(privateHeaderSeen.get())
            val dtd = "<!DOCTYPE x [<!ENTITY x SYSTEM 'file:///private'>]><d:multistatus xmlns:d=\"DAV:\"/>"
            assertTrue(runCatching { WebDav.parse(dtd.toByteArray(), root, root) }.isFailure)
            java.io.File(context.filesDir, "webdav-verification.json").writeText(JSONObject().put("status", "passed").put("ownedLoopbackFixtureOnly", true)
                .put("directoryAndUnicode", true).put("emptyDirectory", true).put("authenticationAndRedirectRejected", true)
                .put("outsideRootFiltered", true).put("cancelClosesSocket", true).put("rangeReadAndNoRangeRejection", true)
                .put("actualMusicPlaybackSeekEnd", true).put("sixKeyBrowsePlayReturnAndPausedAppend", true).put("externalWebdavServerVerified", false).toString(2))
        } finally {
            withContext(Dispatchers.Main) { controller?.pause(); controller?.clearMediaItems(); controller?.release() }
            withContext(Dispatchers.Main) { activity?.finish() }
            (context.applicationContext as FreedeskApplication).library.deleteHistory(stableId("webdav", WebDav.mediaUrl(URI("$base/dav/%E6%AD%8C%20%E6%9B%B2%25.wav"))))
            if (previous == null) settings.clear() else settings.save(previous)
            (context.applicationContext as FreedeskApplication).library.writableDatabase.update("music_locations", android.content.ContentValues().apply {
                put("root", previousLocation.root); put("enabled", if (previousLocation.enabled) 1 else 0); put("revision", previousLocation.revision)
            }, "id=?", arrayOf("webdav"))
            server.close(); sockets.forEach { runCatching { it.close() } }; executor.shutdownNow(); accept.join(1000)
        }
    }
}
