package com.freedesk.tv

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Rect
import android.view.KeyEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File

class VodPanelViewportDeviceTest {
    @Test fun pagingControlsEpisodesAndUnmatchedLineReturnFitAt540dpAndDoubleText() = runBlocking<Unit> {
        val inst = InstrumentationRegistry.getInstrumentation(); val context = inst.targetContext
        val activity = inst.startActivitySync(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
        val density = context.resources.displayMetrics.heightPixels / 540f
        val episodes = (1..103).map { Episode("第${it}集", "https://example.org/owned/$it") }
        val media = Media("owned-vod-viewport", "owned", "owned", "自有选集尺寸", lines = listOf(PlayLine("主线路", episodes), PlayLine("备用线路", listOf(Episode("备用第1集", "https://example.org/owned/alt")))))
        val shown = mutableStateOf(true); val mode = mutableStateOf("选集"); val scale = mutableFloatStateOf(2f)
        val selections = JSONArray(); var dismissed = 0
        fun nodes(): List<AccessibilityNodeInfo> {
            inst.uiAutomation.clearCache(); val result = mutableListOf<AccessibilityNodeInfo>()
            fun visit(n: AccessibilityNodeInfo?) { if (n == null) return; result += n; repeat(n.childCount) { visit(n.getChild(it)) } }; visit(inst.uiAutomation.rootInActiveWindow); return result
        }
        fun label(n: AccessibilityNodeInfo): String = n.contentDescription?.toString() ?: n.text?.toString() ?: buildString { repeat(n.childCount) { n.getChild(it)?.let { append(label(it)) } } }
        suspend fun focus(text: String) {
            withTimeoutOrNull(5000) { while (nodes().firstOrNull { it.isFocused }?.let(::label) != text) delay(40) }
                ?: error("Expected $text; actual=${nodes().firstOrNull { it.isFocused }?.let(::label)}")
        }
        suspend fun key(code: Int) { inst.sendKeyDownUpSync(code); delay(170) }
        suspend fun visible(text: String) {
            var forward = false
            withTimeout(8000) { while (nodes().none { it.text?.toString() == text && it.isVisibleToUser }) {
                if (nodes().firstOrNull { it.isScrollable }?.performAction(if (forward) AccessibilityNodeInfo.ACTION_SCROLL_FORWARD else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD) != true) forward = !forward
                delay(100)
            } }; delay(100)
        }
        fun bounds(text: String): Rect {
            var n = nodes().first { it.text?.toString() == text && it.isVisibleToUser }; while (!n.isClickable) n = n.parent!!
            return Rect().also { n.getBoundsInScreen(it) }
        }
        val cases = JSONArray()
        try {
            inst.setInTouchMode(false)
            withContext(Dispatchers.Main) { activity.setContent { androidx.tv.material3.MaterialTheme {
                CompositionLocalProvider(LocalDensity provides Density(density, scale.floatValue)) {
                    if (shown.value) VodPanel(mode.value, media, episodes[98], "主线路", { dismissed++; shown.value = false }) { line, episode, preserve ->
                        selections.put(JSONObject().put("line", line.name).put("episode", episode.name).put("preserve", preserve)); shown.value = false
                    }
                }
            } } }
            for (fontScale in listOf(2f, 1f)) {
                withContext(Dispatchers.Main) { scale.floatValue = fontScale; mode.value = "选集"; shown.value = true }
                focus("第99集")
                val episodeBounds = bounds("第99集"); val root = Rect().also { inst.uiAutomation.rootInActiveWindow.getBoundsInScreen(it) }
                assertTrue(root.contains(episodeBounds)); assertTrue("Episode target too narrow for requested text size: $episodeBounds", episodeBounds.width() / density >= 64 * fontScale)
                val controls = JSONObject()
                for (name in listOf("正序", "上一段", "下一段")) {
                    visible(name); val box = bounds(name); assertTrue("Clipped $name: $box / $root", root.contains(box)); controls.put(name, box.toString())
                }
                visible("第99集")
                inst.uiAutomation.takeScreenshot()?.let { image -> File(context.filesDir, "vod-panel-${fontScale.toInt()}.png").outputStream().use { image.compress(Bitmap.CompressFormat.PNG, 100, it) }; image.recycle() }
                key(KeyEvent.KEYCODE_BACK)
                assertFalse(shown.value); assertEquals(0, selections.length())
                withContext(Dispatchers.Main) { mode.value = "线路"; shown.value = true }
                focus("主线路"); key(KeyEvent.KEYCODE_DPAD_DOWN); focus("备用线路"); key(KeyEvent.KEYCODE_DPAD_CENTER); focus("备用第1集")
                assertEquals(0, selections.length())
                key(KeyEvent.KEYCODE_BACK); focus("备用线路"); key(KeyEvent.KEYCODE_DPAD_UP); focus("主线路"); key(KeyEvent.KEYCODE_DPAD_CENTER)
                assertEquals("第99集", selections.getJSONObject(selections.length() - 1).getString("episode"))
                assertTrue(selections.getJSONObject(selections.length() - 1).getBoolean("preserve"))
                cases.put(JSONObject().put("fontScale", fontScale).put("currentEpisodeBounds", episodeBounds.toString()).put("controls", controls))
                // Clear only test callback observations between sizes.
                while (selections.length() > 0) selections.remove(0)
            }
            File(context.filesDir, "vod-panel-viewport.json").writeText(JSONObject().put("status", "passed").put("logicalHeightDp", 540).put("cases", cases)
                .put("unmatchedLineRequiresEpisodeChoice", true).put("backRestoresLineSelection", true).put("matchedLineKeepsCurrentEpisodeAndPositionIntent", true)
                .put("testUrlsExecuted", false).put("realTvVerified", false).toString(2))
        } catch (e: Throwable) {
            inst.uiAutomation.takeScreenshot()?.let { image -> File(context.filesDir, "vod-panel-failure.png").outputStream().use { image.compress(Bitmap.CompressFormat.PNG, 100, it) }; image.recycle() }; throw e
        } finally { withContext(Dispatchers.Main) { activity.finish() } }
    }
}
