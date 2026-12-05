package com.freedesk.tv

import android.content.Intent
import android.graphics.Rect
import android.view.InputDevice
import android.view.MotionEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.URI
import java.net.URLDecoder
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

class CategoryConfigDeviceTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private class Server : AutoCloseable {
        private val server = ServerSocket(0, 20, InetAddress.getByName("127.0.0.1"))
        val base = "http://127.0.0.1:${server.localPort}"
        val mode = AtomicInteger()
        val requests = CopyOnWriteArrayList<Map<String, String>>()
        private val worker = kotlin.concurrent.thread(isDaemon = true) {
            while (!server.isClosed) try { server.accept().use { socket ->
                socket.soTimeout = 3000; val reader = socket.getInputStream().bufferedReader()
                val uri = URI(reader.readLine().split(' ')[1]); while (!reader.readLine().isNullOrEmpty()) { }
                val params = uri.rawQuery.orEmpty().split('&').filter(String::isNotEmpty).associate {
                    URLDecoder.decode(it.substringBefore('='), "UTF-8") to URLDecoder.decode(it.substringAfter('=', ""), "UTF-8") }
                requests += params
                val categories = when (mode.get()) { 1 -> listOf("1" to "电影"); 2 -> emptyList(); else -> listOf("1" to "电影", "3" to "综艺", "2" to "剧集") }
                val description = "<p>原创</p><br/>简介 &amp; 附注"
                val body = if (uri.path.endsWith("xml")) {
                    val types = categories.joinToString("") { "<ty id=\"${it.first}\">${it.second}</ty>" }
                    "<rss><class>$types</class><list page=\"1\" pagecount=\"1\"><video><id>owned</id>" +
                        "<name>原创分类结果</name><des><![CDATA[$description]]></des></video></list></rss>"
                } else JSONObject().put("page", params["pg"]?.toInt() ?: 1).put("pagecount", if (params.containsKey("t")) 4 else 1)
                    .put("list", JSONArray().put(JSONObject().put("vod_id", "owned").put("vod_name", "原创分类结果")
                        .put("vod_content", description)))
                    .apply { if (params.containsKey("t")) put("class", JSONArray()) else if (mode.get() != 3) put("class", JSONArray(categories.map { JSONObject().put("type_id", it.first).put("type_name", it.second) })) }.toString()
                val bytes = body.toByteArray()
                socket.getOutputStream().apply { write("HTTP/1.1 200 OK\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n".toByteArray()); write(bytes); flush() }
            } } catch (_: Exception) { }
        }
        override fun close() { server.close(); worker.join(1000) }
    }
    @Test fun xmlAndJsonUseDeclaredNamesAndExplicitEmptyHomeDoesNotTriggerFallback() = runBlocking {
        Server().use { server ->
            for (kind in listOf(0, 1, 4)) {
                val source = Source("owned-category-$kind", "原创分类", "${server.base}/${if (kind == 0) "xml" else "json"}", kind,
                    siteConfig = """{"categories":["剧集","电影"]}""")
                server.mode.set(0)
                val page = CatalogRepository(context).page(source)
                assertEquals(listOf("2", "1"), page.categories.map { it.id }); assertTrue(page.categoriesProvided)
                assertEquals("原创简介 &amp; 附注", page.media.single().summary)
                assertTrue(page.media.single().lines.isEmpty())
                server.mode.set(2); val before = server.requests.size
                val empty = CatalogRepository(context).page(source)
                assertTrue(empty.categoriesProvided); assertTrue(empty.categories.isEmpty())
                assertEquals("An explicit empty declaration must not trigger ac=list", before + 1, server.requests.size)
            }
        }
    }
    @Test fun visibleMenuUsesIdsAndRestoreRejectsRemovedCategoryAndChangedContext() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = context.applicationContext as FreedeskApplication
        val prefs = context.getSharedPreferences("vod-page", 0); val saved = prefs.all.toMap()
        val scopePrefs = context.getSharedPreferences("repository-scope", 0); val previousScope = scopePrefs.getString("origin", null)
        val previousEnabled = scopePrefs.getStringSet("enabled_origins", null)?.toSet()
        val origin = "owned-category-flow"
        val models = mutableListOf<AppModel>(); var activity: MainActivity? = null
        var stage = "source"
        suspend fun model(): AppModel = withContext(Dispatchers.Main) { AppModel(app).also { models += it } }
        suspend fun waitFor(ready: () -> Boolean) {
            check(withTimeoutOrNull(10_000) { while (!ready()) delay(50); true } == true) { "Timed out at $stage" }
        }
        fun find(label: String): AccessibilityNodeInfo? {
            if (android.os.Build.VERSION.SDK_INT >= 34) instrumentation.uiAutomation.clearCache()
            fun walk(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
                if (node == null) return null
                if (android.os.Build.VERSION.SDK_INT < 34 && !node.refresh()) return null
                if (node.text?.toString() == label) return node
                repeat(node.childCount) { walk(node.getChild(it))?.let { found -> return found } }; return null
            }
            return walk(instrumentation.uiAutomation.rootInActiveWindow)
        }
        Server().use { server ->
            val source = Source("owned-category-flow", "原创分类来源", "${server.base}/json", 4, origin = origin,
                siteConfig = """{"categories":["剧集","电影"]}""")
            try {
                assertTrue(scopePrefs.edit().putString("origin", origin).putStringSet("enabled_origins", setOf(origin)).commit())
                app.library.saveSources(listOf(source))
                val model = model(); waitFor { model.state.value.sources.any { it.id == source.id } }
                stage = "home categories"
                withContext(Dispatchers.Main) { model.page("影视"); model.browse(source) }
                waitFor { !model.state.value.busy && model.state.value.categories.size == 2 }
                activity = instrumentation.startActivitySync(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
                withContext(Dispatchers.Main) { activity!!.setContent { TvDisplayTheme(TvDisplaySettings()) {
                    val state by model.state.collectAsState()
                    FreedeskApp(state.copy(activeRepository = source.origin, sources = state.sources.filter { it.id == source.id }), model, null, {}, {}, {}, {}, 0)
                } } }
                stage = "visible menu"
                waitFor { find("剧集") != null && find("电影") != null }
                assertNull(find("综艺"))
                val drama = Rect(); find("剧集")!!.getBoundsInScreen(drama)
                val movie = Rect(); find("电影")!!.getBoundsInScreen(movie); assertTrue(drama.left < movie.left)
                val down = android.os.SystemClock.uptimeMillis()
                for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
                    val event = MotionEvent.obtain(down, android.os.SystemClock.uptimeMillis(), action, drama.exactCenterX(), drama.exactCenterY(), 0).apply { this.source = InputDevice.SOURCE_TOUCHSCREEN }
                    try { instrumentation.uiAutomation.injectInputEvent(event, true) } finally { event.recycle() }
                }
                stage = "touch selection"
                waitFor { !model.state.value.busy && model.state.value.category == "2" }
                assertEquals("2", server.requests.last()["t"]); assertEquals(listOf("2", "1"), model.state.value.categories.map { it.id })
                instrumentation.uiAutomation.takeScreenshot()?.let { bitmap -> File(context.filesDir, "category-config-ui.png").outputStream().use { bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }; bitmap.recycle() }
                withContext(Dispatchers.Main) { activity!!.finish() }; activity = null
                stage = "removed category restoration"
                withContext(Dispatchers.Main) { model.browse(source, "2", 3) }; waitFor { !model.state.value.busy }
                server.mode.set(1); val before = server.requests.size
                val restored = model(); waitFor { restored.state.value.sources.any { it.id == source.id } }
                withContext(Dispatchers.Main) { restored.restoreVodPage() }; waitFor { !restored.state.value.busy && restored.state.value.selectedSource == source.id }
                assertEquals("", restored.state.value.category); assertEquals(1, restored.state.value.pageNumber)
                assertTrue(server.requests.drop(before).none { it.containsKey("t") })
                stage = "empty declaration"
                server.mode.set(2); withContext(Dispatchers.Main) { model.browse(source) }; waitFor { !model.state.value.busy }
                assertTrue(model.state.value.categories.isEmpty())
                server.mode.set(0); withContext(Dispatchers.Main) { model.browse(source) }; waitFor { !model.state.value.busy }
                withContext(Dispatchers.Main) { model.browse(source, "2", 3) }; waitFor { !model.state.value.busy }
                val changed = source.copy(siteConfig = """{"categories":["电影"]}"""); app.library.saveSources(listOf(changed))
                stage = "changed source restoration"
                withContext(Dispatchers.Main) { model.refresh() }; waitFor { model.state.value.selectedSource.isBlank() }
                assertTrue(model.state.value.items.isEmpty()); assertTrue(model.state.value.categories.isEmpty())
                val final = model(); waitFor { final.state.value.sources.any { it.configDigest == changed.configDigest } }
                val start = server.requests.size
                withContext(Dispatchers.Main) { final.restoreVodPage() }; waitFor { !final.state.value.busy && final.state.value.selectedSource == source.id }
                assertEquals("", final.state.value.category); assertEquals(1, final.state.value.pageNumber)
                assertEquals(listOf("1"), final.state.value.categories.map { it.id }); assertTrue(server.requests.drop(start).none { it.containsKey("t") })
                File(context.filesDir, "category-config-flow.json").writeText(JSONObject().put("status", "passed").put("realMenuOrderAndTouchId", true)
                    .put("emptyHomeClearsOldMenu", true).put("removedCategoryRestoreAvoidsRequest", true).put("configChangeClearsContextAndRestoresHome", true).put("thirdPartyCodeExecuted", false).toString(2))
            } finally {
                withContext(Dispatchers.Main) { models.forEach { androidx.lifecycle.ViewModelStore().apply { put("owned", it); clear() } }; activity?.finish() }
                app.library.deleteSource(source.id)
                prefs.edit().clear().apply { saved.forEach { (key, value) -> when (value) { is String -> putString(key, value); is Int -> putInt(key, value); is Boolean -> putBoolean(key, value); is Long -> putLong(key, value); is Float -> putFloat(key, value) } } }.commit()
                assertTrue(scopePrefs.edit().apply {
                    if (previousScope == null) remove("origin") else putString("origin", previousScope)
                    if (previousEnabled == null) remove("enabled_origins") else putStringSet("enabled_origins", previousEnabled)
                }.commit())
            }
        }
    }
}
