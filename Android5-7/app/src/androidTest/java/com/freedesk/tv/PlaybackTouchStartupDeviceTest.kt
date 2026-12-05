package com.freedesk.tv

import android.content.ComponentName
import android.content.Intent
import android.graphics.Rect
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.compose.runtime.mutableIntStateOf
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class PlaybackTouchStartupDeviceTest {
    @Test fun localSrtAndAssRemoveMarkupOnAndroid() {
        val srt = "1\n00:00:01,000 --> 00:00:04,000\n{\\b1}<i>自有字幕</i>\\N第二行\n"
        val ass = "[Script Info]\n[Events]\nFormat: Start, End, Text\n" +
            "Dialogue: 0:00:01.00,0:00:04.00,{\\b1}<i>自有字幕</i>\\N第二行\n"
        for ((name, text) in listOf("owned.srt" to srt, "owned.ass" to ass)) {
            val file = SubtitleFile.parse(name, text.toByteArray())
            assertNull(file.active(999, 0))
            assertEquals("自有字幕 第二行", file.active(1000, 0)?.text)
            assertNull(file.active(4000, 0))
        }
    }

    @Test fun selectedEpisodeStartsBeforeSlowNextAndTabletGesturesOperateRealPlayback() = runBlocking<Unit> {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val progressCount = if (InstrumentationRegistry.getArguments().getString("ownedPlaybackProgressProbe") == "true") {
            check(context.packageName == "com.freedesk.tv.performance748")
            Class.forName("com.freedesk.tv.PlaybackProgressProbe").getField("samples").get(null) as AtomicInteger
        } else null
        val app = context.applicationContext as FreedeskApplication
        val audio = ByteBuffer.allocate(44 + 20 * 8000 * 2).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray()); putInt(capacity() - 8); put("WAVEfmt ".toByteArray()); putInt(16)
            putShort(1); putShort(1); putInt(8000); putInt(16000); putShort(2); putShort(16)
            put("data".toByteArray()); putInt(capacity() - 44)
        }.array()
        val server = ServerSocket(0, 10, InetAddress.getByName("127.0.0.1"))
        val gate = CountDownLatch(1)
        val nextStarted = AtomicBoolean(); val nextCompleted = AtomicBoolean()
        val accept = kotlin.concurrent.thread(isDaemon = true) {
            while (!server.isClosed) try {
                val socket = server.accept()
                kotlin.concurrent.thread(isDaemon = true) { socket.use {
                    runCatching {
                        val reader = socket.getInputStream().bufferedReader()
                        val target = reader.readLine().split(' ')[1]
                        val headers = mutableListOf<String>()
                        while (true) { val line = reader.readLine() ?: break; if (line.isEmpty()) break; headers += line }
                        val api = target.startsWith("/api")
                        if (api && target.contains("play=second")) {
                            nextStarted.set(true); check(gate.await(12, TimeUnit.SECONDS)); nextCompleted.set(true)
                        }
                        val bytes = if (api) JSONObject().put("parse", 0).put("mime", "audio/wav")
                            .put("url", "http://127.0.0.1:${server.localPort}/audio").toString().toByteArray() else audio
                        val start = if (api) 0 else headers.firstOrNull { it.startsWith("Range:", true) }
                            ?.substringAfter("bytes=")?.substringBefore('-')?.toIntOrNull()?.coerceIn(0, bytes.lastIndex) ?: 0
                        socket.getOutputStream().apply {
                            write(("HTTP/1.1 ${if (start > 0) "206 Partial Content" else "200 OK"}\r\nContent-Type: ${if (api) "application/json" else "audio/wav"}\r\n" +
                                "Content-Length: ${bytes.size - start}\r\nAccept-Ranges: bytes\r\n" +
                                (if (start > 0) "Content-Range: bytes $start-${bytes.lastIndex}/${bytes.size}\r\n" else "") +
                                "Connection: close\r\n\r\n").toByteArray())
                            write(bytes, start, bytes.size - start); flush()
                        }
                    }
                } }
            } catch (_: Exception) { }
        }
        val source = Source("owned-startup-speed", "自有起播测量", "http://127.0.0.1:${server.localPort}/api", 4)
        app.library.saveSources(listOf(source))
        val episodes = listOf(Episode("当前集", "first"), Episode("下一集", "second"))
        val media = Media("owned-touch-startup", source.id, "owned", "触摸和起播验证", lines = listOf(PlayLine("自有", episodes)))
        val prefs = context.getSharedPreferences("playback", 0); val oldNext = prefs.getBoolean("autoNext", true)
        val previousStep = if (prefs.contains("seekStepSeconds")) prefs.getInt("seekStepSeconds", 10) else null
        val previousHide = if (prefs.contains("controlsHideSeconds")) prefs.getInt("controlsHideSeconds", 5) else null
        prefs.edit().putBoolean("autoNext", true).putInt("seekStepSeconds", 10).apply {
            if (progressCount != null) putInt("controlsHideSeconds", 0)
        }.commit()
        val subtitles = context.getSharedPreferences("subtitle", 0)
        val subtitleId = subtitleKey(media.id, episodes[0].name)
        val previousSubtitle = subtitles.getString(subtitleId, null)
        val subtitleRevision = mutableIntStateOf(0)
        val fixtureSubtitle = File(context.filesDir, "owned-ui-progress-caption.srt")
        val future = withContext(Dispatchers.Main) { MediaController.Builder(context, SessionToken(context, ComponentName(context, PlaybackService::class.java))).buildAsync() }
        val player = withContext(Dispatchers.IO) { future.get(10, TimeUnit.SECONDS) }
        var activity: MainActivity? = null
        var captionCueStartMs: Long? = null
        suspend fun waitFor(check: () -> Boolean) = withTimeout(5000) { while (!withContext(Dispatchers.Main) { check() }) delay(40) }
        fun node(label: String): AccessibilityNodeInfo? {
            instrumentation.uiAutomation.clearCache()
            fun find(value: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
                if (value == null) return null
                if (value.text?.toString() == label || value.contentDescription?.toString() == label) return value
                repeat(value.childCount) { find(value.getChild(it))?.let { result -> return result } }
                return null
            }
            return find(instrumentation.uiAutomation.rootInActiveWindow)
        }
        fun bounds(label: String): Rect = Rect().also { requireNotNull(node(label)) { "Missing own UI control: $label" }.getBoundsInScreen(it) }
        fun event(action: Int, x: Float, y: Float, down: Long) {
            val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, x, y, 0).apply { this.source = InputDevice.SOURCE_TOUCHSCREEN }
            try { assertTrue(instrumentation.uiAutomation.injectInputEvent(event, true)) } finally { event.recycle() }
        }
        fun tap(x: Float, y: Float) { val down = SystemClock.uptimeMillis(); event(MotionEvent.ACTION_DOWN, x, y, down); event(MotionEvent.ACTION_UP, x, y, down) }
        fun tap(label: String) { val r = bounds(label); tap(r.exactCenterX(), r.exactCenterY()) }
        var phase = "起播"
        try {
            withContext(Dispatchers.Main) { player.pause(); player.stop(); player.clearMediaItems() }
            activity = instrumentation.startActivitySync(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
            var exited = false
            withContext(Dispatchers.Main) { activity!!.setContent { androidx.tv.material3.MaterialTheme {
                PlaybackScreen(player, {}, 0, { exited = true }, {}, subtitleRevision = subtitleRevision.intValue)
            } } }
            instrumentation.waitForIdleSync()
            phase = "在可跳转媒体准备前显示快进和快退"
            waitFor { !player.isCurrentMediaItemSeekable && node("快进10秒") != null && node("正在读取时长…") != null }
            phase = "起播"
            val start = SystemClock.elapsedRealtime()
            withContext(Dispatchers.Main) { player.pause(); player.setMediaItem(playbackItem(media, episodes[0], "自有")); player.prepare(); player.play() }
            withTimeout(4000) { waitFor { player.isPlaying && player.currentPosition > 100 } }
            val readyMs = SystemClock.elapsedRealtime() - start
            waitFor { nextStarted.get() }
            assertFalse("Current playback must not wait for the next parser", nextCompleted.get())
            File(context.filesDir, "playback-startup-stage.json").writeText(JSONObject().put("status", "startup-passed")
                .put("ownedLoopbackStartupMs", readyMs).put("nextParserStillBlockedAtFirstPlayback", true).toString(2))
            gate.countDown()
            waitFor { player.mediaItemCount == 2 }
            phase = "暂停按钮出现"; waitFor { node("暂停") != null }
            if (progressCount != null) {
                phase = "主播放器隐藏进度采样"
                val screen = bounds("播放画面，轻点显示或隐藏控件")
                fun toggleControls() = tap(screen.exactCenterX(), screen.top + screen.height() * .2f)
                val visibleStart = progressCount.get()
                delay(1100)
                val visibleReads = progressCount.get() - visibleStart
                assertTrue("Visible timeline needs progress snapshots", visibleReads >= 1)
                toggleControls()
                waitFor { player.isPlaying && node("暂停") == null }
                val hiddenStart = progressCount.get()
                val positionAtHide = withContext(Dispatchers.Main) { player.currentPosition }
                delay(2200)
                val hiddenReads = progressCount.get() - hiddenStart
                val positionAtEnd = withContext(Dispatchers.Main) { player.currentPosition }
                assertTrue("Video must continue while controls are hidden", positionAtEnd - positionAtHide >= 1500)
                toggleControls()
                waitFor { node("暂停") != null && progressCount.get() > hiddenStart + hiddenReads }
                assertNotNull(node("触摸播放进度"))

                phase = "隐藏控件时挂载外挂字幕"
                toggleControls()
                waitFor { node("暂停") == null && player.isPlaying }
                val cueAt = withContext(Dispatchers.Main) {
                    val item = requireNotNull(player.currentMediaItem)
                    val playingMedia = JSONObject(requireNotNull(item.mediaMetadata.extras?.getString("media")))
                    assertEquals(subtitleId, subtitleKey(playingMedia.getString("id"), originalEpisode(item).name))
                    player.currentPosition + 2000
                }
                captionCueStartMs = cueAt
                fun stamp(ms: Long): String = "00:00:%02d,%03d".format(java.util.Locale.ROOT, ms / 1000, ms % 1000)
                val firstCue = "自有字幕已挂载"
                val cue = "自有字幕位置继续更新"
                fixtureSubtitle.writeText(
                    "1\n00:00:00,000 --> ${stamp(cueAt)}\n$firstCue\n\n" +
                        "2\n${stamp(cueAt)} --> ${stamp(cueAt + 8000)}\n$cue\n"
                )
                val uri = android.net.Uri.fromFile(fixtureSubtitle)
                val sample = requireNotNull(context.contentResolver.openInputStream(uri)).use { it.readBytes() }
                assertEquals(listOf(firstCue, cue), SubtitleFile.parse(fixtureSubtitle.name, sample).cues.map { it.text })
                assertTrue(subtitles.edit().putString(subtitleId, JSONObject()
                    .put("uri", uri.toString()).put("name", fixtureSubtitle.name).toString()).commit())
                val captionStart = progressCount.get()
                withContext(Dispatchers.Main) { subtitleRevision.intValue++ }
                waitFor { player.isPlaying && node(firstCue) != null && node("暂停") == null }
                phase = "隐藏控件时外挂字幕持续更新"
                waitFor { player.isPlaying && node(cue) != null && node("暂停") == null }
                val captionReads = progressCount.get() - captionStart
                assertTrue("Hidden controls must not stall external captions", captionReads >= 1)
                toggleControls()
                waitFor { node("暂停") != null }
                File(context.filesDir, "owned-playback-progress-samples.json").writeText(JSONObject()
                    .put("visibleReadsIn1100Ms", visibleReads).put("hiddenReadsIn2200Ms", hiddenReads)
                    .put("positionAdvanceWhileHiddenMs", positionAtEnd - positionAtHide).put("hiddenCaptionReads", captionReads)
                    .put("timelineRestarted", true).put("hiddenCaptionDisplayed", true).toString(2))
            }
            phase = "触摸暂停"; tap("暂停"); waitFor { !player.isPlaying }
            val canvas = bounds("播放画面，轻点显示或隐藏控件")
            phase = "画面隐藏控件"; tap(canvas.exactCenterX(), canvas.top + canvas.height() * .2f); waitFor { node("播放") == null }
            phase = "画面显示控件"; tap(canvas.exactCenterX(), canvas.top + canvas.height() * .2f); waitFor { node("播放") != null }
            val bar = bounds("触摸播放进度")
            phase = "点击进度"; tap(bar.left + bar.width() * .25f, bar.exactCenterY())
            waitFor { player.currentPosition in 3500..6500 }
            phase = "媒体就绪后快进和快退可用"
            val initial = withContext(Dispatchers.Main) { player.currentPosition }
            tap("快进10秒")
            waitFor { player.currentPosition in (initial + 9500)..(initial + 10500) }
            tap("快退10秒")
            waitFor { player.currentPosition in (initial - 500)..(initial + 500) }
            phase = "拖动进度"; val down = SystemClock.uptimeMillis()
            event(MotionEvent.ACTION_DOWN, bar.left + bar.width() * .25f, bar.exactCenterY(), down)
            for (step in 1..12) { event(MotionEvent.ACTION_MOVE, bar.left + bar.width() * (.25f + .4f * step / 12), bar.exactCenterY(), down); delay(20) }
            event(MotionEvent.ACTION_UP, bar.left + bar.width() * .65f, bar.exactCenterY(), down)
            waitFor { player.currentPosition in 11_000..15_000 }
            phase = "触摸继续播放"; tap("播放"); waitFor { player.isPlaying }
            phase = "触摸退出"; tap("退出播放"); waitFor { exited }
            File(context.filesDir, "playback-touch-startup.json").writeText(JSONObject().put("status", "passed")
                .put("ownedLoopbackStartupMs", readyMs).put("nextParserStillBlockedAtFirstPlayback", true)
                .put("tapPauseAndResume", true).put("canvasTapShowsAndHides", true)
                .put("seekButtonsRecoverAfterMediaPreparation", true)
                .put("tapAndDragSeek", true).put("touchExit", true).put("thirdPartyCodeExecuted", false).toString(2))
        } catch (failure: Throwable) {
            File(context.filesDir, "playback-touch-failure.json").writeText(JSONObject().put("stage", phase)
                .put("position", withContext(Dispatchers.Main) { player.currentPosition })
                .put("duration", withContext(Dispatchers.Main) { player.duration })
                .put("captionCueStartMs", captionCueStartMs)
                .put("pauseControlVisible", node("暂停") != null)
                .put("firstCaptionVisible", node("自有字幕已挂载") != null)
                .put("nextCaptionVisible", node("自有字幕位置继续更新") != null).toString(2))
            throw failure
        } finally {
            gate.countDown()
            withContext(Dispatchers.Main) { player.pause(); player.stop(); player.clearMediaItems(); player.release(); activity?.finish() }
            prefs.edit().putBoolean("autoNext", oldNext).apply {
                if (previousStep == null) remove("seekStepSeconds") else putInt("seekStepSeconds", previousStep)
                if (progressCount != null) {
                    if (previousHide == null) remove("controlsHideSeconds") else putInt("controlsHideSeconds", previousHide)
                }
            }.commit()
            if (progressCount != null) {
                subtitles.edit().apply {
                    if (previousSubtitle == null) remove(subtitleId) else putString(subtitleId, previousSubtitle)
                }.commit()
                fixtureSubtitle.delete()
            }
            app.library.deleteSource(source.id); app.library.deleteHistory(media.id); server.close(); accept.join(1000)
        }
    }
}
