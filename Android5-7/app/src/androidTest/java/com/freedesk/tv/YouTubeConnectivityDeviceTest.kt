package com.freedesk.tv

import android.content.Intent
import android.graphics.Rect
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.webkit.WebView
import androidx.activity.compose.setContent
import androidx.test.platform.app.InstrumentationRegistry
import com.freedesk.tv.youtube.*
import kotlinx.coroutines.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File

/** This probe records online failure as evidence; a passed probe is NOT proof of online playback. */
class YouTubeConnectivityDeviceTest {
    @Test fun capturesOfficialEndpointAndWebViewReadinessWithoutCredentials() = runBlocking<Unit> {
        val inst = InstrumentationRegistry.getInstrumentation()
        val context = inst.targetContext
        val connection = withTimeout(25000) { YouTubeRepository().checkPlayerConnection() }
        val activity = inst.startActivitySync(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
        var played = false
        fun nodes(): List<AccessibilityNodeInfo> {
            if (android.os.Build.VERSION.SDK_INT >= 33) inst.uiAutomation.clearCache()
            val result = mutableListOf<AccessibilityNodeInfo>()
            fun visit(node: AccessibilityNodeInfo?) { if (node == null) return; result += node; repeat(node.childCount) { visit(node.getChild(it)) } }
            visit(inst.uiAutomation.rootInActiveWindow?.apply { refresh() }); return result
        }
        try {
            withContext(Dispatchers.Main) { activity.setContent { androidx.tv.material3.MaterialTheme {
                YouTubePlayer(YouTubeItem("M7lc1UVf-VE", "官方 IFrame 文档示例"), { played = true }, {})
            } } }
            withTimeout(15000) { while (nodes().none { it.text?.toString() == "连接诊断" }) delay(100) }
            var button: AccessibilityNodeInfo? = nodes().first { it.text?.toString() == "连接诊断" }
            while (button != null && !button.isClickable) button = button.parent
            check(button?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true)
            val ready = withTimeoutOrNull(40000) {
                while (nodes().none { it.text?.toString()?.startsWith("官方播放器已就绪") == true }) delay(250)
                true
            } ?: false
            val text = nodes().mapNotNull { it.text?.toString() }
            val phase = text.firstOrNull { it.contains(" · 系统 WebView ") }.orEmpty()
            val status = text.firstOrNull { it.startsWith("播放器") || it.startsWith("网页连接") || it.startsWith("使用官方播放器控件") }.orEmpty()
            val cookiePolicyShown = text.any { it.contains("Cookie：已允许第三方 Cookie") }
            val playbackStateShown = text.any { it.startsWith("播放器状态：") }
            val report = JSONObject().put("nativeEndpoints", connection)
                .put("webViewPhase", phase).put("visibleStatus", status).put("playerReady", ready)
                .put("diagnosticText", text.filter { it.contains("YouTube") || it.contains("HTTP ") || it.contains("WebView") || it.startsWith("播放器状态：") })
                .put("thirdPartyCookiePolicyShown", cookiePolicyShown)
                .put("playbackStateShown", playbackStateShown)
                .put("actualPlaybackVerified", false).put("credentialsUsed", false).put("unexpectedAutoplay", played)
            File(context.filesDir, "youtube-connectivity-710.json").writeText(report.toString(2))
            android.util.Log.i("YouTubeConnectivity", report.toString())
            inst.uiAutomation.takeScreenshot()?.let { image -> File(context.filesDir, "youtube-connectivity-710.png").outputStream().use { image.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }; image.recycle() }
            assertTrue("The diagnostic phase must be visible", phase.isNotBlank())
            assertTrue("The YouTube-only third-party cookie policy must be visible", cookiePolicyShown)
            assertTrue("The official player playback state must be visible", playbackStateShown)
            assertFalse("Opening the official player must not silently autoplay", played)
        } finally { withContext(Dispatchers.Main) { activity.finish() } }
    }

    @Test fun userTapCapturesOfficialPlayerPlaybackStateWithoutApiKey() = runBlocking<Unit> {
        val inst = InstrumentationRegistry.getInstrumentation()
        val context = inst.targetContext
        val activity = inst.startActivitySync(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
        val playbackStarted = java.util.concurrent.atomic.AtomicBoolean(false)
        fun nodes(): List<AccessibilityNodeInfo> {
            if (android.os.Build.VERSION.SDK_INT >= 33) inst.uiAutomation.clearCache()
            val result = mutableListOf<AccessibilityNodeInfo>()
            fun visit(node: AccessibilityNodeInfo?) { if (node == null) return; result += node; repeat(node.childCount) { visit(node.getChild(it)) } }
            visit(inst.uiAutomation.rootInActiveWindow?.apply { refresh() }); return result
        }
        try {
            withContext(Dispatchers.Main) { activity.setContent { androidx.tv.material3.MaterialTheme {
                YouTubePlayer(YouTubeItem("M7lc1UVf-VE", "官方 IFrame 文档示例"), { playbackStarted.set(true) }, {})
            } } }
            withTimeout(15000) { while (nodes().none { it.text?.toString() == "连接诊断" }) delay(100) }
            var diagnostic: AccessibilityNodeInfo? = nodes().first { it.text?.toString() == "连接诊断" }
            while (diagnostic != null && !diagnostic.isClickable) diagnostic = diagnostic.parent
            check(diagnostic?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true)
            withTimeout(40000) { while (nodes().none { it.text?.toString()?.startsWith("官方播放器已就绪") == true }) delay(250) }

            val webView = withContext(Dispatchers.Main) {
                fun find(view: View): WebView? {
                    if (view is WebView) return view
                    if (view is ViewGroup) for (index in 0 until view.childCount) find(view.getChildAt(index))?.let { return it }
                    return null
                }
                find(activity.window.decorView)
            } ?: error("Official player WebView not found")
            val bounds = Rect()
            val tapPoint = withContext(Dispatchers.Main) {
                webView.getGlobalVisibleRect(bounds)
                check(bounds.width() >= 200 && bounds.height() >= 200) { "Embedded player viewport is below YouTube minimum: $bounds" }
                Pair(bounds.centerX().toFloat(), bounds.centerY().toFloat())
            }
            val downTime = SystemClock.uptimeMillis()
            val down = MotionEvent.obtain(downTime, downTime, MotionEvent.ACTION_DOWN, tapPoint.first, tapPoint.second, 0)
            val up = MotionEvent.obtain(downTime, downTime + 80, MotionEvent.ACTION_UP, tapPoint.first, tapPoint.second, 0)
            try {
                check(inst.uiAutomation.injectInputEvent(down, true)) { "Could not inject player tap" }
                check(inst.uiAutomation.injectInputEvent(up, true)) { "Could not finish player tap" }
            } finally { down.recycle(); up.recycle() }

            withTimeoutOrNull(20000) {
                while (!playbackStarted.get() && nodes().none {
                    it.text?.toString()?.startsWith("播放器状态：正在播放") == true ||
                        it.text?.toString()?.startsWith("播放器状态：正在缓冲") == true
                }) delay(250)
            }
            val text = nodes().mapNotNull { it.text?.toString() }
            val playbackState = text.firstOrNull { it.startsWith("播放器状态：") }.orEmpty()
            val report = JSONObject().put("videoId", "M7lc1UVf-VE")
                .put("userTapInjected", true).put("playbackStartedCallback", playbackStarted.get())
                .put("playbackState", playbackState).put("viewportWidth", bounds.width())
                .put("viewportHeight", bounds.height()).put("apiKeyUsed", false)
                .put("playbackAttempted", true)
            File(context.filesDir, "youtube-playback-tap-710.json").writeText(report.toString(2))
            android.util.Log.i("YouTubePlaybackTap", report.toString())
            assertTrue("Player diagnostics should remain visible after a user tap", playbackState.isNotBlank())
        } finally { withContext(Dispatchers.Main) { activity.finish() } }
    }
}
