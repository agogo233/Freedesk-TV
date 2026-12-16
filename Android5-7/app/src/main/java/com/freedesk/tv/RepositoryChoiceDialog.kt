package com.freedesk.tv

import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.*
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Text
import kotlinx.coroutines.launch

@Composable internal fun RepositoryChoiceDialog(choices: List<LibraryStore.RepositoryChoice>, active: String?, dismiss: () -> Unit, select: (String) -> Unit) {
    RepositoryChoiceDialog(choices, active, listOfNotNull(active).toSet(), dismiss, select)
}

@Composable internal fun RepositoryChoiceDialog(choices: List<LibraryStore.RepositoryChoice>, active: String?, enabledOrigins: Set<String>, dismiss: () -> Unit, select: (String) -> Unit) {
    val density = LocalDensity.current; val close = remember { FocusRequester() }; val body = remember { FocusRequester() }; val first = remember { FocusRequester() }
    val list = rememberLazyListState(); val scope = rememberCoroutineScope(); var bodyFocused by remember { mutableStateOf(false) }
    TvDialog(onDismissRequest = dismiss) { CompositionLocalProvider(LocalDensity provides density) {
        TvGlassDialogSurface(Modifier.widthIn(max = 760.dp).heightIn(max = 600.dp)) {
        Column(Modifier.fillMaxWidth().padding(24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("选择当前管理仓库", color = Ink, fontSize = 25.sp)
            LazyColumn(Modifier.weight(1f).fillMaxWidth()
                .dialogReadingFocus(bodyFocused).padding(4.dp)
                .focusRequester(body).onFocusChanged { bodyFocused = it.isFocused }.semantics { contentDescription = "仓库列表说明" }
                .onPreviewKeyEvent { event ->
                    if (!bodyFocused || event.key !in listOf(Key.DirectionUp, Key.DirectionDown, Key.DirectionRight)) false else {
                        if (event.type == KeyEventType.KeyDown) when (event.key) {
                            Key.DirectionRight -> if (choices.isEmpty()) close.requestFocus() else scope.launch { list.scrollToItem(1); withFrameNanos { }; first.requestFocus() }
                            Key.DirectionUp -> if (!list.canScrollBackward) close.requestFocus() else scope.launch { list.animateScrollBy(-list.layoutInfo.viewportSize.height * 0.7f) }
                            else -> if (!list.canScrollForward) close.requestFocus() else scope.launch { list.animateScrollBy(list.layoutInfo.viewportSize.height * 0.7f) }
                        }; true
                    }
                }.focusable(), state = list, verticalArrangement = Arrangement.spacedBy(12.dp)) {
                item { Text("选择仓库后会加入已启用范围；已启用的其他仓库仍参与影视、直播和搜索。可在来源页停用当前仓库。空仓仍可查看修订并重新应用。", color = Muted, fontSize = 15.sp) }
                itemsIndexed(choices, key = { _, entry -> entry.origin }) { index, entry -> Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                    TvAction(entry.origin.ifBlank { "本地与旧版来源" }, Modifier.then(if (index == 0) Modifier.focusRequester(first) else Modifier).focusProperties {
                        if (index == 0) up = body
                        if (index == choices.lastIndex) down = close
                    }, selected = entry.origin == active,
                        supportingText = "${entry.sources} 个来源${if (entry.warehouses > 0) " · ${entry.warehouses} 个子仓" else if (entry.sources == 0) " · 空仓" else ""}${if (entry.revision > 0) " · 修订 ${entry.revision}" else " · 尚无修订"} · ${if (entry.origin in enabledOrigins) "已启用" else "已停用"}${if (entry.origin == active) " · 当前管理仓" else ""}") { select(entry.origin) }
                } }
            }
            TvAction("关闭", Modifier.focusRequester(close).focusProperties { up = body }, onClick = dismiss)
        }
        }
        LaunchedEffect(Unit) { close.requestFocus() }
    } }
}
