package com.freedesk.tv

import android.content.ComponentName
import android.net.Uri
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.TimeUnit

@RunWith(AndroidJUnit4::class)
class MusicDeviceTest {
    @Test fun directoryEnqueueDuringVideoRestoresMusicWithoutAutoplay() = runBlocking {
        val controller = controller()
        val audio = tone().readBytes()
        val server = java.net.ServerSocket(0, 10, java.net.InetAddress.getByName("127.0.0.1"))
        val worker = kotlin.concurrent.thread(isDaemon = true) {
            while (!server.isClosed) try {
                server.accept().use { socket ->
                    socket.soTimeout = 5000
                    val input = socket.getInputStream().bufferedReader()
                    while (!input.readLine().isNullOrEmpty()) { }
                    socket.getOutputStream().apply {
                        write("HTTP/1.1 200 OK\r\nContent-Type: audio/wav\r\nContent-Length: ${audio.size}\r\nConnection: close\r\n\r\n".toByteArray())
                        write(audio); flush()
                    }
                }
            } catch (_: Exception) { }
        }
        val episode = Episode("目录测试", "http://127.0.0.1:${server.localPort}/original.wav")
        val song = Media("directory-enqueue", "local", episode.url, "目录队列测试", domain = "music", lines = listOf(PlayLine("本地目录", listOf(episode))))
        suspend fun command(action: String, json: String = ""): androidx.media3.session.SessionResult {
            val future = withContext(Dispatchers.Main) { controller.sendCustomCommand(androidx.media3.session.SessionCommand(action, android.os.Bundle.EMPTY), android.os.Bundle().apply { putString("songs", json) }) }
            return withContext(Dispatchers.IO) { future.get(10, TimeUnit.SECONDS) }
        }
        val store = (context.applicationContext as FreedeskApplication).library
        suspend fun awaitState(label: String, condition: suspend () -> Boolean) {
            if (withTimeoutOrNull(8000) { while (!condition()) delay(100); true } != true) {
                val state = withContext(Dispatchers.Main) { "count=${controller.mediaItemCount}, id=${controller.currentMediaItem?.mediaId}, pos=${controller.currentPosition}, ready=${controller.playWhenReady}, error=${controller.playerError}" }
                val saved = withContext(Dispatchers.IO) { store.musicSession() }
                error("$label: $state; saved=${saved?.queue?.size}, savedPosition=${saved?.position}")
            }
        }
        try {
            command(RESTORE_MUSIC)
            withContext(Dispatchers.Main) { controller.pause(); controller.clearMediaItems() }
            awaitState("initial queue cleared") { withContext(Dispatchers.IO) { store.musicSession()?.queue?.isNotEmpty() != true } }
            assertEquals(0, command(ENQUEUE_MUSIC, org.json.JSONArray(listOf(song.json())).toString()).resultCode)
            awaitState("empty enqueue selected") { withContext(Dispatchers.Main) { controller.mediaItemCount == 1 } }
            withContext(Dispatchers.Main) { assertFalse(controller.playWhenReady) }
            withContext(Dispatchers.Main) { controller.prepare() }
            awaitState("music prepared paused") { withContext(Dispatchers.Main) { controller.playbackState == Player.STATE_READY && controller.duration > 6000 } }
            withContext(Dispatchers.Main) { controller.seekTo(6000) }
            awaitState("prepared music seek") { withContext(Dispatchers.Main) { controller.currentPosition == 6000L } }
            val videoEpisode = Episode("视频上下文", tone().toURI().toString())
            val video = Media("directory-video", "test", videoEpisode.url, "视频上下文", domain = "vod", lines = listOf(PlayLine("test", listOf(videoEpisode))))
            withContext(Dispatchers.Main) {
                controller.setMediaItem(playbackItem(video, videoEpisode, "test", "directory-video-id"))
                controller.prepare(); controller.play()
            }
            awaitState("video context progress") { withContext(Dispatchers.Main) { controller.isPlaying && controller.currentPosition > 500 } }
            assertEquals(0, command(ENQUEUE_MUSIC, org.json.JSONArray(listOf(song.json(), song.json())).toString()).resultCode)
            withContext(Dispatchers.Main) { assertEquals("directory-video-id", controller.currentMediaItem!!.mediaId); assertTrue(controller.isPlaying) }
            awaitState("background queue saved") { withContext(Dispatchers.IO) { store.musicSession()?.queue?.size == 3 } }
            val saved = withContext(Dispatchers.IO) { store.musicSession()!! }
            assertEquals(3, saved.queue.map { it.id }.distinct().size)
            assertEquals(6000L, saved.position)
            assertNotEquals(0, command(ENQUEUE_MUSIC, org.json.JSONArray(listOf(video.json())).toString()).resultCode)
            assertNotEquals(0, command(ENQUEUE_MUSIC, "x".repeat(128 * 1024 + 1)).resultCode)
            assertEquals(0, command(RESTORE_MUSIC).resultCode)
            awaitState("music restore visible") { withContext(Dispatchers.Main) { controller.mediaItemCount == 3 && controller.currentMediaItem?.mediaId == saved.currentId } }
            withContext(Dispatchers.Main) { assertFalse(controller.playWhenReady); assertEquals(6000L, controller.currentPosition); assertEquals(saved.queue.map { it.id }, (0 until controller.mediaItemCount).map { controller.getMediaItemAt(it).mediaId }) }
            File(context.filesDir, "directory-queue-verification.json").writeText(org.json.JSONObject()
                .put("emptyEnqueueRemainsPaused", true).put("videoNotInterrupted", true).put("duplicateIdsDistinct", true)
                .put("savedMusicQueueUpdated", true).put("restoreKeepsIdsAndPaused", true)
                .put("musicPositionPreservedBeforeVideo", true)
                .put("nonMusicRejected", true).put("oversizeRejected", true)
                .put("videoContextUsesOriginalAudioFixture", true).put("musicUsesOriginalHttpAudioFixture", true).toString(2))
        } finally {
            withContext(Dispatchers.Main) { controller.pause(); controller.stop(); controller.clearMediaItems(); controller.release() }
            withContext(Dispatchers.IO) { store.deleteHistory("directory-video") }
            withContext(Dispatchers.IO) { store.deleteHistory("directory-enqueue") }
            server.close(); worker.join(1000)
        }
    }
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private suspend fun controller(): MediaController {
        val future = withContext(Dispatchers.Main) {
            MediaController.Builder(context, SessionToken(context, ComponentName(context, PlaybackService::class.java))).buildAsync()
        }
        return withContext(Dispatchers.IO) { future.get(10, TimeUnit.SECONDS) }
    }
    internal fun tone(): File {
        // An original, low-volume PCM tone: no external media or source availability needed.
        val samples = 8000 * 30
        val wav = ByteBuffer.allocate(44 + samples * 2).order(ByteOrder.LITTLE_ENDIAN)
        wav.put("RIFF".toByteArray()).putInt(36 + samples * 2).put("WAVEfmt ".toByteArray()).putInt(16)
            .putShort(1).putShort(1).putInt(8000).putInt(16000).putShort(2).putShort(16)
            .put("data".toByteArray()).putInt(samples * 2)
        repeat(samples) { wav.putShort((kotlin.math.sin(it * 2 * Math.PI * 440 / 8000) * 300).toInt().toShort()) }
        return File(context.filesDir, "queue-test.wav").apply { writeBytes(wav.array()) }
    }
    @Test fun queuePlaysAndPersists() = runBlocking {
        val file = tone()
        val episode = Episode("队列测试音", file.toURI().toString())
        val song = Media("queue-test", "local", "tone", "原创队列测试音", domain = "music", lines = listOf(PlayLine("本地", listOf(episode))))
        val controller = controller()
        try {
            withContext(Dispatchers.Main) {
                controller.setMediaItems(listOf(playbackItem(song, episode, "本地", "test-a"), playbackItem(song, episode, "本地", "test-b")))
                controller.prepare(); controller.play()
            }
            withTimeout(10_000) { while (!withContext(Dispatchers.Main) { controller.isPlaying && controller.currentPosition > 500 }) delay(100) }
            withContext(Dispatchers.Main) {
                controller.pause()
                controller.moveMediaItem(1, 0)
                controller.seekTo(0, 4500)
                controller.repeatMode = Player.REPEAT_MODE_ONE
                controller.shuffleModeEnabled = true
            }
            val store = (context.applicationContext as FreedeskApplication).library
            withTimeout(10_000) {
                while (true) {
                    val state = withContext(Dispatchers.IO) { store.musicSession() }
                    if (state?.currentId == "test-b" && state.position == 4500L && state.repeatMode == Player.REPEAT_MODE_ONE && state.shuffle) {
                        assertEquals(listOf("test-b", "test-a"), state.queue.map { it.id })
                        break
                    }
                    delay(100)
                }
            }
        } finally { withContext(Dispatchers.Main) { controller.release() } }
    }
    @Test fun playbackModesFollowActualHistory() = runBlocking {
        val episode = Episode("策略测试音", tone().toURI().toString())
        val song = Media("policy-test", "local", "tone", "原创模式测试音", domain = "music", lines = listOf(PlayLine("本地", listOf(episode))))
        val controller = controller()
        suspend fun waitFor(check: () -> Boolean) = withTimeout(8000) {
            while (!withContext(Dispatchers.Main) { check() }) delay(50)
        }
        suspend fun selected(id: String) = waitFor { controller.currentMediaItem?.mediaId == id }
        suspend fun command(action: MediaController.() -> Unit) { withContext(Dispatchers.Main) { controller.action() }; delay(150) }
        try {
            command {
                pause(); setMediaItems((0..3).map { playbackItem(song, episode, "本地", "policy-$it") })
                repeatMode = Player.REPEAT_MODE_OFF; shuffleModeEnabled = false; prepare()
            }
            waitFor { controller.playbackState == Player.STATE_READY }
            command { seekTo(1, 4500) }; selected("policy-1")
            command { seekToPrevious() }
            waitFor { controller.currentPosition == 0L }; selected("policy-1")
            command { seekToPrevious() }; selected("policy-0")
            command { repeatMode = Player.REPEAT_MODE_ONE; seekToNext() }; selected("policy-1")
            val audio = context.getSystemService(android.content.Context.AUDIO_SERVICE) as android.media.AudioManager
            command { play() }
            withContext(Dispatchers.Main) {
                audio.dispatchMediaKeyEvent(android.view.KeyEvent(android.view.KeyEvent.ACTION_DOWN, android.view.KeyEvent.KEYCODE_MEDIA_NEXT))
                audio.dispatchMediaKeyEvent(android.view.KeyEvent(android.view.KeyEvent.ACTION_UP, android.view.KeyEvent.KEYCODE_MEDIA_NEXT))
            }
            selected("policy-2")
            command { pause(); seekToDefaultPosition(1) }
            command { seekTo(duration - 150); play() }
            waitFor { controller.isPlaying && controller.currentPosition < 2000 }
            selected("policy-1")
            command { pause(); repeatMode = Player.REPEAT_MODE_OFF; seekTo(duration - 150); play() }
            selected("policy-2")
            command { pause(); repeatMode = Player.REPEAT_MODE_ALL; seekToDefaultPosition(3); seekToNext() }; selected("policy-0")
            command { seekToPrevious() }; selected("policy-3")
            command { shuffleModeEnabled = true; seekToDefaultPosition(0) }
            val visited = mutableListOf("policy-0")
            repeat(3) {
                command { seekToNext() }
                visited += withContext(Dispatchers.Main) { controller.currentMediaItem!!.mediaId }
            }
            assertEquals("A shuffle cycle must visit every queue instance once", 4, visited.toSet().size)
            // A manual selection intentionally differs from the permutation predecessor.
            val previous = visited.last()
            val chosen = visited.first { it != previous }
            command { seekToDefaultPosition(chosen.substringAfterLast('-').toInt()) }; selected(chosen)
            command { seekToPrevious() }; selected(previous)
            command { seekToNext() }; selected(chosen)
            command { moveMediaItem(chosen.substringAfterLast('-').toInt(), 0) }
            command { seekToPreviousMediaItem() }; selected(previous)
            command { seekToNextMediaItem() }; selected(chosen)
            val store = (context.applicationContext as FreedeskApplication).library
            withTimeout(8000) {
                while (true) {
                    val saved = withContext(Dispatchers.IO) { store.musicSession() }
                    if (saved?.currentId == chosen && saved.navigation.history.getOrNull(saved.navigation.cursor) == chosen) {
                        assertEquals(4, saved.navigation.order.toSet().size)
                        assertEquals(previous, saved.navigation.history[saved.navigation.cursor - 1])
                        File(context.filesDir, "music-policy-expected.json").writeText(org.json.JSONObject()
                            .put("current", chosen).put("previous", previous).put("navigation", saved.navigation.json()).toString())
                        break
                    }
                    delay(100)
                }
            }
        } finally { withContext(Dispatchers.Main) { controller.pause(); controller.release() } }
    }
    // Run in a new process after playbackModesFollowActualHistory.
    @Test fun shuffleHistoryRestoresWithoutAutoplay() = runBlocking {
        val expected = org.json.JSONObject(File(context.filesDir, "music-policy-expected.json").readText())
        val controller = controller()
        try {
            withTimeout(8000) { while (withContext(Dispatchers.Main) { controller.mediaItemCount } != 4) delay(100) }
            withContext(Dispatchers.Main) {
                assertFalse(controller.playWhenReady)
                assertEquals(Player.STATE_IDLE, controller.playbackState)
                assertEquals(expected.getString("current"), controller.currentMediaItem?.mediaId)
                val restoredOrder = mutableListOf<String>()
                var index = controller.currentTimeline.getFirstWindowIndex(true)
                while (index != androidx.media3.common.C.INDEX_UNSET) {
                    restoredOrder += controller.getMediaItemAt(index).mediaId
                    index = controller.currentTimeline.getNextWindowIndex(index, Player.REPEAT_MODE_OFF, true)
                }
                assertEquals(MusicNavigation.from(expected.getString("navigation")).order, restoredOrder)
                controller.seekToPrevious()
            }
            withTimeout(8000) { while (withContext(Dispatchers.Main) { controller.currentMediaItem?.mediaId } != expected.getString("previous")) delay(100) }
        } finally { withContext(Dispatchers.Main) { controller.release() } }
    }
    // Run separately after force-stopping/restarting the app to test actual process recovery.
    @Test fun queueRestoresWithoutAutoplay() = runBlocking {
        val saved = withContext(Dispatchers.IO) { (context.applicationContext as FreedeskApplication).library.musicSession() }
        assertNotNull("Persisted queue must exist before the service starts", saved)
        assertEquals(listOf("test-b", "test-a"), saved!!.queue.map { it.id })
        val controller = controller()
        try {
            withTimeout(10_000) { while (withContext(Dispatchers.Main) { controller.mediaItemCount } != 2) delay(100) }
            withContext(Dispatchers.Main) {
                assertEquals("test-b", controller.currentMediaItem?.mediaId)
                assertEquals(4500L, controller.currentPosition)
                assertEquals(Player.REPEAT_MODE_ONE, controller.repeatMode)
                assertTrue(controller.shuffleModeEnabled)
                assertFalse(controller.playWhenReady)
                assertFalse(controller.isPlaying)
                assertEquals(Player.STATE_IDLE, controller.playbackState)
            }
        } finally { withContext(Dispatchers.Main) { controller.release() } }
    }
    @Test fun boundLyricsSurviveProcessRestart() {
        val preferences = context.getSharedPreferences("lyrics", android.content.Context.MODE_PRIVATE)
        val uri = Uri.parse(requireNotNull(preferences.getString("queue-test", null)))
        assertTrue("SAF permission must be retained", context.contentResolver.persistedUriPermissions.any { it.uri == uri && it.isReadPermission })
        val lyrics = context.contentResolver.openInputStream(uri)!!.use { LyricsParser.parse(it.readBytesBounded(1024 * 1024)) }
        assertEquals(100L, preferences.getLong("offset:queue-test", 0))
        assertEquals("重复曲目保留独立队列身份", lyrics.lines[lyrics.active(4500, 100)].text)
    }
    @Test fun musicModesDoNotLeakIntoVideo() = runBlocking {
        val store = (context.applicationContext as FreedeskApplication).library
        val controller = controller()
        var phase = "seed playlist"
        try {
            // Own the precondition: this test must also run on a newly installed box.
            val episode = Episode("模式测试音", tone().toURI().toString())
            val song = Media("isolation-test", "local", "tone", "原创模式测试音", domain = "music")
            withContext(Dispatchers.Main) {
                controller.setMediaItems(listOf(playbackItem(song, episode, "本地", "prior-mode-a"), playbackItem(song, episode, "本地", "prior-mode-b")), 0, 0)
                controller.prepare()
            }
            withTimeout(5000) { while (!withContext(Dispatchers.Main) { controller.playbackState == Player.STATE_READY && controller.currentMediaItem?.mediaId == "prior-mode-a" }) delay(100) }
            withContext(Dispatchers.Main) { controller.repeatMode = Player.REPEAT_MODE_ALL; controller.shuffleModeEnabled = false }
            phase = "seed different saved music mode"
            withTimeout(5000) { while (!withContext(Dispatchers.IO) { store.musicSession()?.let { it.currentId == "prior-mode-a" && it.repeatMode == Player.REPEAT_MODE_ALL && !it.shuffle } == true }) delay(100) }
            withContext(Dispatchers.Main) {
                controller.setMediaItem(playbackItem(song.copy(domain = "vod"), episode))
                controller.prepare()
            }
            withTimeout(5000) { while (!withContext(Dispatchers.Main) { controller.playbackState == Player.STATE_READY }) delay(100) }
            withContext(Dispatchers.Main) {
                controller.setMediaItems(listOf(playbackItem(song, episode, "本地", "isolation-a"), playbackItem(song, episode, "本地", "isolation-b")), 0, 0)
                controller.repeatMode = Player.REPEAT_MODE_ONE
                controller.shuffleModeEnabled = true
            }
            phase = "persist music modes"
            withTimeout(5000) { while (!withContext(Dispatchers.IO) { store.musicSession()?.let { it.currentId == "isolation-a" && it.repeatMode == Player.REPEAT_MODE_ONE && it.shuffle } == true }) delay(100) }
            val saved = withContext(Dispatchers.IO) { requireNotNull(store.musicSession()) }
            withContext(Dispatchers.Main) {
                val video = Media("mode-test", "test", "1", "模式隔离样本")
                controller.setMediaItem(playbackItem(video, Episode("样本", "https://example.org/not-requested.mp4")))
            }
            phase = "reset video modes"
            withTimeout(5000) { while (!withContext(Dispatchers.Main) { controller.repeatMode == Player.REPEAT_MODE_OFF && !controller.shuffleModeEnabled }) delay(100) }
            assertEquals(saved.queue, withContext(Dispatchers.IO) { store.musicSession()!!.queue })
            withContext(Dispatchers.Main) {
                controller.setMediaItems(saved.queue.map { playbackItem(it.media, it.episode, it.line, it.id) }, saved.queue.indexOfFirst { it.id == saved.currentId }.coerceAtLeast(0), saved.position)
            }
            phase = "restore music modes"
            try {
                withTimeout(5000) { while (!withContext(Dispatchers.Main) { controller.repeatMode == saved.repeatMode && controller.shuffleModeEnabled == saved.shuffle }) delay(100) }
            } catch (e: TimeoutCancellationException) {
                throw AssertionError(withContext(Dispatchers.Main) {
                    "Music restore: savedCount=${saved.queue.size}, expected=${saved.repeatMode}/${saved.shuffle}, actual=${controller.repeatMode}/${controller.shuffleModeEnabled}, count=${controller.mediaItemCount}, domain=${controller.currentMediaItem?.mediaMetadata?.extras?.getString("domain")}"
                }, e)
            }
        } catch (e: TimeoutCancellationException) {
            val persisted = withContext(Dispatchers.IO) { store.musicSession() }
            val diagnostic = withContext(Dispatchers.Main) {
                "phase=$phase; player=${controller.currentMediaItem?.mediaId}/${controller.mediaItemCount}/${controller.repeatMode}/${controller.shuffleModeEnabled}; persisted=${persisted?.currentId}/${persisted?.queue?.size}/${persisted?.repeatMode}/${persisted?.shuffle}"
            }
            throw AssertionError(diagnostic, e)
        } finally { withContext(Dispatchers.Main) { controller.release() } }
    }
}
