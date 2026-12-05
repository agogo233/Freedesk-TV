package com.freedesk.tv

import android.content.Intent
import android.graphics.Rect
import android.os.SystemClock
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.toArgb
import androidx.lifecycle.ViewModelProvider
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

/** Real app composition and native remote/touch events; only an owned loopback catalogue is opened. */
class CatalogFocusDeviceTest {
    @Test fun detailsRestoreDeepPosterAndScrollInVodAndSearchAndPagingKeepsRemoteFocus() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val app = context.applicationContext as FreedeskApplication
        val prefs = context.getSharedPreferences("vod-page", 0)
        val savedPrefs = prefs.all.toMap()
        val repositoryPrefs = context.getSharedPreferences("repository-scope", 0)
        val savedRepositoryPrefs = repositoryPrefs.all.toMap()
        val server = ServerSocket(0, 20, InetAddress.getByName("127.0.0.1"))
        val worker = kotlin.concurrent.thread(isDaemon = true) {
            while (!server.isClosed) try { server.accept().use { socket ->
                socket.soTimeout = 5000
                val reader = socket.getInputStream().bufferedReader()
                val request = reader.readLine().split(' ')[1]
                while (!reader.readLine().isNullOrEmpty()) { }
                val params = URI(request).rawQuery.orEmpty().split('&').filter(String::isNotEmpty).associate {
                    URLDecoder.decode(it.substringBefore('='), "UTF-8") to URLDecoder.decode(it.substringAfter('=', ""), "UTF-8")
                }
                val page = params["pg"]?.toInt() ?: 1
                fun row(id: String) = JSONObject().put("vod_id", id).put("vod_name", "自有海报$id")
                    .put("vod_area", if (id.substringAfterLast('-').toInt() % 2 == 0) "自有东区" else "自有西区")
                val rows = JSONArray()
                if (params["ids"] != null) rows.put(row(params.getValue("ids")))
                else repeat(80) { rows.put(row("$page-" + it.toString().padStart(2, '0'))) }
                val result = JSONObject().put("page", page).put("pagecount", if (params["t"] == null) 1 else 3).put("list", rows)
                if (params["t"] == null && params["ids"] == null) result.put("class", JSONArray().put(JSONObject().put("type_id", "7").put("type_name", "自有分类")))
                val bytes = result.toString().toByteArray()
                socket.getOutputStream().apply { write("HTTP/1.1 200 OK\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n".toByteArray()); write(bytes); flush() }
            } } catch (_: Exception) { }
        }
        val source = Source("owned-catalog-focus-" + java.util.UUID.randomUUID(), "AAA自有网格返回", "http://127.0.0.1:${server.localPort}/api", 4)
        var activity: MainActivity? = null
        var model: AppModel? = null
        var phase = "启动"
        var removedId by mutableStateOf("")
        val keyTrace = JSONArray()
        fun text(node: AccessibilityNodeInfo?): String = if (node == null) "" else buildString {
            node.text?.let { append(it) }; repeat(node.childCount) { append(text(node.getChild(it))) }
        }
        fun focused(): String {
            instrumentation.uiAutomation.clearCache()
            fun walk(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
                if (node == null || node.isFocused) return node
                repeat(node.childCount) { walk(node.getChild(it))?.let { found -> return found } }
                return null
            }
            return text(walk(instrumentation.uiAutomation.rootInActiveWindow))
        }
        fun find(label: String): AccessibilityNodeInfo? {
            instrumentation.uiAutomation.clearCache()
            fun walk(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
                if (node == null) return null
                if (node.text?.toString() == label) return node
                repeat(node.childCount) { walk(node.getChild(it))?.let { value -> return value } }
                return null
            }
            return walk(instrumentation.uiAutomation.rootInActiveWindow)
        }
        val posterTitle = Regex("自有海报[0-9]+-[0-9]{2}")
        fun visiblePosterTitles(): Set<String> = buildSet {
            instrumentation.uiAutomation.clearCache()
            fun visit(node: AccessibilityNodeInfo?) {
                if (node == null) return
                val label = node.text?.toString()
                if (node.isVisibleToUser && label != null && posterTitle.matches(label)) add(label)
                repeat(node.childCount) { visit(node.getChild(it)) }
            }
            visit(instrumentation.uiAutomation.rootInActiveWindow)
        }
        suspend fun waitFor(check: () -> Boolean) = withTimeout(10_000) { while (!check()) delay(60) }
        suspend fun key(code: Int) {
            val before = focused()
            instrumentation.sendKeyDownUpSync(code); delay(120)
            keyTrace.put(JSONObject().put("key", code).put("before", before).put("after", focused()).put("windowFocused", activity?.hasWindowFocus()))
        }
        fun tap(label: String) {
            val bounds = Rect(); requireNotNull(find(label)).getBoundsInScreen(bounds)
            val down = SystemClock.uptimeMillis()
            for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
                val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, bounds.exactCenterX(), bounds.exactCenterY(), 0).apply { this.source = InputDevice.SOURCE_TOUCHSCREEN }
                try { assertTrue(instrumentation.uiAutomation.injectInputEvent(event, true)) } finally { event.recycle() }
            }
        }
        try {
            app.library.saveSources(listOf(source))
            activity = instrumentation.startActivitySync(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
            val current = activity!!
            model = ViewModelProvider(current)[AppModel::class.java]
            val currentModel = model!!
            waitFor { currentModel.state.value.sources.any { it.id == source.id } }
            withContext(Dispatchers.Main) { currentModel.selectRepository(source.origin); currentModel.page("影视"); currentModel.browse(source, "7") }
            waitFor { !currentModel.state.value.busy && !currentModel.state.value.catalogLoadingMore && currentModel.state.value.items.size >= 80 }
            for (surface in listOf("影视", "搜索")) {
                phase = "$surface:构建真实界面"
                val padding = (0 until 12).flatMap { group -> (0 until 4).map { number ->
                    Media("owned-padding-$group-$number", "owned-padding-$group", "$number", "填充海报$group-$number")
                } }
                val statuses = (0 until 12).map { group -> SearchSourceStatus("owned-padding-$group", "自有填充分组$group", "done", 4) } +
                    SearchSourceStatus(source.id, source.name, "done", 80)
                withContext(Dispatchers.Main) { current.setContent {
                    val state by currentModel.state.collectAsState()
                    // Search uses these owned result rows; aggregate search is deliberately not invoked against user sources.
                    val rows = (if (surface == "搜索") padding + state.items else state.items).filterNot { it.id == removedId }
                    FreedeskApp(state.copy(page = surface, sources = listOf(source), enabledRepositories = setOf(source.origin),
                        searchStatuses = if (surface == "搜索") statuses else emptyList(),
                        items = if (surface == "搜索") SearchResultCollector().append(rows) else rows), currentModel, null, {}, {}, {}, {}, 0)
                } }
                waitFor { current.hasWindowFocus() }
                instrumentation.waitForIdleSync()
                instrumentation.setInTouchMode(false)
                waitFor { find(if (surface == "搜索") "填充海报0-0" else "自有海报1-00") != null }
                phase = "$surface:进入网格"
                val sidebar = setOf("首页", "影视", "直播", "音乐", "搜索", "我的", "来源", "设置", "YouTube")
                repeat(20) {
                    val label = focused()
                    if (!label.startsWith("自有海报")) {
                        key(if (label in sidebar) KeyEvent.KEYCODE_DPAD_RIGHT else KeyEvent.KEYCODE_DPAD_DOWN)
                    }
                }
                assertTrue("Expected grid focus, got ${focused()}", focused().startsWith("自有海报"))
                // Follow the actual device grid dimensions, not a hard-coded number of columns/rows.
                for (step in 0 until 30) {
                    if (find("自有海报1-00") == null) break
                    key(if (surface == "搜索") KeyEvent.KEYCODE_DPAD_RIGHT else KeyEvent.KEYCODE_DPAD_DOWN)
                }
                val anchor = focused()
                assertTrue(anchor.startsWith("自有海报1-")); assertNotEquals("自有海报1-00", anchor)
                phase = "$surface:遥控打开详情"
                key(KeyEvent.KEYCODE_DPAD_CENTER)
                waitFor { currentModel.state.value.detail != null && find("返回列表") != null }
                key(KeyEvent.KEYCODE_BACK)
                phase = "$surface:恢复海报焦点"
                waitFor { currentModel.state.value.detail == null && focused() == anchor }
                assertNull("Returning must keep the scrolled grid, not its first row", find("自有海报1-00"))
                instrumentation.waitForIdleSync()
                requireNotNull(instrumentation.uiAutomation.takeScreenshot()).let { bitmap ->
                    try {
                        File(context.filesDir, "catalog-focus-${if (surface == "影视") "vod" else "search"}.png").outputStream()
                            .use { bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
                        if (surface == "影视") {
                            phase = "影视:焦点框四边可见"
                            val card = generateSequence(requireNotNull(find(anchor))) { it.parent }.first { it.isClickable }
                            val box = Rect().also(card::getBoundsInScreen)
                            val outlineColors = TvSeason.entries.map { it.palette.focus.toArgb() }.toSet()
                            val x = box.centerX()
                            val y = box.centerY()
                            assertTrue("Focused card has no top border: $box", (box.top until box.top + 8).any { bitmap.getPixel(x, it) in outlineColors })
                            assertTrue("Focused card has no bottom border: $box", (box.bottom - 8 until box.bottom).any { bitmap.getPixel(x, it) in outlineColors })
                            assertTrue("Focused card has no left border: $box", (box.left until box.left + 8).any { bitmap.getPixel(it, y) in outlineColors })
                            assertTrue("Focused card has no right border: $box", (box.right - 8 until box.right).any { bitmap.getPixel(it, y) in outlineColors })
                        }
                    } finally { bitmap.recycle() }
                }
                phase = "$surface:触摸打开返回"
                tap(anchor)
                waitFor { currentModel.state.value.detail != null && find("返回列表") != null }
                tap("返回列表")
                waitFor { currentModel.state.value.detail == null && find(anchor) != null }
                instrumentation.setInTouchMode(false)
                waitFor { focused() == anchor }
                if (surface == "影视") {
                    phase = "影视:原海报消失时恢复邻项"
                    key(KeyEvent.KEYCODE_DPAD_CENTER)
                    waitFor { currentModel.state.value.detail != null }
                    val original = currentModel.state.value.items
                    val index = original.indexOfFirst { it.title == anchor }
                    val deleted = original[index].id
                    val remaining = original.filterNot { it.id == deleted }
                    val neighbor = remaining[index.coerceAtMost(remaining.lastIndex)].title
                    withContext(Dispatchers.Main) { removedId = deleted }
                    key(KeyEvent.KEYCODE_BACK)
                    waitFor { currentModel.state.value.detail == null && focused() == neighbor }
                    phase = "影视:滚动追加分页"
                    val retainedIds = currentModel.state.value.items.map { it.id }.toSet()
                    repeat(80) { if (currentModel.state.value.pageNumber < 3) key(KeyEvent.KEYCODE_DPAD_DOWN) }
                    waitFor { !currentModel.state.value.catalogLoadingMore && currentModel.state.value.pageNumber == 3 }
                    assertEquals(240, currentModel.state.value.items.size)
                    assertTrue(currentModel.state.value.items.map { it.id }.containsAll(retainedIds))
                    assertTrue("Append must keep focus on a video", focused().startsWith("自有海报"))
                    withContext(Dispatchers.Main) { removedId = ""; currentModel.browse(source, "7") }
                    waitFor { !currentModel.state.value.busy && !currentModel.state.value.catalogLoadingMore && currentModel.state.value.items.isNotEmpty() }
                    phase = "影视:筛选后的索引和返回焦点"
                    tap("筛选"); waitFor { find("自有东区") != null }
                    tap("自有东区"); tap("应用")
                    waitFor {
                        val titles = visiblePosterTitles()
                        titles.isNotEmpty() && currentModel.state.value.items.none { it.title in titles && it.vodArea == "自有西区" }
                    }
                    val fullList = currentModel.state.value.items
                    val filtered = fullList.filter { it.vodArea == "自有东区" }
                    val visible = visiblePosterTitles()
                    val (filteredIndex, target) = filtered.withIndex().first { (index, media) ->
                        media.title in visible && fullList[index].id != media.id
                    }
                    phase = "影视:筛选后打开详情"
                    tap(target.title)
                    waitFor { currentModel.state.value.detail?.id == target.id && find("返回列表") != null }
                    assertEquals(filteredIndex, currentModel.state.value.catalogAnchorIndex)
                    phase = "影视:恢复筛选后的遥控焦点"
                    tap("返回列表"); waitFor { currentModel.state.value.detail == null && find(target.title) != null }
                    instrumentation.setInTouchMode(false)
                    waitFor { focused() == target.title }
                    phase = "影视:清除地区筛选"
                    tap("清除筛选")
                    waitFor {
                        val titles = visiblePosterTitles()
                        currentModel.state.value.items.any { it.title in titles && it.vodArea == "自有西区" }
                    }
                    // The following search scenario starts without a saved directory anchor.
                    withContext(Dispatchers.Main) { currentModel.browse(source, "7") }
                    waitFor { !currentModel.state.value.busy && !currentModel.state.value.catalogLoadingMore &&
                        currentModel.state.value.items.isNotEmpty() && currentModel.state.value.catalogAnchor.isBlank() }
                }
            }
            File(context.filesDir, "catalog-focus.json").writeText(JSONObject().put("status", "passed").put("vodGridAndGroupedSearchRows", true)
                .put("remoteDeepPosterReturn", true).put("scrollRestored", true).put("touchReturnThenKeyboard", true)
                .put("posterFocusBorderVisibleOnAllSides", true)
                .put("missingPosterFallsBackToNeighbor", true).put("scrollAppendRetainsVideoFocus", true)
                .put("filteredIndexAndFocusRestored", true).put("thirdPartyCodeExecuted", false).toString(2))
        } catch (failure: Throwable) {
            instrumentation.uiAutomation.takeScreenshot()?.let { bitmap ->
                File(context.filesDir, "catalog-focus-failure.png").outputStream().use { bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }; bitmap.recycle()
            }
            File(context.filesDir, "catalog-focus-failure.json").writeText(JSONObject().put("stage", phase).put("focused", focused())
                .put("tree", text(instrumentation.uiAutomation.rootInActiveWindow)).put("keys", keyTrace).put("error", failure.toString()).toString(2))
            throw failure
        } finally {
            withContext(Dispatchers.Main) { model?.cancel(); activity?.finish() }
            app.library.deleteSource(source.id)
            prefs.edit().clear().apply { savedPrefs.forEach { (key, value) -> when (value) {
                is String -> putString(key, value); is Int -> putInt(key, value); is Boolean -> putBoolean(key, value); is Long -> putLong(key, value); is Float -> putFloat(key, value)
            } } }.commit()
            repositoryPrefs.edit().clear().apply { savedRepositoryPrefs.forEach { (key, value) -> when (value) {
                is String -> putString(key, value)
                is Set<*> -> putStringSet(key, value.filterIsInstance<String>().toSet())
            } } }.commit()
            server.close(); worker.join(1000)
        }
    }
}
