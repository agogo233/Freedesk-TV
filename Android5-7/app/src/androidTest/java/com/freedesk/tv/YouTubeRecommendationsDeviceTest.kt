package com.freedesk.tv

import android.content.Intent
import android.graphics.Rect
import android.os.SystemClock
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import androidx.test.platform.app.InstrumentationRegistry
import com.freedesk.tv.youtube.*
import kotlinx.coroutines.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class YouTubeRecommendationsDeviceTest {
    private val inst get() = InstrumentationRegistry.getInstrumentation()
    private fun nodes(): List<AccessibilityNodeInfo> = buildList {
        fun visit(node: AccessibilityNodeInfo?) { if (node == null || size >= 1000 || !node.refresh()) return; add(node); repeat(node.childCount) { visit(node.getChild(it)) } }
        if (android.os.Build.VERSION.SDK_INT >= 34) inst.uiAutomation.clearCache() else inst.uiAutomation.rootInActiveWindow?.refresh()
        visit(inst.uiAutomation.rootInActiveWindow)
    }
    private fun label(node: AccessibilityNodeInfo): String = node.text?.toString().orEmpty().ifBlank {
        node.contentDescription?.toString().orEmpty().ifBlank {
            (0 until node.childCount).mapNotNull { node.getChild(it) }.joinToString("") { label(it) }
        }
    }
    private fun has(text: String) = nodes().any { it.isVisibleToUser && label(it).startsWith(text) }
    private fun focused(text: String): Boolean {
        return nodes().any { it.isFocused && (label(it).startsWith(text) || it.contentDescription?.toString()?.startsWith(text) == true) }
    }
    private suspend fun waitFor(text: String, predicate: () -> Boolean) { withTimeout(12_000) { while (!predicate()) delay(80) }; assertTrue(text, predicate()) }
    private suspend fun key(code: Int) { inst.sendKeyDownUpSync(code); delay(140) }
    private fun player(view: View): ExoPlayer? = if (view is PlayerView) view.player as? ExoPlayer
        else if (view is ViewGroup) (0 until view.childCount).firstNotNullOfOrNull { player(view.getChildAt(it)) } else null
    private fun videoBounds(view: View): Rect? = if (view is PlayerView) Rect().also { view.getGlobalVisibleRect(it) }
        else if (view is ViewGroup) (0 until view.childCount).firstNotNullOfOrNull { videoBounds(view.getChildAt(it)) } else null
    private fun position(activity: MainActivity): Long { var value = -1L; inst.runOnMainSync { value = player(activity.window.decorView)?.currentPosition ?: -1 }; return value }
    private fun touch(text: String) {
        val node = nodes().first { it.isVisibleToUser && it.isClickable && label(it).startsWith(text) }
        val bounds = Rect(); node.getBoundsInScreen(bounds)
        val at = SystemClock.uptimeMillis()
        for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
            val event = MotionEvent.obtain(at, SystemClock.uptimeMillis(), action, bounds.exactCenterX(), bounds.exactCenterY(), 0)
            try { inst.sendPointerSync(event) } finally { event.recycle() }
        }
    }

    @Test fun ownedSecondDownFiveColumnsTenRowsBackTouchRetryAndCancellation() = runBlocking<Unit> {
        assumeTrue(InstrumentationRegistry.getArguments().getString("youtubeRecommendationsProbe") == "true")
        val context = inst.targetContext; val prefName = "youtube-owned-recommendations-742"
        val settings = YouTubeSettings(context, prefName).apply { saveRepeatVideo(true); saveHideSeconds(0); saveCompactControls(false) }
        val bytes = withContext(Dispatchers.Default) { ownedVideoFixture(context, 30).readBytes() }
        val activity = inst.startActivitySync(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)) as MainActivity
        inst.setInTouchMode(false)
        val calls = AtomicInteger(); val cancelled = AtomicInteger(); val mode = AtomicReference("normal")
        val selected = AtomicReference(""); val backs = AtomicInteger()
        val proof = JSONObject().put("status", "running").put("credentialsRead", false).put("realPreferencesChanged", false)
        val proofFile = File(context.filesDir, "youtube-owned-recommendations-742.json")
        fun stage(value: String) { proof.put("stage", value); proofFile.writeText(proof.toString(2)) }
        try {
            OwnedMediaHttpServer { OwnedMediaHttpServer.Reply(bytes, headers = mapOf("Content-Type" to "video/mp4")) }.use { server ->
                withContext(Dispatchers.Main) { activity.setContent { androidx.tv.material3.MaterialTheme {
                    NativeYouTubePlayer(TvPlayback("${server.url}/owned.mp4", videoId = "abcdefghijk"), "自有推荐交互测试", playbackSettings = settings,
                        loadRecommendations = {
                            calls.incrementAndGet()
                            when (mode.get()) {
                                "fail" -> throw java.io.IOException("owned failure")
                                "slow" -> try { delay(10_000) } catch (cancelledRequest: CancellationException) {
                                    cancelled.incrementAndGet(); throw cancelledRequest
                                }
                            }
                            (1..55).map { YouTubeItem("vid" + it.toString().padStart(8, '0'), "推荐候选 " + it.toString().padStart(2, '0')) }
                        }, onRecommendationSelect = { selected.set(it.id) }, back = { backs.incrementAndGet() })
                } } }
                withTimeout(90_000) {
                    stage("ownedPlayerReady")
                    waitFor("owned video playing") { position(activity) > 100 }
                    waitFor("owned player window and controls focused") { activity.hasWindowFocus() && has("自有推荐交互测试") && focused("暂停") }
                    var fullVideoHeight = 0
                    inst.runOnMainSync { fullVideoHeight = requireNotNull(videoBounds(activity.window.decorView)).height() }
                    stage("firstDown")
                    assertEquals(0, calls.get())
                    key(KeyEvent.KEYCODE_DPAD_DOWN); assertEquals(0, calls.get()); assertFalse(has("关闭推荐"))
                    val at = SystemClock.uptimeMillis()
                    inst.sendKeySync(KeyEvent(at, at, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_DOWN, 1))
                    inst.sendKeySync(KeyEvent(at, at + 10, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_DPAD_DOWN, 0))
                    delay(100); assertEquals(0, calls.get())
                    stage("secondDownFocus")
                    key(KeyEvent.KEYCODE_DPAD_DOWN)
                    waitFor("first recommendation focused") { focused("推荐候选 01") }
                    assertEquals(1, calls.get()); assertTrue(has("推荐视频 · 50个"))
                    val firstRow = (1..5).map { index ->
                        val node = nodes().first { it.isVisibleToUser && it.isClickable && label(it).startsWith("推荐候选 " + index.toString().padStart(2, '0')) }
                        Rect().also { node.getBoundsInScreen(it) }
                    }
                    assertEquals(1, firstRow.map { it.top }.distinct().size)
                    assertEquals(5, firstRow.map { it.left }.distinct().size)
                    assertTrue(firstRow.zipWithNext().all { (a, b) -> a.right <= b.left })
                    inst.runOnMainSync {
                        val video = requireNotNull(videoBounds(activity.window.decorView))
                        assertTrue("video stays above recommendations", video.bottom <= firstRow.first().top)
                        assertTrue("inline recommendations reduce the video viewport", video.height() in 1..(fullVideoHeight / 2))
                    }
                    inst.uiAutomation.takeScreenshot()?.let { bitmap ->
                        File(context.filesDir, "youtube-owned-recommendations-742.png").outputStream().use { bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }; bitmap.recycle()
                    }
                    stage("tenRows")
                    val before = position(activity)
                    repeat(4) { key(KeyEvent.KEYCODE_DPAD_RIGHT) }
                    assertTrue(focused("推荐候选 05")); key(KeyEvent.KEYCODE_DPAD_RIGHT); assertTrue(focused("推荐候选 05"))
                    repeat(9) { key(KeyEvent.KEYCODE_DPAD_DOWN) }
                    waitFor("tenth row focused") { focused("推荐候选 50") }
                    key(KeyEvent.KEYCODE_DPAD_DOWN); assertTrue(focused("推荐候选 50"))
                    assertTrue("video should continue behind recommendations", position(activity) > before + 500)
                    key(KeyEvent.KEYCODE_BACK); waitFor("back closes recommendations") { !has("关闭推荐") }
                    assertEquals(0, backs.get()); assertTrue(focused("暂停"))
                    inst.runOnMainSync { assertEquals(fullVideoHeight, requireNotNull(videoBounds(activity.window.decorView)).height()) }
                    stage("upAndSelection")
                    inst.setInTouchMode(false); key(KeyEvent.KEYCODE_DPAD_DOWN); key(KeyEvent.KEYCODE_DPAD_DOWN)
                    waitFor("recommendations reopened") { focused("推荐候选 01") }
                    key(KeyEvent.KEYCODE_DPAD_UP); waitFor("first row up returns to controls") { !has("关闭推荐") && focused("暂停") }
                    inst.setInTouchMode(false); key(KeyEvent.KEYCODE_DPAD_DOWN); key(KeyEvent.KEYCODE_DPAD_DOWN); waitFor("touch opens recommendations") { has("推荐候选 01") }
                    touch("推荐候选 01"); waitFor("touch selects recommendation") { selected.get() == "vid00000001" && !has("关闭推荐") }
                    stage("retryAndCancel")
                    mode.set("fail"); inst.setInTouchMode(false); stage("remoteReturnFirstDown"); key(KeyEvent.KEYCODE_DPAD_DOWN); waitFor("remote focus restored after touch") { focused("播放") }; stage("remoteReturnSecondDown"); key(KeyEvent.KEYCODE_DPAD_DOWN); waitFor("error retry visible") { has("重试推荐") }
                    mode.set("normal"); touch("重试推荐"); waitFor("retry returns rows") { has("推荐候选 01") }
                    key(KeyEvent.KEYCODE_BACK)
                    mode.set("slow"); val previousCalls = calls.get(); inst.setInTouchMode(false); key(KeyEvent.KEYCODE_DPAD_DOWN); key(KeyEvent.KEYCODE_DPAD_DOWN)
                    waitFor("slow request started") { calls.get() > previousCalls }
                    key(KeyEvent.KEYCODE_BACK); waitFor("closing cancels request") { cancelled.get() == 1 && !has("关闭推荐") }
                    assertEquals(0, backs.get())
                    proof.put("status", "passed").put("firstDownNoRequest", true).put("repeatDoesNotOpen", true)
                        .put("columns", 5).put("rows", 10).put("limit", 50).put("tenthRowReached", true)
                        .put("videoAboveRecommendations", true).put("fullViewportRestored", true)
                        .put("videoContinued", true).put("backReturnsToControls", true).put("firstRowUpReturnsToControls", true)
                        .put("touchSelectPassed", true).put("retryPassed", true).put("cancelPassed", true)
                }
            }
        } catch (failure: Throwable) {
            val known = setOf("暂停", "播放", "推荐视频", "播放设置", "快退15秒", "快进15秒", "自有推荐交互测试")
            val controls = nodes().filter { label(it) in known }.map { node ->
                val bounds = Rect(); node.getBoundsInScreen(bounds)
                JSONObject().put("label", label(node)).put("focused", node.isFocused).put("focusable", node.isFocusable)
                    .put("visible", node.isVisibleToUser).put("left", bounds.left).put("top", bounds.top)
            }
            proof.put("status", "failed").put("failureType", failure.javaClass.simpleName)
                .put("loadCalls", calls.get()).put("recommendationDialogVisible", has("关闭推荐"))
                .put("firstCandidateVisible", has("推荐候选 01")).put("firstCandidateFocused", focused("推荐候选 01"))
                .put("ownedTitleVisible", has("自有推荐交互测试")).put("ownedPositionMs", position(activity))
                .put("windowFocused", activity.hasWindowFocus()).put("knownControls", org.json.JSONArray(controls))
            if (has("自有推荐交互测试")) inst.uiAutomation.takeScreenshot()?.let { bitmap ->
                File(context.filesDir, "youtube-owned-recommendations-failure-742.png").outputStream().use { bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }; bitmap.recycle()
            }
            throw failure
        }
        finally { inst.runOnMainSync { activity.finish() }; context.getSharedPreferences(prefName, 0).edit().clear().commit(); proof.put("ownedPreferencesCleared", true); proofFile.writeText(proof.toString(2)) }
    }
}
