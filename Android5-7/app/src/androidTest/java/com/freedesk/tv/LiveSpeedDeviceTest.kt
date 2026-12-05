@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
package com.freedesk.tv

import android.content.ComponentName
import android.content.Intent
import android.os.SystemClock
import android.view.KeyEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.compose.runtime.*
import androidx.media3.session.*
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.util.concurrent.TimeUnit

class LiveSpeedDeviceTest {
    private val inst get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = inst.targetContext
    @Test fun oneDeadlineCoversAllPlaylistRequests() = runBlocking<Unit> {
        OwnedMediaHttpServer { request ->
            Thread.sleep(1400)
            val index = request.path.removePrefix("/").substringBefore('.').toInt()
            OwnedMediaHttpServer.Reply(if (index == 3) ByteArray(8192) { 0x47 }
                else "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=1\n${index + 1}.m3u8\n".toByteArray())
        }.use { server ->
            val started = SystemClock.elapsedRealtime()
            assertEquals("超过5秒，已停止", LiveSpeed.measure(server.url + "/0.m3u8").message)
            val elapsed = SystemClock.elapsedRealtime() - started
            assertTrue("single deadline: $elapsed", elapsed in 4800..5600)
            File(context.filesDir, "live-speed-deadline.json").writeText(JSONObject().put("status", "passed")
                .put("sharedDeadlineMs", elapsed).put("requests", server.requests.size).toString(2))
        }
    }
    @Test fun cancellingAnActiveBodyReadClosesTheSocket() = runBlocking<Unit> {
        java.net.ServerSocket(0, 2, java.net.InetAddress.getByName("127.0.0.1")).use { server ->
            val sent = CompletableDeferred<Unit>(); val disconnected = CompletableDeferred<Boolean>()
            val worker = kotlin.concurrent.thread(isDaemon = true) {
                server.accept().use { socket ->
                    socket.soTimeout = 3000
                    val input = socket.getInputStream().bufferedReader()
                    while (!input.readLine().isNullOrBlank()) { }
                    socket.getOutputStream().apply { write("HTTP/1.1 200 OK\r\nContent-Length: 1048576\r\n\r\n12345678".toByteArray()); flush() }
                    sent.complete(Unit)
                    disconnected.complete(runCatching { input.read() == -1 }.getOrDefault(false))
                }
            }
            val sample = async { LiveSpeed.measure("http://127.0.0.1:${server.localPort}/slow-body") }
            withTimeout(2000) { sent.await() }; delay(100)
            sample.cancelAndJoin()
            assertTrue(withTimeout(1500) { disconnected.await() }); worker.join(500)
        }
    }

    @Test fun resultsCanBeReadByRemoteAt540DpAndDoubleFontScale() = runBlocking<Unit> {
        val app = context.applicationContext as FreedeskApplication; val id = "owned-speed-viewport"
        assertNull(app.library.source(id))
        OwnedMediaHttpServer { OwnedMediaHttpServer.Reply(ByteArray(8192) { 0x47 }) }.use { server ->
            val source = Source(id, "自有测速布局", server.url + "/list.m3u", -1)
            val media = Media("speed-layout", id, "layout", "自有布局频道", domain = "live", lines = (1..24).map {
                PlayLine("自有线路$it", listOf(Episode("直播", server.url + "/$it.ts"))) })
            val activity = inst.startActivitySync(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
            val shown = mutableStateOf(true); val scale = mutableFloatStateOf(2f)
            val density = context.resources.displayMetrics.heightPixels / 540f
            val restoreRepositoryScope = enableSpeedFixture(source)
            try {
                app.library.saveSources(listOf(source)); inst.setInTouchMode(false)
                withContext(Dispatchers.Main) { activity.setContent { androidx.tv.material3.MaterialTheme {
                    CompositionLocalProvider(androidx.compose.ui.platform.LocalDensity provides androidx.compose.ui.unit.Density(density, scale.floatValue)) {
                        if (shown.value) LiveSpeedPanel(media, source, null) { shown.value = false }
                    }
                } } }
                for (font in listOf(2f, 1f)) {
                    withContext(Dispatchers.Main) { scale.floatValue = font; shown.value = true }
                    waitText("开始测速"); delay(200)
                    waitFocus("开始测速")
                    inst.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_CENTER)
                    waitText("测速完成，保持暂停")
                    val root = android.graphics.Rect().also { inst.uiAutomation.rootInActiveWindow.getBoundsInScreen(it) }
                    for (label in listOf("开始测速", "关闭测速")) {
                        val node = nodes(inst.uiAutomation.rootInActiveWindow).first { it.text?.toString() == label }
                        assertTrue(root.contains(android.graphics.Rect().also(node::getBoundsInScreen)))
                    }
                    inst.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_UP); delay(200)
                    waitFocus("自有线路")
                    inst.uiAutomation.takeScreenshot().also { bitmap ->
                        File(context.filesDir, "live-speed-${font.toInt()}.png").outputStream().use { bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }; bitmap.recycle()
                    }
                    inst.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
                    withTimeout(2000) { while (shown.value) delay(20) }
                }
                assertEquals(48, server.requests.size)
                File(context.filesDir, "live-speed-viewport.json").writeText(JSONObject().put("status", "passed")
                    .put("logicalHeightDp", 540).put("fontScales", "1,2").put("remoteReadsResultsAndBackCloses", true)
                    .put("fixedActionsFullyVisible", true).put("actual4kTvVerified", false).toString(2))
            } finally {
                restoreRepositoryScope()
                withContext(Dispatchers.Main) { activity.setContent {} }; inst.waitForIdleSync()
                withContext(Dispatchers.Main) { activity.finish() }; app.library.deleteSource(id)
            }
        }
    }
    @Test fun boundedDirectAndHlsSampleTheMediaRatherThanPlaylist() = runBlocking<Unit> {
        OwnedMediaHttpServer { request -> when (request.path) {
            "/master.m3u8" -> OwnedMediaHttpServer.Reply("#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=1000\nmedia.m3u8\n".toByteArray())
            "/media.m3u8" -> OwnedMediaHttpServer.Reply("#EXTM3U\n#EXTINF:5,\nsegment.ts\n".toByteArray())
            "/empty.m3u8" -> OwnedMediaHttpServer.Reply("#EXTM3U\n".toByteArray())
            "/bad" -> OwnedMediaHttpServer.Reply("<html><body>Error</body></html>".toByteArray())
            "/404" -> OwnedMediaHttpServer.Reply(byteArrayOf(), 404)
            else -> OwnedMediaHttpServer.Reply(ByteArray(1024 * 1024) { 0x47 })
        } }.use { server ->
            val direct = LiveSpeed.measure(server.url + "/direct.ts").sample!!
            assertEquals(LiveSpeed.SAMPLE_BYTES, direct.bytes); assertFalse(direct.segment)
            val hls = LiveSpeed.measure(server.url + "/master.m3u8").sample!!
            assertEquals(LiveSpeed.SAMPLE_BYTES, hls.bytes); assertTrue(hls.segment)
            assertTrue(server.requests.any { it.path == "/segment.ts" })
            assertNull(LiveSpeed.measure(server.url + "/empty.m3u8").sample)
            assertNull(LiveSpeed.measure(server.url + "/bad").sample)
            assertEquals("HTTP 404", LiveSpeed.measure(server.url + "/404").message)
            assertNull(LiveSpeed.measure("udp://127.0.0.1:9999").sample)
            File(context.filesDir, "live-speed-transport.json").writeText(JSONObject().put("status", "passed")
                .put("sampleBytes", hls.bytes).put("hlsMasterAndMediaFollowed", true).put("htmlNotMedia", true)
                .put("unsupportedProtocolNoRequest", true).put("realCredentialsUsed", false).toString(2))
        }
    }

    @Test fun hlsProbeSkipsGapsAndPreloadsAndReadsOnlyTheDeclaredRange() = runBlocking<Unit> {
        val rangePlaylist = "#EXTM3U\n#EXT-X-TARGETDURATION:4\n" +
            "#EXTINF:4,\n#EXT-X-BYTERANGE:4096@8192\n/combined.ts\n" +
            "#EXTINF:4,\n#EXT-X-BYTERANGE:2048\n/combined.ts\n#EXTINF:4,\n#EXT-X-GAP\n/gap.ts\n"
        val partsPlaylist = "#EXTM3U\n#EXT-X-TARGETDURATION:4\n#EXT-X-PART-INF:PART-TARGET=1\n" +
            "#EXT-X-PART:DURATION=1,URI=\"/part.ts\"\n#EXT-X-PART:DURATION=1,URI=\"/gap.ts\",GAP=YES\n" +
            "#EXT-X-PRELOAD-HINT:TYPE=PART,URI=\"/not-ready.ts\"\n"
        OwnedMediaHttpServer { request -> when (request.path) {
            "/range.m3u8" -> OwnedMediaHttpServer.Reply(rangePlaylist.toByteArray())
            "/parts.m3u8" -> OwnedMediaHttpServer.Reply(partsPlaylist.toByteArray())
            "/bad-range.m3u8" -> OwnedMediaHttpServer.Reply(rangePlaylist.replace("/combined.ts", "/ignored.ts").toByteArray())
            "/ignored.ts" -> OwnedMediaHttpServer.Reply(ByteArray(4096), 206, mapOf("Content-Range" to "bytes 0-4095/32768"))
            "/combined.ts", "/part.ts" -> OwnedMediaHttpServer.Reply(ByteArray(32768) { 0x47 })
            else -> OwnedMediaHttpServer.Reply(byteArrayOf(), 404)
        } }.use { server ->
            val ranged = checkNotNull(LiveSpeed.measure(server.url + "/range.m3u8").sample)
            assertTrue(ranged.segment)
            assertEquals(2048, ranged.bytes)
            assertEquals("bytes=12288-14335", server.requests.single { it.path == "/combined.ts" }.headers["range"])
            assertTrue(checkNotNull(LiveSpeed.measure(server.url + "/parts.m3u8").sample).segment)
            assertNull(LiveSpeed.measure(server.url + "/bad-range.m3u8").sample)
            assertEquals(listOf("/range.m3u8", "/combined.ts", "/parts.m3u8", "/part.ts", "/bad-range.m3u8", "/ignored.ts"),
                server.requests.map { it.path })
        }
    }

    @Test fun redirectsAndHlsChildrenDropFakePrivateHeadersPermanently() = runBlocking<Unit> {
        var origin = ""
        OwnedMediaHttpServer { OwnedMediaHttpServer.Reply("#EXTM3U\n#EXTINF:5,\n$origin/final.ts\n".toByteArray()) }.use { foreign ->
            OwnedMediaHttpServer { request -> when (request.path) {
                "/redirect" -> OwnedMediaHttpServer.Reply(byteArrayOf(), 302, mapOf("Location" to foreign.url + "/child"))
                "/root.m3u8" -> OwnedMediaHttpServer.Reply("#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=1\n${foreign.url}/child\n".toByteArray())
                else -> OwnedMediaHttpServer.Reply(ByteArray(8192) { 0x47 })
            } }.use { local ->
                origin = local.url
                val fake = mapOf("Authorization" to "Bearer dummy-speed-only", "Cookie" to "dummy=speed-only", "X-Secret" to "dummy", "User-Agent" to "Owned-Speed-Test")
                assertNotNull(LiveSpeed.measure(local.url + "/redirect", fake).sample)
                assertNotNull(LiveSpeed.measure(local.url + "/root.m3u8", fake).sample)
                assertEquals(2, foreign.requests.size)
                for (request in foreign.requests + local.requests.filter { it.path == "/final.ts" }) {
                    assertNull(request.headers["authorization"]); assertNull(request.headers["cookie"]); assertNull(request.headers["x-secret"])
                    assertEquals("Owned-Speed-Test", request.headers["user-agent"])
                }
                assertEquals("Bearer dummy-speed-only", local.requests.first().headers["authorization"])
                File(context.filesDir, "live-speed-headers.json").writeText(JSONObject().put("status", "passed")
                    .put("crossOriginRedirectAndHlsDropPrivateHeaders", true).put("returnToOriginDoesNotRestorePrivateHeaders", true)
                    .put("dummyCredentialsOnly", true).toString(2))
            }
        }
    }

    @Test fun cancellationAndReadDeadlineStopWaiting() = runBlocking<Unit> {
        OwnedMediaHttpServer { Thread.sleep(10_000); OwnedMediaHttpServer.Reply(ByteArray(8192)) }.use { server ->
            val job = async { LiveSpeed.measure(server.url + "/cancel") }
            withTimeout(2000) { while (server.requests.isEmpty()) delay(10) }
            val start = SystemClock.elapsedRealtime(); job.cancelAndJoin(); val cancelMs = SystemClock.elapsedRealtime() - start
            assertTrue(SystemClock.elapsedRealtime() - start < 1000)
            val timeoutStart = SystemClock.elapsedRealtime()
            assertNull(LiveSpeed.measure(server.url + "/timeout").sample)
            val elapsed = SystemClock.elapsedRealtime() - timeoutStart
            assertTrue("bounded timeout: $elapsed", elapsed < 5500)
            File(context.filesDir, "live-speed-cancel.json").writeText(JSONObject().put("status", "passed")
                .put("cancelJoinMs", cancelMs).put("timeoutMs", elapsed).toString(2))
        }
    }

    @Test fun panelDoesNotProbeUntilRequestedAndResumingPlaybackCancels() = runBlocking<Unit> {
        val app = context.applicationContext as FreedeskApplication
        val id = "owned-live-speed-panel"; assertNull(app.library.source(id))
        var activity: MainActivity? = null; var player: MediaController? = null
        OwnedMediaHttpServer { request -> if (request.path == "/slow.ts") Thread.sleep(10_000)
            OwnedMediaHttpServer.Reply(ByteArray(8192) { 0x47 }) }.use { server ->
            val source = Source(id, "自有测速来源", server.url + "/list.m3u", -1)
            val media = Media("speed-channel", id, "speed", "自有测速频道", domain = "live", lines = listOf(
                PlayLine("自有快线", listOf(Episode("直播", server.url + "/fast.ts"))),
                PlayLine("自有慢线", listOf(Episode("直播", server.url + "/slow.ts")))))
            val restoreRepositoryScope = enableSpeedFixture(source)
            try {
                app.library.saveSources(listOf(source))
                val future = withContext(Dispatchers.Main) { MediaController.Builder(context, SessionToken(context, ComponentName(context, PlaybackService::class.java))).buildAsync() }
                val controller = withContext(Dispatchers.IO) { future.get(10, TimeUnit.SECONDS) }; player = controller
                withContext(Dispatchers.Main) { controller.stop(); controller.clearMediaItems(); controller.playWhenReady = true }
                val screen = inst.startActivitySync(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
                activity = screen
                val shown = mutableStateOf(true)
                withContext(Dispatchers.Main) { screen.setContent { androidx.tv.material3.MaterialTheme {
                    if (shown.value) LiveSpeedPanel(media, source, controller) { shown.value = false }
                } } }
                waitText("暂停并测速"); delay(200); assertTrue(server.requests.isEmpty())
                tap("暂停并测速")
                withTimeout(4000) { while (server.requests.none { it.path == "/slow.ts" }) delay(30) }
                assertFalse(withContext(Dispatchers.Main) { controller.playWhenReady })
                withContext(Dispatchers.Main) { controller.play() }
                waitText("已恢复播放，测速已停止"); waitText("暂停并测速")
                assertTrue(withContext(Dispatchers.Main) { controller.playWhenReady })
                tap("关闭测速"); withTimeout(2000) { while (shown.value) delay(20) }
                assertTrue(withContext(Dispatchers.Main) { controller.playWhenReady })
                withContext(Dispatchers.Main) { shown.value = true }
                waitText("暂停并测速"); tap("暂停并测速")
                withTimeout(4000) { while (server.requests.count { it.path == "/slow.ts" } < 2) delay(30) }
                app.library.deleteSource(id)
                waitText("来源已变更或停用，请重新打开"); waitText("开始测速")
                assertFalse(withContext(Dispatchers.Main) { controller.playWhenReady })
                tap("关闭测速"); withTimeout(2000) { while (shown.value) delay(20) }
                assertFalse(withContext(Dispatchers.Main) { controller.playWhenReady })
                File(context.filesDir, "live-speed-panel.json").writeText(JSONObject().put("status", "passed")
                    .put("openDoesNotProbeOrPause", true).put("explicitTouchStartPauses", true)
                    .put("resumeCancelsProbe", true).put("sourceRevocationCancelsProbe", true)
                    .put("closeDoesNotChangePlayback", true).toString(2))
            } finally {
                restoreRepositoryScope()
                withContext(Dispatchers.Main) { activity?.setContent {}; player?.pause(); player?.clearMediaItems(); player?.release(); activity?.finish() }
                app.library.deleteSource(id)
            }
        }
    }
    private fun enableSpeedFixture(source: Source): () -> Unit {
        val preferences = context.getSharedPreferences("repository-scope", 0)
        val prior = preferences.getStringSet("enabled_origins", null)?.toSet()
        val legacy = preferences.getString("origin", null)
        check(preferences.edit().putStringSet("enabled_origins", (prior ?: setOfNotNull(legacy)) + source.origin).commit())
        return {
            val edit = preferences.edit()
            if (prior == null) edit.remove("enabled_origins") else edit.putStringSet("enabled_origins", prior)
            check(edit.commit())
        }
    }

    private fun nodes(node: AccessibilityNodeInfo?): List<AccessibilityNodeInfo> = if (node == null) emptyList() else listOf(node) + (0 until node.childCount).flatMap { nodes(node.getChild(it)) }
    private fun label(node: AccessibilityNodeInfo): String = node.text?.toString() ?: node.contentDescription?.toString()
        ?: (0 until node.childCount).joinToString(" ") { node.getChild(it)?.let(::label).orEmpty() }
    private suspend fun waitFocus(value: String) {
        withTimeout(6000) { while (true) {
            inst.uiAutomation.clearCache()
            if (nodes(inst.uiAutomation.rootInActiveWindow).any { it.isFocused && label(it).contains(value) }) return@withTimeout
            delay(40)
        } }
    }
    private suspend fun waitText(value: String) { withTimeout(8000) { while (nodes(inst.uiAutomation.rootInActiveWindow).none { it.text?.toString() == value }) delay(40) } }
    private suspend fun tap(value: String) {
        waitText(value)
        val node = nodes(inst.uiAutomation.rootInActiveWindow).first { it.text?.toString() == value }
        val bounds = android.graphics.Rect().also(node::getBoundsInScreen)
        val time = SystemClock.uptimeMillis()
        for (action in listOf(android.view.MotionEvent.ACTION_DOWN, android.view.MotionEvent.ACTION_UP)) {
            val event = android.view.MotionEvent.obtain(time, SystemClock.uptimeMillis(), action, bounds.exactCenterX(), bounds.exactCenterY(), 0)
            event.source = android.view.InputDevice.SOURCE_TOUCHSCREEN; inst.uiAutomation.injectInputEvent(event, true); event.recycle()
        }
    }
}
