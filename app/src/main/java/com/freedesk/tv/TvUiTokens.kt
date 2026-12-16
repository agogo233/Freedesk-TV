package com.freedesk.tv

import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.sp
import androidx.tv.material3.LocalContentColor
import androidx.tv.material3.LocalTextStyle
import androidx.tv.material3.Text

@Immutable internal class TvPalette(
    val isDark: Boolean,
    val isGlass: Boolean,
    val background: Color,
    val surface: Color,
    val raised: Color,
    val text: Color,
    val secondary: Color,
    val accent: Color,
    val accentEnd: Color,
    val onAccent: Color,
    val focus: Color,
    val outline: Color,
    val subtleOutline: Color,
    val focusedSurface: Color,
    val rimTop: Color,
    val rimBottom: Color,
    val scrimOverlay: Color,
    val success: Color,
    val warning: Color,
    val error: Color,
    val info: Color,
    val surfaceCardBrush: Brush,
    val focusedCardBrush: Brush,
    val focusRimBrush: Brush,
    val subtleRimBrush: Brush,
    val focusRingStroke: Color,
) {
    val accentBrush = Brush.horizontalGradient(listOf(accent, accentEnd))
    // 黑金曜石未聚焦主按钮退为「深熔古铜琥珀玻璃 + 暖金字」，绝不与唯一焦点实金底撞色；浅色主题保持原样
    val primaryIdleText: Color = if (isDark) Color(0xFFF8DDA0) else onAccent
    val primaryIdleBrush = if (isDark) {
        Brush.horizontalGradient(listOf(Color(0xFF60451E).copy(alpha = 0.72f), Color(0xFF422F14).copy(alpha = 0.66f)))
    } else {
        Brush.horizontalGradient(listOf(accent.copy(alpha = 0.92f), accentEnd.copy(alpha = 0.90f)))
    }
    val backgroundBrush = if (isDark) {
        Brush.linearGradient(listOf(raised, background, background))
    } else {
        Brush.linearGradient(listOf(surface, background, background))
    }
    // 播放器 OSD 永远保持独立影院深色线性渐变，绝不因浅色主题出现刺眼白条
    val playerScrim = Brush.verticalGradient(listOf(Color.Black.copy(alpha = 0.72f), Color(0xFF100E0C).copy(alpha = 0.95f)))
    // 四态视觉彻底解耦：黑金已选定态改用低饱和古铜烟灰与克制细边，完全让出焦点 C 位；浅色主题保持原样
    val selectedSurface = lerp(surface, accent, if (isDark) 0.14f else 0.12f)
    val selectedBorder = if (isDark) Color(0xFFB69052).copy(alpha = 0.34f) else accent.copy(alpha = 0.42f)
    val selectedCardBrush: Brush = if (isGlass) {
        if (isDark) {
            Brush.linearGradient(
                listOf(Color(0xFF403426).copy(alpha = 0.56f), Color(0xFF2A2219).copy(alpha = 0.48f))
            )
        } else {
            Brush.linearGradient(
                listOf(
                    selectedSurface.copy(alpha = 0.88f),
                    lerp(surface, accent, 0.08f).copy(alpha = 0.82f),
                )
            )
        }
    } else {
        SolidColor(selectedSurface)
    }
    val dialogCardBrush: Brush = if (isGlass) {
        if (isDark) Brush.linearGradient(listOf(Color(0xFF241E18).copy(alpha = 0.94f), Color(0xFF16120E).copy(alpha = 0.90f)))
        else Brush.linearGradient(listOf(Color(0xFFFAFCFF).copy(alpha = 0.99f), Color(0xFFF0F5FC).copy(alpha = 0.98f)))
    } else SolidColor(raised)
    val drawerCardBrush: Brush = if (isGlass && isDark) {
        Brush.linearGradient(listOf(Color(0xFF1E1914).copy(alpha = 0.94f), Color(0xFF120F0C).copy(alpha = 0.90f)))
    } else if (isDark) {
        SolidColor(raised)
    } else {
        Brush.linearGradient(listOf(Color(0xFF1E1914).copy(alpha = 0.95f), Color(0xFF120F0C).copy(alpha = 0.91f)))
    }
    val railCollapsedBrush: Brush = if (isGlass) {
        if (isDark) Brush.verticalGradient(listOf(Color(0xFF2E261F).copy(alpha = 0.58f), Color(0xFF1C1712).copy(alpha = 0.50f)))
        else Brush.verticalGradient(listOf(Color.White.copy(alpha = 0.84f), Color(0xFFEDF4FB).copy(alpha = 0.78f)))
    } else SolidColor(surface)
    private val railExpandedOpacity = tvExpandedRailOpacity(isDark, isGlass)
    val railExpandedBrush: Brush = if (isGlass) {
        if (isDark) Brush.verticalGradient(listOf(Color(0xFF1F1A14).copy(alpha = railExpandedOpacity.topAlpha), Color(0xFF14110D).copy(alpha = railExpandedOpacity.bottomAlpha)))
        else Brush.verticalGradient(listOf(Color(0xFFFBFCFE).copy(alpha = railExpandedOpacity.topAlpha), Color(0xFFEEF4FA).copy(alpha = railExpandedOpacity.bottomAlpha)))
    } else SolidColor(raised)
    val railExpandedRimBrush: Brush = if (isGlass) {
        if (isDark) Brush.linearGradient(listOf(Color(0xFFFFF3D1).copy(alpha = 0.34f), Color(0xFFFFF3D1).copy(alpha = 0.14f)))
        else Brush.linearGradient(listOf(Color(0xFF9FBAD4).copy(alpha = 0.72f), Color(0xFFB8D0E8).copy(alpha = 0.48f)))
    } else SolidColor(outline)
    val railExpandedShadowBrush: Brush = Brush.horizontalGradient(
        listOf(
            (if (isDark) Color.Black else Color(0xFF0F1B2B)).copy(alpha = if (isDark) 0.42f else 0.18f),
            Color.Transparent,
        )
    )
    val railExpandedScrimColor: Color = (if (isDark) Color.Black else Color(0xFF0F1B2B)).copy(alpha = railExpandedOpacity.scrimAlpha)
    val focusFill = accent
    val focusBorderWhite = focusRingStroke
    val dialogDimAmount = if (isDark) 0.56f else 0.48f
    // 预计算静态 SolidColor / Brush，避免 TvAction / TvSurfaceCard / TvSettingRow / ThemeSwatch 每次重组重复分配
    val surfaceSolidBrush: Brush = SolidColor(surface)
    val focusedSolidBrush: Brush = SolidColor(focusedSurface)
    val raisedSolidBrush: Brush = SolidColor(raised)
    val outlineSolidBrush: Brush = SolidColor(outline)
    val subtleOutlineSolidBrush: Brush = SolidColor(subtleOutline)
    val selectedBorderBrush: Brush = SolidColor(selectedBorder)
    val disabledSurfaceBrush: Brush = SolidColor(surface.copy(alpha = 0.40f))
    val transparentBrush: Brush = SolidColor(Color.Transparent)
    val tabSelectedBgBrush: Brush = SolidColor(accent.copy(alpha = if (isDark) 0.16f else 0.10f))
    val tabSelectedBorderBrush: Brush = SolidColor(accent.copy(alpha = 0.35f))
    val primaryRimBrush: Brush = if (isDark) SolidColor(Color(0xFFE5B358).copy(alpha = 0.58f)) else SolidColor(rimTop.copy(alpha = 0.40f))
    val focusedPressedBrush: Brush = SolidColor(lerp(accent, if (isDark) Color.White else Color.Black, 0.18f))
}

private fun solidSeasonPalette(
    background: Color,
    surface: Color,
    raised: Color,
    focusedSurface: Color,
    text: Color,
    secondary: Color,
    accent: Color,
    accentEnd: Color,
    outline: Color,
    subtleOutline: Color,
    success: Color,
    warning: Color,
    error: Color,
    info: Color,
): TvPalette = TvPalette(
    isDark = false,
    isGlass = false,
    background = background,
    surface = surface,
    raised = raised,
    text = text,
    secondary = secondary,
    accent = accent,
    accentEnd = accentEnd,
    onAccent = Color.White,
    focus = accent,
    outline = outline,
    subtleOutline = subtleOutline,
    focusedSurface = focusedSurface,
    rimTop = outline,
    rimBottom = subtleOutline,
    scrimOverlay = Color.Transparent,
    success = success,
    warning = warning,
    error = error,
    info = info,
    surfaceCardBrush = SolidColor(surface),
    focusedCardBrush = SolidColor(focusedSurface),
    focusRimBrush = SolidColor(accent),
    subtleRimBrush = SolidColor(subtleOutline),
    focusRingStroke = text,
)

private val themePalettes: Map<TvThemeId, TvPalette> = mapOf(
    // 1. 黑金曜石 · Obsidian Amber（深色液态玻璃旗舰 · 降黑 30% 通透暖烟玻璃 + 象牙铂金高辨识焦点）
    TvThemeId.OBSIDIAN_AMBER to TvPalette(
        isDark = true,
        isGlass = true,
        background = Color(0xFF120F0C),
        surface = Color(0xFF231D17),
        raised = Color(0xFF2E261E),
        text = Color(0xFFF7F4EE),
        secondary = Color(0xFFDDD4C5),
        accent = Color(0xFFF0B84B),
        accentEnd = Color(0xFFD4942E),
        onAccent = Color(0xFF140E05),
        focus = Color(0xFFFFFDF7),
        outline = Color(0xFF473D32),
        subtleOutline = Color(0xFF332B23),
        focusedSurface = Color(0xFF3A3024),
        rimTop = Color(0xFFFFF3D1).copy(alpha = 0.30f),
        rimBottom = Color.White.copy(alpha = 0.08f),
        scrimOverlay = Color(0xFF14100C).copy(alpha = 0.24f),
        success = Color(0xFF4ADE80),
        warning = Color(0xFFFBBF24),
        error = Color(0xFFF87171),
        info = Color(0xFF7DD3FC),
        surfaceCardBrush = Brush.linearGradient(
            listOf(Color(0xFF302820).copy(alpha = 0.56f), Color(0xFF1E1914).copy(alpha = 0.48f))
        ),
        focusedCardBrush = Brush.linearGradient(
            listOf(Color(0xFF483A2A).copy(alpha = 0.76f), Color(0xFF2E251B).copy(alpha = 0.68f))
        ),
        focusRimBrush = Brush.linearGradient(
            listOf(Color(0xFFFFFDF7), Color(0xFFFFE69C), Color(0xFFFFF5D6))
        ),
        subtleRimBrush = Brush.linearGradient(
            listOf(Color(0xFFFFF3D1).copy(alpha = 0.28f), Color.White.copy(alpha = 0.08f))
        ),
        focusRingStroke = Color(0xFFFFFDF7),
    ),
    // 2. 晴空棱镜 · Liquid Glass（浅色液态玻璃旗舰 · 日间亮室）
    TvThemeId.LIQUID_GLASS to TvPalette(
        isDark = false,
        isGlass = true,
        background = Color(0xFFE6EEF5),
        surface = Color(0xFFF7FAFD),
        raised = Color(0xFFFFFFFF),
        text = Color(0xFF111827),
        secondary = Color(0xFF334155),
        accent = Color(0xFF1565C0),
        accentEnd = Color(0xFF2B7DE9),
        onAccent = Color.White,
        focus = Color(0xFF1565C0),
        outline = Color(0xFFB8CDE0),
        subtleOutline = Color(0xFFD1DFEC),
        focusedSurface = Color(0xFFEDF5FC),
        rimTop = Color.White.copy(alpha = 0.92f),
        rimBottom = Color(0xFFB8D0E8).copy(alpha = 0.45f),
        scrimOverlay = Color.White.copy(alpha = 0.10f),
        success = Color(0xFF1F7A4C),
        warning = Color(0xFFB45309),
        error = Color(0xFFC9372C),
        info = Color(0xFF1D4ED8),
        surfaceCardBrush = Brush.linearGradient(
            listOf(Color.White.copy(alpha = 0.82f), Color(0xFFEDF4FB).copy(alpha = 0.76f))
        ),
        focusedCardBrush = Brush.linearGradient(
            listOf(Color.White.copy(alpha = 0.95f), Color(0xFFE9F3FD).copy(alpha = 0.90f))
        ),
        focusRimBrush = Brush.linearGradient(
            listOf(Color(0xFF1565C0), Color(0xFF2B7DE9))
        ),
        subtleRimBrush = Brush.linearGradient(
            listOf(Color.White.copy(alpha = 0.92f), Color(0xFFB8D0E8).copy(alpha = 0.55f))
        ),
        focusRingStroke = Color(0xFF0C2D59),
    ),
    // 3. 霜月银幕（冬 · 极简纯色）
    TvThemeId.WINTER to solidSeasonPalette(
        background = Color(0xFFEDF1F6),
        surface = Color(0xFFF8FAFC),
        raised = Color(0xFFFFFFFF),
        focusedSurface = Color(0xFFE4ECF5),
        text = Color(0xFF132033),
        secondary = Color(0xFF4B5B70),
        accent = Color(0xFF1E3A5F),
        accentEnd = Color(0xFF2D5282),
        outline = Color(0xFFCBD5E1),
        subtleOutline = Color(0xFFD8E1EC),
        success = Color(0xFF1F7A4C),
        warning = Color(0xFFB45309),
        error = Color(0xFFC53030),
        info = Color(0xFF1D4ED8),
    ),
    // 4. 青岚初醒（春 · 极简纯色）
    TvThemeId.SPRING to solidSeasonPalette(
        background = Color(0xFFEEF5F1),
        surface = Color(0xFFF8FBF9),
        raised = Color(0xFFFFFFFF),
        focusedSurface = Color(0xFFE3F1E9),
        text = Color(0xFF12241B),
        secondary = Color(0xFF445E51),
        accent = Color(0xFF1B7A46),
        accentEnd = Color(0xFF259457),
        outline = Color(0xFFC5DBD0),
        subtleOutline = Color(0xFFD5E6DD),
        success = Color(0xFF157347),
        warning = Color(0xFFA16207),
        error = Color(0xFFC53030),
        info = Color(0xFF0F766E),
    ),
    // 5. 生如夏花（夏 · 极简纯色）
    TvThemeId.SUMMER to solidSeasonPalette(
        background = Color(0xFFF7F0F1),
        surface = Color(0xFFFCF9FA),
        raised = Color(0xFFFFFFFF),
        focusedSurface = Color(0xFFF7E8EB),
        text = Color(0xFF2A161B),
        secondary = Color(0xFF644B51),
        accent = Color(0xFFB84255),
        accentEnd = Color(0xFFCF586B),
        outline = Color(0xFFE2CDD1),
        subtleOutline = Color(0xFFECDCDE),
        success = Color(0xFF1F7A4C),
        warning = Color(0xFFB45309),
        error = Color(0xFFB91C1C),
        info = Color(0xFF1D4ED8),
    ),
    // 6. 琥珀暮影（秋 · 极简纯色）
    TvThemeId.AUTUMN to solidSeasonPalette(
        background = Color(0xFFF6F2EA),
        surface = Color(0xFFFCFBF7),
        raised = Color(0xFFFFFFFF),
        focusedSurface = Color(0xFFF5EBD9),
        text = Color(0xFF261D12),
        secondary = Color(0xFF5F5242),
        accent = Color(0xFF9A5B0A),
        accentEnd = Color(0xFFB86F12),
        outline = Color(0xFFDDD3C2),
        subtleOutline = Color(0xFFE7DFD2),
        success = Color(0xFF1F7A4C),
        warning = Color(0xFF9A5B0A),
        error = Color(0xFFC53030),
        info = Color(0xFF1D4ED8),
    ),
)

internal val TvThemeId.palette: TvPalette get() = themePalettes.getValue(this)
internal val LocalTvPalette = staticCompositionLocalOf { TvThemeId.OBSIDIAN_AMBER.palette }

internal val Back: Color @Composable @ReadOnlyComposable get() = LocalTvPalette.current.background
internal val Surface: Color @Composable @ReadOnlyComposable get() = LocalTvPalette.current.surface
internal val Raised: Color @Composable @ReadOnlyComposable get() = LocalTvPalette.current.raised
internal val Ink: Color @Composable @ReadOnlyComposable get() = LocalTvPalette.current.text
internal val Muted: Color @Composable @ReadOnlyComposable get() = LocalTvPalette.current.secondary
internal val Amber: Color @Composable @ReadOnlyComposable get() = LocalTvPalette.current.accent
internal val OnAccent: Color @Composable @ReadOnlyComposable get() = LocalTvPalette.current.onAccent
internal val FocusOutline: Color @Composable @ReadOnlyComposable get() = LocalTvPalette.current.focus
internal val FocusedSurface: Color @Composable @ReadOnlyComposable get() = LocalTvPalette.current.focusedSurface
internal val ControlOutline: Color @Composable @ReadOnlyComposable get() = LocalTvPalette.current.outline
internal val SelectedSurface: Color @Composable @ReadOnlyComposable get() = LocalTvPalette.current.selectedSurface
internal val SelectedBorder: Color @Composable @ReadOnlyComposable get() = LocalTvPalette.current.selectedBorder
internal val SubtleOutline: Color @Composable @ReadOnlyComposable get() = LocalTvPalette.current.subtleOutline
internal val FocusFill: Color @Composable @ReadOnlyComposable get() = LocalTvPalette.current.focusFill
internal val Success: Color @Composable @ReadOnlyComposable get() = LocalTvPalette.current.success
internal val WarningText: Color @Composable @ReadOnlyComposable get() = LocalTvPalette.current.warning
internal val ErrorText: Color @Composable @ReadOnlyComposable get() = LocalTvPalette.current.error
internal val InfoText: Color @Composable @ReadOnlyComposable get() = LocalTvPalette.current.info
internal val TvNavShape = RoundedCornerShape(10.dp)
internal val TvButtonShape = RoundedCornerShape(12.dp)
internal val TvChipShape = RoundedCornerShape(20.dp)
internal val TvCardShape = RoundedCornerShape(12.dp)
internal val TvPanelShape = RoundedCornerShape(14.dp)
internal val TvPillShape8 = RoundedCornerShape(8.dp)
internal val TvBadgeShape7 = RoundedCornerShape(7.dp)
internal val TvDialogShape18 = RoundedCornerShape(18.dp)
internal val TvDrawerShape = RoundedCornerShape(topStart = 18.dp, bottomStart = 18.dp)

/** 播放器内 OSD 与 5 大抽屉统一影院暗色覆层：浅色主题下自动锁定黑金曜石深色色板，防止白光刺眼。 */
@Composable
internal fun PlayerCinemaOverlay(content: @Composable () -> Unit) {
    val current = LocalTvPalette.current
    val cinemaPalette = if (current.isDark) current else TvThemeId.OBSIDIAN_AMBER.palette
    CompositionLocalProvider(
        LocalTvPalette provides cinemaPalette,
        LocalContentColor provides cinemaPalette.text,
        content = content,
    )
}

/** Android TV 标准 Pivot 锚定滚动：保持焦点位于视口 18% 舒适区，避免顶到边缘才突兀跳滚。 */
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
internal object TvPivotBringIntoViewSpec : androidx.compose.foundation.gestures.BringIntoViewSpec {
    override fun calculateScrollDistance(offset: Float, size: Float, containerSize: Float): Float {
        if (containerSize <= 0f || size >= containerSize) return 0f
        val pivot = (containerSize * 0.18f).coerceAtMost((containerSize - size) * 0.5f).coerceAtLeast(0f)
        val trailing = offset + size
        val maxOffset = containerSize - pivot
        return when {
            offset < pivot -> offset - pivot
            trailing > maxOffset -> trailing - maxOffset
            else -> 0f
        }
    }
}

internal object TvMotion {
    const val button = 60; const val press = 50
    const val enter = 0; const val exit = 0
}

internal fun Modifier.tvControlPadding(display: TvDisplaySettings): Modifier {
    val insets = display.controlInsets()
    return padding(horizontal = tvCompactHorizontalInset(insets).dp, vertical = insets.vertical.dp)
}

internal data class TvGridColumns(val minSize: Dp, val maximum: Int, val maxSize: Dp = Dp.Infinity) : GridCells {
    override fun Density.calculateCrossAxisCellSizes(availableSize: Int, spacing: Int): List<Int> {
        val columns = ((availableSize + spacing) / (minSize.roundToPx().coerceAtLeast(1) + spacing)).coerceIn(1, maximum)
        val sizes = with(GridCells.Fixed(columns)) { calculateCrossAxisCellSizes(availableSize, spacing) }
        if (maxSize == Dp.Infinity) return sizes
        val limit = maxSize.roundToPx()
        return sizes.map { it.coerceAtMost(limit) }
    }
}

/** 统一参数化 TV 表面卡片：零实时模糊、drawWithContent 内描边零布局抖动、全系 API 21 兼容。 */
@Composable
internal fun TvSurfaceCard(
    focused: Boolean = false,
    modifier: Modifier = Modifier,
    selected: Boolean = false,
    cornerRadius: Dp = 14.dp,
    content: @Composable BoxScope.() -> Unit,
) {
    val palette = LocalTvPalette.current
    val display = LocalTvDisplay.current
    val staticMotion = LocalReduceMotion.current
    val shape = remember(cornerRadius) {
        when (cornerRadius) {
            14.dp -> TvPanelShape
            12.dp -> TvCardShape
            18.dp -> TvDialogShape18
            else -> RoundedCornerShape(cornerRadius)
        }
    }
    val scale = if (focused && !staticMotion) 1.035f else 1.0f
    val cardBrush = when {
        display.lowPower && focused -> palette.focusedSolidBrush
        display.lowPower && selected -> palette.selectedCardBrush
        display.lowPower -> palette.surfaceSolidBrush
        focused -> palette.focusedCardBrush
        selected -> palette.selectedCardBrush
        else -> palette.surfaceCardBrush
    }

    Box(
        modifier = modifier
            .graphicsLayer {
                scaleX = scale
                scaleY = scale
            }
            .clip(shape)
            .background(brush = cardBrush)
            .drawWithContent {
                drawContent()
                val strokePx = (if (focused) 2.5.dp else 1.2.dp).toPx()
                val inset = strokePx / 2f
                val radiusPx = (cornerRadius - if (focused) 1.dp else 0.dp).toPx().coerceAtLeast(0f)
                drawRoundRect(
                    brush = when {
                        focused -> palette.focusRimBrush
                        selected -> palette.selectedBorderBrush
                        else -> palette.subtleRimBrush
                    },
                    topLeft = Offset(inset, inset),
                    size = Size(size.width - strokePx, size.height - strokePx),
                    cornerRadius = CornerRadius(radiusPx, radiusPx),
                    style = Stroke(width = strokePx),
                )
            },
        content = content,
    )
}

/** 统一居中弹窗拟态玻璃容器：18dp 圆角 + 半透明烟熏渐变 + 1.2dp 左上金光折射边，低配自动回退实底。 */
@Composable
internal fun TvGlassDialogSurface(
    modifier: Modifier = Modifier,
    cornerRadius: Dp = 18.dp,
    content: @Composable BoxScope.() -> Unit,
) {
    val palette = LocalTvPalette.current
    val lowPower = LocalTvDisplay.current.lowPower
    val shape = remember(cornerRadius) {
        if (cornerRadius == 18.dp) TvDialogShape18 else RoundedCornerShape(cornerRadius)
    }
    val dialogBg = remember(lowPower, palette) {
        when {
            lowPower -> palette.raisedSolidBrush
            palette.isDark -> Brush.linearGradient(listOf(Color(0xF2221B14), Color(0xEE14110D)))
            else -> SolidColor(palette.raised.copy(alpha = 0.94f))
        }
    }
    Box(
        modifier = modifier
            .clip(shape)
            .background(brush = dialogBg)
            .drawWithContent {
                drawContent()
                val strokePx = 1.2.dp.toPx()
                val inset = strokePx / 2f
                val radiusPx = cornerRadius.toPx().coerceAtLeast(0f)
                drawRoundRect(
                    brush = if (lowPower) palette.outlineSolidBrush else palette.subtleRimBrush,
                    topLeft = Offset(inset, inset),
                    size = Size(size.width - strokePx, size.height - strokePx),
                    cornerRadius = CornerRadius(radiusPx, radiusPx),
                    style = Stroke(width = strokePx),
                )
            },
        content = content,
    )
}

/** 统一播放器右侧影院抽屉玻璃容器：左圆角 TvDrawerShape + 烟熏暗色玻璃渐变 + 折射细边。 */
@Composable
internal fun TvGlassDrawerSurface(
    modifier: Modifier = Modifier,
    content: @Composable BoxScope.() -> Unit,
) {
    val palette = LocalTvPalette.current
    val lowPower = LocalTvDisplay.current.lowPower
    val drawerBg = remember(lowPower, palette) {
        if (lowPower) SolidColor(palette.raised)
        else if (palette.isDark) Brush.linearGradient(listOf(Color(0xF0241D16), Color(0xEB15120E)))
        else palette.drawerCardBrush
    }
    Box(
        modifier = modifier
            .clip(TvDrawerShape)
            .background(brush = drawerBg)
            .border(1.2.dp, if (lowPower) SolidColor(palette.subtleOutline) else palette.subtleRimBrush, TvDrawerShape),
        content = content,
    )
}

/** 紧凑玻璃/语义徽章胶囊：用于画质、计数、状态、延迟、格式与已应用标签。 */
@Composable
internal fun TvBadgePill(
    text: String,
    modifier: Modifier = Modifier,
    tint: Color = Amber,
    solidTint: Boolean = false,
) {
    val palette = LocalTvPalette.current
    val bg = if (solidTint) tint.copy(alpha = if (palette.isDark) 0.24f else 0.14f)
    else palette.surface.copy(alpha = if (palette.isDark) 0.72f else 0.85f)
    val borderColor = if (solidTint) tint.copy(alpha = 0.55f) else palette.outline.copy(alpha = 0.65f)
    Box(
        modifier = modifier
            .clip(TvPillShape8)
            .background(bg)
            .border(1.dp, borderColor, TvPillShape8)
            .padding(horizontal = 8.dp, vertical = 3.dp),
        contentAlignment = Alignment.Center,
    ) {
        TvLabel(text, color = tint, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

/** 统一拟态玻璃设置行：左标题 + 可选 14sp 说明，右等宽值胶囊/开关，防流光穿字与布局错位。 */
@Composable
internal fun TvSettingRow(
    title: String,
    valueText: String,
    modifier: Modifier = Modifier,
    supportingText: String = "",
    active: Boolean = false,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    var focused by remember { mutableStateOf(false) }
    val showFocus = focused && LocalWindowInfo.current.isWindowFocused
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val palette = LocalTvPalette.current
    val lowPower = LocalTvDisplay.current.lowPower
    val staticMotion = LocalReduceMotion.current
    val bgBrush = when {
        !enabled -> palette.disabledSurfaceBrush
        showFocus && pressed -> palette.focusedPressedBrush
        showFocus -> palette.accentBrush
        lowPower && active -> palette.selectedCardBrush
        lowPower -> palette.surfaceSolidBrush
        active -> palette.selectedCardBrush
        else -> palette.surfaceCardBrush
    }
    val titleColor = if (!enabled) Muted.copy(alpha = 0.45f) else if (showFocus) palette.onAccent else Ink
    val subColor = if (!enabled) Muted.copy(alpha = 0.40f) else if (showFocus) palette.onAccent.copy(alpha = 0.82f) else Muted
    val pillBg = when {
        showFocus -> palette.onAccent.copy(alpha = 0.16f)
        active -> palette.accent.copy(alpha = if (palette.isDark) 0.22f else 0.14f)
        else -> palette.raised.copy(alpha = if (palette.isDark) 0.72f else 0.90f)
    }
    val pillText = if (showFocus) palette.onAccent else if (active) Amber else Ink
    Row(
        modifier = modifier
            .fillMaxWidth()
            .graphicsLayer {
                val s = if (showFocus && !staticMotion) 1.015f else 1f
                scaleX = s
                scaleY = s
            }
            .onFocusChanged { focused = it.isFocused }
            .clip(TvCardShape)
            .background(brush = bgBrush)
            .drawWithContent {
                drawContent()
                val strokePx = (if (showFocus) 2.5.dp else 1.2.dp).toPx()
                val inset = strokePx / 2f
                val radiusPx = 12.dp.toPx()
                drawRoundRect(
                    brush = when {
                        showFocus -> palette.focusRimBrush
                        active -> palette.selectedBorderBrush
                        else -> palette.subtleRimBrush
                    },
                    topLeft = Offset(inset, inset),
                    size = Size(size.width - strokePx, size.height - strokePx),
                    cornerRadius = CornerRadius(radiusPx, radiusPx),
                    style = Stroke(width = strokePx),
                )
            }
            .clickable(interactionSource = interaction, indication = null, enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(title, color = titleColor, fontSize = 17.sp, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (supportingText.isNotBlank()) {
                TvLabel(supportingText, color = subColor, fontSize = 13.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
        }
        Box(
            Modifier
                .clip(TvPillShape8)
                .background(pillBg)
                .border(1.dp, if (showFocus) palette.onAccent.copy(alpha = 0.35f) else if (active) Amber.copy(alpha = 0.55f) else palette.outline.copy(alpha = 0.65f), TvPillShape8)
                .padding(horizontal = 12.dp, vertical = 5.dp),
            contentAlignment = Alignment.Center,
        ) {
            TvLabel(valueText, color = pillText, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

/** Keep the TV text style while avoiding a layout callback on plain control labels. */
@Composable internal fun TvLabel(text: String, color: Color, fontSize: TextUnit,
    modifier: Modifier = Modifier,
    lineHeight: TextUnit = TextUnit.Unspecified, maxLines: Int = Int.MAX_VALUE, overflow: TextOverflow = TextOverflow.Clip) {
    BasicText(text, modifier = modifier, style = LocalTextStyle.current.merge(color = color, fontSize = fontSize, lineHeight = lineHeight),
        maxLines = maxLines, overflow = overflow)
}

@Composable internal fun ThemeSwatch(
    season: TvSeason,
    active: Boolean,
    enabled: Boolean,
    modifier: Modifier,
    onFocused: (() -> Unit)? = null,
    choose: () -> Unit,
) {
    val focusedState = remember { mutableStateOf(false) }
    val interaction = remember { MutableInteractionSource() }
    val previewPalette = season.palette
    val hostPalette = LocalTvPalette.current
    val windowInfo = LocalWindowInfo.current
    val staticMotion = LocalReduceMotion.current
    val lowPower = LocalTvDisplay.current.lowPower
    val baseSwatchBrush = when {
        lowPower && active -> hostPalette.selectedCardBrush
        lowPower -> hostPalette.surfaceSolidBrush
        active -> hostPalette.selectedCardBrush
        else -> hostPalette.surfaceCardBrush
    }
    Column(
        modifier
            .graphicsLayer {
                val showFocus = focusedState.value && windowInfo.isWindowFocused
                val scale = if (showFocus && !staticMotion) 1.03f else 1f
                scaleX = scale
                scaleY = scale
            }
            .onFocusChanged {
                focusedState.value = it.isFocused
                if (it.isFocused) onFocused?.invoke()
            }
            .semantics(mergeDescendants = true) { selected = active }
            .clip(TvCardShape)
            .background(brush = baseSwatchBrush)
            .drawWithContent {
                val showFocus = focusedState.value && windowInfo.isWindowFocused
                val radiusPx = 12.dp.toPx()
                if (showFocus) {
                    drawRoundRect(
                        brush = if (lowPower) hostPalette.focusedSolidBrush else hostPalette.focusedCardBrush,
                        cornerRadius = CornerRadius(radiusPx, radiusPx),
                    )
                }
                drawContent()
                val strokePx = (if (showFocus) 2.5.dp else 1.2.dp).toPx()
                val inset = strokePx / 2f
                drawRoundRect(
                    brush = if (showFocus) hostPalette.focusRimBrush else if (active) hostPalette.selectedBorderBrush else hostPalette.subtleRimBrush,
                    topLeft = Offset(inset, inset),
                    size = Size(size.width - strokePx, size.height - strokePx),
                    cornerRadius = CornerRadius(radiusPx, radiusPx),
                    style = Stroke(width = strokePx),
                )
            }
            .clickable(interactionSource = interaction, indication = null, enabled = enabled, role = Role.RadioButton, onClick = choose)
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        // 三段微缩色条：基底 / 卡片 / 主色与焦点色（加深外框边界，确保浅色中段辨识度）
        Row(
            Modifier.fillMaxWidth().height(26.dp).clip(TvBadgeShape7)
                .border(1.dp, hostPalette.outline, TvBadgeShape7)
        ) {
            Box(Modifier.weight(1.1f).fillMaxHeight().background(previewPalette.background))
            Box(Modifier.weight(1f).fillMaxHeight().background(previewPalette.surface))
            Box(Modifier.weight(1f).fillMaxHeight().background(previewPalette.accentBrush))
        }
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    season.title,
                    color = Ink,
                    fontSize = 17.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                if (active) {
                    TvBadgePill("已应用", tint = Amber, solidTint = true)
                }
            }
            TvLabel(
                text = if (season.isGlass) "${season.badge} · 柔雾流光背景" else "${season.badge} · 零背景图",
                color = Muted,
                fontSize = 13.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable internal fun PlayerHeading(title: String, format: String, position: Long, duration: Long) {
    val time = if (duration > 0) "${timeLabel(position.coerceIn(0, duration))} / ${timeLabel(duration)}" else ""
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val stacked = maxWidth < 480.dp || LocalTvDisplay.current.effectiveFontScale >= 1.5f
        if (stacked) {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(title, color = Ink, fontSize = 22.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    if (format.isNotEmpty()) Text(format, color = Muted, fontSize = 14.sp)
                    if (time.isNotEmpty()) Text(time, color = Ink, fontSize = 14.sp)
                }
            }
        } else {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(title, Modifier.weight(1f, fill = false), color = Ink, fontSize = 22.sp,
                        maxLines = 2, overflow = TextOverflow.Ellipsis)
                    if (format.isNotEmpty()) Text(format, color = Muted, fontSize = 14.sp)
                }
                if (time.isNotEmpty()) Text(time, color = Ink, fontSize = 14.sp)
            }
        }
    }
}

/** Shared controls drawn over the existing video surface. 升级为悬浮圆角暖烟拟态玻璃控制舱（对齐概念图 01/06）。 */
@Composable internal fun PlayerChrome(modifier: Modifier, visible: Boolean = true, safeInset: Int = LocalTvDisplay.current.safeInset, content: @Composable ColumnScope.() -> Unit) {
    val display = LocalTvDisplay.current
    val insets = display.copy(safeInset = safeInset).controlInsets()
    val static = LocalReduceMotion.current
    val currentPalette = LocalTvPalette.current
    val osdPalette = if (currentPalette.isDark) currentPalette else TvThemeId.OBSIDIAN_AMBER.palette
    val dockShape = RoundedCornerShape(22.dp)
    val dockBg = remember(static, osdPalette) {
        if (static) Brush.verticalGradient(listOf(osdPalette.surface, osdPalette.surface))
        else Brush.linearGradient(listOf(Color(0xBD302820), Color(0xA8181410)))
    }
    AnimatedVisibility(visible, modifier,
        enter = if (static) EnterTransition.None else fadeIn(tween(140)),
        exit = if (static) ExitTransition.None else fadeOut(tween(100))) {
        CompositionLocalProvider(
            LocalTvPalette provides osdPalette,
            LocalContentColor provides osdPalette.text,
        ) {
            Box(
                Modifier
                    .fillMaxWidth()
                    .background(Brush.verticalGradient(listOf(Color.Transparent, Color(0x7A0E0B08), Color(0xD80E0B08))))
                    .padding(
                        start = maxOf(22f, tvCompactHorizontalInset(insets)).dp,
                        end = maxOf(22f, tvCompactHorizontalInset(insets)).dp,
                        top = 18.dp,
                        bottom = maxOf(16f, insets.vertical).dp,
                    ),
            ) {
                Column(
                    Modifier
                        .fillMaxWidth()
                        .clip(dockShape)
                        .background(dockBg)
                        .border(1.dp, Color(0x3DFFF3D1), dockShape)
                        .heightIn(max = 460.dp)
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = 20.dp, vertical = 14.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    content = content,
                )
            }
        }
    }
}

@Composable internal fun StatusPanel(message: String, failed: Boolean = false, loading: Boolean = false) {
    TvSurfaceCard(focused = false, modifier = Modifier.fillMaxWidth(), cornerRadius = 14.dp) {
        Row(
            Modifier.fillMaxWidth().padding(16.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            val glyph = when {
                failed -> ActionGlyph.INFO
                loading -> ActionGlyph.REFRESH
                else -> ActionGlyph.CHECK
            }
            val tint = when {
                failed -> ErrorText
                loading -> Amber
                else -> InfoText
            }
            ActionIcon(glyph, tint)
            Text(message, color = if (failed) ErrorText else Ink, fontSize = 18.sp, modifier = Modifier.weight(1f))
        }
    }
}
