package com.freedesk.tv

import android.content.Intent
import android.view.KeyEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.test.platform.app.InstrumentationRegistry
import com.freedesk.tv.youtube.OAuthConfigDialog
import com.freedesk.tv.youtube.YouTubeAccountStore
import kotlinx.coroutines.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File

/** Actual dialog, remote navigation and editor actions; a separate store contains fake data only. */
class OAuthSecretInputDeviceTest {
    @Test fun remoteCanFocusSecretOpenPasswordKeyboardAndSaveEditedConfig() = runBlocking<Unit> {
        val inst = InstrumentationRegistry.getInstrumentation(); val context = inst.targetContext
        val name = "youtube-owned-input-721"
        val store = YouTubeAccountStore(context, name)
        val activity = inst.startActivitySync(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
        val ownedId = "owned-input-721.apps.googleusercontent.com"
        val ownedSecret = "owned_secret_721"
        var saved = 0
        var phase = "compose-dialog"
        val automationInfo = inst.uiAutomation.serviceInfo
        val oldFlags = automationInfo.flags
        automationInfo.flags = oldFlags or android.accessibilityservice.AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
        inst.uiAutomation.serviceInfo = automationInfo
        fun nodes(): List<AccessibilityNodeInfo> {
            if (android.os.Build.VERSION.SDK_INT >= 34) inst.uiAutomation.clearCache() else inst.uiAutomation.rootInActiveWindow?.refresh()
            val result = mutableListOf<AccessibilityNodeInfo>()
            fun walk(node: AccessibilityNodeInfo?) { if (node == null) return; result += node; repeat(node.childCount) { walk(node.getChild(it)) } }
            val roots = inst.uiAutomation.windows.mapNotNull { it.root }.filter { it.packageName?.toString() == context.packageName }
            roots.forEach { it.refresh(); walk(it) }; return result
        }
        suspend fun waitUntil(check: () -> Boolean) = withTimeout(10_000) { while (!check()) delay(60) }
        fun fields() = nodes().filter { it.className?.toString() == "android.widget.EditText" }
        fun imeVisible(): Boolean {
            if (inst.uiAutomation.windows.any { it.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_INPUT_METHOD }) return true
            val descriptor = inst.uiAutomation.executeShellCommand("dumpsys input_method")
            val dump = android.os.ParcelFileDescriptor.AutoCloseInputStream(descriptor).bufferedReader().use { it.readText() }
            return dump.contains("mInputShown=true") || dump.contains("mIsInputViewShown=true")
        }
        try {
            inst.waitForIdleSync()
            withContext(Dispatchers.Main) { activity.setContent { androidx.tv.material3.MaterialTheme {
                OAuthConfigDialog(store, {}, { saved++ })
            } } }
            phase = "find-two-fields"
            waitUntil { fields().size == 2 }
            val id = fields().single { !it.isPassword }
            assertTrue(id.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, android.os.Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, ownedId)
            }))
            inst.setInTouchMode(false)
            if (!id.isFocused) assertTrue(id.performAction(AccessibilityNodeInfo.ACTION_FOCUS))
            phase = "focus-id"
            waitUntil { fields().any { !it.isPassword && it.isFocused } }
            // Leave the ID's IME before using the remote to navigate to the next app field.
            if (imeVisible()) { inst.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK); delay(250) }
            inst.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_DOWN)
            phase = "down-to-secret"
            waitUntil { fields().any { it.isPassword && it.isFocused } }
            // A remote confirm must show the IME; focus alone is insufficient on TV keyboards.
            if (imeVisible()) { inst.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK); delay(150) }
            fields().single { it.isPassword }.let { if (!it.isFocused) assertTrue(it.performAction(AccessibilityNodeInfo.ACTION_FOCUS)) }
            inst.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_CENTER)
            phase = "remote-confirm-ime"
            waitUntil { imeVisible() }
            // Submit text through the editor contract, independent of the installed TV IME's hardware-key layout.
            var password = fields().single { it.isPassword }
            assertTrue(password.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, android.os.Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, ownedSecret)
            }))
            inst.waitForIdleSync(); password = fields().single { it.isPassword }
            assertTrue(password.isPassword)
            assertFalse("Password accessibility must be masked", password.text?.toString().orEmpty().contains(ownedSecret))
            if (imeVisible()) { inst.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK); delay(150) }
            var save = nodes().first { it.text?.toString() == "保存配置" }
            while (!save.isClickable) save = requireNotNull(save.parent)
            assertTrue(save.performAction(AccessibilityNodeInfo.ACTION_CLICK))
            phase = "save-owned-config"
            waitUntil { saved == 1 }
            val stored = requireNotNull(store.read("client"))
            assertEquals(ownedId, stored.getString("client_id"))
            assertEquals(ownedSecret, stored.getString("client_secret"))
            assertFalse(context.getSharedPreferences(name, 0).all.toString().contains(ownedSecret))
            File(context.filesDir, "oauth-secret-input-721.json").writeText(JSONObject().put("status", "passed")
                .put("realUserConfigRead", false).put("idDownToSecret", true).put("remoteConfirmShowsIme", true)
                .put("editorTextSaved", true).put("passwordMasked", true).put("encryptedFakeConfigOnly", true).toString(2))
        } catch (failure: Throwable) {
            File(context.filesDir, "oauth-secret-input-721.json").writeText(JSONObject().put("status", "failed").put("phase", phase)
                .put("applicationFieldCount", fields().size).put("imeVisible", imeVisible()).put("inputValuesRecorded", false)
                .put("ownedIdMatches", fields().firstOrNull { !it.isPassword }?.text?.toString() == ownedId)
                .put("validationClientId", nodes().any { it.text?.toString() == "请填写电视设备类型的 OAuth Client ID" })
                .put("validationSecret", nodes().any { it.text?.toString() == "OAuth 配置格式无效" }).toString(2))
            throw failure
        } finally {
            inst.runOnMainSync { activity.finish() }
            automationInfo.flags = oldFlags; inst.uiAutomation.serviceInfo = automationInfo
            context.getSharedPreferences(name, 0).edit().clear().commit()
            runCatching { java.security.KeyStore.getInstance("AndroidKeyStore").apply { load(null); deleteEntry("freedesk-$name") } }
        }
    }
}
