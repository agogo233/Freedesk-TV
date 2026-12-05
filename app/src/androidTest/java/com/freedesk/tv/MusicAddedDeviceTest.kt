package com.freedesk.tv

import android.content.Intent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File

class MusicAddedDeviceTest {
    private val inst get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = inst.targetContext
    private fun snapshot(): JSONObject {
        val store = (context.applicationContext as FreedeskApplication).library
        val tables = listOf("sources", "favorites", "history", "music", "music_session", "playlists", "music_locations", "repositories", "config_snapshots", "music_tracks")
        return JSONObject().apply {
            put("databaseVersion", store.readableDatabase.version)
            tables.forEach { table ->
                val select = if (table == "music_tracks") "id,location_id,path,title,payload,available,generation" else "*"
                val rows = store.readableDatabase.rawQuery("SELECT $select FROM $table ORDER BY 1", null).use { c -> buildList {
                    while (c.moveToNext()) add(stableId((0 until c.columnCount).joinToString("\u0000") { c.getString(it).orEmpty() }))
                } }
                put(table, JSONObject().put("count", rows.size).put("digest", stableId(rows.joinToString("\n"))))
            }
        }
    }
    @Test fun captureBeforeDatabase13Upgrade() {
        val before = snapshot(); assertEquals(12, before.getInt("databaseVersion"))
        val store = (context.applicationContext as FreedeskApplication).library
        store.writableDatabase.rawQuery("PRAGMA wal_checkpoint(FULL)", null).use { c -> assertTrue(c.moveToFirst()); assertEquals(0, c.getInt(0)) }
        context.getDatabasePath("freedesk.db").copyTo(File(context.filesDir, "before-db13-private-backup.db"), overwrite = true)
        File(context.filesDir, "before-music-added-db13.json").writeText(before.toString(2))
    }
    @Test fun verifyActualUserDatabase13UpgradeDoesNotRewriteExistingData() {
        val before = JSONObject(File(context.filesDir, "before-music-added-db13.json").readText()); val after = snapshot()
        assertEquals(13, after.getInt("databaseVersion"))
        before.keys().asSequence().filter { it != "databaseVersion" }.forEach { key -> assertEquals(key, before.getJSONObject(key).toString(), after.getJSONObject(key).toString()) }
        val store = (context.applicationContext as FreedeskApplication).library
        store.readableDatabase.rawQuery("SELECT count(*) FROM music_tracks WHERE added_at<>0", null).use { c -> c.moveToFirst(); assertEquals(0, c.getInt(0)) }
        File(context.filesDir, "music-added-user-migration.json").writeText(after.put("status", "passed").put("existingDataDigestsUnchanged", true).put("oldAddedTimesUnknown", true).toString(2))
    }
    @Test fun historicalMigrationsRefreshReappearanceAndPagedSortPreserveFirstAddition() {
        val checked = JSONArray()
        for (version in listOf(6, 7, 8, 11, 12)) {
            val name = "owned-added-$version.db"; context.deleteDatabase(name)
            var store = LibraryStore(context, name); var registry = MusicLocations(context, store)
            val added = registry.add("webdav", "自有最近添加")
            registry.settings(added.id).save(NasCredentials("https://example.org/owned/"))
            val location = registry.get(added.id)
            fun media(path: String) = location.media(location.resolve(path), path)
            val original = media("old.wav")
            var index = MusicIndex(store)
            var run = index.begin(location, ""); index.stage(run, listOf("old.wav" to original)); index.finish(run.copy(status = "complete"), true)
            store.saveSources(listOf(Source("owned-added-source", "保留来源", "https://example.org/", 1)))
            store.prepareLegacySchema(version); store.close()
            store = LibraryStore(context, name); registry = MusicLocations(context, store); index = MusicIndex(store)
            try {
                assertEquals(13, store.readableDatabase.version); assertEquals("owned-added-source", store.sources().single().id)
                if (version >= 7) assertEquals(0L, index.page(location.id).single().addedAt)
                run = index.begin(location, ""); index.stage(run, listOf("new.wav" to media("new.wav"))); index.finish(run.copy(status = "partial"), true)
                val first = index.page(location.id).single { it.path == "new.wav" }; assertTrue(first.addedAt > 0)
                run = index.begin(location, ""); index.stage(run, listOf("new.wav" to media("new.wav").copy(id = "new-unstable-id", title = "改标签"))); index.finish(run.copy(status = "complete"), true)
                assertEquals(first.addedAt, index.page(location.id).single { it.path == "new.wav" }.addedAt)
                assertEquals(first.media.id, index.page(location.id).single { it.path == "new.wav" }.media.id)
                run = index.begin(location, ""); index.finish(run.copy(status = "complete"), true)
                run = index.begin(location, ""); index.stage(run, listOf("new.wav" to media("new.wav"))); index.finish(run.copy(status = "complete"), true)
                assertEquals(first.addedAt, index.page(location.id).single { it.path == "new.wav" }.addedAt)
                run = index.begin(location, ""); index.stage(run, listOf("cancelled.wav" to media("cancelled.wav"))); index.finish(run.copy(status = "cancelled"), false)
                assertFalse(index.page(location.id).any { it.path == "cancelled.wav" })
                run = index.begin(location, ""); index.stage(run, (0 until 105).map { "paged$it.wav" to media("paged$it.wav") }); index.finish(run.copy(status = "partial"), true)
                store.writableDatabase.execSQL("UPDATE music_tracks SET added_at=1000 WHERE location_id=? AND path<>'old.wav'", arrayOf(location.id))
                val rows = index.page(location.id, sort = "added", descending = true) + index.page(location.id, sort = "added", descending = true, offset = 100)
                assertEquals(index.count(location.id), rows.size); assertEquals(rows.size, rows.map { it.media.id }.toSet().size)
                if (version >= 7) { assertEquals("old.wav", rows.last().path); assertEquals("old.wav", index.page(location.id, sort = "added").lastOrNull { it.addedAt == 0L }?.path ?: index.page(location.id, sort = "added", offset = 100).last().path) }
                checked.put(version)
            } finally { registry.delete(added.id); store.close(); context.deleteDatabase(name) }
        }
        File(context.filesDir, "music-added-contract.json").writeText(JSONObject().put("status", "passed").put("historicalVersions", checked)
            .put("oldTimeUnknown", true).put("refreshAndReappearancePreserveTimestampAndIdentity", true)
            .put("cancelDoesNotPublish", true).put("paginationWithTiedTimesHasNoDuplicates", true).toString(2))
    }
    @Test fun actualSongSortUsesFirstAddedTimesAndKeepsUnknownLast() = runBlocking<Unit> {
        val app = context.applicationContext as FreedeskApplication; val registry = MusicLocations(context); val index = MusicIndex(app.library)
        val added = registry.add("webdav", "000自有最近添加"); var activity: MainActivity? = null
        fun nodes(): List<AccessibilityNodeInfo> {
            inst.uiAutomation.clearCache(); val result = mutableListOf<AccessibilityNodeInfo>()
            fun read(node: AccessibilityNodeInfo?) { if (node == null) return; result += node; repeat(node.childCount) { read(node.getChild(it)) } }
            read(inst.uiAutomation.rootInActiveWindow); return result
        }
        suspend fun click(text: String) { withTimeout(8000) { while (true) {
            var node = nodes().firstOrNull { it.text?.toString() == text && it.isVisibleToUser }; while (node != null && !node.isClickable) node = node.parent
            if (node?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true) break; delay(50)
        } }; delay(200) }
        fun titles() = nodes().mapNotNull { it.text?.toString()?.takeIf { text -> text.startsWith("播放 · ") }?.substringBefore('\n')?.removePrefix("播放 · ") }.distinct()
        try {
            registry.settings(added.id).save(NasCredentials("https://example.org/owned/")); val location = registry.get(added.id)
            val run = index.begin(location, ""); index.stage(run, listOf("a.wav" to "AA较早", "z.wav" to "ZZ新记录", "old.wav" to "000老记录").map { (path, title) -> path to location.media(location.resolve(path), path).copy(title = title) }); index.finish(run.copy(status = "complete"), true)
            val now = System.currentTimeMillis()
            app.library.writableDatabase.execSQL("UPDATE music_tracks SET added_at=CASE path WHEN 'a.wav' THEN ? WHEN 'z.wav' THEN ? ELSE 0 END WHERE location_id=?", arrayOf<Any>(now - 86_400_000, now, added.id))
            inst.setInTouchMode(false); activity = inst.startActivitySync(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
            withContext(Dispatchers.Main) { activity!!.setContent { androidx.tv.material3.MaterialTheme(colorScheme = androidx.tv.material3.darkColorScheme(primary = Amber, onBackground = Ink, onSurface = Ink)) {
                androidx.compose.runtime.CompositionLocalProvider(androidx.tv.material3.LocalContentColor provides Ink) { MusicIndexBrowser({}, { _, _ -> }) }
            } } }
            click("索引位置 · 000自有最近添加"); click("歌曲排序：最近添加")
            withTimeout(5000) { while (titles() != listOf("ZZ新记录", "AA较早", "000老记录")) delay(50) }
            click("刷新索引列表"); assertEquals(listOf("ZZ新记录", "AA较早", "000老记录"), titles())
            click("当前视图降序")
            withTimeout(5000) { while (titles() != listOf("AA较早", "ZZ新记录", "000老记录")) delay(50) }
            assertTrue(nodes().any { it.text?.toString()?.contains("首次添加时间未知") == true })
            inst.uiAutomation.takeScreenshot()?.let { image -> File(context.filesDir, "music-added-ui.png").outputStream().use { image.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }; image.recycle() }
            File(context.filesDir, "music-added-ui.json").writeText(JSONObject().put("status", "passed").put("newestFirstByDefault", true)
                .put("reverseSortAndUnknownLast", true).put("refreshDoesNotChangeOrder", true).put("fixturePlaybackOrNetworkExecuted", false).toString(2))
        } finally { withContext(Dispatchers.Main) { activity?.finish() }; index.clear(added.id); registry.delete(added.id) }
    }
}
