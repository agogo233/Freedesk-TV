package com.freedesk.tv

import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.DialogProperties
import androidx.tv.material3.Text
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable internal fun PlaybackParserPanel(source: Source?, close: () -> Unit) {
    val context = LocalContext.current; val scope = rememberCoroutineScope()
    var registry by remember { mutableStateOf<ParserRegistry?>(null) }
    var selected by remember { mutableStateOf("") }
    var message by remember { mutableStateOf("") }
    var loading by remember { mutableStateOf(true) }; var saving by remember { mutableStateOf(false) }
    var reload by remember { mutableIntStateOf(0) }
    val closeFocus = remember { FocusRequester() }; val inputMode = LocalInputModeManager.current.inputMode
    LaunchedEffect(source?.id, source?.configDigest, reload) {
        registry = null; loading = true; message = ""
        try {
            val loaded = withContext(Dispatchers.IO) { ParserRegistry.read(context, source ?: error("没有可选解析器的来源")) }
            val name = withContext(Dispatchers.IO) { loaded.selected(context) }
            registry = loaded; selected = name
        } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
        catch (_: Exception) { message = "无法读取当前来源的仓库解析器，请重新读取或返回来源页检查配置" }
        finally { loading = false }
    }
    TvDialog(close, properties = DialogProperties(usePlatformDefaultWidth = false), constrainToViewport = false) {
        PlayerCinemaOverlay {
        BoxWithConstraints(
            Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.42f))
                .pointerInput(close) { detectTapGestures { close() } },
            contentAlignment = Alignment.CenterEnd,
        ) {
            val drawerMod = if (maxWidth < 760.dp) Modifier.fillMaxWidth(0.84f) else Modifier.fillMaxWidth(0.46f).widthIn(min = 380.dp, max = 520.dp)
            TvGlassDrawerSurface(Modifier.fillMaxHeight().then(drawerMod).pointerInput(Unit) { detectTapGestures { } }) {
            Column(Modifier.fillMaxSize().padding(22.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("默认解析器", fontSize = 24.sp, fontWeight = FontWeight.SemiBold, color = Ink)
                Text("已启用自动切换：首选不可用时自动轮询其他可用解析器；此处可调整优先项", color = Muted)
                registry?.let { Text("${it.source.name} · 修订${it.snapshot.revision}", color = Muted) }
                if (message.isNotBlank()) Text(message, color = Amber)
                key(registry?.token, inputMode) {
                    val entries = registry?.definitions.orEmpty()
                    val target = entries.indexOfFirst { it.name == selected }.coerceAtLeast(0)
                    val rowFocus = remember { FocusRequester() }; val list = rememberLazyListState(initialFirstVisibleItemIndex = target)
                    LaunchedEffect(Unit) { withFrameNanos { }; if (entries.isNotEmpty()) rowFocus.requestFocus() else closeFocus.requestFocus() }
                    LazyColumn(Modifier.weight(1f).fillMaxWidth(), state = list, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (loading) item { Text("正在读取仓库修订…", color = Muted) }
                        itemsIndexed(entries, key = { _, item -> item.name }) { index, parser ->
                            TvAction(parser.label, Modifier.fillMaxWidth().then(if (index == target) Modifier.focusRequester(rowFocus) else Modifier), selected = selected == parser.name,
                                supportingText = parser.issue.ifBlank { if (parser.name == selected) "当前默认" else "设为默认" }) {
                                if (!saving) {
                                    val issue = parser.issue
                                    if (issue.isNotBlank()) message = issue else scope.launch {
                                        saving = true
                                        try {
                                            withContext(Dispatchers.IO) { ParserChoices.write(context, registry!!, parser.name) }
                                            selected = parser.name; message = "已保存，重试播放时生效"
                                        } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
                                        catch (_: Exception) { message = "来源或仓库修订已变化，请重新读取" }
                                        finally { saving = false }
                                    }
                                }
                            }
                        }
                        if (!loading && entries.isEmpty()) item { Text("当前仓库没有可选解析器", color = Muted) }
                        if (!loading) item { TvAction("重新读取") { if (!saving) reload++ } }
                    }
                }
                TvAction("返回", Modifier.fillMaxWidth().focusRequester(closeFocus), onClick = close)
            }
            }
        }
        }
    }
}
