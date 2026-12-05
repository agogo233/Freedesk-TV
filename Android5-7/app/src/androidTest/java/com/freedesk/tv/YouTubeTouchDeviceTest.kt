package com.freedesk.tv

import android.content.Intent
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.focus.FocusRequester
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import com.freedesk.tv.youtube.YouTubeCatalog
import com.freedesk.tv.youtube.YouTubeCatalogMemoryState
import com.freedesk.tv.youtube.YouTubeItem
import com.freedesk.tv.youtube.YouTubePage
import com.freedesk.tv.youtube.YouTubeScreen
import com.freedesk.tv.youtube.YouTubeSettings
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.Dispatchers
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.math.abs

class YouTubeTouchDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext

    private class OfflineCatalog : YouTubeCatalog {
        val items = (1..80).map { index ->
            YouTubeItem("touch${index.toString().padStart(7, '0')}", "触摸测试视频 $index", "测试频道")
        }
        var requestCount = 0

        override suspend fun page(apiKey: String, section: String, query: String, token: String, owner: String): YouTubePage {
            requestCount++
            return YouTubePage(items, "")
        }
    }

    private fun nodes(): List<AccessibilityNodeInfo> {
        if (android.os.Build.VERSION.SDK_INT >= 33) instrumentation.uiAutomation.clearCache()
        val result = mutableListOf<AccessibilityNodeInfo>()
        fun visit(node: AccessibilityNodeInfo?) {
            if (node == null) return
            result += node
            repeat(node.childCount) { visit(node.getChild(it)) }
        }
        visit(instrumentation.uiAutomation.rootInActiveWindow?.apply { refresh() })
        return result
    }

    private suspend fun waitFor(description: String, predicate: () -> Boolean) {
        withTimeoutOrNull(10000) { while (!predicate()) delay(80); true }
            ?: error("Timed out waiting for $description; visible text=" + nodes()
                .filter { it.isVisibleToUser && it.text != null }
                .joinToString(" | ") { it.text.toString() }.take(1800))
    }

    private fun inject(action: Int, downTime: Long, x: Float, y: Float) {
        val eventTime = SystemClock.uptimeMillis()
        val event = MotionEvent.obtain(downTime, eventTime, action, x, y, 0).apply {
            source = InputDevice.SOURCE_TOUCHSCREEN
        }
        try {
            check(instrumentation.uiAutomation.injectInputEvent(event, true)) { "Touch injection failed for action $action" }
        } finally {
            event.recycle()
        }
    }

    private suspend fun tap(label: String) {
        waitFor("visible touch target $label") { nodes().any { it.isVisibleToUser && it.text?.toString() == label } }
        val target = nodes().first { it.isVisibleToUser && it.text?.toString() == label }
        val bounds = android.graphics.Rect().also(target::getBoundsInScreen)
        require(!bounds.isEmpty) { "Touch target $label has empty bounds" }
        val down = SystemClock.uptimeMillis()
        inject(MotionEvent.ACTION_DOWN, down, bounds.exactCenterX(), bounds.exactCenterY())
        delay(70)
        inject(MotionEvent.ACTION_UP, down, bounds.exactCenterX(), bounds.exactCenterY())
    }

    private suspend fun swipeCatalogUp() {
        val list = nodes().firstOrNull { it.isVisibleToUser && it.isScrollable }
            ?: error("Scrollable YouTube catalog is missing")
        val bounds = android.graphics.Rect().also(list::getBoundsInScreen)
        check(bounds.height() > 100) { "Catalog touch area is too short: $bounds" }
        val x = bounds.exactCenterX()
        // Keep the gesture away from Android's bottom-edge system navigation region.
        val startY = bounds.top + bounds.height() * 0.72f
        val endY = bounds.top + bounds.height() * 0.32f
        val down = SystemClock.uptimeMillis()
        inject(MotionEvent.ACTION_DOWN, down, x, startY)
        for (step in 1..10) {
            delay(24)
            val y = startY + (endY - startY) * step / 10f
            inject(MotionEvent.ACTION_MOVE, down, x, y)
        }
        inject(MotionEvent.ACTION_UP, down, x, endY)
        delay(180)
    }

    @Test fun tabletTouchCanBrowseScrollOpenDetailsAndReturnOffline() = runBlocking<Unit> {
        instrumentation.setInTouchMode(true)
        val settings = YouTubeSettings(context.applicationContext, "youtube-touch-device-test")
        settings.clearApiKey()
        settings.saveApiKey("AIzaSyOfflineTouchFixture_0123456789")
        val catalog = OfflineCatalog()
        val memory = YouTubeCatalogMemoryState()
        val activity = instrumentation.startActivitySync(
            Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        ) as MainActivity
        val model = ViewModelProvider(activity)[AppModel::class.java]

        try {
            withContext(Dispatchers.Main) {
                model.page("首页")
                activity.setContent {
                    val state by model.state.collectAsState()
                    FreedeskApp(state.copy(page = state.page, sources = emptyList(), items = emptyList(), selectedSource = ""),
                        model, null, {}, {}, {}, {}, 0)
                }
            }
            waitFor("host sidebar") { nodes().any { it.isVisibleToUser && it.text?.toString() == "YouTube" } }
            tap("YouTube")
            waitFor("touch navigation into YouTube") {
                model.state.value.page == "YouTube" && nodes().any { it.text?.toString() == "公开热门" }
            }

            withContext(Dispatchers.Main) {
                activity.setContent {
                    androidx.tv.material3.MaterialTheme {
                        YouTubeScreen(FocusRequester(), memory, {}, catalog, settings)
                    }
                }
            }
            tap("公开热门")
            waitFor("80 offline results") { nodes().any { it.text?.toString() == "YouTube · 80 项已加载" } }

            val firstRow = catalog.items.take(2).map { item ->
                waitFor("first-row card ${item.title}") { nodes().any { it.isVisibleToUser && it.text?.toString() == item.title } }
                android.graphics.Rect().also { bounds ->
                    nodes().first { it.isVisibleToUser && it.text?.toString() == item.title }.getBoundsInScreen(bounds)
                }
            }
            assertTrue("TV grid should place two cards in one row", abs(firstRow[0].centerY() - firstRow[1].centerY()) < 96)
            assertTrue("second card should be horizontally adjacent", firstRow[0].left < firstRow[1].left)
            val gridScreenshot = instrumentation.uiAutomation.takeScreenshot()
            File(context.filesDir, "youtube-grid-1.0.35.png").outputStream().use {
                gridScreenshot.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)
            }
            gridScreenshot.recycle()

            val last = catalog.items.last()
            for (attempt in 0 until 30) {
                if (nodes().any { it.isVisibleToUser && it.text?.toString() == last.title }) break
                swipeCatalogUp()
            }
            waitFor("last result after touchscreen scrolling") {
                nodes().any { it.isVisibleToUser && it.text?.toString() == last.title }
            }
            tap(last.title)
            waitFor("video detail opened by touch") {
                nodes().any { it.text?.toString() == last.title } && nodes().any { it.text?.toString() == "使用官方播放器" }
            }
            tap("返回结果")
            waitFor("catalog returned by touch") {
                nodes().any { it.isVisibleToUser && it.text?.toString() == last.title } && nodes().none { it.text?.toString() == "使用官方播放器" }
            }

            assertEquals(1, catalog.requestCount)
            File(context.filesDir, "youtube-touch-1.0.35.json").writeText(JSONObject()
                .put("catalogItems", catalog.items.size)
                .put("touchModeEnabled", true)
                .put("adaptiveGridVisible", true)
                .put("sidebarOpenedYouTubeByTouch", true)
                .put("categoryOpenedByTouch", true)
                .put("lastResultReachedBySwipe", true)
                .put("detailOpenedAndReturnedByTouch", true)
                .put("networkAccess", false)
                .toString(2))
        } finally {
            withContext(Dispatchers.Main) { activity.finish() }
            instrumentation.setInTouchMode(false)
            settings.clearApiKey()
            settings.clearHistory()
        }
    }
}
