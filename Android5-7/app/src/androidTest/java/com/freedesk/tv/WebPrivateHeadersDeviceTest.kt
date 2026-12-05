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
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.util.concurrent.TimeUnit

/** All destinations are owned loopback fixtures; credentials are intentionally fake. */
class WebPrivateHeadersDeviceTest {
    private val inst get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = inst.targetContext
    private val fake = mapOf("authorization" to "Bearer owned-fake-only", "cookie" to "owned_explicit=fake-only")
    private fun html(script: String) = OwnedMediaHttpServer.Reply("<html><script>$script</script></html>".toByteArray(), headers = mapOf("Content-Type" to "text/html"))
    private suspend fun sniff(url: String, source: String, headers: Map<String, String> = fake): SniffResult = withTimeout(9000) {
        runInterruptible(Dispatchers.IO) { WebViewSniffer(context).sniff(url, source, timeoutMs = 8000, headers = headers) ?: error("Owned media not found") }
    }
    @Test fun sameOriginRedirectReceivesFakeHeadersWithoutPersistingExplicitCookie() = runBlocking<Unit> {
        OwnedMediaHttpServer { request -> if (request.path == "/start") OwnedMediaHttpServer.Reply(byteArrayOf(), 302, mapOf("Location" to "/page")) else html("fetch('/video.mp4')") }.use { server ->
            val id = "owned-private-no-persist-${java.util.UUID.randomUUID()}"
            val found = sniff(server.url + "/start", id)
            for ((key, value) in fake) assertEquals(value, found.headers[key])
            assertTrue(server.requests.filter { it.path in setOf("/start", "/page") }.all { request -> fake.all { request.headers[it.key] == it.value } })
            val clean = sniff(server.url + "/clean", id, headers = emptyMap())
            assertFalse(clean.headers.keys.any { it.lowercase() in fake.keys })
            val received = server.requests.single { it.path == "/clean" }
            assertTrue(fake.keys.all { received.headers[it].isNullOrBlank() })
            File(context.filesDir, "web-private-same.json").writeText(JSONObject().put("status", "passed").put("sameOriginRedirectCarriesFakeHeaders", true)
                .put("sameOriginMediaHandoff", true).put("explicitCookieNotPersisted", true).put("realCredentialsUsed", false).put("externalRequests", false).toString(2))
        }
    }
    @Test fun crossPortHttpAndScriptNavigationPermanentlyDropCredentialsEvenReturningHome() = runBlocking<Unit> {
        for (script in listOf(false, true)) {
            var home = ""; var other = ""
            OwnedMediaHttpServer { request -> if (request.path == "/start") {
                if (script) html("location.href='$other/other'") else OwnedMediaHttpServer.Reply(byteArrayOf(), 302, mapOf("Location" to "$other/other"))
            } else html("fetch('/video.mp4')") }.use { start ->
                home = start.url
                OwnedMediaHttpServer { if (script) html("location.href='$home/return'") else OwnedMediaHttpServer.Reply(byteArrayOf(), 302, mapOf("Location" to "$home/return")) }.use { destination ->
                    other = destination.url
                    val found = sniff(home + "/start", "owned-private-roundtrip-$script-${java.util.UUID.randomUUID()}")
                    assertEquals(home + "/video.mp4", found.url)
                    assertTrue(fake.keys.all { found.headers[it].isNullOrBlank() })
                    assertTrue(fake.all { start.requests.single { r -> r.path == "/start" }.headers[it.key] == it.value })
                    assertTrue(destination.requests.isNotEmpty()); assertTrue(destination.requests.all { r -> fake.keys.all { r.headers[it].isNullOrBlank() } })
                    assertTrue(fake.keys.all { start.requests.single { r -> r.path == "/return" }.headers[it].isNullOrBlank() })
                }
            }
        }
        File(context.filesDir, "web-private-roundtrip.json").writeText(JSONObject().put("status", "passed").put("httpRedirectRevokes", true).put("scriptNavigationRevokes", true)
            .put("differentPortIsDifferentOrigin", true).put("returnToInitialOriginDoesNotRestore", true).put("realCredentialsUsed", false).put("externalRequests", false).toString(2))
    }
    @Test fun t4PrivatePageActuallyRendersSameOriginVideoAndExcludesCrossOriginMediaCredentials() = runBlocking<Unit> {
        val app = context.applicationContext as FreedeskApplication; val file = withContext(Dispatchers.Default) { ownedVideoFixture(context) }; val bytes = file.readBytes()
        var base = ""; var other = ""
        val sourceId = "owned-private-t4-${java.util.UUID.randomUUID()}"; val mediaIds = mutableListOf<String>()
        val pending = withContext(Dispatchers.Main) { MediaController.Builder(context, SessionToken(context, ComponentName(context, PlaybackService::class.java))).buildAsync() }
        val player = withContext(Dispatchers.IO) { pending.get(10, TimeUnit.SECONDS) }
        val activity = inst.startActivitySync(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
        suspend fun diagnostics(): Bundle {
            val future = withContext(Dispatchers.Main) { player.sendCustomCommand(SessionCommand(PLAYBACK_DIAGNOSTICS, Bundle.EMPTY), Bundle.EMPTY) }
            return withContext(Dispatchers.IO) { future.get(5, TimeUnit.SECONDS).extras }
        }
        try {
            withContext(Dispatchers.Main) { player.stop(); player.clearMediaItems(); activity.setContent { AndroidView(factory = { PlayerView(it).apply { this.player = player; useController = false } }, onRelease = { it.player = null }) } }
            inst.waitForIdleSync()
            OwnedMediaHttpServer { request ->
                when {
                    request.path.startsWith("/api") -> {
                        val mode = android.net.Uri.parse(base + request.path).getQueryParameter("play").orEmpty()
                        OwnedMediaHttpServer.Reply(JSONObject().put("parse", 1).put("url", "$base/page?mode=$mode").put("header", JSONObject(fake)).toString().toByteArray())
                    }
                    request.path.startsWith("/page") -> if (fake.all { request.headers[it.key] == it.value }) html("fetch('${if (request.path.contains("cross")) other else base}/video.mp4')") else OwnedMediaHttpServer.Reply(byteArrayOf(), 403)
                    else -> if (fake.all { request.headers[it.key] == it.value }) OwnedMediaHttpServer.Reply(bytes, headers = mapOf("Content-Type" to "video/mp4")) else OwnedMediaHttpServer.Reply(byteArrayOf(), 403)
                }
            }.use { home ->
                base = home.url
                OwnedMediaHttpServer { request -> if (fake.keys.all { request.headers[it].isNullOrBlank() }) OwnedMediaHttpServer.Reply(bytes, headers = mapOf("Content-Type" to "video/mp4")) else OwnedMediaHttpServer.Reply(byteArrayOf(), 403) }.use { destination ->
                    other = destination.url
                    val source = Source(sourceId, "自有私有头T4", "$base/api", 4, webParseApproved = true); app.library.saveSources(listOf(source))
                    for (mode in listOf("same", "cross")) {
                        val id = "owned-private-video-${java.util.UUID.randomUUID()}"; mediaIds += id
                        val episode = Episode(mode, mode); val item = playbackItem(Media(id, source.id, id, "自有私有头视频", lines = listOf(PlayLine("owned", listOf(episode)))), episode, "owned")
                        withContext(Dispatchers.Main) { player.setMediaItem(item); player.prepare(); player.play() }
                        withTimeout(15000) { while (true) {
                            val info = diagnostics()
                            if (info.getString("firstFrameMediaId") == item.mediaId && info.getBoolean("nativePlaying") && info.getLong("nativePositionMs") > 150) break
                            withContext(Dispatchers.Main) { player.playerError }?.let { throw it }; delay(40)
                        } }
                        assertEquals(320, withContext(Dispatchers.Main) { player.videoSize.width })
                    }
                    assertTrue(home.requests.any { it.path == "/video.mp4" }); assertTrue(destination.requests.any { it.path == "/video.mp4" })
                    assertTrue(destination.requests.all { r -> fake.keys.all { r.headers[it].isNullOrBlank() } })
                    File(context.filesDir, "web-private-video.json").writeText(JSONObject().put("status", "passed").put("sameOriginNativeVideo", true).put("crossOriginNativeVideoWithoutExplicitCredentials", true)
                        .put("pageRejectsMissingFakeHeaders", true).put("originalVideo", "320x180 owned AVC").put("realCredentialsUsed", false).put("externalRequests", false).toString(2))
                }
            }
        } finally {
            withContext(Dispatchers.Main) { activity.setContent { } }; inst.waitForIdleSync()
            withContext(Dispatchers.Main) { player.stop(); player.clearMediaItems(); player.release(); activity.finish() }
            WebSessions.clear(context, sourceId); app.library.deleteSource(sourceId); mediaIds.forEach { app.library.deleteHistory(it) }; file.delete()
        }
    }
}
