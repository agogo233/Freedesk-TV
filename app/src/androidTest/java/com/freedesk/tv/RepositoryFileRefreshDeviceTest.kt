package com.freedesk.tv

import android.content.Intent
import android.net.Uri
import android.view.accessibility.AccessibilityNodeInfo
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File

class RepositoryFileRefreshDeviceTest {
    @Test fun actualLocalFilePreviewCancelAndConfirmPublishImmutableRevisions() = runBlocking<Unit> {
        val inst = InstrumentationRegistry.getInstrumentation()
        val context = inst.targetContext
        val app = context.applicationContext as FreedeskApplication
        val prefs = context.getSharedPreferences("repository-scope", 0)
        val previousScope = prefs.getString("origin", null)
        val previousEnabled = prefs.getStringSet("enabled_origins", null)?.toSet()
        val existing = app.library.sources().associate { it.id to it.json().toString() }
        val unrelated = Source("owned-unrelated-file-test-${java.util.UUID.randomUUID()}", "自有无关仓库",
            "https://example.invalid/unrelated", 1, origin = "owned-unrelated-file-test")
        val file = File(context.cacheDir, "owned-repository-refresh.json")
        val uri = Uri.fromFile(file); val origin = uri.toString()
        val firstRaw = """{"sites":[{"key":"keep","name":"自有文件保留站","type":1,"api":"https://example.org/owned-keep"},{"key":"gone","name":"自有文件移除站","type":1,"api":"https://example.org/owned-gone"}]}"""
        val nextRaw = """{"sites":[{"key":"keep","name":"自有文件保留站","type":1,"api":"https://example.org/owned-keep"}]}"""
        var activity: MainActivity? = null
        var media: Media? = null
        suspend fun click(label: String) {
            withTimeout(6000) { while (true) {
                inst.uiAutomation.clearCache()
                fun find(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
                    if (node == null) return null
                    if (node.text?.toString() == label) return node
                    repeat(node.childCount) { find(node.getChild(it))?.let { result -> return result } }; return null
                }
                var node = find(inst.uiAutomation.rootInActiveWindow)
                while (node != null && !node.isClickable) node = node.parent
                if (node?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true) break
                delay(80)
            } }
            delay(250)
        }
        try {
            app.library.saveSources(listOf(unrelated))
            file.writeText(firstRaw)
            activity = inst.startActivitySync(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
            val model = withContext(Dispatchers.Main) { ViewModelProvider(activity!!)[AppModel::class.java] }
            withTimeout(5000) { while (model.state.value.sources.none { it.id == unrelated.id }) delay(40) }
            withContext(Dispatchers.Main) { model.page("来源"); model.importFile(uri) }
            withTimeout(5000) { while (model.state.value.busy) delay(40) }
            click("导入这些来源")
            withTimeout(5000) { while (model.state.value.busy || model.state.value.contentSources.count { it.origin == origin } != 2) delay(40) }
            assertEquals(1, app.library.activeRevision(origin))
            val gone = model.state.value.contentSources.single { it.origin == origin && it.siteKey == "gone" }
            media = Media("owned-file-refresh-favorite", gone.id, "own", "自有文件旧收藏")
            app.library.favorite(media!!, true); app.library.saveHistory(media!!, "1", 4567, 9000)
            file.writeText(nextRaw)
            withContext(Dispatchers.Main) { model.importFile(uri) }
            withTimeout(5000) { while (model.state.value.busy) delay(40) }
            assertTrue(model.state.value.importPreview!!.revisionDiff.any { it.startsWith("移除站点") && it.contains("自有文件移除站") })
            click("取消")
            assertEquals(1, app.library.activeRevision(origin)); assertNotNull(app.library.source(gone.id))
            withContext(Dispatchers.Main) { model.importFile(uri) }
            withTimeout(5000) { while (model.state.value.busy) delay(40) }
            click("导入这些来源")
            withTimeout(5000) { while (model.state.value.busy || model.state.value.contentSources.count { it.origin == origin } != 1) delay(40) }
            assertEquals(2, app.library.activeRevision(origin)); assertNull(app.library.source(gone.id))
            assertEquals(4567L, app.library.history().single { it.media.id == media!!.id }.position)
            assertEquals(gone.id, app.library.favorites().single { it.id == media!!.id }.sourceId)
            val snapshots = app.library.readableDatabase.rawQuery("SELECT raw,digest FROM config_snapshots WHERE repository_id=? ORDER BY revision", arrayOf(stableId(origin))).use { c -> buildList {
                while (c.moveToNext()) { assertEquals(stableId(c.getString(0)), c.getString(1)); add(c.getString(0)) }
            } }
            assertEquals(listOf(firstRaw, nextRaw), snapshots)
            existing.forEach { (id, payload) -> assertEquals(payload, app.library.source(id)!!.json().toString()) }
            assertEquals(unrelated.json().toString(), app.library.source(unrelated.id)?.json()?.toString())
            File(context.filesDir, "repository-file-refresh.json").writeText(JSONObject().put("status", "passed")
                .put("actualFileReadAndPreviewButtonsUsed", true).put("cancelKeepsOldRevisionAndSources", true)
                .put("confirmRemovesMissingSite", true).put("fileRawSnapshotsAndDigestsPreserved", true)
                .put("removedSiteHistoryAndFavoriteRemain", true).put("otherUserSourcesUnchanged", true)
                .put("thirdPartyCodeExecuted", false).toString(2))
        } finally {
            withContext(Dispatchers.Main) { activity?.finish() }
            app.library.sources().filter { it.origin == origin }.forEach { app.library.deleteSource(it.id) }
            app.library.writableDatabase.delete("config_snapshots", "repository_id=?", arrayOf(stableId(origin)))
            app.library.writableDatabase.delete("repositories", "repository_id=?", arrayOf(stableId(origin)))
            app.library.deleteSource(unrelated.id)
            media?.let { app.library.favorite(it, false); app.library.deleteHistory(it.id) }
            prefs.edit().putString("origin", previousScope).putStringSet("enabled_origins", previousEnabled).commit()
            file.delete()
        }
    }
}
