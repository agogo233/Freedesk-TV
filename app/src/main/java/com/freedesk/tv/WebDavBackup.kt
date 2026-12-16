package com.freedesk.tv

import android.content.Context
import android.util.Xml
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Text
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.xmlpull.v1.XmlPullParser
import java.net.URI
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

internal data class WebDavBackupSnapshot(
    val name: String,
    val uri: URI,
    val sizeBytes: Long = 0L,
)

/**
 * WebDAV 云端备份与一键还原服务（复用 NasSettings 加密凭据存储 + Migration 脱敏快照引擎，API 21+ 兼容）。
 */
internal object WebDavBackupService {
    private const val BACKUP_PREFIX = "freedesk-tv-backup-"
    private const val MAX_SNAPSHOT_BYTES = 8 * 1024 * 1024
    private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()
    private val XML_MEDIA = "application/xml; charset=utf-8".toMediaType()
    private const val PROPFIND_BODY = """<?xml version="1.0" encoding="utf-8"?><d:propfind xmlns:d="DAV:"><d:prop><d:resourcetype/><d:getcontentlength/></d:prop></d:propfind>"""

    fun settings(context: Context): NasSettings =
        NasSettings(context.applicationContext, "webdav-backup", validate = { WebDav.location(it) })

    fun buildSnapshotUri(root: URI, fileName: String): URI {
        val basePath = root.rawPath.orEmpty().trimEnd('/')
        return URI(root.scheme, null, root.host, root.port, "$basePath/$fileName", null, null)
    }

    suspend fun uploadSnapshot(context: Context, credentials: NasCredentials): String = withContext(Dispatchers.IO) {
        val root = WebDav.location(credentials.address)
        val payload = Migration.export(context)
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        val fileName = "$BACKUP_PREFIX$stamp.json"
        val target = buildSnapshotUri(root, fileName)
        val req = WebDav.request(credentials, target)
            .put(payload.toByteArray(Charsets.UTF_8).toRequestBody(JSON_MEDIA))
            .build()
        WebDav.client.newCall(req).execute().use { resp ->
            require(resp.code in setOf(200, 201, 204)) { WebDav.status(resp.code) }
        }
        "已成功备份至 WebDAV：$fileName"
    }

    suspend fun listSnapshots(credentials: NasCredentials): List<WebDavBackupSnapshot> = withContext(Dispatchers.IO) {
        val root = WebDav.location(credentials.address)
        val req = WebDav.request(credentials, root)
            .header("Depth", "1")
            .method("PROPFIND", PROPFIND_BODY.toRequestBody(XML_MEDIA))
            .build()
        val xmlBytes = WebDav.client.newCall(req).execute().use { resp ->
            require(resp.code == 207) { WebDav.status(resp.code) }
            resp.body?.byteStream()?.use { it.readBytesBounded(4 * 1024 * 1024) } ?: error("WebDAV 返回空目录")
        }
        parseBackupSnapshots(xmlBytes, root)
    }

    suspend fun restoreSnapshot(
        context: Context,
        credentials: NasCredentials,
        snapshotUri: URI,
        replaceConflicts: Boolean = false,
    ): String = withContext(Dispatchers.IO) {
        val req = WebDav.request(credentials, snapshotUri).get().build()
        val text = WebDav.client.newCall(req).execute().use { resp ->
            require(resp.code == 200) { WebDav.status(resp.code) }
            resp.body?.byteStream()?.use { it.readBytesBounded(MAX_SNAPSHOT_BYTES).toString(Charsets.UTF_8) }
                ?: error("云端备份文件为空")
        }
        Migration.apply(context, text, replaceConflicts = replaceConflicts)
    }

    internal fun parseBackupSnapshots(xmlBytes: ByteArray, root: URI): List<WebDavBackupSnapshot> {
        val parser = Xml.newPullParser().apply {
            setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, true)
            setInput(xmlBytes.inputStream(), "UTF-8")
        }
        val out = mutableListOf<WebDavBackupSnapshot>()
        var href = ""
        var size = 0L
        var isCollection = false
        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            if (event == XmlPullParser.START_TAG) {
                when (parser.name.lowercase(Locale.US)) {
                    "response" -> { href = ""; size = 0L; isCollection = false }
                    "href" -> href = runCatching { parser.nextText().trim() }.getOrDefault("")
                    "getcontentlength" -> size = runCatching { parser.nextText().trim().toLong() }.getOrDefault(0L)
                    "collection" -> isCollection = true
                }
            } else if (event == XmlPullParser.END_TAG && parser.name.equals("response", true)) {
                if (!isCollection && href.isNotBlank()) {
                    val resolved = runCatching { root.resolve(href) }.getOrNull()
                    val name = resolved?.path?.substringAfterLast('/').orEmpty()
                    if (resolved != null && WebDav.contains(root, resolved) && name.startsWith(BACKUP_PREFIX) && name.endsWith(".json")) {
                        out += WebDavBackupSnapshot(name = name, uri = resolved, sizeBytes = size)
                    }
                }
            }
            event = parser.next()
        }
        return out.sortedByDescending { it.name }.take(30)
    }
}

@Composable
internal fun WebDavBackupDialog(onClose: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val settings = remember(context) { WebDavBackupService.settings(context) }
    val firstFocus = remember { FocusRequester() }

    var address by remember { mutableStateOf("") }
    var username by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf("") }
    var snapshots by remember { mutableStateOf<List<WebDavBackupSnapshot>>(emptyList()) }

    LaunchedEffect(settings) {
        val saved = withContext(Dispatchers.IO) { runCatching { settings.load() }.getOrNull() }
        if (saved != null) {
            address = saved.address
            username = saved.username
            password = saved.password
        }
    }

    fun currentCreds(): NasCredentials = NasCredentials(address.trim(), username.trim(), password)

    fun runTask(block: suspend () -> String) {
        if (busy) return
        busy = true
        status = "正在连接 WebDAV…"
        scope.launch {
            try {
                status = block()
            } catch (c: CancellationException) {
                throw c
            } catch (e: Throwable) {
                status = e.message?.take(100) ?: "WebDAV 操作失败，请核对地址与账号密码"
            } finally {
                busy = false
            }
        }
    }

    TvDialog(onDismissRequest = { if (!busy) onClose() }, properties = androidx.compose.ui.window.DialogProperties(usePlatformDefaultWidth = false)) {
        Box(Modifier.fillMaxSize().padding(28.dp), contentAlignment = Alignment.Center) {
            TvGlassDialogSurface(Modifier.fillMaxWidth(0.84f).widthIn(max = 780.dp).heightIn(max = 640.dp)) {
                Column(Modifier.fillMaxWidth().padding(24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text("WebDAV 云端备份与一键还原", color = Ink, fontSize = 24.sp, fontWeight = FontWeight.SemiBold)
                    Text("支持坚果云、群晖/威联通/飞牛 NAS 等标准 WebDAV；凭据采用设备加密存储，快照自动包含收藏、历史、来源、歌单与片头片尾记忆。", color = Muted, fontSize = 14.sp)

                    InputField(address, { address = it }, "WebDAV 目录地址（如 https://dav.jianguoyun.com/dav/FreedeskTV/）", Modifier.fillMaxWidth().focusRequester(firstFocus), keyboardType = KeyboardType.Uri)
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        InputField(username, { username = it }, "账号（可选）", Modifier.weight(1f))
                        InputField(password, { password = it }, "应用密码（可选）", Modifier.weight(1f), password = true)
                    }

                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        TvAction("保存并立即备份", primary = true, enabled = !busy) {
                            runTask {
                                val creds = currentCreds()
                                WebDav.location(creds.address)
                                withContext(Dispatchers.IO) { settings.save(creds) }
                                val msg = WebDavBackupService.uploadSnapshot(context, creds)
                                snapshots = runCatching { WebDavBackupService.listSnapshots(creds) }.getOrDefault(snapshots)
                                msg
                            }
                        }
                        TvAction("刷新云端快照", enabled = !busy) {
                            runTask {
                                val creds = currentCreds()
                                WebDav.location(creds.address)
                                withContext(Dispatchers.IO) { settings.save(creds) }
                                val list = WebDavBackupService.listSnapshots(creds)
                                snapshots = list
                                if (list.isEmpty()) "云端目录暂无 Freedesk-TV 备份快照" else "已读取 ${list.size} 份云端快照"
                            }
                        }
                        TvAction("清除配置", enabled = !busy) {
                            runTask {
                                withContext(Dispatchers.IO) { settings.clear() }
                                address = ""; username = ""; password = ""; snapshots = emptyList()
                                "已清除本机 WebDAV 备份凭据"
                            }
                        }
                        TvAction("关闭", enabled = !busy, onClick = onClose)
                    }

                    if (status.isNotBlank()) {
                        Text(status, color = Amber, fontSize = 15.sp, maxLines = 3)
                    }

                    if (snapshots.isEmpty()) {
                        Text(
                            "云端快照列表：填写地址后点「刷新云端快照」可列出历史备份并一键合并还原，或点「保存并立即备份」上传首份快照。",
                            color = Muted,
                            fontSize = 13.sp,
                        )
                    } else {
                        LazyColumn(Modifier.fillMaxWidth().heightIn(max = 240.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            items(snapshots, key = { it.name }) { snap ->
                                TvAction(
                                    text = snap.name,
                                    modifier = Modifier.fillMaxWidth().heightIn(min = 50.dp),
                                    supportingText = if (snap.sizeBytes > 0L) "${(snap.sizeBytes / 1024).coerceAtLeast(1)} KiB · 点击一键合并还原（保留本机回滚点）" else "点击一键合并还原",
                                    endLabel = "还原",
                                    contentAlignment = Alignment.CenterStart,
                                    showIcon = false,
                                    listRow = true,
                                    enabled = !busy,
                                ) {
                                    runTask {
                                        WebDavBackupService.restoreSnapshot(context, currentCreds(), snap.uri, replaceConflicts = false)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        LaunchedEffect(Unit) { withFrameNanos { }; runCatching { firstFocus.requestFocus() } }
    }
}
