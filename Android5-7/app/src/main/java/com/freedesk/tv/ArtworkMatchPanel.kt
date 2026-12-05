package com.freedesk.tv

import android.net.Uri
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Text
import kotlinx.coroutines.*

@Composable internal fun ArtworkMatchPanel(media: Media, close: () -> Unit, applied: () -> Unit, online: MusicArtworkOnline? = null) {
    val context = LocalContext.current
    val provider = remember(context, online) { online ?: MusicArtworkOnline(context) }
    val assets = remember(context) { MusicAssets(context) }; val expected = remember(media) { assets.stamp(media) }
    val scope = rememberCoroutineScope(); val list = rememberLazyListState()
    var enabled by remember { mutableStateOf(provider.enabled()) }
    var album by remember { mutableStateOf(media.album.take(300)) }; var artist by remember { mutableStateOf(media.albumArtist.ifBlank { media.artist }.take(300)) }
    var editing by remember { mutableStateOf(false) }; var page by remember { mutableStateOf(ArtworkPage(emptyList(), -1, 0)) }
    var selected by remember { mutableStateOf<ArtworkRelease?>(null) }; var anchor by remember { mutableStateOf("") }
    var fronts by remember { mutableStateOf<List<ArtworkFront>>(emptyList()) }; var imageIndex by remember { mutableIntStateOf(0) }
    var preview by remember { mutableStateOf<ArtworkPreview?>(null) }; var status by remember { mutableStateOf("只发送专辑名和歌手；不上传音频、路径或 NAS 凭证。不使用艺人照片代替专辑封面。") }
    var busy by remember { mutableStateOf(false) }; var generation by remember { mutableIntStateOf(0) }; var request by remember { mutableStateOf<Job?>(null) }
    val first = remember { FocusRequester() }; val rowFocus = remember { FocusRequester() }; val editFocus = remember { FocusRequester() }
    fun back() {
        generation++; request?.cancel(); busy = false
        if (selected != null) { selected = null; preview = null; fronts = emptyList() } else close()
    }
    fun closeEdit() { editing = false; scope.launch { withFrameNanos { }; editFocus.requestFocus() } }
    fun search(offset: Int = 0) {
        val token = ++generation; request?.cancel(); page = ArtworkPage(emptyList(), -1, offset); anchor = ""; busy = true; status = "正在搜索发行版本…"
        request = scope.launch {
            try {
                val result = provider.search(album, artist, offset); ensureActive(); require(assets.stamp(media) == expected); page = result
                status = if (page.releases.isEmpty()) "未找到发行候选，可修改专辑名和歌手。" else "本页 ${page.releases.size} 项 · ${if (page.count >= 0) "服务返回共 ${page.count} 项" else "总数未知"} · 请选择发行版本预览，不自动绑定。"
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) { status = failure.message?.take(150) ?: "封面搜索失败，可重试；播放不受影响。" }
            finally { if (generation == token) busy = false }
        }
    }
    fun load(release: ArtworkRelease, index: Int = 0, refresh: Boolean = false) {
        val replacing = selected?.id == release.id && preview != null
        val token = ++generation; request?.cancel(); selected = release; anchor = release.id; busy = true
        if (!replacing) preview = null
        status = "正在读取所选版本的正面封面…"
        request = scope.launch {
            try {
                val rows = provider.fronts(release, refresh); ensureActive(); require(assets.stamp(media) == expected); fronts = rows
                val nextIndex = index.coerceIn(0, (fronts.size - 1).coerceAtLeast(0))
                val front = fronts.getOrNull(nextIndex)
                if (front == null) {
                    preview = null; status = "此发行版本暂无正面封面，可返回选择其他版本。"
                    list.scrollToItem(0); withFrameNanos { }; first.requestFocus()
                }
                else {
                    val result = provider.preview(release, front, refresh); ensureActive(); require(assets.stamp(media) == expected)
                    imageIndex = nextIndex; preview = result; status = "正面封面 ${imageIndex + 1}/${fronts.size} · ${if (front.approved) "社区审核通过" else "未标注社区审核通过"}"
                }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) {
                preview = null; status = failure.message?.take(150) ?: "封面读取失败，可重试。"
                list.scrollToItem(0); withFrameNanos { }; first.requestFocus()
            }
            finally { if (generation == token) busy = false }
        }
    }
    BackHandler(onBack = ::back)
    LaunchedEffect(selected, page) {
        withFrameNanos { }
        if (selected == null && page.releases.isNotEmpty()) {
            list.scrollToItem(6 + page.releases.indexOfFirst { it.id == anchor }.coerceAtLeast(0)); withFrameNanos { }; rowFocus.requestFocus()
        } else { list.scrollToItem(0); withFrameNanos { }; first.requestFocus() }
    }
    TvDialog(onDismissRequest = ::back) {
        LazyColumn(Modifier.widthIn(max = 800.dp).heightIn(max = 640.dp).background(Raised).padding(24.dp), state = list, verticalArrangement = Arrangement.spacedBy(12.dp)) {
            item { Text("在线专辑封面 · ${media.title}", fontSize = 25.sp, color = Amber) }
            val release = selected
            if (release == null) {
                item { TvAction(if (enabled) "MusicBrainz／CAA：已开启（手动搜索）" else "开启 MusicBrainz／CAA 封面搜索", Modifier.focusRequester(first)) {
                    if (!busy) { provider.enable(!enabled); enabled = !enabled; status = if (enabled) "点击搜索才发送专辑名和歌手。" else "已关闭在线封面搜索，已确认封面仍可离线使用。" }
                } }
                item { Text("专辑：${album.ifBlank { "未填，请修改搜索词" }} · 歌手：${artist.ifBlank { "未填" }}", color = Ink) }
                item { TvAction("修改封面搜索词", Modifier.focusRequester(editFocus)) { if (!busy) editing = true } }
                item { TvAction(if (busy) "取消封面搜索" else "搜索发行候选") {
                    if (busy) { generation++; request?.cancel(); busy = false; status = "已取消搜索" }
                    else if (enabled) search() else status = "请先开启在线封面搜索。"
                } }
                item { Text(status, color = Muted) }
                items(page.releases, key = { it.id }) { row ->
                    TvAction("${row.title} · ${row.artist.ifBlank { "艺人未知" }} · ${row.date.ifBlank { "日期未知" }} · ${row.country.ifBlank { "地区未知" }}",
                        Modifier.fillMaxWidth().then(if (row.id == anchor || anchor.isBlank() && row == page.releases.firstOrNull()) Modifier.focusRequester(rowFocus) else Modifier)) { if (!busy) load(row) }
                }
                if (page.offset > 0) item { TvAction("上一页发行版本") { if (!busy) search((page.offset - 25).coerceAtLeast(0)) } }
                if (page.releases.size == 25 && (page.count < 0 || page.offset + 25 < page.count)) item { TvAction("下一页发行版本") { if (!busy) search(page.offset + 25) } }
            } else {
                item(key = "release-return") { TvAction("返回发行候选", Modifier.focusRequester(first), onClick = ::back) }
                item { Text("专辑：${release.title}\n歌手：${release.artist.ifBlank { "未知" }}\n版本：${release.version.ifBlank { "未标注" }}\n发行：${release.date.ifBlank { "未知" }} · ${release.country.ifBlank { "未知" }}\n状态：${release.status.ifBlank { "未知" }}\n来源：MusicBrainz／Cover Art Archive\n发行 ID：${release.id}", color = Ink) }
                item { Text(release.reasons(media).joinToString("；"), color = Amber) }
                item { Text(status, color = Muted) }
                val image = preview
                if (image != null) {
                    item { coil.compose.AsyncImage(model = coil.request.ImageRequest.Builder(context).data(Uri.fromFile(image.file)).memoryCacheKey(image.digest).build(), contentDescription = "所选发行版本正面封面", modifier = Modifier.size(180.dp)) }
                    item { Text("图片 ID：${image.front.id} · 内容版本：${image.digest.take(12)}\n请核对专辑名、歌手和发行版本；绑定后可撤销。", color = Muted) }
                    item(key = "cover-confirm") { TvAction(if (busy) "正在读取封面，暂不可绑定" else "确认绑定此专辑封面") {
                        if (!busy) {
                            busy = true; request = scope.launch {
                                try { assets.bindCoverCandidate(media, image, expected); ensureActive(); applied() }
                                catch (cancelled: CancellationException) { throw cancelled }
                                catch (_: Exception) { status = "绑定失败，请刷新曲目身份或重新预览封面。" }
                                finally { busy = false }
                            }
                        }
                    } }
                }
                if (fronts.size > 1) item(key = "next-front") { TvAction("下一张正面封面") { if (!busy) load(release, (imageIndex + 1) % fronts.size) } }
                item(key = "cover-reload") { TvAction("重新读取正面封面") { if (!busy) load(release, imageIndex, refresh = true) } }
            }
            item(key = "settings-return") { TvAction("返回封面设置", onClick = ::back) }
        }
    }
    if (editing) MusicSearchDialog(album, artist, ::closeEdit, { newAlbum, newArtist ->
        album = newAlbum; artist = newArtist; page = ArtworkPage(emptyList(), -1, 0); status = "搜索词已修改，点击搜索发行候选。"; closeEdit()
    }, label = "修改封面搜索词", titleHint = "专辑名")
}
