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
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.input.key.*
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Text
import kotlinx.coroutines.launch

/** Description/warehouse body scrolls independently of the final actions. */
@Composable internal fun ImportPreviewDialog(preview: ImportResult, chain: List<String>, dismiss: () -> Unit,
                                             confirm: () -> Unit, title: String = "确认导入", confirmLabel: String = if (preview.sources.isEmpty()) "保存仓库目录" else "导入这些来源",
                                             busy: Boolean = false, error: String = "",
                                             allowOpenWarehouses: Boolean = true,
                                             allowConfirm: Boolean = preview.sources.isNotEmpty() || preview.warehouses.isNotEmpty(),
                                             back: () -> Unit = dismiss, showParent: Boolean = false, restoreWarehouseUrl: String = "",
                                             openWarehouse: (String, String) -> Unit) {
    val cancel = remember { FocusRequester() }
    val confirmFocus = remember { FocusRequester() }
    val parent = remember { FocusRequester() }
    val body = remember { FocusRequester() }
    val firstWarehouse = remember { FocusRequester() }
    val returnWarehouse = remember { FocusRequester() }
    val defaultActionFocus = if (allowConfirm) confirmFocus else cancel
    val dynamicCount = remember(preview.sources) { preview.sources.count { it.kind == 3 } }
    val list = rememberLazyListState()
    val scope = rememberCoroutineScope()
    val density = LocalDensity.current
    var bodyFocused by remember { mutableStateOf(false) }
    val firstAvailable = if (allowOpenWarehouses) preview.warehouses.indexOfFirst { it.second !in chain && chain.size < 3 } else -1
    val lastAvailable = if (allowOpenWarehouses) preview.warehouses.indexOfLast { it.second !in chain && chain.size < 3 } else -1
    fun warehouseIndex(index: Int) = 1 + (if (preview.origin.isBlank()) 0 else 1) + (if (dynamicCount > 0) 1 else 0) + preview.warnings.size + preview.revisionDiff.size +
        (if (error.isBlank()) 0 else 1) + (if (busy) 1 else 0) + index
    fun enterWarehouses() { scope.launch {
        // A lazy row's FocusRequester does not exist until that row has been composed.
        list.scrollToItem(warehouseIndex(firstAvailable))
        withFrameNanos { }
        firstWarehouse.requestFocus()
    } }
    TvDialog(onDismissRequest = { if (!busy) back() }) {
        // Android dialog windows supply their own density; retain the app's compact layout and text scale.
        CompositionLocalProvider(LocalDensity provides density) {
        TvGlassDialogSurface(Modifier.widthIn(max = 680.dp).heightIn(max = 600.dp)) {
        Column(Modifier.fillMaxWidth().padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(title, color = Ink, fontSize = 26.sp)
            LazyColumn(Modifier.weight(1f, fill = false).fillMaxWidth()
                .dialogReadingFocus(bodyFocused)
                .padding(4.dp).focusRequester(body).onFocusChanged { bodyFocused = it.isFocused }
                .semantics { contentDescription = "导入内容说明" }
                .onPreviewKeyEvent { event ->
                    if (!bodyFocused || event.key !in listOf(Key.DirectionUp, Key.DirectionDown, Key.DirectionRight)) false
                    else {
                        if (event.type == KeyEventType.KeyDown) when (event.key) {
                            Key.DirectionRight -> if (firstAvailable >= 0) enterWarehouses() else defaultActionFocus.requestFocus()
                            Key.DirectionUp -> if (list.canScrollBackward) scope.launch {
                                list.animateScrollBy(-list.layoutInfo.viewportSize.height * 0.7f)
                            } else defaultActionFocus.requestFocus()
                            else -> if (list.canScrollForward) scope.launch {
                                list.animateScrollBy(list.layoutInfo.viewportSize.height * 0.7f)
                            } else if (firstAvailable >= 0) enterWarehouses() else defaultActionFocus.requestFocus()
                        }
                        true
                    }
                }.focusable(), state = list, verticalArrangement = Arrangement.spacedBy(12.dp)) {
                item { Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("${preview.sources.size} 个站点 / 直播列表，${preview.warehouses.size} 个仓库", color = Muted)
                    Text(if (firstAvailable >= 0) "上下键或滑动浏览说明，右键进入仓库" else "上下键或滑动浏览说明", color = Muted, fontSize = 13.sp)
                } }
                if (preview.origin.isNotBlank()) item { Text("配置地址：${preview.origin}", color = Muted, fontSize = 13.sp) }
                if (dynamicCount > 0) item {
                    Text("含 $dynamicCount 个动态运行源：确认导入后将自动完成运行包预检并启用兼容源，完成后可直接使用。", color = InfoText, fontSize = 14.sp)
                }
                itemsIndexed(preview.warnings) { _, warning -> Text(warning, color = Amber, fontSize = 16.sp) }
                itemsIndexed(preview.revisionDiff) { _, difference -> Text(difference, color = Amber, fontSize = 16.sp) }
                if (error.isNotBlank()) item { Text(error, color = Amber, fontSize = 16.sp) }
                if (busy) item { Text("正在保存…", color = Muted, fontSize = 16.sp) }
                itemsIndexed(preview.warehouses) { index, (name, url) ->
                    when {
                        !allowOpenWarehouses -> Text("子仓引用：$name", color = Muted, fontSize = 15.sp)
                        url in chain -> Text("仓库 $name：循环引用，已在此导入链路中", color = Amber, fontSize = 15.sp)
                        chain.size >= 3 -> Text("仓库 $name：仓库引用深度已达 3 层上限", color = Amber, fontSize = 15.sp)
                        else -> TvAction("打开仓库：$name", Modifier.then(if (index == firstAvailable) Modifier.focusRequester(firstWarehouse) else Modifier)
                            .then(if (url == restoreWarehouseUrl) Modifier.focusRequester(returnWarehouse) else Modifier)
                            .focusProperties {
                                if (index == firstAvailable) up = body
                                if (index == lastAvailable) down = if (showParent) parent else defaultActionFocus
                            }) { if (!busy) openWarehouse(name, url) }
                    }
                }
            }
            if (showParent) TvAction("上一级仓库", Modifier.fillMaxWidth().focusRequester(parent).focusProperties { up = body; down = defaultActionFocus; canFocus = !busy }) { if (!busy) back() }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                if (allowConfirm) TvAction(confirmLabel, Modifier.weight(1f).focusRequester(confirmFocus).focusProperties { up = if (showParent) parent else body; canFocus = !busy }, primary = true) { if (!busy) confirm() }
                TvAction("取消", Modifier.weight(1f).focusRequester(cancel).focusProperties { up = if (showParent) parent else body; canFocus = !busy }) { if (!busy) dismiss() }
            }
        }
        }
        LaunchedEffect(busy, preview.origin, restoreWarehouseUrl, allowConfirm) {
            if (!busy) {
                val index = preview.warehouses.indexOfFirst { it.second == restoreWarehouseUrl && it.second !in chain && chain.size < 3 }
                if (allowOpenWarehouses && index >= 0) {
                    list.scrollToItem(warehouseIndex(index))
                    withFrameNanos { }
                    returnWarehouse.requestFocus()
                } else {
                    withFrameNanos { }
                    runCatching { defaultActionFocus.requestFocus() }
                }
            }
        }
        LaunchedEffect(error) { if (error.isNotBlank()) list.scrollToItem(1 + (if (preview.origin.isBlank()) 0 else 1) + (if (dynamicCount > 0) 1 else 0) + preview.warnings.size + preview.revisionDiff.size) }
        }
    }
}
