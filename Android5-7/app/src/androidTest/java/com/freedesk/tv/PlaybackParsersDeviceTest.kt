@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
package com.freedesk.tv

import android.content.ComponentName
import android.content.Intent
import android.graphics.Rect
import android.os.Bundle
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.KeyEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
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

class PlaybackParsersDeviceTest {
    private val inst get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = inst.targetContext
    private val app get() = context.applicationContext as FreedeskApplication
    private fun commit(origin: String, raw: String): List<Source> {
        app.library.commitImport(CatalogParser.import(raw, origin), "自有解析器", raw)
        return app.library.sources().filter { it.origin == origin }
    }
    private fun remove(origin: String) { app.library.previewRepositoryDeletion(origin)?.let { app.library.deleteRepository(it) }; ParserChoices.clear(context, origin) }
    private fun definition(name: String, url: String, token: String = "owned") = JSONObject().put("name", name).put("type", 1).put("url", url)
        .put("ext", JSONObject().put("header", JSONObject().put("X-Token", token).put("Authorization", "Bearer $token")))
    private suspend fun connect(): MediaController {
        val pending = withContext(Dispatchers.Main) { MediaController.Builder(context, SessionToken(context, ComponentName(context, PlaybackService::class.java))).buildAsync() }
        return withContext(Dispatchers.IO) { pending.get(10, TimeUnit.SECONDS) }
    }
    private suspend fun stats(player: MediaController): Bundle {
        val pending = withContext(Dispatchers.Main) { player.sendCustomCommand(SessionCommand(PLAYBACK_DIAGNOSTICS, Bundle.EMPTY), Bundle.EMPTY) }
        return withContext(Dispatchers.IO) { pending.get(5, TimeUnit.SECONDS) }.extras
    }
    private suspend fun playing(player: MediaController, expectedId: String) {
        withTimeout(15_000) { while (true) {
            val snapshot = stats(player)
            if (snapshot.getBoolean("nativePlaying") && snapshot.getLong("nativePositionMs") > 150 && snapshot.getString("nativeMediaId") == expectedId && snapshot.getString("firstFrameMediaId") == expectedId) break
            withContext(Dispatchers.Main) { player.playerError }?.let { throw it }; delay(40)
        } }
        assertEquals(320, withContext(Dispatchers.Main) { player.videoSize.width })
    }
    private fun nodes(): List<AccessibilityNodeInfo> {
        inst.uiAutomation.clearCache(); val result = mutableListOf<AccessibilityNodeInfo>()
        fun visit(n: AccessibilityNodeInfo?) { if (n == null) return; result += n; repeat(n.childCount) { visit(n.getChild(it)) } }; visit(inst.uiAutomation.rootInActiveWindow); return result
    }
    private fun label(n: AccessibilityNodeInfo): String = n.contentDescription?.toString() ?: n.text?.toString() ?: buildString { repeat(n.childCount) { n.getChild(it)?.let { append(label(it)) } } }
    private suspend fun focus(prefix: String) {
        withTimeoutOrNull(5000) { while (nodes().firstOrNull { it.isFocused }?.let(::label)?.startsWith(prefix) != true) delay(40) }
            ?: error("Expected focus $prefix; actual=${nodes().firstOrNull { it.isFocused }?.let(::label)}")
    }
    private suspend fun key(code: Int) { inst.sendKeyDownUpSync(code); delay(180) }
    private suspend fun text(value: String) { withTimeout(6000) { while (nodes().none { it.isVisibleToUser && it.text?.toString()?.contains(value) == true }) delay(40) } }
    private suspend fun tap(prefix: String) {
        text(prefix)
        var node = nodes().first { it.isVisibleToUser && it.text?.toString()?.startsWith(prefix) == true }
        while (!node.isClickable) node = node.parent!!
        val box = Rect().also { node.getBoundsInScreen(it) }; val down = SystemClock.uptimeMillis()
        for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
            val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, box.exactCenterX(), box.exactCenterY(), 0).apply { source = InputDevice.SOURCE_TOUCHSCREEN }
            try { assertTrue(inst.uiAutomation.injectInputEvent(event, true)) } finally { event.recycle() }; delay(70)
        }
        delay(150)
    }

    @Test fun repositoriesWithSameParserNamesAndFreshChoicesReachActualT4AndSourceProcessVideo() = runBlocking<Unit> {
        val file = withContext(Dispatchers.Default) { ownedVideoFixture(context) }; val bytes = file.readBytes()
        val player = connect(); val activity = inst.startActivitySync(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
        val key = java.util.UUID.randomUUID().toString(); val origins = mutableListOf<String>(); val ids = mutableListOf<String>(); val samples = JSONArray()
        val artifacts = RuntimeArtifacts(context); var sha = ""; var mediaUrl = ""
        try {
            withContext(Dispatchers.Main) { activity.setContent { AndroidView(factory = { PlayerView(it).apply { this.player = player; useController = false } }, onRelease = { it.player = null }) } }; inst.waitForIdleSync()
            OwnedMediaHttpServer { OwnedMediaHttpServer.Reply(bytes, headers = mapOf("Content-Type" to "video/mp4")) }.use { media ->
                mediaUrl = media.url
                OwnedMediaHttpServer { request ->
                    val token = request.path.substringAfter('/').substringBefore('?')
                    if (request.headers["x-token"] != token || request.headers["authorization"] != "Bearer $token") OwnedMediaHttpServer.Reply(byteArrayOf(), 403)
                    else OwnedMediaHttpServer.Reply(JSONObject().put("url", "$mediaUrl/owned.mp4").toString().toByteArray())
                }.use { parser ->
                    OwnedMediaHttpServer { request ->
                        val mode = request.path.substringAfter("play=").substringBefore('&')
                        OwnedMediaHttpServer.Reply((if (mode == "direct") JSONObject().put("parse", 0).put("url", "$mediaUrl/owned.mp4")
                            else JSONObject().put("parse", 1).put("jx", if (mode in listOf("global", "named")) 1 else 0).put("playUrl", if (mode == "named") "parse:同名" else "").put("url", "owned")).toString().toByteArray())
                    }.use { api ->
                        fun raw(prefix: String, withDex: Boolean): String {
                            val sites = JSONArray().put(JSONObject().put("key", "movie").put("name", "自有点播").put("type", 4).put("api", "${api.url}/api"))
                            if (withDex) sites.put(JSONObject().put("key", "dex").put("name", "自有DEX").put("type", 3).put("api", "csp_FreedeskSniffFixture")
                                .put("ext", JSONObject().put("page", "owned").put("parse", 1).put("jx", 1)))
                            return JSONObject().put("sites", sites).put("spider", "https://example.org/owned-sniff.jar").put("flags", JSONArray().put("vip"))
                                .put("parses", JSONArray().put(definition("同名", "${parser.url}/${prefix}1?url=", "${prefix}1")).put(definition("备用", "${parser.url}/${prefix}2?url=", "${prefix}2"))).toString()
                        }
                        val originA = "${api.url}/config-a-$key.json"; val originB = "${api.url}/config-b-$key.json"; origins += listOf(originA, originB)
                        val rawA = raw("a", true); val a = commit(originA, rawA); val b = commit(originB, raw("b", false)).single()
                        val t4 = a.single { it.kind == 4 }; val rawDex = a.single { it.kind == 3 }
                        val inspection = artifacts.stage(rawDex, inst.context.assets.open("owned-sniff-runtime.jar").use { it.readBytes() }); sha = inspection.sha256
                        val dex = rawDex.copy(runtimeSha256 = sha, runtimeConfigDigest = rawDex.configDigest, runtimeApprovedAt = System.currentTimeMillis()); app.library.saveSources(listOf(dex))
                        suspend fun play(source: Source, mode: String, expected: String?) {
                            val before = parser.requests.size; val id = "owned-parser-$key-${ids.size}"; ids += id
                            val episode = Episode("自有", mode); val item = playbackItem(Media(id, source.id, id, "自有解析播放", lines = listOf(PlayLine("vip", listOf(episode)))), episode, "vip")
                            withContext(Dispatchers.Main) { player.setMediaItem(item); player.prepare(); player.play() }; playing(player, item.mediaId)
                            val requests = parser.requests.drop(before)
                            if (expected == null) assertTrue(requests.isEmpty()) else assertTrue("kind=${source.kind}, mode=$mode, expected=$expected", requests.any { it.path.startsWith("/$expected?") })
                            samples.put(JSONObject().put("kind", source.kind).put("mode", mode).put("parser", expected ?: "direct"))
                        }
                        play(t4, "named", "a1"); play(t4, "global", "a1"); play(dex, "opaque", "a1")
                        ParserChoices.write(context, ParserRegistry.read(context, t4), "备用")
                        play(t4, "global", "a2"); play(dex, "opaque", "a2"); play(t4, "flag", "a2"); play(t4, "named", "a1"); play(b, "named", "b1"); play(t4, "direct", null)
                        commit(originA, JSONObject(rawA).put("notice", "仅说明变化").toString())
                        assertEquals("备用", ParserRegistry.read(context, app.library.source(t4.id)!!).selected(context))
                        assertTrue(media.requests.isNotEmpty() && media.requests.all { "authorization" !in it.headers && "x-token" !in it.headers })
                        File(context.filesDir, "parser-selection-service.json").writeText(JSONObject().put("status", "passed").put("cases", samples)
                            .put("sameNamesIsolatedByRepository", true).put("sourceProcessReadsChangedChoice", true).put("unrelatedRevisionKeepsChoice", true)
                            .put("explicitParserCredentialsNeverReachMedia", true).put("ownedVideoWidth", 320).put("thirdPartyExecuted", false).toString(2))
                    }
                }
            }
        } finally {
            withContext(Dispatchers.Main) { activity.setContent { } }; inst.waitForIdleSync()
            withContext(Dispatchers.Main) { player.pause(); player.stop(); player.clearMediaItems(); player.release(); activity.finish() }
            delay(300); app.sourceRuntime.reset(); origins.forEach(::remove); ids.forEach { app.library.deleteHistory(it) }; file.delete()
            if (sha.isNotBlank() && app.library.sources().none { it.runtimeSha256 == sha }) artifacts.file(sha).delete()
        }
    }

    @Test fun namedWebParserUsesSourceRecognitionAndStillRequiresWebOptIn() = runBlocking<Unit> {
        val file = withContext(Dispatchers.Default) { ownedVideoFixture(context) }; val bytes = file.readBytes()
        val player = connect(); val activity = inst.startActivitySync(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
        val artifacts = RuntimeArtifacts(context); var sha = ""; var origin = ""; val id = "owned-named-web-${java.util.UUID.randomUUID()}"
        try {
            withContext(Dispatchers.Main) { activity.setContent { AndroidView(factory = { PlayerView(it).apply { this.player = player; useController = false } }, onRelease = { it.player = null }) } }; inst.waitForIdleSync()
            OwnedMediaHttpServer { request -> if (request.path.startsWith("/page")) OwnedMediaHttpServer.Reply("<html><script>fetch('/stream?id=owned')</script></html>".toByteArray(), headers = mapOf("Content-Type" to "text/html"))
                else OwnedMediaHttpServer.Reply(bytes, headers = mapOf("Content-Type" to "video/mp4")) }.use { server ->
                origin = "${server.url}/config-$id.json"
                val raw = JSONObject().put("spider", "https://example.org/owned-sniff.jar")
                    .put("sites", JSONArray().put(JSONObject().put("key", "dex").put("name", "自有命名网页").put("type", 3).put("api", "csp_FreedeskSniffFixture")
                        .put("ext", JSONObject().put("page", "owned").put("playUrl", "parse:web"))))
                    .put("parses", JSONArray().put(JSONObject().put("name", "web").put("type", 0).put("url", "${server.url}/page?url="))).toString()
                val plain = commit(origin, raw).single(); val inspection = artifacts.stage(plain, inst.context.assets.open("owned-sniff-runtime.jar").use { it.readBytes() }); sha = inspection.sha256
                var source = plain.copy(runtimeSha256 = sha, runtimeConfigDigest = plain.configDigest, runtimeApprovedAt = System.currentTimeMillis()); app.library.saveSources(listOf(source))
                val episode = Episode("自有网页", "opaque")
                assertTrue(runCatching { CatalogRepository(context).resolve(source, episode, "owned") }.isFailure)
                assertTrue(server.requests.none { it.path.startsWith("/page") })
                source = source.copy(webParseApproved = true); app.library.saveSources(listOf(source))
                val item = playbackItem(Media(id, source.id, id, "自有命名网页", lines = listOf(PlayLine("owned", listOf(episode)))), episode, "owned")
                withContext(Dispatchers.Main) { player.setMediaItem(item); player.prepare(); player.play() }; playing(player, item.mediaId)
                assertTrue(server.requests.any { it.path == "/page?url=owned" }); assertTrue(server.requests.any { it.path.startsWith("/stream?id=owned") })
                File(context.filesDir, "parser-selection-web.json").writeText(JSONObject().put("status", "passed").put("webOptInStillRequired", true)
                    .put("namedParserFromOwnRepository", true).put("sourceWorkerRecognitionAndLeaseActualVideo", true).put("ownedVideoWidth", 320).put("thirdPartyExecuted", false).toString(2))
            }
        } finally {
            withContext(Dispatchers.Main) { activity.setContent { } }; inst.waitForIdleSync()
            withContext(Dispatchers.Main) { player.pause(); player.stop(); player.clearMediaItems(); player.release(); activity.finish() }
            delay(300); app.sourceRuntime.reset(); if (origin.isNotBlank()) remove(origin); app.library.deleteHistory(id); file.delete()
            if (sha.isNotBlank() && app.library.sources().none { it.runtimeSha256 == sha }) artifacts.file(sha).delete()
        }
    }

    @Test fun changedChoiceAndParserOnlyRevisionCannotPublishPendingResult() = runBlocking<Unit> {
        var base = ""; val gates = listOf(CountDownLatch(1), CountDownLatch(1)); val slowCount = java.util.concurrent.atomic.AtomicInteger()
        OwnedMediaHttpServer { request -> if (request.path.startsWith("/api")) OwnedMediaHttpServer.Reply("""{"parse":1,"jx":1,"url":"owned"}""".toByteArray()) else {
            val index = slowCount.getAndIncrement(); gates[index].await(8, TimeUnit.SECONDS)
            OwnedMediaHttpServer.Reply(JSONObject().put("url", "$base/video.mp4").toString().toByteArray())
        } }.use { server ->
            base = server.url; val origin = "$base/config-${java.util.UUID.randomUUID()}.json"
            val raw = JSONObject().put("sites", JSONArray().put(JSONObject().put("key", "site").put("name", "自有").put("type", 4).put("api", "$base/api")))
                .put("parses", JSONArray().put(definition("one", "$base/slow?url=")).put(definition("two", "$base/fast?url="))).toString()
            val source = commit(origin, raw).single()
            try {
                val first = async(Dispatchers.IO) { runCatching { CatalogRepository(context).resolve(source, Episode("自有", "one"), "owned") } }
                withTimeout(5000) { while (server.requests.none { it.path.startsWith("/slow") }) delay(30) }
                ParserChoices.write(context, ParserRegistry.read(context, source), "two"); gates[0].countDown()
                assertTrue(withTimeout(5000) { first.await() }.isFailure)
                ParserChoices.write(context, ParserRegistry.read(context, source), "one")
                val count = server.requests.count { it.path.startsWith("/slow") }
                val second = async(Dispatchers.IO) { runCatching { CatalogRepository(context).resolve(source, Episode("自有", "one"), "owned") } }
                withTimeout(5000) { while (server.requests.count { it.path.startsWith("/slow") } <= count) delay(30) }
                val updated = JSONObject(raw).put("parses", JSONArray().put(definition("one", "$base/new?url="))).toString()
                assertTrue(app.library.snapshotDiff(origin, listOf(source), newRaw = updated).any { it.contains("解析器配置已变化") })
                commit(origin, updated); assertEquals(source.configDigest, app.library.source(source.id)!!.configDigest); gates[1].countDown()
                assertTrue(withTimeout(5000) { second.await() }.isFailure)
                File(context.filesDir, "parser-selection-stale.json").writeText(JSONObject().put("status", "passed").put("changedDefaultRejected", true)
                    .put("parserOnlyRevisionRejectedWithSameSourceDigest", true).toString(2))
            } finally { gates.forEach { it.countDown() }; remove(origin) }
        }
    }

    @Test fun fortyParserChoicesFit540dpAtNormalAndDoubleTextWithoutNetwork() = runBlocking<Unit> {
        val origin = "https://example.org/owned-picker-${java.util.UUID.randomUUID()}.json"
        val source = commit(origin, JSONObject().put("sites", JSONArray().put(JSONObject().put("key", "s").put("name", "自有选择").put("type", 4).put("api", "https://example.org/api")))
            .put("parses", JSONArray((1..40).map { definition("自有解析$it", "https://example.org/json?url=") })).toString()).single()
        val activity = inst.startActivitySync(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
        val shown = mutableStateOf(true); val scale = mutableFloatStateOf(2f); val density = context.resources.displayMetrics.heightPixels / 540f
        try {
            inst.setInTouchMode(false)
            ParserChoices.write(context, ParserRegistry.read(context, source), "自有解析39")
            withContext(Dispatchers.Main) { activity.setContent { androidx.tv.material3.MaterialTheme {
                CompositionLocalProvider(LocalDensity provides Density(density, scale.floatValue)) { if (shown.value) PlaybackParserPanel(source) { shown.value = false } }
            } } }
            for (fontScale in listOf(2f, 1f)) {
                ParserChoices.write(context, ParserRegistry.read(context, source), "自有解析39")
                withContext(Dispatchers.Main) { scale.floatValue = fontScale; shown.value = true }
                focus("自有解析39"); inst.setInTouchMode(true); tap("自有解析39"); text("已保存")
                assertEquals("自有解析39", ParserRegistry.read(context, source).selected(context))
                inst.setInTouchMode(false); focus("自有解析39"); key(KeyEvent.KEYCODE_DPAD_DOWN); focus("自有解析40"); key(KeyEvent.KEYCODE_DPAD_CENTER)
                withTimeout(5000) { while (ParserRegistry.read(context, source).selected(context) != "自有解析40") delay(40) }
                if (fontScale == 2f) inst.uiAutomation.takeScreenshot()?.let { image -> File(context.filesDir, "parser-selection-viewport.png").outputStream().use { image.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }; image.recycle() }
                key(KeyEvent.KEYCODE_DPAD_DOWN); focus("重新读取"); key(KeyEvent.KEYCODE_DPAD_DOWN); focus("返回")
                val root = Rect().also { inst.uiAutomation.rootInActiveWindow.getBoundsInScreen(it) }
                var button = nodes().first { it.text?.toString() == "返回" && it.isVisibleToUser }; while (!button.isClickable) button = button.parent!!
                assertTrue(root.contains(Rect().also { button.getBoundsInScreen(it) })); assertTrue(root.height() / density <= 540.5f)
                key(KeyEvent.KEYCODE_BACK); delay(180); assertFalse(shown.value)
            }
            File(context.filesDir, "parser-selection-viewport.json").writeText(JSONObject().put("status", "passed").put("logicalHeightDp", 540)
                .put("fontScales", JSONArray(listOf(1, 2))).put("fortyEntriesCurrentFocusAndFixedReturn", true).put("actualTouchAndReturnToRemote", true).put("noParserEndpointExecuted", true).toString(2))
        } finally { withContext(Dispatchers.Main) { activity.finish() }; remove(origin) }
    }

    @Test fun remotePickerAndRetryRecoverOriginalEpisodeAfterParserFailureEmptiesQueue() = runBlocking<Unit> {
        val file = withContext(Dispatchers.Default) { ownedVideoFixture(context) }; val bytes = file.readBytes(); var base = ""
        val activity = inst.startActivitySync(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity; val player = connect()
        var origin = ""; var mediaId = ""
        suspend fun walkTo(target: String, direction: Int) {
            repeat(8) {
                if (nodes().firstOrNull { it.isFocused }?.let(::label)?.startsWith(target) == true) return
                key(direction)
            }
            focus(target)
        }
        try {
            OwnedMediaHttpServer { request -> when {
                request.path.startsWith("/api") -> OwnedMediaHttpServer.Reply("""{"parse":1,"jx":1,"url":"owned"}""".toByteArray())
                request.path.startsWith("/json") -> OwnedMediaHttpServer.Reply(JSONObject().put("url", "$base/video.mp4").toString().toByteArray())
                else -> OwnedMediaHttpServer.Reply(bytes, headers = mapOf("Content-Type" to "video/mp4"))
            } }.use { server ->
                base = server.url; origin = "$base/config-${java.util.UUID.randomUUID()}.json"
                val source = commit(origin, JSONObject().put("sites", JSONArray().put(JSONObject().put("key", "s").put("name", "自有重试").put("type", 4).put("api", "$base/api")))
                    .put("parses", JSONArray().put(JSONObject().put("name", "未接入扩展").put("type", 2).put("url", "Class"))
                        .put(definition("可用JSON", "$base/json?url="))).toString()).single()
                withContext(Dispatchers.Main) { player.stop(); player.clearMediaItems(); activity.setContent { androidx.tv.material3.MaterialTheme { PlaybackScreen(player, {}, 0, {}, {}) } } }; inst.waitForIdleSync()
                mediaId = "owned-parser-retry-${java.util.UUID.randomUUID()}"; val episode = Episode("原始第一集", "opaque-original")
                val media = Media(mediaId, source.id, "owned", "自有失败重试", lines = listOf(PlayLine("owned", listOf(episode))))
                inst.setInTouchMode(false)
                withContext(Dispatchers.Main) { player.setMediaItem(playbackItem(media, episode, "owned")); player.prepare(); player.play() }
                withTimeout(6000) { while (server.requests.none { it.path.startsWith("/api") } || withContext(Dispatchers.Main) { player.currentMediaItem != null }) delay(40) }
                text("尚未进入播放")
                focus("播放")
                android.os.Trace.beginSection("owned-playback-parser-menu-752")
                try {
                    walkTo("更多", KeyEvent.KEYCODE_DPAD_RIGHT); key(KeyEvent.KEYCODE_DPAD_CENTER); focus("倍速")
                    walkTo("解析器", KeyEvent.KEYCODE_DPAD_DOWN); key(KeyEvent.KEYCODE_DPAD_CENTER); focus("未接入扩展")
                    key(KeyEvent.KEYCODE_DPAD_DOWN); focus("可用JSON"); key(KeyEvent.KEYCODE_DPAD_CENTER); text("已保存")
                    key(KeyEvent.KEYCODE_BACK); focus("解析器"); key(KeyEvent.KEYCODE_BACK); focus("更多")
                } finally { android.os.Trace.endSection() }
                assertNull(withContext(Dispatchers.Main) { player.currentMediaItem }); assertTrue(server.requests.none { it.path.startsWith("/json") })
                walkTo("重试", KeyEvent.KEYCODE_DPAD_RIGHT)
                val beforeRevokedRetry = server.requests.size
                app.library.saveSources(listOf(source.copy(enabled = false)))
                key(KeyEvent.KEYCODE_DPAD_CENTER)
                text("来源或批准已变化")
                assertEquals(beforeRevokedRetry, server.requests.size)
                assertNull(withContext(Dispatchers.Main) { player.currentMediaItem })
                app.library.saveSources(listOf(source))
                key(KeyEvent.KEYCODE_DPAD_CENTER)
                val resumedId = withTimeout(6000) {
                    var id: String? = null
                    while (id == null) { id = withContext(Dispatchers.Main) { player.currentMediaItem?.mediaId }; if (id == null) delay(40) }
                    id
                }
                playing(player, resumedId)
                assertTrue(server.requests.filter { it.path.startsWith("/api") }.all { it.path.contains("play=opaque-original") })
                inst.sendStatus(0, Bundle().apply { putInt("ownedPlaybackParserPid", android.os.Process.myPid()) })
                File(context.filesDir, "parser-selection-retry.json").writeText(JSONObject().put("status", "passed").put("actualRemotePickerAndBackFocus", true)
                    .put("saveDoesNotAutoplay", true).put("emptyQueueRetainsOriginalEpisodeForRetry", true).put("revokedRetryDidNotFetch", true)
                    .put("originalVideoWidth", 320).put("thirdPartyExecuted", false).toString(2))
            }
        } finally {
            withContext(Dispatchers.Main) { activity.setContent { } }; inst.waitForIdleSync()
            withContext(Dispatchers.Main) { player.pause(); player.stop(); player.clearMediaItems(); player.release(); activity.finish() }
            delay(300); if (origin.isNotBlank()) remove(origin); if (mediaId.isNotBlank()) app.library.deleteHistory(mediaId); file.delete()
        }
    }
}
