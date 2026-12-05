package com.freedesk.tv

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Rect
import android.view.KeyEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

class RevisionHistoryViewportDeviceTest {
    @Test fun fiveRevisionRowsAndFixedCloseAreReachableAt540dpAndLargeText() = runBlocking<Unit> {
        val inst = InstrumentationRegistry.getInstrumentation(); val context = inst.targetContext
        val activity = inst.startActivitySync(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
        val density = context.resources.displayMetrics.heightPixels / 540f
        val history = LibraryStore.RevisionHistory("https://example.org/owned-history.json", 5,
            (5 downTo 1).map { LibraryStore.RevisionSummary(it, 1_800_000_000_000L, if (it in listOf(3,1)) "自有不可恢复说明：缺少已核验地址，请重新读取原配置。" else "") })
        val shown = mutableStateOf(true); val selected = AtomicInteger(); val closed = AtomicInteger()
        fun nodes(): List<AccessibilityNodeInfo> {
            inst.uiAutomation.clearCache(); val result = mutableListOf<AccessibilityNodeInfo>()
            fun visit(node: AccessibilityNodeInfo?) { if (node == null) return; result += node; repeat(node.childCount) { visit(node.getChild(it)) } }
            visit(inst.uiAutomation.rootInActiveWindow); return result
        }
        fun label(node: AccessibilityNodeInfo): String = node.contentDescription?.toString() ?: node.text?.toString() ?: buildString {
            repeat(node.childCount) { node.getChild(it)?.let { append(label(it)) } }
        }
        suspend fun focus(text: String) { withTimeout(5000) { while (nodes().firstOrNull { it.isFocused }?.let(::label) != text) delay(40) } }
        suspend fun key(code: Int) { inst.sendKeyDownUpSync(code); delay(200) }
        fun bounds(text: String): Rect {
            var node = nodes().first { it.text?.toString() == text && it.isVisibleToUser }
            while (!node.isClickable) node = node.parent!!
            return Rect().also { node.getBoundsInScreen(it) }
        }
        try {
            inst.setInTouchMode(false)
            withContext(Dispatchers.Main) { activity.setContent { androidx.tv.material3.MaterialTheme {
                CompositionLocalProvider(LocalDensity provides Density(density, 2f)) {
                    if (shown.value) RevisionHistoryDialog(history, false, "", { closed.incrementAndGet(); shown.value = false }, { selected.incrementAndGet() })
                }
            } } }
            focus("关闭"); inst.waitForIdleSync(); delay(700)
            val closeBounds = bounds("关闭")
            val root = Rect().also { inst.uiAutomation.rootInActiveWindow.getBoundsInScreen(it) }
            assertTrue(root.contains(closeBounds)); assertTrue(root.height() / density <= 540)
            key(KeyEvent.KEYCODE_DPAD_UP); focus("修订列表说明")
            key(KeyEvent.KEYCODE_DPAD_RIGHT); focus("重新应用修订 5")
            for (index in 4 downTo 1) { key(KeyEvent.KEYCODE_DPAD_DOWN); focus(if (index in listOf(3,1)) "修订 $index：无法恢复" else "预览修订 $index") }
            val finalRoot = Rect().also { inst.uiAutomation.rootInActiveWindow.getBoundsInScreen(it) }
            File(context.filesDir, "revision-history-geometry.json").writeText(JSONObject()
                .put("beforeRoot", root.toString()).put("afterRoot", finalRoot.toString())
                .put("beforeClose", closeBounds.toString()).put("afterClose", bounds("关闭").toString()).toString(2))
            assertEquals(root, finalRoot)
            assertEquals(closeBounds, bounds("关闭")); assertTrue(root.contains(bounds("修订 1：无法恢复")))
            inst.waitForIdleSync(); delay(300)
            inst.uiAutomation.takeScreenshot()?.let { bitmap -> File(context.filesDir, "revision-history-large.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }; bitmap.recycle() }
            key(KeyEvent.KEYCODE_DPAD_DOWN); focus("关闭"); key(KeyEvent.KEYCODE_DPAD_CENTER)
            assertEquals(1, closed.get()); assertEquals(0, selected.get())
            File(context.filesDir, "revision-history-viewport.json").writeText(JSONObject().put("status", "passed")
                .put("logicalHeightDp", 540).put("textScale", 200).put("allFiveRowsReachableByRemote", true)
                .put("unknownRevisionStatusVisible", true).put("closeFixedAndVisible", true).put("navigationDoesNotRestore", true)
                .put("realTvHardwareVerified", false).toString(2))
        } finally { withContext(Dispatchers.Main) { activity.finish() } }
    }
}
