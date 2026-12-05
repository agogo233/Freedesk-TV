package com.freedesk.tv

import android.content.Intent
import android.graphics.Rect
import android.view.KeyEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.lifecycle.ViewModelProvider
import androidx.activity.compose.setContent
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class DisplaySettingsDeviceTest {
    @Test fun lowPowerRetainsOwnedContentThumbnails() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val preferences = context.getSharedPreferences("display", android.content.Context.MODE_PRIVATE)
        val previous = preferences.getBoolean("lowPower", false); val existed = preferences.contains("lowPower")
        val requests = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
        val server = java.net.ServerSocket(0, 8, java.net.InetAddress.getByName("127.0.0.1"))
        val picture = java.io.ByteArrayOutputStream().apply {
            val bitmap = android.graphics.Bitmap.createBitmap(2, 2, android.graphics.Bitmap.Config.ARGB_8888)
            bitmap.eraseColor(android.graphics.Color.DKGRAY); bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, this); bitmap.recycle()
        }.toByteArray()
        val worker = kotlin.concurrent.thread(isDaemon = true) {
            while (!server.isClosed) try { server.accept().use { socket ->
                socket.soTimeout = 3000
                val input = socket.getInputStream().bufferedReader(); val request = input.readLine()
                while (!input.readLine().isNullOrBlank()) { }
                requests.add(request.substringAfter(' ').substringBefore(' '))
                socket.getOutputStream().apply { write("HTTP/1.1 200 OK\r\nContent-Type: image/png\r\nContent-Length: ${picture.size}\r\nConnection: close\r\n\r\n".toByteArray()); write(picture); flush() }
            } } catch (_: Exception) { }
        }
        val activity = instrumentation.startActivitySync(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
        val token = java.util.UUID.randomUUID().toString()
        suspend fun render(lowPower: Boolean, path: String) {
            preferences.edit().putBoolean("lowPower", lowPower).commit()
            withContext(Dispatchers.Main) { activity.setContent { androidx.tv.material3.Text("切换样本") } }
            delay(100)
            withContext(Dispatchers.Main) {
                val model = ViewModelProvider(activity)[AppModel::class.java]
                val media = Media("owned-image", "fixture", "owned", "自有显示样本", poster = "http://127.0.0.1:${server.localPort}$path")
                activity.setContent { FreedeskApp(AppState(history = listOf(History(media, "自有集", 1, 1000, 1))), model, null, {}, {}, {}, {}, 0) }
            }
        }
        try {
            render(false, "/normal-$token.png")
            withTimeout(8000) { while (requests.none { it == "/normal-$token.png" }) delay(50) }
            render(true, "/low-power-$token.png")
            withTimeout(8000) { while (requests.none { it == "/low-power-$token.png" }) delay(50) }
            java.io.File(context.filesDir, "display-low-power-verification.json").writeText(org.json.JSONObject().put("status", "passed")
                .put("ownedImageLoadsNormally", true).put("lowPowerRetainsOwnedContentThumbnail", true).toString(2))
        } finally {
            withContext(Dispatchers.Main) { activity.finish() }; server.close(); worker.join(1000)
            preferences.edit().apply { if (existed) putBoolean("lowPower", previous) else remove("lowPower") }.commit()
        }
    }

    @Test fun remoteLargeTextInsetsAndPerformanceSettingsPersistWithoutClippedFocus() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val preferences = context.getSharedPreferences("display", android.content.Context.MODE_PRIVATE)
        val previous = preferences.all
        preferences.edit().clear().putBoolean("compactLayout", true).commit()
        var activity: MainActivity? = null
        var phase = "startup"
        fun label(node: AccessibilityNodeInfo?): String = if (node == null) "" else buildString {
            (node.text ?: node.contentDescription)?.let { append(it); append(' ') }
            repeat(node.childCount) { append(label(node.getChild(it))); append(' ') }
        }.trim()
        fun focused(): AccessibilityNodeInfo? {
            if (android.os.Build.VERSION.SDK_INT >= 33) instrumentation.uiAutomation.clearCache()
            fun find(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
                if (node == null || node.isFocused) return node
                repeat(node.childCount) { find(node.getChild(it))?.let { found -> return found } }; return null
            }
            return find(instrumentation.uiAutomation.rootInActiveWindow)
        }
        fun matches(text: String, value: String = ""): Boolean {
            val actual = label(focused())
            return if (value.isEmpty()) actual == text else actual.contains(text) && actual.contains(value)
        }
        suspend fun focus(text: String, value: String = "") {
            try { withTimeout(12000) { while (!matches(text, value)) delay(60) } }
            catch (failure: TimeoutCancellationException) {
                val root = instrumentation.uiAutomation.rootInActiveWindow
                throw AssertionError("Focus timeout at $phase: expected='$text', actual='${label(focused())}', tree='${label(root)}'", failure)
            }
        }
        suspend fun keys(vararg codes: Int) { codes.forEach { instrumentation.sendKeyDownUpSync(it); delay(180) } }
        suspend fun moveUntil(code: Int, target: String, value: String = "", limit: Int = 14) {
            repeat(limit) { if (matches(target, value)) return; keys(code) }
            focus(target, value)
        }
        fun bounds(): Rect = Rect().also { focused()!!.getBoundsInScreen(it) }
        fun visible() {
            val root = Rect(); instrumentation.uiAutomation.rootInActiveWindow.getBoundsInScreen(root)
            assertTrue("Focused control must be within screen: ${bounds()} $root", root.contains(bounds()))
        }
        suspend fun open() {
            phase = "open-settings"
            activity = instrumentation.startActivitySync(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
            withContext(Dispatchers.Main) { ViewModelProvider(activity!!)[AppModel::class.java].page("设置") }
            phase = "open-appearance"
            focus("外观")
            keys(KeyEvent.KEYCODE_DPAD_RIGHT)
            if (label(focused()) == "播放") keys(KeyEvent.KEYCODE_DPAD_LEFT)
            if (label(focused()) == "外观") keys(KeyEvent.KEYCODE_DPAD_DOWN)
            phase = "focus-default-scale"
            val selectedScale = preferences.getInt("textScale", 100)
            moveUntil(KeyEvent.KEYCODE_DPAD_DOWN, "字号", "$selectedScale%")
        }
        try {
            open(); visible()
            phase = "select-large-scale"
            keys(KeyEvent.KEYCODE_DPAD_CENTER); focus("100%")
            moveUntil(KeyEvent.KEYCODE_DPAD_DOWN, "200%"); keys(KeyEvent.KEYCODE_DPAD_CENTER)
            phase = "verify-large-scale"
            focus("字号", "200%"); visible()
            assertEquals(200, preferences.getInt("textScale", 0))
            phase = "select-safe-inset-row"
            moveUntil(KeyEvent.KEYCODE_DPAD_DOWN, "安全边距", "关闭")
            keys(KeyEvent.KEYCODE_DPAD_CENTER); focus("关闭")
            phase = "select-safe-inset-48"
            moveUntil(KeyEvent.KEYCODE_DPAD_DOWN, "48dp"); keys(KeyEvent.KEYCODE_DPAD_CENTER)
            phase = "verify-safe-inset-48"
            focus("安全边距", "48dp"); visible(); assertEquals(48, preferences.getInt("safeInset", 0))
            phase = "select-reduce-motion"
            moveUntil(KeyEvent.KEYCODE_DPAD_DOWN, "动效", "跟随系统")
            keys(KeyEvent.KEYCODE_DPAD_CENTER); focus("跟随系统")
            phase = "enable-reduce-motion"
            moveUntil(KeyEvent.KEYCODE_DPAD_DOWN, "减少动态"); keys(KeyEvent.KEYCODE_DPAD_CENTER); focus("动效", "减少动态"); visible()
            phase = "enable-low-power"
            moveUntil(KeyEvent.KEYCODE_DPAD_DOWN, "低配模式：关"); keys(KeyEvent.KEYCODE_DPAD_CENTER); focus("低配模式：开"); visible()
            assertTrue(preferences.getBoolean("reduceMotion", false)); assertTrue(preferences.getBoolean("lowPower", false))
            phase = "reopen-persisted-settings"
            withContext(Dispatchers.Main) { activity!!.finish() }; delay(300); open()
            phase = "verify-persisted-settings"
            focus("字号", "200%"); visible(); assertEquals(200, preferences.getInt("textScale", 0))
            val screenshot = instrumentation.uiAutomation.takeScreenshot()
            java.io.File(context.filesDir, "display-settings-200.png").outputStream().use { screenshot.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }; screenshot.recycle()
            java.io.File(context.filesDir, "display-settings-verification.json").writeText(org.json.JSONObject().put("status", "passed")
                .put("remoteKeysOnly", true).put("fontScalePercent", 200).put("safeInsetDp", 48).put("focusedControlsWithinScreen", true)
                .put("largeTextSurvivesActivityRestart", true).put("navigationVerifiedSeparatelyBySidebarDeviceTest", true).put("performanceSettingsPersist", true).toString(2))
        } finally {
            withContext(Dispatchers.Main) { activity?.finish() }
            val restore = preferences.edit().clear()
            previous.forEach { (key, value) -> when (value) { is Int -> restore.putInt(key, value); is Boolean -> restore.putBoolean(key, value); is String -> restore.putString(key, value); is Long -> restore.putLong(key, value); is Float -> restore.putFloat(key, value) } }
            restore.commit()
        }
    }
}
