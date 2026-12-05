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
import java.net.URLDecoder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class JsonPlaybackDeviceTest {
    private val inst get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = inst.targetContext
    private val app get() = context.applicationContext as FreedeskApplication
    @Test fun t4FlatWrappedRedirectAndOwnedDexJsonActuallyRenderWithoutCredentialLeak() = runBlocking<Unit> {
        val video = withContext(Dispatchers.Default) { ownedVideoFixture(context) }; val bytes = video.readBytes()
        val activity = inst.startActivitySync(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
        val pending = withContext(Dispatchers.Main) { MediaController.Builder(context, SessionToken(context, ComponentName(context, PlaybackService::class.java))).buildAsync() }
        val player = withContext(Dispatchers.IO) { pending.get(10, TimeUnit.SECONDS) }
        val sources = mutableListOf<Source>(); val mediaIds = mutableListOf<String>(); val artifacts = RuntimeArtifacts(context)
        var fixtureSha = ""; var apiUrl = ""; var parserUrl = ""; var mediaUrl = ""
        val original = "https://owned.invalid/watch?a=1&b=two +#中文"; val samples = JSONArray()
        suspend fun stats(): Bundle {
            val future = withContext(Dispatchers.Main) { player.sendCustomCommand(SessionCommand(PLAYBACK_DIAGNOSTICS, Bundle.EMPTY), Bundle.EMPTY) }
            return withContext(Dispatchers.IO) { future.get(5, TimeUnit.SECONDS) }.extras
        }
        try {
            withContext(Dispatchers.Main) { activity.setContent { AndroidView(factory = { PlayerView(it).apply { this.player = player; useController = false } }, onRelease = { it.player = null }) } }
            inst.waitForIdleSync()
            OwnedMediaHttpServer { request ->
                if (request.path.startsWith("/nested/reply")) OwnedMediaHttpServer.Reply(JSONObject().put("user-agent", "root-UA")
                    .put("mimeType", "application/x-mpegURL").put("data", JSONObject().put("url", "./media.mp4").put("mime", "video/mp4")
                        .put("header", JSONObject().put("User-Agent", "nested-UA").put("Cookie", "media=owned").toString())).toString().toByteArray())
                else OwnedMediaHttpServer.Reply(bytes, headers = mapOf("Content-Type" to "video/mp4"))
            }.use { mediaServer ->
                mediaUrl = mediaServer.url
                OwnedMediaHttpServer { request ->
                    if (request.path.startsWith("/redirect")) OwnedMediaHttpServer.Reply(byteArrayOf(), 302, mapOf("Location" to "$mediaUrl/nested/reply"))
                    else OwnedMediaHttpServer.Reply(JSONObject().put("url", "$mediaUrl/flat.mp4").put("user-agent", "media-UA").put("referer", "https://owned.player/").toString().toByteArray())
                }.use { parser ->
                    parserUrl = parser.url
                    OwnedMediaHttpServer { request -> OwnedMediaHttpServer.Reply(JSONObject().put("parse", 1)
                        .put("playUrl", "json:$parserUrl/${if (request.path.contains("play=wrapped")) "redirect" else "flat"}?url=")
                        .put("url", original).put("header", JSONObject().put("Authorization", "player-private").put("Cookie", "player=private").put("User-Agent", "player-UA")).toString().toByteArray())
                    }.use { api ->
                        apiUrl = api.url
                        val key = "owned-json-${java.util.UUID.randomUUID()}"
                        val t4 = Source("$key-t4", "自有JSON T4", "$apiUrl/api", 4, headers = mapOf("Authorization" to "source-private", "User-Agent" to "source-UA"))
                        sources += t4; app.library.saveSources(listOf(t4))
                        val raw = Source("$key-dex", "自有JSON DEX", "csp_FreedeskSniffFixture", 3, origin = "$apiUrl/config.json", configBase = "$apiUrl/config.json",
                            headers = mapOf("Authorization" to "source-private", "User-Agent" to "source-UA"), spider = "https://example.org/owned-sniff.jar",
                            siteConfig = JSONObject().put("ext", JSONObject().put("page", original).put("playUrl", "json:$parserUrl/flat?url=")).toString())
                        val inspection = artifacts.stage(raw, inst.context.assets.open("owned-sniff-runtime.jar").use { it.readBytes() }); fixtureSha = inspection.sha256
                        val dex = raw.copy(runtimeSha256 = inspection.sha256, runtimeConfigDigest = raw.configDigest, runtimeApprovedAt = System.currentTimeMillis())
                        sources += dex; app.library.saveSources(listOf(dex)); assertFalse(dex.webParseApproved)
                        for ((index, entry) in listOf(t4 to "flat", t4 to "wrapped", dex to "opaque").withIndex()) {
                            val (source, episode) = entry
                            val media = Media("$key-media-$index", source.id, "$index", "自有JSON视频$index"); mediaIds += media.id
                            val item = playbackItem(media, Episode("自有", episode)); val started = SystemClock.elapsedRealtime()
                            withContext(Dispatchers.Main) { player.setMediaItem(item); player.prepare(); player.play() }
                            var snapshot = Bundle()
                            withTimeout(20_000) { while (true) {
                                snapshot = stats()
                                if (snapshot.getString("nativeMediaId") == item.mediaId && snapshot.getString("firstFrameMediaId") == item.mediaId && snapshot.getLong("firstFrameElapsedRealtimeMs") >= started && snapshot.getBoolean("nativePlaying") && snapshot.getLong("nativePositionMs") > 200) break
                                withContext(Dispatchers.Main) { player.playerError }?.let { throw it }; delay(40)
                            } }
                            val size = withContext(Dispatchers.Main) { player.videoSize }; assertEquals(320, size.width); assertEquals(180, size.height)
                            samples.put(JSONObject().put("case", listOf("T4-flat", "T4-data-redirect-relative", "DEX-json-without-web-permission")[index])
                                .put("firstFrameMs", snapshot.getLong("firstFrameElapsedRealtimeMs") - started).put("sourceResolutionMs", snapshot.getLong("sourceResolutionMs")))
                        }
                        assertTrue(api.requests.all { it.headers["authorization"] == "source-private" })
                        assertTrue(parser.requests.size >= 3)
                        assertTrue(parser.requests.all { URLDecoder.decode(it.path.substringAfter("url="), "UTF-8") == original && "authorization" !in it.headers && "cookie" !in it.headers })
                        assertTrue(mediaServer.requests.all { "authorization" !in it.headers && it.headers["cookie"] != "player=private" })
                        assertTrue(mediaServer.requests.any { it.path == "/flat.mp4" && it.headers["user-agent"] == "media-UA" && it.headers["referer"] == "https://owned.player/" })
                        assertTrue(mediaServer.requests.any { it.path == "/nested/media.mp4" && it.headers["cookie"] == "media=owned" && it.headers["user-agent"] == "nested-UA" })
                        inst.uiAutomation.takeScreenshot()?.let { bitmap -> File(context.filesDir, "json-playback-video.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }; bitmap.recycle() }
                        File(context.filesDir, "json-playback-service.json").writeText(JSONObject().put("status", "passed").put("cases", samples)
                            .put("encodedOriginalPreserved", true).put("apiCredentialsNotSentToParserOrMedia", true).put("explicitMediaCookieAndHeadersWork", true)
                            .put("relativeMediaUsesFinalJsonResponse", true).put("originalVideo", "owned 320x180 AVC").put("thirdPartyExecuted", false).toString(2))
                    }
                }
            }
        } finally {
            withContext(Dispatchers.Main) { activity.setContent { } }; inst.waitForIdleSync()
            withContext(Dispatchers.Main) { player.pause(); player.stop(); player.clearMediaItems(); player.release(); activity.finish() }
            delay(300); app.sourceRuntime.reset(); sources.forEach { app.library.deleteSource(it.id) }; mediaIds.forEach { app.library.deleteHistory(it) }; video.delete()
            if (fixtureSha.isNotBlank() && app.library.sources().none { it.runtimeSha256 == fixtureSha }) artifacts.file(fixtureSha).delete()
        }
    }

    @Test fun oversizedHtmlAndRecursiveParserResultsFailWithoutFollowingSecondTask() = runBlocking<Unit> {
        var prefix = ""
        OwnedMediaHttpServer { request -> when {
            request.path.startsWith("/api") -> OwnedMediaHttpServer.Reply(JSONObject().put("parse", 1).put("playUrl", "json:$prefix/${request.path.substringAfter("play=").substringBefore('&')}?url=").put("url", "owned").toString().toByteArray())
            request.path.startsWith("/large") -> OwnedMediaHttpServer.Reply(ByteArray(JsonPlayback.MAX_BYTES + 1) { 32 })
            request.path.startsWith("/html") -> OwnedMediaHttpServer.Reply("<html>OWNED_RESPONSE_SECRET</html>".toByteArray())
            else -> OwnedMediaHttpServer.Reply(JSONObject().put("parse", 1).put("playUrl", "json:$prefix/second?url=").put("url", "owned").toString().toByteArray())
        } }.use { server ->
            prefix = server.url
            val source = Source("owned-json-negative-${java.util.UUID.randomUUID()}", "自有JSON负例", "$prefix/api", 4)
            app.library.saveSources(listOf(source))
            try {
                for (name in listOf("large", "html", "recursive")) {
                    val failure = runCatching { CatalogRepository(context).resolve(source, Episode(name, name), "owned") }.exceptionOrNull()
                    assertNotNull(failure); assertFalse(failure!!.message.orEmpty().contains("OWNED_RESPONSE_SECRET"))
                }
                assertTrue(server.requests.none { it.path.startsWith("/second") })
                File(context.filesDir, "json-playback-negative.json").writeText(JSONObject().put("status", "passed").put("responseLimitBytes", JsonPlayback.MAX_BYTES)
                    .put("oversizedAndHtmlRejected", true).put("responseNotEchoedInError", true).put("recursiveParserNotFollowed", true).toString(2))
            } finally { app.library.deleteSource(source.id) }
        }
    }

    @Test fun cancelledJsonReadAndSourceDisabledDuringResponseCannotPublishResult() = runBlocking<Unit> {
        val gates = listOf(CountDownLatch(1), CountDownLatch(1)); var prefix = ""
        OwnedMediaHttpServer { request ->
            if (request.path.startsWith("/api")) OwnedMediaHttpServer.Reply(JSONObject().put("parse", 1).put("playUrl", "json:$prefix/slow?url=")
                .put("url", request.path.substringAfter("play=").substringBefore('&')).toString().toByteArray())
            else {
                val index = request.path.substringAfter("url=").toInt(); gates[index].await(8, TimeUnit.SECONDS)
                OwnedMediaHttpServer.Reply(JSONObject().put("url", "$prefix/owned.mp4").toString().toByteArray())
            }
        }.use { server ->
            prefix = server.url
            val source = Source("owned-json-cancel-${java.util.UUID.randomUUID()}", "自有JSON取消", "$prefix/api", 4)
            app.library.saveSources(listOf(source))
            try {
                val first = async(Dispatchers.IO) { CatalogRepository(context).resolve(source, Episode("取消", "0"), "owned") }
                withTimeout(5000) { while (server.requests.none { it.path == "/slow?url=0" }) delay(30) }
                val started = SystemClock.elapsedRealtime(); withTimeout(2500) { first.cancelAndJoin() }; val cancelMs = SystemClock.elapsedRealtime() - started
                gates[0].countDown(); assertTrue(first.isCancelled)
                val second = async(Dispatchers.IO) { runCatching { CatalogRepository(context).resolve(source, Episode("失效", "1"), "owned") } }
                withTimeout(5000) { while (server.requests.none { it.path == "/slow?url=1" }) delay(30) }
                app.library.saveSources(listOf(source.copy(enabled = false))); gates[1].countDown()
                assertTrue(withTimeout(5000) { second.await() }.isFailure)
                File(context.filesDir, "json-playback-cancel.json").writeText(JSONObject().put("status", "passed").put("cancelMs", cancelMs)
                    .put("cancelledResultNotDelivered", true).put("sourceDisabledWhileJsonPendingRejected", true).toString(2))
            } finally { gates.forEach { it.countDown() }; app.library.deleteSource(source.id) }
        }
    }
}
