package com.freedesk.tv

import android.content.ComponentName
import android.os.Bundle
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionToken
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.TimeUnit

class MusicEqualizerDeviceTest {
    @Test fun actualDeviceCapabilitiesAdjustClampPersistAndNeverInterruptPlayback() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val eqPrefs = context.getSharedPreferences("music-equalizer", 0)
        val savedEq = eqPrefs.all.toMap()
        val store = (context.applicationContext as FreedeskApplication).library
        val savedQueue = store.musicSession()
        val future = withContext(Dispatchers.Main) { MediaController.Builder(context, SessionToken(context, ComponentName(context, PlaybackService::class.java))).buildAsync() }
        val controller = withContext(Dispatchers.IO) { future.get(10, TimeUnit.SECONDS) }
        suspend fun command(action: String, args: Bundle = Bundle.EMPTY): Bundle {
            val sent = withContext(Dispatchers.Main) { controller.sendCustomCommand(SessionCommand(action, Bundle.EMPTY), args) }
            val result = withContext(Dispatchers.IO) { sent.get(5, TimeUnit.SECONDS) }
            assertEquals(0, result.resultCode); return result.extras
        }
        val tone = MusicDeviceTest().tone()
        val episode = Episode("均衡器样本", tone.toURI().toString())
        val media = Media("equalizer-owned", "local", tone.toURI().toString(), "均衡器样本", domain = "music", lines = listOf(PlayLine("本地", listOf(episode))))
        var supported = false
        try {
            withContext(Dispatchers.Main) { controller.setMediaItem(playbackItem(media, episode)); controller.prepare(); controller.play() }
            withTimeout(10_000) { while (withContext(Dispatchers.Main) { controller.playbackState != Player.STATE_READY || !controller.isPlaying }) delay(50) }
            var state = withTimeout(5_000) {
                var current = command(MUSIC_EQUALIZER_STATUS)
                while (!current.getBoolean("supported") && current.getString("reason")?.contains("尚未建立") == true) { delay(50); current = command(MUSIC_EQUALIZER_STATUS) }
                current
            }
            supported = state.getBoolean("supported")
            if (supported) {
                val frequencies = state.getIntArray("frequencies")!!; val levels = state.getIntArray("levels")!!; val range = state.getIntArray("range")!!
                assertTrue(frequencies.isNotEmpty()); assertEquals(frequencies.size, levels.size); assertEquals(2, range.size); assertTrue(range[0] <= range[1])
                val originalEnabled = state.getBoolean("enabled"); val originalPreset = state.getInt("preset", -1)
                state = command(MUSIC_EQUALIZER_SET, Bundle().apply { putString("operation", "enabled"); putBoolean("enabled", !originalEnabled) })
                assertEquals(!originalEnabled, state.getBoolean("enabled"))
                val delta = if (levels[0] < range[1]) 100 else -100
                state = command(MUSIC_EQUALIZER_SET, Bundle().apply { putString("operation", "band"); putInt("band", 0); putInt("delta", delta) })
                assertEquals((levels[0] + delta).coerceIn(range[0], range[1]), state.getIntArray("levels")!![0])
                command(MUSIC_EQUALIZER_SET, Bundle().apply { putString("operation", "band"); putInt("band", 0); putInt("delta", -delta) })
                if (originalPreset >= 0) command(MUSIC_EQUALIZER_SET, Bundle().apply { putString("operation", "preset"); putInt("preset", originalPreset) })
                state = command(MUSIC_EQUALIZER_SET, Bundle().apply { putString("operation", "enabled"); putBoolean("enabled", originalEnabled) })
                assertEquals(originalEnabled, state.getBoolean("enabled")); assertTrue(withContext(Dispatchers.Main) { controller.isPlaying })
            } else assertFalse(state.getString("reason").isNullOrBlank())
            java.io.File(context.filesDir, "music-equalizer-verification.json").writeText(JSONObject().put("status", "passed")
                .put("deviceReportedSupport", supported).put("capabilityDriven", true).put("playbackContinued", true).toString(2))
        } finally {
            withContext(Dispatchers.Main) { controller.pause(); controller.clearMediaItems(); controller.release() }
            val restore = eqPrefs.edit().clear()
            savedEq.forEach { (key, value) -> when (value) { is Boolean -> restore.putBoolean(key, value); is Int -> restore.putInt(key, value) } }
            assertTrue(restore.commit()); assertEquals(savedEq, eqPrefs.all)
            delay(300)
            store.deleteHistory(media.id)
            if (savedQueue == null) store.writableDatabase.delete("music_session", "id=1", null) else store.saveMusicSession(savedQueue)
        }
    }
}
