@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
package com.freedesk.tv

import android.content.ComponentName
import android.content.Intent
import android.graphics.Bitmap
import android.os.Bundle
import android.os.SystemClock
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

class PlaybackPrefixDeviceTest {
    @Test fun actualT4AndOwnedDexPrefixDirectAndApprovedWebAllRenderVideo() = runBlocking<Unit> {
        val inst = InstrumentationRegistry.getInstrumentation(); val context = inst.targetContext
        val app = context.applicationContext as FreedeskApplication
        val video = withContext(Dispatchers.Default) { ownedVideoFixture(context) }; val bytes = video.readBytes()
        val activity = inst.startActivitySync(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
        val pending = withContext(Dispatchers.Main) { MediaController.Builder(context, SessionToken(context, ComponentName(context, PlaybackService::class.java))).buildAsync() }
        val player = withContext(Dispatchers.IO) { pending.get(10, TimeUnit.SECONDS) }
        val artifacts = RuntimeArtifacts(context); val sources = mutableListOf<Source>(); val ids = mutableListOf<String>(); val samples = JSONArray()
        var rootUrl = ""; var fixtureSha = ""
        suspend fun stats(): Bundle {
            val pendingStats = withContext(Dispatchers.Main) { player.sendCustomCommand(SessionCommand(PLAYBACK_DIAGNOSTICS, Bundle.EMPTY), Bundle.EMPTY) }
            return withContext(Dispatchers.IO) { pendingStats.get(5, TimeUnit.SECONDS) }.extras
        }
        try {
            withContext(Dispatchers.Main) { activity.setContent { AndroidView(factory = { PlayerView(it).apply { this.player = player; useController = false } }, onRelease = { it.player = null }) } }
            inst.waitForIdleSync()
            OwnedMediaHttpServer { request -> when {
                request.path.startsWith("/api") -> OwnedMediaHttpServer.Reply(JSONObject().put("parse", 0)
                    .put("playUrl", if (request.path.contains("play=full")) "$rootUrl/media/t4-full.mp4" else "$rootUrl/media/")
                    .put("url", if (request.path.contains("play=full")) "" else "t4.mp4")
                    .put("header", JSONObject().put("User-Agent", "Owned-Prefix-Player")).toString().toByteArray())
                request.path == "/parser?url=owned-opaque-id" -> OwnedMediaHttpServer.Reply("<!doctype html><script>fetch('/stream?id=owned')</script>".toByteArray(), headers = mapOf("Content-Type" to "text/html"))
                request.path.startsWith("/media/") || request.path == "/stream?id=owned" -> OwnedMediaHttpServer.Reply(bytes, headers = mapOf("Content-Type" to "video/mp4"))
                else -> OwnedMediaHttpServer.Reply(byteArrayOf(), 404)
            } }.use { server ->
                rootUrl = server.url
                val prefix = "owned-play-prefix-${java.util.UUID.randomUUID()}"
                val t4 = Source("$prefix-t4", "自有前缀T4", "$rootUrl/api", 4, headers = mapOf("User-Agent" to "Owned-Prefix-Source"))
                sources += t4; app.library.saveSources(listOf(t4))
                fun dex(name: String, parse: Int, addressPrefix: String, target: String): Source {
                    val raw = Source("$prefix-$name", "自有前缀$name", "csp_FreedeskSniffFixture", 3, spider = "https://example.org/owned-sniff.jar",
                        siteConfig = JSONObject().put("ext", JSONObject().put("page", target).put("playUrl", addressPrefix).put("parse", parse)).toString())
                    val inspection = artifacts.stage(raw, inst.context.assets.open("owned-sniff-runtime.jar").use { it.readBytes() })
                    fixtureSha = inspection.sha256
                    return raw.copy(runtimeSha256 = inspection.sha256, runtimeConfigDigest = raw.configDigest, runtimeApprovedAt = System.currentTimeMillis())
                        .also { sources += it; app.library.saveSources(listOf(it)) }
                }
                val direct = dex("dex-direct", 0, "$rootUrl/media/", "dex.mp4")
                var web = dex("dex-web", 1, "$rootUrl/parser?url=", "owned-opaque-id")
                assertTrue(runCatching { CatalogRepository(context).resolve(web, Episode("自有", "opaque"), "自有") }.isFailure)
                assertTrue(server.requests.none { it.path.startsWith("/parser") })
                web = web.copy(webParseApproved = true); app.library.saveSources(listOf(web))
                val cases = listOf(Triple("T4-direct-prefix", t4, "opaque"), Triple("T4-full-prefix-empty-target", t4, "full"),
                    Triple("DEX-direct-prefix", direct, "opaque"), Triple("DEX-web-prefix-with-opt-in", web, "opaque"))
                for ((index, entry) in cases.withIndex()) {
                    val (caseName, source, target) = entry
                    val media = Media("$prefix-media-$index", source.id, "$index", "自有前缀视频$index"); ids += media.id
                    val item = playbackItem(media, Episode("自有", target), "自有"); val started = SystemClock.elapsedRealtime()
                    withContext(Dispatchers.Main) { player.setMediaItem(item); player.prepare(); player.play() }
                    var snapshot = Bundle()
                    withTimeout(20_000) { while (true) {
                        snapshot = stats()
                        if (snapshot.getString("nativeMediaId") == item.mediaId && snapshot.getString("firstFrameMediaId") == item.mediaId && snapshot.getLong("firstFrameElapsedRealtimeMs") >= started && snapshot.getBoolean("nativePlaying") && snapshot.getLong("nativePositionMs") > 200) break
                        withContext(Dispatchers.Main) { player.playerError }?.let { throw it }; delay(40)
                    } }
                    val size = withContext(Dispatchers.Main) { player.videoSize }; assertEquals(320, size.width); assertEquals(180, size.height)
                    samples.put(JSONObject().put("case", caseName)
                        .put("firstFrameMs", snapshot.getLong("firstFrameElapsedRealtimeMs") - started).put("width", size.width).put("height", size.height))
                }
                assertTrue(server.requests.any { it.path == "/media/t4.mp4" && it.headers["user-agent"] == "Owned-Prefix-Player" })
                assertTrue(server.requests.any { it.path == "/media/t4-full.mp4" && it.headers["user-agent"] == "Owned-Prefix-Player" })
                assertTrue(server.requests.any { it.path == "/media/dex.mp4" }); assertTrue(server.requests.any { it.path == "/parser?url=owned-opaque-id" })
                assertTrue(server.requests.any { it.path == "/stream?id=owned" })
                inst.uiAutomation.takeScreenshot()?.let { bitmap -> File(context.filesDir, "playback-prefix-video.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }; bitmap.recycle() }
                File(context.filesDir, "playback-prefix-service.json").writeText(JSONObject().put("status", "passed").put("cases", samples)
                    .put("sourceProcessOwnedDex", true).put("webOptInBeforeAnyPageRequest", true).put("originalVideo", "owned 320x180 AVC")
                    .put("playerHeaderPreservedOnDirectPath", true).put("webMediaStreamedThroughLease", true).put("thirdPartyExecuted", false).toString(2))
            }
        } finally {
            withContext(Dispatchers.Main) { activity.setContent { } }; inst.waitForIdleSync()
            withContext(Dispatchers.Main) { player.pause(); player.stop(); player.clearMediaItems(); player.release(); activity.finish() }
            delay(300); app.sourceRuntime.reset(); sources.forEach { app.library.deleteSource(it.id) }; ids.forEach { app.library.deleteHistory(it) }; video.delete()
            if (fixtureSha.isNotBlank() && app.library.sources().none { it.runtimeSha256 == fixtureSha }) artifacts.file(fixtureSha).delete()
        }
    }
}
