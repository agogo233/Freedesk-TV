package com.freedesk.tv

import android.content.Context
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Text
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.net.URI
import java.net.URLEncoder

/**
 * 统一云盘 / AList / 局域网影音专区（模块 1）：
 * - 零后台常驻线程，仅在用户主动打开弹窗浏览时发起按需目录请求；
 * - 完整支持 AList v3 API（匿名 / 账号密码 / Token）、WebDAV 与 SMB2/3 局域网 NAS；
 * - 自动识别视频与蓝光原盘（.iso / .m2ts）以及同目录同前缀外挂字幕（.srt / .ass / .ssa / .vtt）。
 */
internal object CloudMediaMatcher {
    private val VIDEO_EXTS = setOf(
        "mp4", "mkv", "ts", "m2ts", "avi", "mov", "flv", "webm", "m3u8", "wmv", "mpg", "mpeg", "rmvb", "iso", "vob",
    )
    private val SUBTITLE_EXTS = setOf("srt", "ass", "ssa", "vtt")

    fun extOf(name: String): String = name.substringAfterLast('.', "").lowercase()

    fun isVideo(name: String): Boolean = extOf(name) in VIDEO_EXTS

    fun isBlurayIso(name: String): Boolean = extOf(name) == "iso"

    fun isSubtitle(name: String): Boolean = extOf(name) in SUBTITLE_EXTS

    /** 在同目录文件列表中匹配同名或同前缀外挂字幕（优先简体中文 / 完全同名）。 */
    fun matchCompanionSubtitle(videoName: String, siblingNames: Collection<String>): String? {
        val stem = videoName.substringBeforeLast('.', videoName).trim()
        if (stem.isEmpty()) return null
        val lowerStem = stem.lowercase()
        val candidates = siblingNames.filter { isSubtitle(it) }.filter { sub ->
            val subStem = sub.substringBeforeLast('.', sub).lowercase()
            subStem == lowerStem || subStem.startsWith("$lowerStem.") || subStem.startsWith("${lowerStem}_") || subStem.startsWith("${lowerStem}-")
        }
        if (candidates.isEmpty()) return null
        return candidates.minByOrNull { sub ->
            val lower = sub.lowercase()
            when {
                lower.substringBeforeLast('.') == lowerStem -> 0
                "chs" in lower || "zh" in lower || "sc" in lower || "简体" in lower || "中字" in lower -> 1
                else -> 2
            }
        }
    }

    fun formatSize(bytes: Long): String = when {
        bytes <= 0L -> ""
        bytes >= 1024L * 1024L * 1024L -> String.format("%.2f GB", bytes.toDouble() / (1024.0 * 1024.0 * 1024.0))
        bytes >= 1024L * 1024L -> String.format("%.1f MB", bytes.toDouble() / (1024.0 * 1024.0))
        bytes >= 1024L -> "${bytes / 1024L} KB"
        else -> "$bytes B"
    }
}

internal data class AlistConfig(
    val baseUrl: String = "",
    val username: String = "",
    val password: String = "",
    val token: String = "",
)

internal data class AlistEntry(
    val name: String,
    val path: String,
    val isDir: Boolean,
    val size: Long = 0L,
    val rawUrl: String = "",
    val sign: String = "",
)

internal object AlistClient {
    private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()

    fun normalizeBaseUrl(raw: String): String {
        val trimmed = raw.trim().trimEnd('/')
        if (trimmed.isBlank()) return ""
        return if (trimmed.startsWith("http://", true) || trimmed.startsWith("https://", true)) trimmed else "http://$trimmed"
    }

    fun joinPath(parent: String, child: String): String {
        val base = parent.trim().let { if (it.isBlank()) "/" else it }.trimEnd('/')
        val name = child.trim().trimStart('/')
        return if (base.isEmpty()) "/$name" else "$base/$name"
    }

    fun parentPath(path: String): String {
        val clean = path.trim().trimEnd('/')
        if (clean.isEmpty() || clean == "/") return "/"
        val idx = clean.lastIndexOf('/')
        return if (idx <= 0) "/" else clean.substring(0, idx)
    }

    fun buildDownloadUrl(baseUrl: String, path: String, rawUrl: String, sign: String): String {
        if (rawUrl.startsWith("http://", true) || rawUrl.startsWith("https://", true)) return rawUrl
        val base = normalizeBaseUrl(baseUrl)
        val encodedPath = path.split('/').joinToString("/") { seg ->
            if (seg.isEmpty()) "" else URLEncoder.encode(seg, "UTF-8").replace("+", "%20")
        }
        val query = if (sign.isNotBlank()) "?sign=${URLEncoder.encode(sign, "UTF-8")}" else ""
        return "$base/d$encodedPath$query"
    }

    /** 解析 AList v3 `/api/fs/list` 响应（纯函数可单测）。 */
    fun parseListResponse(jsonText: String, currentPath: String): List<AlistEntry> {
        val root = JSONObject(jsonText)
        val code = root.optInt("code", -1)
        require(code == 200) { root.optString("message").ifBlank { "AList 返回错误码 $code" } }
        val data = root.optJSONObject("data") ?: return emptyList()
        val content = data.optJSONArray("content") ?: return emptyList()
        val out = ArrayList<AlistEntry>(content.length())
        for (i in 0 until content.length()) {
            val obj = content.optJSONObject(i) ?: continue
            val name = obj.optString("name").trim()
            if (name.isEmpty()) continue
            val isDir = obj.optBoolean("is_dir", false)
            out += AlistEntry(
                name = name,
                path = joinPath(currentPath, name),
                isDir = isDir,
                size = obj.optLong("size", 0L),
                rawUrl = obj.optString("raw_url").trim(),
                sign = obj.optString("sign").trim(),
            )
        }
        return out.sortedWith(compareBy<AlistEntry> { !it.isDir }.thenBy { it.name.lowercase() })
    }

    /** 解析 AList v3 `/api/fs/get` 响应中的直链（纯函数可单测）。 */
    fun parseGetRawUrl(jsonText: String, baseUrl: String, path: String): String {
        val root = JSONObject(jsonText)
        val code = root.optInt("code", -1)
        require(code == 200) { root.optString("message").ifBlank { "AList 获取直链失败（$code）" } }
        val data = root.optJSONObject("data") ?: error("AList 未返回文件信息")
        return buildDownloadUrl(
            baseUrl = baseUrl,
            path = path,
            rawUrl = data.optString("raw_url").trim(),
            sign = data.optString("sign").trim(),
        )
    }

    suspend fun loginIfNeeded(config: AlistConfig): String = withContext(Dispatchers.IO) {
        if (config.token.isNotBlank()) return@withContext config.token.trim()
        if (config.username.isBlank()) return@withContext ""
        val base = normalizeBaseUrl(config.baseUrl)
        require(base.isNotBlank()) { "请输入 AList 服务器地址" }
        val body = JSONObject()
            .put("username", config.username.trim())
            .put("password", config.password)
            .toString()
        val req = Request.Builder()
            .url("$base/api/auth/login")
            .post(body.toRequestBody(JSON_MEDIA))
            .build()
        HostHttp.catalog.newCall(req).execute().use { resp ->
            val text = resp.body?.byteStream()?.use { it.readBytesBounded(256 * 1024).toString(Charsets.UTF_8) }.orEmpty()
            require(resp.isSuccessful) { "AList 登录失败（HTTP ${resp.code}）" }
            val root = JSONObject(text)
            require(root.optInt("code", -1) == 200) { root.optString("message").ifBlank { "AList 账号或密码错误" } }
            root.optJSONObject("data")?.optString("token").orEmpty().trim()
        }
    }

    suspend fun list(config: AlistConfig, path: String, resolvedToken: String = ""): List<AlistEntry> = withContext(Dispatchers.IO) {
        val base = normalizeBaseUrl(config.baseUrl)
        require(base.isNotBlank()) { "请输入 AList 服务器地址" }
        val token = resolvedToken.ifBlank { loginIfNeeded(config) }
        val payload = JSONObject()
            .put("path", path.ifBlank { "/" })
            .put("password", "")
            .put("page", 1)
            .put("per_page", 200)
            .put("refresh", false)
            .toString()
        val req = Request.Builder()
            .url("$base/api/fs/list")
            .post(payload.toRequestBody(JSON_MEDIA))
            .apply { if (token.isNotBlank()) header("Authorization", token) }
            .build()
        HostHttp.catalog.newCall(req).execute().use { resp ->
            val text = resp.body?.byteStream()?.use { it.readBytesBounded(2 * 1024 * 1024).toString(Charsets.UTF_8) }.orEmpty()
            require(resp.isSuccessful) { "AList 目录读取失败（HTTP ${resp.code}）" }
            parseListResponse(text, path.ifBlank { "/" })
        }
    }

    suspend fun resolveFileUrl(config: AlistConfig, entry: AlistEntry, resolvedToken: String = ""): String = withContext(Dispatchers.IO) {
        val base = normalizeBaseUrl(config.baseUrl)
        if (entry.rawUrl.startsWith("http://", true) || entry.rawUrl.startsWith("https://", true)) {
            return@withContext entry.rawUrl
        }
        val token = resolvedToken.ifBlank { loginIfNeeded(config) }
        val payload = JSONObject().put("path", entry.path).put("password", "").toString()
        val req = Request.Builder()
            .url("$base/api/fs/get")
            .post(payload.toRequestBody(JSON_MEDIA))
            .apply { if (token.isNotBlank()) header("Authorization", token) }
            .build()
        val fetched = runCatching {
            HostHttp.catalog.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                val text = resp.body?.byteStream()?.use { it.readBytesBounded(512 * 1024).toString(Charsets.UTF_8) }.orEmpty()
                parseGetRawUrl(text, base, entry.path)
            }
        }.getOrNull()
        fetched ?: buildDownloadUrl(base, entry.path, entry.rawUrl, entry.sign)
    }
}

internal fun buildCloudVodMedia(
    sourceId: String,
    lineName: String,
    fileName: String,
    playUrl: String,
    subtitleHint: String = "",
): Pair<Media, Episode> {
    val cleanTitle = fileName.substringBeforeLast('.').ifBlank { fileName }
    val remark = buildList {
        if (CloudMediaMatcher.isBlurayIso(fileName)) add("蓝光原盘 ISO")
        if (subtitleHint.isNotBlank()) add("同目录字幕：$subtitleHint")
    }.joinToString(" · ")
    val ep = Episode(name = fileName, url = playUrl)
    val media = Media(
        id = stableId("cloud", sourceId, playUrl),
        sourceId = sourceId,
        remoteId = playUrl,
        domain = "vod",
        title = cleanTitle,
        remark = remark,
        lines = listOf(PlayLine(name = lineName, episodes = listOf(ep))),
    )
    return media to ep
}

@Composable
internal fun CloudDriveDialog(
    onDismiss: () -> Unit,
    onPlay: (Media, Episode, String) -> Unit,
    onMessage: (String) -> Unit,
) {
    var activeTab by rememberSaveable { mutableStateOf("ALIST") }
    val tabs = remember {
        listOf(
            Triple("ALIST", "AList 网盘", "AList v3 网盘"),
            Triple("WEBDAV", "WebDAV 影音", "WebDAV 影音目录"),
            Triple("SMB", "SMB 局域网 NAS", "SMB 局域网 NAS"),
        )
    }
    val tabRequesters = remember { tabs.associate { it.first to FocusRequester() } }
    val formFocus = remember { FocusRequester() }
    val scope = rememberCoroutineScope()
    var pendingFocusedTab by remember { mutableStateOf<String?>(null) }
    var statusBadge by remember(activeTab) { mutableStateOf("配置连接") }
    val palette = LocalTvPalette.current
    val activeProtocolTitle = remember(activeTab) { tabs.firstOrNull { it.first == activeTab }?.third ?: "AList v3 网盘" }

    LaunchedEffect(Unit) {
        yield()
        runCatching { tabRequesters[activeTab]?.requestFocus() }
    }
    LaunchedEffect(pendingFocusedTab) {
        val target = pendingFocusedTab ?: return@LaunchedEffect
        if (target == activeTab) return@LaunchedEffect
        delay(100L)
        activeTab = target
    }

    TvDialog(
        onDismissRequest = onDismiss,
        properties = androidx.compose.ui.window.DialogProperties(usePlatformDefaultWidth = false),
    ) {
        TvGlassDialogSurface(Modifier.fillMaxWidth(0.84f).widthIn(max = 980.dp).heightIn(max = 640.dp)) {
            Column(Modifier.fillMaxWidth().padding(22.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text("云盘 / 局域网影音专区", color = Ink, fontSize = 22.sp, fontWeight = FontWeight.SemiBold)
                    TvBadgePill("AList · WebDAV · SMB · 蓝光 ISO", tint = Amber, solidTint = true)
                    Spacer(Modifier.weight(1f))
                    TvAction("关闭", categoryChip = true, showIcon = false, onClick = onDismiss)
                }
                Row(
                    Modifier
                        .clip(TvNavShape)
                        .background(palette.surface.copy(alpha = if (palette.isDark) 0.54f else 0.78f))
                        .border(1.dp, palette.subtleOutline, TvNavShape)
                        .padding(4.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    tabs.forEach { (key, label, _) ->
                        val active = activeTab == key
                        TvAction(
                            text = label,
                            modifier = Modifier
                                .focusRequester(tabRequesters.getValue(key))
                                .onFocusChanged { if (it.isFocused) pendingFocusedTab = key },
                            selected = active,
                            tabStyle = true,
                            showIcon = false,
                        ) {
                            activeTab = key
                            pendingFocusedTab = key
                            scope.launch {
                                withFrameNanos { }
                                runCatching { formFocus.requestFocus() }
                            }
                        }
                    }
                }
                TvSurfaceCard(focused = false, modifier = Modifier.fillMaxWidth(), cornerRadius = 14.dp) {
                    Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Row(
                            Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Text(
                                "当前协议：$activeProtocolTitle",
                                color = Ink,
                                fontSize = 16.sp,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                            TvBadgePill(
                                text = statusBadge,
                                tint = if (statusBadge.startsWith("已连接")) Success else Amber,
                                solidTint = true,
                            )
                        }
                        Box(Modifier.fillMaxWidth()) {
                            when (activeTab) {
                                "ALIST" -> AlistVodBrowser(firstFocus = formFocus, onStatusBadge = { statusBadge = it }, onDismiss = onDismiss, onPlay = onPlay, onMessage = onMessage)
                                "WEBDAV" -> WebDavVodBrowser(firstFocus = formFocus, onStatusBadge = { statusBadge = it }, onDismiss = onDismiss, onPlay = onPlay)
                                else -> SmbVodBrowser(firstFocus = formFocus, onStatusBadge = { statusBadge = it }, onDismiss = onDismiss, onPlay = onPlay)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun AlistVodBrowser(
    firstFocus: FocusRequester,
    onStatusBadge: (String) -> Unit,
    onDismiss: () -> Unit,
    onPlay: (Media, Episode, String) -> Unit,
    onMessage: (String) -> Unit,
) {
    val context = LocalContext.current
    val prefs = remember(context) { context.getSharedPreferences("cloud_alist", Context.MODE_PRIVATE) }
    val scope = rememberCoroutineScope()
    var baseUrl by remember { mutableStateOf(prefs.getString("baseUrl", "").orEmpty()) }
    var username by remember { mutableStateOf(prefs.getString("username", "").orEmpty()) }
    var password by remember { mutableStateOf(prefs.getString("password", "").orEmpty()) }
    var staticToken by remember { mutableStateOf(prefs.getString("token", "").orEmpty()) }
    var activeToken by remember { mutableStateOf("") }
    var editing by rememberSaveable { mutableStateOf(baseUrl.isBlank()) }
    var currentPath by rememberSaveable { mutableStateOf("/") }
    var entries by remember { mutableStateOf<List<AlistEntry>>(emptyList()) }
    var loading by remember { mutableStateOf(false) }
    var statusText by remember { mutableStateOf("输入 AList v3 地址（例如 http://192.168.1.10:5244）；支持匿名或账号密码/Token。") }
    var job by remember { mutableStateOf<Job?>(null) }

    LaunchedEffect(editing, loading, entries.size) {
        onStatusBadge(
            when {
                loading -> "连接中…"
                editing -> "配置连接"
                else -> "已连接 · ${entries.count { it.isDir }} 目录 · ${entries.count { !it.isDir && CloudMediaMatcher.isVideo(it.name) }} 视频"
            }
        )
    }

    fun loadDir(path: String, saveConfig: Boolean = false) {
        job?.cancel()
        val cfg = AlistConfig(baseUrl, username, password, staticToken)
        loading = true
        statusText = "正在读取 AList 目录 $path …"
        job = scope.launch {
            try {
                if (saveConfig) {
                    withContext(Dispatchers.IO) {
                        prefs.edit()
                            .putString("baseUrl", AlistClient.normalizeBaseUrl(baseUrl))
                            .putString("username", username.trim())
                            .putString("password", password)
                            .putString("token", staticToken.trim())
                            .apply()
                    }
                }
                val token = activeToken.ifBlank { AlistClient.loginIfNeeded(cfg) }
                activeToken = token
                val list = AlistClient.list(cfg, path, token)
                currentPath = path
                entries = list
                editing = false
                val videos = list.count { !it.isDir && CloudMediaMatcher.isVideo(it.name) }
                val subs = list.count { !it.isDir && CloudMediaMatcher.isSubtitle(it.name) }
                statusText = "$path · ${list.count { it.isDir }} 个目录 · $videos 个视频${if (subs > 0) " · $subs 个字幕" else ""}"
            } catch (c: CancellationException) {
                throw c
            } catch (e: Exception) {
                statusText = e.message?.take(120) ?: "AList 连接失败，请核对地址与端口"
            } finally {
                loading = false
            }
        }
    }

    LaunchedEffect(Unit) {
        if (!editing && baseUrl.isNotBlank() && entries.isEmpty()) loadDir(currentPath)
    }

    BackHandler(enabled = !editing && currentPath != "/") {
        loadDir(AlistClient.parentPath(currentPath))
    }

    if (editing) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(statusText, color = Muted, fontSize = 14.sp)
            InputField(baseUrl, { baseUrl = it }, "AList 地址（如 http://192.168.1.10:5244）", Modifier.fillMaxWidth().focusRequester(firstFocus))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                InputField(username, { username = it }, "用户名（匿名留空）", Modifier.weight(1f))
                InputField(password, { password = it }, "密码（可选）", Modifier.weight(1f))
            }
            InputField(staticToken, { staticToken = it }, "或直接填写 AList Token（留空则自动用账号登录）", Modifier.fillMaxWidth())
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                TvAction(if (loading) "正在连接…" else "连接并浏览", primary = true, enabled = !loading, showIcon = false) {
                    if (baseUrl.isBlank()) {
                        statusText = "请先在上方输入 AList 服务器地址（例如 http://192.168.1.10:5244）"
                    } else {
                        activeToken = ""
                        loadDir("/", saveConfig = true)
                    }
                }
                if (entries.isNotEmpty()) TvAction("返回目录", showIcon = false) { editing = false }
            }
        }
    } else {
        Column(Modifier.fillMaxWidth().heightIn(min = 380.dp, max = 490.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (currentPath != "/") {
                    TvAction("上级目录", Modifier.focusRequester(firstFocus), categoryChip = true, showIcon = false) { loadDir(AlistClient.parentPath(currentPath)) }
                }
                TvAction("刷新", if (currentPath == "/") Modifier.focusRequester(firstFocus) else Modifier, categoryChip = true, showIcon = false) { loadDir(currentPath) }
                TvAction("配置连接", categoryChip = true, showIcon = false) { editing = true }
                Text(statusText, color = Muted, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
            }
            val visible = remember(entries) { entries.filter { it.isDir || CloudMediaMatcher.isVideo(it.name) } }
            val siblingNames = remember(entries) { entries.filterNot { it.isDir }.map { it.name } }
            LazyColumn(Modifier.weight(1f).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (visible.isEmpty() && !loading) {
                    item { Text("当前目录没有子目录或可播视频文件", color = Muted, fontSize = 15.sp) }
                }
                items(visible, key = { it.path }) { entry ->
                    val matchedSub = if (entry.isDir) null else CloudMediaMatcher.matchCompanionSubtitle(entry.name, siblingNames)
                    val tag = when {
                        entry.isDir -> "目录"
                        CloudMediaMatcher.isBlurayIso(entry.name) -> "蓝光 ISO · ${CloudMediaMatcher.formatSize(entry.size)}"
                        matchedSub != null -> "视频 · 含外挂字幕 · ${CloudMediaMatcher.formatSize(entry.size)}"
                        else -> CloudMediaMatcher.formatSize(entry.size).ifBlank { "视频" }
                    }
                    TvAction(
                        text = if (entry.isDir) "📁 ${entry.name}" else "▶ ${entry.name}",
                        supportingText = tag,
                        modifier = Modifier.fillMaxWidth(),
                        showIcon = false,
                        contentAlignment = Alignment.CenterStart,
                    ) {
                        if (entry.isDir) {
                            loadDir(entry.path)
                        } else {
                            scope.launch {
                                try {
                                    loading = true
                                    statusText = "正在获取直链：${entry.name}…"
                                    val cfg = AlistConfig(baseUrl, username, password, staticToken)
                                    val url = AlistClient.resolveFileUrl(cfg, entry, activeToken)
                                    val (media, ep) = buildCloudVodMedia("alist", "AList 直连", entry.name, url, matchedSub.orEmpty())
                                    if (!matchedSub.isNullOrBlank()) {
                                        onMessage("检测到同目录字幕：$matchedSub（可在播放器字幕中挂载）")
                                    }
                                    onDismiss()
                                    onPlay(media, ep, "AList 直连")
                                } catch (c: CancellationException) {
                                    throw c
                                } catch (e: Exception) {
                                    statusText = e.message?.take(120) ?: "无法获取视频直链"
                                } finally {
                                    loading = false
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun WebDavVodBrowser(
    firstFocus: FocusRequester,
    onStatusBadge: (String) -> Unit,
    onDismiss: () -> Unit,
    onPlay: (Media, Episode, String) -> Unit,
) {
    val context = LocalContext.current
    val settings = remember(context) { NasSettings(context.applicationContext, "cloud-vod-webdav", validate = { WebDav.location(it) }) }
    val scope = rememberCoroutineScope()
    var address by remember { mutableStateOf("") }
    var username by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var editing by rememberSaveable { mutableStateOf(true) }
    var current by rememberSaveable { mutableStateOf("") }
    var entries by remember { mutableStateOf<List<WebDavEntry>>(emptyList()) }
    var loading by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("输入 WebDAV 影视目录地址（如 http://192.168.1.10:5005/video/）；用户名留空表示匿名访问。") }
    var job by remember { mutableStateOf<Job?>(null) }

    LaunchedEffect(editing, loading, entries.size) {
        onStatusBadge(
            when {
                loading -> "连接中…"
                editing -> "配置连接"
                else -> "已连接 · ${entries.count { it.directory }} 目录 · ${entries.count { !it.directory && CloudMediaMatcher.isVideo(it.name) }} 视频"
            }
        )
    }

    fun browse(uri: URI, save: Boolean = false) {
        job?.cancel()
        val creds = NasCredentials(address, username, password)
        loading = true
        message = "正在读取 WebDAV 影视目录…"
        job = scope.launch {
            try {
                val list = WebDav.list(creds, uri)
                if (save) withContext(Dispatchers.IO) { settings.save(creds) }
                current = uri.toASCIIString()
                entries = list
                editing = false
                val videos = list.count { !it.directory && CloudMediaMatcher.isVideo(it.name) }
                message = "${list.count { it.directory }} 个目录 · $videos 个视频"
            } catch (c: CancellationException) {
                throw c
            } catch (e: Exception) {
                message = e.message?.take(140) ?: "WebDAV 连接失败，请检查地址与账号"
            } finally {
                loading = false
            }
        }
    }

    LaunchedEffect(Unit) {
        val saved = withContext(Dispatchers.IO) { runCatching { settings.load() }.getOrNull() }
        if (saved != null && saved.address.isNotBlank()) {
            address = saved.address; username = saved.username; password = saved.password
            runCatching { WebDav.location(saved.address) }.getOrNull()?.let { browse(it) }
        }
    }

    if (editing) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(message, color = Muted, fontSize = 14.sp)
            InputField(address, { address = it }, "WebDAV 地址（如 http://192.168.1.10:5005/video/）", Modifier.fillMaxWidth().focusRequester(firstFocus))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                InputField(username, { username = it }, "用户名（匿名留空）", Modifier.weight(1f))
                InputField(password, { password = it }, "密码（可选）", Modifier.weight(1f))
            }
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                TvAction(if (loading) "正在连接…" else "连接并浏览", primary = true, enabled = !loading, showIcon = false) {
                    if (address.isBlank()) {
                        message = "请先在上方输入 WebDAV 地址（例如 http://192.168.1.10:5005/video/）"
                    } else {
                        val uri = runCatching { WebDav.location(address) }.onFailure { message = it.message ?: "WebDAV 地址无效" }.getOrNull()
                        if (uri != null) browse(uri, save = true)
                    }
                }
                if (entries.isNotEmpty()) TvAction("返回目录", showIcon = false) { editing = false }
            }
        }
    } else {
        val root = remember(address) { runCatching { WebDav.location(address) }.getOrNull() }
        val loc = remember(current) { runCatching { WebDav.location(current) }.getOrNull() }
        val canUp = root != null && loc != null && root.path.trimEnd('/') != loc.path.trimEnd('/')
        Column(Modifier.fillMaxWidth().heightIn(min = 380.dp, max = 490.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (canUp) {
                    TvAction("上级目录", Modifier.focusRequester(firstFocus), categoryChip = true, showIcon = false) {
                        val parent = URI(loc!!.toASCIIString().trimEnd('/').substringBeforeLast('/') + "/")
                        if (WebDav.contains(root!!, parent)) browse(parent)
                    }
                }
                TvAction("配置连接", if (!canUp) Modifier.focusRequester(firstFocus) else Modifier, categoryChip = true, showIcon = false) { editing = true }
                Text(message, color = Muted, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
            }
            val visible = remember(entries) { entries.filter { it.directory || CloudMediaMatcher.isVideo(it.name) } }
            val siblingNames = remember(entries) { entries.filterNot { it.directory }.map { it.name } }
            LazyColumn(Modifier.weight(1f).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (visible.isEmpty() && !loading) {
                    item { Text("当前目录没有子目录或视频文件", color = Muted, fontSize = 15.sp) }
                }
                items(visible, key = { it.uri.toASCIIString() }) { entry ->
                    val matchedSub = if (entry.directory) null else CloudMediaMatcher.matchCompanionSubtitle(entry.name, siblingNames)
                    val tag = when {
                        entry.directory -> "目录"
                        CloudMediaMatcher.isBlurayIso(entry.name) -> "蓝光 ISO · WebDAV"
                        matchedSub != null -> "视频 · 含外挂字幕"
                        else -> "WebDAV 视频"
                    }
                    TvAction(
                        text = if (entry.directory) "📁 ${entry.name}" else "▶ ${entry.name}",
                        supportingText = tag,
                        modifier = Modifier.fillMaxWidth(),
                        showIcon = false,
                        contentAlignment = Alignment.CenterStart,
                    ) {
                        if (entry.directory) {
                            browse(entry.uri)
                        } else {
                            val (media, ep) = buildCloudVodMedia("vod_webdav", "WebDAV", entry.name, entry.uri.toASCIIString(), matchedSub.orEmpty())
                            onDismiss()
                            onPlay(media, ep, "WebDAV")
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SmbVodBrowser(
    firstFocus: FocusRequester,
    onStatusBadge: (String) -> Unit,
    onDismiss: () -> Unit,
    onPlay: (Media, Episode, String) -> Unit,
) {
    val context = LocalContext.current
    val settings = remember(context) { NasSettings(context.applicationContext, "cloud-vod-smb", validate = { NasLocation.parse(it) }) }
    val scope = rememberCoroutineScope()
    var address by remember { mutableStateOf("") }
    var username by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var domain by remember { mutableStateOf("") }
    var editing by rememberSaveable { mutableStateOf(true) }
    var currentUrl by rememberSaveable { mutableStateOf("") }
    var entries by remember { mutableStateOf<List<NasEntry>>(emptyList()) }
    var loading by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("输入 SMB 共享地址（如 smb://192.168.1.10/movies）；用户名留空表示访客访问。") }
    var job by remember { mutableStateOf<Job?>(null) }

    LaunchedEffect(editing, loading, entries.size) {
        onStatusBadge(
            when {
                loading -> "连接中…"
                editing -> "配置连接"
                else -> "已连接 · ${entries.count { it.directory }} 目录 · ${entries.count { !it.directory && CloudMediaMatcher.isVideo(it.name) }} 视频"
            }
        )
    }

    fun browse(target: NasLocation, save: Boolean = false) {
        job?.cancel()
        val creds = NasCredentials(address, username, password, domain)
        loading = true
        message = "正在读取局域网 SMB 共享…"
        job = scope.launch {
            try {
                val list = withContext(Dispatchers.IO) {
                    NasConnection(creds).use { it.list(target) }.also { if (save) settings.save(creds) }
                }
                currentUrl = target.url()
                entries = list
                editing = false
                val videos = list.count { !it.directory && CloudMediaMatcher.isVideo(it.name) }
                message = "${list.count { it.directory }} 个目录 · $videos 个视频"
            } catch (c: CancellationException) {
                throw c
            } catch (e: Exception) {
                message = e.message?.take(140) ?: "SMB 连接失败，请核对局域网地址与账号"
            } finally {
                loading = false
            }
        }
    }

    LaunchedEffect(Unit) {
        val saved = withContext(Dispatchers.IO) { runCatching { settings.load() }.getOrNull() }
        if (saved != null && saved.address.isNotBlank()) {
            address = saved.address; username = saved.username; password = saved.password; domain = saved.domain
            runCatching { NasLocation.parse(saved.address) }.getOrNull()?.let { browse(it) }
        }
    }

    if (editing) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(message, color = Muted, fontSize = 14.sp)
            InputField(address, { address = it }, "SMB 地址（如 smb://192.168.1.10/movies）", Modifier.fillMaxWidth().focusRequester(firstFocus))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                InputField(username, { username = it }, "用户名（访客留空）", Modifier.weight(1f))
                InputField(password, { password = it }, "密码（可选）", Modifier.weight(1f))
            }
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                TvAction(if (loading) "正在连接…" else "连接并浏览", primary = true, enabled = !loading, showIcon = false) {
                    if (address.isBlank()) {
                        message = "请先在上方输入 SMB 共享地址（例如 smb://192.168.1.10/movies）"
                    } else {
                        val loc = runCatching { NasLocation.parse(address) }.onFailure { message = it.message ?: "SMB 地址无效" }.getOrNull()
                        if (loc != null) browse(loc, save = true)
                    }
                }
                if (entries.isNotEmpty()) TvAction("返回目录", showIcon = false) { editing = false }
            }
        }
    } else {
        val currentLoc = remember(currentUrl) { runCatching { NasLocation.parse(currentUrl) }.getOrNull() }
        val rootLoc = remember(address) { runCatching { NasLocation.parse(address) }.getOrNull() }
        val parentLoc = remember(currentLoc) {
            currentLoc?.takeIf { it.path.isNotEmpty() }?.let { loc ->
                loc.copy(path = loc.path.substringBeforeLast('/', ""))
            }
        }
        val canUp = currentLoc != null && rootLoc != null && currentLoc.url() != rootLoc.url() && parentLoc != null
        Column(Modifier.fillMaxWidth().heightIn(min = 380.dp, max = 490.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (canUp) {
                    TvAction("上级目录", Modifier.focusRequester(firstFocus), categoryChip = true, showIcon = false) { parentLoc?.let { browse(it) } }
                }
                TvAction("配置连接", if (!canUp) Modifier.focusRequester(firstFocus) else Modifier, categoryChip = true, showIcon = false) { editing = true }
                Text(message, color = Muted, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
            }
            val visible = remember(entries) { entries.filter { it.directory || CloudMediaMatcher.isVideo(it.name) } }
            val siblingNames = remember(entries) { entries.filterNot { it.directory }.map { it.name } }
            LazyColumn(Modifier.weight(1f).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (visible.isEmpty() && !loading) {
                    item { Text("当前共享目录没有子目录或视频文件", color = Muted, fontSize = 15.sp) }
                }
                items(visible, key = { it.location.url() }) { entry ->
                    val matchedSub = if (entry.directory) null else CloudMediaMatcher.matchCompanionSubtitle(entry.name, siblingNames)
                    val tag = when {
                        entry.directory -> "目录"
                        CloudMediaMatcher.isBlurayIso(entry.name) -> "蓝光 ISO · SMB 局域网"
                        matchedSub != null -> "视频 · 含外挂字幕"
                        else -> "SMB 局域网视频"
                    }
                    TvAction(
                        text = if (entry.directory) "📁 ${entry.name}" else "▶ ${entry.name}",
                        supportingText = tag,
                        modifier = Modifier.fillMaxWidth(),
                        showIcon = false,
                        contentAlignment = Alignment.CenterStart,
                    ) {
                        if (entry.directory) {
                            browse(entry.location)
                        } else {
                            val (media, ep) = buildCloudVodMedia("vod_smb", "SMB 局域网", entry.name, entry.location.url(), matchedSub.orEmpty())
                            onDismiss()
                            onPlay(media, ep, "SMB 局域网")
                        }
                    }
                }
            }
        }
    }
}
