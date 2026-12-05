package com.freedesk.tv

import androidx.test.platform.app.InstrumentationRegistry
import com.freedesk.tv.youtube.*
import kotlinx.coroutines.*
import okhttp3.Request
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.TimeUnit

/** Bounded transport comparison; only numeric/boolean diagnostics leave the device. */
class YouTubeLiveBodyDeviceTest {
    private fun numericIp(value: String?): ByteArray? = value?.takeIf { v ->
        v.length <= 80 && (v.contains(':') && v.matches(Regex("[0-9a-fA-F:]+")) ||
            v.split('.').let { it.size == 4 && it.all { n -> n.toIntOrNull() in 0..255 } }) }
        ?.let { runCatching { java.net.InetAddress.getByName(it).address }.getOrNull() }
    @Test fun fixedLiveReadsCompleteBodies() = runBlocking {
        val inst = InstrumentationRegistry.getInstrumentation()
        assumeTrue(InstrumentationRegistry.getArguments().getString("youtubeSignedPlaybackProbe") == "true")
        val phase = InstrumentationRegistry.getArguments().getString("youtubeBodyPhase") ?: "parallel"
        val requestedSample = InstrumentationRegistry.getArguments().getString("youtubeLiveVideoId") ?: "Rh0B0Y_vhCE"
        val compareParameter = InstrumentationRegistry.getArguments().getString("youtubeCompareParameter") ?: "pot"
        require(compareParameter in listOf("pot", "cpn", "n"))
        require(requestedSample == "current" || requestedSample.matches(Regex("[A-Za-z0-9_-]{11}")))
        require(phase in listOf("video", "audio", "parallel", "compare"))
        val proof = JSONObject().put("status", "running").put("phase", phase).put("signedUrlsExported", false)
            .put("versionName", inst.targetContext.packageManager.getPackageInfo(inst.targetContext.packageName, 0).versionName)
        val output = File(inst.targetContext.filesDir, "youtube-live-body-739.json")
        output.writeText(proof.toString(2))
        val verifySession = InstrumentationRegistry.getArguments().getString("youtubePlayerProof") != "false"
        proof.put("verifyPlayerSession", verifySession)
        try { YouTubeDeviceAuth(YouTubeAccountStore(inst.targetContext)).use { auth -> YouTubeTvProvider(inst.targetContext, verifySession).use { provider ->
            val candidates = if (requestedSample == "current") provider.search("news live", YouTubeSearchFilter(order = "viewCount", live = true), "", auth.accessToken()).items.take(3).map { it.id } else listOf(requestedSample)
            var prepared: TvPlayback? = null
            for (id in candidates) {
                proof.put("sampleVideoId", id); output.writeText(proof.toString(2))
                val value = provider.playback(id, auth.accessToken(), 360)
                if (value.live) { prepared = value; break }
            }
            val initial = requireNotNull(prepared) { "No current live sample in bounded candidate set" }
            val option = initial.options.firstOrNull { it.mime == "video/mp4" && it.height == 360 && it.codecs.startsWith("avc") && it.audio.isNotBlank() && !it.video.startsWith("sabr:") }
            val media = if (initial.mime == "video/mp4" && initial.audio.isNotBlank()) initial else
                provider.selectQuality(requireNotNull(option) { "No comparable fMP4 format" }, initial.options, initial.sabr).withInfoFrom(initial)
            check(media.live && media.mime == "video/mp4" && media.audio.isNotBlank())
            val videoProof = media.video.toHttpUrl().queryParameter("pot").orEmpty()
            val audioProof = media.audio.toHttpUrl().queryParameter("pot").orEmpty()
            proof.put("mediaProofPresent", videoProof.isNotBlank() && audioProof.isNotBlank())
                .put("sameProofOnBothTracks", videoProof.isNotBlank() && videoProof == audioProof)
            if (InstrumentationRegistry.getArguments().getString("youtubeExpectedProof") == "true") check(videoProof.isNotBlank() && videoProof == audioProof)
            val http = provider.mediaHttp().newBuilder().callTimeout(8, TimeUnit.SECONDS).build()
            val idleMs = InstrumentationRegistry.getArguments().getString("youtubeIdleBeforeReadMs")?.toLongOrNull()?.coerceIn(0, 35000) ?: 0L
            val readMs = InstrumentationRegistry.getArguments().getString("youtubeBodyDurationMs")?.toLongOrNull()?.coerceIn(15000, 120000) ?: 45000L
            proof.put("readTargetMs", readMs)
            proof.put("idleBeforeReadMs", idleMs); output.writeText(proof.toString(2))
            if (idleMs > 0) delay(idleMs)
            proof.put("compareParameter", compareParameter)
            fun withoutParameter(address: String) = address.toHttpUrl().newBuilder().removeAllQueryParameters(compareParameter).build().toString()
            val tracks = when (phase) {
                "video" -> listOf("video" to media.video)
                "audio" -> listOf("audio" to media.audio)
                "compare" -> { val value = media.video.toHttpUrl().queryParameter(compareParameter).orEmpty()
                    check(value.isNotBlank())
                    if (compareParameter == "n") {
                        val raw = requireNotNull(media.options.firstOrNull { it.id == media.selectedId })
                        fun originalN(address: String, rawAddress: String): String {
                            val original = requireNotNull(rawAddress.toHttpUrl().queryParameter("n"))
                            return address.toHttpUrl().newBuilder().setQueryParameter("n", original).build().toString()
                        }
                        listOf("videoDecodedN" to media.video, "audioDecodedN" to media.audio,
                            "videoOriginalN" to originalN(media.video, raw.video), "audioOriginalN" to originalN(media.audio, raw.audio),
                            "videoWithoutN" to withoutParameter(media.video), "audioWithoutN" to withoutParameter(media.audio))
                    } else {
                        check(value == media.audio.toHttpUrl().queryParameter(compareParameter))
                        listOf("videoWithParameter" to media.video, "audioWithParameter" to media.audio,
                            "videoWithoutParameter" to withoutParameter(media.video), "audioWithoutParameter" to withoutParameter(media.audio))
                    } }
                else -> listOf("video" to media.video, "audio" to media.audio)
            }
            val results = coroutineScope { tracks.map { (name, address) -> async(Dispatchers.IO) {
                val track = JSONObject().put("track", name); val rows = ConcurrentLinkedQueue<JSONObject>()
                val origin = address.toHttpUrl(); var next: Long? = null
                track.put("expiresRemainingSec", origin.queryParameter("expire")?.toLongOrNull()?.minus(System.currentTimeMillis() / 1000) ?: -1)
                    .put("hasPlayerNonce", origin.queryParameter("cpn") != null).put("hasSignedIp", origin.queryParameter("ip") != null)
                    .put("ipInSignedParams", origin.queryParameter("sparams").orEmpty().split(',').contains("ip"))
                    .put("nInSignedParams", origin.queryParameter("sparams").orEmpty().split(',').contains("n"))
                var firstObservedIp: ByteArray? = null
                val began = System.nanoTime(); var requests = 0; var totalBytes = 0L
                fun get(sequence: Long?, consume: Boolean): JSONObject {
                    val url = sequence?.let { youtubeLiveSequenceUrl(origin, it) } ?: origin
                    val record = JSONObject().put("requested", sequence ?: -1)
                    http.newCall(Request.Builder().url(url).header("User-Agent", YouTubeTvProvider.TV_AGENT)
                        .header("Origin", "https://www.youtube.com").header("Referer", "https://www.youtube.com/tv").build()).execute().use { response ->
                        record.put("code", response.code).put("actual", youtubeLiveSequence(response.headers.toMultimap()) ?: -1)
                            .put("head", response.header("X-Head-Seqnum")?.toLongOrNull() ?: -1)
                        val observedIp = numericIp(response.header("X-Client-IP")); val signedIp = numericIp(origin.queryParameter("ip"))
                        record.put("hasClientIpHeader", observedIp != null)
                        if (signedIp != null) record.put("signedIpIsWildcard", signedIp.all { it == 0.toByte() })
                        if (observedIp != null) {
                            if (firstObservedIp == null) firstObservedIp = observedIp
                            record.put("clientIpChanged", !observedIp.contentEquals(firstObservedIp))
                            if (signedIp != null) record.put("clientIpMatchesSignedIp", observedIp.contentEquals(signedIp))
                        }
                        if (consume && response.code == 200) {
                            var count = 0L; val buffer = ByteArray(32768)
                            response.body!!.byteStream().use { body -> while (true) {
                                val n = body.read(buffer); if (n < 0) break; count += n
                                check(count <= 8 * 1024 * 1024) { "Fragment exceeds diagnostic byte budget" }
                            } }
                            record.put("bytes", count); totalBytes += count
                        }
                    }
                    return record
                }
                try {
                    while (requests++ < 80 && (System.nanoTime() - began) / 1_000_000 < readMs) {
                        val row = get(next, true); rows.add(row)
                        when (row.getInt("code")) {
                            200 -> { val actual = row.getLong("actual"); check(actual >= 0); next = actual + 1 }
                            204, 404, 425, 503 -> delay(500)
                            else -> { track.put("sameSequenceRecheck", get(next, false)).put("originalRecheck", get(null, false)); break }
                        }
                    }
                    track.put("status", "observed")
                } catch (error: Exception) { track.put("status", "failed").put("failureType", error.javaClass.simpleName) }
                track.put("bytes", totalBytes).put("wallMs", (System.nanoTime() - began) / 1_000_000).put("requests", JSONArray(rows.toList()))
            } }.awaitAll() }
            if (results.any { track -> val rows = track.optJSONArray("requests") ?: JSONArray()
                    (0 until rows.length()).any { rows.optJSONObject(it)?.optInt("code") == 403 } }) {
                try {
                    val fresh = provider.playback(proof.getString("sampleVideoId"), auth.accessToken(), 360)
                    val oldIp = numericIp(media.video.toHttpUrl().queryParameter("ip"))
                    val freshIp = numericIp(fresh.video.toHttpUrl().queryParameter("ip"))
                    val comparison = JSONObject().put("bothSignedIpsPresent", oldIp != null && freshIp != null)
                    if (oldIp != null && freshIp != null) comparison.put("freshPlayerIpMatchesOriginal", oldIp.contentEquals(freshIp))
                    fun code(address: String): Int = http.newCall(Request.Builder().url(address).header("User-Agent", YouTubeTvProvider.TV_AGENT).build()).execute().use { it.code }
                    comparison.put("freshVideoCode", code(fresh.video)).put("oldVideoCode", code(media.video))
                    proof.put("freshPlayerComparison", comparison)
                } catch (error: Exception) { proof.put("freshComparisonFailureType", error.javaClass.simpleName) }
            }
            proof.put("tracks", JSONArray(results)).put("status", "observed")
            output.writeText(proof.toString(2))
        } } } catch (error: Exception) {
            proof.put("status", "failed").put("failureType", error.javaClass.simpleName)
            output.writeText(proof.toString(2)); throw error
        }
    }
}
