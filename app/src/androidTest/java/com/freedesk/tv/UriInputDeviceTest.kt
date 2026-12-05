package com.freedesk.tv

import android.content.Intent
import android.graphics.Rect
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.util.concurrent.atomic.AtomicReference

class UriInputDeviceTest {
    @Test fun currentImePreservesAsciiUrlPunctuationAndConfirmReceivesIt() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val activity = instrumentation.startActivitySync(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
        val entered = AtomicReference(""); val captured = AtomicReference("")
        val url = "http://xn--z7x900a.net/tv"
        fun find(predicate: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo? {
            if (android.os.Build.VERSION.SDK_INT >= 34) instrumentation.uiAutomation.clearCache()
            fun visit(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
                if (node == null) return null
                if (android.os.Build.VERSION.SDK_INT < 34 && !node.refresh()) return null
                if (predicate(node)) return node
                repeat(node.childCount) { visit(node.getChild(it))?.let { found -> return found } }; return null
            }
            return visit(instrumentation.uiAutomation.rootInActiveWindow)
        }
        try {
            withContext(Dispatchers.Main) { activity.setContent { androidx.tv.material3.MaterialTheme {
                TextDialog("原创地址输入验证", "https://…", {}, { captured.set(it) }, keyboardType = androidx.compose.ui.text.input.KeyboardType.Uri)
            } } }
            withTimeout(5000) { while (find { it.className == "android.widget.EditText" && it.isFocused } == null) delay(50) }
            instrumentation.sendStringSync(url)
            withTimeout(3000) { while (find { it.className == "android.widget.EditText" }?.text.isNullOrEmpty()) delay(50) }
            entered.set(find { it.className == "android.widget.EditText" }!!.text.toString())
            assertEquals(url, entered.get())
            val bounds = Rect(); find { it.text?.toString() == "读取配置" }!!.getBoundsInScreen(bounds)
            val down = SystemClock.uptimeMillis()
            for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
                val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, bounds.exactCenterX(), bounds.exactCenterY(), 0).apply { source = InputDevice.SOURCE_TOUCHSCREEN }
                try { instrumentation.uiAutomation.injectInputEvent(event, true) } finally { event.recycle() }
            }
            withTimeout(3000) { while (captured.get().isEmpty()) delay(50) }
            assertEquals(url, captured.get())
            File(context.filesDir, "uri-input.json").writeText(JSONObject().put("status", "passed").put("asciiUrlPreservedByCurrentIme", true)
                .put("realConfirmCallback", true).put("networkRequested", false).toString(2))
        } catch (failure: Throwable) {
            File(context.filesDir, "uri-input.json").writeText(JSONObject().put("status", "failed").put("ownedTypedValue", entered.get()).put("exceptionType", failure.javaClass.name).toString(2)); throw failure
        } finally { withContext(Dispatchers.Main) { activity.finish() } }
    }
}
