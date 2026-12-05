package com.freedesk.tv

import android.content.Context
import android.net.Uri
import androidx.activity.compose.setContent
import androidx.compose.runtime.mutableStateOf
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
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

class MusicLyricsOnlineDeviceTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext
    private fun original(file: File) = Media(stableId(file.path), "local", file.path, "Same Song (Live 2024)", artist = "Original Artist", album = "Stage", durationMs = 180000,
        domain = "music", lines = listOf(PlayLine("本地", listOf(Episode(file.name, Uri.fromFile(file).toString())))))
    private fun cleanupSong(media: Media) {
        val prefs = context.getSharedPreferences("lyrics", 0)
        val uris = listOf(prefs.getString(media.id, ""), prefs.getString("previous:${media.id}", "")?.let { runCatching { JSONObject(it).optString("uri") }.getOrNull() })
        prefs.edit().apply { listOf(media.id, "stamp:${media.id}", "key:${media.id}", "candidate:${media.id}", "previous:${media.id}", "cueTimeBase:${media.id}").forEach(::remove) }.commit()
        uris.filterNotNull().filter { it.startsWith("file:") }.map { File(Uri.parse(it).path.orEmpty()) }
            .filter { it.parentFile == File(context.filesDir, "music-manual-lyrics") && it.name.matches(Regex("[0-9a-f]{64}\\.lrc")) }.forEach { it.delete() }
    }

    @Test fun optInHeadersThrottleRetryAfterAndCancelledResponseUseOnlyOwnedMetadata() = runBlocking {
        val server = Server(); val prefs = context.getSharedPreferences("music-online", 0); val previous = prefs.getBoolean("lrclib", false)
        val provider = MusicLyricsOnline(context, server.endpoint.toHttpUrl())
        try {
            provider.enable(false)
            assertTrue(runCatching { provider.search("Owned title", "Owned artist") }.isFailure); assertTrue(server.requests.isEmpty())
            provider.enable(true)
            assertEquals(4, provider.search("Same Song (Live 2024)", "Original Artist").size)
            val first = server.requests.first()
            assertTrue(first.first.contains("track_name=Same%20Song%20%28Live%202024%29"))
            assertFalse(first.second.containsKey("authorization")); assertFalse(first.first.contains("smb:")); assertTrue(first.second["user-agent"]!!.startsWith("Freedesk-TV/1.0.0"))
            provider.search("Owned next", "")
            assertTrue(server.arrived[1] - server.arrived[0] >= 250)
            server.code = 429; server.retry = "2"
            assertTrue(runCatching { provider.search("Rate limit", "") }.isFailure)
            val count = server.requests.size
            assertTrue(runCatching { MusicLyricsOnline(context, server.endpoint.toHttpUrl()).search("Blocked retry", "") }.isFailure)
            assertEquals(count, server.requests.size)
            delay(2100); server.code = 200; server.stall = true
            val pending = launch(Dispatchers.IO) { provider.search("Delayed", "") }
            withTimeout(5000) { while (server.requests.size == count) delay(20) }
            val start = android.os.SystemClock.elapsedRealtime(); pending.cancelAndJoin()
            assertTrue(android.os.SystemClock.elapsedRealtime() - start < 2500)
            withTimeout(3000) { while (!server.cancelled) delay(20) }
            server.stall = false
            assertEquals(4, provider.search("After cancellation", "").size)
            File(context.filesDir, "music-lyrics-online-protocol-verification.json").writeText(JSONObject().put("status", "passed")
                .put("ownedLoopbackOnly", true).put("optInRequired", true).put("noCredentialsOrAudioPaths", true)
                .put("sequentialThrottle", true).put("retryAfterPersistsAcrossClientInstances", true).put("cancellationClosesSocket", true).toString(2))
        } finally { provider.enable(previous); prefs.edit().remove("retry:${stableId(server.endpoint)}").commit(); server.close() }
    }

    @Test fun candidateBindingSurvivesAssetCacheEvictionPreservesOriginAndUndoCueTimeBase() = runBlocking {
        val audio = File(context.cacheDir, "online-binding-${java.util.UUID.randomUUID()}.wav").apply { writeBytes(ByteArray(10)) }
        val media = original(audio).copy(segment = CueSegment("owned-cue", "owned-revision", 1000, 2000))
        val lrc = File(context.cacheDir, "online-old-${java.util.UUID.randomUUID()}.lrc").apply { writeText("[00:01.00]原先手工歌词") }
        val assets = MusicAssets(context); val prefs = context.getSharedPreferences("lyrics", 0)
        try {
            assets.bindLyrics(media, Uri.fromFile(lrc)); prefs.edit().putString("cueTimeBase:${media.id}", "file").commit()
            val candidate = LyricsCandidate("42", media.title, media.artist, media.album, 180000, "[00:01.00]人工确认原创歌词", false)
            assets.bindCandidate(media, candidate, assets.stamp(media))
            assertEquals("track", prefs.getString("cueTimeBase:${media.id}", ""))
            val binding = JSONObject(prefs.getString("candidate:${media.id}", "")!!)
            assertEquals("42", binding.getString("id")); assertEquals(candidate.revision, binding.getString("revision"))
            val key = prefs.getString("key:${media.id}", "")!!
            val cache = File(context.cacheDir, "music-assets-v1")
            listOf("bin", "json").forEach { File(cache, "${stableId(assets.stamp(media), "lyrics-manual:$key")}.$it").delete() }
            val reloaded = MusicAssets(context).load(media)
            assertEquals("人工确认原创歌词", reloaded.lyrics!!.lines.first().text); assertTrue(reloaded.lyricsStatus.contains("LRCLIB"))
            assets.undoLyrics(media)
            assertEquals("file", prefs.getString("cueTimeBase:${media.id}", ""))
            assertNull(prefs.getString("candidate:${media.id}", null))
            assertEquals("原先手工歌词", assets.load(media).lyrics!!.lines.first().text)
            assets.undoLyrics(media)
            assertEquals("人工确认原创歌词", assets.load(media).lyrics!!.lines.first().text)
            assertTrue(runCatching { assets.bindCandidate(media.copy(fileRevision = "changed"), candidate, assets.stamp(media)) }.isFailure)
            assertTrue(runCatching { assets.bindCandidate(media, candidate.copy(instrumental = true), assets.stamp(media)) }.isFailure)
            File(context.filesDir, "music-lyrics-online-binding-verification.json").writeText(JSONObject().put("status", "passed")
                .put("manualChoicePersistsBeyondDisposableCache", true).put("providerIdAndRevisionRetained", true)
                .put("undoRestoresPreviousLyricsAndCueTimeBase", true).put("changedIdentityRejected", true).put("instrumentalNotFakeLyrics", true).toString(2))
        } finally { cleanupSong(media); audio.delete(); lrc.delete() }
    }

    @Test fun sixKeysEditSearchPreviewKeepCandidateAnchorConfirmAndReturnThroughPlayerMenus() = runBlocking {
        val server = Server(); val prefs = context.getSharedPreferences("music-online", 0); val previous = prefs.getBoolean("lrclib", false)
        val provider = MusicLyricsOnline(context, server.endpoint.toHttpUrl()); provider.enable(false)
        val audio = File(context.cacheDir, "online-remote-${java.util.UUID.randomUUID()}.wav").apply { writeBytes(ByteArray(10)) }; val media = original(audio)
        val activity = instrumentation.startActivitySync(android.content.Intent(context, MainActivity::class.java).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
        val completed = mutableStateOf(false)
        fun label(node: android.view.accessibility.AccessibilityNodeInfo?): String = if (node == null) "" else buildString {
            append(node.text?.toString().orEmpty()); repeat(node.childCount) { append(' '); append(label(node.getChild(it))) }
        }.trim()
        fun root(): android.view.accessibility.AccessibilityNodeInfo? { if (android.os.Build.VERSION.SDK_INT >= 33) instrumentation.uiAutomation.clearCache(); return instrumentation.uiAutomation.rootInActiveWindow }
        fun focused(): android.view.accessibility.AccessibilityNodeInfo? {
            fun find(node: android.view.accessibility.AccessibilityNodeInfo?): android.view.accessibility.AccessibilityNodeInfo? {
                if (node == null || node.isFocused) return node
                repeat(node.childCount) { find(node.getChild(it))?.let { found -> return found } }; return null
            }; return find(root())
        }
        suspend fun focus(text: String) { withTimeoutOrNull(10000) { while (!label(focused()).startsWith(text)) delay(50) } ?: error("Expected $text; focused ${label(focused())}") }
        suspend fun keys(vararg codes: Int) { codes.forEach { instrumentation.sendKeyDownUpSync(it); delay(180) } }
        suspend fun enter(value: String) {
            val field = requireNotNull(focused()); assertTrue(field.isEditable)
            assertTrue(field.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_SET_TEXT, android.os.Bundle().apply {
                putCharSequence(android.view.accessibility.AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, value)
            })); delay(200)
        }
        var controller: MediaController? = null
        try {
            withContext(Dispatchers.Main) { activity.setContent { if (!completed.value) LyricsMatchPanel(media, {}, { completed.value = true }, provider) else androidx.tv.material3.Text("候选绑定完成") } }
            focus("开启 LRCLIB"); assertEquals(0, server.requests.size)
            keys(android.view.KeyEvent.KEYCODE_DPAD_CENTER); focus("LRCLIB：已开启")
            keys(android.view.KeyEvent.KEYCODE_DPAD_DOWN); focus("修改搜索词"); keys(android.view.KeyEvent.KEYCODE_DPAD_CENTER)
            withTimeout(5000) { while (focused()?.isEditable != true) delay(50) }; enter(media.title)
            keys(android.view.KeyEvent.KEYCODE_DPAD_DOWN); withTimeout(5000) { while (focused()?.isEditable != true) delay(50) }; enter(media.artist)
            keys(android.view.KeyEvent.KEYCODE_DPAD_DOWN); focus("保存搜索词"); keys(android.view.KeyEvent.KEYCODE_DPAD_CENTER); focus("修改搜索词")
            keys(android.view.KeyEvent.KEYCODE_DPAD_DOWN); focus("搜索候选"); keys(android.view.KeyEvent.KEYCODE_DPAD_CENTER)
            focus("Same Song (Live 2024) · Original Artist")
            keys(android.view.KeyEvent.KEYCODE_DPAD_DOWN); focus("Same Song (Live 2024) · Cover Artist")
            keys(android.view.KeyEvent.KEYCODE_DPAD_CENTER); focus("返回候选列表")
            assertTrue(label(root()).contains("歌手不同")); assertTrue(label(root()).contains("资源版本"))
            keys(android.view.KeyEvent.KEYCODE_BACK); focus("Same Song (Live 2024) · Cover Artist")
            repeat(2) { keys(android.view.KeyEvent.KEYCODE_DPAD_DOWN) }; focus("Instrumental · 歌手未知 · 时长未知 · 纯音乐")
            keys(android.view.KeyEvent.KEYCODE_DPAD_CENTER); focus("返回候选列表")
            assertTrue(label(root()).contains("时长：未知")); assertTrue(label(root()).contains("服务标记为纯音乐"))
            assertFalse(label(root()).contains("确认绑定此候选"))
            keys(android.view.KeyEvent.KEYCODE_BACK); focus("Instrumental · 歌手未知")
            repeat(3) { keys(android.view.KeyEvent.KEYCODE_DPAD_UP) }; focus("Same Song (Live 2024) · Original Artist")
            keys(android.view.KeyEvent.KEYCODE_DPAD_CENTER); focus("返回候选列表")
            val image = instrumentation.uiAutomation.takeScreenshot()
            File(context.filesDir, "music-lyrics-candidate-preview.png").outputStream().use { image.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }; image.recycle()
            keys(android.view.KeyEvent.KEYCODE_DPAD_DOWN); focus("确认绑定此候选"); keys(android.view.KeyEvent.KEYCODE_DPAD_CENTER)
            withTimeout(8000) { while (!completed.value) delay(50) }
            assertEquals("人工候选原创歌词", MusicAssets(context).load(media).lyrics!!.lines.first().text)
            provider.enable(false)
            val future = withContext(Dispatchers.Main) { MediaController.Builder(context, SessionToken(context, android.content.ComponentName(context, PlaybackService::class.java))).buildAsync() }
            controller = withContext(Dispatchers.IO) { future.get(10, java.util.concurrent.TimeUnit.SECONDS) }
            val player = controller
            withContext(Dispatchers.Main) { player.pause(); player.setMediaItem(playbackItem(media, media.lines.first().episodes.first(), "本地")); activity.setContent { PlaybackScreen(player, {}, 0, {}, {}) } }
            focus("播放"); repeat(4) { keys(android.view.KeyEvent.KEYCODE_DPAD_RIGHT) }; focus("更多"); keys(android.view.KeyEvent.KEYCODE_DPAD_CENTER); focus("播放模式")
            keys(android.view.KeyEvent.KEYCODE_DPAD_DOWN, android.view.KeyEvent.KEYCODE_DPAD_CENTER); focus("选择 LRC")
            repeat(7) { keys(android.view.KeyEvent.KEYCODE_DPAD_DOWN) }; focus("在线歌词候选"); keys(android.view.KeyEvent.KEYCODE_DPAD_CENTER); focus("开启 LRCLIB")
            keys(android.view.KeyEvent.KEYCODE_BACK); focus("在线歌词候选"); keys(android.view.KeyEvent.KEYCODE_BACK); focus("歌词")
            keys(android.view.KeyEvent.KEYCODE_BACK); focus("更多")
            File(context.filesDir, "music-lyrics-online-remote-verification.json").writeText(JSONObject().put("status", "passed")
                .put("navigationUsesSixKeys", true).put("searchTextUsesAccessibilityInput", true).put("optInThenExplicitSearch", true)
                .put("versionAndArtistWarningPreview", true).put("unknownDurationAndInstrumentalHaveNoFakeLyrics", true).put("backRestoresSelectedCandidate", true).put("confirmationBindsSelectedRecording", true)
                .put("playerThreeLevelMenuReturnsToEachOrigin", true).put("ownedLoopbackOnly", true).toString(2))
        } finally {
            withContext(Dispatchers.Main) { controller?.pause(); controller?.clearMediaItems(); controller?.release(); activity.finish() }
            provider.enable(previous); cleanupSong(media); audio.delete(); server.close()
        }
    }

    @Test fun delayedCandidateSearchIsCancelledDuringHundredSessionTrackChanges() = runBlocking {
        val server = Server().apply { stall = true }
        val provider = MusicLyricsOnline(context, server.endpoint.toHttpUrl())
        val settings = context.getSharedPreferences("music-online", 0); val previous = settings.getBoolean("lrclib", false); provider.enable(true)
        val audio = File(context.cacheDir, "online-switch-${java.util.UUID.randomUUID()}.wav").apply { writeBytes(ByteArray(10)) }
        val songs = (0..100).map { index -> original(audio).copy(id = stableId(audio.path, index.toString()), title = "原创切歌 $index") }
        val activity = instrumentation.startActivitySync(android.content.Intent(context, MainActivity::class.java).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
        val future = withContext(Dispatchers.Main) { MediaController.Builder(context, SessionToken(context, android.content.ComponentName(context, PlaybackService::class.java))).buildAsync() }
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
        suspend fun keys(vararg codes: Int) { codes.forEach { instrumentation.sendKeyDownUpSync(it); delay(150) } }
        try {
            withContext(Dispatchers.Main) {
                player.pause(); player.setMediaItems(songs.map { playbackItem(it, it.lines.first().episodes.first(), "本地") })
                activity.setContent { PlaybackScreen(player, {}, 0, {}, {}, lyricsOnline = provider) }
            }
            focus("播放"); repeat(4) { keys(android.view.KeyEvent.KEYCODE_DPAD_RIGHT) }; focus("更多")
            keys(android.view.KeyEvent.KEYCODE_DPAD_CENTER); focus("播放模式")
            keys(android.view.KeyEvent.KEYCODE_DPAD_DOWN, android.view.KeyEvent.KEYCODE_DPAD_CENTER); focus("选择 LRC")
            repeat(7) { keys(android.view.KeyEvent.KEYCODE_DPAD_DOWN) }; focus("在线歌词候选")
            keys(android.view.KeyEvent.KEYCODE_DPAD_CENTER); focus("LRCLIB：已开启")
            keys(android.view.KeyEvent.KEYCODE_DPAD_DOWN, android.view.KeyEvent.KEYCODE_DPAD_DOWN); focus("搜索候选")
            keys(android.view.KeyEvent.KEYCODE_DPAD_CENTER)
            withTimeout(5000) { while (server.requests.size != 1) delay(20) }
            repeat(100) { withContext(Dispatchers.Main) { player.seekToNextMediaItem() }; delay(40) }
            withTimeout(5000) { while (withContext(Dispatchers.Main) { player.currentMediaItemIndex } != 100) delay(30) }
            withTimeout(3000) { while (!server.cancelled) delay(20) }
            focus("在线歌词候选")
            keys(android.view.KeyEvent.KEYCODE_BACK); focus("歌词"); keys(android.view.KeyEvent.KEYCODE_BACK); focus("更多")
            assertTrue(text(root()).contains("原创切歌 100")); assertFalse(text(root()).contains("人工候选原创歌词"))
            val prefs = context.getSharedPreferences("lyrics", 0)
            assertTrue(songs.none { prefs.contains(it.id) || prefs.contains("candidate:${it.id}") })
            assertEquals(1, server.requests.size)
            File(context.filesDir, "music-lyrics-online-switch-verification.json").writeText(JSONObject().put("status", "passed")
                .put("ownedSyntheticTracks", 101).put("sessionTrackChanges", 100).put("oneDelayedCandidateRequestCancelled", true)
                .put("oldCandidateNotPublishedOrBound", true).put("finalSessionIndex", 100).put("automaticQueries", 0)
                .put("manualThresholdCalibration", false).put("navigationUsesSixKeysAndTrackChangesUseSessionApi", true).toString(2))
        } finally {
            withContext(Dispatchers.Main) { player.pause(); player.clearMediaItems(); player.release(); activity.finish() }
            provider.enable(previous); songs.forEach(::cleanupSong); audio.delete(); server.close()
        }
    }

    private class Server : AutoCloseable {
        private val server = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
        val endpoint = "http://127.0.0.1:${server.localPort}/api/search"
        val requests = CopyOnWriteArrayList<Pair<String, Map<String, String>>>()
        val arrived = CopyOnWriteArrayList<Long>()
        @Volatile var code = 200
        @Volatile var retry = ""
        @Volatile var stall = false
        @Volatile var cancelled = false
        private val sockets = java.util.concurrent.ConcurrentHashMap.newKeySet<java.net.Socket>()
        private val worker = kotlin.concurrent.thread(isDaemon = true) {
            while (!server.isClosed) try {
                val socket = server.accept(); sockets += socket
                kotlin.concurrent.thread(isDaemon = true) { try { socket.use {
                    socket.soTimeout = 10000
                    val reader = socket.getInputStream().bufferedReader(); val first = reader.readLine(); val headers = mutableMapOf<String, String>()
                    while (true) { val line = reader.readLine() ?: break; if (line.isBlank()) break; headers[line.substringBefore(':').lowercase()] = line.substringAfter(':').trim() }
                    requests += first to headers; arrived += android.os.SystemClock.elapsedRealtime()
                    if (stall) {
                        socket.getOutputStream().apply { write("HTTP/1.1 200 OK\r\nContent-Length: 1000\r\n\r\n".toByteArray()); flush() }
                        cancelled = socket.getInputStream().read() == -1
                    } else {
                        fun row(id: Int, title: String, artist: String) = JSONObject().put("id", id).put("trackName", title).put("artistName", artist).put("albumName", "Stage").put("duration", 180).put("syncedLyrics", "[00:01.00]人工候选原创歌词\n[00:02.00]只用于自有样本验证")
                        val body = JSONArray().put(row(1, "Same Song", "Original Artist")).put(row(2, "Same Song (Live 2024)", "Original Artist")).put(row(3, "Same Song (Live 2024)", "Cover Artist"))
                            .put(JSONObject().put("id", 4).put("trackName", "Instrumental").put("artistName", "").put("albumName", "").put("instrumental", true)).toString().toByteArray()
                        val backoff = if (retry.isBlank()) "" else "Retry-After: $retry\r\n"
                        socket.getOutputStream().apply { write("HTTP/1.1 $code Owned\r\nContent-Length: ${body.size}\r\n${backoff}Connection: close\r\n\r\n".toByteArray()); write(body); flush() }
                    }
                } } catch (_: Exception) { } finally { sockets -= socket } }
            } catch (_: Exception) { }
        }
        override fun close() { server.close(); sockets.toList().forEach { runCatching { it.close() } }; worker.join(1000) }
    }
}
