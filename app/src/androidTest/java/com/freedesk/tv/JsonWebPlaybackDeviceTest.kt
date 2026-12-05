@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
package com.freedesk.tv

import android.content.ComponentName
import android.content.Intent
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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class JsonWebPlaybackDeviceTest {
    private val inst get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = inst.targetContext
    private val app get() = context.applicationContext as FreedeskApplication
    private suspend fun diagnostics(player: MediaController): Bundle {
        val pending = withContext(Dispatchers.Main) { player.sendCustomCommand(SessionCommand(PLAYBACK_DIAGNOSTICS, Bundle.EMPTY), Bundle.EMPTY) }
        return withContext(Dispatchers.IO) { pending.get(5, TimeUnit.SECONDS) }.extras
    }
    @Test fun inlineNamedAndDefaultJsonTasksReachActualT4AndDexWebVideoWithoutLeakingParserCredentials() = runBlocking<Unit> {
        val file = withContext(Dispatchers.Default) { ownedVideoFixture(context) }; val bytes = file.readBytes(); var parserBase = ""
        val pendingPlayer = withContext(Dispatchers.Main) { MediaController.Builder(context, SessionToken(context, ComponentName(context, PlaybackService::class.java))).buildAsync() }
        val player = withContext(Dispatchers.IO) { pendingPlayer.get(10, TimeUnit.SECONDS) }
        val activity = inst.startActivitySync(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
        val artifacts = RuntimeArtifacts(context); var sha = ""; var origin = ""; val sources = mutableListOf<Source>(); val ids = mutableListOf<String>(); val samples = JSONArray()
        try {
            withContext(Dispatchers.Main) { player.stop(); player.clearMediaItems(); activity.setContent { AndroidView(factory = { PlayerView(it).apply { this.player = player; useController = false } }, onRelease = { it.player = null }) } }; inst.waitForIdleSync()
            OwnedMediaHttpServer { request ->
                if (request.headers["authorization"] != null || request.headers["x-token"] != null || request.headers["user-agent"] != "OwnedJsonWeb") OwnedMediaHttpServer.Reply("wrong context".toByteArray(), 403)
                else if (request.path.startsWith("/page")) OwnedMediaHttpServer.Reply("<html><script>fetch('/stream?id=owned').then(()=>fetch('/video.mp4'))</script></html>".toByteArray(), headers = mapOf("Content-Type" to "text/html"))
                else OwnedMediaHttpServer.Reply(bytes, headers = mapOf("Content-Type" to "video/mp4"))
            }.use { web ->
                OwnedMediaHttpServer { request -> when {
                    request.path.startsWith("/api") -> {
                        val mode = android.net.Uri.parse(parserBase + request.path).getQueryParameter("play").orEmpty()
                        OwnedMediaHttpServer.Reply(JSONObject().put("parse", 1).put("jx", if (mode == "global") 1 else 0).put("url", "owned")
                            .put("playUrl", when (mode) { "global" -> ""; "named" -> "parse:json"; else -> "json:$parserBase/inline?url=" }).toString().toByteArray())
                    }
                    request.path.startsWith("/inline") || request.path.startsWith("/named") -> {
                        if (request.path.startsWith("/named") && (request.headers["authorization"] != "Bearer owned-parser" || request.headers["x-token"] != "owned-parser")) OwnedMediaHttpServer.Reply(byteArrayOf(), 403)
                        else OwnedMediaHttpServer.Reply(byteArrayOf(), 302, mapOf("Location" to "/final"))
                    }
                    else -> OwnedMediaHttpServer.Reply(JSONObject().put("data", JSONObject().put("parse", 1).put("url", "${web.url}/page").put("header", JSONObject().put("User-Agent", "OwnedJsonWeb")
                        .put("Referer", "${web.url}/expected-referrer").put("Origin", web.url).put("Accept", "video/mp4"))).toString().toByteArray())
                } }.use { server ->
                    parserBase = server.url; origin = "$parserBase/config-${java.util.UUID.randomUUID()}.json"
                    val sites = JSONArray().put(JSONObject().put("key", "t4").put("name", "自有JSON网页T4").put("type", 4).put("api", "$parserBase/api"))
                    for (mode in listOf("inline", "named", "global")) sites.put(JSONObject().put("key", "dex-$mode").put("name", "自有JSON网页DEX$mode").put("type", 3).put("api", "csp_FreedeskSniffFixture")
                        .put("ext", JSONObject().put("page", "owned").put("jx", if (mode == "global") 1 else 0).put("playUrl", when (mode) { "global" -> ""; "named" -> "parse:json"; else -> "json:$parserBase/inline?url=" })))
                    val raw = JSONObject().put("sites", sites).put("spider", "https://example.org/owned-sniff.jar")
                        .put("parses", JSONArray().put(JSONObject().put("name", "json").put("type", 1).put("url", "$parserBase/named?url=")
                            .put("ext", JSONObject().put("header", JSONObject().put("Authorization", "Bearer owned-parser").put("X-Token", "owned-parser"))))).toString()
                    app.library.commitImport(CatalogParser.import(raw, origin), "自有JSON网页", raw)
                    for (plain in app.library.sources().filter { it.origin == origin }) {
                        val source = if (plain.kind == 4) plain.copy(webParseApproved = true) else {
                            val inspection = artifacts.stage(plain, inst.context.assets.open("owned-sniff-runtime.jar").use { it.readBytes() }); sha = inspection.sha256
                            plain.copy(runtimeSha256 = sha, runtimeConfigDigest = plain.configDigest, runtimeApprovedAt = System.currentTimeMillis(), webParseApproved = true)
                        }
                        sources += source; app.library.saveSources(listOf(source)); WebSessions.save(context, source, "${web.url}/login", "session=owned-json-web")
                    }
                    val t4 = sources.single { it.kind == 4 }
                    val cases = listOf(t4 to "inline", t4 to "named", t4 to "global") + sources.filter { it.kind == 3 }.map { it to it.siteKey.substringAfter("dex-") }
                    for ((source, mode) in cases) {
                        val before = web.requests.size
                        val id = "owned-json-web-${java.util.UUID.randomUUID()}"; ids += id; val episode = Episode(mode, mode)
                        val item = playbackItem(Media(id, source.id, id, "自有JSON网页", lines = listOf(PlayLine("owned", listOf(episode)))), episode, "owned")
                        withContext(Dispatchers.Main) { player.setMediaItem(item); player.prepare(); player.play() }
                        withTimeout(15_000) { while (true) {
                            val info = diagnostics(player)
                            if (info.getString("nativeMediaId") == item.mediaId && info.getString("firstFrameMediaId") == item.mediaId && info.getBoolean("nativePlaying") && info.getLong("nativePositionMs") > 150) break
                            withContext(Dispatchers.Main) { player.playerError }?.let { throw it }; delay(40)
                        } }
                        assertEquals(320, withContext(Dispatchers.Main) { player.videoSize.width }); samples.put(JSONObject().put("kind", source.kind).put("mode", mode).put("firstFrame", true))
                        assertTrue(web.requests.drop(before).any { (it.path.startsWith("/stream") || it.path.startsWith("/video.mp4")) && it.headers["referer"] == "${web.url}/expected-referrer" && it.headers["origin"] == web.url && it.headers["accept"] == "video/mp4" })
                    }
                    assertTrue(web.requests.any { it.path.startsWith("/stream?id=owned") }); assertTrue(web.requests.all { it.headers["authorization"] == null && it.headers["x-token"] == null })
                    assertTrue(web.requests.filter { it.path.startsWith("/stream") }.all { it.headers["cookie"]?.contains("session=owned-json-web") == true })
                    assertTrue(web.requests.filter { it.path.startsWith("/page") || it.path.startsWith("/video.mp4") }.all { it.headers["referer"] == "${web.url}/expected-referrer" && it.headers["origin"] == web.url && it.headers["accept"] == "video/mp4" })
                    inst.uiAutomation.takeScreenshot()?.let { bitmap -> File(context.filesDir, "json-web-video.png").outputStream().use { bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }; bitmap.recycle() }
                    File(context.filesDir, "json-web-service.json").writeText(JSONObject().put("status", "passed").put("cases", samples).put("jsonParserCredentialsStayAtParser", true)
                        .put("webResponseUaAndSavedSourceCookieReachNativeMedia", true).put("dexRecognitionStaysOnSourceWorker", true).put("ownedVideoWidth", 320).toString(2))
                }
            }
        } finally {
            withContext(Dispatchers.Main) { activity.setContent { } }; inst.waitForIdleSync()
            withContext(Dispatchers.Main) { player.stop(); player.clearMediaItems(); player.release(); activity.finish() }; delay(250); app.sourceRuntime.reset()
            sources.forEach { WebSessions.clear(context, it.id) }; if (origin.isNotBlank()) { ParserChoices.clear(context, origin); app.library.previewRepositoryDeletion(origin)?.let { app.library.deleteRepository(it) } }
            ids.forEach { app.library.deleteHistory(it) }; file.delete(); if (sha.isNotBlank() && app.library.sources().none { it.runtimeSha256 == sha }) artifacts.file(sha).delete()
        }
    }

    @Test fun webApprovalCancellationAndRevocationApplyAfterJson() = runBlocking<Unit> {
        var base = ""; val gate = CountDownLatch(1)
        OwnedMediaHttpServer { request -> when {
            request.path.startsWith("/api") -> OwnedMediaHttpServer.Reply(JSONObject().put("parse", 1).put("playUrl", "json:$base/json?url=")
                .put("url", android.net.Uri.parse(base + request.path).getQueryParameter("play")).toString().toByteArray())
            request.path.startsWith("/json") -> {
                val mode = android.net.Uri.parse(base + request.path).getQueryParameter("url")
                OwnedMediaHttpServer.Reply(JSONObject().put("parse", 1).put("url", "$base/page?case=$mode").toString().toByteArray())
            }
            request.path.startsWith("/gate") -> { gate.await(6, TimeUnit.SECONDS); OwnedMediaHttpServer.Reply("ok".toByteArray()) }
            request.path.startsWith("/page") -> {
                val script = when { request.path.contains("cancel") -> ""; request.path.contains("revoke") -> "fetch('/gate').then(()=>fetch('/video.mp4'))"; else -> "fetch('/video.mp4')" }
                OwnedMediaHttpServer.Reply("<html><script>$script</script></html>".toByteArray(), headers = mapOf("Content-Type" to "text/html"))
            }
            else -> OwnedMediaHttpServer.Reply(byteArrayOf(), headers = mapOf("Content-Type" to "video/mp4"))
        } }.use { server ->
            base = server.url; val plain = Source("owned-json-web-cancel-${java.util.UUID.randomUUID()}", "自有JSON网页取消", "$base/api", 4); val source = plain.copy(webParseApproved = true)
            val repository = CatalogRepository(context); app.library.saveSources(listOf(plain))
            try {
                assertTrue(runCatching { repository.resolve(plain, Episode("关闭", "off"), "owned") }.isFailure); assertTrue(server.requests.any { it.path.startsWith("/json") }); assertTrue(server.requests.none { it.path.startsWith("/page") })
                app.library.saveSources(listOf(source)); val task = async(Dispatchers.IO) { repository.resolve(source, Episode("取消", "cancel"), "owned") }
                withTimeout(5000) { while (server.requests.none { it.path.startsWith("/page?case=cancel") }) delay(40) }
                val started = SystemClock.elapsedRealtime(); task.cancelAndJoin(); val cancelMs = SystemClock.elapsedRealtime() - started; assertTrue(cancelMs < 2500)
                assertTrue(withTimeout(5000) { repository.resolve(source, Episode("下一次", "clean"), "owned") }.url.endsWith("/video.mp4"))
                val revoked = async(Dispatchers.IO) { runCatching { repository.resolve(source, Episode("撤销", "revoke"), "owned") } }
                withTimeout(5000) { while (server.requests.none { it.path.startsWith("/gate") }) delay(40) }; app.library.saveSources(listOf(plain)); gate.countDown()
                assertTrue(withTimeout(5000) { revoked.await() }.isFailure)
                File(context.filesDir, "json-web-cancel.json").writeText(JSONObject().put("status", "passed").put("webOptInRequiredAfterJson", true).put("cancelMs", cancelMs)
                    .put("nextTaskCanResolve", true).put("revokedWebResultRejected", true).toString(2))
            } finally { gate.countDown(); WebSessions.clear(context, source.id); app.library.deleteSource(source.id) }
        }
    }
}
