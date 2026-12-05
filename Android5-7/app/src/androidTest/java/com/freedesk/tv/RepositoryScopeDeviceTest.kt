package com.freedesk.tv

import android.content.Intent
import android.graphics.Bitmap
import android.view.accessibility.AccessibilityNodeInfo
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CopyOnWriteArrayList

class RepositoryScopeDeviceTest {
    @Test fun importPreviewDoesNotSwitchUntilConfirmedAndOldSourcesRemain() = runBlocking<Unit> {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val app = context.applicationContext as FreedeskApplication
        val prefs = context.getSharedPreferences("repository-scope", 0)
        val previousOrigin = prefs.getString("origin", null)
        val previousEnabledOrigins = prefs.getStringSet("enabled_origins", null)?.toSet()
        val existing = app.library.sources().associate { it.id to it.json().toString() }
        val priorSource = Source("owned-repo-prior", "自有既有仓来源", "https://example.org/owned-prior-api", 1, origin = "https://example.org/owned-prior-repo.json")
        app.library.saveSources(listOf(priorSource))
        prefs.edit().putString("origin", previousOrigin ?: priorSource.origin)
            .putStringSet("enabled_origins", previousEnabledOrigins.orEmpty() + priorSource.origin).commit()
        val model = withContext(Dispatchers.Main) { AppModel(app) }
        val importedIds = mutableListOf<String>()
        val importedOrigins = mutableListOf<String>()
        val raw = """{"sites":[{"key":"owned-repo-import","name":"自有导入仓","type":1,"api":"https://example.org/owned-repo-api"}]}"""
        try {
            withTimeout(5000) { while (model.state.value.sources.isEmpty()) delay(40) }
            val scope = model.state.value.activeRepository
            val oldEnabledSourceIds = model.state.value.contentSources.map { it.id }.toSet()
            withContext(Dispatchers.Main) { model.importText(raw) }
            withTimeout(5000) { while (model.state.value.busy) delay(40) }
            assertNotNull(model.state.value.importPreview)
            assertEquals(scope, model.state.value.activeRepository)
            withContext(Dispatchers.Main) { model.dismissImport() }
            assertEquals(scope, model.state.value.activeRepository)
            withContext(Dispatchers.Main) { model.importText(raw) }
            withTimeout(5000) { while (model.state.value.busy) delay(40) }
            val preview = model.state.value.importPreview!!
            importedIds += preview.sources.map { it.id }
            importedOrigins += preview.origin
            withContext(Dispatchers.Main) { model.confirmImport() }
            withTimeout(5000) { while (model.state.value.busy || model.state.value.contentSources.none { it.id in importedIds }) delay(40) }
            assertEquals(preview.origin, model.state.value.activeRepository)
            assertEquals(preview.origin, prefs.getString("origin", null))
            assertTrue(model.state.value.enabledRepositoryOrigins.containsAll(oldEnabledSourceIds.mapNotNull { id -> model.state.value.sources.firstOrNull { it.id == id }?.origin }))
            assertTrue(model.state.value.enabledRepositoryOrigins.contains(preview.origin))
            assertTrue(model.state.value.contentSources.map { it.id }.containsAll(oldEnabledSourceIds + importedIds))
            existing.forEach { (id, payload) -> assertEquals(payload, app.library.source(id)!!.json().toString()) }
            File(context.filesDir, "repository-import-scope.json").writeText(JSONObject().put("status", "passed")
                .put("previewAndCancelKeepScope", true).put("confirmSelectsImportedRepository", true)
                .put("confirmAddsImportedRepositoryWithoutDisablingExisting", true)
                .put("oldSourcePayloadsPreserved", true).put("thirdPartyCodeExecuted", false).toString(2))
        } finally {
            withContext(Dispatchers.Main) { androidx.lifecycle.ViewModelStore().apply { put("owned", model); clear() } }
            app.library.deleteSource(priorSource.id)
            importedIds.forEach(app.library::deleteSource)
            importedOrigins.forEach { origin ->
                app.library.writableDatabase.delete("config_snapshots", "repository_id=?", arrayOf(stableId(origin)))
                app.library.writableDatabase.delete("repositories", "repository_id=?", arrayOf(stableId(origin)))
            }
            prefs.edit().apply {
                if (previousOrigin == null) remove("origin") else putString("origin", previousOrigin)
                if (previousEnabledOrigins == null) remove("enabled_origins") else putStringSet("enabled_origins", previousEnabledOrigins)
            }.commit()
        }
    }

    @Test fun actualRepositorySwitchScopesSearchAndKeepsOldLibraryRecords() = runBlocking<Unit> {
        val inst = InstrumentationRegistry.getInstrumentation()
        val context = inst.targetContext
        val app = context.applicationContext as FreedeskApplication
        val prefs = context.getSharedPreferences("repository-scope", 0)
        val previousOrigin = prefs.getString("origin", null)
        val previousEnabledOrigins = prefs.getStringSet("enabled_origins", null)?.toSet()
        val vodPrefs = context.getSharedPreferences("vod-page", 0); val previousVod = vodPrefs.all.toMap()
        val existing = app.library.sources().associate { it.id to it.json().toString() }
        val requests = CopyOnWriteArrayList<String>()
        val server = ServerSocket(0, 10, InetAddress.getByName("127.0.0.1"))
        val worker = kotlin.concurrent.thread(isDaemon = true) {
            while (!server.isClosed) try {
                val socket = server.accept()
                kotlin.concurrent.thread(isDaemon = true) { socket.use {
                    try {
                        it.soTimeout = 3000
                        val reader = it.getInputStream().bufferedReader()
                        val path = reader.readLine().split(' ')[1]; requests += path
                        while (!reader.readLine().isNullOrEmpty()) { }
                        if (path.contains("slow")) Thread.sleep(1200)
                        val bytes = """{"list":[{"vod_id":"own","vod_name":"${if (path.startsWith("/a")) "仓A结果" else "仓B结果"}"}]}""".toByteArray()
                        it.getOutputStream().apply { write("HTTP/1.1 200 OK\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n".toByteArray()); write(bytes); flush() }
                    } catch (_: Exception) { }
                } }
            } catch (_: Exception) { }
        }
        val base = "http://127.0.0.1:${server.localPort}"
        val a = Source("owned-repo-a", "自有仓A影视", "$base/a", 1, origin = "$base/repo-a.json")
        val b = a.copy(id = "owned-repo-b", name = "自有仓B影视", url = "$base/b", origin = "$base/repo-b.json")
        val live = b.copy(id = "owned-repo-b-live", name = "自有仓B直播", kind = -1)
        val media = Media("owned-repo-favorite", a.id, "own", "自有旧仓收藏")
        var activity: MainActivity? = null
        var restored: AppModel? = null
        fun labels(): List<AccessibilityNodeInfo> {
            inst.uiAutomation.clearCache()
            val result = mutableListOf<AccessibilityNodeInfo>()
            fun walk(node: AccessibilityNodeInfo?) { if (node == null) return; result += node; repeat(node.childCount) { walk(node.getChild(it)) } }
            walk(inst.uiAutomation.rootInActiveWindow?.takeIf { it.packageName?.toString() == context.packageName }); return result
        }
        suspend fun click(text: String, scroll: Boolean = false) {
            val clicked = withTimeoutOrNull(8000) { while (true) {
                val tree = labels()
                val success = tree.filter { node ->
                    node.isVisibleToUser && listOfNotNull(node.text, node.contentDescription).any { it.startsWith(text) }
                }.any { node ->
                    generateSequence(node) { it.parent }.firstOrNull { it.isEnabled && it.isClickable }
                        ?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true
                }
                if (success) break
                if (scroll) tree.firstOrNull { it.isScrollable && AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_DOWN in it.actionList }
                    ?.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_DOWN.id)
                delay(100)
            }; true } ?: false
            assertTrue("Button was not available: $text. Visible labels: ${labels().filter { it.isVisibleToUser }.mapNotNull { it.contentDescription ?: it.text }.take(16)}", clicked)
            delay(250)
        }
        val keywords = listOf("自有切仓430", "自有切仓slow430")
        try {
            app.library.saveSources(listOf(a, b, live)); app.library.favorite(media, true); app.library.saveHistory(media, "1", 1234, 9000)
            prefs.edit().putString("origin", a.origin).putStringSet("enabled_origins", setOf(a.origin)).commit()
            inst.setInTouchMode(false)
            activity = inst.startActivitySync(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
            val model = withContext(Dispatchers.Main) { ViewModelProvider(activity!!)[AppModel::class.java] }
            withTimeout(5000) { while (model.state.value.sources.none { it.id == b.id }) delay(40) }
            withContext(Dispatchers.Main) { model.selectRepository(a.origin); model.page("来源") }
            click("仓库管理")
            click("切换仓库", scroll = true)
            click(b.origin, scroll = true)
            assertEquals(b.origin, model.state.value.activeRepository)
            assertEquals(setOf(a.origin, b.origin), model.state.value.enabledRepositoryOrigins)
            assertEquals(setOf(a.id, b.id, live.id), model.state.value.contentSources.map { it.id }.toSet())
            withContext(Dispatchers.Main) { model.search(keywords.first()) }
            withTimeout(5000) { while (model.state.value.busy) delay(40) }
            assertEquals(setOf(a.id, b.id), model.state.value.searchStatuses.map { it.sourceId }.toSet())
            assertEquals(setOf("仓A结果", "仓B结果"), model.state.value.items.map { it.title }.toSet())
            assertEquals(2, requests.size); assertTrue(requests.any { it.startsWith("/a?") }); assertTrue(requests.any { it.startsWith("/b?") })
            withContext(Dispatchers.Main) { model.search(keywords.last()) }
            withTimeout(3000) { while (requests.none { it.startsWith("/a?") && it.contains("slow") }) delay(40) }
            withContext(Dispatchers.Main) { model.toggleRepository(a.origin) }
            assertEquals(setOf(b.origin), model.state.value.enabledRepositoryOrigins)
            assertEquals(setOf(b.id, live.id), model.state.value.contentSources.map { it.id }.toSet())
            delay(1400)
            assertTrue(model.state.value.items.isEmpty()); assertTrue(model.state.value.searchStatuses.isEmpty()); assertFalse(model.state.value.busy)
            restored = withContext(Dispatchers.Main) { AppModel(app) }
            withTimeout(5000) { while (restored!!.state.value.sources.isEmpty()) delay(40) }
            assertEquals(b.origin, restored!!.state.value.activeRepository)
            assertEquals(setOf(b.origin), restored!!.state.value.enabledRepositoryOrigins)
            val beforeRestore = requests.size
            vodPrefs.edit().putString("sourceId", a.id).putString("digest", a.configDigest).commit()
            withContext(Dispatchers.Main) { restored!!.restoreVodPage() }
            delay(250)
            assertTrue(restored!!.state.value.selectedSource.isBlank()); assertEquals(beforeRestore, requests.size)
            vodPrefs.edit().putString("sourceId", b.id).putString("digest", b.configDigest).commit()
            withContext(Dispatchers.Main) { model.page("影视") }
            withTimeout(5000) { while (model.state.value.busy || model.state.value.selectedSource != b.id) delay(40) }
            assertEquals("仓B结果", model.state.value.items.single().title)
            assertTrue(app.library.favorites().any { it.id == media.id })
            assertEquals(1234L, app.library.history().single { it.media.id == media.id }.position)
            existing.forEach { (id, payload) -> assertEquals(payload, app.library.source(id)!!.json().toString()) }
            withContext(Dispatchers.Main) { model.page("来源") }; delay(400)
            inst.uiAutomation.takeScreenshot()?.let { bitmap -> File(context.filesDir, "repository-scope.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }; bitmap.recycle() }
            File(context.filesDir, "repository-scope.json").writeText(JSONObject().put("status", "passed")
                .put("actualRepositoryDialogUsed", true).put("multipleEnabledRepositoriesSearched", true)
                .put("disablingRepositoryClearsItsInFlightSearch", true).put("enabledSetRestoredByNewModel", true)
                .put("disabledRepositoryVodRestoreMadeNoRequest", true)
                .put("actualVodPageRestoredEnabledRepositorySource", true)
                .put("favoritesHistoryAndSourcePayloadsPreserved", true).put("thirdPartyCodeExecuted", false).toString(2))
        } finally {
            withContext(Dispatchers.Main) {
                activity?.finish()
                restored?.let { androidx.lifecycle.ViewModelStore().apply { put("owned", it); clear() } }
            }
            for (source in listOf(a,b,live)) app.library.deleteSource(source.id)
            app.library.favorite(media, false); app.library.deleteHistory(media.id)
            keywords.forEach { app.library.writableDatabase.delete("search", "term=?", arrayOf(it)) }
            prefs.edit().apply { if (previousOrigin == null) remove("origin") else putString("origin", previousOrigin) }.commit()
            prefs.edit().apply { if (previousEnabledOrigins == null) remove("enabled_origins") else putStringSet("enabled_origins", previousEnabledOrigins) }.commit()
            vodPrefs.edit().clear().apply { previousVod.forEach { (key, value) -> when (value) {
                is String -> putString(key, value); is Int -> putInt(key, value); is Boolean -> putBoolean(key, value); is Long -> putLong(key, value); is Float -> putFloat(key, value)
            } } }.commit()
            server.close(); worker.join(1000)
        }
    }
}
