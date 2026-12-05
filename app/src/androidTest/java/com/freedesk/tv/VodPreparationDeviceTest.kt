package com.freedesk.tv

import android.content.ComponentName
import android.os.Bundle
import android.os.Debug
import androidx.media3.common.MediaItem
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Replays submissions from before V1.0.163 in compatibility tests and the CPU comparison. */
internal fun vodPlaybackItems(media: Media, episode: Episode, line: String, autoNext: Boolean): List<MediaItem> {
    val selected = media.lines.firstOrNull { it.name == line && it.episodes.contains(episode) }
    return listOfNotNull(playbackItem(media, episode, line),
        if (autoNext) selected?.let { followingEpisode(it, episode) }?.let { playbackItem(media, it, line) } else null)
}

class VodPreparationDeviceTest {
    @Test fun longSeriesSubmitsOneCopyOfSelectedEpisodeMetadata() {
        val lines = List(4) { line ->
            PlayLine("线路${line + 1}", List(400) { number ->
                Episode("第${number + 1}集", "https://example.invalid/media/$line/$number/index.m3u8")
            })
        }
        val media = Media("large-series", "owned", "owned", "自有长剧样本", lines = lines)
        val line = lines[2]
        val chosen = line.episodes[173]
        val expected = playbackItem(media, chosen, line.name)
        val payload = expected.mediaMetadata.extras!!.getString("media")!!
        assertEquals(media, Media.from(JSONObject(payload)))

        fun measure(single: Boolean): Long {
            val start = Debug.threadCpuTimeNanos()
            val batches = List(5) {
                if (single) listOf(playbackItem(media, chosen, line.name)) else vodPlaybackItems(media, chosen, line.name, true)
            }
            val elapsed = Debug.threadCpuTimeNanos() - start
            val submittedBytes = batches.sumOf { items ->
                assertEquals(chosen, originalEpisode(items.first()))
                assertEquals(line.name, items.first().mediaMetadata.extras!!.getString("line"))
                assertEquals(expected.mediaMetadata.title, items.first().mediaMetadata.title)
                assertEquals(payload, items.first().mediaMetadata.extras!!.getString("media"))
                items.sumOf { it.mediaMetadata.extras!!.getString("media")!!.toByteArray().size }
            }
            assertEquals(payload.toByteArray().size * if (single) 5 else 10, submittedBytes)
            return elapsed
        }
        repeat(2) { measure(false); measure(true) }
        val baseline = mutableListOf<Long>()
        val candidate = mutableListOf<Long>()
        repeat(3) {
            for (single in listOf(false, true, true, false)) (if (single) candidate else baseline).add(measure(single))
        }
        InstrumentationRegistry.getInstrumentation().sendStatus(0, Bundle().apply {
            putInt("playbackDescriptionBytes", payload.toByteArray().size)
            putString("vodPreparationBaselineCpuNs", baseline.joinToString(","))
            putString("vodPreparationCandidateCpuNs", candidate.joinToString(","))
        })
    }

    @Test fun replacingEpisodeDiscardsAnInFlightFollowingEpisode() = runBlocking<Unit> {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val library = (context.applicationContext as FreedeskApplication).library
        val prefs = PlaybackPreferences(context)
        val original = prefs[PlaybackPreferences.autoNext]
        val releaseSecond = CountDownLatch(1)
        val selectedFile = ownedVideoFixture(context, 12)
        val bytes = selectedFile.readBytes()
        val id = "owned-replace-series"
        try {
            OwnedMediaHttpServer { request ->
                if (request.path.startsWith("/api")) {
                    if (request.path.contains("play=held")) releaseSecond.await(20, TimeUnit.SECONDS)
                    val base = "http://${request.headers.getValue("host")}"
                    OwnedMediaHttpServer.Reply(JSONObject().put("parse", 0).put("mime", "video/mp4")
                        .put("url", "$base/clip.mp4").toString().toByteArray())
                } else OwnedMediaHttpServer.Reply(bytes, headers = mapOf("Content-Type" to "video/mp4"))
            }.use { server ->
                library.saveSources(listOf(Source(id, "自有替换样本", "${server.url}/api", 4)))
                val episodes = listOf(Episode("原选集", "first"), Episode("慢下一集", "held"), Episode("最新选集", "replacement"))
                val line = PlayLine("自有", episodes)
                val media = Media(id, id, id, "替换与预取回归", lines = listOf(line))
                val future = withContext(Dispatchers.Main) {
                    MediaController.Builder(context, SessionToken(context, ComponentName(context, PlaybackService::class.java))).buildAsync()
                }
                val controller = withContext(Dispatchers.IO) { future.get(12, TimeUnit.SECONDS) }
                suspend fun ready(check: () -> Boolean) = withTimeout(12_000) {
                    while (!withContext(Dispatchers.Main) { check() }) delay(40)
                }
                fun heldRequests() = server.requests.count { it.path.contains("play=held") }
                suspend fun select(episode: Episode) = withContext(Dispatchers.Main) {
                    controller.pause(); controller.setMediaItem(playbackItem(media, episode, line.name)); controller.prepare(); controller.play()
                }
                try {
                    withContext(Dispatchers.IO) { prefs.enqueue(PlaybackPreferences.autoNext) { true }.get(5, TimeUnit.SECONDS) }
                    select(episodes.first())
                    ready { controller.isPlaying && controller.currentPosition > 100 && heldRequests() == 1 }
                    repeat(4) {
                        withContext(Dispatchers.Main) { controller.seekTo(300L + it * 100L) }
                        delay(35)
                    }
                    assertEquals(1, heldRequests())
                    select(episodes.last())
                    ready { originalEpisode(controller.currentMediaItem) == episodes.last() && controller.isPlaying }
                    releaseSecond.countDown()
                    delay(350)
                    withContext(Dispatchers.Main) {
                        assertEquals(episodes.last(), originalEpisode(controller.currentMediaItem))
                        assertEquals(1, controller.mediaItemCount)
                    }
                    assertEquals(1, heldRequests())
                } finally {
                    releaseSecond.countDown()
                    withContext(Dispatchers.Main) { controller.pause(); controller.stop(); controller.clearMediaItems(); controller.release() }
                }
            }
        } finally {
            withContext(Dispatchers.IO) {
                prefs.enqueue(PlaybackPreferences.autoNext) { original }.get(5, TimeUnit.SECONDS)
                library.deleteSource(id); library.deleteHistory(id); selectedFile.delete()
            }
        }
    }
}
