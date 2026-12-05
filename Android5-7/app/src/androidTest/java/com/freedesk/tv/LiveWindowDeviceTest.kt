package com.freedesk.tv

import android.content.ComponentName
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import androidx.media3.common.Player
import androidx.media3.common.PlaybackException
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.ServerSocket
import java.nio.ByteOrder
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@RunWith(AndroidJUnit4::class)
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class LiveWindowDeviceTest {
    internal fun originalAac(): ByteArray {
        val codec = MediaCodec.createEncoderByType("audio/mp4a-latm")
        val output = ByteArrayOutputStream()
        try {
            codec.configure(MediaFormat.createAudioFormat("audio/mp4a-latm", 44100, 1).apply {
                setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                setInteger(MediaFormat.KEY_BIT_RATE, 32000)
            }, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            codec.start()
            var samples = 0
            var inputDone = false
            var outputDone = false
            val info = MediaCodec.BufferInfo()
            val deadline = android.os.SystemClock.elapsedRealtime() + 15_000
            while (!outputDone && android.os.SystemClock.elapsedRealtime() < deadline) {
                if (!inputDone) {
                    val index = codec.dequeueInputBuffer(10_000)
                    if (index >= 0) {
                        val buffer = codec.getInputBuffer(index)!!.apply { clear(); order(ByteOrder.LITTLE_ENDIAN) }
                        val count = minOf(buffer.remaining() / 2, 44100 - samples)
                        repeat(count) { buffer.putShort((kotlin.math.sin((samples + it) * 2 * Math.PI * 440 / 44100) * 300).toInt().toShort()) }
                        codec.queueInputBuffer(index, 0, count * 2, samples * 1_000_000L / 44100, if (count == 0) MediaCodec.BUFFER_FLAG_END_OF_STREAM else 0)
                        samples += count; inputDone = count == 0
                    }
                }
                val index = codec.dequeueOutputBuffer(info, 10_000)
                if (index >= 0) {
                    if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                        val size = info.size + 7
                        output.write(byteArrayOf(0xff.toByte(), 0xf1.toByte(), 0x50, (0x40 or (size shr 11)).toByte(),
                            (size shr 3).toByte(), (((size and 7) shl 5) or 0x1f).toByte(), 0xfc.toByte()))
                        val bytes = ByteArray(info.size)
                        codec.getOutputBuffer(index)!!.apply { position(info.offset); limit(info.offset + info.size); get(bytes) }
                        output.write(bytes)
                    }
                    outputDone = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                    codec.releaseOutputBuffer(index, false)
                }
            }
            check(outputDone && output.size() > 7) { "Original AAC encoding timed out" }
            return output.toByteArray()
        } finally { codec.release() }
    }
    @Test fun realHlsWindowJumpRecoversOnceThenFallsBackOrStops() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val aac = withContext(Dispatchers.Default) { originalAac() }
        val wave = MusicDeviceTest().tone().readBytes()
        val server = ServerSocket(0, 10, java.net.InetAddress.getByName("127.0.0.1"))
        val base = "http://127.0.0.1:${server.localPort}"
        val recoverRequests = AtomicInteger()
        val alwaysRequests = AtomicInteger()
        val executor = java.util.concurrent.Executors.newSingleThreadExecutor()
        executor.submit {
            while (!server.isClosed) try { server.accept().use { socket ->
                socket.soTimeout = 5000
                val input = socket.getInputStream().bufferedReader()
                val path = input.readLine().split(' ')[1]
                while (!input.readLine().isNullOrEmpty()) { }
                val body = when {
                    path.endsWith(".m3u8") -> {
                        val recover = path == "/recover.m3u8"
                        val count = (if (recover) recoverRequests else alwaysRequests).incrementAndGet()
                        val sequence = if (recover) { if (count == 1) 0 else 100 } else (count - 1) * 100
                        ("#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:1\n#EXT-X-MEDIA-SEQUENCE:$sequence\n" +
                            (sequence..sequence + 2).joinToString("") { "#EXTINF:1.0,\n/segment$it.aac\n" }).toByteArray()
                    }
                    path == "/good.wav" -> wave
                    else -> aac
                }
                socket.getOutputStream().apply { write("HTTP/1.1 200 OK\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n".toByteArray()); write(body); flush() }
            } } catch (_: java.io.IOException) { /* Cancellation or server shutdown. */ }
        }
        val future = withContext(Dispatchers.Main) { MediaController.Builder(context, SessionToken(context, ComponentName(context, PlaybackService::class.java))).buildAsync() }
        val controller = withContext(Dispatchers.IO) { future.get(10, TimeUnit.SECONDS) }
        val ids = listOf("window-recover-test", "window-fallback-test", "window-stop-test")
        val library = (context.applicationContext as FreedeskApplication).library
        val source = Source("owned-live-window-${java.util.UUID.randomUUID()}", "本地直播窗口", "$base/window.m3u", -1,
            origin = "$base/owned-window-config.json")
        val repositories = context.getSharedPreferences("repository-scope", android.content.Context.MODE_PRIVATE)
        val enabled = repositories.getStringSet("enabled_origins", null)?.toSet()
        fun media(id: String, path: String, backup: Boolean) = Media(id, source.id, id, "直播窗口测试", domain = "live",
            lines = listOf(PlayLine("主线", listOf(Episode("频道", "$base/$path")))) +
                if (backup) listOf(PlayLine("备用线", listOf(Episode("频道", "$base/good.wav")))) else emptyList())
        suspend fun start(media: Media) = withContext(Dispatchers.Main) { controller.setMediaItem(playbackItem(media, media.lines.first().episodes.first(), "主线")); controller.prepare(); controller.play() }
        suspend fun await(check: () -> Boolean) = withTimeout(30_000) { while (!withContext(Dispatchers.Main) { check() }) delay(100) }
        var baseline: ExoPlayer? = null
        try {
            withContext(Dispatchers.IO) {
                library.saveSources(listOf(source))
                check(repositories.edit().putStringSet("enabled_origins", enabled.orEmpty() + source.origin).commit())
            }
            val error = CompletableDeferred<PlaybackException>()
            withContext(Dispatchers.Main) {
                controller.pause(); controller.stop(); controller.clearMediaItems()
                baseline = ExoPlayer.Builder(context).build().apply {
                    addListener(object : Player.Listener { override fun onPlayerError(e: PlaybackException) { error.complete(e) } })
                    setMediaItem(playbackItem(media("baseline", "recover.m3u8", false), Episode("频道", "$base/recover.m3u8")))
                    prepare(); play()
                }
            }
            assertEquals(PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW, withTimeout(20_000) { error.await() }.errorCode)
            withContext(Dispatchers.Main) { baseline!!.release(); baseline = null }
            recoverRequests.set(0)
            start(media(ids[0], "recover.m3u8", false))
            await { recoverRequests.get() >= 3 && controller.isPlaying && controller.currentPosition > 500 }
            assertEquals("主线", withContext(Dispatchers.Main) { controller.currentMediaItem!!.mediaMetadata.extras!!.getString("line") })
            alwaysRequests.set(0)
            start(media(ids[1], "always.m3u8", true))
            await { controller.currentMediaItem?.mediaMetadata?.extras?.getString("line") == "备用线" && controller.isPlaying && controller.currentPosition > 500 }
            assertTrue(alwaysRequests.get() >= 4)
            alwaysRequests.set(0)
            start(media(ids[2], "always.m3u8", false))
            await { alwaysRequests.get() >= 4 && controller.playerError?.errorCode == PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW && controller.playbackState == Player.STATE_IDLE }
            val stoppedAt = alwaysRequests.get()
            delay(1500)
            assertEquals("No endless recovery after the second window failure", stoppedAt, alwaysRequests.get())
            File(context.filesDir, "live-window-verification.json").writeText(JSONObject().put("baselineBehindWindow", true)
                .put("sameLineRecovery", true).put("secondFailureFallsBack", true).put("noBackupStops", true)
                .put("stoppedPlaylistRequests", stoppedAt).put("fixture", "Native encoded original AAC, local moving HLS window; actual MediaSession service").toString(2))
        } finally {
            withContext(Dispatchers.Main) { baseline?.release(); controller.pause(); controller.stop(); controller.clearMediaItems(); controller.release() }
            server.close(); executor.shutdownNow(); delay(300)
            withContext(Dispatchers.IO) {
                ids.forEach(library::deleteHistory)
                library.deleteSource(source.id)
                val edit = repositories.edit()
                if (enabled == null) edit.remove("enabled_origins") else edit.putStringSet("enabled_origins", enabled)
                check(edit.commit())
            }
        }
    }
}
