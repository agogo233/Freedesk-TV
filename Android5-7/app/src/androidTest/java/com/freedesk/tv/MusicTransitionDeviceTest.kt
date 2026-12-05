package com.freedesk.tv

import android.content.ComponentName
import android.os.Bundle
import androidx.media3.session.*
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class MusicTransitionDeviceTest {
    @Test fun restoreWaitsForDelayedVideoResolutionAndWinsWithoutAutoplay() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val app = context.applicationContext as FreedeskApplication
        val audio = MusicDeviceTest().tone()
        val bytes = audio.readBytes()
        val server = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        val entered = CountDownLatch(1); val release = CountDownLatch(1)
        val worker = kotlin.concurrent.thread(isDaemon = true) {
            while (!server.isClosed) try { server.accept().use { socket ->
                socket.soTimeout = 5000
                val reader = socket.getInputStream().bufferedReader()
                val request = reader.readLine()
                while (!reader.readLine().isNullOrBlank()) { }
                val body = if (request.contains("/api")) {
                    entered.countDown(); check(release.await(10, TimeUnit.SECONDS))
                    JSONObject().put("url", "http://127.0.0.1:${server.localPort}/audio.wav").put("mime", "audio/wav").toString().toByteArray()
                } else bytes
                socket.getOutputStream().apply { write("HTTP/1.1 200 OK\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n".toByteArray()); write(body); flush() }
            } } catch (_: Exception) { }
        }
        val source = Source("owned-delayed-transition", "自有延迟切换", "http://127.0.0.1:${server.localPort}/api", 4)
        app.library.saveSources(listOf(source))
        val future = withContext(Dispatchers.Main) { MediaController.Builder(context, SessionToken(context, ComponentName(context, PlaybackService::class.java))).buildAsync() }
        val player = withContext(Dispatchers.IO) { future.get(15, TimeUnit.SECONDS) }
        suspend fun nativeId(): String? {
            val response = withContext(Dispatchers.Main) { player.sendCustomCommand(SessionCommand(PLAYBACK_DIAGNOSTICS, Bundle.EMPTY), Bundle.EMPTY) }
            return withContext(Dispatchers.IO) { response.get(5, TimeUnit.SECONDS).extras.getString("nativeRequest") }
        }
        try {
            val episode = Episode("原创音", audio.toURI().toString())
            val music = Media("owned-transition-music", "local", "fixture", "原创音乐", domain = "music", lines = listOf(PlayLine("本地", listOf(episode))))
            withContext(Dispatchers.Main) { player.setMediaItem(playbackItem(music, episode, "本地", "owned-transition-queue")); player.prepare(); player.pause() }
            withTimeout(10_000) { while (nativeId() != "owned-transition-queue") delay(40) }
            val videoEpisode = Episode("视频", "opaque-delayed")
            val video = Media("owned-transition-video", source.id, "owned-video", "延迟视频", lines = listOf(PlayLine("自有", listOf(videoEpisode))))
            withContext(Dispatchers.Main) { player.setMediaItem(playbackItem(video, videoEpisode, "自有")); player.prepare(); player.play() }
            assertTrue(withContext(Dispatchers.IO) { entered.await(5, TimeUnit.SECONDS) })
            val restore = withContext(Dispatchers.Main) { player.sendCustomCommand(SessionCommand(RESTORE_MUSIC, Bundle.EMPTY), Bundle.EMPTY) }
            delay(200)
            assertFalse("Restore must not claim success before the delayed video is applied", restore.isDone)
            release.countDown()
            assertEquals(SessionResult.RESULT_SUCCESS, withContext(Dispatchers.IO) { restore.get(10, TimeUnit.SECONDS).resultCode })
            withTimeout(10_000) { while (nativeId() != "owned-transition-queue") delay(40) }
            delay(300)
            withContext(Dispatchers.Main) { assertEquals("owned-transition-queue", player.currentMediaItem?.mediaId); assertFalse(player.playWhenReady); assertFalse(player.isPlaying) }
            java.io.File(context.filesDir, "music-transition-verification.json").writeText(JSONObject().put("status", "passed")
                .put("ownedDelayedRemoteFixture", true).put("restoreWaitsForNativePlaylist", true).put("lastRestoreWins", true).put("restoresPaused", true).toString(2))
        } finally {
            release.countDown()
            withContext(Dispatchers.Main) { player.pause(); player.clearMediaItems(); player.release() }
            app.library.deleteSource(source.id); app.library.deleteHistory("owned-transition-music"); app.library.deleteHistory("owned-transition-video")
            server.close(); worker.join(1000)
        }
    }
}
