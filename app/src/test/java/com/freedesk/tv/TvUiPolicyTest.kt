package com.freedesk.tv

import org.junit.Assert.*
import org.junit.Test

class TvUiPolicyTest {
    @Test fun compactHomeUsesCompletePosterColumnsAfterSafeInsets() {
        for ((viewport, expectedColumns) in listOf(1016 to 7, 952 to 6, 920 to 6, 680 to 4)) {
            val width = homePosterWidth(viewport, sidePadding = 8, gap = 12, minWidth = 128)
            assertTrue(width >= 128)
            val used = width * expectedColumns + 12 * (expectedColumns - 1) + 16
            assertTrue(viewport - used in 0 until expectedColumns)
        }
        assertEquals(1, homePosterWidth(12, sidePadding = 8, gap = 12, minWidth = 128))
    }

    @Test fun compactTvReservesTwoPosterRowsWhenHeightAllows() {
        for (height in listOf(448f, 480f, 600f)) {
            val width = densePosterMaxWidth(height)
            val heightWithMetadata = (width - 12f) * .93f * 1.5f + 48f
            assertTrue(2 * heightWithMetadata + 2 * DENSE_POSTER_GRID_VERTICAL_PADDING + DENSE_POSTER_GRID_GAP <= height)
        }
        assertTrue(densePosterMaxWidth(600f) > densePosterMaxWidth(448f))
        assertEquals(DENSE_POSTER_MIN_WIDTH, densePosterMaxWidth(240f), 0f)
    }
    @Test fun densePosterLayoutKeepsTouchAndLargeFontLayoutsOutOfTvDensity() {
        val tv = TvDisplaySettings(television = true)
        assertTrue(tv.denseTv)
        assertFalse(tv.copy(television = false).denseTv)
        assertFalse(tv.copy(compact = false).denseTv)
        assertFalse(tv.copy(effectiveFontScale = 1.25f).denseTv)
        assertFalse(tv.copy(layoutWidth = 960f).denseTv)
        assertFalse(TvDisplaySettings.from(tv.json()).television)
    }
    @Test fun effectiveSystemScaleChoosesLargeLayoutWithoutChangingStoredPreference() {
        val saved = TvDisplaySettings(textScale = 125)
        val runtime = saved.copy(effectiveFontScale = 1.3f * 1.25f)
        assertFalse(saved.largeText); assertTrue(runtime.largeText)
        assertEquals(162, runtime.layoutTextScale)
        assertEquals(125, TvDisplaySettings.from(runtime.json()).textScale)
    }
    @Test fun narrowLayoutUsesLargeTextArrangementEvenWithDefaultScale() {
        assertTrue(TvDisplaySettings(layoutWidth = 850f).largeText)
        assertFalse(TvDisplaySettings(layoutWidth = 1280f).largeText)
    }
    @Test fun televisionSafeInsetsFollowViewportWithoutDependingOnFontSize() {
        val tv = TvDisplaySettings(television = true, layoutWidth = 960f, layoutHeight = 540f, safeInset = 16)
        val safe = tv.controlInsets()
        assertEquals(TvControlInsets(64f, 43f), safe)
        assertEquals(safe, tv.copy(textScale = 200, effectiveFontScale = 2f).controlInsets())
        val narrow = tv.copy(safeInset = 48).controlInsets(width = 320f, height = 240f)
        assertEquals(TvControlInsets(48f, 36f), narrow)
    }
    @Test fun mainBackConsumesExactlyOneLayerAndEventuallyFallsThrough() {
        assertEquals(RootBackAction.CLOSE_DETAIL, rootBackAction(true, false, false))
        assertEquals(RootBackAction.FOCUS_NAVIGATION, rootBackAction(false, false, false))
        assertEquals(RootBackAction.GO_HOME, rootBackAction(false, true, false))
        assertEquals(RootBackAction.SYSTEM, rootBackAction(false, true, true))
    }
    @Test fun playerBackPrefersTopWindowBeforePendingSeekAndControls() {
        assertEquals(PlayerBackLayer.PANEL, playerBackLayer(true, true, true))
        assertEquals(PlayerBackLayer.PREVIEW, playerBackLayer(false, true, true))
        assertEquals(PlayerBackLayer.CONTROLS, playerBackLayer(false, false, true))
        assertEquals(PlayerBackLayer.EXIT, playerBackLayer(false, false, false))
    }
}
