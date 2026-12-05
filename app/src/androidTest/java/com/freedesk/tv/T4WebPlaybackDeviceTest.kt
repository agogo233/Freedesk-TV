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

class T4WebPlaybackDeviceTest {
    private val inst get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = inst.targetContext
    private val app get() = context.applicationContext as FreedeskApplication
    private fun commit(origin: String, raw: String): Source {
        app.library.commitImport(CatalogParser.import(raw, origin), "自有T4网页", raw)
        return app.library.sources().single { it.origin == origin }.copy(webParseApproved = true).also { app.library.saveSources(listOf(it)) }
    }
    private fun remove(source: Source) {
        WebSessions.clear(context, source.id); ParserChoices.clear(context, source.origin)
        app.library.previewRepositoryDeletion(source.origin)?.let { app.library.deleteRepository(it) }
    }
    private suspend fun diagnostics(player: MediaController): Bundle {
        val pending = withContext(Dispatchers.Main) { player.sendCustomCommand(SessionCommand(PLAYBACK_DIAGNOSTICS, Bundle.EMPTY), Bundle.EMPTY) }
        return withContext(Dispatchers.IO) { pending.get(5, TimeUnit.SECONDS) }.extras
    }
    @Test fun plainNamedAndDefaultT4WebTasksActuallyRenderWithUserAgentAndIsolatedSavedLogin() = runBlocking<Unit> {
        val file = withContext(Dispatchers.Default) { ownedVideoFixture(context) }; val bytes = file.readBytes(); var base = ""
        val playerPending = withContext(Dispatchers.Main) { MediaController.Builder(context, SessionToken(context, ComponentName(context, PlaybackService::class.java))).buildAsync() }
        val player = withContext(Dispatchers.IO) { playerPending.get(10, TimeUnit.SECONDS) }
        val activity = inst.startActivitySync(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
        val sources = mutableListOf<Source>(); val ids = mutableListOf<String>(); val samples = JSONArray()
        try {
            withContext(Dispatchers.Main) { player.stop(); player.clearMediaItems(); activity.setContent { AndroidView(factory = { PlayerView(it).apply { this.player = player; useController = false } }, onRelease = { it.player = null }) } }; inst.waitForIdleSync()
            OwnedMediaHttpServer { request ->
                val uri = android.net.Uri.parse(base + request.path); val sample = uri.getQueryParameter("sample").orEmpty()
                when {
                    request.path.startsWith("/api") -> {
                        val mode = uri.getQueryParameter("play").orEmpty()
                        val result = JSONObject().put("parse", 1).put("jx", if (mode == "global") 1 else 0).put("url", if (mode in listOf("named", "global")) "owned" else "$base/redirect?sample=$mode")
                            .put("header", JSONObject().put("User-Agent", "OwnedT4Player").put("Referer", "$base/expected-referrer").put("Origin", base).put("Accept", "video/mp4"))
                        if (mode == "named") result.put("playUrl", "parse:web")
                        OwnedMediaHttpServer.Reply(result.toString().toByteArray())
                    }
                    request.path.startsWith("/redirect") -> OwnedMediaHttpServer.Reply(byteArrayOf(), 302, mapOf("Location" to "/page?sample=$sample"))
                    request.path.startsWith("/page") -> {
                        val expectedUa = if (sample == "owned") "OwnedT4Parser" else "OwnedT4Player"
                        File(context.filesDir, "web-public-header-page-observation.json").writeText(JSONObject().put("refererMatches", request.headers["referer"] == "$base/expected-referrer")
                            .put("originMatches", request.headers["origin"] == base).put("acceptMatches", request.headers["accept"] == "video/mp4").toString(2))
                        val cookiesOk = if (sample == "other") request.headers["cookie"].isNullOrBlank() else request.headers["cookie"]?.contains("session=owned-A") == true
                        if (!cookiesOk || request.headers["user-agent"] != expectedUa) OwnedMediaHttpServer.Reply("rejected".toByteArray(), 403)
                        else OwnedMediaHttpServer.Reply("<html><script>fetch('/video.mp4?sample=$sample')</script></html>".toByteArray(), headers = mapOf("Content-Type" to "text/html"))
                    }
                    else -> OwnedMediaHttpServer.Reply(bytes, headers = mapOf("Content-Type" to "video/mp4"))
                }
            }.use { server ->
                base = server.url
                val raw = JSONObject().put("sites", JSONArray().put(JSONObject().put("key", "s").put("name", "自有T4网页").put("type", 4).put("api", "$base/api")))
                    .put("parses", JSONArray().put(JSONObject().put("name", "web").put("type", 0).put("url", "$base/redirect?sample=").put("ext", JSONObject().put("header", JSONObject().put("User-Agent", "OwnedT4Parser"))))).toString()
                val a = commit("$base/config-a-${java.util.UUID.randomUUID()}.json", raw); val b = commit("$base/config-b-${java.util.UUID.randomUUID()}.json", raw); sources += listOf(a, b)
                assertFalse(a.runtimeApproved); assertFalse(b.runtimeApproved)
                WebSessions.save(context, a, "$base/login", "session=owned-A")
                for ((source, mode) in listOf(a to "plain", a to "named", a to "global", b to "other")) {
                    val id = "owned-t4-web-${java.util.UUID.randomUUID()}"; ids += id
                    val episode = Episode(mode, mode); val item = playbackItem(Media(id, source.id, id, "自有T4网页", lines = listOf(PlayLine("owned", listOf(episode)))), episode, "owned")
                    withContext(Dispatchers.Main) { player.setMediaItem(item); player.prepare(); player.play() }
                    withTimeout(15_000) { while (true) {
                        val info = diagnostics(player)
                        if (info.getString("nativeMediaId") == item.mediaId && info.getString("firstFrameMediaId") == item.mediaId && info.getBoolean("nativePlaying") && info.getLong("nativePositionMs") > 150) break
                        withContext(Dispatchers.Main) { player.playerError }?.let { throw it }; delay(40)
                    } }
                    assertEquals(320, withContext(Dispatchers.Main) { player.videoSize.width }); samples.put(JSONObject().put("mode", mode).put("actualFirstFrame", true))
                }
                val actualMedia = server.requests.filter { it.path.startsWith("/video.mp4") }
                assertTrue(actualMedia.isNotEmpty()); assertTrue(actualMedia.filter { !it.path.contains("sample=other") }.all { it.headers["cookie"]?.contains("session=owned-A") == true })
                assertTrue(actualMedia.all { it.headers["user-agent"] == if (it.path.contains("sample=owned")) "OwnedT4Parser" else "OwnedT4Player" })
                assertTrue(actualMedia.all { it.headers["referer"] == "$base/expected-referrer" && it.headers["origin"] == base && it.headers["accept"] == "video/mp4" })
                assertTrue(server.requests.filter { it.path.startsWith("/page") }.all { it.headers["referer"] == "$base/expected-referrer" && it.headers["origin"] == base && it.headers["accept"] == "video/mp4" })
                assertTrue(actualMedia.filter { it.path.contains("sample=other") }.all { it.headers["cookie"].isNullOrBlank() })
                inst.uiAutomation.takeScreenshot()?.let { bitmap -> File(context.filesDir, "t4-web-video.png").outputStream().use { bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }; bitmap.recycle() }
                File(context.filesDir, "t4-web-service.json").writeText(JSONObject().put("status", "passed").put("cases", samples).put("runtimePackageRequired", false)
                    .put("customParserUaOverridesPlayerUa", true).put("redirectUaPreserved", true).put("savedLoginReachesNativeMedia", true).put("sameOriginOtherSourceGetsNoCookie", true).toString(2))
            }
        } finally {
            withContext(Dispatchers.Main) { activity.setContent { } }; inst.waitForIdleSync()
            withContext(Dispatchers.Main) { player.stop(); player.clearMediaItems(); player.release(); activity.finish() }
            sources.forEach(::remove); ids.forEach { app.library.deleteHistory(it) }; file.delete()
        }
    }

    @Test fun webOptInRevocationAndCancellationRejectPendingResultsAndFreeBrowserForNextTask() = runBlocking<Unit> {
        var base = ""; val gate = CountDownLatch(1)
        OwnedMediaHttpServer { request -> when {
            request.path.startsWith("/api") -> {
                val mode = android.net.Uri.parse(base + request.path).getQueryParameter("play")
                OwnedMediaHttpServer.Reply(JSONObject().put("parse", 1).put("url", "$base/page?case=$mode").toString().toByteArray())
            }
            request.path.startsWith("/gate") -> { gate.await(6, TimeUnit.SECONDS); OwnedMediaHttpServer.Reply("ok".toByteArray()) }
            request.path.startsWith("/page") -> {
                val script = when { request.path.contains("cancel") -> ""; request.path.contains("revoke") -> "fetch('/gate').then(()=>fetch('/video.mp4'))"; else -> "fetch('/video.mp4')" }
                OwnedMediaHttpServer.Reply("<html><script>$script</script></html>".toByteArray(), headers = mapOf("Content-Type" to "text/html"))
            }
            else -> OwnedMediaHttpServer.Reply(byteArrayOf(), headers = mapOf("Content-Type" to "video/mp4"))
        } }.use { server ->
            base = server.url; val source = Source("owned-t4-cancel-${java.util.UUID.randomUUID()}", "自有T4取消", "$base/api", 4)
            app.library.saveSources(listOf(source)); val enabled = source.copy(webParseApproved = true)
            val repository = CatalogRepository(context)
            try {
                assertTrue(runCatching { repository.resolve(source, Episode("关闭", "off"), "owned") }.isFailure)
                assertTrue(server.requests.none { it.path.startsWith("/page") })
                app.library.saveSources(listOf(enabled))
                val pending = async(Dispatchers.IO) { repository.resolve(enabled, Episode("取消", "cancel"), "owned") }
                withTimeout(5000) { while (server.requests.none { it.path.startsWith("/page?case=cancel") }) delay(40) }
                val started = SystemClock.elapsedRealtime(); pending.cancelAndJoin(); val cancelMs = SystemClock.elapsedRealtime() - started
                assertTrue("cancel=$cancelMs", cancelMs < 2500)
                assertTrue(withTimeout(5000) { repository.resolve(enabled, Episode("重试", "clean"), "owned") }.url.endsWith("/video.mp4"))
                val revoked = async(Dispatchers.IO) { runCatching { repository.resolve(enabled, Episode("撤销", "revoke"), "owned") } }
                withTimeout(5000) { while (server.requests.none { it.path.startsWith("/gate") }) delay(40) }
                app.library.saveSources(listOf(source)); gate.countDown()
                assertTrue(withTimeout(5000) { revoked.await() }.isFailure)
                File(context.filesDir, "t4-web-cancel.json").writeText(JSONObject().put("status", "passed").put("optInRequiredBeforePageRequest", true).put("cancelMs", cancelMs)
                    .put("nextBrowserTaskCanResolve", true).put("revokedResultRejected", true).toString(2))
            } finally { gate.countDown(); WebSessions.clear(context, source.id); app.library.deleteSource(source.id) }
        }
    }
}
