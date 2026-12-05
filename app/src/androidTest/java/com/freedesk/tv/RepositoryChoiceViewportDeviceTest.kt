package com.freedesk.tv

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Rect
import android.view.KeyEvent
import android.view.MotionEvent
import android.os.SystemClock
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

class RepositoryChoiceViewportDeviceTest {
    @Test fun emptyWarehouseAndAllChoicesAreReachableWithRemoteAndTouchAtLargeText() = runBlocking<Unit> {
        val inst = InstrumentationRegistry.getInstrumentation(); val context = inst.targetContext
        val activity = inst.startActivitySync(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
        val density = context.resources.displayMetrics.heightPixels / 540f
        val choices = (1..8).map { LibraryStore.RepositoryChoice("https://example.org/owned-warehouse-$it.json", if (it == 8) 0 else it, it) }
        val shown = mutableStateOf(true); val selected = AtomicInteger(); val closed = AtomicInteger()
        fun nodes(): List<AccessibilityNodeInfo> {
            inst.uiAutomation.clearCache(); val result = mutableListOf<AccessibilityNodeInfo>()
            fun visit(node: AccessibilityNodeInfo?) { if (node == null) return; result += node; repeat(node.childCount) { visit(node.getChild(it)) } }
            visit(inst.uiAutomation.rootInActiveWindow); return result
        }
        fun label(node: AccessibilityNodeInfo): String = node.contentDescription?.toString() ?: node.text?.toString() ?: buildString {
            repeat(node.childCount) { node.getChild(it)?.let { append(label(it)) } }
        }
        suspend fun focus(text: String) { withTimeout(5000) { while (nodes().firstOrNull { it.isFocused }?.let(::label)?.startsWith(text) != true) delay(40) } }
        suspend fun key(code: Int) { inst.sendKeyDownUpSync(code); delay(200) }
        fun bounds(text: String): Rect {
            var node = nodes().first { it.text?.toString()?.startsWith(text) == true && it.isVisibleToUser }
            while (!node.isClickable) node = node.parent!!
            return Rect().also { node.getBoundsInScreen(it) }
        }
        try {
            inst.setInTouchMode(false)
            withContext(Dispatchers.Main) { activity.setContent { androidx.tv.material3.MaterialTheme {
                CompositionLocalProvider(LocalDensity provides Density(density, 2f)) {
                    if (shown.value) RepositoryChoiceDialog(choices, choices.first().origin, { closed.incrementAndGet(); shown.value = false }, { selected.incrementAndGet() })
                }
            } } }
            focus("关闭"); val closeBounds = bounds("关闭")
            val root = Rect().also { inst.uiAutomation.rootInActiveWindow.getBoundsInScreen(it) }
            assertTrue(root.contains(closeBounds)); assertTrue(root.height() / density <= 540)
            key(KeyEvent.KEYCODE_DPAD_UP); focus("仓库列表说明")
            key(KeyEvent.KEYCODE_DPAD_RIGHT); focus(choices.first().origin)
            for (choice in choices.drop(1)) { key(KeyEvent.KEYCODE_DPAD_DOWN); focus(choice.origin) }
            assertEquals(closeBounds, bounds("关闭")); assertTrue(root.contains(bounds(choices.last().origin)))
            assertTrue(nodes().any { it.text?.toString()?.contains("空仓") == true })
            val target = bounds(choices.last().origin); val now = SystemClock.uptimeMillis()
            key(KeyEvent.KEYCODE_DPAD_DOWN); focus("关闭")
            inst.setInTouchMode(true)
            for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
                val event = MotionEvent.obtain(now, SystemClock.uptimeMillis(), action, target.exactCenterX(), target.exactCenterY(), 0)
                inst.sendPointerSync(event); event.recycle()
            }
            delay(200); inst.setInTouchMode(false)
            assertEquals(1, selected.get())
            inst.waitForIdleSync(); delay(300)
            inst.uiAutomation.takeScreenshot()?.let { bitmap -> File(context.filesDir, "repository-choice-large.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }; bitmap.recycle() }
            inst.setInTouchMode(true)
            val closeTime = SystemClock.uptimeMillis()
            for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
                val event = MotionEvent.obtain(closeTime, SystemClock.uptimeMillis(), action, closeBounds.exactCenterX(), closeBounds.exactCenterY(), 0)
                inst.sendPointerSync(event); event.recycle()
            }
            delay(200)
            assertEquals(1, closed.get()); assertEquals(1, selected.get())
            File(context.filesDir, "repository-choice-viewport.json").writeText(JSONObject().put("status", "passed")
                .put("logicalHeightDp", 540).put("textScale", 200).put("allEightRowsReachableByRemote", true)
                .put("emptyWarehouseStatusVisible", true).put("closeFixedAndVisible", true).put("touchSelectionWorks", true)
                .put("realTvHardwareVerified", false).toString(2))
        } finally { withContext(Dispatchers.Main) { activity.finish() } }
    }
}
