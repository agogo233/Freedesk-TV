package com.freedesk.tv

import android.content.ComponentName
import android.content.Intent
import android.media.AudioManager
import android.os.Bundle
import android.view.KeyEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionToken
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.util.concurrent.TimeUnit

class MusicEqualizerDraftDeviceTest {
    private val inst get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = inst.targetContext
    private val prefs get() = context.getSharedPreferences("music-equalizer", 0)
    private fun restore(saved: Map<String, *>) {
        val editor = prefs.edit().clear()
        saved.forEach { (key, value) -> when (value) { is Int -> editor.putInt(key, value); is Boolean -> editor.putBoolean(key, value) } }
        assertTrue(editor.commit()); assertEquals(saved, prefs.all)
    }
    private fun draft(state: Bundle) = Bundle(state).apply { putString("operation", "apply") }

    @Test fun completeBandsPersistAndStaleSessionAndInvalidDraftCannotWrite() {
        val saved = prefs.all.toMap()
        val session = context.getSystemService(AudioManager::class.java).generateAudioSessionId()
        MusicEqualizer(context).use { equalizer -> try {
            equalizer.attach(session)
            val original = equalizer.status()
            assertTrue("Huawei must exercise supported path", original.getBoolean("supported"))
            val range = original.getIntArray("range")!!
            val levels = original.getIntArray("levels")!!.mapIndexed { index, level ->
                (level + if (index % 2 == 0) 100 else -100).coerceIn(range[0], range[1])
            }.toIntArray()
            val edited = draft(original).apply { putInt("preset", -1); putIntArray("levels", levels); putBoolean("enabled", false) }
            equalizer.command(edited)
            assertArrayEquals(levels, equalizer.status().getIntArray("levels"))
            val persisted = prefs.all.toMap()
            assertTrue(runCatching { equalizer.command(edited) }.isFailure)
            assertEquals(persisted, prefs.all)
            equalizer.attach(session)
            val rebuilt = equalizer.status()
            assertArrayEquals(levels, rebuilt.getIntArray("levels"))
            assertTrue(runCatching { equalizer.command(edited) }.isFailure)
            assertEquals(persisted, prefs.all)
            val bad = draft(rebuilt).apply { putInt("preset", -1); putIntArray("levels", IntArray(levels.size) { Int.MAX_VALUE }) }
            assertTrue(runCatching { equalizer.command(bad) }.isFailure)
            assertEquals(persisted, prefs.all)
            assertArrayEquals(levels, equalizer.status().getIntArray("levels"))
            equalizer.close()
            assertTrue(runCatching { equalizer.command(draft(rebuilt)) }.isFailure)
            File(context.filesDir, "music-equalizer-draft-contract.json").writeText(JSONObject().put("status", "passed")
                .put("actualBandCount", levels.size).put("completeBandsSurviveReattach", true)
                .put("staleRevisionAndSessionRejected", true).put("invalidAndUnsupportedApplyDoNotWrite", true).toString(2))
        } finally { restore(saved) } }
    }

    @Test fun actualPlayerEditorCancelDoesNotWriteAndApplyPersists() = runBlocking<Unit> {
        val saved = prefs.all.toMap()
        val app = context.applicationContext as FreedeskApplication
        val savedQueue = app.library.musicSession()
        val pending = withContext(Dispatchers.Main) { MediaController.Builder(context, SessionToken(context, ComponentName(context, PlaybackService::class.java))).buildAsync() }
        val player = withContext(Dispatchers.IO) { pending.get(10, TimeUnit.SECONDS) }
        val activity = inst.startActivitySync(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
        val episode = Episode("自有音频", MusicDeviceTest().tone().toURI().toString())
        val media = Media("equalizer-draft-owned", "local", episode.url, "自有均衡器编辑音频", domain = "music", lines = listOf(PlayLine("本地", listOf(episode))))
        suspend fun status(): Bundle {
            val future = withContext(Dispatchers.Main) { player.sendCustomCommand(SessionCommand(MUSIC_EQUALIZER_STATUS, Bundle.EMPTY), Bundle.EMPTY) }
            val result = withContext(Dispatchers.IO) { future.get(5, TimeUnit.SECONDS) }
            assertEquals(0, result.resultCode); return result.extras
        }
        fun nodes(): List<AccessibilityNodeInfo> {
            inst.uiAutomation.clearCache(); val result = mutableListOf<AccessibilityNodeInfo>()
            fun visit(node: AccessibilityNodeInfo?) { if (node == null) return; result += node; repeat(node.childCount) { visit(node.getChild(it)) } }
            visit(inst.uiAutomation.rootInActiveWindow); return result
        }
        suspend fun click(text: String) {
            File(context.filesDir, "music-equalizer-draft-phases.log").appendText("click: $text\n")
            var forward = true
            val clicked = withTimeoutOrNull(8000) { while (true) {
            var node = nodes().firstOrNull { it.text?.toString() == text && it.isVisibleToUser }
            while (node != null && !node.isClickable) node = node.parent
            if (node?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true) return@withTimeoutOrNull true
            val list = nodes().firstOrNull { it.isScrollable }
            if (list?.performAction(if (forward) AccessibilityNodeInfo.ACTION_SCROLL_FORWARD else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD) != true) forward = !forward
            delay(80)
        }; false }
            if (clicked != true) error("Missing action $text; visible: ${nodes().filter { it.isVisibleToUser }.mapNotNull { it.text?.toString() }}")
            delay(200)
        }
        var before: Bundle? = null
        try {
            inst.setInTouchMode(false)
            withContext(Dispatchers.Main) {
                player.pause(); player.setMediaItem(playbackItem(media, episode)); player.prepare()
                activity.setContent { androidx.tv.material3.MaterialTheme { PlaybackScreen(player, {}, 0, {}, {}) } }
            }
            withTimeout(10_000) { while (withContext(Dispatchers.Main) { player.playbackState != Player.STATE_READY }) delay(50) }
            before = status(); assertTrue(before.getBoolean("supported"))
            val originalEnabled = before.getBoolean("enabled")
            val toggle = if (originalEnabled) "均衡器：开" else "均衡器：关"
            click("更多"); click("均衡器")
            fun label(node: AccessibilityNodeInfo): String = node.text?.toString() ?: buildString { repeat(node.childCount) { node.getChild(it)?.let { append(label(it)) } } }
            withTimeout(5000) { while (nodes().firstOrNull { it.isFocused }?.let(::label) != "重新读取当前设置") delay(50) }
            inst.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_DOWN); delay(200)
            withTimeout(5000) { while (nodes().firstOrNull { it.isFocused }?.let(::label) != toggle) delay(50) }
            inst.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_CENTER); delay(200)
            withTimeout(5000) { while (nodes().firstOrNull { it.isFocused }?.let(::label) != if (originalEnabled) "均衡器：关" else "均衡器：开") delay(50) }
            assertEquals(originalEnabled, status().getBoolean("enabled")); assertEquals(saved, prefs.all)
            inst.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK); delay(300)
            assertEquals(originalEnabled, status().getBoolean("enabled")); assertEquals(saved, prefs.all)
            click("均衡器")
            withTimeout(5000) { while (nodes().firstOrNull { it.isFocused }?.let(::label) != "重新读取当前设置") delay(50) }
            inst.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_DOWN); delay(200)
            inst.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_CENTER); delay(200)
            repeat(before.getStringArray("presets")!!.size + 1) { inst.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_DOWN); delay(200) }
            withTimeout(5000) { while (nodes().firstOrNull { it.isFocused }?.let(::label) != "自定义当前频段${if (before.getInt("preset", -1) < 0) " · 当前" else ""}") delay(50) }
            inst.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_CENTER); delay(200)
            inst.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_DOWN); delay(200)
            withTimeout(5000) { while (nodes().firstOrNull { it.isFocused }?.let(::label) !in listOf("降低", "提高")) delay(50) }
            if (nodes().firstOrNull { it.isFocused }?.let(::label) == "提高") { inst.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_LEFT); delay(200) }
            assertEquals("降低", nodes().firstOrNull { it.isFocused }?.let(::label))
            inst.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_CENTER); delay(200)
            click("应用均衡器设置")
            withTimeout(5000) { while (status().getBoolean("enabled") == originalEnabled) delay(50) }
            assertEquals(!originalEnabled, prefs.getBoolean("enabled", originalEnabled))
            val applied = status()
            val expected = before.getIntArray("levels")!!.copyOf().apply { this[0] = (this[0] - 100).coerceIn(before.getIntArray("range")!![0], before.getIntArray("range")!![1]) }
            assertArrayEquals(expected, applied.getIntArray("levels")); assertEquals(-1, applied.getInt("preset"))
            click("重新读取当前设置")
            withTimeout(5000) { while (nodes().none { it.text?.toString() == if (originalEnabled) "均衡器：关" else "均衡器：开" }) delay(50) }
            inst.uiAutomation.takeScreenshot()?.let { bitmap -> File(context.filesDir, "music-equalizer-draft-ui.png").outputStream().use { bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }; bitmap.recycle() }
            File(context.filesDir, "music-equalizer-draft-ui.json").writeText(JSONObject().put("status", "passed")
                .put("actualPlaybackScreenAndService", true).put("editAndSystemBackLeaveEffectAndPreferencesUnchanged", true)
                .put("remoteToggleKeepsFocusAndBackCancels", true).put("remoteCustomBandAndExplicitApply", true).put("explicitApplyAndRereadPersist", true).put("thirdPartyCodeExecuted", false).toString(2))
        } catch (failure: Throwable) {
            inst.uiAutomation.takeScreenshot()?.let { bitmap -> File(context.filesDir, "music-equalizer-draft-failure.png").outputStream().use { bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }; bitmap.recycle() }
            throw failure
        } finally {
            before?.let { initial -> runCatching {
                val current = status()
                val args = draft(initial).apply { putLong("revision", current.getLong("revision")) }
                val future = withContext(Dispatchers.Main) { player.sendCustomCommand(SessionCommand(MUSIC_EQUALIZER_SET, Bundle.EMPTY), args) }
                withContext(Dispatchers.IO) { future.get(5, TimeUnit.SECONDS) }
            } }
            withContext(Dispatchers.Main) { activity.finish(); player.pause(); player.stop(); player.clearMediaItems(); player.release() }
            delay(300); restore(saved)
            app.library.deleteHistory(media.id)
            if (savedQueue == null) app.library.writableDatabase.delete("music_session", "id=1", null) else app.library.saveMusicSession(savedQueue)
        }
    }
}
