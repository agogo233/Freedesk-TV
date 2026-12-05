package com.freedesk.tv

import android.content.res.Configuration
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import com.freedesk.tv.youtube.YouTubeAccountStore
import com.freedesk.tv.youtube.YouTubeClient
import com.freedesk.tv.youtube.YouTubeItem
import com.freedesk.tv.youtube.YouTubeRouteState
import com.freedesk.tv.youtube.YouTubeSettings
import com.freedesk.tv.youtube.youtubeAccountStorage
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.util.UUID

class YouTubeCinematicLayoutDeviceTest {
    @get:Rule val rule = createAndroidComposeRule<MainActivity>()

    @Test fun returningFromChannelRestoresDeepSubscriptionCardWithoutReloading() {
        val activity = rule.activity
        val storeName = "owned-channel-back-${UUID.randomUUID()}"
        val store = YouTubeAccountStore(activity, storeName)
        val account = store.addAccount("目录返回样本")
        val storage = youtubeAccountStorage(account)
        val settings = YouTubeSettings(activity, storage)
        val cards = List(86) { i ->
            YouTubeItem("UC" + i.toString().padStart(22, '0'), "本地频道 ${i + 1}", kind = "channel")
        }
        val target = cards[71]
        val parentKey = target.kind + target.id
        store.selectAccount(account)
        settings.saveAutoLoad(false)
        settings.enqueueRoute(YouTubeRouteState(section = "订阅", subscriptionChannels = true,
            items = cards, anchor = parentKey))
        runBlocking { settings.awaitSnapshots() }
        val targetCard = hasText(target.title) and hasClickAction()
        val subscriptions = rule.onNode(hasText("订阅") and hasClickAction())
        fun awaitFocusedCard() {
            rule.waitUntil(8_000) {
                rule.onAllNodes(targetCard and androidx.compose.ui.test.isFocused()).fetchSemanticsNodes().isNotEmpty()
            }
        }
        try {
            InstrumentationRegistry.getInstrumentation().setInTouchMode(false)
            rule.runOnUiThread {
                activity.setContent { TvDisplayTheme(TvDisplaySettings(reduceMotion = true)) {
                    YouTubeClient(store, false, {}, { error("频道返回意外退出模块") })
                } }
            }
            awaitFocusedCard()
            rule.onNode(targetCard).performKeyInput { pressKey(Key.DirectionCenter) }
            rule.waitUntil(8_000) {
                rule.onAllNodes(hasText("${target.title} · 视频")).fetchSemanticsNodes().isNotEmpty()
            }
            subscriptions.assertIsSelected()
            rule.runOnUiThread { activity.onBackPressedDispatcher.onBackPressed() }
            // The profile is signed out, so reloading subscriptions would discard the entire sample.
            awaitFocusedCard()
            rule.onNodeWithText("86个频道").assertIsDisplayed()
            rule.onNode(targetCard).assertIsDisplayed()
            subscriptions.assertIsSelected()
        } finally {
            rule.runOnUiThread { activity.setContent {} }
            rule.waitForIdle()
            runBlocking { settings.awaitSnapshots() }
            YouTubeSettings.clearProfile(activity, storage)
            activity.deleteSharedPreferences(storage)
            activity.deleteSharedPreferences(storeName)
        }
    }

    @Test fun compactTvShowsFourCardsAndBackKeepsExitReachableAtDoubleText() {
        val activity = rule.activity
        val storeName = "owned-cinematic-${UUID.randomUUID()}"
        val store = YouTubeAccountStore(activity, storeName)
        val account = store.addAccount("本地界面样本")
        val storage = youtubeAccountStorage(account)
        val settings = YouTubeSettings(activity, storage)
        val cards = List(12) { index ->
            YouTubeItem("UC" + "a".repeat(20) + index.toString().padStart(2, '0'),
                "纪录片频道 ${index + 1} · " + "从山间小径到海岸线的漫长旅行".repeat(3), kind = "channel")
        }
        val scale = mutableIntStateOf(100)
        var exited = false
        store.selectAccount(account)
        settings.saveAutoLoad(false)
        settings.enqueueRoute(YouTubeRouteState(items = cards))
        runBlocking { settings.awaitSnapshots() }
        val config = Configuration(activity.resources.configuration).apply {
            screenWidthDp = 1280
            screenHeightDp = 720
            uiMode = (uiMode and Configuration.UI_MODE_TYPE_MASK.inv()) or Configuration.UI_MODE_TYPE_TELEVISION
        }
        fun card(index: Int) = rule.onNode(hasText(cards[index].title) and hasClickAction())
        fun assertExitLabelFits(maxLines: Int) {
            val layouts = mutableListOf<TextLayoutResult>()
            rule.onNodeWithText("返回 Freedesk", useUnmergedTree = true)
                .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { assertTrue(it(layouts)) }
            val layout = layouts.single()
            assertTrue("Full exit label must be visible", !layout.hasVisualOverflow && layout.lineCount <= maxLines &&
                (0 until layout.lineCount).none(layout::isLineEllipsized))
        }
        fun screenshot(filename: String) {
            val screenshot = rule.onRoot().captureToImage().asAndroidBitmap()
            File(activity.filesDir, filename).outputStream().use { screenshot.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
        }
        try {
            InstrumentationRegistry.getInstrumentation().setInTouchMode(false)
            rule.runOnUiThread {
                activity.setContent {
                    BoxWithConstraints(Modifier.fillMaxSize()) {
                        val density = minOf(constraints.maxWidth / 1280f, constraints.maxHeight / 720f)
                        CompositionLocalProvider(LocalConfiguration provides config, LocalDensity provides Density(density, 1f)) {
                            Box(Modifier.size(1280.dp, 720.dp)) {
                                TvDisplayTheme(TvDisplaySettings(textScale = scale.intValue, safeInset = 48, reduceMotion = true)) {
                                    YouTubeClient(store, false, {}, { exited = true })
                                }
                            }
                        }
                    }
                }
            }
            rule.waitUntil(8_000) { rule.onAllNodes(hasText(cards.first().title) and hasClickAction()).fetchSemanticsNodes().isNotEmpty() }
            assertTrue("Restoring a populated catalog leaves the card viewport free of the startup notice",
                rule.onAllNodesWithText("已恢复页面，刷新以获取最新内容").fetchSemanticsNodes().isEmpty())
            card(0).performSemanticsAction(SemanticsActions.RequestFocus) { assertTrue(it()) }
            screenshot("youtube-cinematic-1280.png")
            val first = (0..3).map { card(it).assertIsDisplayed().getUnclippedBoundsInRoot() }
            assertEquals("Four cards across with 48dp compensation", 1, first.map { it.top }.distinct().size)
            val second = (4..7).map { card(it).assertIsDisplayed().getUnclippedBoundsInRoot() }
            assertEquals(first.map { it.left }, second.map { it.left })
            val footer = rule.onNodeWithText("12项").assertIsDisplayed().getUnclippedBoundsInRoot()
            assertTrue("Keep the second row fully visible above the footer", second.all { it.bottom < footer.top })
            assertExitLabelFits(1)
            for (index in 0..2) {
                card(index).assertIsFocused().performKeyInput { pressKey(Key.DirectionRight) }
                card(index + 1).assertIsFocused()
            }
            val exit = rule.onNodeWithText("返回 Freedesk")
            rule.runOnUiThread { scale.intValue = 200 }
            exit.assertIsDisplayed()
            assertExitLabelFits(2)
            rule.runOnUiThread { activity.onBackPressedDispatcher.onBackPressed() }
            exit.assertIsFocused()
            rule.runOnUiThread { activity.onBackPressedDispatcher.onBackPressed(); assertTrue(!exited) }
            screenshot("youtube-cinematic-200.png")
            exit.performKeyInput { pressKey(Key.DirectionCenter) }
            rule.waitUntil(8_000) { rule.runOnIdle { exited } }
        } finally {
            rule.runOnUiThread { activity.setContent {} }
            rule.waitForIdle()
            runBlocking { settings.awaitSnapshots() }
            YouTubeSettings.clearProfile(activity, storage)
            activity.deleteSharedPreferences(storage)
            activity.deleteSharedPreferences(storeName)
        }
    }
}
