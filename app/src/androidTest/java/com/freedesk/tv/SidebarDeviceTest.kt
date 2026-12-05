package com.freedesk.tv

import android.content.Intent
import android.graphics.Rect
import android.view.KeyEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File

class SidebarDeviceTest {
    private var phase = "startup"
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext
    private val navigation = listOf("首页", "影视", "直播", "YouTube", "音乐", "搜索", "我的", "来源", "设置")
    private fun label(node: AccessibilityNodeInfo?): String = if (node == null) "" else buildString {
        node.text?.let { append(it); append(' ') }; repeat(node.childCount) { append(label(node.getChild(it))) }
    }.trim()
    private fun focused(): AccessibilityNodeInfo? {
        if (android.os.Build.VERSION.SDK_INT >= 33) instrumentation.uiAutomation.clearCache()
        fun find(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
            if (node == null || node.isFocused) return node
            repeat(node.childCount) { find(node.getChild(it))?.let { return it } }
            return null
        }
        return find(instrumentation.uiAutomation.rootInActiveWindow)
    }
    private suspend fun keys(vararg codes: Int) { codes.forEach { instrumentation.sendKeyDownUpSync(it); delay(160) } }
    private suspend fun focus(text: String) {
        try { withTimeout(10000) { while (label(focused()) != text) delay(50) } }
        catch (failure: TimeoutCancellationException) {
            val data = JSONObject().put("expected", text).put("focused", label(focused())).put("tree", label(instrumentation.uiAutomation.rootInActiveWindow))
                .put("generatedAtMs", System.currentTimeMillis()).put("phase", phase)
            File(context.filesDir, "sidebar-failure.json").writeText(data.toString(2))
            instrumentation.uiAutomation.takeScreenshot().let { bitmap ->
                File(context.filesDir, "sidebar-failure.png").outputStream().use { bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }; bitmap.recycle()
            }
            throw AssertionError("Expected focus '$text', actual '${label(focused())}'", failure)
        }
    }
    private fun bounds(): Rect = Rect().also { focused()!!.getBoundsInScreen(it) }
    private fun visible() {
        val root = Rect(); instrumentation.uiAutomation.rootInActiveWindow.getBoundsInScreen(root)
        assertTrue("Focus clipped: ${bounds()} $root", root.contains(bounds()))
    }

    @Test fun leftNavigationIsVerticalConfirmOnlyAndRestoresContentAtNormalAndLargeText() = runBlocking {
        val preferences = context.getSharedPreferences("display", 0); val previous = preferences.all
        var activity: MainActivity? = null
        try {
            for (scale in listOf(100, 200)) {
                phase = "$scale:startup"
                instrumentation.setInTouchMode(false)
                preferences.edit().putInt("textScale", scale).putInt("safeInset", 0).putBoolean("compactLayout", true).commit()
                activity = instrumentation.startActivitySync(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
                val current = activity!!
                val model = ViewModelProvider(current)[AppModel::class.java]
                withContext(Dispatchers.Main) {
                    model.page("首页")
                    current.setContent {
                        val state by model.state.collectAsState()
                        // Empty owned state avoids contacting any user source during focus verification.
                        Box(Modifier.fillMaxSize().semantics { contentDescription = "owned-sidebar-$scale" }) {
                            FreedeskApp(AppState(page = state.page), model, null, {}, {}, {}, {}, 0)
                        }
                    }
                }
                // The initial activity also shows Home: wait for this owned composition, not its old labels.
                fun owned(node: AccessibilityNodeInfo?): Boolean = node != null &&
                    (node.contentDescription?.toString() == "owned-sidebar-$scale" || (0 until node.childCount).any { owned(node.getChild(it)) })
                withTimeout(10000) {
                    while (true) {
                        if (android.os.Build.VERSION.SDK_INT >= 33) instrumentation.uiAutomation.clearCache()
                        if (owned(instrumentation.uiAutomation.rootInActiveWindow) && withContext(Dispatchers.Main) { current.hasWindowFocus() }) break
                        delay(50)
                    }
                }
                instrumentation.waitForIdleSync()
                focus("添加来源"); val contentBounds = bounds()
                phase = "$scale:initial-content-to-sidebar"
                keys(KeyEvent.KEYCODE_DPAD_LEFT); focus("首页"); visible()
                val sidebarX = bounds().left
                assertTrue(sidebarX < contentBounds.left)
                for (name in navigation.drop(1)) {
                    phase = "$scale:sidebar-down-$name"
                    keys(KeyEvent.KEYCODE_DPAD_DOWN); focus(name); visible()
                    assertEquals(sidebarX, bounds().left)
                    assertEquals("Focusing a destination must not switch the page", "首页", model.state.value.page)
                }
                phase = "$scale:confirm-settings"
                keys(KeyEvent.KEYCODE_DPAD_CENTER); focus("外观")
                assertEquals("设置", model.state.value.page)
                phase = "$scale:settings-roundtrip"
                keys(KeyEvent.KEYCODE_DPAD_LEFT); focus("设置"); visible()
                keys(KeyEvent.KEYCODE_DPAD_RIGHT); focus("外观"); visible()
                keys(KeyEvent.KEYCODE_DPAD_LEFT); focus("设置")
                phase = "$scale:sidebar-up-to-home"
                repeat(navigation.size - 1) { keys(KeyEvent.KEYCODE_DPAD_UP) }; focus("首页")
                assertEquals("设置", model.state.value.page)
                phase = "$scale:confirm-home"
                keys(KeyEvent.KEYCODE_DPAD_CENTER); focus("添加来源")
                phase = "$scale:home-roundtrip"
                keys(KeyEvent.KEYCODE_DPAD_LEFT); focus("首页")
                keys(KeyEvent.KEYCODE_DPAD_RIGHT); focus("添加来源"); visible()
                val screenshot = instrumentation.uiAutomation.takeScreenshot()
                File(context.filesDir, "sidebar-$scale.png").outputStream().use { screenshot.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
                screenshot.recycle()
                withContext(Dispatchers.Main) { current.finish() }
                withTimeout(10000) { while (!withContext(Dispatchers.Main) { current.isDestroyed }) delay(50) }
                activity = null
            }
            File(context.filesDir, "sidebar-verification.json").writeText(JSONObject().put("status", "passed").put("generatedAtMs", System.currentTimeMillis())
                .put("sixKeysOnly", true).put("allNineDestinationsVertical", true).put("destinationCount", navigation.size).put("focusDoesNotSwitchPage", true)
                .put("confirmSwitchesPage", true).put("sidebarContentRoundtrip", true).put("fontScales", "100,200").put("ownedEmptyStateOnly", true).toString(2))
        } finally {
            withContext(Dispatchers.Main) { activity?.finish() }
            val restore = preferences.edit().clear()
            previous.forEach { (key, value) -> when (value) { is Int -> restore.putInt(key, value); is Boolean -> restore.putBoolean(key, value); is String -> restore.putString(key, value); is Long -> restore.putLong(key, value); is Float -> restore.putFloat(key, value) } }
            restore.commit()
        }
    }
}
