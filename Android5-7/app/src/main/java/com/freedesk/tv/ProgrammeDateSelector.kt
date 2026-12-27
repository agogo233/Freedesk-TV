package com.freedesk.tv

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.*
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.DialogProperties
import androidx.tv.material3.Text
import java.time.LocalDate
import java.time.ZoneId

@Composable internal fun ProgrammeDateSelector(calendar: ProgrammeCalendar, zone: ZoneId, modifier: Modifier = Modifier,
    onOpen: () -> Unit = {}, today: LocalDate? = null, select: (LocalDate) -> Unit) {
    var open by remember { mutableStateOf(false) }; var restore by remember { mutableStateOf(false) }
    val action = remember { FocusRequester() }; val row = remember { FocusRequester() }
    val input = LocalInputModeManager.current.inputMode
    var hovered by remember { mutableStateOf<LocalDate?>(null) }; var rowFocused by remember { mutableStateOf(true) }
    var userNavigating by remember { mutableStateOf(false) }
    fun close() { userNavigating = false; open = false; restore = true }
    val day = calendar.day
    val label = if (day != null && day == today) "今天 · ${day.monthValue}月${day.dayOfMonth}日" else "日期：$day"
    TvAction(label, modifier.focusRequester(action)) { onOpen(); userNavigating = false; hovered = day; rowFocused = true; open = true }
    LaunchedEffect(open, restore) { if (!open && restore) { repeat(2) { withFrameNanos { } }; action.requestFocus(); restore = false } }
    if (open) TvDialog(::close, properties = DialogProperties(usePlatformDefaultWidth = false), constrainToViewport = false) {
        BoxWithConstraints(
            Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.42f))
                .pointerInput(Unit) { detectTapGestures { close() } },
            contentAlignment = Alignment.CenterEnd,
        ) {
            val drawerWidth = if (maxWidth < 760.dp) 0.80f else 0.55f
            Column(Modifier.fillMaxHeight().fillMaxWidth(drawerWidth).background(Raised).pointerInput(Unit) { detectTapGestures { } }.padding(24.dp).onPreviewKeyEvent { userNavigating = it.type == KeyEventType.KeyDown; false }, verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("选择节目日期", fontSize = 23.sp, color = Ink)
                Text("时区：${zone.id}", fontSize = 15.sp, color = Muted)
                    val target = calendar.days.indexOf(hovered?.let { nearestProgrammeDate(calendar.days, it) } ?: calendar.day).coerceAtLeast(0)
                    val list = rememberLazyListState(initialFirstVisibleItemIndex = target)
                    LazyColumn(Modifier.weight(1f), state = list, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        itemsIndexed(calendar.days, key = { _, day -> day.toString() }) { index, day ->
                            TvAction(day.toString(), Modifier.fillMaxWidth().then(if (index == target) Modifier.focusRequester(row) else Modifier).onFocusChanged {
                                if (it.isFocused && userNavigating) { hovered = day; rowFocused = true }
                            }, selected = day == calendar.day) { select(day); close() }
                        }
                    }
                    LaunchedEffect(input, calendar.days) { if (rowFocused && calendar.days.isNotEmpty()) { list.scrollToItem(target); withFrameNanos { }; if (rowFocused) { hovered = calendar.days[target]; row.requestFocus() } } }
                TvAction("返回节目单", Modifier.fillMaxWidth().onFocusChanged { if (it.isFocused && userNavigating) rowFocused = false }, onClick = ::close)
            }
        }
    }
}
