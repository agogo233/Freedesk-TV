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

class RevisionRestoreUiDeviceTest {
    @Test fun actualHistoryPreviewCancelStaleConfirmationAndRemoteRestorePreserveUserData() = runBlocking<Unit> {
        val inst = InstrumentationRegistry.getInstrumentation(); val context = inst.targetContext
        val app = context.applicationContext as FreedeskApplication
        val preferences = context.getSharedPreferences("repository-scope", 0); val oldScope = preferences.getString("origin", null)
        val existing = app.library.sources().associate { it.id to it.json().toString() }
        val origin = "https://example.org/owned-restore-main.json"
        val raw1 = """{"sites":[{"key":"own","name":"自有恢复站","type":3,"api":"csp_Own","ext":"old"},{"key":"old","name":"自有旧资源","type":1,"api":"https://example.org/old"}]}"""
        val raw2 = """{"sites":[{"key":"own","name":"自有恢复站","type":3,"api":"csp_Own","ext":"new"},{"key":"new","name":"自有新资源","type":1,"api":"https://example.org/new"}]}"""
        val first = CatalogParser.import(raw1, origin); val second = CatalogParser.import(raw2, origin)
        val source = second.sources.first().let { it.copy(runtimeSha256 = "a".repeat(64), runtimeConfigDigest = it.configDigest, runtimeApprovedAt = 77, webParseApproved = true) }
        val media = Media("owned-restore-main-favorite", first.sources.last().id, "own", "自有旧收藏")
        var activity: MainActivity? = null
        fun nodes(): List<AccessibilityNodeInfo> {
            inst.uiAutomation.clearCache(); val result = mutableListOf<AccessibilityNodeInfo>()
            fun visit(node: AccessibilityNodeInfo?) { if (node == null) return; result += node; repeat(node.childCount) { visit(node.getChild(it)) } }
            visit(inst.uiAutomation.rootInActiveWindow); return result
        }
        fun text(node: AccessibilityNodeInfo): String = node.text?.toString() ?: buildString { repeat(node.childCount) { node.getChild(it)?.let { append(text(it)) } } }
        suspend fun focus(label: String) { withTimeout(6000) { while (nodes().firstOrNull { it.isFocused }?.let(::text) != label) delay(40) } }
        suspend fun key(code: Int) { inst.sendKeyDownUpSync(code); delay(200) }
        suspend fun click(label: String) {
            withTimeout(6000) { while (true) {
                var node = nodes().firstOrNull { it.text?.toString() == label && it.isVisibleToUser }
                while (node != null && !node.isClickable) node = node.parent
                if (node?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true) break
                nodes().firstOrNull { it.isScrollable }?.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
                delay(80)
            } }; delay(200)
        }
        fun screenshot(name: String) { inst.uiAutomation.takeScreenshot()?.let { bitmap -> File(context.filesDir, name).outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }; bitmap.recycle() } }
        try {
            app.library.commitImport(first, "自有", raw1); app.library.favorite(media, true); app.library.saveHistory(media, "1", 3456, 9000)
            app.library.commitImport(second, "自有", raw2); app.library.saveSources(listOf(source))
            inst.setInTouchMode(false)
            activity = inst.startActivitySync(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
            val model = withContext(Dispatchers.Main) { ViewModelProvider(activity!!)[AppModel::class.java] }
            withTimeout(5000) { while (model.state.value.sources.none { it.id == source.id }) delay(40) }
            withContext(Dispatchers.Main) { model.selectRepository(origin); model.page("来源") }
            click("修订记录"); focus("关闭"); delay(300); screenshot("revision-history-main.png")
            click("预览修订 1"); focus("取消"); key(KeyEvent.KEYCODE_DPAD_CENTER)
            withTimeout(5000) { while (model.state.value.busy || model.state.value.revisionRestore != null) delay(40) }
            assertEquals(2, app.library.activeRevision(origin)); assertTrue(app.library.source(source.id)!!.runtimeApproved)
            click("预览修订 1"); focus("取消")
            app.library.saveSources(listOf(source.copy(enabled = false)))
            key(KeyEvent.KEYCODE_DPAD_LEFT); focus("确认恢复"); key(KeyEvent.KEYCODE_DPAD_CENTER)
            withTimeout(5000) { while (model.state.value.busy || !model.state.value.message.contains("已变化")) delay(40) }
            assertEquals(2, app.library.activeRevision(origin)); assertNotNull(model.state.value.revisionRestore)
            withTimeout(5000) { while (nodes().none { it.isVisibleToUser && it.text?.toString()?.contains("已变化") == true }) delay(40) }
            focus("取消"); key(KeyEvent.KEYCODE_DPAD_CENTER)
            withTimeout(5000) { while (model.state.value.busy) delay(40) }
            app.library.saveSources(listOf(source))
            click("预览修订 1"); focus("取消"); delay(300); screenshot("revision-restore-main.png")
            key(KeyEvent.KEYCODE_DPAD_LEFT); focus("确认恢复"); key(KeyEvent.KEYCODE_DPAD_CENTER)
            withTimeout(10_000) { while (model.state.value.busy || model.state.value.revisionRestore != null || app.library.activeRevision(origin) != 3) delay(40) }
            assertFalse(app.library.source(source.id)!!.runtimeApproved); assertFalse(app.library.source(source.id)!!.webParseApproved)
            assertNotNull(app.library.source(media.sourceId)); assertNull(app.library.source(second.sources.last().id))
            assertEquals(raw1, app.library.readSnapshot(origin, 3)!!.raw)
            assertEquals(3456L, app.library.history().single { it.media.id == media.id }.position)
            existing.forEach { (id, payload) -> assertEquals(payload, app.library.source(id)!!.json().toString()) }
            File(context.filesDir, "revision-restore-main-ui.json").writeText(JSONObject().put("status", "passed")
                .put("actualHistoryToolbarAndPreviewUsed", true).put("cancelKeepsCurrentRevisionAndApproval", true)
                .put("staleConfirmationRejectedAndErrorVisible", true).put("remoteConfirmCreatesRevision3", true)
                .put("changedSourceApprovalsRevoked", true).put("historyFavoritesAndExistingUserSourcesPreserved", true)
                .put("thirdPartyCodeExecuted", false).toString(2))
        } catch (failure: Throwable) {
            screenshot("revision-restore-failure.png"); throw failure
        } finally {
            withContext(Dispatchers.Main) { activity?.finish() }
            app.library.sources().filter { it.origin == origin }.forEach { app.library.deleteSource(it.id) }
            app.library.writableDatabase.delete("config_snapshots", "repository_id=?", arrayOf(stableId(origin)))
            app.library.writableDatabase.delete("repositories", "repository_id=?", arrayOf(stableId(origin)))
            app.library.favorite(media, false); app.library.deleteHistory(media.id)
            preferences.edit().apply { if (oldScope == null) remove("origin") else putString("origin", oldScope) }.commit()
        }
    }
}
