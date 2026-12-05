package com.freedesk.tv

import android.content.ComponentName
import android.content.Intent
import android.graphics.Rect
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.net.ServerSocket
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@RunWith(AndroidJUnit4::class)
class LiveDvrUiDeviceTest {
    @Test fun liveDvrSeekBarAndReturnToLiveOperateOnLocalSlidingWindow() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val aac = withContext(Dispatchers.Default) { LiveWindowDeviceTest().originalAac() }
        val server = ServerSocket(0, 10, java.net.InetAddress.getByName("127.0.0.1"))
        val base = "http://127.0.0.1:${server.localPort}"
        val playlistRequests = AtomicInteger()
        val worker = kotlin.concurrent.thread(isDaemon = true) {
            while (!server.isClosed) try {
                val socket = server.accept()
                kotlin.concurrent.thread(isDaemon = true) {
                    socket.use {
                        runCatching {
                            val input = socket.getInputStream().bufferedReader()
                            val path = input.readLine().split(' ')[1]
                            while (!input.readLine().isNullOrEmpty()) { }
                            val playlist = path == "/live.m3u8"
                            val body = if (playlist) {
                                val request = playlistRequests.incrementAndGet()
                                val first = 500 + ((request - 1) / 4).coerceAtMost(12)
                                ("#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-INDEPENDENT-SEGMENTS\n#EXT-X-TARGETDURATION:1\n" +
                                    "#EXT-X-MEDIA-SEQUENCE:$first\n" +
                                    (first..first + 29).joinToString("") { "#EXTINF:1.0,\n/segment$it.aac\n" }).toByteArray()
                            } else aac
                            val type = if (playlist) "application/vnd.apple.mpegurl" else "audio/aac"
                            socket.getOutputStream().apply {
                                write("HTTP/1.1 200 OK\r\nContent-Type: $type\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n".toByteArray())
                                write(body); flush()
                            }
                        }
                    }
                }
            } catch (_: Exception) { }
        }
        val future = withContext(Dispatchers.Main) {
            MediaController.Builder(context, SessionToken(context, ComponentName(context, PlaybackService::class.java))).buildAsync()
        }
        val controller = withContext(Dispatchers.IO) { future.get(10, TimeUnit.SECONDS) }
        var activity: MainActivity? = null
        val media = Media("local-dvr-ui", "test", "local-dvr-ui", "本地时移测试", domain = "live",
            lines = listOf(PlayLine("本地", listOf(Episode("频道", "$base/live.m3u8")))))

        fun find(label: String): AccessibilityNodeInfo? {
            if (android.os.Build.VERSION.SDK_INT >= 33) instrumentation.uiAutomation.clearCache()
            fun visit(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
                if (node == null) return null
                if (node.text?.toString() == label || node.contentDescription?.toString() == label) return node
                repeat(node.childCount) { visit(node.getChild(it))?.let { found -> return found } }
                return null
            }
            return visit(instrumentation.uiAutomation.rootInActiveWindow)
        }
        fun screenText(): String {
            fun visit(node: AccessibilityNodeInfo?): String = if (node == null) "" else buildString {
                node.text?.let { append(it).append(' ') }
                repeat(node.childCount) { append(visit(node.getChild(it))) }
            }
            return visit(instrumentation.uiAutomation.rootInActiveWindow)
        }
        fun bounds(label: String) = Rect().also { requireNotNull(find(label)) { "Missing playback control: $label" }.getBoundsInScreen(it) }
        fun inject(action: Int, x: Float, y: Float, down: Long) {
            val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, x, y, 0)
                .apply { source = InputDevice.SOURCE_TOUCHSCREEN }
            try { assertTrue(instrumentation.uiAutomation.injectInputEvent(event, true)) } finally { event.recycle() }
        }
        fun tap(x: Float, y: Float) {
            val down = SystemClock.uptimeMillis()
            inject(MotionEvent.ACTION_DOWN, x, y, down); inject(MotionEvent.ACTION_UP, x, y, down)
        }
        suspend fun await(label: String, check: suspend () -> Boolean) {
            val completed = kotlinx.coroutines.withTimeoutOrNull(20_000) {
                var lastActivity = SystemClock.elapsedRealtime()
                while (!check()) {
                    if (SystemClock.elapsedRealtime() - lastActivity >= 4_000) {
                        // Sony Android TV can put a screensaver window over UI automation while audio-only media plays.
                        instrumentation.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_FOCUS)
                        lastActivity = SystemClock.elapsedRealtime()
                    }
                    delay(100)
                }
                true
            } == true
            if (!completed) {
                val state = withContext(Dispatchers.Main) {
                    val window = androidx.media3.common.Timeline.Window()
                    if (!controller.currentTimeline.isEmpty) controller.currentTimeline.getWindow(0, window)
                    "playbackState=${controller.playbackState}, playing=${controller.isPlaying}, live=${controller.isCurrentMediaItemLive}, " +
                        "playWhenReady=${controller.playWhenReady}, seekable=${controller.isCurrentMediaItemSeekable}, duration=${controller.duration}, position=${controller.currentPosition}, " +
                        "windowDynamic=${window.isDynamic}, windowSeekable=${window.isSeekable}, windowDefault=${window.defaultPositionMs}, windowDuration=${window.durationMs}, " +
                        "error=${controller.playerError?.errorCodeName}, item=${controller.currentMediaItem?.localConfiguration?.uri}"
                }
                error("Timed out at $label ($state, playlists=${playlistRequests.get()}, ui=${screenText().take(800)})")
            }
        }
        try {
            withContext(Dispatchers.Main) {
                controller.pause(); controller.stop(); controller.clearMediaItems()
            }
            activity = instrumentation.startActivitySync(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
            withContext(Dispatchers.Main) {
                activity!!.window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }
            withContext(Dispatchers.Main) {
                activity!!.setContent { androidx.tv.material3.MaterialTheme { PlaybackScreen(controller, {}, 0, {}, {}) } }
            }
            instrumentation.setInTouchMode(false)
            instrumentation.waitForIdleSync()
            withContext(Dispatchers.Main) {
                controller.setMediaItem(playbackItem(media, media.lines.first().episodes.first(), "本地"))
                controller.prepare(); controller.play()
            }
            await("live DVR timeline") {
                withContext(Dispatchers.Main) {
                    controller.isPlaying && controller.isCurrentMediaItemLive && controller.isCurrentMediaItemSeekable &&
                        controller.duration >= 20_000 && controller.currentPosition > controller.duration * .6
                }
            }
            val startPosition = withContext(Dispatchers.Main) { controller.currentPosition }
            if (find("触摸播放进度") == null) {
                instrumentation.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_DPAD_CENTER)
            }
            await("DVR label and timeline") {
                val text = screenText()
                find("触摸播放进度") != null && (text.contains("可回看直播") || text.contains("左右调整"))
            }
            val duration = withContext(Dispatchers.Main) { controller.duration }
            if (!screenText().contains("左右调整")) instrumentation.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_DPAD_UP)
            await("remote seek focus") { screenText().contains("左右调整") }
            instrumentation.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_DPAD_LEFT)
            await("remote seek preview") { screenText().contains("定位到") }
            instrumentation.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_DPAD_CENTER)
            await("remote seek commit") {
                withContext(Dispatchers.Main) { controller.currentPosition < startPosition - 4_000 }
            }
            val bar = bounds("触摸播放进度")
            tap(bar.left + bar.width() * .2f, bar.exactCenterY())
            await("seek away from live edge") {
                withContext(Dispatchers.Main) { controller.currentPosition < duration * .5 }
            }
            val seekPosition = withContext(Dispatchers.Main) { controller.currentPosition }
            await("return live action enabled") { find("回到直播")?.isEnabled == true }
            instrumentation.setInTouchMode(false)
            if (!screenText().contains("左右调整")) instrumentation.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_DPAD_UP)
            await("progress focus after touch") { screenText().contains("左右调整") }
            instrumentation.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_DPAD_DOWN)
            instrumentation.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_DPAD_RIGHT)
            instrumentation.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_DPAD_RIGHT)
            instrumentation.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_DPAD_CENTER)
            await("return to live edge") {
                withContext(Dispatchers.Main) { controller.currentPosition > controller.duration * .7 }
            }
            val livePosition = withContext(Dispatchers.Main) { controller.currentPosition }
            assertTrue("The moving HLS playlist must advance", playlistRequests.get() >= 2)
            File(context.filesDir, "live-dvr-ui-verification.json").writeText(JSONObject()
                .put("status", "passed").put("live", true).put("seekable", true)
                .put("durationMs", duration).put("seekPositionMs", seekPosition).put("returnedLivePositionMs", livePosition)
                .put("remoteSeekPreviewAndCommit", true).put("touchSeek", true).put("remoteReturnToLive", true)
                .put("movingPlaylistRequests", playlistRequests.get())
                .put("fixture", "30-second local sliding HLS window with device-encoded AAC; no public source or credentials").toString(2))
        } finally {
            withContext(Dispatchers.Main) {
                activity?.finish(); controller.pause(); controller.stop(); controller.clearMediaItems(); controller.release()
            }
            server.close(); worker.join(1000)
            withContext(Dispatchers.IO) {
                (context.applicationContext as FreedeskApplication).library.deleteHistory(media.id)
            }
        }
    }
}
