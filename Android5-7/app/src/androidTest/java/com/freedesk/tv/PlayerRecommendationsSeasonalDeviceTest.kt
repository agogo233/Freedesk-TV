package com.freedesk.tv

import android.graphics.Bitmap
import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.test.platform.app.InstrumentationRegistry
import coil.ImageLoader
import com.freedesk.tv.youtube.YouTubeItem
import com.freedesk.tv.youtube.YouTubePlayerRecommendations
import java.io.File
import kotlin.math.roundToInt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

private fun assertPlayerFocusEdges(image: Bitmap, bounds: Rect, color: Int) {
    val x = bounds.centerX()
    val y = bounds.centerY()
    fun hasAt(px: Int, py: Int) = px in 0 until image.width && py in 0 until image.height && image.getPixel(px, py) == color
    // Midpoints also apply to the circular creator avatar. Allow bounds rounding and the two-dp stroke.
    for ((edge, found) in listOf(
        "left" to (-2..5).any { hasAt(bounds.left + it, y) },
        "right" to (-2..5).any { hasAt(bounds.right - 1 - it, y) },
        "top" to (-2..5).any { hasAt(x, bounds.top + it) },
        "bottom" to (-2..5).any { hasAt(x, bounds.bottom - 1 - it) },
    )) assertTrue("Missing $edge outline at $bounds", found)
}

internal fun assertAutumnPlayerFocusEdges(node: AccessibilityNodeInfo) {
    val screenshot = requireNotNull(InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot())
    try {
        val bounds = Rect().also { node.getBoundsInScreen(it) }
        assertPlayerFocusEdges(screenshot, bounds, TvSeason.AUTUMN.palette.focus.toArgb())
    } finally { screenshot.recycle() }
}

class PlayerRecommendationsSeasonalDeviceTest {
    @get:Rule val rule = createAndroidComposeRule<MainActivity>()

    @Test fun largeTextShortWindowShowsFiveColumnsAndTenReachableRowsWithFullFocus() {
        val activity = rule.activity
        val images = ImageLoader.Builder(activity).build()
        val rows = (1..50).map { index ->
            YouTubeItem("vid" + index.toString().padStart(8, '0'),
                "自有推荐第${index}项 · 从山间小径到海岸线的旅行", channel = "自有频道 $index")
        }
        var selected = ""
        try {
            InstrumentationRegistry.getInstrumentation().setInTouchMode(false)
            rule.runOnUiThread {
                activity.setContent {
                    BoxWithConstraints(Modifier.fillMaxSize()) {
                        val density = minOf(constraints.maxWidth / 1280f, constraints.maxHeight / 520f)
                        CompositionLocalProvider(LocalDensity provides Density(density, 2f),
                            LocalTvPalette provides TvSeason.WINTER.palette) {
                            Box(Modifier.size(1280.dp, 520.dp)) {
                                YouTubePlayerRecommendations("abcdefghijk", images, load = { rows }, close = {}, select = { selected = it.id })
                            }
                        }
                    }
                }
            }
            val grid = rule.onNode(SemanticsMatcher.keyIsDefined(SemanticsProperties.VerticalScrollAxisRange) and
                SemanticsMatcher.keyIsDefined(SemanticsActions.ScrollToIndex))
            fun matcher(index: Int) = hasText(rows[index].title) and hasClickAction()
            fun focusedCard(index: Int) {
                rule.waitUntil(3_000) { rule.onAllNodes(matcher(index) and isFocused()).fetchSemanticsNodes().isNotEmpty() }
            }
            fun outline(index: Int, save: Boolean) {
                val card = rule.onNode(matcher(index)).assertIsFocused().fetchSemanticsNode()
                val bounds = Rect(card.positionInRoot.x.roundToInt(), card.positionInRoot.y.roundToInt(),
                    card.positionInRoot.x.roundToInt() + card.size.width, card.positionInRoot.y.roundToInt() + card.size.height)
                val viewport = grid.fetchSemanticsNode().boundsInRoot
                assertTrue("Focused card $bounds leaves grid $viewport", bounds.left >= viewport.left - 1 &&
                    bounds.top >= viewport.top - 1 && bounds.right <= viewport.right + 1 && bounds.bottom <= viewport.bottom + 1)
                val image = rule.onRoot().captureToImage().asAndroidBitmap()
                assertPlayerFocusEdges(image, bounds, TvSeason.WINTER.palette.focus.toArgb())
                if (save) File(activity.filesDir, "youtube-recommendation-focus-200.png").outputStream().use {
                    image.compress(Bitmap.CompressFormat.PNG, 100, it)
                }
            }
            fun assertFont(text: String, size: Int) {
                val layouts = mutableListOf<TextLayoutResult>()
                rule.onNodeWithText(text, useUnmergedTree = true).performSemanticsAction(SemanticsActions.GetTextLayoutResult) {
                    assertTrue(it(layouts))
                }
                assertEquals(size.sp, layouts.single().layoutInput.style.fontSize)
            }
            focusedCard(0)
            val firstRow = (0 until 5).map { rule.onNode(matcher(it)).fetchSemanticsNode().boundsInRoot }
            assertEquals(1, firstRow.map { it.top }.distinct().size)
            assertTrue(firstRow.zipWithNext().all { (a, b) -> a.right <= b.left })
            assertFont(rows.first().title, 16)
            assertFont(rows.first().channel, 14)
            outline(0, true)
            for (index in 0 until 4) {
                rule.onNode(matcher(index)).performKeyInput { pressKey(Key.DirectionRight) }
                focusedCard(index + 1)
            }
            for (index in 4 until 49 step 5) {
                rule.onNode(matcher(index)).performKeyInput { pressKey(Key.DirectionDown) }
                focusedCard(index + 5)
            }
            outline(49, false)
            rule.onNode(matcher(49)).performKeyInput { pressKey(Key.DirectionCenter) }
            rule.runOnIdle { assertEquals(rows.last().id, selected) }
        } finally {
            rule.runOnUiThread { activity.setContent {} }
            images.shutdown()
        }
    }
}
