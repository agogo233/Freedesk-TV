package com.freedesk.tv

import android.os.Build
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Semaphore
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.security.MessageDigest

@RunWith(AndroidJUnit4::class)
class SourceDeviceTest {
    @Test fun unknownDurationCannotEraseKnownEpisodeDuration() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "history-duration-verification.db"
        val store = LibraryStore(context, name)
        val media = Media("history-duration-test", "test", "fixture", "时长验证")
        try {
            store.saveHistory(media, "第一集", 1000, 60_000, "主线")
            store.saveHistory(media, "第一集", 2000, androidx.media3.common.C.TIME_UNSET, "主线")
            assertEquals(60_000L, store.history().single().duration)
            assertEquals(2000L, store.history().single().position)
            store.saveHistory(media, "第二集", 0, androidx.media3.common.C.TIME_UNSET, "主线")
            assertEquals(0L, store.history().single().duration)
            store.saveHistory(media, "第二集", 1000, 30_000, "主线")
            store.saveHistory(media, "第二集", 1000, androidx.media3.common.C.TIME_UNSET, "备用")
            assertEquals(0L, store.history().single().duration)
        } finally { store.close(); context.deleteDatabase(name) }
    }
    @Test fun databaseUpgradeKeepsImportedData() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "owned-imported-data-upgrade.db"; context.deleteDatabase(name)
        var store = LibraryStore(context, name)
        try {
            val text = InstrumentationRegistry.getInstrumentation().context.assets.open("user-sources.json").bufferedReader().use { it.readText() }
            val original = CatalogParser.import(text, "content://verification/user-sources.json").sources
            store.saveSources(original)
            val media = Media("owned-upgrade-history", original.first().id, "own", "自有迁移历史")
            store.saveHistory(media, "1", 1234, 60000, "主线")
            val before = store.readableDatabase.rawQuery("SELECT id,payload FROM sources ORDER BY id", null).use { c -> buildList {
                while (c.moveToNext()) add(c.getString(0) to c.getString(1))
            } }
            store.prepareLegacySchema(11); store.close(); store = LibraryStore(context, name)
            assertEquals(13, store.readableDatabase.version)
            assertEquals(original.size, store.sources().size)
            before.forEach { (id, payload) ->
                val actual = store.readableDatabase.rawQuery("SELECT payload FROM sources WHERE id=?", arrayOf(id)).use { it.moveToFirst(); it.getString(0) }
                assertEquals(payload, actual)
            }
            assertEquals(1234L, store.history().single().position); assertEquals("主线", store.history().single().line)
            File(context.filesDir, "imported-data-upgrade.json").writeText(JSONObject().put("status", "passed")
                .put("isolatedActualDatabase11To12", true).put("allImportedRawSourcePayloadsPreserved", true)
                .put("importedSourceCount", original.size).put("historyAndLinePreserved", true)
                .put("currentUserSourcesEdited", false).toString(2))
        } finally { store.close(); context.deleteDatabase(name) }
    }
    @Test fun cmsCategoryAndHeaderContract() = runBlocking {
        val server = java.net.ServerSocket(0, 2, java.net.InetAddress.getByName("127.0.0.1"))
        server.soTimeout = 15_000
        val requests = java.util.Collections.synchronizedList(mutableListOf<String>())
        val executor = java.util.concurrent.Executors.newSingleThreadExecutor()
        val task = executor.submit {
            repeat(2) {
                server.accept().use { socket ->
                    val reader = socket.getInputStream().bufferedReader()
                    val lines = mutableListOf<String>()
                    while (true) { val line = reader.readLine() ?: break; if (line.isEmpty()) break; lines += line }
                    requests += lines.joinToString("\n")
                    val body = if (lines.first().contains("ac=detail"))
                        """{"page":1,"pagecount":2,"list":[{"vod_id":"1","vod_name":"契约样本","vod_play_from":"测试","vod_play_url":"播放${'$'}https://example.org/media.mp4"}]}"""
                    else """{"class":[{"type_id":"7","type_name":"电影"}],"list":[]}"""
                    val bytes = body.toByteArray()
                    socket.getOutputStream().apply {
                        write("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n".toByteArray())
                        write(bytes); flush()
                    }
                }
            }
        }
        try {
            val source = Source("contract", "契约样本", "http://127.0.0.1:${server.localPort}/api?ac=list&token=test-only", 1,
                headers = mapOf("User-Agent" to "Freedesk-Contract-Test"))
            val result = CatalogRepository().page(source)
            assertEquals("7", result.categories.single().id)
            assertEquals("契约样本", result.media.single().title)
            assertEquals(2, result.pageCount)
            task.get(5, java.util.concurrent.TimeUnit.SECONDS)
            assertEquals(2, requests.size)
            assertTrue(requests[0].contains("ac=detail"))
            assertFalse(requests[0].contains("ac=list"))
            assertTrue(requests.all { it.contains("token=test-only") && it.contains("Freedesk-Contract-Test") })
        } finally { server.close(); executor.shutdownNow() }
    }
    @Test fun userSourceNetworkAudit() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val bytes = instrumentation.context.assets.open("user-sources.json").use { it.readBytes() }
        val sources = CatalogParser.import(bytes.toString(Charsets.UTF_8), "content://verification/user-sources.json").sources
        assertEquals(60, sources.size)
        val repository = CatalogRepository()
        val semaphore = Semaphore(3)
        val completed = mutableListOf<JSONObject>()
        val reportFile = File(instrumentation.targetContext.filesDir, "source-audit.json")
        val results = sources.map { source -> async {
            semaphore.acquire()
            try {
                val start = System.currentTimeMillis()
                val result = JSONObject().put("name", source.name).put("kind", source.kind)
                try {
                    val page = withTimeout(30_000) { repository.page(source) }
                    result.put("status", if (page.media.isEmpty()) "empty" else "catalog-readable")
                        .put("items", page.media.size).put("categories", page.categories.size)
                        .put("sampleTitle", page.media.firstOrNull()?.title.orEmpty())
                    val first = page.media.firstOrNull()
                    if (first != null && source.kind != -1) {
                        val detail = withTimeout(30_000) { repository.page(source, detail = first.remoteId) }
                        result.put("detailItems", detail.media.size).put("playLines", detail.media.firstOrNull()?.lines?.size ?: 0)
                    }
                    result.put("playback", "not-tested")
                } catch (e: Exception) {
                    result.put("status", "failed").put("errorType", e.javaClass.simpleName)
                        .put("error", e.message.orEmpty().substringBefore("http").take(240))
                }
                result.put("elapsedMs", System.currentTimeMillis() - start)
                completed += result
                reportFile.writeText(JSONObject().put("state", "running").put("completed", completed.size).put("total", sources.size)
                    .put("results", JSONArray(completed)).toString(2))
                result
            } finally { semaphore.release() }
        } }.awaitAll()
        val report = JSONObject().put("state", "finished").put("checkedAt", System.currentTimeMillis()).put("model", Build.MODEL)
            .put("api", Build.VERSION.SDK_INT).put("inputSha256", MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) })
            .put("scope", "Real-device configuration, catalog and detail requests; playback is separately verified")
            .put("results", JSONArray(results))
        reportFile.writeText(report.toString(2))
        assertTrue("No readable VOD source; inspect source-audit.json", results.any { it.getInt("kind") != -1 && it.getString("status") == "catalog-readable" })
        assertTrue("No readable live playlist; inspect source-audit.json", results.any { it.getInt("kind") == -1 && it.getString("status") == "catalog-readable" })
    }
}
