package com.freedesk.tv

import android.content.Intent
import android.view.KeyEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class DiagnosticsDeviceTest {
    @Test fun selectedWhitelistNeverIncludesSourceSecretsOrPrivatePaths() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "diagnostics-verification.db"
        context.deleteDatabase(name)
        val store = LibraryStore(context, name)
        try {
            store.saveSources(listOf(Source("owned-secret-id", "private-source-title", "https://example.org/private-secret-path?token=private-token", 1,
                headers = mapOf("Authorization" to "Bearer private-credential", "Cookie" to "private-cookie"))))
            val media = Media("private-track-id", "local", "content://private-authority/private-file", "private-song-title", domain = "music")
            store.saveMusic(listOf(media)); store.favorite(media, true); store.saveHistory(media, "private-episode", 12, 1000)
            val all = Diagnostics.create(context, true, true, store)
            val parsed = JSONObject(all)
            assertEquals(1, parsed.getJSONObject("libraryCounts").getInt("sources"))
            assertEquals(1, parsed.getJSONObject("libraryCounts").getInt("localMedia"))
            assertEquals(1, parsed.getJSONObject("libraryCounts").getInt("favorites"))
            for (secret in listOf("private-", "owned-secret-id", "example.org", "Authorization", "Cookie", "content://", "https://", "headers", "payload")) assertFalse(secret, all.contains(secret))
            assertFalse(JSONObject(Diagnostics.create(context, true, false, store)).has("libraryCounts"))
            assertFalse(JSONObject(Diagnostics.create(context, false, true, store)).has("system"))
            assertTrue(runCatching { Diagnostics.create(context, false, false, store) }.isFailure)
            val file = java.io.File(context.cacheDir, "owned-diagnostics-write.json")
            try {
                Diagnostics.write(context, android.net.Uri.fromFile(file), all)
                assertEquals(all, file.readText(Charsets.UTF_8))
                assertTrue(runCatching { Diagnostics.write(context, android.net.Uri.fromFile(file), "x".repeat(65537)) }.isFailure)
                assertEquals("Oversized document must be rejected before opening the output", all, file.readText(Charsets.UTF_8))
            } finally { file.delete() }
        } finally { store.close(); context.deleteDatabase(name) }
    }

    @Test fun remoteSelectionPreviewAndExportUseExactlyTheDisplayedPayload() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val activity = instrumentation.startActivitySync(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
        var exported: String? = null
        fun label(node: AccessibilityNodeInfo?): String = if (node == null) "" else buildString {
            node.text?.let { append(it); append(' ') }; repeat(node.childCount) { append(label(node.getChild(it))) }
        }.trim()
        fun focused(): String {
            if (android.os.Build.VERSION.SDK_INT >= 33) instrumentation.uiAutomation.clearCache()
            fun find(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
                if (node == null || node.isFocused) return node
                repeat(node.childCount) { find(node.getChild(it))?.let { found -> return found } }; return null
            }
            return label(find(instrumentation.uiAutomation.rootInActiveWindow))
        }
        suspend fun focus(text: String) { withTimeout(12000) { while (focused() != text) delay(50) } }
        suspend fun keys(vararg codes: Int) { codes.forEach { instrumentation.sendKeyDownUpSync(it); delay(180) } }
        try {
            withContext(Dispatchers.Main) { activity.setContent { androidx.tv.material3.MaterialTheme { DiagnosticsPanel(close = {}, export = { exported = it }) } } }
            focus("系统与应用版本：包含")
            keys(KeyEvent.KEYCODE_DPAD_DOWN); focus("资料库数量：不包含"); keys(KeyEvent.KEYCODE_DPAD_CENTER); focus("资料库数量：包含")
            keys(KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_CENTER); focus("系统与应用版本：不包含")
            withTimeout(8000) { while (!label(instrumentation.uiAutomation.rootInActiveWindow).contains("libraryCounts")) delay(50) }
            keys(KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_DPAD_DOWN); focus("选择位置并导出诊断 JSON")
            val tree = label(instrumentation.uiAutomation.rootInActiveWindow)
            keys(KeyEvent.KEYCODE_DPAD_CENTER)
            val payload = withContext(Dispatchers.Main) { exported } ?: error("Export callback not invoked")
            val parsed = JSONObject(payload); assertFalse(parsed.has("system")); assertTrue(parsed.has("libraryCounts")); assertTrue(tree.contains(payload))
            java.io.File(context.filesDir, "diagnostics-verification.json").writeText(JSONObject().put("status", "passed")
                .put("whitelistOnly", true).put("remoteCategorySelection", true).put("previewMatchesExportPayload", true)
                .put("systemSavePickerEndToEndVerified", false).toString(2))
        } finally { withContext(Dispatchers.Main) { activity.finish() } }
    }
}
