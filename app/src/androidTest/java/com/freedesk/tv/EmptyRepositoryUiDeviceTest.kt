package com.freedesk.tv

import android.content.Intent
import android.graphics.Bitmap
import android.view.KeyEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File

class EmptyRepositoryUiDeviceTest {
    @Test fun actualEmptyWarehouseSelectionAndCurrentRevisionReapplyKeepHistoryWithoutOldApproval() = runBlocking<Unit> {
        val inst = InstrumentationRegistry.getInstrumentation(); val context = inst.targetContext
        val app = context.applicationContext as FreedeskApplication
        val prefs = context.getSharedPreferences("repository-scope", 0); val oldScope = prefs.getString("origin", null)
        val oldEnabledOrigins = prefs.getStringSet("enabled_origins", null)?.toSet()
        val existing = app.library.sources().associate { it.id to it.json().toString() }
        val origin = "https://example.org/owned-empty-main.json"
        val raw = """{"sites":[{"key":"own","name":"自有空仓恢复","type":3,"api":"csp_Own"}]}"""
        val parsed = CatalogParser.import(raw, origin)
        val source = parsed.sources.single().let { it.copy(runtimeSha256 = "a".repeat(64), runtimeConfigDigest = it.configDigest, runtimeApprovedAt = 77, webParseApproved = true) }
        val media = Media("owned-empty-main-favorite", source.id, "own", "自有旧收藏")
        var activity: MainActivity? = null
        fun nodes(): List<AccessibilityNodeInfo> {
            inst.uiAutomation.clearCache(); val result = mutableListOf<AccessibilityNodeInfo>()
            fun visit(node: AccessibilityNodeInfo?) { if (node == null) return; result += node; repeat(node.childCount) { visit(node.getChild(it)) } }
            visit(inst.uiAutomation.rootInActiveWindow); return result
        }
        fun label(node: AccessibilityNodeInfo): String = node.text?.toString() ?: buildString { repeat(node.childCount) { node.getChild(it)?.let { append(label(it)) } } }
        suspend fun focus(text: String) { withTimeout(5000) { while (nodes().firstOrNull { it.isFocused }?.let(::label) != text) delay(40) } }
        suspend fun key(code: Int) { inst.sendKeyDownUpSync(code); delay(200) }
        suspend fun click(text: String) {
            withTimeout(6000) { while (true) {
                var node = nodes().firstOrNull { it.text?.toString() == text && it.isVisibleToUser }
                while (node != null && !node.isClickable) node = node.parent
                if (node?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true) break
                nodes().firstOrNull { it.isScrollable }?.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
                delay(70)
            } }; delay(200)
        }
        fun screenshot(name: String) { inst.uiAutomation.takeScreenshot()?.let { bitmap -> File(context.filesDir, name).outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }; bitmap.recycle() } }
        try {
            app.library.commitImport(parsed, "自有空仓", raw); app.library.saveSources(listOf(source))
            app.library.favorite(media, true); app.library.saveHistory(media, "1", 4567, 9000)
            app.library.deleteSource(source.id)
            inst.setInTouchMode(false)
            activity = inst.startActivitySync(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
            val model = withContext(Dispatchers.Main) { ViewModelProvider(activity!!)[AppModel::class.java] }
            withTimeout(5000) { while (model.state.value.repositories.none { it.origin == origin }) delay(40) }
            withContext(Dispatchers.Main) { model.page("来源") }
            click("切换仓库"); focus("关闭"); delay(300); screenshot("empty-repository-choice.png")
            click(origin)
            assertEquals(origin, model.state.value.activeRepository); assertTrue(model.state.value.contentSources.isEmpty())
            click("修订记录"); focus("关闭"); click("重新应用修订 1"); focus("取消")
            assertTrue(model.state.value.revisionRestore!!.preview.revisionDiff.any { it.startsWith("新增站点") })
            key(KeyEvent.KEYCODE_DPAD_CENTER)
            withTimeout(5000) { while (model.state.value.busy || model.state.value.revisionRestore != null) delay(40) }
            assertNull(app.library.source(source.id)); assertEquals(1, app.library.activeRevision(origin))
            click("重新应用修订 1"); focus("取消"); delay(300); screenshot("empty-repository-reapply.png")
            key(KeyEvent.KEYCODE_DPAD_LEFT); focus("确认恢复"); key(KeyEvent.KEYCODE_DPAD_CENTER)
            withTimeout(10_000) { while (model.state.value.busy || model.state.value.revisionRestore != null || model.state.value.contentSources.isEmpty()) delay(40) }
            assertEquals(2, app.library.activeRevision(origin)); assertFalse(app.library.source(source.id)!!.runtimeApproved)
            assertFalse(app.library.source(source.id)!!.webParseApproved)
            assertEquals(4567L, app.library.history().single { it.media.id == media.id }.position)
            assertEquals(source.id, app.library.favorites().single { it.id == media.id }.sourceId)
            existing.forEach { (id, payload) -> assertEquals(payload, app.library.source(id)!!.json().toString()) }
            File(context.filesDir, "empty-repository-main-ui.json").writeText(JSONObject().put("status", "passed")
                .put("actualSelectorIncludesMetadataOnlyWarehouse", true).put("emptyWarehouseCanBeSelected", true)
                .put("currentRevisionPreviewShowsMissingSites", true).put("cancelKeepsEmptyState", true)
                .put("remoteConfirmRebuildsAsRevision2WithoutApproval", true).put("historyFavoritesAndUserSourcesPreserved", true)
                .put("thirdPartyCodeExecuted", false).toString(2))
        } catch (failure: Throwable) { screenshot("empty-repository-failure.png"); throw failure }
        finally {
            withContext(Dispatchers.Main) { activity?.finish() }
            app.library.sources().filter { it.origin == origin }.forEach { app.library.deleteSource(it.id) }
            app.library.writableDatabase.delete("config_snapshots", "repository_id=?", arrayOf(stableId(origin)))
            app.library.writableDatabase.delete("repositories", "repository_id=?", arrayOf(stableId(origin)))
            app.library.favorite(media, false); app.library.deleteHistory(media.id)
            prefs.edit().apply {
                if (oldScope == null) remove("origin") else putString("origin", oldScope)
                if (oldEnabledOrigins == null) remove("enabled_origins") else putStringSet("enabled_origins", oldEnabledOrigins)
            }.commit()
        }
    }
}
