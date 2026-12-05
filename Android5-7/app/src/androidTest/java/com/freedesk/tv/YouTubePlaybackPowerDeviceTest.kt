package com.freedesk.tv

import android.content.Context
import android.content.Intent
import android.os.PowerManager
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import androidx.activity.compose.setContent
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import androidx.test.platform.app.InstrumentationRegistry
import com.freedesk.tv.youtube.NativeYouTubePlayer
import com.freedesk.tv.youtube.TvPlayback
import com.freedesk.tv.youtube.YouTubeSettings
import kotlinx.coroutines.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/** Owned media only; observes power state without waking the device or changing system settings. */
class YouTubePlaybackPowerDeviceTest {
    private fun videoView(view: View): PlayerView? = if (view is PlayerView) view
        else if (view is ViewGroup) (0 until view.childCount).firstNotNullOfOrNull { videoView(view.getChildAt(it)) } else null

    @Test fun ownedPlaybackRemainsAwakeAfterControlsHideForSeventySeconds() = runBlocking<Unit> {
        val inst = InstrumentationRegistry.getInstrumentation()
        assumeTrue(InstrumentationRegistry.getArguments().getString("youtubePowerProbe") == "true")
        val seconds = InstrumentationRegistry.getArguments().getString("ownedPlaybackSeconds")?.toLong() ?: 70L
        require(seconds in 70L..3600L)
        val context = inst.targetContext
        val storage = "youtube-owned-power-" + java.util.UUID.randomUUID()
        val settings = YouTubeSettings(context, storage).apply { saveRepeatVideo(true); saveHideSeconds(4) }
        val power = context.getSystemService(Context.POWER_SERVICE) as PowerManager
        val proof = JSONObject().put("status", "running").put("credentialsRead", false)
            .put("systemSettingsChangedByTest", false).put("fixture", "owned-loopback-video")
            .put("requestedSeconds", seconds)
        val memory = org.json.JSONArray()
        proof.put("memorySamples", memory)
        val file = File(context.filesDir, "youtube-owned-power-744.json")
        val bytes = withContext(Dispatchers.Default) { ownedVideoFixture(context, 30).readBytes() }
        val activity = inst.startActivitySync(Intent(context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)) as MainActivity
        var samples = 0
        var playingSamples = 0
        var positionChanges = 0
        var lastPosition = -1L
        val started = SystemClock.elapsedRealtime()
        try {
            OwnedMediaHttpServer { OwnedMediaHttpServer.Reply(bytes, headers = mapOf("Content-Type" to "video/mp4")) }.use { server ->
                withContext(Dispatchers.Main) { activity.setContent { androidx.tv.material3.MaterialTheme {
                    NativeYouTubePlayer(TvPlayback("${server.url}/owned.mp4", videoId = "abcdefghijk"),
                        "自有视频电源观察", playbackSettings = settings, back = {})
                } } }
                withTimeout(30_000) {
                    while (true) {
                        var ready = false
                        inst.runOnMainSync { ready = (videoView(activity.window.decorView)?.player as? ExoPlayer)?.isPlaying == true }
                        if (ready) break
                        delay(100)
                    }
                }
                val playbackStart = SystemClock.elapsedRealtime()
                var nextMemoryAt = 0L
                while (SystemClock.elapsedRealtime() - playbackStart < seconds * 1000) {
                    assertTrue("Device entered sleep during owned playback", power.isInteractive)
                    inst.runOnMainSync {
                        val view = requireNotNull(videoView(activity.window.decorView))
                        val player = view.player as ExoPlayer
                        assertTrue("Playback lost screen-on request", view.keepScreenOn)
                        assertTrue("Playback window lost visibility", activity.hasWindowFocus())
                        player.playerError?.let { throw AssertionError(it.errorCodeName) }
                        if (player.isPlaying) playingSamples++
                        if (player.currentPosition != lastPosition) positionChanges++
                        lastPosition = player.currentPosition
                    }
                    samples++
                    val elapsed = SystemClock.elapsedRealtime() - playbackStart
                    if (elapsed >= nextMemoryAt) {
                        val info = android.os.Debug.MemoryInfo()
                        android.os.Debug.getMemoryInfo(info)
                        val runtime = Runtime.getRuntime()
                        memory.put(JSONObject().put("elapsedMs", elapsed).put("pssKb", info.totalPss)
                            .put("javaBytes", runtime.totalMemory() - runtime.freeMemory())
                            .put("nativeBytes", android.os.Debug.getNativeHeapAllocatedSize())
                            .put("threads", File("/proc/self/task").list()?.size ?: -1)
                            .put("fds", File("/proc/self/fd").list()?.size ?: -1))
                        val progress = android.os.Bundle().apply {
                            putString("ownedPlaybackProgress", "$elapsed ms; $samples samples")
                        }
                        inst.sendStatus(2, progress)
                        nextMemoryAt = elapsed + 60_000
                    }
                    proof.put("samples", samples).put("playingSamples", playingSamples)
                        .put("elapsedPlaybackMs", SystemClock.elapsedRealtime() - playbackStart)
                    file.writeText(proof.toString(2))
                    delay(500)
                }
                assertTrue("Not enough moving playback samples", positionChanges >= samples * .9)
                assertTrue("Playback was stalled for too many samples", playingSamples >= samples * .9)
                proof.put("status", "passed").put("positionChanges", positionChanges)
                    .put("screenOnRequestRetained", true).put("remainedInteractive", true)
            }
        } catch (failure: Throwable) {
            proof.put("status", "failed").put("failureType", failure.javaClass.simpleName)
            throw failure
        } finally {
            inst.runOnMainSync { activity.setContent {}; activity.finish() }
            settings.awaitSnapshots()
            YouTubeSettings.clearProfile(context, storage)
            context.deleteSharedPreferences(storage)
            proof.put("ownedPreferencesCleared", true).put("elapsedMs", SystemClock.elapsedRealtime() - started)
            file.writeText(proof.toString(2))
        }
    }
}
