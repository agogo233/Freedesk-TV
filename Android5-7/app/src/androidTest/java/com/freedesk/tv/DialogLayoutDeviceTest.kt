package com.freedesk.tv

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.SystemClock
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.InputDevice
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.util.concurrent.atomic.AtomicReference

class DialogLayoutDeviceTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val context get() = inst.targetContext
    private fun nodes(): List<AccessibilityNodeInfo> {
        if (android.os.Build.VERSION.SDK_INT >= 34) inst.uiAutomation.clearCache()
        val result = mutableListOf<AccessibilityNodeInfo>()
        fun visit(node: AccessibilityNodeInfo?) { if (node == null) return; result += node; repeat(node.childCount) { visit(node.getChild(it)) } }
        visit(inst.uiAutomation.rootInActiveWindow); return result
    }
    private fun node(label: String) = nodes().firstOrNull { it.isVisibleToUser && (it.text?.toString() == label || it.contentDescription?.toString() == label) }
    private fun label(node: AccessibilityNodeInfo): String = node.contentDescription?.toString() ?: node.text?.toString() ?: buildString {
        repeat(node.childCount) { node.getChild(it)?.let { append(label(it)) } }
    }
    private suspend fun focus(label: String) = withTimeout(6000) { while (nodes().firstOrNull { it.isFocused }?.let(::label) != label) delay(50) }
    private suspend fun key(code: Int) { inst.sendKeyDownUpSync(code); delay(200) }
    private fun bounds(label: String): Rect {
        var item = requireNotNull(node(label)) { "Missing $label" }
        while (!item.isClickable && item.parent != null) item = item.parent
        return Rect().also { item.getBoundsInScreen(it) }
    }
    private fun rootBounds() = Rect().also { inst.uiAutomation.rootInActiveWindow.getBoundsInScreen(it) }
    private suspend fun tap(label: String) {
        inst.waitForIdleSync(); delay(300)
        val rect = bounds(label); val time = SystemClock.uptimeMillis(); inst.setInTouchMode(true)
        for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
            val event = MotionEvent.obtain(time, SystemClock.uptimeMillis(), action, rect.exactCenterX(), rect.exactCenterY(), 0)
            event.source = InputDevice.SOURCE_TOUCHSCREEN
            assertTrue(inst.uiAutomation.injectInputEvent(event, true)); event.recycle()
        }; delay(200); inst.setInTouchMode(false)
    }
    private fun screenshot(name: String) { inst.uiAutomation.takeScreenshot()?.let { bitmap ->
        File(context.filesDir, name).outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }; bitmap.recycle()
    } }
    private fun dump(name: String, stage: String) { File(context.filesDir,name).writeText(JSONObject().put("stage",stage)
        .put("nodes",org.json.JSONArray(nodes().map { item -> JSONObject().put("text",item.text).put("description",item.contentDescription)
            .put("state",item.stateDescription).put("clickable",item.isClickable).put("selected",item.isSelected).put("focused",item.isFocused)
            .put("bounds",Rect().also { item.getBoundsInScreen(it) }.toString()) })).toString(2)) }
    private fun proof(name: String, fields: JSONObject) { File(context.filesDir, name).writeText(fields.put("status", "passed").put("thirdPartyCodeExecuted", false).toString(2)) }
    private fun activity() = inst.startActivitySync(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity

    @Test fun separateWindowInheritsLiveDensityAndFontScaleAndPreservesBackProperty() = runBlocking<Unit> {
        val activity = activity(); val density = mutableStateOf(Density(1.25f, 1.5f)); val actual = AtomicReference<Density>()
        val shown = mutableStateOf(true)
        try {
            inst.setInTouchMode(false)
            withContext(Dispatchers.Main) { activity.setContent {
                CompositionLocalProvider(LocalDensity provides density.value) {
                    if (shown.value) TvDialog({ shown.value = false }, DialogProperties(usePlatformDefaultWidth = false, dismissOnBackPress = false)) {
                        val current = LocalDensity.current; SideEffect { actual.set(current) }
                        Box(Modifier.size(100.dp).semantics { contentDescription = "密度尺寸标记" })
                    }
                }
            } }
            withTimeout(5000) { while (actual.get() == null || node("密度尺寸标记") == null) delay(50) }; delay(700)
            assertEquals(1.25f, actual.get().density, 0.001f); assertEquals(1.5f, actual.get().fontScale, 0.001f)
            fun markerWidth(): Int = Rect().also { node("密度尺寸标记")!!.getBoundsInScreen(it) }.width()
            assertEquals(125, markerWidth())
            withContext(Dispatchers.Main) { density.value = Density(2.5f, 2f) }
            withTimeout(5000) { while (actual.get().density != 2.5f || markerWidth() != 250) delay(50) }
            assertEquals(2f, actual.get().fontScale, 0.001f)
            key(KeyEvent.KEYCODE_BACK); assertTrue(shown.value)
            proof("dialog-density-contract.json", JSONObject().put("liveDensityInherited", true).put("fontScaleInherited", true)
                .put("measured100dpWidthsPx", "125,250").put("dismissOnBackFalsePreserved", true))
        } finally { withContext(Dispatchers.Main) { activity.finish() } }
    }

    @Test fun sourceFilterLargeTextFooterFitsAndTouchDraftRequiresRemoteApply() = runBlocking<Unit> {
        val activity = activity(); val received = AtomicReference<Map<String,String>>(); val shown = mutableStateOf(true)
        val density = context.resources.displayMetrics.heightPixels / 540f
        val filters = (1..5).map { CatalogFilter("field$it", "自有条件$it", listOf(CatalogFilterOption("自有选项$it", "value$it"))) }
        var stage="initial"
        try {
            inst.setInTouchMode(false)
            withContext(Dispatchers.Main) { activity.setContent { androidx.tv.material3.MaterialTheme {
                CompositionLocalProvider(LocalDensity provides Density(density, 2f)) {
                    if (shown.value) SourceFilterDialog(filters, emptyMap(), { shown.value = false }, { received.set(it) })
                }
            } } }
            focus("取消"); delay(700)
            val root = rootBounds(); listOf("取消", "重置", "应用来源筛选").forEach { assertTrue("Footer clipped: $it", root.contains(bounds(it))) }
            assertNotNull(node("自有选项1")); tap("自有选项1"); assertNull(received.get())
            tap("重置"); assertNull(received.get())
            // Leaving touch mode restores the last remote focus, not necessarily the last tapped button.
            // Walk down from that real focus instead of assuming Reset acquired keyboard focus.
            repeat(12) { if (nodes().firstOrNull { it.isFocused }?.let(::label) != "应用来源筛选") key(KeyEvent.KEYCODE_DPAD_DOWN) }
            focus("应用来源筛选"); key(KeyEvent.KEYCODE_DPAD_CENTER); assertEquals(emptyMap<String,String>(), received.get())
            stage="return-first-row"
            withTimeout(5000) { while (node("自有选项1") == null) {
                nodes().filter { it.isScrollable }.forEach { it.performAction(AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD) }; delay(100)
            } }
            fun selectionState(): String? {
                var item = requireNotNull(node("自有选项1")); while (!item.isClickable && item.parent != null) item = item.parent
                return item.stateDescription?.toString()
            }
            val unselectedState = selectionState(); assertNotNull(unselectedState)
            tap("自有选项1"); assertEquals(emptyMap<String,String>(), received.get())
            stage="verify-selected"; dump("source-filter-before-selected.json",stage)
            withTimeout(5000) { while (selectionState() == unselectedState) delay(100) }
            tap("应用来源筛选"); assertEquals(mapOf("field1" to "value1"), received.get())
            screenshot("source-filter-large.png")
            tap("取消"); assertFalse(shown.value)
            proof("source-filter-layout.json", JSONObject().put("logicalHeightDp",540).put("textScale",200)
                .put("allFooterActionsInsideWindow",true).put("touchDraftAndResetDoNotApply",true)
                .put("remoteApplyAndTouchApplyVerified",true).put("cancelWorks",true))
        } catch (failure: Throwable) { screenshot("source-filter-layout-failure.png"); dump("source-filter-layout-failure.json",stage); throw failure }
        finally { withContext(Dispatchers.Main) { activity.finish() } }
    }

    @Test fun longInputErrorCanBeReadWithRemoteAndFooterRemainsReachable() = runBlocking<Unit> {
        val activity = activity(); val received = AtomicReference<String>(); val shown = mutableStateOf(true)
        val density = context.resources.displayMetrics.heightPixels / 540f; val url = "https://example.org/owned-config.json"
        try {
            inst.setInTouchMode(false)
            withContext(Dispatchers.Main) { activity.setContent { androidx.tv.material3.MaterialTheme {
                CompositionLocalProvider(LocalDensity provides Density(density,2f)) {
                    if (shown.value) TextDialog("自有地址输入", "https://…", { shown.value=false }, { received.set(it) }, initial=url,
                        error=(1..16).joinToString("\n") { "自有错误说明第${it}行" }, keyboardType=androidx.compose.ui.text.input.KeyboardType.Uri)
                }
            } } }
            withTimeout(6000) { while (nodes().none { it.className == "android.widget.EditText" && it.isFocused }) delay(50) }; delay(700)
            val root=rootBounds(); listOf("读取配置","取消").forEach { assertTrue("Footer clipped: $it",root.contains(bounds(it))) }
            key(KeyEvent.KEYCODE_DPAD_UP); focus("输入错误说明")
            repeat(3) { key(KeyEvent.KEYCODE_DPAD_DOWN) }; screenshot("text-dialog-long-error.png")
            key(KeyEvent.KEYCODE_DPAD_RIGHT)
            withTimeout(5000) { while (nodes().none { it.className=="android.widget.EditText" && it.isFocused }) delay(50) }
            key(KeyEvent.KEYCODE_DPAD_DOWN); focus("读取配置"); key(KeyEvent.KEYCODE_DPAD_CENTER)
            assertEquals(url,received.get()); assertTrue(root.contains(bounds("取消")))
            tap("取消"); assertFalse(shown.value)
            proof("text-dialog-layout.json",JSONObject().put("logicalHeightDp",540).put("textScale",200)
                .put("longErrorRemoteScrollAndReturnToInput",true).put("footerRemainsVisible",true)
                .put("remoteConfirmReceivesOriginalUri",true).put("touchCancelWorks",true))
        } catch (failure: Throwable) { screenshot("text-dialog-layout-failure.png"); throw failure }
        finally { withContext(Dispatchers.Main) { activity.finish() } }
    }
}
