package com.freedesk.tv

import android.content.Intent
import android.graphics.Rect
import android.os.SystemClock
import android.view.MotionEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.ui.Modifier
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

class OutlineUiDeviceTest {
    @Test fun allPathsParseAndEntireCardIsOneClickTarget() {
        for (glyph in ActionGlyph.entries) {
            assertFalse(glyph.name, androidx.compose.ui.graphics.vector.PathParser().parsePathString(glyph.outline).toPath().isEmpty)
            assertNotNull(glyph.name, androidx.core.graphics.PathParser.createPathFromPathData(glyph.outline))
        }
        val inst = InstrumentationRegistry.getInstrumentation()
        val activity = inst.startActivitySync(Intent(inst.targetContext, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
        val clicks = AtomicInteger()
        val title = "整框边角点击测试资源"
        try {
            inst.waitForIdleSync()
            inst.runOnMainSync { activity.setContent {
                Column {
                    MediaCard(Media("owned-card", "owned", "owned", title, remark = "长条资源卡"), false,
                        Modifier.fillMaxWidth()) { clicks.incrementAndGet() }
                    TvAction("返回") {}
                }
            } }
            fun find(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
                if (node == null) return null
                if (node.contentDescription?.toString()?.contains(title) == true || node.text?.toString() == title) {
                    var target: AccessibilityNodeInfo? = node
                    while (target != null && !target.isClickable) target = target.parent
                    if (target != null) return target
                }
                repeat(node.childCount) { find(node.getChild(it))?.let { found -> return found } }
                return null
            }
            val deadline = SystemClock.uptimeMillis() + 10_000
            var node: AccessibilityNodeInfo? = null
            while (node == null && SystemClock.uptimeMillis() < deadline) {
                inst.uiAutomation.clearCache()
                node = find(inst.uiAutomation.rootInActiveWindow)
                if (node == null) SystemClock.sleep(80)
            }
            if (node == null) {
                inst.uiAutomation.takeScreenshot()?.let { bitmap ->
                    java.io.File(inst.targetContext.filesDir, "outline-card-failure.png").outputStream().use {
                        bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)
                    }; bitmap.recycle()
                }
            }
            val bounds = Rect(); requireNotNull(node).getBoundsInScreen(bounds)
            val inset = (12 * activity.resources.displayMetrics.density).toInt()
            for ((x, y) in listOf(bounds.left + inset to bounds.top + inset,
                bounds.right - inset to bounds.bottom - inset, bounds.centerX() to bounds.centerY())) {
                val before = clicks.get(); val now = SystemClock.uptimeMillis()
                for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
                    val event = MotionEvent.obtain(now, SystemClock.uptimeMillis(), action, x.toFloat(), y.toFloat(), 0)
                    try { assertTrue(inst.uiAutomation.injectInputEvent(event, true)) } finally { event.recycle() }
                }
                inst.waitForIdleSync(); assertEquals(before + 1, clicks.get())
            }
            inst.runOnMainSync {
                val dialog = android.app.AlertDialog.Builder(activity).setPositiveButton("确定", null)
                    .setNegativeButton("取消", null).showWithActionIcons()
                try {
                    assertNotNull(dialog.getButton(-1).compoundDrawablesRelative[0])
                    assertNotNull(dialog.getButton(-2).compoundDrawablesRelative[0])
                } finally { dialog.dismiss() }
            }
        } finally { inst.runOnMainSync { activity.finish() } }
    }
}
