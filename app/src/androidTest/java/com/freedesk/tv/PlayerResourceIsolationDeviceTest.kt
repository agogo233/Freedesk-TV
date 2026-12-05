package com.freedesk.tv

import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.session.MediaSession
import androidx.test.platform.app.InstrumentationRegistry
import coil.ImageLoader
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/** Constructor/disposal isolation; not a playback or leak acceptance test. No forced GC. */
class PlayerResourceIsolationDeviceTest {
    @Test fun isolateResourceOwner() = runBlocking<Unit> {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("resourceIsolation") == "true")
        val mode = requireNotNull(args.getString("resourceMode"))
        val synchronousCodec = args.getString("synchronousCodec") == "true"
        val sharedPlaybackThread = args.getString("sharedPlaybackThread") == "true"
        require(!sharedPlaybackThread || mode == "decode")
        require(mode in setOf("player", "session", "images", "view", "decode", "codec", "codecThread", "platformDecode", "choreographerThread"))
        val playsMedia = mode in setOf("decode", "platformDecode")
        val usesSurface = playsMedia || mode == "view"
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext.applicationContext
        val file = File(context.filesDir, "owned-resource-isolation-752.json")
        val rows = JSONArray()
        val result = JSONObject().put("status", "running").put("mode", mode)
            .put("synchronousCodec", synchronousCodec)
            .put("sharedPlaybackThread", sharedPlaybackThread)
            .put("forcedGc", false).put("actualPlayback", playsMedia).put("samples", rows)
        var activity: MainActivity? = null
        var container: android.widget.FrameLayout? = null
        val media = if (playsMedia) withContext(Dispatchers.Default) { ownedVideoFixture(context) } else null
        val playbackThread = if (sharedPlaybackThread) android.os.HandlerThread(
            "owned-shared-playback", android.os.Process.THREAD_PRIORITY_AUDIO).apply { start() } else null
        fun sample(phase: String) {
            val descriptors = File("/proc/self/fd").listFiles()
            val counts = sortedMapOf<String, Int>()
            descriptors?.forEach { descriptor ->
                val target = runCatching { android.system.Os.readlink(descriptor.path) }.getOrNull()
                val kind = when {
                    target == null -> "unreadableOrClosed"
                    target.startsWith("socket:") -> "socket"
                    target.startsWith("pipe:") -> "pipe"
                    target.contains("eventpoll") -> "eventpoll"
                    target.contains("eventfd") -> "eventfd"
                    target.contains("ashmem") -> "ashmem"
                    target.contains("dmabuf", true) -> "dmaBuffer"
                    target.contains("sync_file") -> "syncFence"
                    else -> "other"
                }
                counts[kind] = (counts[kind] ?: 0) + 1
            }
            rows.put(JSONObject().put("phase", phase).put("fds", descriptors?.size ?: -1)
                .put("threads", File("/proc/self/task").list()?.size ?: -1).put("fdKinds", JSONObject(counts)))
            file.writeText(result.toString(2))
        }
        try {
            if (usesSurface) {
                activity = instrumentation.startActivitySync(android.content.Intent(context, MainActivity::class.java)
                    .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
                withContext(Dispatchers.Main) {
                    container = android.widget.FrameLayout(requireNotNull(activity))
                    activity!!.setContentView(container)
                }
                instrumentation.waitForIdleSync()
            }
            sample("before")
            repeat(50) { index ->
                if (usesSurface) {
                    var decoder: ExoPlayer? = null
                    val view = withContext(Dispatchers.Main) {
                        androidx.media3.ui.PlayerView(requireNotNull(activity)).apply {
                            useController = false
                            requireNotNull(container).addView(this, android.widget.FrameLayout.LayoutParams(-1, -1))
                        }
                    }
                    try {
                        withTimeout(5000) {
                            while (!withContext(Dispatchers.Main) {
                                (view.videoSurfaceView as? android.view.SurfaceView)?.holder?.surface?.isValid == true
                            }) delay(20)
                        }
                        if (mode == "decode") {
                            withContext(Dispatchers.Main) {
                                val renderers = androidx.media3.exoplayer.DefaultRenderersFactory(context).apply {
                                    if (synchronousCodec) forceDisableMediaCodecAsynchronousQueueing()
                                }
                                decoder = ExoPlayer.Builder(context, renderers).apply {
                                    playbackThread?.let { setPlaybackLooper(it.looper) }
                                }.build().also { player ->
                                    view.player = player
                                    player.setMediaItem(androidx.media3.common.MediaItem.fromUri(android.net.Uri.fromFile(requireNotNull(media))))
                                    player.prepare()
                                    player.play()
                                }
                            }
                            withTimeout(15_000) {
                                while (!withContext(Dispatchers.Main) {
                                    decoder!!.playerError?.let { throw AssertionError(it.errorCodeName) }
                                    (decoder!!.videoDecoderCounters?.renderedOutputBufferCount ?: 0) > 0
                                }) delay(20)
                            }
                        }
                        if (mode == "platformDecode") {
                            val surface = withContext(Dispatchers.Main) {
                                (view.videoSurfaceView as android.view.SurfaceView).holder.surface
                            }
                            result.put("codecName", withContext(Dispatchers.Default) {
                                decodeOneFrame(requireNotNull(media), surface)
                            })
                        }
                    } finally { withContext(Dispatchers.Main) {
                        decoder?.release()
                        view.player = null
                        container!!.removeView(view)
                    } }
                } else if (mode in setOf("codecThread", "choreographerThread")) {
                    val thread = android.os.HandlerThread("owned-codec-$index").apply { start() }
                    val completed = java.util.concurrent.CompletableFuture<String>()
                    try {
                        check(android.os.Handler(thread.looper).post {
                            try {
                                val name = if (mode == "choreographerThread") {
                                    android.view.Choreographer.getInstance()
                                    "android.view.Choreographer"
                                } else {
                                    val codec = android.media.MediaCodec.createDecoderByType("video/avc")
                                    try { codec.name } finally { codec.release() }
                                }
                                completed.complete(name)
                            } catch (failure: Throwable) { completed.completeExceptionally(failure) }
                        })
                        result.put("componentName", completed.get(10, java.util.concurrent.TimeUnit.SECONDS))
                    } finally {
                        thread.quitSafely()
                        thread.join(5000)
                        check(!thread.isAlive) { "Codec caller thread did not stop" }
                    }
                } else withContext(Dispatchers.Main) {
                    if (mode == "codec") {
                        val codec = android.media.MediaCodec.createDecoderByType("video/avc")
                        try { result.put("codecName", codec.name) } finally { codec.release() }
                    } else if (mode == "images") {
                        val images = ImageLoader.Builder(context).diskCache(null).build()
                        images.shutdown()
                    } else {
                        val player = ExoPlayer.Builder(context).build()
                        try {
                            if (mode == "session") MediaSession.Builder(context, player)
                                .setId("owned-isolation-$index").build().release()
                        } finally { player.release() }
                    }
                }
                if ((index + 1) % 10 == 0) { delay(1000); sample("after-${index + 1}") }
            }
            delay(30_000)
            sample("exit-30s")
            if (playbackThread != null) {
                playbackThread.quitSafely()
                playbackThread.join(5000)
                check(!playbackThread.isAlive) { "Shared playback thread did not stop" }
                delay(3000)
                sample("after-shared-thread-stop")
            }
            result.put("status", "passed")
        } catch (failure: Throwable) {
            result.put("status", "failed").put("failureType", failure.javaClass.simpleName)
            throw failure
        } finally {
            playbackThread?.quitSafely()
            withContext(Dispatchers.Main) { container?.removeAllViews(); activity?.finish() }
            file.writeText(result.toString(2))
        }
    }

    private fun decodeOneFrame(file: File, surface: android.view.Surface): String {
        val extractor = android.media.MediaExtractor()
        var codec: android.media.MediaCodec? = null
        try {
            extractor.setDataSource(file.absolutePath)
            val track = (0 until extractor.trackCount).first {
                extractor.getTrackFormat(it).getString(android.media.MediaFormat.KEY_MIME)?.startsWith("video/") == true
            }
            extractor.selectTrack(track)
            val format = extractor.getTrackFormat(track)
            val decoder = android.media.MediaCodec.createDecoderByType(requireNotNull(format.getString(android.media.MediaFormat.KEY_MIME)))
            codec = decoder
            decoder.configure(format, surface, null, 0)
            decoder.start()
            val info = android.media.MediaCodec.BufferInfo()
            var inputEnded = false
            val deadline = android.os.SystemClock.elapsedRealtime() + 10_000
            while (android.os.SystemClock.elapsedRealtime() < deadline) {
                if (!inputEnded) {
                    val input = decoder.dequeueInputBuffer(10_000)
                    if (input >= 0) {
                        val buffer = requireNotNull(decoder.getInputBuffer(input)).apply { clear() }
                        val size = extractor.readSampleData(buffer, 0)
                        if (size < 0) {
                            decoder.queueInputBuffer(input, 0, 0, 0, android.media.MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputEnded = true
                        } else {
                            decoder.queueInputBuffer(input, 0, size, extractor.sampleTime, extractor.sampleFlags)
                            extractor.advance()
                        }
                    }
                }
                val output = decoder.dequeueOutputBuffer(info, 10_000)
                if (output >= 0) {
                    val frame = info.size > 0 && info.flags and android.media.MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0
                    decoder.releaseOutputBuffer(output, frame)
                    if (frame) return decoder.name
                }
            }
            throw AssertionError("System decoder did not output a video frame")
        } finally {
            try { codec?.release() } finally { extractor.release() }
        }
    }
}
