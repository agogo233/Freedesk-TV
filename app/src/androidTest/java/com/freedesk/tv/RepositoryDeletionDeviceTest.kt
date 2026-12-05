package com.freedesk.tv

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Rect
import android.view.KeyEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.lifecycle.ViewModelProvider
import androidx.activity.compose.setContent
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

class RepositoryDeletionDeviceTest {
    private val inst get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = inst.targetContext
    private fun approved(source: Source) = source.copy(runtimeSha256 = "a".repeat(64), runtimeConfigDigest = source.configDigest,
        runtimeApprovedAt = 777, webParseApproved = true)

    @Test fun largeTextLongDeleteExplanationScrollsWhileCancelAndConfirmStayVisible() = runBlocking<Unit> {
        val activity = inst.startActivitySync(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
        val shown = mutableStateOf(true); val cancelled = AtomicInteger(); val confirmed = AtomicInteger()
        val density = context.resources.displayMetrics.heightPixels / 540f
        val preview = LibraryStore.RepositoryDeletion("https://example.org/" + "owned-long-component/".repeat(20), 500, 5, "owned-ui-only")
        fun nodes(): List<AccessibilityNodeInfo> {
            inst.uiAutomation.clearCache()
            val result = mutableListOf<AccessibilityNodeInfo>()
            fun visit(node: AccessibilityNodeInfo?) { if (node == null) return; result += node; repeat(node.childCount) { visit(node.getChild(it)) } }
            visit(inst.uiAutomation.rootInActiveWindow); return result
        }
        fun label(node: AccessibilityNodeInfo): String = node.text?.toString() ?: buildString { repeat(node.childCount) { node.getChild(it)?.let { append(label(it)) } } }
        suspend fun focused(expected: String) { withTimeout(5000) { while (nodes().firstOrNull { it.isFocused }?.let(::label) != expected) delay(40) } }
        fun button(text: String): Rect {
            var node = nodes().first { it.text?.toString() == text && it.isVisibleToUser }
            while (!node.isClickable) node = node.parent!!
            return Rect().also { node.getBoundsInScreen(it) }
        }
        suspend fun key(code: Int) { inst.sendKeyDownUpSync(code); delay(250) }
        try {
            inst.setInTouchMode(false)
            withContext(Dispatchers.Main) { activity.setContent { androidx.tv.material3.MaterialTheme {
                CompositionLocalProvider(LocalDensity provides Density(density, 2f)) {
                    if (shown.value) RepositoryDeletionDialog(preview, false, "",
                        { cancelled.incrementAndGet(); shown.value = false }, { confirmed.incrementAndGet(); shown.value = false })
                }
            } } }
            focused("取消")
            val root = Rect().also { inst.uiAutomation.rootInActiveWindow.getBoundsInScreen(it) }
            val cancel = button("取消"); val confirm = button("删除此仓库")
            assertTrue(root.contains(cancel)); assertTrue(root.contains(confirm))
            val text = Rect().also { nodes().first { it.text?.toString() == "取消" }.getBoundsInScreen(it) }
            assertTrue("Text scale ignored by dialog window", text.height() / density > 30)
            assertTrue(root.height() / density <= 540)
            key(KeyEvent.KEYCODE_DPAD_UP)
            repeat(10) { if (nodes().firstOrNull { it.isFocused }?.let(::label) != "取消") key(KeyEvent.KEYCODE_DPAD_DOWN) }
            focused("取消")
            assertTrue(nodes().any { it.isVisibleToUser && it.text?.toString()?.contains("其他仓库不受影响") == true })
            assertEquals(cancel, button("取消")); assertEquals(confirm, button("删除此仓库"))
            inst.waitForIdleSync(); delay(300)
            inst.uiAutomation.takeScreenshot()?.let { bitmap -> File(context.filesDir, "repository-deletion-large.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }; bitmap.recycle() }
            key(KeyEvent.KEYCODE_DPAD_CENTER)
            assertEquals(1, cancelled.get()); assertEquals(0, confirmed.get())
            File(context.filesDir, "repository-deletion-viewport.json").writeText(JSONObject().put("status", "passed")
                .put("logicalDisplayHeightDp", 540).put("textScale", 200).put("cancelTextHeightPx", text.height())
                .put("longExplanationReachedByRemote", true).put("footerBoundsUnchanged", true)
                .put("cancelDoesNotConfirm", true).put("realTvHardwareVerified", false).toString(2))
        } finally { withContext(Dispatchers.Main) { activity.finish() } }
    }

    @Test fun confirmationRejectsScopeChangesAndFailedDeleteRollsBackEveryRepositoryRow() {
        val name = "owned-repository-delete.db"; context.deleteDatabase(name)
        val store = LibraryStore(context, name)
        val origin = "https://example.org/owned-delete.json"
        val raw = """{"sites":[{"key":"own","name":"自有删除站","type":3,"api":"csp_Own"}]}"""
        try {
            val preview = CatalogParser.import(raw, origin)
            store.commitImport(preview, "自有", raw); store.commitImport(preview, "自有", raw)
            val source = approved(preview.sources.single()); store.saveSources(listOf(source))
            val otherPreview = CatalogParser.import(raw, "https://example.org/owned-other.json")
            store.commitImport(otherPreview, "其他", raw)
            val other = approved(otherPreview.sources.single()); store.saveSources(listOf(other))
            val media = Media("owned-delete-favorite", source.id, "own", "旧收藏")
            store.favorite(media, true); store.saveHistory(media, "1", 2468, 9000)
            val first = store.previewRepositoryDeletion(origin)!!
            assertEquals(1, first.sources); assertEquals(2, first.snapshots)
            val changed = source.copy(url = "csp_Changed"); store.saveSources(listOf(changed))
            assertTrue(runCatching { store.deleteRepository(first) }.isFailure)
            assertNotNull(store.source(source.id)); assertEquals(2, store.activeRevision(origin))
            val second = store.previewRepositoryDeletion(origin)!!
            store.saveSources(listOf(changed.copy(health = "自有健康更新", checkedAt = 123)))
            assertEquals(second, store.previewRepositoryDeletion(origin))
            val added = changed.copy(id = stableId(origin, "additional"), siteKey = "additional")
            store.saveSources(listOf(added))
            assertTrue(runCatching { store.deleteRepository(second) }.isFailure)
            val final = store.previewRepositoryDeletion(origin)!!
            store.writableDatabase.execSQL("CREATE TEMP TRIGGER owned_abort_delete BEFORE DELETE ON repositories BEGIN SELECT RAISE(ABORT,'owned delete rollback'); END")
            assertTrue(runCatching { store.deleteRepository(final) }.isFailure)
            assertNotNull(store.source(source.id)); assertNotNull(store.source(added.id))
            assertEquals(final, store.previewRepositoryDeletion(origin))
            store.writableDatabase.execSQL("DROP TRIGGER owned_abort_delete")
            assertEquals(setOf(source.id, added.id), store.deleteRepository(final).map { it.id }.toSet())
            assertNull(store.previewRepositoryDeletion(origin)); assertEquals(0, store.activeRevision(origin))
            assertEquals(other.json().toString(), store.source(other.id)!!.json().toString())
            assertEquals(1, store.activeRevision(other.origin))
            assertEquals(source.id, store.favorites().single().sourceId)
            assertEquals(2468L, store.history().single().position)
            File(context.filesDir, "repository-deletion-transaction.json").writeText(JSONObject().put("status", "passed")
                .put("configurationAndMembershipChangesInvalidateConfirmation", true).put("healthChangeKeepsConfirmation", true)
                .put("sourceAndSnapshotDeleteRollbackOnFailure", true).put("onlyTargetRepositoryDeleted", true)
                .put("otherApprovalAndSnapshotsPreserved", true).put("favoritesAndHistoryRetained", true)
                .put("thirdPartyCodeExecuted", false).toString(2))
        } finally { store.close(); context.deleteDatabase(name) }
    }

    @Test fun actualDeleteDialogCancelsRejectsStalePreviewAndDeletesOwnedRepositoryWithLoginCleanup() = runBlocking<Unit> {
        val app = context.applicationContext as FreedeskApplication
        val prefs = context.getSharedPreferences("repository-scope", 0); val previousScope = prefs.getString("origin", null)
        val existing = app.library.sources().associate { it.id to it.json().toString() }
        val origin = "https://example.org/owned-delete-main.json"
        val raw = """{"sites":[{"key":"own","name":"自有整仓删除验证","type":3,"api":"csp_Own"}]}"""
        val imported = CatalogParser.import(raw, origin)
        val source = approved(imported.sources.single())
        val media = Media("owned-delete-main-favorite", source.id, "own", "自有失联收藏")
        var activity: MainActivity? = null
        fun nodes(): List<AccessibilityNodeInfo> {
            inst.uiAutomation.clearCache()
            val result = mutableListOf<AccessibilityNodeInfo>()
            fun visit(node: AccessibilityNodeInfo?) { if (node == null) return; result += node; repeat(node.childCount) { visit(node.getChild(it)) } }
            visit(inst.uiAutomation.rootInActiveWindow); return result
        }
        fun label(node: AccessibilityNodeInfo): String = node.text?.toString() ?: buildString {
            repeat(node.childCount) { node.getChild(it)?.let { append(label(it)) } }
        }
        suspend fun focus(expected: String) { withTimeout(5000) { while (nodes().firstOrNull { it.isFocused }?.let(::label) != expected) delay(40) } }
        suspend fun key(code: Int) { inst.sendKeyDownUpSync(code); delay(200) }
        suspend fun click(text: String) {
            withTimeout(5000) { while (true) {
                var node = nodes().firstOrNull { it.text?.toString() == text && it.isVisibleToUser }
                while (node != null && !node.isClickable) node = node.parent
                if (node?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true) break
                delay(50)
            } }; delay(200)
        }
        try {
            app.library.commitImport(imported, "自有", raw); app.library.saveSources(listOf(source))
            app.library.favorite(media, true); app.library.saveHistory(media, "1", 1357, 9000)
            WebSessions.save(context, source, "https://example.org/owned", "owned=1")
            assertEquals("owned=1", WebSessions.load(context, source.id)!!.cookie)
            inst.setInTouchMode(false)
            activity = inst.startActivitySync(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
            val model = withContext(Dispatchers.Main) { ViewModelProvider(activity!!)[AppModel::class.java] }
            withTimeout(5000) { while (model.state.value.sources.none { it.id == source.id }) delay(40) }
            withContext(Dispatchers.Main) { model.selectRepository(origin); model.page("来源") }
            click("删除当前仓库"); focus("取消"); key(KeyEvent.KEYCODE_DPAD_CENTER)
            assertNotNull(app.library.source(source.id)); assertEquals(1, app.library.activeRevision(origin))
            click("删除当前仓库"); focus("取消")
            app.library.saveSources(listOf(source.copy(url = "csp_Changed")))
            key(KeyEvent.KEYCODE_DPAD_RIGHT); focus("删除此仓库"); key(KeyEvent.KEYCODE_DPAD_CENTER)
            withTimeout(5000) { while (model.state.value.busy || !model.state.value.message.contains("仓库已变化")) delay(40) }
            assertNotNull(app.library.source(source.id)); assertNotNull(model.state.value.repositoryDeletion)
            focus("取消"); key(KeyEvent.KEYCODE_DPAD_CENTER)
            app.library.saveSources(listOf(source))
            click("删除当前仓库"); focus("取消")
            key(KeyEvent.KEYCODE_DPAD_RIGHT); focus("删除此仓库"); key(KeyEvent.KEYCODE_DPAD_CENTER)
            withTimeout(10_000) { while (model.state.value.busy || model.state.value.repositoryDeletion != null || model.state.value.sources.any { it.id == source.id }) delay(40) }
            assertNull(app.library.source(source.id)); assertEquals(0, app.library.activeRevision(origin))
            assertFalse(File(context.filesDir, "web-session-${stableId(source.id)}.enc").exists())
            assertNull(WebSessions.load(context, source.id))
            assertEquals(1357L, app.library.history().single { it.media.id == media.id }.position)
            assertEquals(source.id, app.library.favorites().single { it.id == media.id }.sourceId)
            assertNotEquals(origin, model.state.value.activeRepository)
            existing.forEach { (id, payload) -> assertEquals(payload, app.library.source(id)!!.json().toString()) }
            File(context.filesDir, "repository-deletion-main-ui.json").writeText(JSONObject().put("status", "passed")
                .put("actualSourceToolbarAndDialogUsed", true).put("cancelIsInitiallyFocusedAndKeepsRepository", true)
                .put("staleConfirmationRejectsAndKeepsDialog", true).put("remoteConfirmDeletesOnlyOwnedRepository", true)
                .put("loginFileRemoved", true).put("favoritesHistoryAndExistingUserSourcePayloadsPreserved", true)
                .put("currentScopeMovesToRemainingRepository", true).put("thirdPartyCodeExecuted", false).toString(2))
        } finally {
            withContext(Dispatchers.Main) { activity?.finish() }
            app.library.sources().filter { it.origin == origin }.forEach { app.library.deleteSource(it.id) }
            app.library.writableDatabase.delete("config_snapshots", "repository_id=?", arrayOf(stableId(origin)))
            app.library.writableDatabase.delete("repositories", "repository_id=?", arrayOf(stableId(origin)))
            app.library.favorite(media, false); app.library.deleteHistory(media.id); WebSessions.clear(context, source.id)
            prefs.edit().apply { if (previousScope == null) remove("origin") else putString("origin", previousScope) }.commit()
        }
    }
}
