package com.freedesk.tv

import android.content.ComponentName
import android.content.Intent
import android.view.KeyEvent
import androidx.activity.compose.setContent
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.json.JSONObject
import java.io.File
import java.net.ServerSocket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@RunWith(AndroidJUnit4::class)
class LiveBufferDeviceTest {
    @Test fun stalledStartupSkipsWindowRetryAndStopsWithoutBackup() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val wave = MusicDeviceTest().tone().readBytes()
        val server = ServerSocket(0, 10, java.net.InetAddress.getByName("127.0.0.1"))
        val base = "http://127.0.0.1:${server.localPort}"
        val requests = ConcurrentHashMap<String, AtomicInteger>()
        val worker = kotlin.concurrent.thread(isDaemon = true) {
            while (!server.isClosed) try { server.accept().use { socket ->
                socket.soTimeout = 5000
                val input = socket.getInputStream().bufferedReader()
                val path = input.readLine().split(' ')[1]
                while (!input.readLine().isNullOrEmpty()) { }
                requests.getOrPut(path) { AtomicInteger() }.incrementAndGet()
                val body = when {
                    path == "/good.wav" -> wave
                    else -> "#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:60\n#EXT-X-MEDIA-SEQUENCE:0\n".toByteArray()
                }
                socket.getOutputStream().apply {
                    write("HTTP/1.1 200 OK\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n".toByteArray()); write(body); flush()
                }
            } } catch (_: Exception) { }
        }
        val future = withContext(Dispatchers.Main) { MediaController.Builder(context, SessionToken(context, ComponentName(context, PlaybackService::class.java))).buildAsync() }
        val controller = withContext(Dispatchers.IO) { future.get(10, TimeUnit.SECONDS) }
        val notices = mutableListOf<String>()
        val listener = object : Player.Listener {
            override fun onEvents(player: Player, events: Player.Events) {
                player.currentMediaItem?.mediaMetadata?.extras?.getString("liveNotice")?.let {
                    if (notices.lastOrNull() != it) notices.add(it)
                }
            }
        }
        val ids = mutableListOf<String>()
        val library = (context.applicationContext as FreedeskApplication).library
        val source = Source("live-stall-${java.util.UUID.randomUUID()}", "本地直播缓冲验证", "$base/owned-list.m3u", -1,
            origin = "$base/owned-stall-config.json")
        val repositories = context.getSharedPreferences("repository-scope", android.content.Context.MODE_PRIVATE)
        val enabled = repositories.getStringSet("enabled_origins", null)?.toSet()
        var activity: MainActivity? = null
        fun screenText(): String {
            if (android.os.Build.VERSION.SDK_INT >= 33) instrumentation.uiAutomation.clearCache()
            fun text(node: android.view.accessibility.AccessibilityNodeInfo?): String = if (node == null) "" else buildString {
                node.text?.let { append(it) }; repeat(node.childCount) { append(text(node.getChild(it))) }
            }
            return text(instrumentation.uiAutomation.rootInActiveWindow)
        }
        suspend fun awaitScreen(label: String, check: (String) -> Boolean) {
            if (withTimeoutOrNull(8000) { while (!check(screenText())) delay(100); true } != true) {
                instrumentation.uiAutomation.takeScreenshot()?.let { bitmap -> File(context.filesDir, "live-buffer-ui-failure.png").outputStream().use { bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) } }
                error("$label: ${screenText().take(2500)}")
            }
        }
        suspend fun start(path: String, backup: Boolean = false, domain: String = "live") {
            val id = "buffer-test-${java.util.UUID.randomUUID()}"; ids += id
            val media = Media(id, source.id, id, "直播缓冲测试", domain = domain,
                lines = listOf(PlayLine("主线", listOf(Episode("频道", "$base/$path.m3u8")))) +
                    if (backup) listOf(PlayLine("备用线", listOf(Episode("频道", "$base/good.wav")))) else emptyList())
            withContext(Dispatchers.Main) { notices.clear(); controller.setMediaItem(playbackItem(media, media.lines.first().episodes.first(), "主线")); controller.prepare(); controller.play() }
        }
        suspend fun await(label: String, seconds: Long, check: () -> Boolean) {
            if (withTimeoutOrNull(seconds * 1000) { while (!withContext(Dispatchers.Main) { check() }) delay(100); true } != true)
                error("$label: " + withContext(Dispatchers.Main) { "state=${controller.playbackState}, playWhenReady=${controller.playWhenReady}, playing=${controller.isPlaying}, position=${controller.currentPosition}, notice=${controller.currentMediaItem?.mediaMetadata?.extras?.getString("liveNotice")}, error=${controller.playerError?.errorCodeName}" })
        }
        try {
            withContext(Dispatchers.IO) {
                library.saveSources(listOf(source))
                check(repositories.edit().putStringSet("enabled_origins", enabled.orEmpty() + source.origin).commit())
            }
            withContext(Dispatchers.Main) { controller.addListener(listener); controller.pause(); controller.stop(); controller.clearMediaItems() }
            val started = android.os.SystemClock.elapsedRealtime()
            start("fallback", backup = true)
            await("stalled URL fallback", 25) { controller.currentMediaItem?.mediaMetadata?.extras?.getString("line") == "备用线" && controller.isPlaying && controller.currentPosition > 500 }
            val recoveredMs = android.os.SystemClock.elapsedRealtime() - started
            assertFalse(withContext(Dispatchers.Main) { notices.any { it.contains("重新定位") } })
            activity = instrumentation.startActivitySync(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
            withContext(Dispatchers.Main) { activity!!.setContent { androidx.tv.material3.MaterialTheme { PlaybackScreen(controller, {}, 0, {}, {}) } } }
            start("stop")
            instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_LEFT)
            awaitScreen("controls visible before hide") { it.contains("线路") }
            instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
            awaitScreen("controls hidden by Back") { !it.contains("线路") }
            await("no backup stops", 25) { !controller.playWhenReady && controller.playbackState == Player.STATE_IDLE && controller.currentMediaItem?.mediaMetadata?.extras?.getString("liveNotice")?.contains("直播未能自动恢复") == true }
            awaitScreen("stop prompt and controls visible") { it.contains("直播未能自动恢复") && it.contains("线路") }
            instrumentation.uiAutomation.takeScreenshot()?.let { bitmap -> File(context.filesDir, "live-buffer-stopped.png").outputStream().use { bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) } }
            withContext(Dispatchers.Main) { activity!!.finish(); activity = null }
            val count = requests["/stop.m3u8"]?.get()
            delay(2000); assertEquals(count, requests["/stop.m3u8"]?.get())
            start("paused")
            await("paused fixture buffering", 8) { controller.playbackState == Player.STATE_BUFFERING }
            withContext(Dispatchers.Main) { controller.pause() }
            delay(17_000)
            assertTrue(withContext(Dispatchers.Main) { notices.isEmpty() && !controller.playWhenReady })
            start("vod", domain = "vod")
            await("VOD fixture buffering", 8) { controller.playbackState == Player.STATE_BUFFERING }
            delay(17_000)
            assertTrue(withContext(Dispatchers.Main) { notices.isEmpty() && controller.currentMediaItem?.mediaMetadata?.extras?.getString("domain") == "vod" })
            File(context.filesDir, "live-buffer-verification.json").writeText(JSONObject().put("actualService", true)
                .put("realMonotonicTimeoutSeconds", 15).put("startupSkippedSameUrlReset", true).put("startupRecoveryIncludingWatchdogMs", recoveredMs)
                .put("noBackupStops", true).put("noEndlessRequests", true).put("pausedNotRecovered", true).put("vodNotRecovered", true)
                .put("hiddenControlsRevealOnBufferNotice", true)
                .put("fixture", "Empty HLS without player error and an owned WAV backup").toString(2))
        } finally {
            withContext(Dispatchers.Main) { activity?.finish(); controller.removeListener(listener); controller.pause(); controller.stop(); controller.clearMediaItems(); controller.release() }
            server.close(); worker.join(1000)
            withContext(Dispatchers.IO) {
                ids.forEach(library::deleteHistory)
                library.deleteSource(source.id)
                val edit = repositories.edit()
                if (enabled == null) edit.remove("enabled_origins") else edit.putStringSet("enabled_origins", enabled)
                check(edit.commit())
            }
        }
    }
}
