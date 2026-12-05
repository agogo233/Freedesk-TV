package com.freedesk.tv

import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.net.Uri
import android.view.KeyEvent
import androidx.activity.compose.setContent
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.Density
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import kotlin.math.abs
import kotlin.math.roundToInt
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class LibrarySeasonalDeviceTest {
    @get:Rule val rule = createAndroidComposeRule<MainActivity>()

    @Test fun continueWatchingKeepsArtworkProgressFiltersAndDeepRemoteFocus() {
        val activity = rule.activity
        assertEquals("com.freedesk.tv.performance748", activity.packageName)
        val remote = InstrumentationRegistry.getInstrumentation()
        val artwork = listOf("film", "music", "live").map { name ->
            File(activity.cacheDir, "library-$name.jpg").also { file ->
                remote.context.assets.open("library-artwork/$name.jpg").use { input ->
                    file.outputStream().use { input.copyTo(it) }
                }
            }
        }
        fun media(id: String, title: String, domain: String = "vod", image: Int = 0) =
            Media("library-$id", "local", id, title, poster = Uri.fromFile(artwork[image]).toString(), domain = domain,
                lines = listOf(PlayLine("本地", listOf(Episode("第八集", "content://owned/library/$id")))))
        val film = media("film", "雾中灯塔")
        val album = media("album", "松林回声", "music", 1)
        val live = media("live", "江岸直播", "live", 2)
        val last = media("oldest", "00 山谷来信")
        val complete = media("completed", "01 已看完的渡船")
        val favorite = media("favorite", "独立收藏 · 海港")
        val titles = listOf(film, album, live) + (1..42).map {
            media("archive-$it", "山野纪录 " + it.toString().padStart(2, '0'))
        } + last
        val rows = titles.mapIndexed { i, item ->
            History(item, "第八集", 93_000 + i.toLong() * 1000, 360_000, 500L - i)
        } + History(complete, "第八集", 359_000, 360_000, 1)
        val model = rule.runOnIdle { ViewModelProvider(activity)[AppModel::class.java] }
        rule.runOnUiThread {
            model.page("我的")
            activity.setContent {
                val state by model.state.collectAsState()
                val config = Configuration(LocalConfiguration.current).apply {
                    screenWidthDp = 1280
                    screenHeightDp = 720
                    uiMode = (uiMode and Configuration.UI_MODE_TYPE_MASK.inv()) or Configuration.UI_MODE_TYPE_TELEVISION
                }
                val density = activity.resources.displayMetrics.widthPixels / 1280f
                CompositionLocalProvider(LocalConfiguration provides config, LocalDensity provides Density(density, 1f)) {
                    FreedeskApp(state.copy(history = rows, favorites = listOf(favorite)), model, null, {}, {}, {}, {}, 0)
                }
            }
        }
        remote.setInTouchMode(false)
        fun card(item: Media) = rule.onNode(hasContentDescription(item.title + " · ", substring = true) and hasClickAction())
        fun tag(item: Media) = rule.onNodeWithTag("library-artwork:${item.id}", useUnmergedTree = true)
        fun grid() = rule.onNode(SemanticsMatcher.keyIsDefined(SemanticsActions.ScrollToIndex) and
            SemanticsMatcher.keyIsDefined(SemanticsProperties.VerticalScrollAxisRange) and
            hasAnyDescendant(hasText("管理此项") or hasText("选择") or hasText("已选")))
        fun click(label: String) = rule.onNodeWithText(label).assertIsDisplayed().performClick()
        fun domain(label: String) = rule.onNode(hasText(label) and hasAnySibling(hasText("全部")))
        fun actualRatio(item: Media, expected: Float) {
            val node = tag(item).assertIsDisplayed().fetchSemanticsNode()
            assertTrue("Zero-size artwork for ${item.id}", node.size.width > 0 && node.size.height > 0)
            assertEquals(item.title, expected, node.size.width.toFloat() / node.size.height, .012f)
        }

        rule.onNodeWithText("继续观看").assertIsDisplayed()
        actualRatio(film, 2f / 3)
        actualRatio(album, 1f)
        actualRatio(live, 16f / 9)
        rule.onNodeWithContentDescription("雾中灯塔 · 第八集 · 01:33").assertIsDisplayed()
        val firstCards = listOf(film, album, live)
        val titleTops = firstCards.map { item ->
            rule.onNodeWithText(item.title, useUnmergedTree = true).assertIsDisplayed().fetchSemanticsNode().positionInRoot.y
        }
        assertTrue("Mixed artwork must align the title row: $titleTops", titleTops.max() - titleTops.min() <= 1f)
        val sources = artwork.map { requireNotNull(BitmapFactory.decodeFile(it.absolutePath)) }
        try {
            rule.waitUntil(8_000) {
                val bounds = firstCards.map { tag(it).fetchSemanticsNode().boundsInRoot }
                val image = rule.onRoot().captureToImage().asAndroidBitmap()
                try {
                    val loaded = sources.indices.all { i ->
                        val area = bounds[i]
                        if (area.width < 1f || area.height < 1f) return@all false
                        var difference = 0
                        for (y in 1..5) for (x in 1..5) {
                            val px = (area.left + area.width * x / 6).roundToInt()
                            val py = (area.top + area.height * y / 6).roundToInt()
                            if (px !in 0 until image.width || py !in 0 until image.height) return@all false
                            val sample = image.getPixel(px, py)
                            val source = sources[i].getPixel(sources[i].width * x / 6, sources[i].height * y / 6)
                            difference += abs(Color.red(sample) - Color.red(source)) +
                                abs(Color.green(sample) - Color.green(source)) + abs(Color.blue(sample) - Color.blue(source))
                        }
                        difference / 75.0 < 24.0
                    }
                    if (loaded) File(activity.filesDir, "library-continue-mixed-artwork.png").outputStream().use {
                        check(image.compress(Bitmap.CompressFormat.PNG, 100, it))
                    }
                    loaded
                } finally { image.recycle() }
            }
        } finally { sources.forEach { it.recycle() } }

        grid().performScrollToIndex(titles.lastIndex)
        card(last).assertIsDisplayed()
        tag(complete).assertDoesNotExist()
        domain("影视").assertIsDisplayed().performClick()
        click("最近排序")
        grid().performScrollToIndex(0)
        card(last).assertIsDisplayed()
        val sortedFilms = titles.filter { it.domain == "vod" }.sortedBy { it.title }
        val deep = sortedFilms[31]
        grid().performScrollToIndex(31)
        card(deep).performSemanticsAction(SemanticsActions.RequestFocus) { assertTrue(it()) }
        card(deep).assertIsFocused().performKeyInput { pressKey(Key.DirectionCenter) }
        rule.waitUntil(3_000) { model.state.value.detail?.id == deep.id }
        val resumeButton = (hasText("继续 第八集") or hasText("从首集播放")) and hasClickAction()
        rule.waitUntil(4_000) { rule.onAllNodes(resumeButton).fetchSemanticsNodes().any { it.boundsInRoot.height > 0 } }
        rule.onNode(resumeButton).assertIsDisplayed()
        remote.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
        val deepTarget = hasContentDescription(deep.title + " · ", substring = true) and hasClickAction()
        try {
            rule.waitUntil(4_000) {
                model.state.value.detail == null && rule.onAllNodes(isFocused() and deepTarget).fetchSemanticsNodes().size == 1
            }
        } catch (failure: ComposeTimeoutException) {
            val actualFocus = rule.onAllNodes(isFocused()).fetchSemanticsNodes().map { node ->
                val config = node.config
                (config.getOrNull(SemanticsProperties.ContentDescription).orEmpty() +
                    config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text }).joinToString(" / ")
            }
            val proof = JSONObject().put("page", model.state.value.page).put("detail", model.state.value.detail?.id ?: "")
                .put("expectedCard", deep.id).put("actualFocus", JSONArray(actualFocus))
                .put("selectedVodFilter", rule.onAllNodes(hasText("影视") and hasAnySibling(hasText("全部")) and isSelected()).fetchSemanticsNodes().isNotEmpty())
                .put("sortedByName", rule.onAllNodesWithText("名称排序").fetchSemanticsNodes().isNotEmpty())
                .put("cardBounds", JSONArray(rule.onAllNodes(deepTarget).fetchSemanticsNodes().map { it.boundsInRoot.toString() }))
            File(activity.filesDir, "library-continue-focus-failure.json").writeText(proof.toString(2))
            throw AssertionError("Deep card did not regain focus after closing the visible detail: $proof", failure)
        }
        assertEquals("我的", model.state.value.page)
        domain("影视").assertIsSelected()
        rule.onNodeWithText("名称排序").assertIsDisplayed()
        card(deep).assertIsDisplayed().assertIsFocused()
        click("批量管理")
        rule.onNodeWithText("全选 ${sortedFilms.size} 项").assertIsDisplayed()
        click("全选 ${sortedFilms.size} 项")
        rule.onNodeWithText("删除所选 ${sortedFilms.size} 项").assertIsDisplayed()
        click("结束管理")
        click("收藏")
        rule.onNodeWithContentDescription(favorite.title).assertIsDisplayed()
        click("历史")
        grid().performScrollToIndex(0)
        card(complete).assertIsDisplayed()
        domain("音乐").assertIsDisplayed().performClick()
        card(album).assertIsDisplayed()
        tag(film).assertDoesNotExist()
    }
}
