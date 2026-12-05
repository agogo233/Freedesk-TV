package com.freedesk.tv

import android.content.Context
import android.graphics.ImageFormat
import android.media.AudioTrack
import android.media.ImageReader
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.media3.common.C
import androidx.media3.common.AudioAttributes
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.audio.ForwardingAudioSink
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.security.MessageDigest
import java.time.Instant
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs

@RunWith(AndroidJUnit4::class)
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class LiveIndependentDecoderDeviceTest {
    private class ObservedAudio(context: Context) : DefaultRenderersFactory(context) {
        private val track = AtomicReference<AudioTrack?>()
        val volume = AtomicReference(1f)
        override fun buildAudioSink(context: Context, enableFloatOutput: Boolean, enableAudioOutputPlaybackParameters: Boolean): AudioSink {
            val sink = DefaultAudioSink.Builder(context).setAudioTrackProvider(object : DefaultAudioSink.AudioTrackProvider {
                override fun getAudioTrack(config: AudioSink.AudioTrackConfig, attributes: AudioAttributes, session: Int, context: Context?): AudioTrack =
                    DefaultAudioSink.AudioTrackProvider.DEFAULT.getAudioTrack(config, attributes, session, context).also(track::set)
            }).build()
            return object : ForwardingAudioSink(sink) {
                override fun setVolume(volume: Float) { super.setVolume(volume); this@ObservedAudio.volume.set(volume) }
            }
        }
        fun playing() = track.get()?.playState == AudioTrack.PLAYSTATE_PLAYING
        fun frames() = track.get()?.playbackHeadPosition?.toLong()?.and(0xFFFF_FFFFL) ?: 0
    }

    @Test fun localHlsWindowsCanBeAlignedWhileBothDecodersProduceFrames(): Unit = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("allowOwnedDualDecoder") == "true")
        val inst = InstrumentationRegistry.getInstrumentation()
        val context = inst.targetContext
        val segment = inst.context.assets.open("owned-live-av-762.ts").use { it.readBytes() }
        assertEquals("211a12b451d3678cd5aa5b41e05a8ea838aef667524af36371283390cee76e91",
            MessageDigest.getInstance("SHA-256").digest(segment).joinToString("") { "%02x".format(it) })
        val anchor = System.currentTimeMillis() - 36_000
        fun playlist(firstSecond: Int, sequence: Int, hasClock: Boolean) = buildString {
            append("#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:1\n#EXT-X-MEDIA-SEQUENCE:$sequence\n")
            if (hasClock) append("#EXT-X-PROGRAM-DATE-TIME:${Instant.ofEpochMilli(anchor + 1_000L * firstSecond)}\n")
            for (second in firstSecond until 36) {
                append("#EXT-X-DISCONTINUITY\n#EXTINF:1.0,\n/segment-$second.ts\n")
            }
        }.toByteArray()
        val primaryPlaylist = playlist(0, 100, true)
        val backupPlaylist = playlist(4, 300, true)
        val untimedPlaylist = playlist(4, 600, false)
        val results = JSONObject().put("audioMeasurement", "Android AudioTrack playback head and applied volume")
            .put("videoWidth", 320).put("videoHeight", 180)
        val output = File(context.filesDir, "live-independent-decoder-av-762.json")
        val main = Handler(Looper.getMainLooper())
        val server = OwnedMediaHttpServer { request ->
            when (request.path) {
                "/primary.m3u8" -> OwnedMediaHttpServer.Reply(primaryPlaylist)
                "/backup.m3u8" -> OwnedMediaHttpServer.Reply(backupPlaylist)
                "/untimed.m3u8" -> OwnedMediaHttpServer.Reply(untimedPlaylist)
                else -> if (request.path.startsWith("/segment-")) OwnedMediaHttpServer.Reply(segment)
                    else OwnedMediaHttpServer.Reply(byteArrayOf(), code = 404)
            }
        }
        suspend fun await(check: () -> Boolean) = withTimeout(5_000) {
            while (!withContext(Dispatchers.Main) { check() }) delay(25)
        }
        fun window(player: ExoPlayer): Timeline.Window? = player.currentTimeline.takeIf { !it.isEmpty }
            ?.getWindow(player.currentMediaItemIndex, Timeline.Window())?.takeUnless { it.isPlaceholder }
        fun item(path: String) = MediaItem.Builder().setUri(server.url + path).setMimeType(MimeTypes.APPLICATION_M3U8)
            .setLiveConfiguration(MediaItem.LiveConfiguration.Builder().setMinPlaybackSpeed(1f).setMaxPlaybackSpeed(1f).build())
            .build()
        val visibleFrameTime = AtomicLong()
        fun frameReader(frames: AtomicInteger, lastFrame: AtomicLong? = null) = ImageReader.newInstance(320, 180, ImageFormat.PRIVATE, 3).apply {
            setOnImageAvailableListener({ reader -> reader.acquireLatestImage()?.use {
                lastFrame?.set(SystemClock.elapsedRealtime()); frames.incrementAndGet()
            } }, main)
        }
        fun observeDecoder(player: ExoPlayer, key: String) {
            player.addAnalyticsListener(object : AnalyticsListener {
                override fun onVideoDecoderInitialized(eventTime: AnalyticsListener.EventTime, decoderName: String,
                    initializedTimestampMs: Long, initializationDurationMs: Long) {
                    results.put(key, decoderName)
                }
            })
        }
        val primaryFrames = AtomicInteger()
        val backupFrames = AtomicInteger()
        val primaryAudio = ObservedAudio(context)
        val backupAudio = ObservedAudio(context)
        val sampleVolume = .10f
        var primary: ExoPlayer? = null
        var backup: ExoPlayer? = null
        var primaryOutput: ImageReader? = null
        var backupOutput: ImageReader? = null
        try {
            val playing = withContext(Dispatchers.Main) {
                val outputSurface = frameReader(primaryFrames, visibleFrameTime).also { primaryOutput = it }.surface
                ExoPlayer.Builder(context, primaryAudio).build().also { player ->
                    primary = player
                    observeDecoder(player, "primaryDecoder")
                    player.volume = sampleVolume
                    player.setVideoSurface(outputSurface)
                    player.setMediaItem(item("/primary.m3u8"), 8_000)
                    player.prepare()
                    player.play()
                }
            }
            await { playing.isPlaying && primaryFrames.get() >= 3 }
            val candidate = withContext(Dispatchers.Main) {
                val outputSurface = frameReader(backupFrames).also { backupOutput = it }.surface
                ExoPlayer.Builder(context, backupAudio).build().also { player ->
                    backup = player
                    observeDecoder(player, "backupDecoder")
                    player.volume = 0f
                    player.setVideoSurface(outputSurface)
                    player.setMediaItem(item("/missing.m3u8"))
                    player.prepare()
                }
            }
            await { candidate.playerError != null }
            val afterCandidateError = primaryFrames.get()
            await { playing.isPlaying && primaryFrames.get() - afterCandidateError >= 12 }
            withContext(Dispatchers.Main) {
                assertEquals(PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS, candidate.playerError!!.errorCode)
                results.put("candidateRequestFailure", candidate.playerError!!.errorCodeName)
                    .put("primaryContinuesAfterCandidateError", true)
                candidate.setMediaItem(item("/untimed.m3u8"))
                candidate.prepare()
            }
            await { window(candidate) != null }
            withContext(Dispatchers.Main) {
                assertEquals(C.TIME_UNSET, window(candidate)!!.windowStartTimeMs)
                assertTrue(playing.isPlaying)
                results.put("missingClockRejected", true)
                candidate.setMediaItem(item("/backup.m3u8"))
                candidate.prepare()
            }
            await { window(candidate)?.windowStartTimeMs?.let { it > 0 } == true }
            val startedAt = withContext(Dispatchers.Main) {
                val first = window(playing)!!
                val second = window(candidate)!!
                assertTrue(first.isSeekable && second.isSeekable)
                assertEquals(4_000L, second.windowStartTimeMs - first.windowStartTimeMs)
                val position = first.windowStartTimeMs + playing.currentPosition - second.windowStartTimeMs
                check(position in 0 until second.durationMs)
                candidate.seekTo(position)
                candidate.play()
                SystemClock.elapsedRealtime()
            }
            val initialPrimaryFrames = primaryFrames.get()
            val initialBackupFrames = backupFrames.get()
            await { playing.isPlaying && candidate.isPlaying && candidate.playbackState == Player.STATE_READY &&
                primaryFrames.get() - initialPrimaryFrames >= 12 && backupFrames.get() - initialBackupFrames >= 12 &&
                primaryAudio.frames() > 0 && backupAudio.frames() > 0 && backupAudio.volume.get() == 0f }
            val lastAudible = AtomicLong()
            val firstAudible = AtomicLong()
            val overlap = AtomicInteger()
            val audioSampler = launch(Dispatchers.Main) {
                var oldHead = -1L
                var newHead = -1L
                while (firstAudible.get() == 0L) {
                    val old = primaryAudio.frames()
                    val next = backupAudio.frames()
                    val oldSound = primaryAudio.playing() && primaryAudio.volume.get() > 0f
                    val newSound = backupAudio.playing() && backupAudio.volume.get() > 0f
                    if (oldSound && newSound) overlap.incrementAndGet()
                    if (oldSound && old > 0 && old != oldHead) lastAudible.set(SystemClock.elapsedRealtime())
                    if (newSound && next > 0 && next != newHead) firstAudible.set(SystemClock.elapsedRealtime())
                    oldHead = old; newHead = next
                    delay(5)
                }
            }
            try {
                await { lastAudible.get() > 0 }
                val attachedFrame = AtomicLong()
                val surfaceChange = withContext(Dispatchers.Main) {
                    val primaryProgramTime = window(playing)!!.windowStartTimeMs + playing.currentPosition
                    val backupProgramTime = window(candidate)!!.windowStartTimeMs + candidate.currentPosition
                    val difference = abs(primaryProgramTime - backupProgramTime)
                    results.put("primaryWindowOffsetMs", 0).put("backupWindowOffsetMs", 4_000)
                        .put("candidateVolume", candidate.volume.toDouble()).put("estimatedProgramClockDeltaMs", difference)
                        .put("warmupAndConcurrentFramesMs", SystemClock.elapsedRealtime() - startedAt)
                        .put("concurrentPrimaryFrames", primaryFrames.get() - initialPrimaryFrames)
                        .put("concurrentBackupFrames", backupFrames.get() - initialBackupFrames)
                    assertTrue("Concurrent program clocks were $difference ms apart", difference <= 500)
                    val surface = requireNotNull(primaryOutput).surface
                    val lastVisible = visibleFrameTime.get()
                    candidate.addAnalyticsListener(object : AnalyticsListener {
                        override fun onRenderedFirstFrame(eventTime: AnalyticsListener.EventTime, output: Any, renderTimeMs: Long) {
                            if (output === surface) attachedFrame.compareAndSet(0, renderTimeMs)
                        }
                    })
                    playing.clearVideoSurface()
                    candidate.setVideoSurface(surface)
                    lastVisible
                }
                await { candidate.isPlaying && attachedFrame.get() >= surfaceChange && visibleFrameTime.get() >= attachedFrame.get() }
                withContext(Dispatchers.Main) { playing.volume = 0f }
                await { primaryAudio.volume.get() == 0f }
                withContext(Dispatchers.Main) { candidate.volume = sampleVolume }
                await { firstAudible.get() > 0 }
                withContext(Dispatchers.Main) {
                    val first = attachedFrame.get()
                    results.put("candidateRenderedOnPreviousPrimarySurface", true)
                        .put("surfaceHandoffGapMs", first - surfaceChange)
                        .put("audioOutputGapEstimateMs", firstAudible.get() - lastAudible.get())
                        .put("simultaneousAudibleTrackSamples", overlap.get())
                    assertEquals(0, overlap.get())
                    assertTrue("Candidate retained the primary playback head during transfer", playing.isPlaying)
                    candidate.volume = 0f
                    candidate.clearVideoSurface()
                    playing.setVideoSurface(requireNotNull(primaryOutput).surface)
                    candidate.release()
                    backup = null
                    playing.volume = sampleVolume
                }
            } finally { audioSampler.cancel() }
            val afterRelease = primaryFrames.get()
            await { playing.isPlaying && primaryFrames.get() - afterRelease >= 12 }
            results.put("primaryContinuesAfterBackupRelease", true)
        } finally {
            withContext(Dispatchers.Main) {
                backup?.playerError?.let { results.put("backupError", it.errorCodeName) }
                primary?.playerError?.let { results.put("primaryError", it.errorCodeName) }
                backup?.release()
                primary?.release()
                backupOutput?.close()
                primaryOutput?.close()
            }
            server.close()
            output.writeText(results.put("primaryFrames", primaryFrames.get()).put("backupFrames", backupFrames.get()).toString(2))
        }
    }
}
