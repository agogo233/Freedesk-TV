package com.freedesk.tv

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.focus.*
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.key.*
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.platform.*
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.*
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Text

/** Focusable browsing wrapper; only the explicit editing child opens the IME. */
@Composable fun InputField(value: String, change: (String) -> Unit, hint: String, modifier: Modifier = Modifier,
    password: Boolean = false, keyboardType: KeyboardType = KeyboardType.Text, uiScale: Float = 1f,
    imeAction: ImeAction = ImeAction.Next, onDone: (() -> Unit)? = null) {
    var editing by remember { mutableStateOf(false) }
    var focused by remember { mutableStateOf(false) }
    var returning by remember { mutableStateOf(false) }
    var nextPending by remember { mutableStateOf(false) }
    var donePending by remember { mutableStateOf(false) }
    val completed by rememberUpdatedState(onDone)
    val browse = remember { FocusRequester() }; val editor = remember { FocusRequester() }
    val display = LocalTvDisplay.current
    val inputMode = LocalInputModeManager.current
    val manager = LocalFocusManager.current; val keyboard = LocalSoftwareKeyboardController.current
    var consumeKey by remember { mutableStateOf<Key?>(null) }
    val imeVisible = WindowInsets.ime.getBottom(LocalDensity.current) > 0
    var sawIme by remember { mutableStateOf(false) }
    var touchEditing by remember { mutableStateOf(false) }
    var sawEditorFocus by remember { mutableStateOf(false) }
    fun startEditing(fromTouch: Boolean) {
        touchEditing = fromTouch || !display.television || inputMode.inputMode == InputMode.Touch
        sawEditorFocus = false
        editing = true
    }
    fun stop(next: Boolean = false, done: Boolean = false) {
        keyboard?.hide()
        sawEditorFocus = false
        if (touchEditing) {
            if (!display.television) inputMode.requestInputMode(InputMode.Touch)
            manager.clearFocus(force = true)
            editing = false
            if (done) completed?.invoke()
        } else {
            inputMode.requestInputMode(InputMode.Keyboard)
            nextPending = next
            donePending = done
            returning = true
            editing = false
        }
    }
    BackHandler(editing) { stop() }
    LaunchedEffect(editing, imeVisible) {
        if (!editing) sawIme = false
        else if (imeVisible) sawIme = true
        else if (sawIme) stop()
    }
    LaunchedEffect(editing) {
        if (editing) { editor.requestFocus(); keyboard?.show() }
        else if (returning) { withFrameNanos { }; browse.requestFocus(); if (nextPending) manager.moveFocus(FocusDirection.Next) else if (donePending) completed?.invoke(); returning = false; nextPending = false; donePending = false }
    }
    val palette = LocalTvPalette.current
    val lowPower = LocalTvDisplay.current.lowPower
    val activeFocus = focused && LocalWindowInfo.current.isWindowFocused
    val bgBrush = when {
        lowPower && activeFocus -> palette.focusedSolidBrush
        lowPower -> palette.surfaceSolidBrush
        activeFocus || editing -> palette.focusedCardBrush
        else -> palette.surfaceCardBrush
    }
    Box(modifier.focusRequester(browse).onFocusChanged { focused = it.hasFocus }
        .clip(TvCardShape)
        .background(brush = bgBrush)
        .drawWithContent {
            drawContent()
            val strokePx = (if (activeFocus || editing) 2.2.dp else 1.2.dp).toPx()
            val inset = strokePx / 2f
            val radiusPx = 12.dp.toPx()
            drawRoundRect(
                brush = if (activeFocus || editing) palette.focusRimBrush else palette.subtleRimBrush,
                topLeft = Offset(inset, inset),
                size = Size(size.width - strokePx, size.height - strokePx),
                cornerRadius = CornerRadius(radiusPx, radiusPx),
                style = Stroke(width = strokePx),
            )
        }
        .onPreviewKeyEvent { event ->
            if (event.key == consumeKey) {
                if (event.type == KeyEventType.KeyUp) consumeKey = null
                true
            } else if (editing && event.key in listOf(Key.Back, Key.Escape)) {
                consumeKey = event.key; stop(); true
            } else if (!editing && event.key in listOf(Key.DirectionCenter, Key.Enter, Key.NumPadEnter)) {
                if (event.type == KeyEventType.KeyUp) startEditing(fromTouch = false)
                true
            } else false
        }
        .clickable { startEditing(fromTouch = true) }.padding(horizontal = 16.dp, vertical = 12.dp)) {
        if (editing) BasicTextField(value, change, Modifier.fillMaxWidth().focusRequester(editor).onFocusChanged {
                if (it.isFocused) sawEditorFocus = true
                else if (sawEditorFocus && editing) stop()
            },
            cursorBrush = SolidColor(FocusOutline),
            textStyle = TextStyle(color = Ink, fontSize = maxOf(20f, 20 * uiScale).sp), singleLine = true,
            visualTransformation = if (password) PasswordVisualTransformation() else VisualTransformation.None,
            keyboardOptions = KeyboardOptions(keyboardType = if (password) KeyboardType.Password else keyboardType,
                autoCorrectEnabled = !password && keyboardType != KeyboardType.Uri, imeAction = imeAction),
            keyboardActions = KeyboardActions(onNext = { stop(true) }, onDone = { stop(done = true) }, onSearch = { stop(done = true) }),
            decorationBox = { inner -> Box { if (value.isBlank()) Text(hint, color = Muted, fontSize = 20.sp); inner() } })
        else Row(Modifier.fillMaxWidth(), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(if (value.isBlank()) hint else if (password) "•".repeat(value.length.coerceAtMost(24)) else value,
                modifier = Modifier.weight(1f),
                color = if (value.isBlank()) Muted else Ink, fontSize = 20.sp, maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
            if (activeFocus && display.television && inputMode.inputMode != InputMode.Touch) TvLabel("按确认键编辑", color = Muted, fontSize = 14.sp, maxLines = 1)
        }
    }
}
