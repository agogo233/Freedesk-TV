package com.freedesk.tv

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.SystemClock
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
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
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class ImportPreviewViewportDeviceTest {
    private val inst get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = inst.targetContext
    private fun nodes(): List<AccessibilityNodeInfo> {
        inst.uiAutomation.clearCache()
        val result = mutableListOf<AccessibilityNodeInfo>()
        fun visit(node: AccessibilityNodeInfo?) { if (node == null) return; result += node; repeat(node.childCount) { visit(node.getChild(it)) } }
        visit(inst.uiAutomation.rootInActiveWindow); return result
    }
    private fun label(node: AccessibilityNodeInfo): String = node.contentDescription?.toString() ?: buildString {
        node.text?.let { append(it) }; repeat(node.childCount) { node.getChild(it)?.let { append(label(it)) } }
    }
    private suspend fun focus(expected: String) {
        withTimeout(5000) { while (nodes().firstOrNull { it.isFocused }?.let(::label) != expected) delay(50) }
    }
    private suspend fun key(code: Int) { inst.sendKeyDownUpSync(code); delay(200) }
    private fun button(label: String): Rect {
        var node = nodes().first { it.text?.toString() == label && it.isVisibleToUser }
        while (!node.isClickable) node = node.parent ?: error("Missing clickable ancestor")
        return Rect().also { node.getBoundsInScreen(it) }
    }
    private fun visible(rect: Rect) {
        val root = Rect().also { inst.uiAutomation.rootInActiveWindow.getBoundsInScreen(it) }
        assertTrue("Clipped action: $rect / $root", root.contains(rect))
        assertTrue(rect.top >= 0 && rect.bottom <= context.resources.displayMetrics.heightPixels)
    }
    private fun pointer(action: Int, down: Long, x: Float, y: Float) {
        val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, x, y, 0).apply { source = InputDevice.SOURCE_TOUCHSCREEN }
        try { inst.uiAutomation.injectInputEvent(event, true) } finally { event.recycle() }
    }
    @Test fun busySaveIgnoresConfirmCancelWarehouseAndBackUntilItFinishes() = runBlocking<Unit> {
        val activity = inst.startActivitySync(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
        val busy = mutableStateOf(true); val shown = mutableStateOf(true)
        val confirmed = AtomicInteger(); val cancelled = AtomicInteger(); val opened = AtomicInteger()
        val preview = ImportResult(listOf(Source("owned-busy-preview", "自有", "https://example.org/owned", 1)),
            listOf("自有仓" to "https://example.org/owned.json"), emptyList(), "https://example.org/busy.json")
        suspend fun click(label: String) {
            withTimeout(5000) { while (true) {
                var node = nodes().firstOrNull { it.text?.toString() == label && it.isVisibleToUser }
                while (node != null && !node.isClickable) node = node.parent
                if (node?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true) break
                delay(40)
            } }; delay(100)
        }
        try {
            withContext(Dispatchers.Main) { activity.setContent { androidx.tv.material3.MaterialTheme {
                if (shown.value) ImportPreviewDialog(preview, emptyList(),
                    { cancelled.incrementAndGet(); shown.value = false }, { confirmed.incrementAndGet(); shown.value = false },
                    busy = busy.value, showParent = true, back = { cancelled.incrementAndGet() }, openWarehouse = { _, _ -> opened.incrementAndGet() })
            } } }
            click("导入这些来源"); click("取消"); click("上一级仓库"); click("打开仓库：自有仓")
            key(KeyEvent.KEYCODE_BACK)
            assertEquals(0, confirmed.get()); assertEquals(0, cancelled.get()); assertEquals(0, opened.get())
            assertTrue(nodes().any { it.text?.toString() == "确认导入" })
            inst.setInTouchMode(false)
            withContext(Dispatchers.Main) { busy.value = false }
            focus("取消"); key(KeyEvent.KEYCODE_DPAD_LEFT); focus("导入这些来源"); key(KeyEvent.KEYCODE_DPAD_CENTER)
            assertEquals(1, confirmed.get()); assertEquals(0, cancelled.get()); assertEquals(0, opened.get())
            File(context.filesDir, "import-preview-busy.json").writeText(JSONObject().put("status", "passed")
                .put("busyConfirmCancelWarehouseAndBackIgnored", true).put("confirmWorksAfterSaveFinishes", true)
                .put("fixtureImportOrNetworkExecuted", false).toString(2))
        } finally { withContext(Dispatchers.Main) { activity.finish() } }
    }

    @Test fun warehouseOnlyPreviewOpensEligibleEntryButKeepsCycleAndDepthGuards() = runBlocking<Unit> {
        val activity = inst.startActivitySync(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
        val cycle = "https://example.org/owned-cycle.json"; val target = "https://example.org/owned-target.json"
        val preview = ImportResult(emptyList(), listOf("自有循环" to cycle, "自有可用" to target), emptyList(), "https://example.org/owned-multi.json")
        val shown = mutableStateOf(true); val chain = mutableStateOf(listOf(cycle))
        val opened = AtomicReference(""); val cancelled = AtomicInteger(); val confirmed = AtomicInteger()
        try {
            inst.setInTouchMode(false)
            withContext(Dispatchers.Main) { activity.setContent { androidx.tv.material3.MaterialTheme {
                if (shown.value) ImportPreviewDialog(preview, chain.value,
                    { cancelled.incrementAndGet(); shown.value = false },
                    { confirmed.incrementAndGet(); shown.value = false },
                    openWarehouse = { name, url -> opened.set("$name|$url"); shown.value = false })
            } } }
            focus("取消")
            assertTrue(nodes().none { it.text?.toString() == "导入这些来源" })
            assertTrue(nodes().any { it.text?.toString() == "保存仓库目录" })
            assertTrue(nodes().any { it.text?.toString()?.contains("循环引用") == true })
            key(KeyEvent.KEYCODE_DPAD_UP); focus("导入内容说明")
            key(KeyEvent.KEYCODE_DPAD_RIGHT); focus("打开仓库：自有可用")
            key(KeyEvent.KEYCODE_DPAD_CENTER)
            withTimeout(3000) { while (nodes().any { it.text?.toString() == "确认导入" }) delay(40) }
            assertEquals("自有可用|$target", opened.get()); assertEquals(0, confirmed.get()); assertEquals(0, cancelled.get())
            withContext(Dispatchers.Main) { chain.value = listOf(cycle, "https://example.org/owned-a.json", "https://example.org/owned-b.json"); shown.value = true }
            focus("取消")
            assertTrue(nodes().none { it.text?.toString()?.startsWith("打开仓库：") == true })
            assertTrue(nodes().any { it.text?.toString()?.contains("深度已达 3 层上限") == true })
            key(KeyEvent.KEYCODE_DPAD_UP); focus("导入内容说明")
            key(KeyEvent.KEYCODE_DPAD_RIGHT); focus("取消")
            key(KeyEvent.KEYCODE_BACK)
            withTimeout(3000) { while (cancelled.get() != 1) delay(40) }
            assertEquals("自有可用|$target", opened.get()); assertEquals(0, confirmed.get())
            File(context.filesDir, "import-preview-guards.json").writeText(JSONObject().put("status", "passed")
                .put("warehouseOnlyHasDirectorySaveButNoSiteImportAction", true).put("remoteOpensEligibleWarehouseCallback", true)
                .put("cycleEntryHasNoOpenAction", true).put("depthLimitHasNoOpenAction", true)
                .put("backDismisses", true).put("fixtureImportOrWarehouseRequestExecuted", false).toString(2))
        } finally { withContext(Dispatchers.Main) { activity.finish() } }
    }

    @Test fun longPreviewKeepsActionsVisibleWithRemoteAndTouchAt540dpHeightAndLargeText() = runBlocking<Unit> {
        val activity = inst.startActivitySync(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
        val rows = JSONArray()
        var normalTextHeight = 0
        val density = context.resources.displayMetrics.heightPixels / 540f
        val preview = ImportResult(listOf(Source("owned-preview", "自有预览", "https://example.org/owned", 1)),
            (1..20).map { "自有仓${it.toString().padStart(2, '0')}" to "https://example.org/owned-$it.json" },
            (1..12).map { "检查说明${it.toString().padStart(2, '0')}：" + "这是自有长内容，用于核对完整说明可滚动浏览，浏览不会执行来源或导入。".repeat(3) },
            "https://example.org/owned-preview.json", (1..4).map { "差异$it：" + "保留收藏历史，移除来源将显示失联。".repeat(3) })
        try {
            for (scale in listOf(100, 200)) {
                val visible = mutableStateOf(true)
                val cancelled = AtomicInteger(); val confirmed = AtomicInteger(); val opened = AtomicInteger()
                suspend fun show() {
                    withContext(Dispatchers.Main) { visible.value = true; activity.setContent { androidx.tv.material3.MaterialTheme {
                        CompositionLocalProvider(LocalDensity provides Density(density, scale / 100f)) {
                            if (visible.value) ImportPreviewDialog(preview, emptyList(),
                                { cancelled.incrementAndGet(); visible.value = false },
                                { confirmed.incrementAndGet(); visible.value = false },
                                showParent = true, back = { cancelled.incrementAndGet(); visible.value = false },
                                openWarehouse = { _, _ -> opened.incrementAndGet(); visible.value = false })
                        }
                    } } }
                    withTimeout(5000) { while (nodes().none { it.text?.toString() == "确认导入" }) delay(50) }
                    delay(300)
                }
                inst.setInTouchMode(false); show(); focus("取消")
                val cancelBounds = button("取消"); val confirmBounds = button("导入这些来源")
                val cancelText = Rect().also { nodes().first { it.text?.toString() == "取消" }.getBoundsInScreen(it) }
                if (scale == 100) normalTextHeight = cancelText.height() else assertTrue("Dialog ignored font scale", cancelText.height() > normalTextHeight * 1.5)
                visible(cancelBounds); visible(confirmBounds); visible(button("上一级仓库"))
                key(KeyEvent.KEYCODE_DPAD_UP); focus("上一级仓库")
                key(KeyEvent.KEYCODE_DPAD_UP); focus("导入内容说明")
                repeat(3) { key(KeyEvent.KEYCODE_DPAD_DOWN) }
                key(KeyEvent.KEYCODE_DPAD_RIGHT); focus("打开仓库：自有仓01")
                for (index in 2..20) { key(KeyEvent.KEYCODE_DPAD_DOWN); focus("打开仓库：自有仓${index.toString().padStart(2, '0')}") }
                assertEquals(cancelBounds, button("取消")); assertEquals(confirmBounds, button("导入这些来源"))
                val last = button("打开仓库：自有仓20"); visible(last)
                inst.waitForIdleSync(); delay(300)
                inst.uiAutomation.takeScreenshot()?.let { bitmap ->
                    File(context.filesDir, "import-preview-$scale.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }; bitmap.recycle()
                }
                key(KeyEvent.KEYCODE_DPAD_DOWN); focus("上一级仓库")
                key(KeyEvent.KEYCODE_DPAD_DOWN); focus("取消")
                key(KeyEvent.KEYCODE_DPAD_LEFT); focus("导入这些来源")
                key(KeyEvent.KEYCODE_DPAD_RIGHT); focus("取消")
                key(KeyEvent.KEYCODE_DPAD_CENTER)
                withTimeout(3000) { while (nodes().any { it.text?.toString() == "确认导入" }) delay(40) }
                assertEquals(1, cancelled.get()); assertEquals(0, confirmed.get()); assertEquals(0, opened.get())

                inst.setInTouchMode(true); show()
                val before = nodes().filter { it.isVisibleToUser }.mapNotNull { it.text?.toString() }
                val body = Rect().also { nodes().first { it.contentDescription?.toString() == "导入内容说明" }.getBoundsInScreen(it) }
                val down = SystemClock.uptimeMillis()
                pointer(MotionEvent.ACTION_DOWN, down, body.exactCenterX(), body.bottom - 20f)
                for (step in 1..12) { pointer(MotionEvent.ACTION_MOVE, down, body.exactCenterX(), body.bottom - 20f - (body.height() - 40f) * step / 12); delay(20) }
                pointer(MotionEvent.ACTION_UP, down, body.exactCenterX(), body.top + 20f)
                delay(400)
                val after = nodes().filter { it.isVisibleToUser }.mapNotNull { it.text?.toString() }
                assertNotEquals("Touch swipe did not move preview", before, after)
                assertEquals(cancelBounds, button("取消")); assertEquals(confirmBounds, button("导入这些来源"))
                val target = button("取消"); val tap = SystemClock.uptimeMillis()
                pointer(MotionEvent.ACTION_DOWN, tap, target.exactCenterX(), target.exactCenterY())
                pointer(MotionEvent.ACTION_UP, tap, target.exactCenterX(), target.exactCenterY())
                withTimeout(3000) { while (cancelled.get() != 2) delay(40) }
                assertEquals(0, confirmed.get()); assertEquals(0, opened.get())
                rows.put(JSONObject().put("textScale", scale).put("logicalDisplayHeightDp", 540)
                    .put("cancelTextHeightPx", cancelText.height()).put("injectedDensity", density)
                    .put("parentActionVisibleAndRemoteReachable", true).put("all20WarehousesReachableByRemote", true).put("footerFixedAndVisible", true)
                    .put("touchSwipeScrolled", true).put("remoteAndTouchCancelWorked", true))
            }
            File(context.filesDir, "import-preview-viewport.json").writeText(JSONObject().put("status", "passed").put("cases", rows)
                .put("viewportScope", "540dp logical height on Huawei, not a real TV/4K hardware test")
                .put("fixtureImportOrWarehouseRequestExecuted", false).toString(2))
        } catch (failure: Throwable) {
            File(context.filesDir, "import-preview-failure.json").writeText(JSONObject().put("status", "failed")
                .put("error", failure.message).put("focused", nodes().firstOrNull { it.isFocused }?.let(::label))
                .put("visibleText", JSONArray(nodes().filter { it.isVisibleToUser }.mapNotNull { it.text?.toString() })).toString(2))
            inst.uiAutomation.takeScreenshot()?.let { bitmap ->
                File(context.filesDir, "import-preview-failure.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }; bitmap.recycle()
            }
            throw failure
        } finally { withContext(Dispatchers.Main) { activity.finish() } }
    }
}
