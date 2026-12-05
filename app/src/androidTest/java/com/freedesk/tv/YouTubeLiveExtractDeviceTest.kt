@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
package com.freedesk.tv

import android.os.SystemClock
import androidx.media3.common.C
import androidx.media3.common.util.TimestampAdjuster
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import androidx.media3.extractor.DefaultExtractorInput
import androidx.media3.extractor.DiscardingTrackOutput
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.TrackOutput
import androidx.media3.extractor.mp4.FragmentedMp4Extractor
import androidx.media3.extractor.text.DefaultSubtitleParserFactory
import androidx.test.platform.app.InstrumentationRegistry
import com.freedesk.tv.youtube.*
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** Extracts and discards samples: observed transport/PTS diagnostics, never playback acceptance. */
class YouTubeLiveExtractDeviceTest {
    private class Samples {
        private var count = 0L
        private var first: Long? = null
        private var last: Long? = null
        private var highest = Long.MIN_VALUE
        private var lowest = Long.MAX_VALUE
        private var minDelta = Long.MAX_VALUE
        private var maxDelta = Long.MIN_VALUE
        private var backwards = 0L
        private var unset = 0L
        private var bytes = 0L
        private var lastSampleAt = 0L

        @Synchronized fun record(timeUs: Long, size: Int) {
            count++; bytes += size.coerceAtLeast(0)
            if (timeUs == C.TIME_UNSET) { unset++; return }
            if (first == null) first = timeUs
            last?.let { before ->
                val delta = timeUs - before
                minDelta = minOf(minDelta, delta); maxDelta = maxOf(maxDelta, delta)
                if (delta < 0) backwards++ // Presentation reordering may legitimately do this.
            }
            last = timeUs; highest = maxOf(highest, timeUs); lowest = minOf(lowest, timeUs)
            lastSampleAt = SystemClock.elapsedRealtime()
        }

        @Synchronized fun reachedTarget() = first?.let { highest - it >= 90_000_000L } == true

        @Synchronized fun snapshot(): JSONObject = JSONObject().put("count", count).put("sampleBytesDiscarded", bytes)
            .put("firstUs", first ?: -1).put("lastUs", last ?: -1)
            .put("minUs", if (first == null) -1 else lowest).put("maxUs", if (first == null) -1 else highest)
            .put("minDeltaUs", if (minDelta == Long.MAX_VALUE) 0 else minDelta)
            .put("maxDeltaUs", if (maxDelta == Long.MIN_VALUE) 0 else maxDelta)
            .put("backwardsCount", backwards).put("unsetTimestampCount", unset)
            .put("relativeProgressMs", first?.let { (highest - it) / 1000 } ?: 0)
            .put("lastSampleAgeMs", if (lastSampleAt == 0L) -1 else SystemClock.elapsedRealtime() - lastSampleAt)
            .put("reached90Seconds", reachedTarget())
    }

    @Test fun fixedLiveExtractsAndDiscardsNinetySeconds() = runBlocking<Unit> {
        val inst = InstrumentationRegistry.getInstrumentation()
        assumeTrue(InstrumentationRegistry.getArguments().getString("youtubeSignedPlaybackProbe") == "true")
        val verifySession = InstrumentationRegistry.getArguments().getString("youtubePlayerProof") != "false"
        val height = InstrumentationRegistry.getArguments().getString("youtubeHeight")?.let { requireNotNull(it.toIntOrNull()) } ?: 360
        require(height in listOf(144, 360, 720))
        val startedAt = SystemClock.elapsedRealtime()
        val stop = AtomicBoolean(false)
        val budgetStop = AtomicBoolean(false)
        val sources = ConcurrentLinkedQueue<YouTubeLiveDataSource>()
        val workers = ConcurrentLinkedQueue<Thread>()
        val activeHttp = AtomicReference<okhttp3.OkHttpClient?>()
        val videoSamples = Samples(); val audioSamples = Samples()
        val initialHttpByItag = ConcurrentHashMap<Int, JSONObject>()
        val videoResult = AtomicReference(JSONObject()); val audioResult = AtomicReference(JSONObject())
        val proof = JSONObject().put("status", "running").put("sampleVideoId", "kKo1Q17MAJk")
            .put("verifyPlayerSession", verifySession).put("signedUrlsExported", false)
            .put("requestedHeight", height)
            .put("mediaContentSaved", false).put("renderPlaybackVerified", false)
            .put("extractionTargetMs", 90_000).put("totalBudgetMs", 120_000)
        val output = File(inst.targetContext.filesDir, "youtube-live-extract-739.json")
        fun publish() {
            proof.put("wallMs", SystemClock.elapsedRealtime() - startedAt).put("budgetStopRequested", budgetStop.get())
                .put("video", videoSamples.snapshot().put("outcome", videoResult.get()))
                .put("audio", audioSamples.snapshot().put("outcome", audioResult.get()))
                .put("initialHttpByItag", JSONArray(initialHttpByItag.entries.sortedBy { it.key }.map { it.value }))
            output.writeText(proof.toString(2))
        }
        fun stopReads() {
            stop.set(true)
            activeHttp.get()?.dispatcher?.cancelAll()
            workers.forEach { it.interrupt() }
            sources.forEach { runCatching { it.close() } }
        }
        val watchdog = Executors.newSingleThreadScheduledExecutor { task ->
            Thread(task, "youtube-extract-budget").apply { isDaemon = true }
        }
        // Cancel blocking HTTP/read and production 204 polling before the hard outer timeout.
        val deadline = watchdog.schedule(Runnable { budgetStop.set(true); stopReads() }, 115, TimeUnit.SECONDS)
        publish()
        try {
            withTimeout(120_000) {
                YouTubeDeviceAuth(YouTubeAccountStore(inst.targetContext)).use { auth ->
                    YouTubeTvProvider(inst.targetContext, verifySession).use { provider ->
                        activeHttp.set(provider.mediaHttp()) // Also cancels preparation if budget expires.
                        val initial = provider.playback("kKo1Q17MAJk", auth.accessToken(), height)
                        val option = initial.options.firstOrNull { it.mime == "video/mp4" && it.height == height &&
                            it.codecs.startsWith("avc") && it.audio.isNotBlank() && !it.video.startsWith("sabr:") }
                        val media = if (initial.mime == "video/mp4" && initial.audio.isNotBlank() &&
                            initial.options.firstOrNull { it.id == initial.selectedId }?.height == height) initial else
                            provider.selectQuality(requireNotNull(option), initial.options, initial.sabr).withInfoFrom(initial)
                        proof.put("declaredLive", media.live).put("mp4", media.mime == "video/mp4")
                            .put("separateAudio", media.audio.isNotBlank())
                            .put("selectedHeight", media.options.firstOrNull { it.id == media.selectedId }?.height ?: -1)
                        check(media.live && media.mime == "video/mp4" && media.audio.isNotBlank())
                        val http = provider.mediaHttp().newBuilder().callTimeout(8, TimeUnit.SECONDS)
                            .addInterceptor { chain ->
                                val request = chain.request()
                                val response = chain.proceed(request)
                                val url = request.url
                                if (response.isSuccessful && response.code != 204 &&
                                    (url.host == "googlevideo.com" || url.host.endsWith(".googlevideo.com")) &&
                                    (url.encodedPath == "/videoplayback" || url.encodedPath.startsWith("/videoplayback/"))) {
                                    val itag = url.queryParameter("itag")?.toIntOrNull()
                                        ?: Regex("/itag/(\\d+)").find(url.encodedPath)?.groupValues?.get(1)?.toIntOrNull()
                                    if (itag != null) initialHttpByItag.putIfAbsent(itag, JSONObject().put("itag", itag)
                                        .put("code", response.code)
                                        .put("sequence", youtubeLiveSequence(response.headers.toMultimap()) ?: -1)
                                        .put("head", response.header("X-Head-Seqnum")?.toLongOrNull() ?: -1)
                                        .put("receivedAtRelativeMs", SystemClock.elapsedRealtime() - startedAt))
                                }
                                response
                            }.build()
                        activeHttp.set(http)
                        val liveTime = TimestampAdjuster(0) // Same instance shared by both Native extractors.
                        coroutineScope {
                            val jobs = listOf(
                                Triple(media.video, C.TRACK_TYPE_VIDEO, videoSamples),
                                Triple(media.audio, C.TRACK_TYPE_AUDIO, audioSamples),
                            ).map { (address, expectedType, samples) -> async(Dispatchers.IO) {
                                val result = JSONObject(); val thread = Thread.currentThread()
                                val source = YouTubeLiveDataSource(http)
                                val extractor = FragmentedMp4Extractor(DefaultSubtitleParserFactory(), 0, liveTime,
                                    null, emptyList(), null)
                                val outputs = mutableMapOf<Int, TrackOutput>()
                                val phaseAt = SystemClock.elapsedRealtime()
                                workers.add(thread); sources.add(source)
                                try {
                                    check(!stop.get())
                                    extractor.init(object : ExtractorOutput {
                                        override fun track(id: Int, type: Int): TrackOutput = outputs.getOrPut(id) {
                                            val discard = DiscardingTrackOutput()
                                            object : TrackOutput by discard {
                                                override fun sampleMetadata(timeUs: Long, flags: Int, size: Int,
                                                    offset: Int, cryptoData: TrackOutput.CryptoData?) {
                                                    if (type == expectedType) samples.record(timeUs, size)
                                                    discard.sampleMetadata(timeUs, flags, size, offset, cryptoData)
                                                }
                                            }
                                        }
                                        override fun endTracks() = Unit
                                        override fun seekMap(seekMap: SeekMap) { result.put("seekable", seekMap.isSeekable) }
                                    })
                                    source.open(DataSpec.Builder().setUri(address).build())
                                    val input = DefaultExtractorInput(source, 0, C.LENGTH_UNSET.toLong())
                                    val seek = PositionHolder()
                                    while (!stop.get() && !(samples.reachedTarget() && SystemClock.elapsedRealtime() - phaseAt >= 90_000)) {
                                        when (extractor.read(input, seek)) {
                                            Extractor.RESULT_END_OF_INPUT -> { result.put("endOfInput", true); break }
                                            Extractor.RESULT_SEEK -> { result.put("seekRequested", true).put("seekPosition", seek.position); break }
                                        }
                                    }
                                    result.put("bytesRead", input.position)
                                } catch (error: Exception) {
                                    result.put("failureType", error.javaClass.simpleName)
                                    generateSequence(error as Throwable?) { it.cause }
                                        .filterIsInstance<HttpDataSource.InvalidResponseCodeException>().firstOrNull()
                                        ?.let { result.put("httpStatus", it.responseCode) }
                                } finally {
                                    runCatching { source.close() }; extractor.release()
                                    sources.remove(source); workers.remove(thread)
                                    if (stop.get()) Thread.interrupted() // Do not poison the shared IO worker.
                                    result.put("wallMs", SystemClock.elapsedRealtime() - phaseAt)
                                        .put("stoppedByBudget", budgetStop.get()).put("reached90Seconds", samples.reachedTarget())
                                        .put("ran90Seconds", SystemClock.elapsedRealtime() - phaseAt >= 90_000)
                                    if (expectedType == C.TRACK_TYPE_VIDEO) videoResult.set(result) else audioResult.set(result)
                                }
                            } }
                            while (jobs.any { !it.isCompleted }) { delay(1000); publish() }
                            jobs.awaitAll()
                        }
                    }
                }
            }
            proof.put("status", "observed")
        } catch (error: Exception) {
            if (error is TimeoutCancellationException) budgetStop.set(true)
            stopReads()
            proof.put("status", "failed").put("failureType", error.javaClass.simpleName)
        } finally {
            deadline.cancel(false); stopReads(); watchdog.shutdownNow()
            proof.put("bothTracksReached90Seconds", videoSamples.reachedTarget() && audioSamples.reachedTarget())
                .put("bothTracksRan90Seconds", videoResult.get().optBoolean("ran90Seconds") && audioResult.get().optBoolean("ran90Seconds"))
            publish()
        }
    }
}
