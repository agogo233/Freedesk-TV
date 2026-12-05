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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Text
import androidx.tv.material3.LocalTextStyle

@Immutable internal class TvPalette(
    val background: Color, val surface: Color, val raised: Color, val text: Color, val secondary: Color,
    val accent: Color, val accentEnd: Color, val focus: Color, val outline: Color, val focusedSurface: Color,
) {
    val accentBrush = Brush.horizontalGradient(listOf(accent, accentEnd))
    val backgroundBrush = Brush.linearGradient(listOf(raised, background, background))
    val playerScrim = Brush.verticalGradient(listOf(Color.Black.copy(alpha = .62f), surface.copy(alpha = .98f)))
    // 四态视觉彻底解耦：遥控焦点为全屏唯一「高饱和主题实底 + 3dp 纯白高亮外框」；
    // 已选定态采用克制深底 + 柔和细边 + 左侧色标，与当前遥控焦点绝不混淆。
    val selectedSurface = accent.copy(alpha = .14f)
    val selectedBorder = accent.copy(alpha = .48f)
    val subtleOutline = outline.copy(alpha = .36f)
    val focusFill = accent
    val focusBorderWhite = Color.White
}

private val seasonPalettes = mapOf(
    TvSeason.SPRING to TvPalette(Color(0xFF101815), Color(0xFF1D2923), Color(0xFF29382F), Color(0xFFF0F5EC), Color(0xFFB8C7BC),
        Color(0xFFA6D8AD), Color(0xFF83BE91), Color(0xFFE6FAE5), Color(0xFF6E8878), Color(0xFF30463B)),
    TvSeason.SUMMER to TvPalette(Color(0xFF0C191D), Color(0xFF162933), Color(0xFF203842), Color(0xFFEDFAFC), Color(0xFFB0C8CF),
        Color(0xFF74DED4), Color(0xFF56C1B9), Color(0xFFE3FCFF), Color(0xFF5C828C), Color(0xFF294651)),
    TvSeason.AUTUMN to TvPalette(Color(0xFF15120E), Color(0xFF24211D), Color(0xFF302C26), Color(0xFFF4EFE7), Color(0xFFBDB5A9),
        Color(0xFFE9BB72), Color(0xFFD99A43), Color(0xFFF4EFE7), Color(0xFF8A8073), Color(0xFF353029)),
    TvSeason.WINTER to TvPalette(Color(0xFF111621), Color(0xFF1D2736), Color(0xFF293649), Color(0xFFF3F6FC), Color(0xFFBCC7DA),
        Color(0xFFC5D8FF), Color(0xFFA3BCE9), Color(0xFFF1F5FF), Color(0xFF6F829D), Color(0xFF303F56)),
)
internal val TvSeason.palette get() = seasonPalettes.getValue(this)
internal val LocalTvPalette = staticCompositionLocalOf { TvSeason.AUTUMN.palette }

internal val Back: Color @Composable @ReadOnlyComposable get() = LocalTvPalette.current.background
internal val Surface: Color @Composable @ReadOnlyComposable get() = LocalTvPalette.current.surface
internal val Raised: Color @Composable @ReadOnlyComposable get() = LocalTvPalette.current.raised
internal val Ink: Color @Composable @ReadOnlyComposable get() = LocalTvPalette.current.text
internal val Muted: Color @Composable @ReadOnlyComposable get() = LocalTvPalette.current.secondary
internal val Amber: Color @Composable @ReadOnlyComposable get() = LocalTvPalette.current.accent
internal val FocusOutline: Color @Composable @ReadOnlyComposable get() = LocalTvPalette.current.focus
internal val FocusedSurface: Color @Composable @ReadOnlyComposable get() = LocalTvPalette.current.focusedSurface
internal val ControlOutline: Color @Composable @ReadOnlyComposable get() = LocalTvPalette.current.outline
internal val SelectedSurface: Color @Composable @ReadOnlyComposable get() = LocalTvPalette.current.selectedSurface
internal val SelectedBorder: Color @Composable @ReadOnlyComposable get() = LocalTvPalette.current.selectedBorder
internal val SubtleOutline: Color @Composable @ReadOnlyComposable get() = LocalTvPalette.current.subtleOutline
internal val FocusFill: Color @Composable @ReadOnlyComposable get() = LocalTvPalette.current.focusFill
internal val Success = Color(0xFF8FCC9A)
internal val ErrorText = Color(0xFFF29C95)
internal val InfoText = Color(0xFF9EC8ED)
internal val TvNavShape = RoundedCornerShape(10.dp)
internal val TvButtonShape = RoundedCornerShape(12.dp)
internal val TvChipShape = RoundedCornerShape(20.dp)
internal val TvCardShape = RoundedCornerShape(12.dp)
internal val TvPanelShape = RoundedCornerShape(14.dp)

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

/** Keep the TV text style while avoiding a layout callback on plain control labels. */
@Composable internal fun TvLabel(text: String, color: Color, fontSize: TextUnit,
    lineHeight: TextUnit = TextUnit.Unspecified, maxLines: Int = Int.MAX_VALUE, overflow: TextOverflow = TextOverflow.Clip) {
    BasicText(text, style = LocalTextStyle.current.merge(color = color, fontSize = fontSize, lineHeight = lineHeight),
        maxLines = maxLines, overflow = overflow)
}

@Composable internal fun ThemeSwatch(season: TvSeason, active: Boolean, enabled: Boolean, modifier: Modifier, choose: () -> Unit) {
    var focused by remember { mutableStateOf(false) }
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val shape = RoundedCornerShape(10.dp)
    val palette = season.palette
    val showFocus = focused && LocalWindowInfo.current.isWindowFocused
    val outline = if (showFocus) FocusOutline else if (active) Amber else ControlOutline
    Column(modifier.onFocusChanged { focused = it.isFocused }.semantics(mergeDescendants = true) { selected = active }
        .background(if (pressed) FocusedSurface else if (active) Raised else Surface, shape)
        .border(if (showFocus) 2.dp else 1.dp, outline, shape)
        .clickable(interactionSource = interaction, indication = null, enabled = enabled, role = Role.RadioButton, onClick = choose)
        .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(Modifier.fillMaxWidth().height(24.dp)) {
            listOf(palette.background, palette.raised, palette.accent).forEach {
                Box(Modifier.weight(1f).fillMaxHeight().background(it))
            }
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), itemVerticalAlignment = Alignment.CenterVertically) {
            TvLabel(season.title, color = Ink, fontSize = 17.sp)
            TvLabel(if (active) "${season.label} · 已应用" else season.label, color = if (active) Amber else Muted, fontSize = 14.sp)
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

/** Shared controls drawn over the existing video surface. */
@Composable internal fun PlayerChrome(modifier: Modifier, visible: Boolean = true, safeInset: Int = LocalTvDisplay.current.safeInset, content: @Composable ColumnScope.() -> Unit) {
    val display = LocalTvDisplay.current
    val insets = display.copy(safeInset = safeInset).controlInsets()
    val static = LocalReduceMotion.current
    val background = if (static) Modifier.background(Surface) else Modifier.background(LocalTvPalette.current.playerScrim)
    AnimatedVisibility(visible, modifier,
        enter = if (static) EnterTransition.None else fadeIn(tween(140)),
        exit = if (static) ExitTransition.None else fadeOut(tween(100))) {
        Column(Modifier.fillMaxWidth().then(background)
            .padding(start = tvCompactHorizontalInset(insets).dp, end = tvCompactHorizontalInset(insets).dp, bottom = maxOf(12.dp, insets.vertical.dp))
            .heightIn(max = 480.dp).verticalScroll(rememberScrollState()).padding(top = 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp), content = content)
    }
}

@Composable internal fun StatusPanel(message: String, failed: Boolean = false) {
    Row(Modifier.fillMaxWidth().background(Raised, RoundedCornerShape(12.dp))
        .border(1.dp, if (failed) ErrorText else ControlOutline, RoundedCornerShape(12.dp)).padding(16.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        ActionIcon(if (failed) ActionGlyph.INFO else ActionGlyph.CHECK, if (failed) ErrorText else InfoText)
        Text(message, color = if (failed) ErrorText else Ink, fontSize = 20.sp, modifier = Modifier.weight(1f))
    }
}
