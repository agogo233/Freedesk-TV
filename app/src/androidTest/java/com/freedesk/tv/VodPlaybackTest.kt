package com.freedesk.tv

import android.content.ComponentName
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
import java.util.concurrent.TimeUnit

@RunWith(AndroidJUnit4::class)
class VodPlaybackTest {
    @Test fun naturalNextCanBeDisabledAndStopsAtFinalEpisode() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val preferences = context.getSharedPreferences("playback", android.content.Context.MODE_PRIVATE)
        val original = preferences.getBoolean("autoNext", true)
        val options = PlaybackPreferences(context)
        val file = ownedVideoFixture(context, 12)
        val episodes = (1..3).map { Episode("测试第${it}集", file.toURI().toString()) }
        val line = PlayLine("本地验证", episodes)
        val media = Media("vod-next-fixture", "test", "original-tone", "自动下一集验证", lines = listOf(line))
        val future = withContext(Dispatchers.Main) { MediaController.Builder(context, SessionToken(context, ComponentName(context, PlaybackService::class.java))).buildAsync() }
        val controller = withContext(Dispatchers.IO) { future.get(10, TimeUnit.SECONDS) }
        suspend fun waitFor(check: () -> Boolean) = withTimeout(10_000) { while (!withContext(Dispatchers.Main) { check() }) delay(50) }
        fun episode() = controller.currentMediaItem?.mediaMetadata?.extras?.getString("episode")
        try {
            options.enqueue(PlaybackPreferences.autoNext) { true }.get(5, TimeUnit.SECONDS)
            withContext(Dispatchers.Main) { controller.pause(); controller.setMediaItem(playbackItem(media, episodes[0], line.name)); controller.prepare() }
            waitFor { controller.playbackState == Player.STATE_READY && controller.duration > 1000 }
            withContext(Dispatchers.Main) { controller.seekTo(controller.duration - 150); controller.play() }
            waitFor { episode() == episodes[1].name && controller.isPlaying && controller.currentPosition > 100 }
            waitFor { controller.mediaItemCount == 2 && controller.currentMediaItemIndex == 0 }
            withContext(Dispatchers.Main) { assertEquals(episodes[2].name, controller.getMediaItemAt(1).mediaMetadata.extras!!.getString("episode")); controller.pause() }
            options.enqueue(PlaybackPreferences.autoNext) { false }.get(5, TimeUnit.SECONDS)
            waitFor { controller.mediaItemCount == 1 && !controller.playWhenReady && episode() == episodes[1].name }
            options.enqueue(PlaybackPreferences.autoNext) { true }.get(5, TimeUnit.SECONDS)
            waitFor { controller.mediaItemCount == 2 && !controller.playWhenReady && episode() == episodes[1].name }
            options.enqueue(PlaybackPreferences.autoNext) { false }.get(5, TimeUnit.SECONDS)
            waitFor { controller.mediaItemCount == 1 && !controller.playWhenReady }
            withContext(Dispatchers.Main) { controller.seekTo(controller.duration - 150); controller.play() }
            waitFor { controller.playbackState == Player.STATE_ENDED }
            withContext(Dispatchers.Main) { assertEquals(episodes[1].name, episode()); assertEquals(1, controller.mediaItemCount) }
            options.enqueue(PlaybackPreferences.autoNext) { true }.get(5, TimeUnit.SECONDS)
            withContext(Dispatchers.Main) { controller.setMediaItem(playbackItem(media, episodes.last(), line.name)); controller.prepare(); controller.play() }
            waitFor { controller.isPlaying && controller.duration > 1000 }
            withContext(Dispatchers.Main) { controller.seekTo(controller.duration - 150) }
            waitFor { controller.playbackState == Player.STATE_ENDED }
            withContext(Dispatchers.Main) { assertEquals(episodes.last().name, episode()); assertEquals(1, controller.mediaItemCount) }
            File(context.filesDir, "vod-next-verification.json").writeText(org.json.JSONObject().put("naturalNext", true)
                .put("queueBound", 2).put("disabledStopsCurrent", true).put("finalEpisodeStops", true)
                .put("pausedQueueFollowsCommittedSetting", true).put("media", "owned local MP4").toString(2))
        } finally {
            withContext(Dispatchers.Main) { controller.pause(); controller.stop(); controller.clearMediaItems(); controller.release() }
            preferences.edit().putBoolean("autoNext", original).commit()
            delay(300)
            withContext(Dispatchers.IO) { (context.applicationContext as FreedeskApplication).library.deleteHistory(media.id) }
            file.delete()
        }
    }
}
