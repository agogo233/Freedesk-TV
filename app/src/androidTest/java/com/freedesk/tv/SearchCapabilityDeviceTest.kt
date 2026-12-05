package com.freedesk.tv

import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CopyOnWriteArrayList

class SearchCapabilityDeviceTest {
    @Test fun aggregationSkipsDisabledSearchButRepositoryStillBrowsesIt() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val app = context.applicationContext as FreedeskApplication
        val keyword = "自有兼容检查390"
        val previousSearch = app.library.readableDatabase.rawQuery("SELECT updated FROM search WHERE term=?", arrayOf(keyword)).use { if (it.moveToFirst()) it.getLong(0) else null }
        val requests = CopyOnWriteArrayList<String>()
        val server = ServerSocket(0, 10, InetAddress.getByName("127.0.0.1"))
        val worker = kotlin.concurrent.thread(isDaemon = true) {
            while (!server.isClosed) try { server.accept().use { socket ->
                socket.soTimeout = 3000
                val reader = socket.getInputStream().bufferedReader()
                requests += reader.readLine().split(' ')[1]
                while (!reader.readLine().isNullOrEmpty()) { }
                val bytes = """{"list":[{"vod_id":"owned","vod_name":"自有搜索结果"}]}""".toByteArray()
                socket.getOutputStream().apply { write("HTTP/1.1 200 OK\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n".toByteArray()); write(bytes); flush() }
            } } catch (_: Exception) { }
        }
        val base = "http://127.0.0.1:${server.localPort}"
        val normal = Source("owned-search-yes", "自有可搜索", "$base/yes", 1)
        val disabled = normal.copy(id = "owned-search-no", name = "自有关闭搜索", url = "$base/no", siteConfig = """{"searchable":"0"}""")
        var model: AppModel? = null
        try {
            val repository = CatalogRepository(app)
            assertEquals(1, repository.page(disabled, category = "7").media.size)
            assertEquals(1, requests.size)
            assertTrue(runCatching { repository.page(disabled, query = "自有词") }.isFailure)
            assertEquals(1, requests.size)
            // Replace only this model's in-memory snapshot; never edit or search the user's saved sources.
            model = withContext(Dispatchers.Main) { AppModel(app) }
            delay(300)
            @Suppress("UNCHECKED_CAST")
            val state = AppModel::class.java.getDeclaredField("mutable").apply { isAccessible = true }.get(model) as MutableStateFlow<AppState>
            withContext(Dispatchers.Main) {
                state.value = state.value.copy(activeRepository = normal.origin, sources = listOf(normal, disabled, normal.copy(id = "owned-off", enabled = false), normal.copy(id = "owned-live", kind = -1), normal.copy(id = "owned-unapproved", kind = 3)))
                model.search(keyword)
            }
            withTimeout(10_000) { while (model.state.value.busy || model.state.value.searchStatuses.singleOrNull()?.state != "done") delay(40) }
            assertEquals(listOf(normal.id), model.state.value.searchStatuses.map { it.sourceId })
            assertEquals(1, model.state.value.items.size)
            assertEquals(2, requests.size); assertTrue(requests.last().startsWith("/yes?")); assertTrue(requests.last().contains("wd="))
            File(context.filesDir, "search-capability.json").writeText(JSONObject().put("status", "passed")
                .put("closedSearchStillBrowses", true).put("closedSearchMakesNoRequest", true).put("aggregationOnlyRequestsEligibleSources", true)
                .put("userSourcesEdited", false).put("thirdPartyCodeExecuted", false).toString(2))
        } finally {
            withContext(Dispatchers.Main) { model?.let { androidx.lifecycle.ViewModelStore().apply { put("owned", it); clear() } } }
            app.library.writableDatabase.delete("search", "term=?", arrayOf(keyword))
            if (previousSearch != null) app.library.writableDatabase.insert("search", null, android.content.ContentValues().apply { put("term", keyword); put("updated", previousSearch) })
            server.close(); worker.join(1000)
        }
    }
}
