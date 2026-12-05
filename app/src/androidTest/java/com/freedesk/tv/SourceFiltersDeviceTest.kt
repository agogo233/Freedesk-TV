package com.freedesk.tv

import android.content.Intent
import android.graphics.Rect
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.URI
import java.net.URLDecoder
import java.util.Base64

class SourceFiltersDeviceTest {
    private val home = """{"class":[{"type_id":"7","type_name":"测试分类"}],"filters":{"7":[{"key":"year","name":"年份","value":[{"n":"全部年份","v":""},{"n":"2024年","v":"2024"}]}]},"list":[]}"""

    @Test fun declarationsPreserveEmptyValuesAndRejectMalformedOrDuplicateMenus() {
        val source = Source("owned", "自有", "https://example.org/api", 4)
        val parsed = CatalogParser.json(home, source)
        assertTrue(parsed.filtersProvided)
        assertEquals("", parsed.sourceFilters.getValue("7").single().options.first().value)
        assertFalse(CatalogParser.json("""{"list":[]}""", source).filtersProvided)
        assertTrue(CatalogParser.json("""{"filters":null,"list":[]}""", source).sourceFilters.isEmpty())
        val repeated = CatalogParser.json(home.replace("\"v\":\"2024\"", "\"v\":\"\""), source).sourceFilters.getValue("7").single().options
        assertEquals(listOf(CatalogFilterOption("全部年份", "")), repeated)
        val bad = listOf(
            home.replace("\"key\":\"year\"", "\"key\":\"\""),
            home.replace("\"filters\":{", "\"filters\":["),
            JSONObject(home).apply { getJSONObject("filters").getJSONArray("7").put(getJSONObject("filters").getJSONArray("7").getJSONObject(0)) }.toString())
        bad.forEach { assertTrue("Malformed declarations must fail visibly", runCatching { CatalogParser.json(it, source) }.isFailure) }
        File(InstrumentationRegistry.getInstrumentation().targetContext.filesDir, "source-filter-parser.json")
            .writeText(JSONObject().put("status", "passed").put("emptyOptionPreserved", true).put("repeatedValuesDeduplicated", true).put("malformedAndDuplicateGroupsRejected", true).toString(2))
    }

    @Test fun touchSelectionReachesGetAndPostAndSurvivesPagingAndRestoreWithoutCrossSourceLeak() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val app = context.applicationContext as FreedeskApplication
        val scopePrefs = context.getSharedPreferences("repository-scope", 0)
        val savedScope = scopePrefs.getString("origin", null)
        val prefs = context.getSharedPreferences("vod-page", 0)
        val savedPrefs = prefs.all.toMap()
        val requests = java.util.Collections.synchronizedList(mutableListOf<Map<String, String>>())
        val server = ServerSocket(0, 20, InetAddress.getByName("127.0.0.1"))
        val worker = kotlin.concurrent.thread(isDaemon = true) {
            while (!server.isClosed) try { server.accept().use { socket ->
                socket.soTimeout = 5000
                val reader = socket.getInputStream().bufferedReader()
                val first = reader.readLine().split(' ')
                val headers = generateSequence { reader.readLine()?.takeIf(String::isNotEmpty) }.toList()
                val length = headers.firstOrNull { it.startsWith("Content-Length:", true) }?.substringAfter(':')?.trim()?.toInt() ?: 0
                val chars = CharArray(length); var offset = 0
                while (offset < length) { val n = reader.read(chars, offset, length - offset); require(n > 0); offset += n }
                val raw = if (first[0] == "POST") String(chars) else URI(first[1]).rawQuery.orEmpty()
                val params = raw.split('&').filter(String::isNotEmpty).associate { URLDecoder.decode(it.substringBefore('='), "UTF-8") to URLDecoder.decode(it.substringAfter('=', ""), "UTF-8") } + ("method" to first[0])
                requests += params
                val body = if (params["t"] == null) home else JSONObject().put("page", params["pg"]!!.toInt()).put("pagecount", 3)
                    .put("list", org.json.JSONArray().put(JSONObject().put("vod_id", "own").put("vod_name", "自有结果"))).toString()
                val bytes = body.toByteArray()
                socket.getOutputStream().apply { write("HTTP/1.1 200 OK\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n".toByteArray()); write(bytes); flush() }
            } } catch (_: Exception) { }
        }
        val source = Source("owned-source-filter", "自有来源筛选", "http://127.0.0.1:${server.localPort}/api", 4)
        var activity: MainActivity? = null
        val models = mutableListOf<AppModel>()
        suspend fun model(): AppModel = withContext(Dispatchers.Main) { AppModel(app).also { models += it } }
        suspend fun waitFor(check: () -> Boolean) = withTimeout(10_000) { while (!check()) delay(60) }
        suspend fun loaded(model: AppModel) = waitFor { !model.state.value.busy && model.state.value.selectedSource == source.id }
        fun find(label: String): AccessibilityNodeInfo? {
            instrumentation.uiAutomation.clearCache()
            fun walk(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
                if (node == null) return null
                if (node.text?.toString() == label) return node
                repeat(node.childCount) { walk(node.getChild(it))?.let { found -> return found } }
                return null
            }
            return walk(instrumentation.uiAutomation.rootInActiveWindow)
        }
        fun tap(label: String) {
            val bounds = Rect(); requireNotNull(find(label)).getBoundsInScreen(bounds)
            val down = SystemClock.uptimeMillis()
            for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
                val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, bounds.exactCenterX(), bounds.exactCenterY(), 0).apply { this.source = InputDevice.SOURCE_TOUCHSCREEN }
                try { assertTrue(instrumentation.uiAutomation.injectInputEvent(event, true)) } finally { event.recycle() }
            }
        }
        fun lastFilters(): JSONObject = JSONObject(String(Base64.getDecoder().decode(requests.last()["ext"])))
        var stage = "准备"
        try {
            app.library.saveSources(listOf(source))
            val model = model(); waitFor { model.state.value.sources.any { it.id == source.id } }
            withContext(Dispatchers.Main) { model.selectRepository(source.origin) }
            withContext(Dispatchers.Main) { model.browse(source) }; loaded(model)
            withContext(Dispatchers.Main) { model.browse(source, "7") }; loaded(model)
            assertEquals("year", model.state.value.sourceFilters.getValue("7").single().key)
            stage = "触摸对话框"
            activity = instrumentation.startActivitySync(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
            withContext(Dispatchers.Main) { activity!!.setContent { androidx.tv.material3.MaterialTheme {
                SourceFilterDialog(model.state.value.sourceFilters.getValue("7"), emptyMap(), {}, { model.applySourceFilters(it) })
            } } }
            waitFor { find("2024年") != null }; tap("2024年"); tap("应用来源筛选")
            waitFor { model.state.value.selectedFilters["year"] == "2024" && !model.state.value.busy }
            assertEquals("2024", lastFilters().getString("year"))
            stage = "翻页"
            withContext(Dispatchers.Main) { model.browse(source, "7", 2) }; loaded(model)
            assertEquals("2", requests.last()["pg"]); assertEquals("2024", lastFilters().getString("year"))
            stage = "恢复"
            val restored = model(); waitFor { restored.state.value.sources.any { it.id == source.id } }
            val before = requests.size
            withContext(Dispatchers.Main) { restored.restoreVodPage() }; loaded(restored)
            val restoredRequests = synchronized(requests) { requests.drop(before) }
            // Read the declarations, reopen the saved second page, then fill the short batch.
            assertEquals(listOf(null, "2", "3"), restoredRequests.map { it["pg"] })
            restoredRequests.drop(1).forEach { request ->
                assertEquals("7", request["t"])
                assertEquals("2024", JSONObject(String(Base64.getDecoder().decode(request.getValue("ext")))).getString("year"))
            }
            assertEquals(3, restored.state.value.pageNumber)
            assertEquals(1, restored.state.value.items.size)
            stage = "分类切换"
            withContext(Dispatchers.Main) { model.browse(source, "8") }; loaded(model)
            assertTrue(model.state.value.selectedFilters.isEmpty()); assertEquals(0, lastFilters().length())
            stage = "POST"
            val post = source.copy(siteConfig = """{"freedeskProfile":"catvod-post-v1"}""")
            CatalogRepository().page(post, "7", 2, filters = mapOf("year" to "2024"))
            assertEquals("POST", requests.last()["method"]); assertEquals("2024", lastFilters().getString("year"))
            stage = "同站配置变化"
            withContext(Dispatchers.Main) { restored.browse(post, "7") }; loaded(restored)
            assertTrue(restored.state.value.selectedFilters.isEmpty()); assertEquals(0, lastFilters().length())
            stage = "来源切换"
            withContext(Dispatchers.Main) { model.browse(source.copy(id = "owned-source-filter-other"), "7") }
            waitFor { !model.state.value.busy }
            assertTrue(model.state.value.selectedFilters.isEmpty()); assertEquals(0, lastFilters().length())
            File(context.filesDir, "source-filter-flow.json").writeText(JSONObject().put("status", "passed").put("touchDialog", true)
                .put("getAndPost", true).put("pagingAndRestore", true).put("categoryAndSourceReset", true).put("thirdPartyCodeExecuted", false).toString(2))
        } catch (failure: Throwable) {
            File(context.filesDir, "source-filter-failure.json").writeText(JSONObject().put("stage", stage).put("error", failure.toString()).toString(2)); throw failure
        } finally {
            withContext(Dispatchers.Main) { models.forEach { it.cancel() }; activity?.finish() }
            app.library.deleteSource(source.id)
            prefs.edit().clear().apply {
                savedPrefs.forEach { (key, value) -> when (value) { is String -> putString(key, value); is Int -> putInt(key, value); is Boolean -> putBoolean(key, value); is Long -> putLong(key, value); is Float -> putFloat(key, value) } }
            }.commit()
            scopePrefs.edit().apply { if (savedScope == null) remove("origin") else putString("origin", savedScope) }.commit()
            server.close(); worker.join(1000)
        }
    }
}
