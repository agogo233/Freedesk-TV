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

/** Explicit box-only follow-up to the retained user-requested import. */
class RetainedAggregateUiDeviceTest {
    @Test fun actualBrowserReimportsUserFileAndShowsSavedSixtySources() = runBlocking<Unit> {
        val inst = InstrumentationRegistry.getInstrumentation()
        val context = inst.targetContext
        val file = File(context.getExternalFilesDir(null), "configs/free-new-desk-聚合源-实测兼容-20260904.json")
        assertTrue("The retained user file must already exist", file.isFile)
        val activity = inst.startActivitySync(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
        val model = ViewModelProvider(activity)[AppModel::class.java]
        suspend fun node(label: String): AccessibilityNodeInfo = withTimeout(10000) {
            fun find(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
                if (node == null) return null
                if (node.text?.toString() == label) return node
                repeat(node.childCount) { find(node.getChild(it))?.let { return it } }
                return null
            }
            while (true) {
                inst.uiAutomation.rootInActiveWindow?.refresh()
                find(inst.uiAutomation.rootInActiveWindow)?.let { return@withTimeout it }
                delay(100)
            }
            error("Unreachable")
        }
        suspend fun click(label: String) {
            var target: AccessibilityNodeInfo? = node(label)
            while (target != null && !target.isClickable) target = target.parent
            assertNotNull("No clickable ancestor: $label", target)
            assertTrue(target!!.performAction(AccessibilityNodeInfo.ACTION_CLICK))
        }
        try {
            withContext(Dispatchers.Main) { model.page("来源"); activity.chooseConfig(preferSystem = false) }
            node("选择本地配置 · 存储位置")
            inst.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_CENTER)
            click("文件 · ${file.name}")
            withTimeout(10000) { while (model.state.value.importPreview == null) delay(50) }
            assertEquals(60, model.state.value.importPreview!!.sources.size)
            click("导入这些来源")
            withTimeout(10000) { while (model.state.value.busy || model.state.value.importPreview != null) delay(50) }
            assertTrue(model.state.value.message, model.state.value.message.contains("已保存 60 个来源"))
            val version = context.packageManager.getPackageInfo(context.packageName, 0).versionName.orEmpty()
            node("V$version")
            delay(300)
            inst.uiAutomation.takeScreenshot()?.let { bitmap ->
                File(context.filesDir, "user-aggregate-imported-ui.png").outputStream().use {
                    bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)
                }
                bitmap.recycle()
            } ?: error("No screenshot of the app")
            File(context.filesDir, "user-aggregate-imported-ui.json").writeText(org.json.JSONObject()
                .put("actualInternalBrowser", true).put("actualConfirmationButton", true)
                .put("sourcesSaved", 60).put("displayedVersion", version)
                .put("retainedForUser", true).toString(2))
        } catch (failure: Throwable) {
            withContext(Dispatchers.Main) { activity.finish() }
            throw failure
        }
    }
}
