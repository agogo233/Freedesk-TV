package com.freedesk.tv

import android.content.ComponentName
import android.content.Intent
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import androidx.media3.session.SessionCommand
import androidx.media3.ui.PlayerView
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.TimeUnit

@RunWith(AndroidJUnit4::class)
class LiveFallbackDeviceTest {
    @Test fun failedLineSwitchesAndAllFailedStopsAfterThreeUrls() = runBlocking {
        val inst = InstrumentationRegistry.getInstrumentation()
        val context = inst.targetContext
        val bytes = ownedVideoFixture(context, 65).readBytes()
        val stallInitialLine = java.util.concurrent.atomic.AtomicBoolean(false)
        val server = OwnedMediaHttpServer { request ->
            if (request.path in setOf("/good.mp4", "/probe.mp4"))
                OwnedMediaHttpServer.Reply(bytes, headers = mapOf("Content-Type" to "video/mp4"))
            else if (request.path == "/missing.m3u8" && stallInitialLine.get()) OwnedMediaHttpServer.Reply(
                "#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:60\n#EXT-X-MEDIA-SEQUENCE:0\n".toByteArray())
            else if (request.path == "/denied.mp4") OwnedMediaHttpServer.Reply(byteArrayOf(), code = 403)
            else OwnedMediaHttpServer.Reply(byteArrayOf(), code = 404)
        }
        val requests = server.requests
        val future = withContext(Dispatchers.Main) { MediaController.Builder(context, SessionToken(context, ComponentName(context, PlaybackService::class.java))).buildAsync() }
        val controller = withContext(Dispatchers.IO) { future.get(10, TimeUnit.SECONDS) }
        val library = (context.applicationContext as FreedeskApplication).library
        val prefs = context.getSharedPreferences("repository-scope", android.content.Context.MODE_PRIVATE)
        val prior = prefs.getStringSet("enabled_origins", null)?.toSet()
        val source = Source("owned-routes-${java.util.UUID.randomUUID()}", "本地线路测试", server.url + "/list.m3u", -1)
        fun channel(id: String, paths: List<String>) = Media(id, source.id, id, "换线验证", domain = "live",
            lines = paths.mapIndexed { index, path -> PlayLine("线路 ${index + 1}", listOf(Episode("同一频道", "${server.url}/$path"))) })
        suspend fun start(media: Media) = withContext(Dispatchers.Main) {
            controller.setMediaItem(livePlaybackItem(media, media.lines.first().episodes.first(), media.lines.first().name))
            controller.prepare(); controller.play()
        }
        suspend fun await(phase: String, check: () -> Boolean) {
            if (withTimeoutOrNull(15_000) { while (!withContext(Dispatchers.Main) { check() }) delay(100); true } != true) {
                val actual = withContext(Dispatchers.Main) {
                    "${controller.playbackState}/${controller.currentMediaItem?.mediaMetadata?.extras?.getString("line")}/${controller.playerError?.errorCodeName}"
                }
                error("$phase: actual=$actual, requests=${requests.map { it.path }}, routes=${LiveRouting.state.value}")
            }
        }
        val ids = listOf("live-fallback-success", "live-fallback-stop", "live-fallback-denied")
        var activity: MainActivity? = null
        try {
            withContext(Dispatchers.IO) {
                library.saveSources(listOf(source))
                check(prefs.edit().putStringSet("enabled_origins", prior.orEmpty() + source.origin).commit())
            }
            val screen = inst.startActivitySync(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
            activity = screen
            val firstChannel = channel(ids[0], listOf("missing.m3u8", "good.mp4", "probe.mp4"))
            val panel = mutableStateOf(false)
            withContext(Dispatchers.Main) { screen.setContent {
                androidx.tv.material3.MaterialTheme {
                    Box(Modifier.fillMaxSize()) {
                        AndroidView(factory = { PlayerView(it).apply { useController = false; player = controller } },
                            modifier = Modifier.fillMaxSize(), onRelease = { it.player = null })
                        if (panel.value) LiveRoutesPanel(firstChannel, source, controller, close = { panel.value = false })
                    }
                }
            } }
            start(firstChannel)
            await("initial fallback rendered") { controller.isPlaying && LiveRouting.state.value?.firstFrame == true }
            val stableFrom = android.os.SystemClock.elapsedRealtime()
            assertEquals("线路 2", withContext(Dispatchers.Main) { controller.currentMediaItem!!.mediaMetadata.extras!!.getString("line") })
            withContext(Dispatchers.Main) { panel.value = true }
            val labels = setOf("自动优选", "最快起播", "画质优先", "立即检测")
            fun readable(): Set<String> = buildSet {
                fun read(node: android.view.accessibility.AccessibilityNodeInfo?) {
                    if (node == null) return
                    try {
                        if (node.isVisibleToUser) node.text?.toString()?.let { add(it) }
                        repeat(node.childCount) { read(node.getChild(it)) }
                    } finally { node.recycle() }
                }
                inst.uiAutomation.clearCache()
                read(inst.uiAutomation.rootInActiveWindow)
            }
            withTimeout(10_000) { while (!readable().containsAll(labels)) delay(50) }
            inst.uiAutomation.takeScreenshot()?.let { bitmap ->
                File(context.filesDir, "live-routes-panel-753.png").outputStream().use {
                    bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)
                }
                bitmap.recycle()
            }
            inst.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
            await("remote closes panel without interrupting playback") { !panel.value && controller.isPlaying }
            val network = context.getSystemService(android.net.ConnectivityManager::class.java)
            val unmetered = network?.activeNetwork?.let { network.getNetworkCapabilities(it) }
                ?.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_NOT_METERED) == true
            val activeItem = withContext(Dispatchers.Main) { controller.currentMediaItem?.mediaId }
            if (unmetered) {
                withTimeout(45_000) { while (requests.none { it.path == "/probe.mp4" }) delay(100) }
                await("automatic probe result") { LiveRouting.state.value?.lines?.getOrNull(2)?.connection == "可连接" }
                assertEquals(activeItem, withContext(Dispatchers.Main) { controller.currentMediaItem?.mediaId })
            }
            delay((32_000L - (android.os.SystemClock.elapsedRealtime() - stableFrom)).coerceAtLeast(0))
            // The user-initiated full test measures the active line as well as alternatives.
            suspend fun click(label: String) {
                fun find(node: android.view.accessibility.AccessibilityNodeInfo?): android.view.accessibility.AccessibilityNodeInfo? {
                    if (node == null) return null
                    if (node.isVisibleToUser && node.text?.toString() == label) return node
                    for (index in 0 until node.childCount) find(node.getChild(index))?.let { return it }
                    return null
                }
                var node = withTimeout(5_000) {
                    var match: android.view.accessibility.AccessibilityNodeInfo? = null
                    while (match == null) {
                        inst.uiAutomation.clearCache()
                        match = find(inst.uiAutomation.rootInActiveWindow)
                        if (match == null) delay(40)
                    }
                    match
                }
                while (!node.isClickable) node = checkNotNull(node.parent)
                assertTrue(node.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK))
            }
            withContext(Dispatchers.Main) { panel.value = true }
            click("完整测速")
            click("暂停并测速")
            await("complete speed test shared the active-line sample") {
                !controller.playWhenReady && LiveRouting.state.value?.lines?.getOrNull(1)?.probe != null
            }
            withTimeout(8_000) { while ("测速完成，保持暂停" !in readable()) delay(40) }
            click("关闭测速")
            withTimeout(5_000) { while ("策略" !in readable()) delay(40) }
            inst.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
            await("line panel closed after complete speed test") { !panel.value && !controller.playWhenReady }
            withContext(Dispatchers.Main) { controller.play() }
            await("manual test kept the previous playback item") { controller.isPlaying && controller.currentMediaItem?.mediaId == activeItem }
            val goodRequests = requests.count { it.path == "/good.mp4" }
            val pending = withContext(Dispatchers.Main) {
                controller.sendCustomCommand(SessionCommand(LIVE_ROUTE_ACTION, android.os.Bundle.EMPTY), android.os.Bundle().apply {
                    putString("channel", ids[0]); putString("routes", LiveRouting.state.value?.routes)
                    putString("itemId", activeItem)
                    putString("operation", "select"); putString("value", "0")
                })
            }
            assertEquals("", withContext(Dispatchers.IO) { pending.get(5, TimeUnit.SECONDS).extras.getString("message") })
            await("manual selection remains locked after failure") { controller.playerError != null && LiveRouting.state.value?.locked == true }
            assertEquals("线路 1", withContext(Dispatchers.Main) { controller.currentMediaItem!!.mediaMetadata.extras!!.getString("line") })
            assertEquals(goodRequests, requests.count { it.path == "/good.mp4" })

            stallInitialLine.set(true)
            val stalledAt = android.os.SystemClock.elapsedRealtime()
            withContext(Dispatchers.Main) {
                val (line, episode) = liveRouteEntries(firstChannel).first()
                // Recreate an explicit retry of this line while retaining the earlier stable backup evidence.
                controller.setMediaItem(playbackItem(firstChannel, episode, line.name))
                controller.prepare(); controller.play()
            }
            await("recent stable backup shortens the stalled tune") {
                controller.currentMediaItem?.mediaMetadata?.extras?.getString("line") == "线路 2" && LiveRouting.state.value?.firstFrame == true
            }
            val warmRecoveryMs = android.os.SystemClock.elapsedRealtime() - stalledAt
            assertTrue("Stable backup recovery took $warmRecoveryMs ms", warmRecoveryMs in 7_500..14_500)
            val staleAction = withContext(Dispatchers.Main) {
                controller.sendCustomCommand(SessionCommand(LIVE_ROUTE_ACTION, android.os.Bundle.EMPTY), android.os.Bundle().apply {
                    putString("channel", ids[0]); putString("routes", LiveRouting.state.value?.routes)
                    putString("itemId", activeItem); putString("operation", "select"); putString("value", "0")
                })
            }
            assertTrue(withContext(Dispatchers.IO) { staleAction.get(5, TimeUnit.SECONDS).extras.getString("message").orEmpty().contains("线路已变化") })
            assertFalse(LiveRouting.state.value?.locked == true)
            start(channel(ids[1], (1..4).map { "bad$it.mp4" }))
            await("fallback stops after three lines") { controller.playerError != null && controller.currentMediaItem?.mediaMetadata?.extras?.getString("line") == "线路 3" }
            delay(500)
            assertFalse(requests.any { it.path == "/bad4.mp4" })
            withContext(Dispatchers.Main) { assertFalse(controller.isPlaying); assertEquals(Player.STATE_IDLE, controller.playbackState) }
            start(channel(ids[2], listOf("denied.mp4", "must-not-try.mp4")))
            await("authorization rejection keeps the current line") {
                controller.playerError != null && LiveRouting.state.value?.message?.contains("拒绝访问") == true
            }
            assertEquals(1, requests.count { it.path == "/denied.mp4" })
            assertFalse(requests.any { it.path == "/must-not-try.mp4" })
            File(context.filesDir, "live-fallback-verification.json").writeText(JSONObject()
                .put("failedFirstLineRecovered", true).put("allFailedStopsAt", 3).put("fourthUrlRequested", false)
                .put("manualLockMaintainedAfterFailure", true).put("actualFirstFrame", true)
                .put("authorizationRejectionDidNotTryAlternate", true)
                .put("completeSpeedTestSharesTransportEvidence", true)
                .put("startupRecoveryWithStableBackupAndFirstFrameMs", warmRecoveryMs)
                .put("staleItemCommandRejected", true)
                .put("remoteClosesLinePanel", true).put("automaticProbeDuringHealthyPlayback", unmetered).toString(2))
        } finally {
            withContext(Dispatchers.Main) {
                activity?.setContent {}
                controller.pause(); controller.stop(); controller.clearMediaItems(); controller.release()
                activity?.finish()
            }
            server.close()
            delay(300)
            withContext(Dispatchers.IO) {
                ids.forEach(library::deleteHistory)
                library.deleteSource(source.id)
                val edit = prefs.edit()
                if (prior == null) edit.remove("enabled_origins") else edit.putStringSet("enabled_origins", prior)
                check(edit.commit())
            }
        }
    }

    @Test fun hlsTransportSampleChoosesBoundedRepresentativeVariant() = runBlocking {
        val master = ("#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=9000000,RESOLUTION=3840x2160\n/large.m3u8\n" +
            "#EXT-X-STREAM-INF:BANDWIDTH=800000,RESOLUTION=1280x720\n/small.m3u8\n#" + " ".repeat(120 * 1024) + "\n").toByteArray()
        OwnedMediaHttpServer { request ->
            when (request.path) {
                "/master.m3u8" -> OwnedMediaHttpServer.Reply(master)
                "/small.m3u8" -> OwnedMediaHttpServer.Reply("#EXTM3U\n#EXTINF:4,\n/sample.ts\n".toByteArray())
                "/sample.ts" -> OwnedMediaHttpServer.Reply(ByteArray(512 * 1024) { 1 })
                else -> OwnedMediaHttpServer.Reply(byteArrayOf(), code = 404)
            }
        }.use { server ->
            val sample = requireNotNull(LiveSpeed.measure(server.url + "/master.m3u8").sample)
            assertTrue(sample.segment)
            assertEquals(720, sample.declaredHeight)
            assertTrue(sample.bytes > 0 && sample.bytes + master.size <= LiveSpeed.TOTAL_BYTES)
            assertEquals(listOf("/master.m3u8", "/small.m3u8", "/sample.ts"), server.requests.map { it.path })
        }
    }
}
