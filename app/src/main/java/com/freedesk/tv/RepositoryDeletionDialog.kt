package com.freedesk.tv

import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.*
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

@Composable internal fun RepositoryDeletionDialog(preview: LibraryStore.RepositoryDeletion, busy: Boolean, error: String,
                                                  dismiss: () -> Unit, confirm: () -> Unit) {
    val density = LocalDensity.current
    val cancel = remember { FocusRequester() }; val body = remember { FocusRequester() }
    val scroll = rememberScrollState(); val scope = rememberCoroutineScope()
    var bodyFocused by remember { mutableStateOf(false) }
    TvDialog(onDismissRequest = { if (!busy) dismiss() }) {
        CompositionLocalProvider(LocalDensity provides density) {
            Column(Modifier.widthIn(max = 680.dp).heightIn(max = 600.dp).background(Raised, RoundedCornerShape(16.dp)).padding(24.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("删除当前仓库", color = Ink, fontSize = 25.sp)
                Column(Modifier.weight(1f, fill = false).fillMaxWidth()
                    .dialogReadingFocus(bodyFocused)
                    .padding(4.dp).focusRequester(body).onFocusChanged { bodyFocused = it.isFocused }
                    .semantics { contentDescription = "仓库删除说明" }
                    .onPreviewKeyEvent { event ->
                        if (!bodyFocused || event.key !in listOf(Key.DirectionUp, Key.DirectionDown)) false
                        else {
                            if (event.type == KeyEventType.KeyDown) {
                                val step = if (event.key == Key.DirectionUp) -160 * density.density else 160 * density.density
                                if (event.key == Key.DirectionUp && !scroll.canScrollBackward || event.key == Key.DirectionDown && !scroll.canScrollForward) cancel.requestFocus()
                                else scope.launch { scroll.animateScrollTo((scroll.value + step.toInt()).coerceIn(0, scroll.maxValue)) }
                            }
                            true
                        }
                    }.focusable().verticalScroll(scroll), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(preview.origin.ifBlank { "本地与旧版来源" }, color = Muted, fontSize = 14.sp)
                    Text("删除 ${preview.sources} 个来源和 ${preview.snapshots} 份修订快照。", color = Ink, fontSize = 18.sp)
                    Text("收藏和播放历史保留，原来源会显示失联。其他仓库不受影响；重新导入后需重新审核动态来源。", color = Amber, fontSize = 16.sp)
                    if (error.isNotBlank()) Text(error, color = Amber, fontSize = 16.sp)
                    if (busy) Text("正在删除…", color = Muted, fontSize = 16.sp)
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    TvAction("取消", Modifier.weight(1f).focusRequester(cancel).focusProperties { up = body; canFocus = !busy }) { if (!busy) dismiss() }
                    TvAction("删除此仓库", Modifier.weight(1f).focusProperties { up = body; canFocus = !busy }) { if (!busy) confirm() }
                }
            }
            LaunchedEffect(busy) { if (!busy) cancel.requestFocus() }
        }
    }
}
