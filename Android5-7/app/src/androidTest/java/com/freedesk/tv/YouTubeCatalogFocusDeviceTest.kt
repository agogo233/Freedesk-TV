package com.freedesk.tv

import android.content.Intent
import android.view.KeyEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.test.platform.app.InstrumentationRegistry
import com.freedesk.tv.youtube.YouTubeAccountStore
import com.freedesk.tv.youtube.YouTubeAccountHost
import com.freedesk.tv.youtube.YouTubeClient
import com.freedesk.tv.youtube.YouTubeItem
import com.freedesk.tv.youtube.YouTubeRouteState
import com.freedesk.tv.youtube.YouTubeSearchFilter
import com.freedesk.tv.youtube.YouTubeSettings
import com.freedesk.tv.youtube.youtubeAccountStorage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.UUID

class YouTubeCatalogFocusDeviceTest {
    @Test fun accountSwitchUiKeepsEachProfilesBrowsePageAndQueue() = runBlocking<Unit> {
        val inst = InstrumentationRegistry.getInstrumentation()
        val context = inst.targetContext
        val storeName = "owned-account-ui-${UUID.randomUUID()}"
        // A regular store starts with a default profile. Keep this fixture to the two owned slots.
        assertTrue(context.getSharedPreferences(storeName, 0).edit().putString("profiles", "[]").commit())
        val store = YouTubeAccountStore(context, storeName)
        val profiles = listOf(store.addAccount("自有甲档案"), store.addAccount("自有乙档案"))
        val first = YouTubeSettings(context, youtubeAccountStorage(profiles[0]))
        val second = YouTubeSettings(context, youtubeAccountStorage(profiles[1]))
        val routes = listOf(
            YouTubeRouteState(section = "搜索", query = "甲目录", items = listOf(YouTubeItem("UC" + "a".repeat(22), "自有甲目录卡片", kind = "channel"))),
            YouTubeRouteState(section = "搜索", query = "乙目录", items = listOf(YouTubeItem("UC" + "b".repeat(22), "自有乙目录卡片", kind = "channel")))
        )
        val videos = listOf(YouTubeItem("abcdefghijk", "甲队列"), YouTubeItem("ABCDEFGHIJK", "乙队列"))
        for ((index, saved) in listOf(first, second).withIndex()) {
            saved.enqueueRoute(routes[index])
            saved.enqueueQueue(listOf(videos[index]), true)
            saved.awaitSnapshots()
        }
        store.selectAccount(profiles[0])
        val generation = mutableIntStateOf(0)
        val activity = inst.startActivitySync(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity

        fun match(label: String, click: Boolean = false): Boolean {
            fun find(node: AccessibilityNodeInfo?): Boolean {
                if (node == null) return false
                try {
                    val labelMatches = label == node.text?.toString() || label == node.contentDescription?.toString()
                    if (labelMatches && node.isVisibleToUser) {
                        if (!click) return true
                        if (node.isClickable && node.isEnabled) return node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                        val parent = node.parent
                        if (parent != null) try {
                            if (parent.isClickable && parent.isEnabled) return parent.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                        } finally { parent.recycle() }
                    }
                    return (0 until node.childCount).any { find(node.getChild(it)) }
                } finally { node.recycle() }
            }
            if (android.os.Build.VERSION.SDK_INT >= 33) inst.uiAutomation.clearCache()
            return find(inst.uiAutomation.rootInActiveWindow)
        }
        suspend fun await(label: String, click: Boolean = false) {
            if (withTimeoutOrNull(10_000) { while (!match(label, click)) delay(60); true } != true) {
                error("Missing account UI label: $label")
            }
        }
        try {
            withContext(Dispatchers.Main) { activity.setContent {
                androidx.tv.material3.MaterialTheme {
                    key(generation.intValue) { YouTubeAccountHost(store) {} }
                }
            } }
            for (index in 0..1) {
                val currentCard = routes[index].items.single().title
                val otherCard = routes[1 - index].items.single().title
                await(currentCard)
                assertTrue(!match(otherCard))
                await("账号", click = true)
                await("管理与切换账号", click = true)
                await("切换此账号", click = true)
                val name = if (index == 0) "自有乙档案" else "自有甲档案"
                await("当前档案：$name")
                // The account page must not replace the saved catalogue when the debounce fires.
                delay(450)
                for ((slot, saved) in listOf(first, second).withIndex()) {
                    saved.awaitSnapshots()
                    assertEquals(routes[slot].items.map { it.id }, saved.route().items.map { it.id })
                    assertEquals(routes[slot].query, saved.route().query)
                    assertEquals(listOf(videos[slot].id), saved.queue().map { it.id })
                    assertTrue(saved.queueIsManual())
                }
                assertEquals(profiles[1 - index], store.activeAccountId())
                withContext(Dispatchers.Main) { generation.intValue++ }
            }
            await(routes[0].items.single().title)
            assertTrue(!match(routes[1].items.single().title))
        } finally {
            withContext(Dispatchers.Main) { activity.setContent {}; activity.finish() }
            for (profile in profiles) {
                val storage = youtubeAccountStorage(profile)
                YouTubeSettings.clearProfile(context, storage)
                context.deleteSharedPreferences(storage)
            }
            context.deleteSharedPreferences(storeName)
        }
    }

    @Test fun restoredHundredCardCatalogFindsDeepAnchorAndSavesNewRemoteFocus() = runBlocking<Unit> {
        val inst = InstrumentationRegistry.getInstrumentation()
        val context = inst.targetContext
        val storeName = "owned-catalog-focus-${UUID.randomUUID()}"
        val store = YouTubeAccountStore(context, storeName)
        val accountId = store.addAccount("本地焦点测试")
        store.selectAccount(accountId)
        val preferenceName = youtubeAccountStorage(accountId)
        val settings = YouTubeSettings(context, preferenceName)
        // Using channel cards without artwork or clicks prevents playback preparation and network requests.
        val cards = (0 until 100).map { index ->
            YouTubeItem("UC" + "a".repeat(19) + index.toString().padStart(3, '0'), "自有频道 $index", "", "", "", kind = "channel")
        }
        val deep = cards[84]
        val firstAnchor = deep.kind + deep.id
        settings.enqueueRoute(YouTubeRouteState(section = "搜索", searchFilter = YouTubeSearchFilter(type = "channel"),
            items = cards, anchor = firstAnchor))
        settings.awaitSnapshots()
        val generation = mutableIntStateOf(0)
        val activity = inst.startActivitySync(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity

        fun focusedTitle(expected: String? = null): String? {
            fun title(node: AccessibilityNodeInfo?, focusedAncestor: Boolean = false): String? {
                if (node == null) return null
                try {
                    if ((node.isFocused || focusedAncestor) && node.isVisibleToUser) {
                        for (label in listOfNotNull(node.text?.toString(), node.contentDescription?.toString())) {
                            val owned = if (expected != null) label.lineSequence().firstOrNull { it == expected }
                                else label.lineSequence().firstOrNull { it.startsWith("自有频道 ") }
                            if (owned != null) return owned
                        }
                    }
                    val cardFocused = focusedAncestor || node.isClickable && node.isFocused
                    for (index in 0 until node.childCount) title(node.getChild(index), cardFocused)?.let { return it }
                    return null
                } finally { node.recycle() }
            }
            if (android.os.Build.VERSION.SDK_INT >= 33) inst.uiAutomation.clearCache()
            return title(inst.uiAutomation.rootInActiveWindow)
        }
        suspend fun awaitFocus(expected: String, stage: String) {
            val observed = withTimeoutOrNull(10_000) {
                while (focusedTitle(expected) != expected) delay(50)
                true
            }
            if (observed != true) {
                val root = inst.uiAutomation.rootInActiveWindow
                val owned = root?.packageName?.toString() == context.packageName
                val visible = mutableSetOf<String>()
                fun inspect(node: AccessibilityNodeInfo?) {
                    if (node == null) return
                    try {
                        val label = node.text?.toString().orEmpty()
                        if (node.isVisibleToUser && (label.startsWith("自有频道 ") || label == "YouTube" || label == "搜索"))
                            visible += "$label:${node.isFocused}"
                        repeat(node.childCount) { inspect(node.getChild(it)) }
                    } finally { node.recycle() }
                }
                if (owned) inspect(root) else root?.recycle()
                error("$stage expected $expected, observed ${focusedTitle()}, stored items ${settings.route().items.size}, " +
                    "owns window=$owned, visible=${visible.take(25)}")
            }
        }
        try {
            assertEquals(100, settings.route().items.size)
            inst.setInTouchMode(false)
            withContext(Dispatchers.Main) { activity.setContent {
                androidx.tv.material3.MaterialTheme {
                    key(generation.intValue) { YouTubeClient(store, false, {}, {}) }
                }
            } }
            awaitFocus(deep.title, "Initial deep restore")
            inst.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_UP)
            val moved = withTimeout(6_000) {
                var focused = focusedTitle()
                while (focused == null || focused == deep.title) {
                    delay(50)
                    focused = focusedTitle()
                }
                cards.first { it.title == focused }
            }
            val secondAnchor = moved.kind + moved.id
            withTimeout(6_000) { while (settings.route().anchor != secondAnchor) delay(50) }
            assertTrue(secondAnchor != firstAnchor)
            assertEquals(cards.map { it.id }, settings.route().items.map { it.id })
            withContext(Dispatchers.Main) { generation.intValue++ }
            awaitFocus(moved.title, "Repeat deep restore")
            assertEquals(100, settings.route().items.size)
        } finally {
            withContext(Dispatchers.Main) { activity.setContent {}; activity.finish() }
            settings.awaitSnapshots()
            YouTubeSettings.clearProfile(context, preferenceName)
            context.deleteSharedPreferences(preferenceName)
            context.deleteSharedPreferences(storeName)
        }
    }
}
