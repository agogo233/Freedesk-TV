package com.freedesk.tv

import androidx.lifecycle.ViewModelStore
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CopyOnWriteArrayList

class SnapshotBaseDeviceTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val raw = """{"spider":"./owned.jar","sites":[{"key":"cms","name":"自有相对接口","type":1,"api":"./api"},{"key":"dex","name":"自有动态声明","type":3,"api":"csp_Own"}],"lives":[{"name":"自有直播声明","url":"./live.m3u"}]}"""

    @Test fun eachRevisionRetainsItsOwnRedirectBaseAndCorruptionCannotBeParsedAsHistory() {
        val name = "owned-snapshot-bases.db"; context.deleteDatabase(name)
        val store = LibraryStore(context, name)
        val origin = "https://example.org/owned-entry"; val a = "https://cdn.example.org/a/tv.json"; val b = "https://cdn.example.org/b/tv.json"
        try {
            store.commitImport(CatalogParser.import(raw, origin, a), "自有", raw)
            val current = CatalogParser.import(raw, origin, b)
            store.commitImport(current, "自有", raw)
            for ((revision, base) in listOf(1 to a, 2 to b)) {
                val snapshot = store.readSnapshot(origin, revision)!!
                assertEquals(base, snapshot.base); assertEquals(raw, snapshot.raw)
                val restored = CatalogParser.import(snapshot.raw, snapshot.origin, snapshot.base)
                assertEquals(base.substringBeforeLast('/') + "/api", restored.sources.single { it.siteKey == "cms" }.url)
                assertEquals(base.substringBeforeLast('/') + "/owned.jar", RuntimeReference.from(restored.sources.single { it.siteKey == "dex" }).url)
                assertEquals(base.substringBeforeLast('/') + "/live.m3u", restored.sources.single { it.kind == -1 }.url)
            }
            assertTrue(store.snapshotDiff(origin, current.sources).single().contains("没有站点变化"))
            store.writableDatabase.execSQL("UPDATE config_snapshots SET digest='owned-invalid' WHERE repository_id=? AND revision=2", arrayOf(stableId(origin)))
            assertTrue(runCatching { store.readSnapshot(origin, 2) }.isFailure)
            assertTrue(store.snapshotDiff(origin, current.sources).first().contains("旧修订无法核验"))
            store.writableDatabase.execSQL("UPDATE config_snapshots SET digest=?,base='' WHERE repository_id=? AND revision=2", arrayOf(stableId(raw), stableId(origin)))
            assertTrue(runCatching { store.readSnapshot(origin, 2) }.exceptionOrNull()!!.message.orEmpty().contains("缺少已核验"))
            assertEquals(2, store.activeRevision(origin))
            File(context.filesDir, "snapshot-base-revisions.json").writeText(JSONObject().put("status", "passed")
                .put("eachRevisionKeepsItsOwnBase", true).put("relativeApiJarAndLiveResolvedFromSavedBase", true)
                .put("rawCorruptionRejected", true).put("unknownBaseRejected", true).put("comparisonFallbackExplicit", true)
                .put("thirdPartyCodeExecuted", false).toString(2))
        } finally { store.close(); context.deleteDatabase(name) }
    }

    @Test fun versionElevenMigrationRecoversOnlyWitnessedActiveBaseAndPreservesRawSourceApprovals() {
        val name = "owned-snapshot-base-upgrade.db"; context.deleteDatabase(name)
        var store = LibraryStore(context, name)
        val origin = "https://example.org/owned-migration"; val base = "https://cdn.example.org/current/tv.json"
        try {
            store.commitImport(CatalogParser.import(raw, origin, "https://cdn.example.org/older/tv.json"), "旧", raw)
            val preview = CatalogParser.import(raw, origin, base); store.commitImport(preview, "当前", raw)
            val dex = preview.sources.single { it.kind == 3 }
            store.saveSources(listOf(dex.copy(runtimeSha256 = "a".repeat(64), runtimeConfigDigest = dex.configDigest, runtimeApprovedAt = 123, webParseApproved = true)))
            val unmatchedOrigin = "https://example.org/owned-unmatched"
            val unmatched = CatalogParser.import(raw, unmatchedOrigin, "https://cdn.example.org/unmatched/tv.json")
            store.commitImport(unmatched, "不匹配", raw)
            store.saveSources(listOf(unmatched.sources.first().copy(siteConfig = """{"key":"cms","ext":"changed"}""")))
            val before = store.readableDatabase.rawQuery("SELECT id,payload FROM sources ORDER BY id", null).use { c -> buildList { while (c.moveToNext()) add(c.getString(0) to c.getString(1)) } }
            store.prepareLegacySchema(11); store.close(); store = LibraryStore(context, name)
            assertEquals(13, store.readableDatabase.version)
            assertEquals(base, store.readSnapshot(origin, 2)!!.base)
            assertTrue(runCatching { store.readSnapshot(origin, 1) }.isFailure)
            assertTrue(runCatching { store.readSnapshot(unmatchedOrigin, 1) }.isFailure)
            before.forEach { (id, payload) ->
                val actual = store.readableDatabase.rawQuery("SELECT payload FROM sources WHERE id=?", arrayOf(id)).use { it.moveToFirst(); it.getString(0) }
                assertEquals(payload, actual)
            }
            assertTrue(store.source(dex.id)!!.runtimeApproved); assertTrue(store.source(dex.id)!!.webParseApproved)
            File(context.filesDir, "snapshot-base-upgrade.json").writeText(JSONObject().put("status", "passed")
                .put("database11To12", true).put("activeBaseRecoveredOnlyFromMatchingSourceContext", true)
                .put("olderAndMismatchedRevisionBaseNotGuessed", true).put("allRawSourcePayloadsAndApprovalsUnchanged", true)
                .put("thirdPartyCodeExecuted", false).toString(2))
        } finally { store.close(); context.deleteDatabase(name) }
    }

    @Test fun actualUrlImportStoresFinalRedirectAddressWithoutFetchingDeclaredCode() = runBlocking<Unit> {
        val app = context.applicationContext as FreedeskApplication
        val preferences = context.getSharedPreferences("repository-scope", 0); val oldScope = preferences.getString("origin", null)
        val server = ServerSocket(0, 10, InetAddress.getByName("127.0.0.1"))
        val base = "http://127.0.0.1:${server.localPort}"; val origin = "$base/entry"
        val requests = CopyOnWriteArrayList<String>()
        val worker = kotlin.concurrent.thread(isDaemon = true) {
            while (!server.isClosed) try { server.accept().use { socket ->
                socket.soTimeout = 3000
                val reader = socket.getInputStream().bufferedReader(); val path = reader.readLine().split(' ')[1]
                while (!reader.readLine().isNullOrEmpty()) { }; requests += path
                val bytes = raw.toByteArray()
                socket.getOutputStream().apply {
                    if (path == "/entry") write("HTTP/1.1 302 Found\r\nLocation: /nested/tv.json\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                    else { write("HTTP/1.1 200 OK\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n".toByteArray()); write(bytes) }
                    flush()
                }
            } } catch (_: Exception) { }
        }
        val model = withContext(Dispatchers.Main) { AppModel(app) }
        try {
            withContext(Dispatchers.Main) { model.importUrl(origin) }
            withTimeout(5000) { while (model.state.value.busy) delay(40) }
            assertEquals("$base/nested/tv.json", model.state.value.importPreview!!.configBase)
            withContext(Dispatchers.Main) { model.confirmImport() }
            withTimeout(5000) { while (model.state.value.busy) delay(40) }
            val snapshot = app.library.readSnapshot(origin, 1)!!
            assertEquals("$base/nested/tv.json", snapshot.base)
            assertEquals(raw, snapshot.raw)
            assertEquals("$base/nested/api", app.library.sources().single { it.origin == origin && it.siteKey == "cms" }.url)
            assertEquals(listOf("/entry", "/nested/tv.json"), requests.toList())
            File(context.filesDir, "snapshot-base-redirect-import.json").writeText(JSONObject().put("status", "passed")
                .put("actualMainModelImportAndCommit", true).put("finalRedirectBaseSaved", true)
                .put("onlyTwoConfigurationRequests", true).put("declaredCodeNotFetchedOrExecuted", true).toString(2))
        } finally {
            withContext(Dispatchers.Main) { ViewModelStore().apply { put("owned", model); clear() } }
            app.library.sources().filter { it.origin == origin }.forEach { app.library.deleteSource(it.id) }
            app.library.writableDatabase.delete("config_snapshots", "repository_id=?", arrayOf(stableId(origin)))
            app.library.writableDatabase.delete("repositories", "repository_id=?", arrayOf(stableId(origin)))
            preferences.edit().apply { if (oldScope == null) remove("origin") else putString("origin", oldScope) }.commit()
            server.close(); worker.join(1000)
        }
    }
}
