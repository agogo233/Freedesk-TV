package com.freedesk.tv

import android.content.Intent
import android.os.Bundle
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.compose.ui.focus.FocusRequester
import androidx.test.platform.app.InstrumentationRegistry
import com.freedesk.tv.youtube.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList

class YouTubeScreenRetryDeviceTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val context = inst.targetContext

    private data class Request(val section: String, val query: String, val token: String, val owner: String)

    private class ControlledCatalog : YouTubeCatalog {
        val requests = CopyOnWriteArrayList<Request>()
        val firstRequestStarted = CompletableDeferred<Unit>()
        val firstRequestResult = CompletableDeferred<YouTubePage>()

        override suspend fun page(apiKey: String, section: String, query: String, token: String, owner: String): YouTubePage {
            requests += Request(section, query, token, owner)
            if (requests.size == 1) {
                firstRequestStarted.complete(Unit)
                return firstRequestResult.await()
            }
            if (requests.size in setOf(3, 4)) throw IOException("offline fixture")
            return YouTubePage(listOf(YouTubeItem("UCabcdefghijklmnopqrstuv", "离线重试成功", kind = "channel")), "")
        }
    }

    private class LongCatalog : YouTubeCatalog {
        val items = (1..80).map { index ->
            YouTubeItem("v${index.toString().padStart(10, '0')}", "离线测试视频 $index", channel = "测试频道")
        }
        override suspend fun page(apiKey: String, section: String, query: String, token: String, owner: String) =
            YouTubePage(items, "")
    }

    private fun nodes(): List<AccessibilityNodeInfo> {
        if (android.os.Build.VERSION.SDK_INT >= 33) inst.uiAutomation.clearCache()
        val result = mutableListOf<AccessibilityNodeInfo>()
        fun visit(node: AccessibilityNodeInfo?) {
            if (node == null) return
            result += node
            repeat(node.childCount) { visit(node.getChild(it)) }
        }
        visit(inst.uiAutomation.rootInActiveWindow?.apply { refresh() })
        return result
    }

    private suspend fun waitFor(label: String, check: () -> Boolean) {
        withTimeoutOrNull(10000) { while (!check()) delay(80); true }
            ?: error("Timed out waiting for $label; focused=" + nodes().filter { it.isFocused }
                .joinToString { "${it.text}/${it.contentDescription}/focusable=${it.isFocusable}" })
    }

    private suspend fun click(label: String) {
        waitFor(label) { nodes().any { it.isVisibleToUser && it.text?.toString() == label } }
        var target: AccessibilityNodeInfo? = nodes().first { it.isVisibleToUser && it.text?.toString() == label }
        while (target != null && !target.isClickable) target = target.parent
        check(target?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true) { "Cannot click $label" }
    }

    private suspend fun scrollUntilVisible(label: String) {
        repeat(30) {
            if (nodes().any { it.isVisibleToUser && it.text?.toString() == label }) return
            val list = nodes().firstOrNull { it.isVisibleToUser && it.isScrollable }
                ?: error("Scrollable YouTube result list is missing")
            check(list.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)) { "Cannot scroll YouTube results forward" }
            delay(100)
        }
        error("Last catalog item did not become visible: $label")
    }

    private suspend fun focusItem(label: String) {
        var target: AccessibilityNodeInfo? = nodes().firstOrNull { it.isVisibleToUser && it.text?.toString() == label }
        while (target != null && !target.isFocusable) target = target.parent
        check(target?.performAction(AccessibilityNodeInfo.ACTION_FOCUS) == true) { "Cannot focus catalog item $label" }
    }

    private fun setSearchQuery(value: String) {
        val field = nodes().firstOrNull { it.isEditable } ?: error("YouTube search input is missing")
        val args = Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, value) }
        check(field.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) { "Cannot set search text" }
    }

    @Test fun failedSearchRetriesTheExactSubmittedQueryWithoutNetworkOrUserSettings() = runBlocking<Unit> {
        val settings = YouTubeSettings(context.applicationContext, "youtube-retry-device-test")
        settings.clearApiKey()
        settings.saveApiKey("AIzaSyOfflineRetryFixture_0123456789")
        val catalog = ControlledCatalog()
        val memory = YouTubeCatalogMemoryState()
        val activity = inst.startActivitySync(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
        try {
            withContext(Dispatchers.Main) {
                activity.setContent {
                    androidx.tv.material3.MaterialTheme {
                        YouTubeScreen(FocusRequester(), memory, {}, catalog, settings)
                    }
                }
            }
            waitFor("YouTube screen") { nodes().any { it.text?.toString() == "公开热门" } }
            setSearchQuery("deep space")
            click("搜索")
            withTimeout(5000) { catalog.firstRequestStarted.await() }
            setSearchQuery("edited after submit")
            catalog.firstRequestResult.completeExceptionally(IOException("offline fixture"))
            click("重试上次请求")
            waitFor("offline retry result") { nodes().any { it.text?.toString() == "离线重试成功" } }

            assertEquals(2, catalog.requests.size)
            assertEquals(Request("search", "deep space", "", ""), catalog.requests[0])
            assertEquals(catalog.requests[0], catalog.requests[1])
            assertTrue(nodes().any { it.text?.toString() == "deep space" })
            assertFalse(nodes().any { it.text?.toString() == "重试上次请求" })

            click("离线重试成功")
            waitFor("nested channel failure") {
                nodes().any { it.text?.toString() == "本机栏目：频道内容" } && nodes().any { it.text?.toString() == "重试上次请求" }
            }
            click("返回上一层")
            waitFor("parent navigation clears retry") {
                nodes().any { it.text?.toString() == "本机栏目：搜索结果" } && nodes().none { it.text?.toString() == "重试上次请求" }
            }

            click("离线重试成功")
            waitFor("second nested failure retry action") { nodes().any { it.text?.toString() == "重试上次请求" } }
            click("本机记录")
            waitFor("local history") { nodes().any { it.text?.toString() == "仅本机记录，不同步 YouTube 账号" } }
            assertFalse(nodes().any { it.text?.toString() == "重试上次请求" })
        } finally {
            withContext(Dispatchers.Main) { activity.finish() }
            settings.clearApiKey()
            settings.clearHistory()
        }
    }

    @Test fun longOfflineCatalogScrollsAndRestoresFocusByStableItemId() = runBlocking<Unit> {
        val settings = YouTubeSettings(context.applicationContext, "youtube-long-list-device-test")
        settings.clearApiKey()
        settings.saveApiKey("AIzaSyOfflineListFixture_0123456789")
        val catalog = LongCatalog()
        val memory = YouTubeCatalogMemoryState()
        val activity = inst.startActivitySync(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
        inst.setInTouchMode(false)
        try {
            withContext(Dispatchers.Main) {
                activity.setContent {
                    androidx.tv.material3.MaterialTheme {
                        YouTubeScreen(FocusRequester(), memory, {}, catalog, settings)
                    }
                }
            }
            waitFor("YouTube screen") { nodes().any { it.text?.toString() == "公开热门" } }
            click("公开热门")
            waitFor("offline 80-item directory") { nodes().any { it.text?.toString() == "YouTube · 80 项已加载" } }

            val first = catalog.items.first()
            val adjacent = catalog.items[1]
            val last = catalog.items.last()
            focusItem(first.title)
            waitFor("first grid card receives focus") { memory.focusedItemKey == "video:${first.id}" }
            inst.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_DPAD_RIGHT)
            val adjacentFocused = withTimeoutOrNull(5000) {
                while (memory.focusedItemKey != "video:${adjacent.id}") delay(80)
                true
            } == true
            check(adjacentFocused) {
                "DPAD_RIGHT did not move grid focus; remembered=${memory.focusedItemKey}; first=${first.title}; adjacent=${adjacent.title}; visible=" +
                    nodes().filter { it.isVisibleToUser && it.text != null }.joinToString(" | ") { "${it.text}${if (it.isFocused) "*" else ""}" }.take(1200)
            }
            val lastLabel = last.title
            scrollUntilVisible(lastLabel)
            focusItem(lastLabel)
            waitFor("focus state stored") { memory.focusedItemKey == "video:${last.id}" }

            withContext(Dispatchers.Main) { memory.restoreFocusKey = "video:${first.id}" }
            waitFor("first item focus restored") {
                memory.focusedItemKey == "video:${first.id}" && nodes().any { it.isVisibleToUser && it.text?.toString() == first.title }
            }
            withContext(Dispatchers.Main) { memory.restoreFocusKey = "video:${last.id}" }
            waitFor("last item focus restored") {
                memory.focusedItemKey == "video:${last.id}" && nodes().any { it.isVisibleToUser && it.text?.toString() == lastLabel }
            }

            File(context.filesDir, "youtube-long-list-1.0.35.json").writeText(JSONObject()
                .put("catalogItems", catalog.items.size)
                .put("horizontalDpadMovesToAdjacentCard", true)
                .put("lastItemReachedByAccessibilityScroll", true)
                .put("firstAndLastFocusRestoredByStableId", true)
                .put("externalNetworkAccess", false).toString(2))
        } finally {
            withContext(Dispatchers.Main) { activity.finish() }
            settings.clearApiKey()
            settings.clearHistory()
        }
    }
}
