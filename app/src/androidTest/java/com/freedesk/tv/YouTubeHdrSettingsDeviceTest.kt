package com.freedesk.tv

import android.content.Context
import android.content.Intent
import android.graphics.Rect
import android.os.SystemClock
import android.util.Xml
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.compose.runtime.key as composeKey
import androidx.test.platform.app.InstrumentationRegistry
import com.freedesk.tv.youtube.YouTubeModuleSettings
import com.freedesk.tv.youtube.YouTubeSettings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.xmlpull.v1.XmlPullParser
import java.io.File

class YouTubeHdrSettingsDeviceTest {
    @Test fun ownedHdmiHdrCompatibilityDefaultsOffPersistsAndSupportsRemoteAndTouch() = runBlocking<Unit> {
        val storage = "youtube-owned-hdmi-hdr-741"
        val prefs = context.getSharedPreferences(storage, Context.MODE_PRIVATE)
        assertTrue("Owned preference reset failed", prefs.edit().clear().commit())
        val proof = JSONObject().put("status", "running").put("credentialsRead", false).put("userHdrPreferenceChanged", false)
        val file = File(context.filesDir, "youtube-owned-hdmi-hdr-settings-741.json")
        var activity: MainActivity? = null
        try {
            val settings = YouTubeSettings(context, storage)
            assertFalse("HDMI HDR compatibility must default off", settings.hdmiHdrCompatibilityEnabled())
            proof.put("defaultOff", true)
            val screen = inst.startActivitySync(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
            activity = screen
            inst.setInTouchMode(false)
            var generation = 0
            suspend fun show(values: YouTubeSettings) {
                val contentGeneration = ++generation
                withContext(Dispatchers.Main) { screen.setContent { androidx.tv.material3.MaterialTheme {
                    composeKey(contentGeneration) { YouTubeModuleSettings(values, close = {}) }
                } } }
                waitFor { focused("常规与目录") }
                choose("播放与画面")
                waitFor { focused("默认画质：来源默认") }
            }
            show(settings)
            waitFor { nodes().any { it.text?.toString() == "电视支持HDR但菜单无HDR时可开启；重新打开视频生效。" } }
            choose("HDMI HDR兼容：关闭")
            waitFor { nodes().any { it.text?.toString() == "HDMI HDR兼容：开启" } && settings.hdmiHdrCompatibilityEnabled() }
            waitFor { focused("HDMI HDR兼容：开启") }
            assertTrue("The owned enabled flag must already be committed to disk", ownedDiskFlag(storage) == true)
            proof.put("remoteEnabled", true).put("enabledSavedToOwnedPreferences", true)
            val reloaded = YouTubeSettings(context, storage)
            assertTrue("A new settings instance must retain the enabled choice", reloaded.hdmiHdrCompatibilityEnabled())
            show(reloaded)
            waitFor { nodes().any { it.text?.toString() == "HDMI HDR兼容：开启" } }
            proof.put("newSettingsAndReopenedUiRetainEnabled", true)
            tap("HDMI HDR兼容：开启")
            waitFor { nodes().any { it.text?.toString() == "HDMI HDR兼容：关闭" } && !reloaded.hdmiHdrCompatibilityEnabled() }
            assertFalse(YouTubeSettings(context, storage).hdmiHdrCompatibilityEnabled())
            assertTrue("The owned disabled flag must already be committed to disk", ownedDiskFlag(storage) == false)
            proof.put("touchDisabled", true).put("disabledChoiceRetained", true).put("status", "passed")
        } catch (failure: Throwable) {
            proof.put("status", "failed").put("failureType", failure.javaClass.simpleName)
            throw failure
        } finally {
            try {
                withContext(Dispatchers.Main) { activity?.setContent { }; activity?.finish() }
            } finally {
                val cleared = prefs.edit().clear().commit()
                proof.put("ownedPreferencesCleared", cleared)
                if (!cleared) proof.put("status", "failed")
                file.writeText(proof.toString(2))
                assertTrue("Owned preference cleanup failed", cleared)
            }
        }
    }

    private val inst = InstrumentationRegistry.getInstrumentation()
    private val context = inst.targetContext
    private fun ownedDiskFlag(storage: String): Boolean? {
        check(storage == "youtube-owned-hdmi-hdr-741")
        File(context.applicationInfo.dataDir, "shared_prefs/$storage.xml").inputStream().use { input ->
            val parser = Xml.newPullParser().apply { setInput(input, "UTF-8") }
            while (parser.eventType != XmlPullParser.END_DOCUMENT) {
                if (parser.eventType == XmlPullParser.START_TAG && parser.name == "boolean" &&
                    parser.getAttributeValue(null, "name") == "hdmiHdrCompatibilityEnabled") {
                    return parser.getAttributeValue(null, "value")?.toBooleanStrictOrNull()
                }
                parser.next()
            }
        }
        return null
    }
    private fun nodes(): List<AccessibilityNodeInfo> {
        val result = mutableListOf<AccessibilityNodeInfo>()
        fun visit(node: AccessibilityNodeInfo?) {
            if (node == null) return
            node.refresh()
            result += node
            repeat(node.childCount) { visit(node.getChild(it)) }
        }
        if (android.os.Build.VERSION.SDK_INT >= 33) inst.uiAutomation.clearCache()
        visit(inst.uiAutomation.rootInActiveWindow)
        return result
    }
    private fun action(text: String): AccessibilityNodeInfo? {
        var node = nodes().firstOrNull { it.isVisibleToUser && it.text?.toString() == text } ?: return null
        while (!node.isClickable) node = node.parent ?: return null
        return node.takeIf { it.isVisibleToUser && it.isEnabled }
    }
    private fun focused(text: String): Boolean {
        val target = action(text) ?: return false
        val input = inst.uiAutomation.rootInActiveWindow?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        return target.isFocused || generateSequence(input) { it.parent }.any { it == target }
    }
    private suspend fun key(code: Int) { inst.sendKeyDownUpSync(code); delay(160) }
    private suspend fun choose(text: String) {
        val visited = linkedSetOf<String>()
        repeat(16) {
            if (focused(text)) { key(KeyEvent.KEYCODE_DPAD_CENTER); return }
            val focus = nodes().firstOrNull { it.isFocused }
            if (focus != null) visited += listOfNotNull(focus.text, focus.contentDescription).joinToString()
            key(KeyEvent.KEYCODE_DPAD_DOWN)
        }
        error("Owned HDR setting is not reachable by remote: $text, focused: $visited")
    }
    private suspend fun tap(text: String) {
        val bounds = Rect().also(requireNotNull(action(text))::getBoundsInScreen)
        val downAt = SystemClock.uptimeMillis()
        suspend fun inject(action: Int) {
            val event = MotionEvent.obtain(downAt, SystemClock.uptimeMillis(), action, bounds.exactCenterX(), bounds.exactCenterY(), 0)
            try { event.source = InputDevice.SOURCE_TOUCHSCREEN; assertTrue(inst.uiAutomation.injectInputEvent(event, true)) }
            finally { event.recycle() }
        }
        inject(MotionEvent.ACTION_DOWN); delay(60); inject(MotionEvent.ACTION_UP)
    }
    private suspend fun waitFor(condition: () -> Boolean) {
        withTimeout(15_000) { while (!condition()) delay(100) }
    }
}
