package com.freedesk.tv

import org.json.JSONObject

internal enum class TvSeason(val id: String, val title: String, val label: String) {
    SPRING("spring", "青岚初醒", "春"), SUMMER("summer", "沧海长昼", "夏"),
    AUTUMN("autumn", "琥珀暮影", "秋"), WINTER("winter", "霜月银幕", "冬");

    companion object {
        fun fromId(id: String?) = entries.firstOrNull { it.id == id } ?: AUTUMN
    }
}

internal data class TvDisplaySettings(val textScale: Int = 100, val safeInset: Int = 0,
    val reduceMotion: Boolean = false, val lowPower: Boolean = false, val compact: Boolean = true,
    val posterWall: Boolean = true, val effectiveFontScale: Float = textScale / 100f, val layoutWidth: Float = 1280f,
    val television: Boolean = false, val season: TvSeason = TvSeason.AUTUMN, val layoutHeight: Float = 720f) {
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
        .put("season", season.id)
    companion object {
        fun from(json: JSONObject): TvDisplaySettings {
            require(json.getInt("schema") == 1)
            val scale = json.getInt("textScale"); val inset = json.getInt("safeInset")
            require(scale in listOf(100, 125, 150, 175, 200) && inset in listOf(0, 16, 32, 48))
            return TvDisplaySettings(scale, inset, json.optBoolean("reduceMotion"), json.optBoolean("lowPower"),
                json.optBoolean("compact", true), json.optBoolean("posterWall", true), season = TvSeason.fromId(json.optString("season")))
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
internal enum class PlayerBackLayer { PANEL, PREVIEW, CONTROLS, EXIT }
internal fun playerBackLayer(panel: Boolean, preview: Boolean, controls: Boolean) = when {
    panel -> PlayerBackLayer.PANEL; preview -> PlayerBackLayer.PREVIEW; controls -> PlayerBackLayer.CONTROLS; else -> PlayerBackLayer.EXIT
}
