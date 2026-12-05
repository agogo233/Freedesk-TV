package com.freedesk.tv

import android.content.ComponentName
import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import android.graphics.Rect
import android.view.InputDevice
import android.view.MotionEvent
import android.view.KeyEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.media3.common.*
import androidx.media3.session.*
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.TimeUnit

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class PlaybackFormatInfoDeviceTest {
    private val inst get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = inst.targetContext
    @Test fun selectedTrackWinsOverEarlierSupportedTrackAndUnknownNumbersNeverBecomeFacts() {
        val unselected = Format.Builder().setSampleMimeType("audio/aac").setSampleRate(32000).setChannelCount(2).build()
        val selected = Format.Builder().setSampleMimeType("audio/raw").setSampleRate(8000).setChannelCount(1).build()
        val tracks = Tracks(listOf(Tracks.Group(TrackGroup("owned", unselected, selected), false, intArrayOf(C.FORMAT_HANDLED, C.FORMAT_HANDLED), booleanArrayOf(false, true))))
        assertEquals(selected, selectedPlaybackFormat(tracks, C.TRACK_TYPE_AUDIO))
        val adaptive = Tracks(listOf(Tracks.Group(TrackGroup("adaptive", unselected, selected), true, intArrayOf(C.FORMAT_HANDLED, C.FORMAT_HANDLED), booleanArrayOf(true, true))))
        assertNull(selectedPlaybackFormat(adaptive, C.TRACK_TYPE_AUDIO))
        assertNull(selectedPlaybackFormat(Tracks(listOf(Tracks.Group(TrackGroup("owned", unselected), false, intArrayOf(C.FORMAT_HANDLED), booleanArrayOf(false)))), C.TRACK_TYPE_AUDIO))
        val unknown = Format.Builder().build()
        val descriptions = declaredAudioInfo(unknown) + declaredVideoInfo(unknown)
        assertFalse(descriptions.contains("-1")); assertTrue(descriptions.contains("采样率未知")); assertTrue(descriptions.contains("码率未知"))
        val stale = Bundle().apply { putString("nativeMediaId", "old"); putBoolean("audioInputKnown", true); putInt("audioInputSampleRate", 44100); putBoolean("audioOutputKnown", true); putInt("audioOutputSampleRate", 48000) }
        assertFalse(measuredAudioInfo(stale, "new").joinToString().contains("48000"))
        assertFalse(measuredAudioInfo(stale, "new").joinToString().contains("44100"))
        File(context.filesDir, "playback-format-contract.json").writeText(JSONObject().put("status", "passed")
            .put("selectedTrackRequired", true).put("adaptiveSelectionNotReducedToFirstDeclaration", true).put("unknownNumericFieldsNotExposedAsMinusOne", true).put("foreignMediaSnapshotHidden", true).toString(2))
    }
    private fun wav(name: String, rate: Int, channels: Int): File {
        val samples = rate * 30 * channels
        val data = ByteBuffer.allocate(44 + samples * 2).order(ByteOrder.LITTLE_ENDIAN)
        data.put("RIFF".toByteArray()).putInt(36 + samples * 2).put("WAVEfmt ".toByteArray()).putInt(16)
            .putShort(1).putShort(channels.toShort()).putInt(rate).putInt(rate * channels * 2).putShort((channels * 2).toShort()).putShort(16)
            .put("data".toByteArray()).putInt(samples * 2)
        repeat(samples) { data.putShort((kotlin.math.sin(it / channels * 2 * Math.PI * 440 / rate) * 200).toInt().toShort()) }
        return File(context.filesDir, name).apply { writeBytes(data.array()) }
    }
    @Test fun realAudioTrackConfigurationsFollowFormatSwitchStopAndInfoRemoteReturn() = verifyAudioAndPanel(false)
    @Test fun infoAt540dpAndDoubleTextSupportsRemoteReadingAndRealTouchScroll() = verifyAudioAndPanel(true)
    private fun verifyAudioAndPanel(largeText: Boolean) = runBlocking<Unit> {
        val app = context.applicationContext as FreedeskApplication; val savedQueue = app.library.musicSession()
        val pending = withContext(Dispatchers.Main) { MediaController.Builder(context, SessionToken(context, ComponentName(context, PlaybackService::class.java))).buildAsync() }
        val player = withContext(Dispatchers.IO) { pending.get(10, TimeUnit.SECONDS) }
        val originalTrackParameters = withContext(Dispatchers.Main) { player.trackSelectionParameters }
        val originalPlaybackParameters = withContext(Dispatchers.Main) { player.playbackParameters }
        val files = listOf(wav("owned-format-mono.wav", 8000, 1), wav("owned-format-stereo.wav", 16000, 2))
        val snapshots = JSONArray(); var activity: MainActivity? = null
        val proofName = if (largeText) "playback-format-viewport" else "playback-format-info"
        val density = if (largeText) context.resources.displayMetrics.heightPixels / 540f else context.resources.displayMetrics.density
        val scale = if (largeText) 2f else context.resources.configuration.fontScale
        suspend fun stats(): Bundle {
            val sent = withContext(Dispatchers.Main) { player.sendCustomCommand(SessionCommand(PLAYBACK_DIAGNOSTICS, Bundle.EMPTY), Bundle.EMPTY) }
            val result = withContext(Dispatchers.IO) { sent.get(5, TimeUnit.SECONDS) }; assertEquals(0, result.resultCode); return result.extras
        }
        fun nodes(): List<AccessibilityNodeInfo> {
            inst.uiAutomation.clearCache(); val result = mutableListOf<AccessibilityNodeInfo>()
            fun read(node: AccessibilityNodeInfo?) { if (node == null) return; result += node; repeat(node.childCount) { read(node.getChild(it)) } }
            read(inst.uiAutomation.rootInActiveWindow); return result
        }
        fun label(node: AccessibilityNodeInfo): String = node.contentDescription?.toString() ?: node.text?.toString() ?: buildString { repeat(node.childCount) { node.getChild(it)?.let { append(label(it)) } } }
        suspend fun focus(text: String) {
            try { withTimeout(5000) { while (nodes().firstOrNull { it.isFocused }?.let(::label) != text) delay(50) } }
            catch (e: TimeoutCancellationException) { throw AssertionError("Expected focus=$text; actual=${nodes().firstOrNull { it.isFocused }?.let(::label)}; visible=${nodes().filter { it.isVisibleToUser }.mapNotNull { it.text }}", e) }
        }
        suspend fun click(text: String) {
            var forward = true
            withTimeout(8000) { while (true) {
                var node = nodes().firstOrNull { it.text?.toString() == text && it.isVisibleToUser }; while (node != null && !node.isClickable) node = node.parent
                if (node?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true) break
                if (nodes().firstOrNull { it.isScrollable }?.performAction(if (forward) AccessibilityNodeInfo.ACTION_SCROLL_FORWARD else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD) != true) forward = !forward
                delay(50)
            } }; delay(200)
        }
        suspend fun key(code: Int) { inst.sendKeyDownUpSync(code); delay(200) }
        val ids = mutableListOf<String>()
        try {
            stats()
            inst.setInTouchMode(false)
            activity = inst.startActivitySync(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
            withContext(Dispatchers.Main) { activity!!.setContent { androidx.tv.material3.MaterialTheme {
                CompositionLocalProvider(LocalDensity provides Density(density, scale)) { PlaybackScreen(player, {}, 0, {}, {}) }
            } } }
            for (index in 0..2) {
                val file = files[if (index == 0) 0 else 1]; val id = "owned-format-$index"; ids += id
                val episode = Episode("自有音频", file.toURI().toString())
                val media = Media(id, "local", episode.url, "自有格式$index", domain = "music", lines = listOf(PlayLine("本地", listOf(episode))))
                val expectedRate = if (index == 0) 8000 else 16000
                val expectedChannels = if (index == 0) 1 else 2
                withContext(Dispatchers.Main) { player.setPlaybackSpeed(1f); player.setMediaItem(playbackItem(media, episode, "本地", id)); player.prepare(); player.play() }
                var observed = Bundle()
                withTimeout(10_000) { while (true) {
                    observed = stats()
                    if (observed.getString("nativeMediaId") == id && observed.getBoolean("audioInputKnown") && observed.getBoolean("audioOutputKnown") && observed.getInt("audioOutputSampleRate") == expectedRate && observed.getInt("audioOutputChannels") == expectedChannels && withContext(Dispatchers.Main) { player.isPlaying && player.currentPosition > 100 }) break
                    withContext(Dispatchers.Main) { player.playerError }?.let { throw it }; delay(30)
                } }
                assertEquals(if (index == 0) 8000 else 16000, observed.getInt("audioInputSampleRate"))
                assertEquals(if (index == 0) 1 else 2, observed.getInt("audioInputChannels"))
                assertEquals(expectedRate, observed.getInt("audioOutputSampleRate")); assertEquals(expectedChannels, observed.getInt("audioOutputChannels"))
                assertEquals(C.ENCODING_PCM_16BIT, observed.getInt("audioOutputEncoding"))
                snapshots.put(JSONObject().put("mediaId", id).put("inputRate", observed.getInt("audioInputSampleRate")).put("inputChannels", observed.getInt("audioInputChannels"))
                    .put("outputConfiguredRate", observed.getInt("audioOutputSampleRate")).put("outputConfiguredChannels", observed.getInt("audioOutputChannels"))
                    .put("outputEncoding", observed.getInt("audioOutputEncoding")).put("offload", observed.getBoolean("audioOutputOffload"))
                    .put("audioTrackInitializations", observed.getInt("audioTrackInitializations")).put("audioTrackReleases", observed.getInt("audioTrackReleases")))
                if (index == 0) {
                    click("更多"); click("播放信息"); focus("播放信息内容")
                    assertAutumnPlayerFocusEdges(nodes().single { it.isFocused && label(it) == "播放信息内容" })
                }
            }
            if (!largeText) withTimeout(5000) { while (nodes().none { it.text?.toString()?.contains("解码输入 · audio/raw · 16000 Hz · 2 声道") == true }) delay(50) }
            inst.uiAutomation.takeScreenshot()?.let { image -> File(context.filesDir, "$proofName.png").outputStream().use { image.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }; image.recycle() }
            if (largeText) {
                // Read every informational row using physical direction keys before leaving the panel.
                val seen = mutableSetOf<String>()
                repeat(40) {
                    nodes().filter { it.isVisibleToUser }.mapNotNullTo(seen) { it.text?.toString() }
                    if (nodes().firstOrNull { it.isFocused }?.let(::label) != "返回") key(KeyEvent.KEYCODE_DPAD_DOWN)
                }
                focus("返回")
                listOf("状态 ·", "所选视频轨道声明", "所选音轨声明", "解码输入 ·", "最近初始化的播放器输出配置", "来源解析 ·", "进入播放项至视频首帧 ·", "媒体加载 ·", "字幕轨道 ·", "缓冲 ·", "丢帧 ·", "可跳转 ·", "地址 ·").forEach { prefix ->
                    assertTrue("Unreadable row: $prefix / $seen", seen.any { it.startsWith(prefix) })
                }
                val root = Rect().also { inst.uiAutomation.rootInActiveWindow.getBoundsInScreen(it) }
                var button = nodes().first { it.text?.toString() == "返回" && it.isVisibleToUser }
                while (!button.isClickable) button = button.parent!!
                assertTrue(root.contains(Rect().also { button.getBoundsInScreen(it) }))
                assertTrue(root.height() / density <= 540.5f)
                inst.uiAutomation.takeScreenshot()?.let { image -> File(context.filesDir, "$proofName-bottom.png").outputStream().use { image.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }; image.recycle() }
                // Real touchscreen drags back to the beginning, then forwards to the final action.
                fun pointer(action: Int, down: Long, x: Float, y: Float) {
                    val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, x, y, 0).apply { source = InputDevice.SOURCE_TOUCHSCREEN }
                    try { assertTrue(inst.uiAutomation.injectInputEvent(event, true)) } finally { event.recycle() }
                }
                suspend fun swipe(up: Boolean) {
                    val down = SystemClock.uptimeMillis(); val x = root.exactCenterX()
                    val from = root.top + root.height() * if (up) 0.8f else 0.2f
                    val to = root.top + root.height() * if (up) 0.2f else 0.8f
                    pointer(MotionEvent.ACTION_DOWN, down, x, from)
                    repeat(12) { step -> delay(20); pointer(MotionEvent.ACTION_MOVE, down, x, from + (to - from) * (step + 1) / 12) }
                    pointer(MotionEvent.ACTION_UP, down, x, to); delay(300)
                }
                inst.setInTouchMode(true)
                withTimeout(15_000) { while (nodes().none { it.text?.toString() == "播放信息" && it.isVisibleToUser }) swipe(false) }
                withTimeout(15_000) { while (nodes().none { it.text?.toString() == "返回" && it.isVisibleToUser }) swipe(true) }
                var touchButton = nodes().first { it.text?.toString() == "返回" && it.isVisibleToUser }
                while (!touchButton.isClickable) touchButton = touchButton.parent!!
                val bounds = Rect().also { touchButton.getBoundsInScreen(it) }; assertTrue(root.contains(bounds))
                val down = SystemClock.uptimeMillis(); pointer(MotionEvent.ACTION_DOWN, down, bounds.exactCenterX(), bounds.exactCenterY()); delay(60)
                pointer(MotionEvent.ACTION_UP, down, bounds.exactCenterX(), bounds.exactCenterY())
                withTimeout(5000) { while (nodes().any { it.contentDescription?.toString() == "播放信息内容" }) delay(50) }
                inst.setInTouchMode(false); click("播放信息"); focus("播放信息内容")
            }
            key(KeyEvent.KEYCODE_DPAD_RIGHT); focus("返回")
            key(KeyEvent.KEYCODE_DPAD_UP); focus("播放信息内容")
            key(KeyEvent.KEYCODE_DPAD_RIGHT); focus("返回"); key(KeyEvent.KEYCODE_DPAD_CENTER); focus("播放信息")
            withContext(Dispatchers.Main) { player.trackSelectionParameters = player.trackSelectionParameters.buildUpon().setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, true).build() }
            withTimeout(5000) { while (withContext(Dispatchers.Main) { player.currentTracks.groups.any { it.type == C.TRACK_TYPE_AUDIO && it.isSelected } }) delay(30) }
            assertFalse(stats().getBoolean("audioInputKnown")); assertFalse(stats().getBoolean("audioOutputKnown"))
            withContext(Dispatchers.Main) {
                player.trackSelectionParameters = originalTrackParameters
                player.seekTo(0); player.prepare(); player.play()
            }
            withTimeout(10_000) { while (!stats().getBoolean("audioInputKnown") || !stats().getBoolean("audioOutputKnown")) delay(30) }
            withContext(Dispatchers.Main) { player.stop() }
            withTimeout(5000) { while (stats().getBoolean("audioOutputKnown") || stats().getBoolean("audioInputKnown")) delay(30) }
            File(context.filesDir, "$proofName.json").writeText(JSONObject().put("status", "passed").put("observations", snapshots)
                .put("differentAndSameFormatSwitches", true).put("sameFormatAudioTrackReuseObserved", snapshots.getJSONObject(2).getInt("audioTrackInitializations") == snapshots.getJSONObject(1).getInt("audioTrackInitializations"))
                .put("disabledAudioHidesPreviousConfigurationAndReenableRecovers", true).put("stopHidesPreviousConfiguration", true)
                .put("remoteReadReturnAndFocusRestore", true).put("largeTextViewport", largeText).put("logicalHeightDp", if (largeText) 540 else 0).put("fontScale", scale).put("realTouchScrollAndReturnVerified", largeText).put("physicalDeviceOutputRateMeasured", false).put("thirdPartyCodeExecuted", false).toString(2))
        } catch (failure: Throwable) {
            inst.uiAutomation.takeScreenshot()?.let { image -> File(context.filesDir, "$proofName-failure.png").outputStream().use { image.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }; image.recycle() }
            File(context.filesDir, "$proofName-failure.json").writeText(JSONObject().put("error", failure.message).put("snapshot", JSONObject().apply {
                val value = stats(); value.keySet().filter { it.startsWith("audio") || it == "nativeMediaId" }.forEach { put(it, value.get(it)) }
            }).toString(2)); throw failure
        } finally {
            withContext(Dispatchers.Main) { activity?.setContent { } }
            inst.waitForIdleSync()
            withContext(Dispatchers.Main) { player.pause(); player.stop(); player.trackSelectionParameters = originalTrackParameters; player.playbackParameters = originalPlaybackParameters; player.clearMediaItems(); player.release(); activity?.finish() }
            delay(300); ids.forEach { app.library.deleteHistory(it) }; files.forEach { it.delete() }
            if (savedQueue == null) app.library.writableDatabase.delete("music_session", "id=1", null) else app.library.saveMusicSession(savedQueue)
        }
    }
}

