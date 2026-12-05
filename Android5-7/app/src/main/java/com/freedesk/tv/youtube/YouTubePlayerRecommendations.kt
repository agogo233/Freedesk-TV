package com.freedesk.tv.youtube

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Text
import coil.ImageLoader
import coil.compose.AsyncImage
import com.freedesk.tv.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.launch
import kotlinx.coroutines.Job

/** A held Down is one gesture, even when the platform emits repeat key-down events. */
internal class YouTubeRecommendationsDownGesture {
    enum class Result { IGNORE, ARM, OPEN }
    private var armed = false
    private var held = false
    fun down(repeatCount: Int): Result {
        if (held || repeatCount != 0) return Result.IGNORE
        held = true
        return if (armed) { armed = false; Result.OPEN } else { armed = true; Result.ARM }
    }
    fun up() { held = false }
    fun reset() { armed = false; held = false }
}

internal fun youtubePlayerRecommendations(items: List<YouTubeItem>, currentId: String): List<YouTubeItem> =
    items.asSequence().filter { it.kind == "video" && youtubeVideoId(it.id) == it.id && it.id != currentId }
        .distinctBy { it.id }.take(50).toList()

/** This subtree exists only while open, so leaving it cancels the owned request and releases its rows. */
@Composable internal fun YouTubePlayerRecommendations(
    videoId: String, images: ImageLoader, load: suspend () -> List<YouTubeItem>,
    close: () -> Unit, select: (YouTubeItem) -> Unit,
) {
    var rows by remember(videoId) { mutableStateOf(emptyList<YouTubeItem>()) }
    var loading by remember(videoId) { mutableStateOf(true) }
    var failure by remember(videoId) { mutableStateOf(false) }
    var attempt by remember(videoId) { mutableIntStateOf(0) }
    val loader by rememberUpdatedState(load)
    val closeFocus = remember { FocusRequester() }
    val retryFocus = remember { FocusRequester() }
    val grid = rememberLazyGridState()
    val scope = rememberCoroutineScope()
    var navigationJob by remember { mutableStateOf<Job?>(null) }
    val cardFocus = remember(rows) { rows.associate { it.id to FocusRequester() } }
    LaunchedEffect(videoId, attempt) {
        loading = true; failure = false; rows = emptyList()
        try { rows = youtubePlayerRecommendations(withTimeout(30_000) { loader() }, videoId) }
        catch (cancelled: CancellationException) {
            if (cancelled is kotlinx.coroutines.TimeoutCancellationException) failure = true else throw cancelled
        }
        catch (_: Exception) { failure = true }
        finally { loading = false }
    }
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
        val dialogFocused = LocalWindowInfo.current.isWindowFocused
        LaunchedEffect(loading, failure, rows, dialogFocused) {
            if (dialogFocused) {
                val target = if (loading) closeFocus else if (failure) retryFocus else rows.firstOrNull()?.let { cardFocus[it.id] } ?: closeFocus
                repeat(8) { withFrameNanos { }; if (runCatching { target.requestFocus() }.getOrDefault(false)) return@LaunchedEffect }
                runCatching { closeFocus.requestFocus() }
            }
        }
        Column(Modifier.fillMaxWidth().fillMaxHeight(.55f).background(Back).padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("推荐视频 · ${rows.size}个", Modifier.weight(1f), color = Amber, fontSize = 20.sp)
                TvAction("关闭推荐", Modifier.focusRequester(closeFocus), glyph = ActionGlyph.BACK, onClick = close)
            }
            when {
                loading -> Text("正在加载推荐…", color = Muted)
                failure -> {
                    Text("推荐暂时无法加载，请重试", color = Amber)
                    TvAction("重试推荐", Modifier.focusRequester(retryFocus), glyph = ActionGlyph.REFRESH) { attempt++ }
                }
                rows.isEmpty() -> Text("暂无可用推荐视频", color = Muted)
                else -> BoxWithConstraints(Modifier.fillMaxWidth().weight(1f)) {
                    val density = LocalDensity.current
                    val viewportHeight = maxHeight
                    val titleLineHeight = with(density) { 20.sp.toDp() }
                    val channelLineHeight = with(density) { 18.sp.toDp() }
                    val titleLines = if (viewportHeight >= titleLineHeight * 2 + channelLineHeight + 72.dp) 2 else 1
                    LazyVerticalGrid(GridCells.Fixed(5), Modifier.fillMaxSize(), state = grid,
                        horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        itemsIndexed(rows, key = { _, item -> item.id }) { index, item ->
                            var focused by remember(item.id) { mutableStateOf(false) }
                            val shape = RoundedCornerShape(8.dp)
                            Column(Modifier.heightIn(max = viewportHeight).focusRequester(cardFocus.getValue(item.id)).focusProperties {
                                if (index % 5 == 0) left = FocusRequester.Cancel
                                if (index % 5 == 4 || index == rows.lastIndex) right = FocusRequester.Cancel
                                if (index + 5 >= rows.size) down = FocusRequester.Cancel
                            }.onFocusChanged { focused = it.isFocused }.onPreviewKeyEvent { event ->
                                if (index < 5 && event.key == Key.DirectionUp) {
                                    if (event.type == KeyEventType.KeyUp) close()
                                    true
                                } else if (event.key == Key.DirectionDown || event.key == Key.DirectionUp) {
                                    val target = index + if (event.key == Key.DirectionDown) 5 else -5
                                    if (event.type == KeyEventType.KeyDown && target in rows.indices) {
                                        navigationJob?.cancel()
                                        navigationJob = scope.launch {
                                            grid.scrollToItem(target)
                                            withFrameNanos { }
                                            runCatching { cardFocus.getValue(rows[target].id).requestFocus() }
                                        }
                                    }
                                    true
                                } else false
                            }.semantics(mergeDescendants = true) {}.background(Surface, shape)
                                .border(2.dp, if (focused && dialogFocused) FocusOutline else Color.Transparent, shape)
                                .clickable(role = Role.Button) { select(item) }.padding(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                // The unweighted text is measured first, including the system font's actual line metrics.
                                Box(Modifier.align(Alignment.CenterHorizontally).weight(1f, fill = false).aspectRatio(16f / 9f).background(Raised), contentAlignment = Alignment.Center) {
                                    ActionIcon(ActionGlyph.FILM, Muted)
                                    if (item.thumbnail.isNotBlank()) AsyncImage(item.thumbnail, null, imageLoader = images,
                                        modifier = Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
                                }
                                Text(item.title.ifBlank { "未命名视频" }, color = Ink, fontSize = 16.sp, lineHeight = 20.sp, maxLines = titleLines, overflow = TextOverflow.Ellipsis)
                                if (item.channel.isNotBlank()) Text(item.channel, color = Muted, fontSize = 14.sp, lineHeight = 18.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        }
                    }
                }
            }
        }
    }
}
