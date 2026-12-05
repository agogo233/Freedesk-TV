package com.freedesk.tv

import android.content.res.Configuration
import android.view.KeyEvent
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.io.File

class CatalogSourcePickerDeviceTest {
    @get:Rule val rule = createAndroidComposeRule<MainActivity>()

    private fun filterDialogButton(label: String) =
        rule.onNode(hasAnyAncestor(isDialog()) and hasText(label) and hasClickAction())

    @Test fun compactWideTvShowsTwoCompletePosterRowsAbovePager() {
        val activity = rule.activity
        val source = Source("owned-grid-layout", "自有短屏影视", "", 1, origin = "owned-layout")
        val cards = (1..28).map { number ->
            Media("owned-cell-$number", source.id, "$number", "海报样本 $number", vodYear = "2026", remark = "布局验证")
        }
        val config = Configuration(activity.resources.configuration).apply {
            screenWidthDp = 1440
            screenHeightDp = 720
            uiMode = (uiMode and Configuration.UI_MODE_TYPE_MASK.inv()) or Configuration.UI_MODE_TYPE_TELEVISION
        }
        val preferences = activity.getSharedPreferences("display", 0)
        val previousLayout = preferences.all
        val originalDisplay = DisplaySettingsStore.read(activity)
        assertTrue(preferences.edit()
            .putInt("safeInset", 32).putInt("textScale", 100)
            .putBoolean("compactLayout", true).putBoolean("posterWall", true)
            .putBoolean("lowPower", false).putBoolean("reduceMotion", true).commit())
        try {
            rule.runOnUiThread {
                val model = ViewModelProvider(activity)[AppModel::class.java]
                activity.setContent {
                    BoxWithConstraints(Modifier.fillMaxSize()) {
                        val density = minOf(constraints.maxWidth / 1440f, constraints.maxHeight / 720f)
                        CompositionLocalProvider(LocalConfiguration provides config, LocalDensity provides Density(density, 1f)) {
                            Box(Modifier.size(1440.dp, 720.dp)) {
                                FreedeskApp(AppState(page = "影视", activeRepository = source.origin, sources = listOf(source),
                                    selectedSource = source.id, items = cards, catalogHasMore = true, pageNumber = 1, pageCount = 2,
                                    categories = listOf(Category("1", "电影")), category = "1"), model, null, {}, {}, {}, {}, 0)
                            }
                        }
                    }
                }
            }
            val cells = cards.take(14).map { card ->
                rule.onNodeWithContentDescription(card.title).assertIsDisplayed().getUnclippedBoundsInRoot()
            }
            val first = cells.take(7)
            val second = cells.drop(7)
            assertEquals(first.map { it.left }, second.map { it.left })
            assertTrue(first.zipWithNext().all { (left, right) -> left.right < right.left })
            assertTrue(first.first().bottom < second.first().top)
            val pager = rule.onNodeWithText("继续加载").assertIsDisplayed().getUnclippedBoundsInRoot()
            val footer = rule.onNodeWithText("已加载 28 项 · 1/2 源页").assertIsDisplayed().getUnclippedBoundsInRoot()
            val pageTitle = rule.onNode(hasText("影视") and !hasClickAction()).getUnclippedBoundsInRoot()
            val toolbarEnd = rule.onNodeWithText("海报浏览").assertIsDisplayed().getUnclippedBoundsInRoot()
            assertTrue(second.maxOf { it.bottom } <= pager.top)
            assertEquals(pageTitle.left, footer.left)
            assertEquals(toolbarEnd.right, pager.right)
            assertTrue(pager.left > first[4].left)
            val labelLayout = mutableListOf<TextLayoutResult>()
            rule.onNodeWithText("YouTube", useUnmergedTree = true)
                .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { assertTrue(it(labelLayout)) }
            assertEquals(1, labelLayout.single().lineCount)
            assertFalse("The compact navigation must show the complete YouTube label", labelLayout.single().hasVisualOverflow)
            val screenshot = rule.onRoot().captureToImage().asAndroidBitmap()
            File(activity.filesDir, "catalog-two-complete-rows.png").outputStream().use {
                screenshot.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)
            }
        } catch (failure: AssertionError) {
            runCatching {
                val screenshot = rule.onRoot().captureToImage().asAndroidBitmap()
                File(activity.filesDir, "catalog-grid-failure.png").outputStream().use {
                    screenshot.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)
                }
            }.exceptionOrNull()?.let(failure::addSuppressed)
            throw failure
        } finally {
            rule.runOnUiThread { activity.setContent {} }
            rule.waitForIdle()
            assertTrue(preferences.edit().apply {
                for (key in listOf("safeInset", "textScale", "compactLayout", "posterWall", "lowPower", "reduceMotion")) {
                    when (val value = previousLayout[key]) {
                        is Int -> putInt(key, value)
                        is Boolean -> putBoolean(key, value)
                        else -> remove(key)
                    }
                }
            }.commit())
            DisplaySettingsStore.publish(activity, originalDisplay)
        }
    }

    @Test fun cachedReturnWaitsForValidationAndCanStillChooseSources() {
        val activity = rule.activity
        val original = Source("owned-picker-first", "原片库", "", 1, origin = "owned-picker")
        val alternate = Source("owned-picker-next", "另一片库", "", 1, origin = original.origin)
        val initial = AppState(page = "影视", activeRepository = original.origin, sources = listOf(original, alternate),
            catalogRestoring = true)
        val state = mutableStateOf(initial)
        rule.runOnUiThread {
            val model = ViewModelProvider(activity)[AppModel::class.java]
            activity.setContent {
                val config = Configuration(LocalConfiguration.current).apply {
                    screenWidthDp = 1920
                    screenHeightDp = 1080
                    uiMode = (uiMode and Configuration.UI_MODE_TYPE_MASK.inv()) or Configuration.UI_MODE_TYPE_TELEVISION
                }
                CompositionLocalProvider(LocalConfiguration provides config,
                    LocalDensity provides Density(LocalDensity.current.density, 1f)) {
                    FreedeskApp(state.value, model, null, {}, {}, {}, {}, 0)
                }
            }
        }
        rule.onNodeWithText("选择来源").assertIsDisplayed()
        rule.onNodeWithText(alternate.name).assertDoesNotExist()
        rule.runOnUiThread { state.value = initial.copy(catalogRestoring = false) }
        rule.onNodeWithText(alternate.name).assertIsDisplayed()
        rule.onNodeWithText("取消").performClick()
        rule.onNodeWithText(alternate.name).assertDoesNotExist()
        rule.runOnUiThread { state.value = initial.copy(selectedSource = original.id, catalogRestoring = false) }
        rule.onNodeWithText(original.name).assertIsDisplayed()
        rule.onNodeWithText(alternate.name).assertDoesNotExist()
        rule.onNodeWithText(original.name).performClick()
        rule.onNodeWithText(alternate.name).assertIsDisplayed()
        rule.onNodeWithText("取消").performClick()
        rule.onNodeWithText(alternate.name).assertDoesNotExist()
    }

    @Test fun largeTabletSourcePickerKeepsLongNamesAndCancelReachable() {
        val activity = rule.activity
        val selected = Source("owned-long-picker", "本地片库OriginalMediaLibrary".repeat(8), "", 1, origin = "owned-picker")
        val alternate = Source("owned-next-picker", "备用片库", "", 1, origin = selected.origin)
        rule.runOnUiThread {
            val model = ViewModelProvider(activity)[AppModel::class.java]
            activity.setContent {
                val density = LocalDensity.current
                val config = Configuration(LocalConfiguration.current).apply {
                    uiMode = (uiMode and Configuration.UI_MODE_TYPE_MASK.inv()) or Configuration.UI_MODE_TYPE_NORMAL
                }
                CompositionLocalProvider(LocalConfiguration provides config, LocalDensity provides Density(density.density, 2f)) {
                    FreedeskApp(AppState(page = "影视", activeRepository = selected.origin,
                        sources = listOf(selected, alternate), selectedSource = selected.id), model, null, {}, {}, {}, {}, 0)
                }
            }
        }
        rule.onNodeWithText("筛选").assertIsDisplayed()
        rule.onNodeWithText(selected.name).assertIsDisplayed().performClick()
        rule.onNodeWithText(alternate.name).assertIsDisplayed()
        rule.onNodeWithText("取消").assertIsDisplayed()
        InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
        rule.onNodeWithText(alternate.name).assertDoesNotExist()
        rule.onNodeWithText(selected.name).assertIsDisplayed()
    }

    @Test fun localCatalogFiltersApplyExplicitlyAndExpireOnSourceRevisionOrCategoryChange() {
        val original = Source("owned-local-filter-a", "甲片库", "", 1, origin = "owned-local-filter")
        val other = original.copy(id = "owned-local-filter-b", name = "乙片库")
        val earlier = Media("owned-earlier", original.id, "one", "年初影片", vodYear = "2025")
        val later = Media("owned-later", original.id, "two", "年末影片", vodYear = "2026")
        val extra = later.copy(id = "owned-extra", remoteId = "three", title = "追加影片")
        val initial = AppState(page = "影视", activeRepository = original.origin, sources = listOf(original, other),
            selectedSource = original.id, selectedSourceDigest = original.configDigest, category = "films",
            pageNumber = 1, pageCount = 2, items = listOf(earlier, later))
        val state = mutableStateOf(initial)
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.setInTouchMode(false)
        rule.runOnUiThread {
            val model = ViewModelProvider(rule.activity)[AppModel::class.java]
            rule.activity.setContent { FreedeskApp(state.value, model, null, {}, {}, {}, {}, 0) }
        }
        val summary = "已筛选 · 2026"
        fun openFilter() = rule.onNodeWithText("筛选").assertIsDisplayed().performClick()
        fun clickDialog(label: String) = filterDialogButton(label).assertIsDisplayed().performClick()
        fun openUnfiltered() {
            rule.onNodeWithContentDescription(earlier.title).assertIsDisplayed()
            rule.onNodeWithContentDescription(later.title).assertIsDisplayed()
            openFilter()
            clickDialog("2026")
        }
        fun apply() {
            clickDialog("应用")
            rule.onNodeWithText(summary).assertIsDisplayed()
            rule.onNodeWithContentDescription(earlier.title).assertDoesNotExist()
            rule.onNodeWithContentDescription(later.title).assertIsDisplayed()
        }
        openUnfiltered()
        clickDialog("取消")
        rule.onNodeWithText("筛选").assertIsFocused()
        openUnfiltered()
        instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
        rule.onNodeWithText("筛选").assertIsFocused()

        openUnfiltered()
        rule.runOnUiThread { state.value = initial.copy(items = initial.items + extra, pageNumber = 2) }
        filterDialogButton("2026").assertIsSelected()
        apply()
        val catalogImage = rule.onRoot().captureToImage().asAndroidBitmap()
        File(rule.activity.filesDir, "catalog-local-filter-applied.png").outputStream().use {
            catalogImage.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)
        }
        openFilter()
        clickDialog("重置")
        clickDialog("取消")
        rule.onNodeWithText("筛选").assertIsFocused()
        rule.onNodeWithText(summary).assertIsDisplayed()
        rule.onNodeWithContentDescription(earlier.title).assertDoesNotExist()

        rule.runOnUiThread { state.value = initial.copy(detail = later) }
        rule.onNodeWithText("返回列表").assertIsDisplayed()
        rule.runOnUiThread { state.value = initial }
        rule.onNodeWithText(summary).assertIsDisplayed()
        openFilter()
        clickDialog("重置")
        clickDialog("应用")
        openUnfiltered()
        apply()
        rule.runOnUiThread { state.value = initial.copy(category = "series") }
        openUnfiltered()
        apply()

        val revised = original.copy(url = "https://example.invalid/revision")
        rule.runOnUiThread { state.value = state.value.copy(sources = listOf(revised, other), selectedSourceDigest = revised.configDigest) }
        openUnfiltered()
        apply()
        openFilter()
        clickDialog("2025")
        val otherFilm = earlier.copy(id = "other-film", sourceId = other.id, title = "乙片库唯一影片", vodYear = "2024")
        rule.runOnUiThread { state.value = initial.copy(selectedSource = other.id, selectedSourceDigest = other.configDigest, items = listOf(otherFilm)) }
        filterDialogButton("应用").assertDoesNotExist()
        rule.onNodeWithText("清除筛选").assertDoesNotExist()
        rule.onNodeWithContentDescription(otherFilm.title).assertIsDisplayed()
        rule.onNodeWithText("筛选").assertIsDisplayed()
    }

    @Test fun localFilterLargeTextKeepsLongOptionAndActionsInsideDialog() {
        val source = Source("owned-long-filter", "短标题", "", 1, origin = "owned-local-filter")
        val longValue = "远景地区长名称".repeat(12)
        val card = Media("owned-long-filter-film", source.id, "one", "长条件影片", vodYear = longValue)
        val state = AppState(page = "影视", activeRepository = source.origin, sources = listOf(source),
            selectedSource = source.id, selectedSourceDigest = source.configDigest, items = listOf(card))
        val activity = rule.activity
        rule.runOnUiThread {
            val model = ViewModelProvider(activity)[AppModel::class.java]
            activity.setContent {
                val config = Configuration(LocalConfiguration.current).apply {
                    screenWidthDp = 1280
                    screenHeightDp = 720
                    uiMode = (uiMode and Configuration.UI_MODE_TYPE_MASK.inv()) or Configuration.UI_MODE_TYPE_TELEVISION
                }
                BoxWithConstraints(Modifier.fillMaxSize()) {
                    val density = minOf(constraints.maxWidth / 1280f, constraints.maxHeight / 720f)
                    CompositionLocalProvider(LocalConfiguration provides config, LocalDensity provides Density(density, 2f)) {
                        Box(Modifier.size(1280.dp, 720.dp)) { FreedeskApp(state, model, null, {}, {}, {}, {}, 0) }
                    }
                }
            }
        }
        rule.onNodeWithText("筛选").performClick()
        val dialog = rule.onNode(isDialog()).getUnclippedBoundsInRoot()
        listOf("取消", "重置", "应用").forEach { label ->
            val bounds = filterDialogButton(label).assertIsDisplayed().getUnclippedBoundsInRoot()
            assertTrue("Footer $label: $bounds outside $dialog", bounds.left >= dialog.left && bounds.right <= dialog.right &&
                bounds.top >= dialog.top && bounds.bottom <= dialog.bottom)
        }
        val option = filterDialogButton(longValue)
        option.performSemanticsAction(SemanticsActions.RequestFocus)
        option.assertIsFocused().assertIsDisplayed()
        val bounds = option.getUnclippedBoundsInRoot()
        assertTrue("Focused option clipped: $bounds in $dialog", bounds.left >= dialog.left && bounds.right <= dialog.right)
        InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_CENTER)
        option.assertIsSelected()
        rule.mainClock.advanceTimeBy(1500)
        rule.waitForIdle()
        val longOption = hasText(longValue) and hasClickAction()
        val yearRow = hasAnyAncestor(isDialog()) and hasAnyDescendant(longOption) and
            SemanticsMatcher.keyIsDefined(SemanticsProperties.HorizontalScrollAxisRange)
        val row = rule.onNode(yearRow)
        val before = option.fetchSemanticsNode().boundsInRoot
        rule.mainClock.advanceTimeBy(300)
        rule.waitForIdle()
        val settled = option.assertIsFocused().fetchSemanticsNode().boundsInRoot
        assertEquals("Option must settle before its outline is measured", before, settled)
        val dialogImage = rule.onNode(isDialog()).captureToImage().asAndroidBitmap()
        File(activity.filesDir, "catalog-local-filter-200.png").outputStream().use {
            dialogImage.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)
        }
        val viewport = row.fetchSemanticsNode().boundsInRoot
        val bitmap = row.captureToImage().asAndroidBitmap()
        val outlineColors = TvSeason.entries.map { it.palette.focus.toArgb() }.toSet()
        val left = (settled.left - viewport.left).toInt()
        val top = (settled.top - viewport.top).toInt()
        val right = (settled.right - viewport.left).toInt() - 1
        val bottom = (settled.bottom - viewport.top).toInt() - 1
        fun horizontalBand(x: Int) = (x - 16).coerceAtLeast(0)..(x + 16).coerceAtMost(bitmap.width - 1)
        fun verticalBand(y: Int) = (y - 12).coerceAtLeast(0)..(y + 12).coerceAtMost(bitmap.height - 1)
        for (fraction in listOf(.35f, .5f, .65f)) {
            val x = (left + fraction * (right - left)).toInt()
            val y = (top + fraction * (bottom - top)).toInt()
            assertTrue("Left focus edge missing in row at $y", horizontalBand(left).any { bitmap.getPixel(it, y) in outlineColors })
            assertTrue("Right focus edge missing in row at $y", horizontalBand(right).any { bitmap.getPixel(it, y) in outlineColors })
            assertTrue("Top focus edge missing in row at $x", verticalBand(top).any { bitmap.getPixel(x, it) in outlineColors })
            assertTrue("Bottom focus edge missing in row at $x", verticalBand(bottom).any { bitmap.getPixel(x, it) in outlineColors })
        }
        val remote = InstrumentationRegistry.getInstrumentation()
        remote.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_LEFT)
        rule.onNode(hasAnyAncestor(yearRow) and hasText("不限") and hasClickAction())
            .assertIsFocused().assertIsDisplayed().assertIsNotSelected()
        option.assertIsSelected()
        remote.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_RIGHT)
        option.assertIsFocused().assertIsDisplayed().assertIsSelected()
        filterDialogButton("应用").assertIsDisplayed().performClick()
        val textLayout = mutableListOf<TextLayoutResult>()
        rule.onNodeWithText("已筛选 · $longValue").assertIsDisplayed()
            .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { assertTrue(it(textLayout)) }
        assertFalse("The long summary must remain readable by scrolling", textLayout.single().hasVisualOverflow)
    }
}
