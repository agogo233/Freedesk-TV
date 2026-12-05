package com.freedesk.tv

import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import androidx.activity.compose.setContent
import androidx.compose.runtime.mutableStateOf
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CopyOnWriteArrayList

class MusicArtworkOnlineDeviceTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext
    private fun picture(color: Int) = Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888).let { image ->
        image.eraseColor(color)
        try { java.io.ByteArrayOutputStream().apply { image.compress(Bitmap.CompressFormat.PNG, 100, this) }.toByteArray() } finally { image.recycle() }
    }
    private fun song(file: File) = Media(stableId(file.path), "local", file.path, "Original Track", domain = "music", artist = "Original Artist", album = "Own Album (Live 2024)",
        lines = listOf(PlayLine("本地", listOf(Episode(file.name, Uri.fromFile(file).toString())))))
    private fun cleanup(media: Media) {
        val preferences = context.getSharedPreferences("music-artwork", 0)
        val files = listOf(media.id, "previous:${media.id}").mapNotNull { key -> preferences.getString(key, null)?.let { runCatching { JSONObject(it).getString("uri") }.getOrNull() } }
        preferences.edit().remove(media.id).remove("previous:${media.id}").commit()
        files.map { File(Uri.parse(it).path.orEmpty()) }.filter { it.parentFile == File(context.filesDir, "music-manual-artwork") && it.name.matches(Regex("[0-9a-f]{64}\\.png")) }.forEach { it.delete() }
    }

    @Test fun ownedMetadataPaginationThrottleFrontRedirectCacheAndAuthenticationRecovery() = runBlocking {
        val server = Server(picture(Color.RED), picture(Color.BLUE)); val provider = server.provider()
        val previous = provider.enabled()
        try {
            provider.enable(false); assertTrue(runCatching { provider.search("Owned", "") }.isFailure); assertEquals(0, server.requests.size)
            provider.enable(true)
            val first = provider.search("Own Album (Live 2024)", "Original Artist")
            val second = provider.search("Own Album (Live 2024)", "Original Artist", 25)
            assertEquals(27, first.count); assertEquals(25, first.releases.size); assertEquals(2, second.releases.size); assertEquals(25, second.offset)
            assertTrue(server.arrived[1] - server.arrived[0] >= 950)
            assertTrue(server.requests.all { it.second["authorization"] == null && it.second["cookie"] == null && it.second["user-agent"]!!.startsWith("Freedesk-TV/") })
            val release = first.releases.first(); val fronts = provider.fronts(release)
            assertEquals(listOf("10", "11"), fronts.map { it.id }); assertTrue(fronts.first().approved)
            val image = provider.preview(release, fronts.first())
            assertTrue(image.file.length() > 0); assertTrue(server.requests.any { it.first.contains("/download/mbid-") })
            val imageHits = server.requests.count { it.first.contains("/download/") }
            server.imageCode = 401
            assertEquals(image.digest, provider.preview(release, fronts.first()).digest)
            assertEquals(imageHits, server.requests.count { it.first.contains("/download/") })
            assertTrue(runCatching { provider.preview(release, fronts.first(), refresh = true) }.isFailure)
            server.imageCode = 200
            val unavailable = second.releases.last()
            assertTrue(provider.fronts(unavailable).isEmpty()); val count = server.requests.size
            assertTrue(provider.fronts(unavailable).isEmpty()); assertEquals(count, server.requests.size)
            server.metadataCode = 401
            val uncached = first.releases[1]
            assertTrue(runCatching { provider.fronts(uncached) }.isFailure)
            server.metadataCode = 200
            assertEquals(2, provider.fronts(uncached).size)
            server.metadataCode = 503; server.retry = "2"
            assertTrue(runCatching { provider.fronts(first.releases[2]) }.isFailure)
            val limitedCount = server.requests.size
            assertTrue(runCatching { server.provider().fronts(first.releases[3]) }.isFailure); assertEquals(limitedCount, server.requests.size)
            delay(2100); server.metadataCode = 200
            assertEquals(2, provider.fronts(first.releases[3]).size)
            assertTrue(server.requests.any { it.first.contains("/index.json") })
            assertTrue(server.requests.all { it.second["authorization"] == null && it.second["cookie"] == null })
            File(context.filesDir, "music-artwork-online-protocol-verification.json").writeText(JSONObject().put("status", "passed").put("generatedAtMs", System.currentTimeMillis())
                .put("ownedLoopbackOnly", true).put("optInAndOneSecondThrottle", true).put("pagedReleaseIdentity", true)
                .put("frontOnlyAndApprovedPreferred", true).put("boundedMetadataAndImageRedirects", true).put("boundedRedirectDownload", true).put("successAndMissingCachesIndependent", true)
                .put("authenticationErrorNotCachedAsMissing", true).put("retryAfterPersistsAcrossClients", true).put("noCredentialsOrCookies", true).toString(2))
        } finally { provider.enable(previous); server.clearRetry(); server.close() }
    }

    @Test fun confirmedArtworkPersistsAcrossCacheEvictionAndUndoPreservesLyrics() = runBlocking {
        val audio = File(context.cacheDir, "art-binding-${java.util.UUID.randomUUID()}.wav").apply { writeBytes(ByteArray(10)) }; val media = song(audio)
        val original = File(context.cacheDir, "art-original-${java.util.UUID.randomUUID()}.png").apply { writeBytes(picture(Color.RED)) }
        val chosen = File(context.cacheDir, "art-choice-${java.util.UUID.randomUUID()}.png").apply { writeBytes(picture(Color.BLUE)) }
        val lrc = File(context.cacheDir, "art-lyrics-${java.util.UUID.randomUUID()}.lrc").apply { writeText("[00:01.00]封面操作保留原创歌词") }
        val isolatedCache = File(context.cacheDir, "art-only-cache-${java.util.UUID.randomUUID()}").apply { mkdirs() }
        val isolatedContext = object : android.content.ContextWrapper(context) { override fun getCacheDir() = isolatedCache }
        val assets = MusicAssets(isolatedContext); val prefs = context.getSharedPreferences("music-artwork", 0)
        val release = ArtworkRelease(Server.id(1), media.album, media.artist, "2024", "CN", "Official", "Live")
        val front = ArtworkFront("10", "https://coverartarchive.org/release/${release.id}/10-500.jpg", true)
        val preview = ArtworkPreview(release, front, chosen, MusicArtworkOnline.contentDigest(chosen.readBytes()))
        try {
            assets.bindCover(media, Uri.fromFile(original)); assets.bindLyrics(media, Uri.fromFile(lrc))
            val red = File(Uri.parse(assets.load(media).cover).path!!).readBytes()
            assets.bindCoverCandidate(media, preview, assets.stamp(media))
            val binding = JSONObject(prefs.getString(media.id, "")!!)
            assertEquals(release.id, binding.getJSONObject("candidate").getString("releaseId"))
            assertEquals("10", binding.getJSONObject("candidate").getString("imageId"))
            assertEquals("musicbrainz-caa", binding.getJSONObject("candidate").getString("provider"))
            check(isolatedCache.canonicalFile.parentFile == context.cacheDir.canonicalFile && isolatedCache.name.startsWith("art-only-cache-"))
            check(isolatedCache.deleteRecursively())
            val reloaded = assets.load(media)
            assertTrue(reloaded.coverStatus.contains("CAA")); assertEquals("封面操作保留原创歌词", reloaded.lyrics!!.lines.first().text)
            val blue = File(Uri.parse(reloaded.cover).path!!).readBytes(); assertFalse(red.contentEquals(blue))
            assets.undoCover(media); assertArrayEquals(red, File(Uri.parse(assets.load(media).cover).path!!).readBytes())
            assets.undoCover(media); assertArrayEquals(blue, File(Uri.parse(assets.load(media).cover).path!!).readBytes())
            assertTrue(runCatching { assets.bindCoverCandidate(media.copy(fileRevision = "changed"), preview, assets.stamp(media)) }.isFailure)
            chosen.writeBytes(picture(Color.GREEN)); assertTrue(runCatching { assets.bindCoverCandidate(media, preview, assets.stamp(media)) }.isFailure)
            assets.removeCover(media); assets.undoCover(media)
            assertArrayEquals(blue, File(Uri.parse(assets.load(media).cover).path!!).readBytes())
            File(context.filesDir, "music-artwork-online-binding-verification.json").writeText(JSONObject().put("status", "passed").put("generatedAtMs", System.currentTimeMillis())
                .put("durableChoiceBeyondCache", true).put("sameInstanceRecoversAfterOwnedCacheDirectoryRemoved", true).put("releaseImageAndContentVersionRetained", true).put("undoRestoresExactCover", true)
                .put("lyricsUnaffected", true).put("changedTrackAndImageRejected", true).toString(2))
        } finally {
            cleanup(media); context.getSharedPreferences("lyrics", 0).edit().apply { listOf(media.id, "stamp:${media.id}", "key:${media.id}", "previous:${media.id}").forEach(::remove) }.commit()
            audio.delete(); original.delete(); chosen.delete(); lrc.delete()
            isolatedCache.deleteRecursively()
        }
    }

    @Test fun cancellingDelayedImageClosesSocketAndDoesNotPublishCacheOrBinding() = runBlocking {
        val server = Server(picture(Color.RED), picture(Color.BLUE)); val provider = server.provider(); val previous = provider.enabled()
        try {
            provider.enable(true)
            val release = provider.search("Own Album", "Original Artist").releases.first(); val front = provider.fronts(release).first()
            server.stallImages = true
            val pending = launch(Dispatchers.IO) { provider.preview(release, front) }
            withTimeout(5000) { while (!server.imageStarted) delay(20) }
            val start = android.os.SystemClock.elapsedRealtime(); pending.cancelAndJoin()
            assertTrue(android.os.SystemClock.elapsedRealtime() - start < 2500)
            withTimeout(3000) { while (!server.cancelled) delay(20) }
            server.stallImages = false
            assertTrue(provider.preview(release, front).file.length() > 0)
            File(context.filesDir, "music-artwork-online-cancel-verification.json").writeText(JSONObject().put("status", "passed").put("generatedAtMs", System.currentTimeMillis())
                .put("delayedBinaryRequestCancelled", true).put("socketClosed", true).put("subsequentPreviewWorks", true).toString(2))
        } finally { provider.enable(previous); server.clearRetry(); server.close() }
    }

    @Test fun sixKeysPagedReleasePreviewMissingCoverNextFrontConfirmAndPlayerFocusReturn() = runBlocking {
        val server = Server(picture(Color.RED), picture(Color.BLUE)).apply { imageDelayMs = 300 }; val provider = server.provider(); val previous = provider.enabled(); provider.enable(false)
        val audio = File(context.cacheDir, "art-ui-${java.util.UUID.randomUUID()}.wav").apply { writeBytes(ByteArray(10)) }; val media = song(audio)
        val activity = instrumentation.startActivitySync(android.content.Intent(context, MainActivity::class.java).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
        val completed = mutableStateOf(false)
        fun label(node: android.view.accessibility.AccessibilityNodeInfo?): String = if (node == null) "" else buildString {
            append(node.text?.toString().orEmpty()); repeat(node.childCount) { append(' '); append(label(node.getChild(it))) }
        }.trim()
        fun root(): android.view.accessibility.AccessibilityNodeInfo? { if (android.os.Build.VERSION.SDK_INT >= 33) instrumentation.uiAutomation.clearCache(); return instrumentation.uiAutomation.rootInActiveWindow }
        fun focused(): String {
            fun find(node: android.view.accessibility.AccessibilityNodeInfo?): android.view.accessibility.AccessibilityNodeInfo? {
                if (node == null || node.isFocused) return node
                repeat(node.childCount) { find(node.getChild(it))?.let { result -> return result } }; return null
            }; return label(find(root()))
        }
        suspend fun focus(value: String) {
            withTimeoutOrNull(10000) { while (!focused().startsWith(value)) delay(50) } ?: run {
                File(context.filesDir, "music-artwork-online-ui-failure.json").writeText(JSONObject().put("status", "failed").put("expected", value)
                    .put("focused", focused()).put("tree", label(root())).put("generatedAtMs", System.currentTimeMillis()).toString(2))
                error("Expected $value; focused ${focused()}")
            }
        }
        suspend fun keys(vararg codes: Int) { codes.forEach { instrumentation.sendKeyDownUpSync(it); delay(140) } }
        var player: androidx.media3.session.MediaController? = null
        try {
            withContext(Dispatchers.Main) { activity.setContent { if (!completed.value) ArtworkMatchPanel(media, {}, { completed.value = true }, provider) else androidx.tv.material3.Text("封面绑定完成") } }
            focus("开启 MusicBrainz"); assertEquals(0, server.requests.size); keys(android.view.KeyEvent.KEYCODE_DPAD_CENTER)
            focus("MusicBrainz／CAA：已开启"); keys(android.view.KeyEvent.KEYCODE_DPAD_DOWN, android.view.KeyEvent.KEYCODE_DPAD_DOWN); focus("搜索发行候选")
            keys(android.view.KeyEvent.KEYCODE_DPAD_CENTER); focus("Own Album (Live 2024)")
            repeat(25) { keys(android.view.KeyEvent.KEYCODE_DPAD_DOWN) }; focus("下一页发行版本")
            keys(android.view.KeyEvent.KEYCODE_DPAD_CENTER); focus("Own Album Deluxe")
            keys(android.view.KeyEvent.KEYCODE_DPAD_DOWN); focus("No Cover Album"); keys(android.view.KeyEvent.KEYCODE_DPAD_CENTER); focus("返回发行候选")
            withTimeout(5000) { while (!label(root()).contains("暂无正面封面")) delay(50) }
            assertFalse(label(root()).contains("确认绑定此专辑封面"))
            keys(android.view.KeyEvent.KEYCODE_BACK); focus("No Cover Album")
            keys(android.view.KeyEvent.KEYCODE_DPAD_UP); focus("Own Album Deluxe"); keys(android.view.KeyEvent.KEYCODE_DPAD_CENTER); focus("返回发行候选")
            withTimeout(5000) { while (!label(root()).contains("图片 ID：10")) delay(50) }
            keys(android.view.KeyEvent.KEYCODE_DPAD_DOWN); focus("确认绑定此专辑封面")
            keys(android.view.KeyEvent.KEYCODE_DPAD_DOWN); focus("下一张正面封面"); keys(android.view.KeyEvent.KEYCODE_DPAD_CENTER)
            focus("下一张正面封面")
            withTimeout(5000) { while (!label(root()).contains("图片 ID：11")) delay(50) }
            focus("下一张正面封面"); keys(android.view.KeyEvent.KEYCODE_DPAD_UP); focus("确认绑定此专辑封面")
            val screenshot = instrumentation.uiAutomation.takeScreenshot()
            File(context.filesDir, "music-artwork-candidate-preview.png").outputStream().use { screenshot.compress(Bitmap.CompressFormat.PNG, 100, it) }; screenshot.recycle()
            keys(android.view.KeyEvent.KEYCODE_DPAD_CENTER); withTimeout(8000) { while (!completed.value) delay(50) }
            val binding = JSONObject(context.getSharedPreferences("music-artwork", 0).getString(media.id, "")!!)
            assertEquals("11", binding.getJSONObject("candidate").getString("imageId"))
            provider.enable(false)
            val future = withContext(Dispatchers.Main) { androidx.media3.session.MediaController.Builder(context, androidx.media3.session.SessionToken(context, android.content.ComponentName(context, PlaybackService::class.java))).buildAsync() }
            player = withContext(Dispatchers.IO) { future.get(10, java.util.concurrent.TimeUnit.SECONDS) }; val controller = player
            withContext(Dispatchers.Main) { controller.pause(); controller.setMediaItem(playbackItem(media, media.lines.first().episodes.first(), "本地")); activity.setContent { PlaybackScreen(controller, {}, 0, {}, {}, artworkOnline = provider) } }
            focus("播放"); repeat(4) { keys(android.view.KeyEvent.KEYCODE_DPAD_RIGHT) }; focus("更多"); keys(android.view.KeyEvent.KEYCODE_DPAD_CENTER); focus("播放模式")
            repeat(3) { keys(android.view.KeyEvent.KEYCODE_DPAD_DOWN) }; focus("封面"); keys(android.view.KeyEvent.KEYCODE_DPAD_CENTER); focus("选择本地封面")
            repeat(4) { keys(android.view.KeyEvent.KEYCODE_DPAD_DOWN) }; focus("在线专辑封面候选"); keys(android.view.KeyEvent.KEYCODE_DPAD_CENTER); focus("开启 MusicBrainz")
            keys(android.view.KeyEvent.KEYCODE_BACK); focus("在线专辑封面候选"); keys(android.view.KeyEvent.KEYCODE_BACK); focus("封面"); keys(android.view.KeyEvent.KEYCODE_BACK); focus("更多")
            File(context.filesDir, "music-artwork-online-remote-verification.json").writeText(JSONObject().put("status", "passed").put("generatedAtMs", System.currentTimeMillis())
                .put("sixKeyOptInSearchPagination", true).put("missingFrontDoesNotUseArtistPhoto", true).put("releaseAnchorRestored", true)
                .put("multipleFrontsPreviewAndExplicitConfirmation", true).put("focusRetainedDuringDelayedImageReplacement", true).put("playerThreeLevelFocusReturn", true).put("ownedLoopbackOnly", true).toString(2))
        } finally {
            withContext(Dispatchers.Main) { player?.pause(); player?.clearMediaItems(); player?.release(); activity.finish() }
            cleanup(media); audio.delete(); provider.enable(previous); server.clearRetry(); server.close()
        }
    }

    @Test fun delayedOnlineCoverIsCancelledAcrossHundredSessionTrackChanges() = runBlocking {
        val server = Server(picture(Color.RED), picture(Color.BLUE)).apply { stallImages = true }
        val provider = server.provider(); val previous = provider.enabled(); provider.enable(true)
        val audio = File(context.cacheDir, "art-switch-${java.util.UUID.randomUUID()}.wav").apply { writeBytes(ByteArray(10)) }
        val songs = (0..100).map { n -> song(audio).copy(id = stableId(audio.path, n.toString()), title = "原创封面切歌 $n") }
        val activity = instrumentation.startActivitySync(android.content.Intent(context, MainActivity::class.java).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
        val future = withContext(Dispatchers.Main) { androidx.media3.session.MediaController.Builder(context,
            androidx.media3.session.SessionToken(context, android.content.ComponentName(context, PlaybackService::class.java))).buildAsync() }
        val player = withContext(Dispatchers.IO) { future.get(10, java.util.concurrent.TimeUnit.SECONDS) }
        fun text(node: android.view.accessibility.AccessibilityNodeInfo?): String = if (node == null) "" else buildString {
            append(node.text?.toString().orEmpty()); repeat(node.childCount) { append(' '); append(text(node.getChild(it))) }
        }
        fun root(): android.view.accessibility.AccessibilityNodeInfo? { if (android.os.Build.VERSION.SDK_INT >= 33) instrumentation.uiAutomation.clearCache(); return instrumentation.uiAutomation.rootInActiveWindow }
        fun focused(): String {
            fun find(node: android.view.accessibility.AccessibilityNodeInfo?): android.view.accessibility.AccessibilityNodeInfo? {
                if (node == null || node.isFocused) return node
                repeat(node.childCount) { find(node.getChild(it))?.let { result -> return result } }; return null
            }; return text(find(root())).trim()
        }
        suspend fun focus(label: String) { withTimeoutOrNull(10000) { while (!focused().startsWith(label)) delay(50) } ?: error("Expected $label; focused ${focused()}") }
        suspend fun keys(vararg codes: Int) { codes.forEach { instrumentation.sendKeyDownUpSync(it); delay(140) } }
        try {
            withContext(Dispatchers.Main) { player.pause(); player.setMediaItems(songs.map { playbackItem(it, it.lines.first().episodes.first(), "本地") }); activity.setContent { PlaybackScreen(player, {}, 0, {}, {}, artworkOnline = provider) } }
            focus("播放"); repeat(4) { keys(android.view.KeyEvent.KEYCODE_DPAD_RIGHT) }; focus("更多"); keys(android.view.KeyEvent.KEYCODE_DPAD_CENTER); focus("播放模式")
            repeat(3) { keys(android.view.KeyEvent.KEYCODE_DPAD_DOWN) }; focus("封面"); keys(android.view.KeyEvent.KEYCODE_DPAD_CENTER); focus("选择本地封面")
            repeat(4) { keys(android.view.KeyEvent.KEYCODE_DPAD_DOWN) }; focus("在线专辑封面候选"); keys(android.view.KeyEvent.KEYCODE_DPAD_CENTER); focus("MusicBrainz／CAA：已开启")
            keys(android.view.KeyEvent.KEYCODE_DPAD_DOWN, android.view.KeyEvent.KEYCODE_DPAD_DOWN); focus("搜索发行候选")
            keys(android.view.KeyEvent.KEYCODE_DPAD_CENTER); focus("Own Album (Live 2024)"); keys(android.view.KeyEvent.KEYCODE_DPAD_CENTER); focus("返回发行候选")
            withTimeout(5000) { while (!server.imageStarted) delay(20) }
            repeat(100) { withContext(Dispatchers.Main) { player.seekToNextMediaItem() }; delay(40) }
            withTimeout(5000) { while (withContext(Dispatchers.Main) { player.currentMediaItemIndex } != 100) delay(30) }
            withTimeout(3000) { while (!server.cancelled) delay(20) }
            focus("在线专辑封面候选"); keys(android.view.KeyEvent.KEYCODE_BACK); focus("封面"); keys(android.view.KeyEvent.KEYCODE_BACK); focus("更多")
            assertTrue(text(root()).contains("原创封面切歌 100"))
            assertFalse(text(root()).contains("确认绑定此专辑封面"))
            val prefs = context.getSharedPreferences("music-artwork", 0); assertTrue(songs.none { prefs.contains(it.id) })
            File(context.filesDir, "music-artwork-online-switch-verification.json").writeText(JSONObject().put("status", "passed").put("generatedAtMs", System.currentTimeMillis())
                .put("ownedSyntheticTracks", 101).put("sessionTrackChanges", 100).put("delayedBinaryClosedOnTrackChange", true)
                .put("oldPreviewNotPublishedOrBound", true).put("finalSessionIndex", 100).put("nativeProviderAccuracyCalibration", false).toString(2))
        } finally {
            withContext(Dispatchers.Main) { player.pause(); player.clearMediaItems(); player.release(); activity.finish() }
            songs.forEach(::cleanup); audio.delete(); provider.enable(previous); server.clearRetry(); server.close()
        }
    }

    private class Server(private val red: ByteArray, private val blue: ByteArray) : AutoCloseable {
        private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
        private val server = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
        val base = "http://127.0.0.1:${server.localPort}/"
        val requests = CopyOnWriteArrayList<Pair<String, Map<String, String>>>(); val arrived = CopyOnWriteArrayList<Long>()
        @Volatile var metadataCode = 200; @Volatile var imageCode = 200; @Volatile var retry = ""; @Volatile var stallImages = false
        @Volatile var imageDelayMs = 0L
        @Volatile var imageStarted = false; @Volatile var cancelled = false
        private val sockets = java.util.concurrent.ConcurrentHashMap.newKeySet<java.net.Socket>()
        fun provider() = MusicArtworkOnline(context, (base + "ws/2/release/").toHttpUrl(), base.toHttpUrl())
        fun clearRetry() { context.getSharedPreferences("music-online", 0).edit().remove("retry:${stableId("http", "127.0.0.1", server.localPort.toString())}").commit() }
        private val worker = kotlin.concurrent.thread(isDaemon = true) {
            while (!server.isClosed) try {
                val socket = server.accept(); sockets += socket
                kotlin.concurrent.thread(isDaemon = true) { try { socket.use {
                    socket.soTimeout = 10000; val reader = socket.getInputStream().bufferedReader(); val first = reader.readLine(); val headers = mutableMapOf<String, String>()
                    while (true) { val line = reader.readLine() ?: break; if (line.isBlank()) break; headers[line.substringBefore(':').lowercase()] = line.substringAfter(':').trim() }
                    requests += first to headers; arrived += android.os.SystemClock.elapsedRealtime()
                    val url = (base.trimEnd('/') + first.substringAfter(' ').substringBefore(' ')).toHttpUrl(); val path = url.encodedPath
                    var code = 200; var location = ""; var body = byteArrayOf()
                    if (path.startsWith("/ws/")) {
                        val offset = url.queryParameter("offset")?.toInt() ?: 0
                        val rows = JSONArray(); val range = if (offset == 0) 1..25 else 26..27
                        range.forEach { n -> rows.put(JSONObject().put("id", id(n)).put("title", when (n) { 1 -> "Own Album (Live 2024)"; 26 -> "Own Album Deluxe"; 27 -> "No Cover Album"; else -> "Owned Edition $n" })
                            .put("artist-credit", JSONArray().put(JSONObject().put("name", "Original Artist"))).put("date", "2024").put("country", "CN").put("status", "Official").put("disambiguation", "owned fixture")) }
                        body = JSONObject().put("count", 27).put("releases", rows).toString().toByteArray()
                    } else if (path.startsWith("/release/") && path.endsWith("-500.png")) { code = 307; location = base + "download/mbid-${path.split('/')[2]}/${path.substringAfterLast('/')}" }
                    else if (path.startsWith("/download/mbid-") && path.endsWith("/index.json")) {
                        val releaseId = path.substringAfter("/download/mbid-").substringBefore('/')
                        body = frontBody(releaseId)
                    } else if (path.startsWith("/download/")) {
                        imageStarted = true
                        if (stallImages) {
                            socket.getOutputStream().apply { write("HTTP/1.1 200 OK\r\nContent-Length: 1000\r\n\r\n".toByteArray()); flush() }
                            cancelled = socket.getInputStream().read() == -1; return@thread
                        }
                        if (imageDelayMs > 0) Thread.sleep(imageDelayMs)
                        code = imageCode; body = if (path.contains("11-500")) blue else red
                    } else if (path.startsWith("/release/")) {
                        val releaseId = path.substringAfter("/release/").trim('/')
                        code = if (releaseId == id(27)) 404 else metadataCode
                        if (code == 200) { code = 307; location = base + "download/mbid-$releaseId/index.json" }
                    } else code = 404
                    val redirect = if (location.isBlank()) "" else "Location: $location\r\n"; val backoff = if (retry.isBlank()) "" else "Retry-After: $retry\r\n"
                    socket.getOutputStream().apply { write("HTTP/1.1 $code Owned\r\nContent-Length: ${body.size}\r\n${redirect}${backoff}Connection: close\r\n\r\n".toByteArray()); write(body); flush() }
                } } catch (_: Exception) { } finally { sockets -= socket } }
            } catch (_: Exception) { }
        }
        private fun frontBody(releaseId: String): ByteArray {
            fun image(n: Int, front: Boolean, approved: Boolean) = JSONObject().put("id", n.toString()).put("front", front).put("approved", approved)
                .put("image", base + "release/$releaseId/$n.png").put("thumbnails", JSONObject().put("500", base + "release/$releaseId/$n-500.png"))
            return JSONObject().put("release", "https://musicbrainz.org/release/$releaseId")
                .put("images", JSONArray().put(image(9, false, true)).put(image(10, true, true)).put(image(11, true, false))).toString().toByteArray()
        }
        override fun close() { server.close(); sockets.toList().forEach { runCatching { it.close() } }; worker.join(1000) }
        companion object { fun id(value: Int) = "00000000-0000-0000-0000-%012d".format(value) }
    }
}
