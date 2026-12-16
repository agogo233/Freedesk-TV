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

    @Test fun sixThemesPreserveLegacyIdsAndGroupGlassVersusSolidSeasons() {
        assertEquals(6, TvThemeId.entries.size)
        assertEquals(listOf(TvThemeId.OBSIDIAN_AMBER, TvThemeId.LIQUID_GLASS), TvThemeId.glassThemes)
        assertEquals(listOf(TvThemeId.WINTER, TvThemeId.SPRING, TvThemeId.SUMMER, TvThemeId.AUTUMN), TvThemeId.seasonThemes)
        assertTrue(TvThemeId.OBSIDIAN_AMBER.isDark && TvThemeId.OBSIDIAN_AMBER.isGlass)
        assertTrue(!TvThemeId.LIQUID_GLASS.isDark && TvThemeId.LIQUID_GLASS.isGlass)
        TvThemeId.seasonThemes.forEach { season ->
            assertFalse("${season.id} should be light", season.isDark)
            assertFalse("${season.id} should have zero glass background", season.isGlass)
        }
        // 老版本配置持久化 ID 升级零丢失；未知/缺失默认黑金曜石
        assertEquals(TvThemeId.SPRING, TvThemeId.fromId("spring"))
        assertEquals(TvThemeId.SUMMER, TvThemeId.fromId("summer"))
        assertEquals(TvThemeId.AUTUMN, TvThemeId.fromId("autumn"))
        assertEquals(TvThemeId.WINTER, TvThemeId.fromId("winter"))
        assertEquals(TvThemeId.OBSIDIAN_AMBER, TvThemeId.fromId("obsidian_amber"))
        assertEquals(TvThemeId.LIQUID_GLASS, TvThemeId.fromId("liquid_glass"))
        assertEquals(TvThemeId.OBSIDIAN_AMBER, TvThemeId.fromId(null))
        assertEquals(TvThemeId.OBSIDIAN_AMBER, TvThemeId.fromId(""))
        assertEquals(TvThemeId.OBSIDIAN_AMBER, TvThemeId.fromId("unknown"))
    }

    @Test fun autoDayNightSwitchesFlagshipThemesByHourAndRoundTripsJson() {
        assertEquals(TvThemeId.WINTER, resolveEffectiveTheme(TvThemeId.WINTER, autoDayNight = false, hourOfDay = 12))
        assertEquals(TvThemeId.OBSIDIAN_AMBER, resolveEffectiveTheme(TvThemeId.SPRING, autoDayNight = true, hourOfDay = 0))
        assertEquals(TvThemeId.OBSIDIAN_AMBER, resolveEffectiveTheme(TvThemeId.SPRING, autoDayNight = true, hourOfDay = 6))
        assertEquals(TvThemeId.LIQUID_GLASS, resolveEffectiveTheme(TvThemeId.OBSIDIAN_AMBER, autoDayNight = true, hourOfDay = 7))
        assertEquals(TvThemeId.LIQUID_GLASS, resolveEffectiveTheme(TvThemeId.OBSIDIAN_AMBER, autoDayNight = true, hourOfDay = 18))
        assertEquals(TvThemeId.OBSIDIAN_AMBER, resolveEffectiveTheme(TvThemeId.LIQUID_GLASS, autoDayNight = true, hourOfDay = 19))
        assertEquals(TvThemeId.OBSIDIAN_AMBER, resolveEffectiveTheme(TvThemeId.LIQUID_GLASS, autoDayNight = true, hourOfDay = 23))

        val saved = TvDisplaySettings(season = TvThemeId.LIQUID_GLASS, autoDayNight = true)
        val restored = TvDisplaySettings.from(saved.json())
        assertEquals(TvThemeId.LIQUID_GLASS, restored.season)
        assertTrue(restored.autoDayNight)

        // 兼容 V1.0.204 无 autoDayNight 字段的旧 JSON
        val legacyJson = org.json.JSONObject()
            .put("schema", 1).put("textScale", 125).put("safeInset", 16)
            .put("reduceMotion", false).put("lowPower", false)
            .put("compact", true).put("posterWall", true)
            .put("season", "autumn")
        val legacy = TvDisplaySettings.from(legacyJson)
        assertEquals(TvThemeId.AUTUMN, legacy.season)
        assertFalse(legacy.autoDayNight)
    }

    @Test fun phaseBAudioFormatEqualizerLatencyAndHighSpecFallbackHelpers() {
        assertEquals("FLAC", extractAudioFormatBadge("http://nas/music/track01.flac?token=1"))
        assertEquals("DSD", extractAudioFormatBadge("smb://box/album/01.dsf"))
        assertEquals("APE", extractAudioFormatBadge("content://doc/123", "Hotel California.ape"))
        assertEquals("MP3", extractAudioFormatBadge("", "demo.MP3"))
        assertEquals("", extractAudioFormatBadge("http://example.com/stream", "Live Audio"))

        assertEquals("+3.0 dB", formatEqualizerGainDb(300))
        assertEquals("0.0 dB", formatEqualizerGainDb(0))
        assertEquals("-4.5 dB", formatEqualizerGainDb(-450))
        assertEquals(0.5f, equalizerGainFraction(750, -1500, 1500), 0.001f)
        assertEquals(-1.0f, equalizerGainFraction(-2000, -1500, 1500), 0.001f)

        assertEquals(LatencyTier.FAST, classifyLatencyTier(120L))
        assertEquals(LatencyTier.FAST, classifyLatencyTier(299L))
        assertEquals(LatencyTier.MODERATE, classifyLatencyTier(300L))
        assertEquals(LatencyTier.MODERATE, classifyLatencyTier(1000L))
        assertEquals(LatencyTier.SLOW, classifyLatencyTier(1001L))
        assertEquals(LatencyTier.SLOW, classifyLatencyTier(null))

        assertEquals("TrueHD", highSpecAudioCodecName("audio/true-hd"))
        assertEquals("DTS-HD", highSpecAudioCodecName("audio/vnd.dts.hd"))
        assertEquals("DTS", highSpecAudioCodecName("audio/vnd.dts"))
        assertEquals("E-AC3", highSpecAudioCodecName("audio/eac3-joc"))
        assertNull(highSpecAudioCodecName("audio/mp4a-latm"))

        val switched = evaluateHighSpecAudioFallback(listOf("DTS", "TrueHD", "DTS"), hasSupportedAudio = true)
        assertTrue(switched.contains("DTS/TrueHD"))
        assertTrue(switched.contains("可用音轨"))
        val videoOnly = evaluateHighSpecAudioFallback(listOf("TrueHD"), hasSupportedAudio = false)
        assertTrue(videoOnly.contains("TrueHD"))
        assertTrue(videoOnly.contains("保持画面播放"))
        assertEquals("", evaluateHighSpecAudioFallback(emptyList(), hasSupportedAudio = true))

        assertEquals("阿在【韩圈｜影视】", cleanSourceTitleForDisplay("🌼阿在【韩圈｜影视】"))
        assertEquals("阿在【热播丨影视】", cleanSourceTitleForDisplay("☀️阿在【热播丨影视】"))
        assertEquals("阿在【剧圈丨影视】", cleanSourceTitleForDisplay("⭕阿在【剧圈丨影视】"))
        assertEquals("全站搜索源", cleanSourceTitleForDisplay("👉🔍｜全站搜索源"))
        assertEquals("🌟", cleanSourceTitleForDisplay("🌟"))
        assertEquals("纯中文来源", cleanSourceTitleForDisplay("纯中文来源"))
    }
}
