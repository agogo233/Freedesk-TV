package com.freedesk.tv

import android.content.Intent
import android.view.KeyEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.util.UUID

class ConfigPickerDeviceTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext
    @Test fun esProviderWithoutReadGrantReturnsToInternalBrowser() = runBlocking<Unit> {
        val activity = instrumentation.startActivitySync(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
        try {
            val model = ViewModelProvider(activity)[AppModel::class.java]
            withContext(Dispatchers.Main) {
                activity.importConfigFile(android.net.Uri.parse("content://com.estrongs.files/owned-permission-denied.json"))
            }
            node("选择本地配置 · 存储位置")
            assertTrue(model.state.value.message, model.state.value.message.contains("未授予读取权限"))
            assertFalse(model.state.value.message.contains("Permission Denial"))
            assertNull(model.state.value.importPreview)
            assertTrue(node("关闭").performAction(AccessibilityNodeInfo.ACTION_CLICK))
            assertFalse(activity.isFinishing)
            File(context.filesDir, "config-picker-es-denial.json").writeText(
                org.json.JSONObject().put("deniedEsProviderHandled", true).put("internalBrowserOpened", true)
                    .put("rawSystemErrorHidden", true).put("noAutomaticImport", true).toString(2))
        } finally { withContext(Dispatchers.Main) { activity.finish() } }
    }
    private fun window(): AccessibilityNodeInfo? {
        if (android.os.Build.VERSION.SDK_INT >= 34) instrumentation.uiAutomation.clearCache()
        else instrumentation.uiAutomation.rootInActiveWindow?.refresh()
        return instrumentation.uiAutomation.rootInActiveWindow
    }
    private fun back() {
        instrumentation.uiAutomation.executeShellCommand("input keyevent 4").use { descriptor ->
            android.os.ParcelFileDescriptor.AutoCloseInputStream(descriptor).use { it.readBytes() }
        }
    }
    private suspend fun cancelPicker() {
        // A system picker may reopen inside a previously visited directory. Back
        // navigates its parents before cancelling; do not assume one key closes it.
        back()
        repeat(12) {
            delay(250)
            if (window()?.packageName?.toString() == context.packageName) return
            back()
        }
        error("Picker did not return to the app after cancellation")
    }
    @Test fun defaultPickerLaunchSurvivesVendorFailureAndCanCancel() = runBlocking<Unit> {
        val activity = instrumentation.startActivitySync(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
        try {
            withTimeout(10000) { while (window()?.packageName?.toString() != context.packageName) delay(100) }
            withContext(Dispatchers.Main) { activity.chooseConfig() }
            var fallback = false
            withTimeout(10000) {
                while (true) {
                    val window = window()
                    fallback = find(window, "选择本地配置 · 存储位置") != null
                    if (fallback || (window?.packageName != null && window.packageName.toString() != context.packageName)) break
                    delay(100)
                }
            }
            val pickerPackage = window()?.packageName?.toString()
            cancelPicker()
            assertFalse(activity.isFinishing || activity.isDestroyed)
            assertNull(ViewModelProvider(activity)[AppModel::class.java].state.value.importPreview)
            File(context.filesDir, "config-picker-default-verification.json").writeText(
                org.json.JSONObject().put("defaultEntrySurvived", true).put("internalFallback", fallback)
                    .put("pickerPackage", pickerPackage)
                    .put("cancelWithoutImport", true).toString(2))
        } finally { withContext(Dispatchers.Main) { activity.finish() } }
    }
    private fun find(node: AccessibilityNodeInfo?, text: String): AccessibilityNodeInfo? {
        if (node == null) return null
        if (node.text?.toString() == text) return node
        repeat(node.childCount) { find(node.getChild(it), text)?.let { return it } }
        return null
    }
    private suspend fun node(text: String): AccessibilityNodeInfo {
        try { return withTimeout(10000) {
            while (true) {
                find(window(), text)?.let { return@withTimeout it }
                delay(100)
            }
            error("Unreachable")
        } } catch (e: TimeoutCancellationException) {
            fun tree(node: AccessibilityNodeInfo?): String = if (node == null) "" else buildString {
                append(node.text); append(" focused="); append(node.isFocused); append('\n')
                repeat(node.childCount) { append(tree(node.getChild(it))) }
            }
            File(context.filesDir, "config-picker-failure.txt").writeText("Expected: $text\n" + tree(instrumentation.uiAutomation.rootInActiveWindow))
            throw AssertionError("Missing UI: $text", e)
        }
    }

    @Test fun missingSystemPickerStillOpensBrowserAndPreviewsOwnedJson() = runBlocking<Unit> {
        val inbox = File(context.getExternalFilesDir(null), "configs").apply { mkdirs() }
        val file = File(inbox, "owned-picker-${UUID.randomUUID()}.json")
        file.writeText("""{"sites":[{"key":"owned-picker","name":"Owned local picker","type":1,"api":"https://example.org/api"}]}""")
        val activity = instrumentation.startActivitySync(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
        try {
            val model = ViewModelProvider(activity)[AppModel::class.java]
            val hasPicker = listOf(Intent.ACTION_OPEN_DOCUMENT, Intent.ACTION_GET_CONTENT).any {
                Intent(it).setType("*/*").addCategory(Intent.CATEGORY_OPENABLE).resolveActivity(context.packageManager) != null
            }
            // Exercise the real default entry on broken/missing TV pickers; force the
            // internal browser only on devices with a functioning external picker.
            withContext(Dispatchers.Main) { activity.chooseConfig(preferSystem = !hasPicker) }
            node("选择本地配置 · 存储位置")
            // The initial list focuses its first storage entry for a TV remote.
            instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_CENTER)
            val target = node("文件 · ${file.name}")
            assertTrue(target.performAction(AccessibilityNodeInfo.ACTION_CLICK))
            withTimeout(10000) { while (model.state.value.importPreview == null) delay(100) }
            assertEquals("Owned local picker", model.state.value.importPreview!!.sources.single().name)
            assertFalse(model.state.value.sources.any { it.id == model.state.value.importPreview!!.sources.single().id })
            node("确认导入")
            withContext(Dispatchers.Main) { model.dismissImport() }
            File(context.filesDir, "config-picker-verification.json").writeText(
                org.json.JSONObject().put("status", "passed").put("systemPickerPresent", hasPicker)
                    .put("fallbackOpens", true).put("ownedLocalFilePreview", true).put("noAutomaticImport", true)
                    .put("generatedAtMs", System.currentTimeMillis()).toString(2))
        } finally { withContext(Dispatchers.Main) { activity.finish() }; file.delete() }
    }

    @Test fun browserRejectsPathsOutsideSelectedRootAndFiltersConfigFiles() = runBlocking<Unit> {
        val activity = instrumentation.startActivitySync(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
        val base = File(context.cacheDir, "owned-picker-${UUID.randomUUID()}").apply { mkdirs() }
        try {
            File(base, "source.JSON").writeText("{}"); File(base, "cover.jpg").writeText("ignored"); File(base, "folder").mkdir()
            val browser = ConfigFileBrowser(activity, this) {}
            val entries = browser.list(android.net.Uri.fromFile(base), android.net.Uri.fromFile(base))
            assertEquals(listOf("folder", "source.JSON"), entries.map { it.name })
            try {
                browser.list(android.net.Uri.fromFile(base), android.net.Uri.fromFile(base.parentFile))
                fail("Outside root must be rejected")
            } catch (_: IllegalArgumentException) { }
        } finally {
            withContext(Dispatchers.Main) { activity.finish() }
            check(base.canonicalFile.parentFile == context.cacheDir.canonicalFile && base.name.startsWith("owned-picker-"))
            base.deleteRecursively()
        }
    }

    @Test fun systemPickerCanOpenAndCancelWithoutImporting() = runBlocking<Unit> {
        val supported = listOf(Intent.ACTION_OPEN_DOCUMENT, Intent.ACTION_GET_CONTENT).any {
            Intent(it).setType("*/*").addCategory(Intent.CATEGORY_OPENABLE).resolveActivity(context.packageManager) != null
        }
        org.junit.Assume.assumeTrue("This ROM has no system file picker; fallback is verified separately", supported)
        val activity = instrumentation.startActivitySync(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
        try {
            withTimeout(10000) { while (window()?.packageName?.toString() != context.packageName) delay(100) }
            withContext(Dispatchers.Main) { activity.chooseConfig() }
            withTimeout(10000) {
                while (window()?.packageName?.toString().let { it == null || it == context.packageName }) delay(100)
            }
            cancelPicker()
            assertNull(ViewModelProvider(activity)[AppModel::class.java].state.value.importPreview)
        } finally { withContext(Dispatchers.Main) { activity.finish() } }
    }
}
