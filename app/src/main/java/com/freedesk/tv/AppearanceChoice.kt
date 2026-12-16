package com.freedesk.tv

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Text

@Composable internal fun AppearanceValueRow(title: String, value: String, focus: FocusRequester, open: () -> Unit) {
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val stacked = maxWidth < (150f * LocalTvDisplay.current.effectiveFontScale).dp
        TvAction(title, Modifier.fillMaxWidth().focusRequester(focus).semantics { contentDescription = "$title · $value" },
            listRow = true, showIcon = false, contentAlignment = Alignment.CenterStart,
            supportingText = if (stacked) value else "", endLabel = if (stacked) null else value, onClick = open)
    }
}

@Composable internal fun AppearanceChoiceDialog(title: String, options: List<String>, selected: Int,
    close: () -> Unit, choose: (Int) -> Unit) {
    val focus = remember { FocusRequester() }
    val list = rememberLazyListState(initialFirstVisibleItemIndex = selected.coerceAtLeast(0))
    TvDialog(close) {
        val active = LocalWindowInfo.current.isWindowFocused
        LaunchedEffect(active) {
            if (active) for (frame in 1..8) {
                withFrameNanos { }
                if (runCatching { focus.requestFocus() }.getOrDefault(false)) break
            }
        }
        TvGlassDialogSurface(Modifier.widthIn(max = 520.dp).fillMaxWidth().heightIn(max = 480.dp)) {
        Column(Modifier.fillMaxWidth().padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(title, color = Ink, fontSize = 22.sp)
            LazyColumn(Modifier.fillMaxWidth().weight(1f, fill = false), state = list,
                contentPadding = PaddingValues(4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                itemsIndexed(options) { index, value ->
                    TvAction(value, Modifier.fillMaxWidth().then(if (index == selected) Modifier.focusRequester(focus) else Modifier),
                        selected = index == selected, listRow = true, showIcon = false,
                        contentAlignment = Alignment.CenterStart) { choose(index) }
                }
                item { TvAction("取消", Modifier.fillMaxWidth(), listRow = true, glyph = ActionGlyph.BACK,
                    contentAlignment = Alignment.CenterStart, onClick = close) }
            }
        }
        }
    }
}
