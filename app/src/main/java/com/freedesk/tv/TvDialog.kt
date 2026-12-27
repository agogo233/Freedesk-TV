package com.freedesk.tv

import androidx.compose.foundation.focusGroup
import androidx.compose.ui.focus.*
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.input.InputMode
import kotlinx.coroutines.launch
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.LocalContentColor
import androidx.tv.material3.Text

@Composable internal fun Modifier.dialogReadingFocus(focused: Boolean): Modifier =
    if (focused && LocalWindowInfo.current.isWindowFocused) border(2.dp, FocusOutline, RoundedCornerShape(8.dp)) else this

/** A separate Android window must explicitly inherit the application's layout and text scale. */
@Composable internal fun TvDialog(
    onDismissRequest: () -> Unit,
    properties: DialogProperties = DialogProperties(),
    dimAmount: Float? = null,
    constrainToViewport: Boolean = true,
    content: @Composable () -> Unit,
) {
    val density = LocalDensity.current
    val originView = LocalView.current
    val display = LocalTvDisplay.current
    val palette = LocalTvPalette.current
    val hostInputMode = LocalInputModeManager.current
    val effectiveDim = dimAmount ?: palette.dialogDimAmount
    val region = remember { FocusRequester() }
    var hasFocus by remember { mutableStateOf(false) }
    val dialogProperties = remember(properties, constrainToViewport) {
        if (!constrainToViewport || !properties.usePlatformDefaultWidth) properties
        else DialogProperties(
            dismissOnBackPress = properties.dismissOnBackPress,
            dismissOnClickOutside = properties.dismissOnClickOutside,
            securePolicy = properties.securePolicy,
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = properties.decorFitsSystemWindows,
        )
    }
    Dialog(onDismissRequest, properties = dialogProperties) {
        val window = (LocalView.current.parent as? DialogWindowProvider)?.window
        // constrainToViewport 使用 Compose 全屏暗幕，关闭 Window 层系统 dim 避免双倍全屏混合 Overdraw
        SideEffect { window?.setDimAmount(if (constrainToViewport) 0f else effectiveDim) }
        CompositionLocalProvider(LocalDensity provides density) {
            val focusModifier = Modifier.focusRequester(region).onFocusChanged { hasFocus = it.hasFocus && !it.isFocused }.focusGroup()
            if (constrainToViewport) {
                val scrimColor = if (palette.isDark) Color.Black.copy(alpha = 0.50f) else Color(0xFF0F172A).copy(alpha = 0.40f)
                val dismissModifier = if (dialogProperties.dismissOnClickOutside) {
                    Modifier.pointerInput(onDismissRequest) { detectTapGestures { onDismissRequest() } }
                } else Modifier
                Box(
                    Modifier
                        .fillMaxSize()
                        .background(scrimColor)
                        .then(dismissModifier)
                        .windowInsetsPadding(WindowInsets.systemBars.union(WindowInsets.displayCutout))
                        .padding(horizontal = 16.dp, vertical = 12.dp)
                        .then(focusModifier),
                    contentAlignment = Alignment.Center,
                ) {
                    Box(Modifier.pointerInput(Unit) { detectTapGestures { } }) { content() }
                }
            } else {
                Box(focusModifier) { content() }
            }
            val manager = LocalFocusManager.current
            val inputMode = LocalInputModeManager.current
            val activeWindow = LocalWindowInfo.current.isWindowFocused
            LaunchedEffect(activeWindow) {
                if (activeWindow && (display.television || inputMode.inputMode == InputMode.Keyboard)) {
                    withFrameNanos { }
                    if (!hasFocus) { inputMode.requestInputMode(InputMode.Keyboard); withFrameNanos { }; manager.moveFocus(FocusDirection.Next) }
                }
            }
        }
    }
    DisposableEffect(Unit) {
        onDispose {
            if (display.television || hostInputMode.inputMode == InputMode.Keyboard) originView.requestFocus()
        }
    }
}

@Composable internal fun LiveSidePanel(channel: String, inPlayer: Boolean, close: () -> Unit, panelWidth: Float,
    content: @Composable ColumnScope.() -> Unit) {
    val display = LocalTvDisplay.current
    val hostPalette = LocalTvPalette.current
    val panelPalette = if (inPlayer && !hostPalette.isDark) TvThemeId.OBSIDIAN_AMBER.palette else hostPalette
    val panelFade = remember { Animatable(if (display.staticMotion) 1f else 0f) }
    LaunchedEffect(display.staticMotion) {
        if (display.staticMotion) panelFade.snapTo(1f) else panelFade.animateTo(1f, tween(120))
    }
    TvDialog(close, DialogProperties(usePlatformDefaultWidth = false), dimAmount = if (inPlayer) .12f else null, constrainToViewport = false) {
        CompositionLocalProvider(LocalTvPalette provides panelPalette, LocalContentColor provides panelPalette.text) {
            BoxWithConstraints(
                Modifier.fillMaxSize()
                    .background(Color.Black.copy(alpha = if (inPlayer) 0.36f else 0.44f))
                    .pointerInput(close) { detectTapGestures { close() } },
            ) {
                val compact = display.largeText || maxWidth < 760.dp
                val width = if (compact) .78f else panelWidth
                val insets = display.controlInsets(maxWidth.value, maxHeight.value)
                val xInset = insets.horizontal.dp
                val yInset = insets.vertical.dp
                if (inPlayer && !compact && channel.isNotBlank()) {
                    Box(Modifier.align(Alignment.BottomStart).fillMaxWidth(1f - width)
                        .padding(start = xInset, bottom = yInset)) {
                        Column(Modifier.background(Back.copy(alpha = .76f), RoundedCornerShape(8.dp)).padding(horizontal = 12.dp, vertical = 8.dp)) {
                            Text(channel, color = Ink, fontSize = 24.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text("直播", color = Amber, fontSize = 14.sp)
                        }
                    }
                }
                Column(Modifier.align(Alignment.CenterEnd).fillMaxWidth(width).fillMaxHeight().graphicsLayer { alpha = panelFade.value }
                    .background(if (display.lowPower) androidx.compose.ui.graphics.SolidColor(panelPalette.surface) else panelPalette.drawerCardBrush, TvDrawerShape)
                    .border(1.2.dp, if (display.lowPower) androidx.compose.ui.graphics.SolidColor(panelPalette.subtleOutline) else panelPalette.subtleRimBrush, TvDrawerShape)
                    .pointerInput(Unit) { detectTapGestures { } }
                    .padding(start = 18.dp, end = xInset, top = yInset, bottom = yInset),
                    verticalArrangement = Arrangement.spacedBy(8.dp), content = content)
            }
        }
    }
}

/** The same local panel in both players; it never changes player or Surface identity. */
@Composable internal fun TvSidePanel(onDismissRequest: () -> Unit, dismissesPanel: Boolean = true, content: @Composable () -> Unit) {
    val display = LocalTvDisplay.current
    val progress = remember { Animatable(if (display.staticMotion) 1f else 0f) }
    LaunchedEffect(display.staticMotion) {
        if (display.staticMotion) progress.snapTo(1f) else progress.animateTo(1f, tween(200))
    }
    val scope = rememberCoroutineScope()
    var closing by remember { mutableStateOf(false) }
    fun dismiss() {
        if (!dismissesPanel) onDismissRequest()
        else if (!closing) {
            closing = true
            scope.launch {
                if (!display.staticMotion) progress.animateTo(0f, tween(TvMotion.exit))
                onDismissRequest()
            }
        }
    }
    TvDialog(::dismiss, DialogProperties(usePlatformDefaultWidth = false), constrainToViewport = false) {
        PlayerCinemaOverlay {
            BoxWithConstraints(Modifier.fillMaxSize().background(Color.Black.copy(alpha = .48f))
                .pointerInput(onDismissRequest) { detectTapGestures { dismiss() } }
                .tvControlPadding(display)) {
                val widthMod = if (maxWidth < 680.dp) Modifier.fillMaxWidth(0.86f) else Modifier.widthIn(min = 380.dp, max = 560.dp)
                Box(Modifier.align(Alignment.CenterEnd).then(widthMod).fillMaxHeight()
                    .graphicsLayer { translationX = (1 - progress.value) * 24.dp.toPx(); alpha = .9f + .1f * progress.value }
                    .pointerInput(Unit) { detectTapGestures { } }) { content() }
            }
        }
    }
}
