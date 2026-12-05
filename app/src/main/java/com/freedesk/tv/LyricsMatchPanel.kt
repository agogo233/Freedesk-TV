package com.freedesk.tv

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Text
import kotlinx.coroutines.*

@Composable internal fun LyricsMatchPanel(media: Media, close: () -> Unit, applied: () -> Unit,
    online: MusicLyricsOnline? = null) {
    val context = LocalContext.current
    val provider = remember(context, online) { online ?: MusicLyricsOnline(context) }
    val assets = remember(context) { MusicAssets(context) }
    val expected = remember(media) { assets.stamp(media) }
    val scope = rememberCoroutineScope()
    var enabled by remember { mutableStateOf(provider.enabled()) }
    var title by remember { mutableStateOf(media.title.take(300)) }
    var artist by remember { mutableStateOf(media.artist.take(300)) }
    var editing by remember { mutableStateOf(false) }
    var candidates by remember { mutableStateOf<List<LyricsCandidate>>(emptyList()) }
    var selected by remember { mutableStateOf<LyricsCandidate?>(null) }
    var anchor by remember { mutableStateOf("") }
    var status by remember { mutableStateOf("只发送搜索框中的曲名和歌手；不上传音频、文件路径或 NAS 凭证。") }
    var request by remember { mutableStateOf<Job?>(null) }
    var busy by remember { mutableStateOf(false) }
    var generation by remember { mutableIntStateOf(0) }
    val first = remember { FocusRequester() }; val searchFocus = remember { FocusRequester() }
    val rowFocus = remember { FocusRequester() }
    val editFocus = remember { FocusRequester() }
    val list = rememberLazyListState()
    fun back() { if (selected != null) selected = null else { request?.cancel(); close() } }
    fun closeEdit() { editing = false; scope.launch { withFrameNanos { }; editFocus.requestFocus() } }
    BackHandler(onBack = ::back)
    fun search() {
        val token = ++generation
        request?.cancel(); selected = null; candidates = emptyList(); anchor = ""; busy = true; status = "正在搜索 LRCLIB…"
        request = scope.launch {
            try {
                val rows = provider.search(title, artist)
                ensureActive(); require(assets.stamp(media) == expected) { "音乐来源已改变，请重新打开候选" }
                candidates = rows.sortedWith(compareByDescending<LyricsCandidate> { LyricsMatching.compare(media, it).rank }.thenBy { it.id })
                status = if (rows.isEmpty()) "未找到候选，可修改搜索词；本地播放不受影响。" else "${rows.size} 个候选 · 排序仅供核对，须预览并确认，不自动应用。"
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) { status = failure.message?.take(150) ?: "搜索失败，可重试；本地播放不受影响。" }
            finally { if (generation == token) busy = false }
        }
    }
    LaunchedEffect(selected, candidates) {
        withFrameNanos { }
        if (selected == null && candidates.isNotEmpty()) {
            val index = candidates.indexOfFirst { it.id == anchor }.coerceAtLeast(0)
            list.scrollToItem(6 + index); withFrameNanos { }; rowFocus.requestFocus()
        } else { list.scrollToItem(0); withFrameNanos { }; first.requestFocus() }
    }
    TvDialog(onDismissRequest = ::back) {
        LazyColumn(Modifier.widthIn(max = 760.dp).heightIn(max = 620.dp).background(Raised).padding(24.dp), state = list, verticalArrangement = Arrangement.spacedBy(12.dp)) {
            item { Text("在线歌词候选 · ${media.title}", fontSize = 25.sp, color = Amber) }
            val candidate = selected
            if (candidate == null) {
                item { TvAction(if (enabled) "LRCLIB：已开启（手动搜索）" else "开启 LRCLIB 候选搜索", Modifier.focusRequester(first)) {
                    if (!busy) {
                        provider.enable(!enabled); enabled = !enabled
                        status = if (enabled) "已开启；点击搜索才发送曲名和歌手。" else "已关闭在线搜索，已确认的歌词仍可离线使用。"
                    }
                } }
                item { Text("搜索词：$title${if (artist.isBlank()) " · 歌手未填" else " · $artist"}", color = Ink) }
                item { TvAction("修改搜索词", Modifier.focusRequester(editFocus)) { if (!busy) editing = true } }
                item { TvAction(if (busy) "取消搜索" else "搜索候选", Modifier.focusRequester(searchFocus)) {
                    if (busy) { generation++; request?.cancel(); busy = false; status = "已取消搜索" } else if (enabled) search() else status = "请先开启 LRCLIB，确认发送搜索词。"
                } }
                item { Text(status, color = Muted) }
                items(candidates, key = { it.id }) { row ->
                    TvAction("${row.title} · ${row.artist.ifBlank { "歌手未知" }} · ${if (row.durationMs > 0) timeLabel(row.durationMs) else "时长未知"}${if (row.instrumental) " · 纯音乐" else ""}",
                        Modifier.fillMaxWidth().then(if (row.id == anchor || anchor.isBlank() && row == candidates.firstOrNull()) Modifier.focusRequester(rowFocus) else Modifier)) { if (!busy) { anchor = row.id; selected = row } }
                }
            } else {
                val comparison = LyricsMatching.compare(media, candidate)
                item { TvAction("返回候选列表", Modifier.focusRequester(first)) { if (!busy) selected = null } }
                item { Text("${candidate.title}\n歌手：${candidate.artist.ifBlank { "未知" }}\n专辑：${candidate.album.ifBlank { "未知" }}\n版本：${comparison.version}\n时长：${if (candidate.durationMs > 0) timeLabel(candidate.durationMs) else "未知"}\n来源：LRCLIB · ${candidate.id}\n资源版本：${candidate.revision.take(12)}", color = Ink) }
                item { Text(comparison.reasons.joinToString("；"), color = Amber) }
                val preview = candidate.preview()
                item { Text(if (candidate.instrumental) "服务标记为纯音乐，无可绑定歌词。" else preview.ifBlank { "候选没有有效歌词" }, color = Ink, fontSize = 20.sp) }
                item { Text("候选排序仅供参考，请核对歌手、版本和时长；确认后可在歌词菜单撤销。" + if (media.segment != null) " CUE 候选按当前分轨时间绑定。" else "", color = Muted) }
                if (!candidate.instrumental && candidate.text.isNotBlank()) item {
                    TvAction(if (busy) "正在绑定…" else "确认绑定此候选") {
                        if (!busy) {
                            busy = true
                            request = scope.launch {
                                try { assets.bindCandidate(media, candidate, expected); ensureActive(); applied() }
                                catch (cancelled: CancellationException) { throw cancelled }
                                catch (_: Exception) { status = "绑定失败，音乐身份或存储可能已变化，请刷新后重试。" }
                                finally { busy = false }
                            }
                        }
                    }
                }
                if (status.startsWith("绑定失败")) item { Text(status, color = Amber) }
            }
            item { TvAction("返回歌词设置", onClick = ::back) }
        }
    }
    if (editing) MusicSearchDialog(title, artist, ::closeEdit, { newTitle, newArtist ->
        title = newTitle; artist = newArtist; candidates = emptyList(); status = "搜索词已修改，点击搜索候选。"; closeEdit()
    })
}

@Composable internal fun MusicSearchDialog(title: String, artist: String, close: () -> Unit, save: (String, String) -> Unit, label: String = "修改歌词搜索词", titleHint: String = "曲名") {
    var track by remember { mutableStateOf(title) }; var singer by remember { mutableStateOf(artist) }
    val first = remember { FocusRequester() }; val second = remember { FocusRequester() }; val done = remember { FocusRequester() }
    TvDialog(close) {
        Column(Modifier.widthIn(max = 660.dp).background(Raised).padding(24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(label, color = Amber, fontSize = 25.sp)
            InputField(track, { track = it.take(300) }, titleHint, Modifier.fillMaxWidth().focusRequester(first).focusProperties { down = second })
            InputField(singer, { singer = it.take(300) }, "歌手（可空）", Modifier.fillMaxWidth().focusRequester(second).focusProperties { down = done; up = first })
            TvAction("保存搜索词", Modifier.focusRequester(done)) { if (track.isNotBlank()) save(track.trim(), singer.trim()) }
            TvAction("取消", onClick = close)
        }
    }
    LaunchedEffect(Unit) { first.requestFocus() }
}
