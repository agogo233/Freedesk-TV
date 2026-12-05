package com.freedesk.tv

import android.content.ComponentName
import android.content.Intent
import android.os.Bundle
import android.view.KeyEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.lifecycle.ViewModelProvider
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionToken
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.TimeUnit

class CueDeviceTest {
    @Test fun cueRemoteOpensSelectsWholeQueueReturnsToTrackAndAppendsWithoutAutoplay() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation(); val context = instrumentation.targetContext
        val app = context.applicationContext as FreedeskApplication
        val fixture = Fixture(); val registry = MusicLocations(context); val location = registry.add("webdav", "自有 CUE 遥控")
        val activity = instrumentation.startActivitySync(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
        val future = withContext(Dispatchers.Main) { MediaController.Builder(context, SessionToken(context, ComponentName(context, PlaybackService::class.java))).buildAsync() }
        val controller = withContext(Dispatchers.IO) { future.get(10, TimeUnit.SECONDS) }
        var lyricKey: String? = null
        fun label(node: AccessibilityNodeInfo?): String = if (node == null) "" else buildString {
            node.text?.let { append(it); append(' ') }; repeat(node.childCount) { append(label(node.getChild(it))) }
        }.trim()
        fun focused(): String {
            if (android.os.Build.VERSION.SDK_INT >= 33) instrumentation.uiAutomation.clearCache()
            fun find(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
                if (node == null || node.isFocused) return node
                repeat(node.childCount) { find(node.getChild(it))?.let { found -> return found } }; return null
            }
            return label(find(instrumentation.uiAutomation.rootInActiveWindow))
        }
        suspend fun focus(text: String) { withTimeoutOrNull(12000) { while (!focused().startsWith(text)) delay(60) } ?: error("CUE remote expected $text; focused ${focused()}") }
        suspend fun keys(vararg codes: Int) { codes.forEach { instrumentation.sendKeyDownUpSync(it); delay(180) } }
        try {
            registry.settings(location.id).save(fixture.credentials())
            withContext(Dispatchers.Main) { controller.pause(); controller.clearMediaItems(); ViewModelProvider(activity)[AppModel::class.java].page("音乐") }
            focus("添加本地媒体"); keys(KeyEvent.KEYCODE_DPAD_UP); repeat(5) { keys(KeyEvent.KEYCODE_DPAD_RIGHT) }; keys(KeyEvent.KEYCODE_DPAD_CENTER)
            focus("添加 SMB 位置")
            val locationLabel = "自有 CUE 遥控 · WebDAV · 已保存连接"
            repeat(34) { if (focused() != locationLabel) keys(KeyEvent.KEYCODE_DPAD_DOWN) }
            focus(locationLabel); keys(KeyEvent.KEYCODE_DPAD_CENTER); focus("打开位置")
            keys(KeyEvent.KEYCODE_DPAD_CENTER); focus("播放 · a.wav")
            keys(KeyEvent.KEYCODE_DPAD_DOWN); focus("CUE · album.cue"); keys(KeyEvent.KEYCODE_DPAD_CENTER)
            focus("返回 CUE 所在目录"); keys(KeyEvent.KEYCODE_DPAD_DOWN); focus("1. 第一片段")
            keys(KeyEvent.KEYCODE_DPAD_DOWN); focus("2. 第二片段"); keys(KeyEvent.KEYCODE_DPAD_CENTER)
            focus("暂停")
            withTimeout(10000) { while (!withContext(Dispatchers.Main) { controller.isPlaying && controller.mediaItemCount == 3 && controller.currentMediaItemIndex == 1 && controller.duration == 28000L }) delay(40) }
            withContext(Dispatchers.Main) { controller.pause() }
            repeat(4) { keys(KeyEvent.KEYCODE_DPAD_RIGHT) }; focus("更多"); keys(KeyEvent.KEYCODE_DPAD_CENTER); focus("播放模式")
            keys(KeyEvent.KEYCODE_DPAD_DOWN); focus("歌词"); keys(KeyEvent.KEYCODE_DPAD_CENTER); focus("选择 LRC／文本歌词")
            keys(KeyEvent.KEYCODE_DPAD_DOWN); focus("CUE 歌词时间基准：整轨文件")
            keys(KeyEvent.KEYCODE_DPAD_CENTER); focus("CUE 歌词时间基准：当前分轨")
            val selectedMediaId = withContext(Dispatchers.Main) { Media.from(JSONObject(controller.currentMediaItem!!.mediaMetadata.extras!!.getString("media")!!)).id }
            lyricKey = "cueTimeBase:$selectedMediaId"
            assertEquals("track", context.getSharedPreferences("lyrics", android.content.Context.MODE_PRIVATE).getString(lyricKey, null))
            keys(KeyEvent.KEYCODE_BACK); focus("歌词"); keys(KeyEvent.KEYCODE_BACK); focus("更多")
            keys(KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_BACK); focus("2. 第二片段")
            keys(KeyEvent.KEYCODE_BACK); focus("CUE · album.cue")
            keys(KeyEvent.KEYCODE_DPAD_CENTER); focus("返回 CUE 所在目录")
            repeat(3) { keys(KeyEvent.KEYCODE_DPAD_RIGHT) }; focus("整张 CUE 加入队列")
            keys(KeyEvent.KEYCODE_DPAD_CENTER)
            withTimeout(8000) { while (!withContext(Dispatchers.Main) { controller.mediaItemCount == 6 }) delay(40) }
            withContext(Dispatchers.Main) {
                assertFalse(controller.playWhenReady); assertEquals(1, controller.currentMediaItemIndex)
                val ids = (0 until controller.mediaItemCount).map { controller.getMediaItemAt(it).mediaId }; assertEquals(6, ids.distinct().size)
            }
            keys(KeyEvent.KEYCODE_BACK); focus("CUE · album.cue")
            java.io.File(context.filesDir, "cue-remote-verification.json").writeText(JSONObject().put("status", "passed")
                .put("sixKeysOpenSelectPlayAndReturn", true).put("selectedTrackRetainsFullCueQueue", true)
                .put("returnsToSelectedSegmentThenCueFile", true).put("remoteLyricTimeBaseSelectionPersists", true)
                .put("appendRetainsPausedCurrentTrack", true).toString(2))
        } finally {
            withContext(Dispatchers.Main) { controller.pause(); controller.clearMediaItems(); controller.release(); activity.finish() }
            app.library.history().filter { it.media.sourceId == location.id }.forEach { app.library.deleteHistory(it.media.id) }
            lyricKey?.let { context.getSharedPreferences("lyrics", android.content.Context.MODE_PRIVATE).edit().remove(it).commit() }
            registry.delete(location.id); fixture.close()
        }
    }

    internal class Fixture : AutoCloseable {
        private val context = InstrumentationRegistry.getInstrumentation().targetContext
        private val audio = MusicDeviceTest().tone().readBytes()
        private val server = ServerSocket(0, 12, InetAddress.getByName("127.0.0.1"))
        val root = "http://127.0.0.1:${server.localPort}/dav/"
        val paths = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
        @Volatile var cue = """
            TITLE "自有 CUE 专辑"
            PERFORMER "原创样本"
            FILE "a.wav" WAVE
              TRACK 01 AUDIO
                TITLE "第一片段"
                INDEX 01 00:01:00
              TRACK 02 AUDIO
                TITLE "第二片段"
                INDEX 01 00:02:00
            FILE "b.wav" WAVE
              TRACK 03 AUDIO
                TITLE "最后片段"
                INDEX 01 00:27:00
        """.trimIndent()
        private val executor = java.util.concurrent.Executors.newFixedThreadPool(4)
        private val sockets = java.util.concurrent.ConcurrentHashMap.newKeySet<java.net.Socket>()
        private val worker = kotlin.concurrent.thread(isDaemon = true) {
            while (!server.isClosed) try {
                val socket = server.accept(); sockets += socket
                executor.execute {
                    try { socket.use {
                        socket.soTimeout = 5000
                        val input = socket.getInputStream()
                        fun line(): String { val text = StringBuilder(); while (true) { val n = input.read(); if (n < 0 || n == 10) return text.toString().trimEnd('\r'); text.append(n.toChar()) } }
                        val request = line().split(' '); val headers = mutableMapOf<String, String>()
                        while (true) { val value = line(); if (value.isBlank()) break; headers[value.substringBefore(':').lowercase()] = value.substringAfter(':').trim() }
                        repeat(headers["content-length"]?.toIntOrNull() ?: 0) { input.read() }
                        val path = request[1]; paths += path
                        val authorized = headers["authorization"] == okhttp3.Credentials.basic("owned", "owned-cue-password", Charsets.UTF_8)
                        fun row(file: String, directory: Boolean = false) = "<d:response><d:href>$file</d:href><d:propstat><d:prop><d:resourcetype>${if (directory) "<d:collection/>" else ""}</d:resourcetype></d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response>"
                        val xml = "<d:multistatus xmlns:d=\"DAV:\">" + row(path, true) + row(path + "album.cue") + row(path + "a.wav") + row(path + "b.wav") + "</d:multistatus>"
                        val body = when { !authorized -> byteArrayOf(); request[0] == "PROPFIND" -> xml.toByteArray(); path.endsWith(".cue") -> cue.toByteArray(); else -> audio }
                        val start = headers["range"]?.substringAfter("bytes=")?.substringBefore('-')?.toIntOrNull() ?: 0
                        val code = if (!authorized) 401 else if (request[0] == "PROPFIND") 207 else if (start > 0) 206 else 200
                        val bytes = body.copyOfRange(start.coerceAtMost(body.size), body.size)
                        val range = if (code == 206) "Content-Range: bytes $start-${body.size - 1}/${body.size}\r\n" else ""
                        socket.getOutputStream().apply { write("HTTP/1.1 $code Owned\r\nContent-Length: ${bytes.size}\r\n${range}Connection: close\r\n\r\n".toByteArray()); write(bytes); flush() }
                    } } catch (_: Exception) { } finally { sockets -= socket }
                }
            } catch (_: Exception) { }
        }
        fun credentials(root: String = this.root) = NasCredentials(root, "owned", "owned-cue-password")
        override fun close() { server.close(); sockets.forEach { runCatching { it.close() } }; executor.shutdownNow(); worker.join(1000) }
    }

    @Test fun multiFileSegmentsClipSeekAdvanceExactlyOncePersistAndRebindIndexedAudio() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val app = context.applicationContext as FreedeskApplication
        val registry = MusicLocations(context); val location = registry.add("webdav", "自有 CUE")
        val fixture = Fixture()
        val future = withContext(Dispatchers.Main) { MediaController.Builder(context, SessionToken(context, ComponentName(context, PlaybackService::class.java))).buildAsync() }
        val controller = withContext(Dispatchers.IO) { future.get(10, TimeUnit.SECONDS) }
        suspend fun waitFor(check: () -> Boolean) { withTimeout(12000) { while (!withContext(Dispatchers.Main) { check() }) delay(30) } }
        val automatic = mutableListOf<String>()
        val listener = object : Player.Listener {
            override fun onMediaItemTransition(item: androidx.media3.common.MediaItem?, reason: Int) {
                if (reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO) automatic += item?.mediaId.orEmpty()
            }
        }
        try {
            registry.settings(location.id).save(fixture.credentials())
            val profile = registry.get(location.id)
            val songs = CueRepository.remote(context, location.id, profile.resolve("album.cue"))
            assertEquals(listOf(1000L, 28000L, 3000L), songs.map { it.durationMs }); assertEquals(3, songs.map { it.id }.distinct().size)
            withContext(Dispatchers.Main) {
                controller.addListener(listener)
                controller.setMediaItems(songs.mapIndexed { index, media -> playbackItem(media, media.lines.first().episodes.first(), "CUE", "cue-$index") })
                controller.prepare(); controller.pause()
            }
            waitFor { controller.playbackState == Player.STATE_READY && controller.duration == 1000L }
            withContext(Dispatchers.Main) {
                controller.repeatMode = Player.REPEAT_MODE_OFF; controller.shuffleModeEnabled = false
                controller.seekTo(500); assertEquals(500L, controller.currentPosition); controller.seekTo(0); controller.play()
            }
            waitFor { controller.currentMediaItem?.mediaId == "cue-1" && controller.playbackState == Player.STATE_READY }
            withContext(Dispatchers.Main) {
                assertEquals(28000L, controller.duration); assertTrue(controller.currentPosition < 2000)
                controller.seekTo(27800)
            }
            waitFor { controller.currentMediaItem?.mediaId == "cue-2" && controller.playbackState == Player.STATE_READY }
            withContext(Dispatchers.Main) { assertEquals(3000L, controller.duration); assertTrue(controller.currentPosition < 2000) }
            waitFor { controller.playbackState == Player.STATE_ENDED }
            withContext(Dispatchers.Main) { assertEquals(listOf("cue-1", "cue-2"), automatic); assertEquals("cue-2", controller.currentMediaItem?.mediaId); controller.pause() }
            val command = withContext(Dispatchers.Main) { controller.sendCustomCommand(SessionCommand(EDIT_MUSIC_QUEUE, Bundle.EMPTY), Bundle().apply { putString("operation", "duplicate"); putString("id", "cue-2") }) }
            assertEquals(0, withContext(Dispatchers.IO) { command.get(5, TimeUnit.SECONDS).resultCode })
            withTimeout(5000) { while (app.library.musicSession()?.queue?.size != 4) delay(40) }
            assertTrue(app.library.musicSession()!!.queue.all { it.media.segment != null })
            val indexer = app.musicIndexer; val previous = indexer.state.value?.id
            indexer.start(location.id)
            withTimeout(20000) { while (indexer.state.value?.id == previous || indexer.running(location.id)) delay(50) }
            assertEquals("complete", indexer.index.latest(location.id)!!.status)
            val indexed = indexer.index.page(location.id).filter { it.media.segment != null }
            assertEquals(3, indexed.size); assertEquals(songs.map { it.id }.toSet(), indexed.map { it.media.id }.toSet())
            fixture.cue = fixture.cue.replace("00:02:00", "00:03:00")
            val priorRun = indexer.state.value?.id; indexer.start(location.id)
            withTimeout(20000) { while (indexer.state.value?.id == priorRun || indexer.running(location.id)) delay(50) }
            val newIndex = indexer.index.page(location.id).filter { it.media.segment != null }
            assertEquals(3, newIndex.count { it.available })
            assertTrue(newIndex.filter { it.media.id in songs.take(2).map(Media::id) }.none { it.available })
            val selected = newIndex.single { it.available && it.media.trackNumber == 3 }.media
            assertEquals("b.wav", selected.locationPath)
            registry.resetRoot(location.id); registry.settings(location.id).save(fixture.credentials(fixture.root.replace("/dav/", "/rebound/")))
            withContext(Dispatchers.Main) { controller.setMediaItem(playbackItem(selected, selected.lines.first().episodes.first(), "CUE", "cue-rebound")); controller.prepare(); controller.play() }
            waitFor { controller.currentMediaItem?.mediaId == "cue-rebound" && controller.isPlaying && controller.currentPosition > 100 }
            assertTrue(fixture.paths.contains("/rebound/b.wav"))
            withContext(Dispatchers.Main) { assertEquals(3000L, controller.duration) }
            java.io.File(context.filesDir, "cue-playback-verification.json").writeText(JSONObject().put("status", "passed")
                .put("ownedAuthenticatedDavOnly", true).put("multiFileDurationsMs", org.json.JSONArray(songs.map { it.durationMs }))
                .put("trackRelativeSeek", true).put("automaticTransitionsExactlyOnce", true).put("lastSegmentStopsAtActualEnd", true)
                .put("queuePersistenceRetainsClipping", true).put("cueBoundaryEditsCreateNewIdentitiesAndOldIndexUnavailable", true)
                .put("indexedSegmentsRebindAudioPath", true).toString(2))
        } finally {
            app.musicIndexer.cancel(location.id)
            withContext(Dispatchers.Main) { controller.removeListener(listener); controller.pause(); controller.clearMediaItems(); controller.release() }
            app.library.history().filter { it.media.sourceId == location.id }.forEach { app.library.deleteHistory(it.media.id) }
            app.musicIndexer.index.clear(location.id); registry.delete(location.id); fixture.close()
        }
    }
}
