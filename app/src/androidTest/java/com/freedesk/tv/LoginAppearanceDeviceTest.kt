package com.freedesk.tv

import android.content.res.Configuration
import android.graphics.Bitmap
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
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import kotlin.math.roundToInt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class LoginAppearanceDeviceTest {
    @get:Rule val rule = createAndroidComposeRule<MainActivity>()

    @Test fun winterLoginAtDoubleTextShowsTheInputFocusAndKeepsCancelReachable() {
        val activity = rule.activity
        val config = Configuration(activity.resources.configuration).apply {
            screenWidthDp = 960
            screenHeightDp = 540
            uiMode = (uiMode and Configuration.UI_MODE_TYPE_MASK.inv()) or Configuration.UI_MODE_TYPE_TELEVISION
        }
        var closed = false
        InstrumentationRegistry.getInstrumentation().setInTouchMode(false)
        rule.runOnUiThread {
            activity.setContent {
                BoxWithConstraints(Modifier.fillMaxSize()) {
                    val density = minOf(constraints.maxWidth / 960f, constraints.maxHeight / 540f)
                    CompositionLocalProvider(LocalConfiguration provides config, LocalDensity provides Density(density, 1f)) {
                        Box(Modifier.size(960.dp, 540.dp)) {
                            LoginScreen(TvDisplaySettings(textScale = 200, safeInset = 48, compact = false, season = TvSeason.WINTER),
                                "", ready = false, saving = false, notice = "", onBrowser = { error("Unexpected WebView") }) {
                                assertNull(it)
                                closed = true
                            }
                        }
                    }
                }
            }
        }
        val field = hasText("输入 HTTP 或 HTTPS 登录网页地址") and hasClickAction()
        rule.waitUntil(5_000) { rule.onAllNodes(field and isFocused()).fetchSemanticsNodes().isNotEmpty() }
        val fieldBounds = rule.onNode(field).fetchSemanticsNode().boundsInRoot
        val pixels = rule.onRoot().captureToImage().asAndroidBitmap()
        val palette = TvSeason.WINTER.palette
        assertEquals("Window background", palette.background.toArgb(), pixels.getPixel(2, 2))
        // The first field is below the wrapping instructions and can be scrolled into view.
        val y = fieldBounds.center.y.roundToInt()
        val left = fieldBounds.left.roundToInt()
        assertTrue("Input uses the season's focus outline", (0..6).any { pixels.getPixel(left + it, y) == palette.focus.toArgb() })
        File(activity.filesDir, "login-winter-200.png").outputStream().use { pixels.compress(Bitmap.CompressFormat.PNG, 100, it) }
        val cancel = hasText("放弃") and hasClickAction()
        rule.onNode(field).performKeyInput { pressKey(Key.DirectionDown) }
        rule.waitUntil(5_000) { rule.onAllNodes(cancel and isFocused()).fetchSemanticsNodes().isNotEmpty() }
        rule.onNode(cancel).assertIsDisplayed().assertIsFocused().performKeyInput { pressKey(Key.DirectionCenter) }
        rule.runOnIdle { assertTrue(closed) }
    }
}
