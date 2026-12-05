package com.freedesk.tv

import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import androidx.test.platform.app.InstrumentationRegistry
import androidx.activity.compose.setContent
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import org.json.JSONObject
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

class MusicAssetsDeviceTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private fun picture(color: Int) = Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888).let { bitmap ->
        bitmap.eraseColor(color)
        try { java.io.ByteArrayOutputStream().apply { bitmap.compress(Bitmap.CompressFormat.PNG, 100, this) }.toByteArray() }
        finally { bitmap.recycle() }
    }
    private fun media(file: File) = Media(stableId(file.path), "local", file.path, "原创样本", domain = "music",
        lines = listOf(PlayLine("本地", listOf(Episode(file.name, Uri.fromFile(file).toString())))))

    @Test fun manualRebindingSameUriUndoRemovalAndRevisionIsolation() = runBlocking {
        val dir = File(context.cacheDir, "assets-${java.util.UUID.randomUUID()}").apply { mkdirs() }
        val song = media(File(dir, "audio.wav").apply { writeBytes(ByteArray(10)) })
        val assets = MusicAssets(context)
        val cover = File(dir, "manual.png"); val lrc = File(dir, "manual.lrc")
        try {
            cover.writeBytes(picture(Color.RED)); lrc.writeText("[00:01.00]第一份歌词")
            assets.bindCover(song, Uri.fromFile(cover)); assets.bindLyrics(song, Uri.fromFile(lrc))
            val first = assets.load(song)
            assertEquals("第一份歌词", first.lyrics!!.lines.first().text)
            val red = File(Uri.parse(first.cover).path!!).readBytes()
            cover.writeBytes(picture(Color.BLUE)); lrc.writeText("[00:01.00]第二份歌词")
            assets.bindCover(song, Uri.fromFile(cover)); assets.bindLyrics(song, Uri.fromFile(lrc))
            val second = assets.load(song)
            assertEquals("第二份歌词", second.lyrics!!.lines.first().text)
            assertFalse(red.contentEquals(File(Uri.parse(second.cover).path!!).readBytes()))
            assets.undoCover(song); assets.undoLyrics(song)
            val undone = assets.load(song)
            assertEquals("第一份歌词", undone.lyrics!!.lines.first().text)
            assertArrayEquals(red, File(Uri.parse(undone.cover).path!!).readBytes())
            assertTrue(runCatching { assets.load(song.copy(fileRevision = "changed")) }.isFailure)
            assets.removeCover(song); assets.removeLyrics(song)
            assertFalse(assets.manualCover(song))
            assets.undoCover(song); assets.undoLyrics(song)
            assertEquals("第一份歌词", assets.load(song).lyrics!!.lines.first().text)
            val malformed = File(dir, "bad.png").apply { writeBytes(ByteArray(20)) }
            assertTrue(runCatching { assets.bindCover(song, Uri.fromFile(malformed)) }.isFailure)
            assertEquals("手工封面", assets.load(song).coverStatus)
            File(context.filesDir, "music-assets-manual-verification.json").writeText(JSONObject().put("status", "passed")
                .put("sameUriRebinding", true).put("undoRestoresContent", true).put("revisionIsolation", true).put("invalidImagePreservesBinding", true).toString(2))
        } finally {
            context.getSharedPreferences("lyrics", 0).edit().remove(song.id).remove("stamp:${song.id}").remove("key:${song.id}").remove("previous:${song.id}").commit()
            context.getSharedPreferences("music-artwork", 0).edit().remove(song.id).remove("previous:${song.id}").commit()
            dir.listFiles().orEmpty().forEach { it.delete() }; dir.delete()
        }
    }

    @Test fun ownedWebDavSidecarCacheAuthFailureAndCancellation() = runBlocking {
        val server = AssetServer(picture(Color.GREEN))
        val registry = MusicLocations(context); val location = registry.add("webdav", "原创资源样本")
        try {
            registry.settings(location.id).save(NasCredentials("http://127.0.0.1:${server.port}/dav/"))
            val current = registry.get(location.id)
            val song = current.media(current.resolve("song.wav"), "song.wav", "r1")
            val assets = MusicAssets(context)
            val first = assets.load(song)
            assertEquals("目录歌词", first.lyrics!!.lines.first().text); assertEquals("同目录封面", first.coverStatus)
            val lyricRequests = server.hits["/dav/song.lrc"]!!.get()
            server.status = 401
            val cached = assets.load(song)
            assertEquals("目录歌词", cached.lyrics!!.lines.first().text)
            assertEquals(lyricRequests, server.hits["/dav/song.lrc"]!!.get())
            assets.load(song, refresh = "cover")
            assertEquals(lyricRequests, server.hits["/dav/song.lrc"]!!.get())
            val failed = assets.load(song.copy(fileRevision = "r2"))
            assertNull(failed.lyrics); assertEquals("", failed.cover)
            server.status = 200
            assertEquals("目录歌词", assets.load(song.copy(fileRevision = "r2")).lyrics!!.lines.first().text)
            server.stall = true
            val job = launch(Dispatchers.IO) { assets.load(current.media(current.resolve("slow.wav"), "slow.wav", "r3")) }
            withTimeout(5000) { while (server.hits["/dav/slow.lrc"]?.get() != 1) delay(20) }
            val start = android.os.SystemClock.elapsedRealtime(); job.cancelAndJoin()
            assertTrue(android.os.SystemClock.elapsedRealtime() - start < 2500)
            withTimeout(3000) { while (!server.closedStalled) delay(20) }
            server.stall = false; server.etag = "\"v1\""
            val versioned = song.copy(fileRevision = WebDav.revision("10", "", server.etag))
            assertEquals("目录歌词", assets.load(versioned).lyrics!!.lines.first().text)
            server.etag = "\"v2\""
            assertTrue(runCatching { assets.load(versioned) }.isFailure)
            assertEquals("目录歌词", assets.load(song.copy(fileRevision = WebDav.revision("10", "", server.etag))).lyrics!!.lines.first().text)
            File(context.filesDir, "music-assets-webdav-verification.json").writeText(JSONObject().put("status", "passed")
                .put("sidecarLyrics", true).put("directoryCover", true).put("independentSuccessCache", true)
                .put("authenticationFailureNotCachedAsMissing", true).put("cancelClosesConnection", true).put("changedAudioEtagRejectsOldRevision", true).toString(2))
        } finally { registry.delete(location.id); server.close() }
    }

    @Test fun embeddedUsltDecodesUtf8AndUtf16() {
        fun frame(text: String, encoding: Int, charset: java.nio.charset.Charset) = byteArrayOf(encoding.toByte()) + "eng".toByteArray() + (if (encoding == 1) byteArrayOf(0, 0) else byteArrayOf(0)) + text.toByteArray(charset)
        assertEquals("原创歌词", MusicAssets.uslt(frame("原创歌词", 3, Charsets.UTF_8))!!.toString(Charsets.UTF_8))
        assertEquals("双字节歌词", MusicAssets.uslt(frame("双字节歌词", 1, Charsets.UTF_16))!!.toString(Charsets.UTF_8))
        assertNull(MusicAssets.uslt(byteArrayOf(0, 1)))
    }

    @Test fun embeddedId3ArtworkAndLyricsAreReadWithoutDownloadingWholeAudio() = runBlocking {
        val dir = File(context.cacheDir, "id3-assets-${java.util.UUID.randomUUID()}").apply { mkdirs() }
        fun frame(name: String, data: ByteArray) = name.toByteArray() + java.nio.ByteBuffer.allocate(4).putInt(data.size).array() + byteArrayOf(0, 0) + data
        val frames = frame("APIC", byteArrayOf(0) + "image/png".toByteArray() + byteArrayOf(0, 3, 0) + picture(Color.CYAN)) +
            frame("USLT", byteArrayOf(3) + "eng".toByteArray() + byteArrayOf(0) + "[00:01.00]内嵌原创歌词".toByteArray())
        val size = frames.size
        val file = File(dir, "owned.mp3").apply { writeBytes("ID3".toByteArray() + byteArrayOf(3, 0, 0, ((size shr 21) and 127).toByte(), ((size shr 14) and 127).toByte(), ((size shr 7) and 127).toByte(), (size and 127).toByte()) + frames + ByteArray(100)) }
        try {
            val loaded = MusicAssets(context).load(media(file))
            assertEquals("内嵌原创歌词", loaded.lyrics!!.lines.first().text)
            assertEquals("内嵌封面", loaded.coverStatus)
            assertTrue(File(Uri.parse(loaded.cover).path!!).length() > 0)
            val cache = File(context.cacheDir, "music-assets-v1")
            val stamp = MusicAssets(context).stamp(media(file))
            for (kind in listOf("lyrics", "cover")) {
                File(cache, "${stableId(stamp, kind)}.json").writeText(JSONObject().put("savedAt", System.currentTimeMillis() - 31L * 24 * 60 * 60 * 1000).toString())
            }
            file.writeBytes(ByteArray(10))
            val expired = MusicAssets(context).load(media(file))
            assertNull(expired.lyrics); assertEquals("", expired.cover)
            assertTrue(File(cache, "${stableId(stamp, "lyrics-missing")}.json").isFile)
            file.writeBytes("ID3".toByteArray() + byteArrayOf(3, 0, 0, ((size shr 21) and 127).toByte(), ((size shr 14) and 127).toByte(), ((size shr 7) and 127).toByte(), (size and 127).toByte()) + frames)
            assertNull(MusicAssets(context).load(media(file)).lyrics)
            File(cache, "${stableId(stamp, "lyrics-missing")}.json").writeText(JSONObject().put("savedAt", System.currentTimeMillis() - 16L * 60 * 1000).toString())
            assertEquals("内嵌原创歌词", MusicAssets(context).load(media(file)).lyrics!!.lines.first().text)
            assertEquals("内嵌原创歌词", MusicAssets(context).load(media(file), refresh = "all").lyrics!!.lines.first().text)
            assertEquals("内嵌原创歌词", MusicAssets(context).load(media(file)).lyrics!!.lines.first().text)
        } finally { file.delete(); dir.delete() }
    }

    @Test fun availableLyricsPublishBeforeStalledCoverAndCoverCancellationClosesSocket() = runBlocking {
        val server = AssetServer(picture(Color.GREEN)).apply { stallCover = true }
        val registry = MusicLocations(context); val location = registry.add("webdav", "分资源延迟样本")
        try {
            registry.settings(location.id).save(NasCredentials("http://127.0.0.1:${server.port}/dav/"))
            val profile = registry.get(location.id); val song = profile.media(profile.resolve("song.wav"), "song.wav")
            val available = CompletableDeferred<Lyrics>()
            val job = launch(Dispatchers.IO) { MusicAssets(context).load(song) { value, _ -> if (value != null) available.complete(value) } }
            assertEquals("目录歌词", withTimeout(3000) { available.await() }.lines.first().text)
            withTimeout(5000) { while (server.hits["/dav/cover.jpg"]?.get() != 1) delay(20) }
            assertTrue(job.isActive)
            val start = android.os.SystemClock.elapsedRealtime(); job.cancelAndJoin()
            assertTrue(android.os.SystemClock.elapsedRealtime() - start < 2500)
            withTimeout(3000) { while (!server.closedStalled) delay(20) }
            File(context.filesDir, "music-assets-independent-verification.json").writeText(JSONObject().put("status", "passed")
                .put("lyricsPublishedBeforeCoverCompletes", true).put("cancelStalledCoverClosesSocket", true).toString(2))
        } finally { registry.delete(location.id); server.close() }
    }

    @Test fun delayedOldLyricsCannotOverwriteNextTrackAndArtworkPanelWorksWithRemote() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.setInTouchMode(false)
        val server = AssetServer(picture(Color.GREEN)).apply { stall = true }
        val registry = MusicLocations(context); val location = registry.add("webdav", "切歌资源样本")
        val activity = instrumentation.startActivitySync(android.content.Intent(context, MainActivity::class.java).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
        val future = withContext(Dispatchers.Main) { androidx.media3.session.MediaController.Builder(context,
            androidx.media3.session.SessionToken(context, android.content.ComponentName(context, PlaybackService::class.java))).buildAsync() }
        val controller = withContext(Dispatchers.IO) { future.get(10, java.util.concurrent.TimeUnit.SECONDS) }
        fun labels(node: android.view.accessibility.AccessibilityNodeInfo?): String = if (node == null) "" else buildString {
            append(node.text?.toString().orEmpty()); repeat(node.childCount) { append(' '); append(labels(node.getChild(it))) }
        }.trim()
        fun root(): android.view.accessibility.AccessibilityNodeInfo? {
            if (android.os.Build.VERSION.SDK_INT >= 33) instrumentation.uiAutomation.clearCache()
            return instrumentation.uiAutomation.rootInActiveWindow
        }
        fun focused(): String {
            fun find(node: android.view.accessibility.AccessibilityNodeInfo?): android.view.accessibility.AccessibilityNodeInfo? {
                if (node == null || node.isFocused) return node
                repeat(node.childCount) { find(node.getChild(it))?.let { result -> return result } }; return null
            }
            return labels(find(root()))
        }
        suspend fun focus(text: String) { withTimeoutOrNull(10000) { while (!focused().startsWith(text)) delay(60) } ?: error("Expected $text; focused ${focused()}") }
        suspend fun keys(vararg codes: Int) { codes.forEach { instrumentation.sendKeyDownUpSync(it); delay(150) } }
        try {
            registry.settings(location.id).save(NasCredentials("http://127.0.0.1:${server.port}/dav/"))
            val profile = registry.get(location.id)
            val slow = profile.media(profile.resolve("slow.wav"), "slow.wav")
            val next = profile.media(profile.resolve("song.wav"), "song.wav")
            withContext(Dispatchers.Main) {
                controller.pause(); controller.clearMediaItems(); controller.setMediaItem(playbackItem(slow, slow.lines.first().episodes.first(), "WebDAV"))
                activity.setContent { PlaybackScreen(controller, {}, 0, {}, {}) }
            }
            withTimeout(8000) { while (server.hits["/dav/slow.lrc"]?.get() != 1) delay(30) }
            withContext(Dispatchers.Main) { controller.setMediaItem(playbackItem(next, next.lines.first().episodes.first(), "WebDAV")) }
            withTimeout(10000) { while (!labels(root()).contains("目录歌词")) delay(60) }
            withTimeout(3000) { while (!server.closedStalled) delay(30) }
            delay(300); assertTrue(labels(root()).contains("目录歌词"))
            focus("播放"); repeat(4) { keys(android.view.KeyEvent.KEYCODE_DPAD_RIGHT) }; focus("更多")
            keys(android.view.KeyEvent.KEYCODE_DPAD_CENTER); focus("播放模式")
            repeat(3) { keys(android.view.KeyEvent.KEYCODE_DPAD_DOWN) }; focus("封面")
            keys(android.view.KeyEvent.KEYCODE_DPAD_CENTER); focus("选择本地封面")
            keys(android.view.KeyEvent.KEYCODE_DPAD_DOWN); focus("移除手工封面")
            keys(android.view.KeyEvent.KEYCODE_DPAD_DOWN); focus("撤销封面绑定操作")
            keys(android.view.KeyEvent.KEYCODE_BACK); focus("封面")
            keys(android.view.KeyEvent.KEYCODE_BACK); focus("更多")
            val screenshot = instrumentation.uiAutomation.takeScreenshot()
            File(context.filesDir, "music-assets-player.png").outputStream().use { screenshot.compress(Bitmap.CompressFormat.PNG, 100, it) }; screenshot.recycle()
            File(context.filesDir, "music-assets-remote-verification.json").writeText(JSONObject().put("status", "passed")
                .put("delayedOldRequestCancelledOnTrackChange", true).put("nextTrackLyricsRemainVisible", true)
                .put("sixKeyArtworkPanelAndFocusReturn", true).toString(2))
        } finally {
            withContext(Dispatchers.Main) { controller.pause(); controller.clearMediaItems(); controller.release(); activity.finish() }
            registry.delete(location.id); server.close()
        }
    }

    @Test fun hundredActualMusicSwitchesCancelDelayedLyricsAndCoversWithoutStaleAssets() = runBlocking<Unit> {
        val inst = InstrumentationRegistry.getInstrumentation()
        inst.setInTouchMode(false)
        val app = context.applicationContext as FreedeskApplication
        val savedQueue = app.library.musicSession()
        val server = AssetServer(picture(Color.GREEN), MusicDeviceTest().tone().readBytes()).apply { stall = true; stallCover = true }
        val registry = MusicLocations(context); val location = registry.add("webdav", "100次自有切歌")
        val activity = inst.startActivitySync(android.content.Intent(context, MainActivity::class.java).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
        val pending = withContext(Dispatchers.Main) { androidx.media3.session.MediaController.Builder(context,
            androidx.media3.session.SessionToken(context, android.content.ComponentName(context, PlaybackService::class.java))).buildAsync() }
        val player = withContext(Dispatchers.IO) { pending.get(10, java.util.concurrent.TimeUnit.SECONDS) }
        val songs = mutableListOf<Media>(); val samples = org.json.JSONArray(); val cancellations = org.json.JSONArray()
        fun resources(index: Int) = JSONObject().put("switch", index)
            .put("fd", File("/proc/self/fd").list()!!.size).put("threads", File("/proc/self/task").list()!!.size)
            .put("javaUsedBytes", Runtime.getRuntime().totalMemory() - Runtime.getRuntime().freeMemory())
            .put("nativeAllocatedBytes", android.os.Debug.getNativeHeapAllocatedSize())
        fun labels(): String {
            inst.uiAutomation.clearCache()
            fun read(node: android.view.accessibility.AccessibilityNodeInfo?): String = if (node == null) "" else buildString {
                append(node.text?.toString().orEmpty()); repeat(node.childCount) { append(' '); append(read(node.getChild(it))) }
            }
            return read(inst.uiAutomation.rootInActiveWindow)
        }
        try {
            registry.settings(location.id).save(NasCredentials("http://127.0.0.1:${server.port}/dav/"))
            val profile = registry.get(location.id)
            withContext(Dispatchers.Main) { player.pause(); player.clearMediaItems(); activity.setContent { PlaybackScreen(player, {}, 0, {}, {}) } }
            var baseline: JSONObject? = null
            for (index in 0..100) {
                val folder = if (index == 100) "rapid-final" else "rapid-$index"
                val path = "$folder/${if (index % 2 == 0 && index != 100) "slow" else "song"}.wav"
                val media = profile.media(profile.resolve(path), path).copy(title = "自有切歌$index")
                songs += media
                val item = playbackItem(media, media.lines.first().episodes.first(), "WebDAV", "owned-rapid-$index")
                val start = android.os.SystemClock.elapsedRealtime()
                withContext(Dispatchers.Main) { player.setMediaItem(item); player.prepare(); player.play() }
                withTimeout(8000) { while (withContext(Dispatchers.Main) { player.currentMediaItem?.mediaId != item.mediaId || player.playbackState != androidx.media3.common.Player.STATE_READY || !player.isPlaying }) {
                    withContext(Dispatchers.Main) { player.playerError }?.let { throw it }; delay(15)
                } }
                if (index < 100) withTimeout(8000) { while (server.stalledStarted.get() != index + 1) delay(15) }
                if (index > 0) {
                    withTimeout(2500) { while (server.stalledClosed.get() < index) delay(10) }
                    val observed = android.os.SystemClock.elapsedRealtime() - start
                    assertTrue("Cancellation and next-track readiness took $observed ms", observed <= 2500)
                    cancellations.put(observed)
                }
                val visible = labels()
                Regex("歌词:rapid-(\\d+)").findAll(visible).forEach { assertEquals("Old lyrics after switch $index", index, it.groupValues[1].toInt()) }
                if (index % 10 == 0) resources(index).also { samples.put(it); if (index == 0) baseline = it }
            }
            withTimeout(8000) { while (!labels().contains("歌词:rapid-final")) delay(30) }
            delay(500)
            assertEquals(100, server.stalledStarted.get()); assertEquals(100, server.stalledClosed.get()); assertEquals(0, server.activeStalled.get())
            val assets = MusicAssets(context)
            val cache = File(context.cacheDir, "music-assets-v1")
            songs.dropLast(1).forEach { song -> listOf("cover", "cover-missing").forEach { kind -> assertFalse(File(cache, "${stableId(assets.stamp(song), kind)}.bin").exists()) } }
            val last = assets.load(songs.last())
            assertEquals("歌词:rapid-final", last.lyrics!!.lines.first().text)
            val bitmap = android.graphics.BitmapFactory.decodeFile(Uri.parse(last.cover).path!!)
            assertEquals(Color.GREEN, bitmap.getPixel(0, 0)); bitmap.recycle()
            val after = resources(100); samples.put(after)
            assertTrue("Unbounded file descriptors", after.getInt("fd") <= baseline!!.getInt("fd") + 24)
            inst.uiAutomation.takeScreenshot()?.let { image -> File(context.filesDir, "music-assets-hundred.png").outputStream().use { image.compress(Bitmap.CompressFormat.PNG, 100, it) }; image.recycle() }
            File(context.filesDir, "music-assets-hundred.json").writeText(JSONObject().put("status", "passed")
                .put("actualPlayerTransitions", 100).put("readyAndPlayingTracksIncludingInitial", 101)
                .put("cancelledLyrics", 50).put("cancelledCovers", 50).put("closedStalledConnections", server.stalledClosed.get())
                .put("cancellationObservationMs", cancellations).put("samples", samples).put("staleLyricsObserved", false)
                .put("cancelledTracksDidNotCacheCovers", true).put("finalLyricsAndCoverIdentityVerified", true)
                .put("scope", "Huawei, owned 8kHz mono WAV and loopback WebDAV; not all formats, SMB, public providers or eight-hour acceptance.")
                .put("thirdPartyCodeExecuted", false).toString(2))
        } finally {
            withContext(Dispatchers.Main) { player.pause(); player.stop(); player.clearMediaItems(); player.release(); activity.finish() }
            delay(300)
            songs.forEach { app.library.deleteHistory(it.id) }
            val cache = File(context.cacheDir, "music-assets-v1"); val assets = MusicAssets(context)
            songs.forEach { media -> listOf("lyrics", "lyrics-missing", "cover", "cover-missing").forEach { kind ->
                val key = stableId(assets.stamp(media), kind); File(cache, "$key.bin").delete(); File(cache, "$key.json").delete()
            } }
            registry.delete(location.id); server.close()
            if (savedQueue == null) app.library.writableDatabase.delete("music_session", "id=1", null) else app.library.saveMusicSession(savedQueue)
        }
    }

    @Test fun cancellingPlatformArtworkProbeInterruptsNativeMetadataRead() = runBlocking {
        val server = AssetServer(picture(Color.GREEN)).apply { stallNative = true }
        val registry = MusicLocations(context); val location = registry.add("webdav", "内嵌封面取消样本")
        try {
            registry.settings(location.id).save(NasCredentials("http://127.0.0.1:${server.port}/dav/"))
            val profile = registry.get(location.id)
            val job = launch(Dispatchers.IO) { MusicAssets(context).load(profile.media(profile.resolve("song.wav"), "song.wav")) }
            withTimeout(5000) { while ((server.hits["/dav/song.wav"]?.get() ?: 0) < 2) delay(20) }
            delay(100)
            val start = android.os.SystemClock.elapsedRealtime(); job.cancelAndJoin()
            val elapsed = android.os.SystemClock.elapsedRealtime() - start
            assertTrue("Native metadata cancellation took $elapsed ms", elapsed < 2500)
            withTimeout(3000) { while (!server.closedStalled) delay(20) }
            File(context.filesDir, "music-assets-native-cancel-verification.json").writeText(JSONObject().put("status", "passed")
                .put("platformMetadataNetworkReadInterrupted", true).put("cancelAndJoinMs", elapsed).toString(2))
        } finally { registry.delete(location.id); server.close() }
    }

    private class AssetServer(private val image: ByteArray, private val audio: ByteArray = ByteArray(10)) : AutoCloseable {
        private val server = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
        val port get() = server.localPort
        val hits = ConcurrentHashMap<String, AtomicInteger>()
        @Volatile var status = 200
        @Volatile var stall = false
        @Volatile var stallCover = false
        @Volatile var stallNative = false
        @Volatile var closedStalled = false
        val stalledStarted = AtomicInteger()
        val stalledClosed = AtomicInteger()
        val activeStalled = AtomicInteger()
        @Volatile var etag = ""
        private val clients = java.util.Collections.synchronizedList(mutableListOf<java.net.Socket>())
        private val worker = kotlin.concurrent.thread(isDaemon = true) {
            while (!server.isClosed) try {
                val socket = server.accept(); clients.add(socket)
                kotlin.concurrent.thread(isDaemon = true) {
                    var blocked = false
                    try { socket.use {
                        socket.soTimeout = 10000
                        val reader = socket.getInputStream().bufferedReader()
                        val path = reader.readLine().substringAfter(' ').substringBefore(' ')
                        while (reader.readLine()?.isNotBlank() == true) { }
                        hits.getOrPut(path) { AtomicInteger() }.incrementAndGet()
                        if (!path.contains("/rapid-final/") && (stall && path.endsWith("slow.lrc") || stallCover && path.endsWith("cover.jpg") || stallNative && path.endsWith("song.wav") && hits[path]!!.get() >= 2)) {
                            blocked = true; activeStalled.incrementAndGet(); stalledStarted.incrementAndGet()
                            socket.getOutputStream().apply { write("HTTP/1.1 200 OK\r\nContent-Length: 1000\r\n\r\n".toByteArray()); flush() }
                            closedStalled = socket.getInputStream().read() == -1
                        } else {
                            val body = when { path.endsWith(".lrc") -> (if (path.contains("/rapid-")) "[00:00.00]歌词:${path.substringBeforeLast('/').substringAfterLast('/')}" else "[00:01.00]目录歌词").toByteArray(); path.endsWith("cover.jpg") -> image; else -> audio }
                            val code = if (status != 200) status else if (path.endsWith("folder.jpg")) 404 else 200
                            val revision = if (etag.isBlank()) "" else "ETag: $etag\r\n"
                            socket.getOutputStream().apply { write("HTTP/1.1 $code Owned\r\nContent-Length: ${body.size}\r\n${revision}Connection: close\r\n\r\n".toByteArray()); write(body); flush() }
                        }
                    } } catch (_: Exception) { if (stall) closedStalled = true }
                    finally { if (blocked) { activeStalled.decrementAndGet(); stalledClosed.incrementAndGet() }; clients.remove(socket) }
                }
            } catch (_: Exception) { }
        }
        override fun close() { server.close(); synchronized(clients) { clients.toList().forEach { it.close() } }; worker.join(1000) }
    }
}
