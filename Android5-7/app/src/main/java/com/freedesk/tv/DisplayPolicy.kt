package com.freedesk.tv

import org.json.JSONObject

internal enum class TvThemeId(
    val id: String,
    val title: String,
    val badge: String,
    val label: String,
    val isDark: Boolean,
    val isGlass: Boolean,
) {
    OBSIDIAN_AMBER("obsidian_amber", "黑金曜石", "深色旗舰", "深色玻璃", isDark = true, isGlass = true),
    LIQUID_GLASS("liquid_glass", "晴空棱镜", "浅色旗舰", "浅色玻璃", isDark = false, isGlass = true),
    WINTER("winter", "霜月银幕", "冬 · 纯色", "冬", isDark = false, isGlass = false),
    SPRING("spring", "青岚初醒", "春 · 纯色", "春", isDark = false, isGlass = false),
    SUMMER("summer", "生如夏花", "夏 · 纯色", "夏", isDark = false, isGlass = false),
    AUTUMN("autumn", "琥珀暮影", "秋 · 纯色", "秋", isDark = false, isGlass = false);

    companion object {
        val glassThemes = listOf(OBSIDIAN_AMBER, LIQUID_GLASS)
        val seasonThemes = listOf(WINTER, SPRING, SUMMER, AUTUMN)
        // 兼容 V1.0.204 既有 display-settings-v1.json 持久化 ID，升级零丢失；全新安装默认黑金曜石。
        fun fromId(id: String?): TvThemeId = entries.firstOrNull { it.id == id } ?: OBSIDIAN_AMBER
    }
}

internal typealias TvSeason = TvThemeId

internal data class TvExpandedRailOpacity(
    val topAlpha: Float,
    val bottomAlpha: Float,
    val scrimAlpha: Float,
) {
    val minAlpha: Float get() = minOf(topAlpha, bottomAlpha)
}

internal fun tvExpandedRailOpacity(isDark: Boolean, isGlass: Boolean): TvExpandedRailOpacity = when {
    !isGlass -> TvExpandedRailOpacity(topAlpha = 1.0f, bottomAlpha = 1.0f, scrimAlpha = 0.40f)
    isDark -> TvExpandedRailOpacity(topAlpha = 0.99f, bottomAlpha = 0.98f, scrimAlpha = 0.56f)
    else -> TvExpandedRailOpacity(topAlpha = 1.00f, bottomAlpha = 0.992f, scrimAlpha = 0.40f)
}

internal fun TvThemeId.expandedRailOpacity(): TvExpandedRailOpacity = tvExpandedRailOpacity(isDark, isGlass)

/** 日夜自动切换纯函数：开启后 07:00–18:59 为晴空棱镜，19:00–06:59 为黑金曜石。 */
internal fun resolveEffectiveTheme(selected: TvThemeId, autoDayNight: Boolean, hourOfDay: Int): TvThemeId {
    if (!autoDayNight) return selected
    val normalizedHour = ((hourOfDay % 24) + 24) % 24
    return if (normalizedHour in 7..18) TvThemeId.LIQUID_GLASS else TvThemeId.OBSIDIAN_AMBER
}

internal data class TvDisplaySettings(val textScale: Int = 100, val safeInset: Int = 0,
    val reduceMotion: Boolean = false, val lowPower: Boolean = false, val compact: Boolean = true,
    val posterWall: Boolean = true, val effectiveFontScale: Float = textScale / 100f, val layoutWidth: Float = 1280f,
    val television: Boolean = false, val season: TvSeason = TvThemeId.OBSIDIAN_AMBER, val layoutHeight: Float = 720f,
    val autoDayNight: Boolean = false) {
    val theme: TvThemeId get() = season
    val denseTv get() = television && compact && layoutWidth >= 1200f && effectiveFontScale <= 1.05f
    val staticMotion get() = reduceMotion || lowPower
    val largeText get() = effectiveFontScale >= 1.5f || layoutWidth < 960f
    /** 区分「用户主动放大字号」与「窄视口」，避免窄屏设备反手展开永久侧栏。 */
    val userLargeText get() = effectiveFontScale >= 1.5f
    /** 允许非 Leanback 投影仪、平板及宽屏手机使用高信息密度卡片网格与紧凑间距。 */
    val compactWideLayout get() = compact && layoutWidth >= 1120f && effectiveFontScale <= 1.15f
    /** 手机横屏等较矮视口保护标记。 */
    val compactHeight get() = layoutHeight < 620f
    val portrait get() = layoutHeight > layoutWidth
    val layoutTextScale get() = (effectiveFontScale * 100).toInt().coerceAtLeast(100)
    fun controlInsets(width: Float = layoutWidth, height: Float = layoutHeight): TvControlInsets {
        val horizontal = if (television) width * .05f else 24f
        val vertical = if (television) height * .05f else 16f
        return TvControlInsets(
            horizontal = (horizontal + safeInset).coerceAtMost(width * .15f),
            vertical = (vertical + safeInset).coerceAtMost(height * .15f),
        )
    }
    fun json() = JSONObject().put("schema", 1).put("textScale", textScale).put("safeInset", safeInset)
        .put("reduceMotion", reduceMotion).put("lowPower", lowPower).put("compact", compact).put("posterWall", posterWall)
        .put("season", season.id).put("autoDayNight", autoDayNight)
    companion object {
        fun from(json: JSONObject): TvDisplaySettings {
            require(json.getInt("schema") == 1)
            val scale = json.getInt("textScale"); val inset = json.getInt("safeInset")
            require(scale in listOf(100, 125, 150, 175, 200) && inset in listOf(0, 16, 32, 48))
            return TvDisplaySettings(scale, inset, json.optBoolean("reduceMotion"), json.optBoolean("lowPower"),
                json.optBoolean("compact", true), json.optBoolean("posterWall", true),
                season = TvThemeId.fromId(json.optString("season")),
                autoDayNight = json.optBoolean("autoDayNight", false))
        }
    }
}

internal data class TvControlInsets(val horizontal: Float, val vertical: Float)

/** 保留原水平留白的 1/4（且不低于 8dp 防焦点 1.05x 缩放裁切），最大化释放大屏显示区域。 */
internal fun tvCompactHorizontalInset(insets: TvControlInsets): Float =
    (insets.horizontal * 0.25f).coerceAtLeast(8f)

internal fun televisionCardWidth(base: Float, textScale: Int): Float = base * (textScale / 100f).coerceIn(1f, 2f)
internal fun watchProgress(position: Long, duration: Long): Float? =
    if (duration <= 0) null else (position.coerceAtLeast(0).toDouble() / duration).coerceIn(0.0, 1.0).toFloat()

internal data class HomeResume(val media: Media, val episode: Episode, val line: String)
/** Only promise one-click playback when both identity and an enabled source are still valid. */
internal fun homeResume(history: History, sources: List<Source>, enabledOrigins: Set<String>): HomeResume? {
    if (history.media.domain != "vod") return null
    if (history.media.sourceId !in setOf("local", "nas", "webdav")) {
        val source = sources.firstOrNull { it.id == history.media.sourceId } ?: return null
        if (!source.enabled || !source.supported || source.origin !in enabledOrigins) return null
    }
    val (lineIndex, episodeIndex) = resumeSelection(history.media, history)
    val line = history.media.lines.getOrNull(lineIndex) ?: return null
    val episode = line.episodes.getOrNull(episodeIndex)?.takeIf { it.url.isNotBlank() } ?: return null
    return HomeResume(history.media, episode, line.name)
}

internal enum class RootBackAction { CLOSE_DETAIL, FOCUS_NAVIGATION, GO_HOME, SYSTEM }
internal fun rootBackAction(detail: Boolean, navigationFocused: Boolean, home: Boolean): RootBackAction = when {
    detail -> RootBackAction.CLOSE_DETAIL
    !navigationFocused -> RootBackAction.FOCUS_NAVIGATION
    !home -> RootBackAction.GO_HOME
    else -> RootBackAction.SYSTEM
}

internal enum class TouchRootBackAction { CLOSE_DETAIL, COLLAPSE_RAIL, GO_HOME, SYSTEM }
internal fun touchRootBackAction(detail: Boolean, railExpanded: Boolean, home: Boolean): TouchRootBackAction = when {
    detail -> TouchRootBackAction.CLOSE_DETAIL
    railExpanded -> TouchRootBackAction.COLLAPSE_RAIL
    !home -> TouchRootBackAction.GO_HOME
    else -> TouchRootBackAction.SYSTEM
}

/** 触控模式或非电视设备（平板/手机）上，选定左侧模块或点击右侧区域后应自动收回悬浮侧栏。 */
internal fun shouldAutoCollapseRailOnSelect(television: Boolean, isTouchMode: Boolean): Boolean =
    !television || isTouchMode
internal enum class PlayerBackLayer { PANEL, PREVIEW, CONTROLS, EXIT }
internal fun playerBackLayer(panel: Boolean, preview: Boolean, controls: Boolean) = when {
    panel -> PlayerBackLayer.PANEL; preview -> PlayerBackLayer.PREVIEW; controls -> PlayerBackLayer.CONTROLS; else -> PlayerBackLayer.EXIT
}

internal enum class LatencyTier(val label: String) {
    FAST("极速"),
    MODERATE("良好"),
    SLOW("较慢"),
}

/** 线路测速延迟分级：<300ms 极速，300–1000ms 良好，>1000ms 或无样本为较慢。 */
internal fun classifyLatencyTier(firstByteMs: Long?): LatencyTier = when {
    firstByteMs == null || firstByteMs < 0L -> LatencyTier.SLOW
    firstByteMs < 300L -> LatencyTier.FAST
    firstByteMs <= 1000L -> LatencyTier.MODERATE
    else -> LatencyTier.SLOW
}

/** 清理第三方源名前导杂乱彩色 Emoji/装饰符号，仅用于展示层，若清理后为空则回退原名。 */
internal fun cleanSourceTitleForDisplay(raw: String): String {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return ""
    var i = 0
    while (i < trimmed.length) {
        val cp = trimmed.codePointAt(i)
        val count = Character.charCount(cp)
        val isDecorativePrefix =
            cp in 0x1F300..0x1FAFF || // Pictographs, Emoticons, Transport, Symbols
            cp in 0x2600..0x27BF ||   // Misc symbols & Dingbats
            cp in 0x2B00..0x2BFF ||   // Misc symbols and arrows (incl. ⭕ U+2B55)
            cp in 0x2300..0x23FF ||   // Misc technical
            cp == 0xFE0F || cp == 0xFE0E || cp == 0x200D || cp == 0x20E3 || // VS16 / ZWJ / Keycap
            cp in 0x1F1E6..0x1F1FF || // Regional indicators
            cp == 0x00A9 || cp == 0x00AE || cp == 0x2122 ||
            Character.isWhitespace(cp)
        if (!isDecorativePrefix) break
        i += count
    }
    val cleaned = trimmed.substring(i).trimStart('|', '｜', '·', '-', '—', '/', ' ', '\u3000')
    return cleaned.ifBlank { trimmed }
}
