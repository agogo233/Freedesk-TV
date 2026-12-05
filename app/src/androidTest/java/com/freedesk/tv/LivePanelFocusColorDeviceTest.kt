package com.freedesk.tv

import android.graphics.Bitmap
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.Density
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class LivePanelFocusColorDeviceTest {
    @get:Rule val rule = createAndroidComposeRule<MainActivity>()
    private val season = TvSeason.SUMMER

    private fun show(panel: @Composable () -> Unit) {
        rule.runOnUiThread {
            rule.activity.setContent {
                TvDisplayTheme(TvDisplaySettings(season = season, reduceMotion = true)) {
                    BoxWithConstraints(Modifier.fillMaxSize()) {
                        val density = minOf(constraints.maxWidth / 1100f, constraints.maxHeight / 660f)
                        val display = TvDisplaySettings(layoutWidth = 1100f, layoutHeight = 660f,
                            season = season, television = true, reduceMotion = true)
                        CompositionLocalProvider(LocalDensity provides Density(density, 1f), LocalTvDisplay provides display) {
                            val input = LocalInputModeManager.current
                            LaunchedEffect(Unit) { input.requestInputMode(InputMode.Keyboard) }
                            panel()
                        }
                    }
                }
            }
        }
        rule.waitForIdle()
    }

    private fun action(label: String) = rule.onNode(hasClickAction() and hasText(label))

    private fun focus(node: SemanticsNodeInteraction) {
        node.performSemanticsAction(SemanticsActions.RequestFocus) { assertTrue(it()) }
        node.assertIsFocused()
    }

    private fun edge(node: SemanticsNodeInteraction, focused: Boolean) {
        if (focused) node.assertIsFocused() else node.assertIsNotFocused()
        val image = node.assertIsDisplayed().captureToImage().asAndroidBitmap()
        val x = image.width / 2
        val y = image.height / 2
        val band = 0 until minOf(8, x / 2, y / 2)
        val color = season.palette.focus.toArgb()
        val sides = listOf(band.any { image.getPixel(it, y) == color },
            band.any { image.getPixel(image.width - 1 - it, y) == color },
            band.any { image.getPixel(x, it) == color },
            band.any { image.getPixel(x, image.height - 1 - it) == color })
        assertEquals("left/right/top/bottom, ${image.width}x${image.height}", List(4) { focused }, sides)
    }

    private fun save(name: String) {
        rule.waitForIdle()
        val image = requireNotNull(InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot())
        try {
            File(rule.activity.filesDir, name).outputStream().use { assertTrue(image.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        } finally { image.recycle() }
    }

    @Test fun programmeFocusMovesWithoutChangingPlayingLabel() {
        val token = UUID.randomUUID().toString()
        val url = "https://example.invalid/guide.xml"
        val source = Source(token, "本地节目单", "https://example.invalid/live.m3u", -1, epgUrl = url)
        val media = Media("channel-$token", token, "channel", "山谷纪实", domain = "live", tvgId = "valley")
        val now = System.currentTimeMillis()
        val current = Programme("valley", "群山入海", now - 60_000L, now + 600_000L)
        val guide = EpgGuide(mapOf("valley" to setOf(media.title)), mapOf("valley" to listOf(current)))
        val library = (rule.activity.application as FreedeskApplication).library
        library.saveSources(listOf(source))
        try {
            show { LiveProgrammePanel(media, {}, {}, initialUrl = url, initialGuide = guide, inPlayer = true) }
            val playing = action(current.title)
            val refresh = action("刷新节目单")
            rule.waitUntil(5_000) {
                rule.onAllNodesWithText("正在读取节目单…").fetchSemanticsNodes().isEmpty()
            }
            focus(playing)
            edge(playing, true)
            edge(refresh, false)
            save("live-programme-seasonal-focus.png")
            playing.performKeyInput { pressKey(Key.DirectionDown) }
            edge(playing, false)
            edge(refresh, true)
            rule.onNode(hasText(current.title) and hasText("正在播")).assertIsDisplayed()
        } finally { library.deleteSource(token) }
    }

    @Test fun routesAndSpeedRowsUseSeasonalFocusEdge() {
        val id = UUID.randomUUID().toString()
        val source = Source(id, "本地线路", "https://example.invalid/live.m3u", -1)
        val routes = listOf("林间线路", "山谷线路").mapIndexed { index, name ->
            PlayLine(name, listOf(Episode("直播", "https://example.invalid/${index + 1}.m3u8")))
        }
        val media = Media("channel-$id", id, "channel", "山谷纪实", domain = "live", lines = routes)
        show { LiveRoutesPanel(media, source, null, {}, startLine = { _, _ -> }, inPlayer = true) }
        val first = action(routes[0].name)
        val second = action(routes[1].name)
        focus(first)
        edge(first, true)
        edge(second, false)
        first.performKeyInput { pressKey(Key.DirectionDown) }
        edge(first, false)
        edge(second, true)
        rule.onNode(hasText(routes[1].name) and hasText("画质未知 · 未测")).assertIsDisplayed()
        save("live-routes-seasonal-focus.png")
        action("完整测速").performClick()
        val firstResult = rule.onNodeWithText("1. 林间线路 · 直播")
        val secondResult = rule.onNodeWithText("2. 山谷线路 · 直播")
        focus(firstResult)
        edge(firstResult, true)
        edge(secondResult, false)
        firstResult.performKeyInput { pressKey(Key.DirectionDown) }
        edge(firstResult, false)
        edge(secondResult, true)
        rule.onNode(hasText("2. 山谷线路 · 直播") and hasText("尚未测试")).assertIsDisplayed()
        save("live-speed-seasonal-focus.png")
    }
}
