package com.freedesk.tv

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.CancellationSignal
import android.provider.DocumentsContract as Docs
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.tv.material3.Text
import kotlinx.coroutines.*
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

data class LocalEntry(val uri: String, val name: String, val directory: Boolean, val revision: String = "", val parentUri: String = "") {
    fun media() = Media(stableId(uri), "local", uri, name.substringBeforeLast('.'), domain = "music",
        lines = listOf(PlayLine("本地目录", listOf(Episode(name, uri)))), fileRevision = revision, musicDirectory = parentUri)
}

internal fun localMusicRevision(context: Context, uri: Uri): String = runCatching {
    if (uri.scheme == "file") java.io.File(requireNotNull(uri.path)).let { if (it.isFile) stableId(it.length().toString(), it.lastModified().toString()) else "" }
    else context.contentResolver.query(uri, arrayOf(Docs.Document.COLUMN_SIZE, Docs.Document.COLUMN_LAST_MODIFIED), null, null, null)?.use { cursor ->
        if (!cursor.moveToFirst() || cursor.isNull(0) && cursor.isNull(1)) ""
        else stableId(if (cursor.isNull(0)) "" else cursor.getLong(0).toString(), if (cursor.isNull(1)) "" else cursor.getLong(1).toString())
    }.orEmpty()
}.getOrDefault("")

class LocalFolders(private val context: Context) {
    private val preferences = context.getSharedPreferences("music-folder", Context.MODE_PRIVATE)
    fun root(): String = preferences.getString("root", "").orEmpty()
    fun save(uri: Uri) {
        require(uri.scheme == "content" && compatIsTreeUri(uri)) { "请选择系统提供的目录" }
        context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        check(preferences.edit().putString("root", uri.toString()).commit()) { "目录授权未保存" }
    }
    suspend fun list(root: String, current: String, includeAssets: Boolean = false, configsOnly: Boolean = false): List<LocalEntry> = coroutineScope {
        val tree = Uri.parse(root)
        val folder = Uri.parse(current)
        require(compatIsTreeUri(tree) && folder.authority == tree.authority && Docs.getTreeDocumentId(folder) == Docs.getTreeDocumentId(tree)) { "目录超出授权来源" }
        val signal = CancellationSignal()
        suspendCancellableCoroutine { continuation ->
            val worker = launch(Dispatchers.IO) {
                try {
                    val id = if (Docs.isDocumentUri(context, folder)) Docs.getDocumentId(folder) else Docs.getTreeDocumentId(folder)
                    val children = Docs.buildChildDocumentsUriUsingTree(tree, id)
                    val result = context.contentResolver.query(children, arrayOf(Docs.Document.COLUMN_DOCUMENT_ID, Docs.Document.COLUMN_DISPLAY_NAME, Docs.Document.COLUMN_MIME_TYPE, Docs.Document.COLUMN_SIZE, Docs.Document.COLUMN_LAST_MODIFIED), null, null, null, signal)?.use { cursor ->
                        val rows = linkedMapOf<String, LocalEntry>()
                        var count = 0
                        while (cursor.moveToNext()) {
                            signal.throwIfCanceled()
                            check(++count <= 5000) { "此目录超过 5000 项，请改选较小的子目录" }
                            val docId = cursor.getString(0) ?: continue
                            val name = cursor.getString(1)?.take(1000) ?: "未命名"
                            val mime = cursor.getString(2).orEmpty()
                            val directory = mime == Docs.Document.MIME_TYPE_DIR
                            val audio = mime.startsWith("audio/") || isMusicFile(name) || isCueFile(name) || includeAssets && isMusicAssetFile(name)
                            if (directory || if (configsOnly) ConfigFileBrowser.configName(name) else audio) {
                                val uri = Docs.buildDocumentUriUsingTree(tree, docId).toString()
                                val revision = if (cursor.isNull(3) && cursor.isNull(4)) "" else stableId(if (cursor.isNull(3)) "" else cursor.getLong(3).toString(), if (cursor.isNull(4)) "" else cursor.getLong(4).toString())
                                rows[uri] = LocalEntry(uri, name, directory, revision, current)
                            }
                        }
                        rows.values.sortedWith(compareBy<LocalEntry> { !it.directory }.thenBy { it.name.lowercase() })
                    } ?: error("系统未返回目录，请检查存储设备和授权")
                    if (continuation.isActive) continuation.resume(result)
                } catch (e: Exception) { if (continuation.isActive) continuation.resumeWithException(e) }
            }
            continuation.invokeOnCancellation { signal.cancel(); worker.cancel() }
        }
    }
}

@Composable fun LocalFileBrowser(revision: Int, choose: () -> Unit, batch: (List<Media>, Boolean) -> Unit = { _, _ -> },
                                startCue: (List<Media>, Int) -> Unit = { songs, index -> batch(songs.drop(index), true) }, play: (Media, Episode) -> Unit,
                                rootOverride: String = "", rebind: () -> Unit = {}, mediaFactory: (LocalEntry) -> Media = { it.media() }) {
    val context = LocalContext.current
    val folders = remember(context) { LocalFolders(context) }
    var root by rememberSaveable { mutableStateOf(rootOverride) }
    var path by rememberSaveable { mutableStateOf(if (rootOverride.isBlank()) arrayListOf<String>() else arrayListOf(rootOverride)) }
    var names by rememberSaveable { mutableStateOf(if (rootOverride.isBlank()) arrayListOf<String>() else arrayListOf("已授权目录")) }
    var anchor by rememberSaveable { mutableStateOf("") }
    var cue by rememberSaveable { mutableStateOf("") }
    var cuePath by rememberSaveable { mutableStateOf("") }
    var entries by remember { mutableStateOf(emptyList<LocalEntry>()) }
    var message by remember { mutableStateOf(if (rootOverride.isBlank()) "选择本地或 USB 音乐目录" else "正在读取目录…") }
    var loading by remember { mutableStateOf(false) }
    var refresh by remember { mutableIntStateOf(0) }
    var cancel by remember { mutableStateOf<Job?>(null) }
    var generation by remember { mutableLongStateOf(0) }
    val list = rememberLazyListState()
    val entryFocus = remember { FocusRequester() }
    val chooseFocus = remember { FocusRequester() }
    val upFocus = remember { FocusRequester() }
    val directoryPlayFocus = remember { FocusRequester() }
    val current = path.lastOrNull().orEmpty()
    fun up() {
        if (path.size > 1) { anchor = path.last(); path = ArrayList(path.dropLast(1)); names = ArrayList(names.dropLast(1)) }
    }
    BackHandler(enabled = path.size > 1) { up() }
    LaunchedEffect(revision) {
        val saved = if (rootOverride.isNotBlank()) rootOverride else withContext(Dispatchers.IO) { folders.root() }
        if (saved != root) { root = saved; path = if (saved.isBlank()) arrayListOf() else arrayListOf(saved); names = arrayListOf("已授权目录"); anchor = "" }
        if (saved.isBlank()) chooseFocus.requestFocus()
    }
    LaunchedEffect(root, current, refresh, revision, cue) {
        if (root.isBlank() || current.isBlank() || cue.isNotBlank()) return@LaunchedEffect
        val token = ++generation
        cancel = currentCoroutineContext()[Job]; loading = true; entries = emptyList(); message = "正在读取目录…"
        try {
            entries = folders.list(root, current)
            message = if (entries.isEmpty()) "此目录没有音频或子目录" else "${entries.size} 项 · 只读取当前目录，文件仍保存在原位置"
            if (entries.isNotEmpty()) {
                list.scrollToItem(entries.indexOfFirst { it.uri == anchor }.coerceAtLeast(0)); withFrameNanos { }; entryFocus.requestFocus()
            } else { withFrameNanos { }; if (path.size > 1) upFocus.requestFocus() else chooseFocus.requestFocus() }
        } catch (e: CancellationException) { throw e }
        catch (_: SecurityException) { message = "目录授权已失效，请重新选择目录"; chooseFocus.requestFocus() }
        catch (e: Exception) { message = e.message?.take(150) ?: "目录无法读取，请检查存储设备"; chooseFocus.requestFocus() }
        finally { if (token == generation) loading = false }
    }
    if (cue.isNotBlank()) CueBrowser(cue, load = { CueRepository.local(context, root, cue, cuePath) }, close = { cue = ""; refresh++ }, batch = batch, start = startCue)
    else Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            if (rootOverride.isBlank()) TvAction("选择音乐目录", Modifier.focusRequester(chooseFocus), onClick = choose)
            else TvAction("重新选择目录", Modifier.focusRequester(chooseFocus), onClick = rebind)
            if (root.isNotBlank()) TvAction("刷新目录") { refresh++ }
            if (path.size > 1) TvAction("上级目录", Modifier.focusRequester(upFocus), onClick = ::up)
            if (loading) TvAction("取消读取") { cancel?.cancel(); loading = false; message = "已取消读取，可刷新重试" }
        }
        Text(names.joinToString(" / "))
        Text(message)
        Text("按确认打开目录或播放；返回到上级。扩展名识别不代表设备支持解码。")
        val songs = entries.filter { !it.directory && !isCueFile(it.name) && musicFormatIssue(it.name) == null }
        if (!loading && songs.isNotEmpty()) Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            TvAction("播放当前目录", Modifier.focusRequester(directoryPlayFocus).focusProperties { down = entryFocus }) { batch(songs.map { mediaFactory(it) }, true) }
            TvAction("当前目录加入队列", Modifier.focusProperties { down = entryFocus }) { batch(songs.map { mediaFactory(it) }, false) }
            Text("仅当前层级音频，不包含子目录及不支持格式")
        }
        LazyColumn(Modifier.weight(1f), state = list, verticalArrangement = Arrangement.spacedBy(8.dp)) {
            items(entries, key = { it.uri }) { entry ->
                val target = entries.firstOrNull { it.uri == anchor } ?: entries.firstOrNull()
                val issue = if (entry.directory) null else musicFormatIssue(entry.name)
                TvAction((if (entry.directory) "目录 · " else if (isCueFile(entry.name)) "CUE · " else if (issue != null) "不支持 · " else "播放 · ") + entry.name,
                    Modifier.fillMaxWidth().then(if (entry == target) Modifier.focusRequester(entryFocus) else Modifier)
                        .then(if (entry == entries.firstOrNull() && songs.isNotEmpty()) Modifier.focusProperties { up = directoryPlayFocus } else Modifier)) {
                    if (entry.directory) { path = ArrayList(path + entry.uri); names = ArrayList(names + entry.name); anchor = "" }
                    else if (isCueFile(entry.name)) { anchor = entry.uri; cuePath = (names.drop(1) + entry.name).joinToString("/"); cue = entry.uri }
                    else if (issue != null) { message = issue }
                    else { anchor = entry.uri; val media = mediaFactory(entry); play(media, media.lines.first().episodes.first()) }
                }
            }
        }
    }
}
