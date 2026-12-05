@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
package com.freedesk.tv

import android.content.ComponentName
import android.content.Intent
import android.os.Bundle
import androidx.activity.compose.setContent
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.session.*
import androidx.media3.ui.PlayerView
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.util.concurrent.TimeUnit

class PlaybackLoadTimingDeviceTest {
    private val inst get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = inst.targetContext
    @Test fun foreignSnapshotsAndEvictedCallbacksCannotBecomeCurrentFacts() {
        val log = PlaybackLoadTiming()
        log.start("old", true); log.resolved("old", 900, true); log.selected("old", 1000); log.frame("old", 1400)
        log.loaded("old", 8192, 200); log.error("old")
        val snapshot = log.snapshot("old").apply { putString("nativeMediaId", "old") }
        assertEquals(400, snapshot.getLong("selectedToFirstFrameMs"))
        assertTrue(measuredLoadInfo(snapshot, "new").single().contains("尚无当前媒体记录"))
        log.frame("old", 5000); assertEquals(400, log.snapshot("old").getLong("selectedToFirstFrameMs"))
        repeat(65) { log.start("new-$it") }
        log.frame("old", 9999); log.loaded("old", 8192, 300)
        assertFalse(log.snapshot("old").getBoolean("loadTimingKnown"))
        File(context.filesDir, "playback-load-contract.json").writeText(JSONObject().put("status", "passed")
            .put("foreignMediaSnapshotHidden", true).put("firstFrameNotOverwrittenBySurfaceRedraw", true)
            .put("boundedTo64Items", true).put("evictedCallbacksIgnored", true).toString(2))
    }

    @Test fun realT4ResolutionAndMediaLoadDelaysAreSeparateAndResetOnSwitch() = runBlocking<Unit> {
        val app = context.applicationContext as FreedeskApplication
        val sourceId = "owned-load-stage-source"; assertNull(app.library.source(sourceId))
        val file = withContext(Dispatchers.Default) { ownedVideoFixture(context) }; val bytes = file.readBytes()
        val pending = withContext(Dispatchers.Main) { MediaController.Builder(context, SessionToken(context, ComponentName(context, PlaybackService::class.java))).buildAsync() }
        val player = withContext(Dispatchers.IO) { pending.get(10, TimeUnit.SECONDS) }
        val activity = inst.startActivitySync(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
        val media = Media("owned-load-stage-media", sourceId, "owned", "自有加载阶段")
        val samples = JSONArray(); var mediaUrl = ""
        suspend fun stats(): Bundle {
            val result = withContext(Dispatchers.Main) { player.sendCustomCommand(SessionCommand(PLAYBACK_DIAGNOSTICS, Bundle.EMPTY), Bundle.EMPTY) }
            return withContext(Dispatchers.IO) { result.get(5, TimeUnit.SECONDS) }.extras
        }
        suspend fun await(check: (Bundle) -> Boolean): Bundle = withTimeout(12_000) {
            while (true) { val snapshot = stats(); if (check(snapshot)) return@withTimeout snapshot; delay(40) }
            @Suppress("UNREACHABLE_CODE") Bundle()
        }
        fun sample(name: String, snapshot: Bundle) { samples.put(JSONObject().put("case", name)
            .put("sourceResolutionMs", snapshot.getLong("sourceResolutionMs", -1))
            .put("selectedToFirstFrameMs", snapshot.getLong("selectedToFirstFrameMs", -1))
            .put("completedLoadBytes", snapshot.getLong("completedLoadBytes"))
            .put("completedLoadDurationMs", snapshot.getLong("completedLoadDurationMs"))
            .put("completedLoads", snapshot.getInt("completedLoads")).put("errors", snapshot.getInt("mediaLoadErrors"))) }
        try {
            withContext(Dispatchers.Main) { activity.setContent { AndroidView(factory = { PlayerView(it).apply { this.player = player; useController = false } }, onRelease = { it.player = null }) } }
            OwnedMediaHttpServer { request ->
                if (request.path.startsWith("/api")) {
                    Thread.sleep(350)
                    OwnedMediaHttpServer.Reply(JSONObject().put("parse", 0).put("url", mediaUrl).toString().toByteArray())
                } else {
                    Thread.sleep(220)
                    if (request.path.startsWith("/bad")) OwnedMediaHttpServer.Reply(byteArrayOf(), 404)
                    else OwnedMediaHttpServer.Reply(bytes, headers = mapOf("Content-Type" to "video/mp4"))
                }
            }.use { server ->
                mediaUrl = "${server.url}/parsed.mp4"
                app.library.saveSources(listOf(Source(sourceId, "自有解析阶段", "${server.url}/api", 4)))
                val parsed = playbackItem(media, Episode("自有解析", "owned-play-id"), "自有")
                withContext(Dispatchers.Main) { player.setMediaItem(parsed); player.prepare(); player.play() }
                val first = await { it.getString("nativeMediaId") == parsed.mediaId && it.getLong("selectedToFirstFrameMs", -1) >= 0 && it.getLong("completedLoadBytes") > 0 }
                assertTrue(first.getBoolean("sourceResolutionRequired")); assertTrue(first.getLong("sourceResolutionMs") >= 350)
                assertTrue(first.getLong("selectedToFirstFrameMs") >= 220); assertTrue(first.getLong("completedLoadDurationMs") >= 220)
                sample("T4-parser-and-video", first)
                val directMedia = media.copy(sourceId = "local")
                val direct = playbackItem(directMedia, Episode("自有直连", "${server.url}/direct.mp4"))
                withContext(Dispatchers.Main) { player.setMediaItem(direct); player.prepare(); player.play() }
                val second = await { it.getString("nativeMediaId") == direct.mediaId && it.getLong("selectedToFirstFrameMs", -1) >= 0 && it.getLong("completedLoadBytes") > 0 }
                assertFalse(second.getBoolean("sourceResolutionRequired")); assertEquals(0, second.getLong("sourceResolutionMs")); assertEquals(0, second.getInt("mediaLoadErrors"))
                assertTrue(measuredLoadInfo(first, direct.mediaId).single().contains("尚无当前媒体记录"))
                sample("direct-next-item", second)
                val failed = playbackItem(directMedia, Episode("自有失败", "${server.url}/bad.mp4"))
                withContext(Dispatchers.Main) { player.setMediaItem(failed); player.prepare(); player.play() }
                val third = await { it.getString("nativeMediaId") == failed.mediaId && it.getInt("mediaLoadErrors") > 0 }
                assertEquals(-1, third.getLong("selectedToFirstFrameMs")); assertEquals(0, third.getInt("completedLoads")); sample("failed-load-no-stale-first-frame", third)
                File(context.filesDir, "playback-load-service.json").writeText(JSONObject().put("status", "passed").put("samples", samples)
                    .put("realPlaybackService", true).put("ownedT4AndVideoOnly", true).put("thirdPartyExecuted", false)
                    .put("stageTimesNotBandwidth", true).put("switchDoesNotReuseOldMetrics", true).toString(2))
            }
        } finally {
            withContext(Dispatchers.Main) { activity.setContent { } }
            inst.waitForIdleSync()
            withContext(Dispatchers.Main) { player.pause(); player.stop(); player.clearMediaItems(); player.release(); activity.finish() }
            delay(300); app.library.deleteSource(sourceId); app.library.deleteHistory(media.id); file.delete()
        }
    }
}
