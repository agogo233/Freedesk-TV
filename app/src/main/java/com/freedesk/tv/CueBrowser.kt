package com.freedesk.tv

import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.unit.dp
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSourceInputStream
import androidx.media3.datasource.DataSpec
import androidx.tv.material3.Text
import kotlinx.coroutines.*

internal object CueRepository {
    suspend fun remote(context: Context, locationId: String, cueUrl: String): List<Media> = withContext(Dispatchers.IO) {
        val registry = MusicLocations(context); val location = registry.get(locationId)
        val cuePath = location.relative(cueUrl)
        val source: DataSource = if (location.kind == "smb") SmbDataSource(context, locationId, cuePath) else WebDavDataSource(context, locationId, cuePath, callTimeoutSeconds = 15)
        val sheet = DataSourceInputStream(source, DataSpec.Builder().setUri(Uri.parse(cueUrl)).build()).use { CueParser.parse(it.readBytesBounded(1024 * 1024)) }
        val normalized = sheet.copy(tracks = sheet.tracks.map { it.copy(file = CueParser.resolvePath(cuePath, it.file)) })
        val files = normalized.tracks.map { it.file }.distinct().associateWith { path ->
            ensureActive(); require(isMusicFile(path) && musicFormatIssue(path) == null) { "CUE 引用了当前不支持的音频格式" }
            MusicMetadataReader.read(context, location, path, location.resolve(path), path.substringAfterLast('/'))
        }
        ensureActive(); require(registry.get(locationId) == location) { "音乐位置已变化，请重新打开 CUE" }
        normalized.media(stableId(locationId, cuePath), files)
    }

    suspend fun local(context: Context, root: String, cueUri: String, cuePath: String): List<Media> = withContext(Dispatchers.IO) {
        val sheet = context.contentResolver.openInputStream(Uri.parse(cueUri))?.use { CueParser.parse(it.readBytesBounded(1024 * 1024)) }
            ?: error("CUE 文件不可读")
        val normalized = sheet.copy(tracks = sheet.tracks.map { it.copy(file = CueParser.resolvePath(cuePath, it.file)) })
        val folders = LocalFolders(context)
        val files = normalized.tracks.map { it.file }.distinct().associateWith { path ->
            ensureActive(); require(isMusicFile(path) && musicFormatIssue(path) == null) { "CUE 引用了当前不支持的音频格式" }
            var current = root
            val parts = path.split('/')
            var entry: LocalEntry? = null
            for ((index, name) in parts.withIndex()) {
                entry = folders.list(root, current).filter { it.name == name }.singleOrNull() ?: error("CUE 引用的文件不存在或同名冲突")
                if (index < parts.lastIndex) { require(entry.directory) { "CUE 目录无效" }; current = entry.uri }
            }
            val audio = entry ?: error("CUE 音频不存在"); require(!audio.directory)
            val retriever = MediaMetadataRetriever()
            try { retriever.setDataSource(context, Uri.parse(audio.uri)); MusicMetadataReader.enrich(audio.media(), retriever) }
            finally { retriever.release() }
        }
        ensureActive(); normalized.media(stableId(root, cueUri), files)
    }
}

@Composable internal fun CueBrowser(identity: String, load: suspend () -> List<Media>, close: () -> Unit,
                                    batch: (List<Media>, Boolean) -> Unit, start: (List<Media>, Int) -> Unit) {
    var songs by remember { mutableStateOf(emptyList<Media>()) }
    var message by remember { mutableStateOf("正在读取 CUE 与实际音频时长…") }
    var loading by remember { mutableStateOf(true) }
    var revision by remember { mutableIntStateOf(0) }
    var anchor by rememberSaveable(identity) { mutableStateOf("") }
    val first = remember { FocusRequester() }; val track = remember { FocusRequester() }
    val list = androidx.compose.foundation.lazy.rememberLazyListState()
    BackHandler(onBack = close)
    LaunchedEffect(identity, revision) {
        loading = true; songs = emptyList()
        try { songs = load(); message = "${songs.size} 个分轨 · 时间为当前曲目相对时间" }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (failure: Exception) { message = failure.message?.takeIf { it.startsWith("CUE") || it.startsWith("无法确认 CUE") } ?: "CUE 读取失败，请检查文件、连接或授权" }
        finally { loading = false }
        withFrameNanos { }
        val index = songs.indexOfFirst { it.id == anchor }
        if (index >= 0) { list.scrollToItem(index); withFrameNanos { }; track.requestFocus() } else first.requestFocus()
    }
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("CUE 分轨"); Text(message)
        androidx.compose.foundation.lazy.LazyRow(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            item { TvAction("返回 CUE 所在目录", Modifier.focusRequester(first), onClick = close) }
            if (!loading) item { TvAction("重新读取 CUE") { revision++ } }
            if (songs.isNotEmpty()) {
                item { TvAction("播放整张 CUE") { anchor = songs.first().id; start(songs, 0) } }
                item { TvAction("整张 CUE 加入队列") { batch(songs, false) } }
            }
        }
        if (songs.isNotEmpty()) Text("最后分轨按实际文件时长结束；歌词可在播放页选择整轨文件或当前分轨时间基准。")
        LazyColumn(Modifier.weight(1f), state = list, verticalArrangement = Arrangement.spacedBy(8.dp)) {
            itemsIndexed(songs, key = { _, media -> media.id }) { index, media ->
                TvAction("${media.trackNumber}. ${media.title} · ${timeLabel(media.durationMs)}", Modifier.fillMaxWidth().then(if (media.id == anchor) Modifier.focusRequester(track) else Modifier)) {
                    anchor = media.id; start(songs, index)
                }
            }
        }
    }
}
