package com.freedesk.tv

import android.graphics.Bitmap
import android.os.Build
import androidx.activity.compose.setContent
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class AppearanceBaselineDeviceTest {
    @get:Rule val rule = createAndroidComposeRule<MainActivity>()

    @Test fun compactAutumnAt48DpShowsAllThreeEntryRows() {
        val activity = rule.activity
        val prefs = activity.getSharedPreferences("display", 0)
        val previous = prefs.all
        val original = DisplaySettingsStore.read(activity)
        val baseline = original.copy(textScale = 100, safeInset = 48, compact = true,
            reduceMotion = true, lowPower = false, posterWall = prefs.getBoolean("posterWall", true), season = TvSeason.AUTUMN)
        val settings = listOf("textScale", "safeInset", "compactLayout", "reduceMotion", "lowPower", "season")
        val filename = "appearance-autumn-baseline-48"
        try {
            rule.runOnUiThread { activity.setContent {} }
            rule.waitForIdle()
            assertTrue(prefs.edit().putInt("textScale", baseline.textScale).putInt("safeInset", baseline.safeInset)
                .putBoolean("compactLayout", baseline.compact).putBoolean("reduceMotion", baseline.reduceMotion)
                .putBoolean("lowPower", baseline.lowPower).putString("season", baseline.season.id).commit())
            DisplaySettingsStore.saveSeason(activity, baseline)
            InstrumentationRegistry.getInstrumentation().setInTouchMode(false)
            rule.runOnUiThread { activity.setContent {
                val model = ViewModelProvider(activity)[AppModel::class.java]
                FreedeskApp(AppState(page = "设置"), model, null, {}, {}, {}, {}, 0)
            } }
            rule.waitUntil(5_000) { activity.hasWindowFocus() }
            val category = rule.onNode(hasText("外观") and hasClickAction() and hasAnyAncestor(hasTestTag("settings-categories")))
            category.assertIsSelected().performSemanticsAction(SemanticsActions.RequestFocus) { assertTrue(it()) }
            category.assertIsFocused()
            rule.onNode(hasText(TvSeason.AUTUMN.title) and hasClickAction()).assertIsSelected()
            val root = rule.onRoot()
            val screen = root.fetchSemanticsNode().boundsInRoot
            val bar = rule.onNodeWithTag("settings-categories").fetchSemanticsNode()
            val barVisible = bar.boundsInRoot.intersect(screen)
            val barScroll = bar.config[SemanticsProperties.HorizontalScrollAxisRange].value()
            assertEquals("Categories should start at the first entry", 0f, barScroll, .01f)
            val categoryRects = JSONObject()
            var previousCategory: Rect? = null
            for (label in listOf("外观", "播放", "音乐", "网络", "来源与运行时", "存储", "更新", "诊断", "关于")) {
                val button = rule.onNode(hasText(label) and hasClickAction() and hasAnyAncestor(hasTestTag("settings-categories")))
                    .assertIsDisplayed().fetchSemanticsNode()
                val full = button.fullyVisibleIn(barVisible, label)
                assertTrue("$label preserves the tablet's 52dp button height: $full",
                    full.height >= with(button.layoutInfo.density) { 52.dp.toPx() } - 1f)
                previousCategory?.let { prev ->
                    assertEquals("$label belongs to the same row", prev.top, full.top, 1f)
                    assertTrue("$label overlaps the preceding button", prev.right <= full.left)
                }
                previousCategory = full
                categoryRects.put(label, full.pixels())
            }
            val viewport = rule.onNodeWithTag("settings-content").fetchSemanticsNode()
            val visible = viewport.boundsInRoot.intersect(screen)
            val scroll = viewport.config[SemanticsProperties.VerticalScrollAxisRange].value()
            assertEquals("Settings content should be at its very top", 0f, scroll, .01f)
            val rows = JSONObject()
            val expected = linkedMapOf("字号" to "100%", "安全边距" to "48dp", "动效" to "减少动态")
            for ((label, value) in expected) {
                val node = rule.onNode(hasText(label) and hasClickAction() and hasAnyAncestor(hasTestTag("settings-content")))
                    .assertIsDisplayed().assert(hasText(value)).fetchSemanticsNode()
                rows.put(label, node.fullyVisibleIn(visible, label).pixels())
            }
            val actual = DisplaySettingsStore.read(activity)
            assertEquals(baseline.json().toString(), actual.json().toString())
            assertEquals("GDI-W09 reference device", "GDI-W09", Build.MODEL)
            assertEquals("Reference system font scale", 1f, activity.resources.configuration.fontScale, .001f)
            val bitmap = root.captureToImage().asAndroidBitmap()
            try {
                assertEquals("GDI-W09 reference width", 2880, bitmap.width)
                assertEquals("GDI-W09 reference height", 1840, bitmap.height)
                File(activity.filesDir, "$filename.png").outputStream().use {
                    assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
                }
                File(activity.filesDir, "$filename.json").writeText(JSONObject()
                    .put("device", Build.MODEL).put("screenshotWidthPx", bitmap.width).put("screenshotHeightPx", bitmap.height)
                    .put("version", BuildConfig.VERSION_NAME).put("settings", actual.json())
                    .put("systemFontScale", activity.resources.configuration.fontScale.toDouble())
                    .put("scroll", scroll.toDouble()).put("focused", "外观")
                    .put("categoryBoundsPx", category.fetchSemanticsNode().measured().pixels())
                    .put("categoryScroll", barScroll.toDouble()).put("categoryViewportPx", barVisible.pixels())
                    .put("categoryEntryBoundsPx", categoryRects)
                    .put("viewportBoundsPx", visible.pixels()).put("entryBoundsPx", rows)
                    .put("reference", "v170-library-batch-device-20261121-112947/theme-autumn.png")
                    .toString(2))
            } finally { bitmap.recycle() }
        } finally {
            rule.runOnUiThread { activity.setContent {} }
            rule.waitForIdle()
            val edit = prefs.edit()
            for (key in settings) when (val value = previous[key]) {
                is Int -> edit.putInt(key, value)
                is Boolean -> edit.putBoolean(key, value)
                is String -> edit.putString(key, value)
                null -> edit.remove(key)
            }
            assertTrue(edit.commit())
            DisplaySettingsStore.saveSeason(activity, original)
        }
    }

    private fun SemanticsNode.measured(): Rect {
        val start = positionInRoot
        return Rect(start.x, start.y, start.x + size.width, start.y + size.height)
    }

    private fun SemanticsNode.fullyVisibleIn(viewport: Rect, label: String): Rect {
        val full = measured()
        val visible = boundsInRoot.intersect(viewport)
        assertTrue("$label measured $full, visible $visible", full.width > 0 && full.height > 0 &&
            full.left >= visible.left - 1 && full.right <= visible.right + 1 &&
            full.top >= visible.top - 1 && full.bottom <= visible.bottom + 1)
        return full
    }

    private fun Rect.pixels() = JSONArray().put(left.toDouble()).put(top.toDouble())
        .put(right.toDouble()).put(bottom.toDouble())
}
