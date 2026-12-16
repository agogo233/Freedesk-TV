package com.freedesk.tv

import android.graphics.BitmapFactory
import android.util.Base64
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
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
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

data class PanProviderSpec(
    val id: String,
    val label: String,
    val qrHint: String,
    val clearAction: String,
    val statusKey: String,
    val configuredKey: String,
)

internal val PAN_PROVIDER_SPECS: List<PanProviderSpec> = listOf(
    PanProviderSpec(
        id = "quark",
        label = "夸克网盘",
        qrHint = "使用手机「夸克」App 扫码确认，登录成功后即可解锁 4K 夸克原画。",
        clearAction = "clearQuarkCookie",
        statusKey = "quarkLoginText",
        configuredKey = "quarkCookie",
    ),
    PanProviderSpec(
        id = "ucCookie",
        label = "UC 网盘 (Cookie)",
        qrHint = "使用手机「UC 浏览器」App 扫码确认（SVIP 原画优先使用 Cookie）。",
        clearAction = "clearUc",
        statusKey = "ucCookieLoginText",
        configuredKey = "ucCookie",
    ),
    PanProviderSpec(
        id = "ucToken",
        label = "UC 网盘 (TV Token)",
        qrHint = "使用手机「UC」App 扫码获取 TV Token（非 SVIP 或 TV 播放线路备用）。",
        clearAction = "clearUc",
        statusKey = "ucTvTokenLoginText",
        configuredKey = "ucTvToken",
    ),
    PanProviderSpec(
        id = "pan115",
        label = "115 网盘",
        qrHint = "使用「115」App 或支付宝小程序扫码确认，解锁 115 4K 原盘资源。",
        clearAction = "clearPan115Cookie",
        statusKey = "pan115LoginText",
        configuredKey = "pan115Cookie",
    ),
    PanProviderSpec(
        id = "baidu",
        label = "百度网盘",
        qrHint = "使用手机「百度网盘」App 扫码确认登录。",
        clearAction = "clearBaiduCookie",
        statusKey = "baiduLoginText",
        configuredKey = "baiduCookie",
    ),
    PanProviderSpec(
        id = "pan189",
        label = "天翼云盘",
        qrHint = "使用手机「天翼云盘」App 扫码确认（如需账号密码/验证码请用手机扫码打开完整网页）。",
        clearAction = "clearPan189Cookie",
        statusKey = "pan189CookieText",
        configuredKey = "pan189Cookie",
    ),
    PanProviderSpec(
        id = "ali",
        label = "阿里云盘",
        qrHint = "使用手机「阿里云盘」App 扫码授权，支持阿里云盘 4K 原画及分享资源直连。",
        clearAction = "clearAliToken",
        statusKey = "aliLoginText",
        configuredKey = "aliToken",
    ),
    PanProviderSpec(
        id = "pan123",
        label = "123 云盘",
        qrHint = "使用手机「123 云盘」App 扫码或网页版配置 Token，解锁 123 云盘高速直链。",
        clearAction = "clearPan123Token",
        statusKey = "pan123LoginText",
        configuredKey = "pan123Token",
    ),
    PanProviderSpec(
        id = "guangya",
        label = "光鸭网盘",
        qrHint = "使用手机「光鸭」App 扫码确认登录。",
        clearAction = "clearGuangYaToken",
        statusKey = "guangYaLoginText",
        configuredKey = "guangYaToken",
    ),
    PanProviderSpec(
        id = "bili",
        label = "哔哩哔哩",
        qrHint = "使用手机「哔哩哔哩」App 扫码确认，解锁 4K / 高帧率画质。",
        clearAction = "clearBiliCookie",
        statusKey = "biliLoginText",
        configuredKey = "biliCookie",
    ),
)

internal const val PAN_TAB_PROXY = "__proxy__"
internal const val PAN_TAB_WEB = "__web__"

data class PanConfigEndpoint(
    val localPort: Int,
    val lanHost: String = "",
) {
    val localConfigUrl: String get() = "http://127.0.0.1:$localPort/proxy?do=pan&action=config"
    val lanConfigUrl: String get() = if (lanHost.isNotBlank()) "http://$lanHost:$localPort/proxy?do=pan&action=config" else localConfigUrl
}

data class PanConfigRequest(
    val source: Source,
    val initialProvider: String = "quark",
    val autoStartQr: Boolean = false,
    val fallbackWebUrl: String = "",
)

data class PanProviderState(
    val statusText: String = "未扫码",
    val configured: Boolean = false,
    val lengthHint: Int = 0,
)

data class PanGoProxyState(
    val started: Boolean = false,
    val statusText: String = "未启动",
    val modeText: String = "",
    val architectureText: String = "",
    val host: String = "",
    val lastError: String = "",
)

data class PanConfigStatus(
    val providers: Map<String, PanProviderState> = emptyMap(),
    val threadProxyMode: String = "go",
    val threadProxyModeText: String = "Go多线程",
    val panOrderText: String = "",
    val goProxy: PanGoProxyState = PanGoProxyState(),
)

data class PanLoginStartResult(
    val ok: Boolean,
    val taskId: String = "",
    val qrUrl: String = "",
    val message: String = "",
)

data class PanLoginPollResult(
    val status: String = "",
    val terminal: Boolean = false,
    val message: String = "",
)

data class SpiderActionOutcome(
    val message: String = "",
    val configUrl: String? = null,
    val qrText: String = "",
    val qrTitle: String = "",
    val openPanConfig: Boolean = false,
)

internal fun isPanConfigSource(source: Source): Boolean {
    if (source.kind != 3) return false
    val api = source.url.lowercase()
    val name = source.name.lowercase()
    val key = source.siteKey.lowercase()
    return "panconfig" in api || key == "wexconfig" ||
        ("配置" in name && "中心" in name)
}

internal fun findPanConfigSource(sources: List<Source>, preferredOrigin: String = ""): Source? {
    val eligible = sources.filter { it.enabled && it.supported && isPanConfigSource(it) }
    if (eligible.isEmpty()) return null
    if (preferredOrigin.isNotBlank()) {
        eligible.firstOrNull { it.origin == preferredOrigin }?.let { return it }
    }
    return eligible.first()
}

internal fun inferInitialPanProvider(title: String, category: String = "", lineName: String = ""): String {
    val combined = "$title $category $lineName".lowercase()
    return when {
        "网页版配置" in combined || "19988" in combined -> PAN_TAB_WEB
        "多线程" in combined || "goproxy" in combined || "go多线程" in combined -> PAN_TAB_PROXY
        "夸克" in combined || "quark" in combined -> "quark"
        "uc" in combined && "token" in combined -> "ucToken"
        "uc" in combined || "优视" in combined -> "ucCookie"
        "115" in combined -> "pan115"
        "百度" in combined || "baidu" in combined -> "baidu"
        "天翼" in combined || "189" in combined -> "pan189"
        "阿里" in combined || "ali" in combined -> "ali"
        "123" in combined -> "pan123"
        "光鸭" in combined || "guangya" in combined -> "guangya"
        "哔哩" in combined || "bili" in combined -> "bili"
        else -> "quark"
    }
}

internal fun shouldAutoStartPanQr(title: String): Boolean {
    val lower = title.lowercase()
    return ("扫码" in lower || "登录" in lower) &&
        "清除" !in lower && "手动" !in lower && "注册" !in lower && "网页" !in lower
}

internal fun parsePanConfigStatus(jsonText: String): PanConfigStatus {
    val obj = JSONObject(jsonText.ifBlank { "{}" })
    val providers = linkedMapOf<String, PanProviderState>()
    for (spec in PAN_PROVIDER_SPECS) {
        val statusText = obj.optString(spec.statusKey).ifBlank { "未扫码" }
        val configured = obj.optBoolean(spec.configuredKey, false) ||
            statusText.contains("已登录") || statusText.contains("已配置")
        val lengthHint = obj.optInt("${spec.configuredKey}Length", 0)
        providers[spec.id] = PanProviderState(statusText = statusText, configured = configured, lengthHint = lengthHint)
    }
    val goObj = obj.optJSONObject("goProxy")
    val goProxy = if (goObj != null) {
        PanGoProxyState(
            started = goObj.optBoolean("started", false),
            statusText = goObj.optString("statusText").ifBlank { if (goObj.optBoolean("started", false)) "已启动" else "未启动" },
            modeText = goObj.optString("modeText"),
            architectureText = goObj.optString("architectureText"),
            host = goObj.optString("host"),
            lastError = goObj.optString("lastError"),
        )
    } else PanGoProxyState()
    return PanConfigStatus(
        providers = providers,
        threadProxyMode = obj.optString("threadProxyMode", "go").ifBlank { "go" },
        threadProxyModeText = obj.optString("threadProxyModeText", "Go多线程").ifBlank { "Go多线程" },
        panOrderText = obj.optString("panOrderText"),
        goProxy = goProxy,
    )
}

internal fun parsePanLoginStart(jsonText: String): PanLoginStartResult {
    val obj = JSONObject(jsonText.ifBlank { "{}" })
    val code = obj.optInt("code", -1)
    val taskId = obj.optString("taskId").trim()
    val qrUrl = obj.optString("qrUrl").trim()
    val msg = obj.optString("msg").trim()
    return PanLoginStartResult(
        ok = code == 0 && qrUrl.isNotBlank(),
        taskId = taskId,
        qrUrl = qrUrl,
        message = msg.ifBlank { if (code == 0) "请使用对应网盘 App 扫码确认" else "生成二维码失败" },
    )
}

internal fun parsePanLoginPoll(jsonText: String): PanLoginPollResult {
    val obj = JSONObject(jsonText.ifBlank { "{}" })
    return PanLoginPollResult(
        status = obj.optString("status").trim(),
        terminal = obj.optBoolean("terminal", false),
        message = obj.optString("msg").trim(),
    )
}

/** 解析标准 TVBox `Spider.action()` 返回文本或 JSON 指令，绝不暴露敏感凭据。 */
internal fun parseSpiderActionOutcome(raw: String, fallbackTitle: String = ""): SpiderActionOutcome {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return SpiderActionOutcome()
    val directConfigUrl = extractLocalConfigUrl(trimmed)
    if (trimmed.startsWith("{") && trimmed.endsWith("}")) {
        val obj = runCatching { JSONObject(trimmed) }.getOrNull()
        if (obj != null) {
            val msg = obj.optString("msg").ifBlank { obj.optString("message") }.trim()
            val title = obj.optString("title").ifBlank { fallbackTitle }.trim()
            val qr = obj.optString("qrcode").ifBlank { obj.optString("qrUrl") }.trim()
            val urlField = obj.optString("url").trim()
            val configUrl = extractLocalConfigUrl(urlField) ?: extractLocalConfigUrl(msg) ?: directConfigUrl
            val openPan = configUrl != null && ("do=pan" in configUrl || ":19988" in configUrl)
            return SpiderActionOutcome(
                message = msg,
                configUrl = configUrl,
                qrText = qr,
                qrTitle = title,
                openPanConfig = openPan,
            )
        }
    }
    if (directConfigUrl != null) {
        val openPan = "do=pan" in directConfigUrl || ":19988" in directConfigUrl
        return SpiderActionOutcome(
            message = trimmed.take(160),
            configUrl = directConfigUrl,
            openPanConfig = openPan,
        )
    }
    return SpiderActionOutcome(message = trimmed.take(160))
}

internal object PanConfigClient {
    private fun getLoopback(port: Int, query: String, timeoutMs: Int = 8_000): String {
        require(port in 1..65535) { "本地配置代理端口无效" }
        val url = URL("http://127.0.0.1:$port/proxy?do=pan&$query")
        val conn = (url.openConnection(java.net.Proxy.NO_PROXY) as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = timeoutMs
            readTimeout = timeoutMs
            useCaches = false
            setRequestProperty("Cache-Control", "no-store")
        }
        try {
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else (conn.errorStream ?: conn.inputStream)
            val text = stream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            require(code in 200..299) { "配置中心响应异常（HTTP $code）" }
            return text
        } finally {
            conn.disconnect()
        }
    }

    private fun enc(value: String): String = URLEncoder.encode(value, "UTF-8")

    suspend fun fetchStatus(port: Int): PanConfigStatus = withContext(Dispatchers.IO) {
        parsePanConfigStatus(getLoopback(port, "action=status"))
    }

    suspend fun startLogin(port: Int, provider: String): PanLoginStartResult = withContext(Dispatchers.IO) {
        parsePanLoginStart(getLoopback(port, "action=loginStart&provider=${enc(provider)}", timeoutMs = 15_000))
    }

    suspend fun pollLogin(port: Int, provider: String, taskId: String): PanLoginPollResult = withContext(Dispatchers.IO) {
        parsePanLoginPoll(getLoopback(port, "action=loginPoll&provider=${enc(provider)}&taskId=${enc(taskId)}", timeoutMs = 12_000))
    }

    suspend fun cancelLogin(port: Int, provider: String, taskId: String) = withContext(Dispatchers.IO) {
        runCatching { getLoopback(port, "action=loginCancel&provider=${enc(provider)}&taskId=${enc(taskId)}", timeoutMs = 4_000) }
    }

    suspend fun setThreadProxyMode(port: Int, mode: String): String = withContext(Dispatchers.IO) {
        val raw = getLoopback(port, "action=setThreadProxyMode&value=${enc(mode)}")
        runCatching { JSONObject(raw).optString("msg") }.getOrNull().orEmpty().ifBlank { "多线程代理模式已更新" }
    }

    suspend fun clearProvider(port: Int, clearAction: String): String = withContext(Dispatchers.IO) {
        val raw = getLoopback(port, "action=${enc(clearAction)}")
        runCatching { JSONObject(raw).optString("msg") }.getOrNull().orEmpty().ifBlank { "已清除当前登录状态" }
    }
}

@Composable
internal fun PanConfigCenterDialog(
    request: PanConfigRequest,
    onClose: (loggedInChanged: Boolean) -> Unit,
) {
    val context = LocalContext.current
    val app = context.applicationContext as? FreedeskApplication
    val repo = remember(context) { CatalogRepository(context) }
    val scope = rememberCoroutineScope()
    val display = LocalTvDisplay.current
    val primaryActionFocus = remember { FocusRequester() }
    val closeFocus = remember { FocusRequester() }

    var endpoint by remember(request.source.id) { mutableStateOf<PanConfigEndpoint?>(null) }
    var status by remember(request.source.id) { mutableStateOf<PanConfigStatus?>(null) }
    var selectedTab by remember(request) { mutableStateOf(request.initialProvider.ifBlank { "quark" }) }
    var loading by remember(request.source.id) { mutableStateOf(true) }
    var statusMessage by remember(request.source.id) { mutableStateOf("正在连接网盘配置中心…") }
    var statusIsError by remember(request.source.id) { mutableStateOf(false) }

    var activeQrProvider by remember { mutableStateOf("") }
    var activeTaskId by remember { mutableStateOf("") }
    var activeQrUrl by remember { mutableStateOf("") }
    var pollJob by remember { mutableStateOf<Job?>(null) }
    var loggedInChanged by remember { mutableStateOf(false) }
    var webDialogOpen by remember { mutableStateOf(false) }

    DisposableEffect(app) {
        val releaseKeepAlive = app?.sourceRuntime?.acquireKeepAlive()
        onDispose {
            pollJob?.cancel()
            val ep = endpoint
            val p = activeQrProvider
            val t = activeTaskId
            if (ep != null && p.isNotBlank() && t.isNotBlank()) {
                scope.launch(Dispatchers.IO) { PanConfigClient.cancelLogin(ep.localPort, p, t) }
            }
            releaseKeepAlive?.invoke()
        }
    }

    fun cancelActiveQr(quiet: Boolean = false) {
        pollJob?.cancel()
        pollJob = null
        val ep = endpoint
        val p = activeQrProvider
        val t = activeTaskId
        activeQrProvider = ""
        activeTaskId = ""
        activeQrUrl = ""
        if (ep != null && p.isNotBlank() && t.isNotBlank()) {
            scope.launch { PanConfigClient.cancelLogin(ep.localPort, p, t) }
        }
        if (!quiet) {
            statusMessage = "已取消扫码登录"
            statusIsError = false
        }
    }

    suspend fun refreshStatusInternal(ep: PanConfigEndpoint, silent: Boolean = false) {
        if (!silent) loading = true
        val prevProviders = status?.providers
        runCatching { PanConfigClient.fetchStatus(ep.localPort) }
            .onSuccess { latest ->
                if (prevProviders != null && prevProviders != latest.providers) {
                    loggedInChanged = true
                }
                status = latest
                statusIsError = false
                if (!silent && activeQrUrl.isBlank()) {
                    statusMessage = "已连接配置中心 · 当前代理：${latest.threadProxyModeText}（${latest.goProxy.statusText}）"
                }
            }
            .onFailure { err ->
                if (!silent) {
                    statusIsError = true
                    statusMessage = "读取配置中心状态失败：${err.message?.take(60) ?: "请重试"}"
                }
            }
        if (!silent) loading = false
    }

    fun startQrLogin(spec: PanProviderSpec) {
        val ep = endpoint ?: return
        cancelActiveQr(quiet = true)
        val beforeState = status?.providers?.get(spec.id)
        val wasConfigured = beforeState?.configured == true
        val beforeLength = beforeState?.lengthHint ?: 0
        statusMessage = "正在生成「${spec.label}」登录二维码…"
        statusIsError = false
        pollJob = scope.launch {
            try {
                val started = PanConfigClient.startLogin(ep.localPort, spec.id)
                if (!started.ok) {
                    statusIsError = true
                    statusMessage = started.message
                    return@launch
                }
                activeQrProvider = spec.id
                activeTaskId = started.taskId
                activeQrUrl = started.qrUrl
                statusIsError = false
                statusMessage = started.message
                if (started.taskId.isBlank()) return@launch
                var tick = 0
                while (isActive) {
                    delay(1_500)
                    tick++
                    val polled = runCatching { PanConfigClient.pollLogin(ep.localPort, spec.id, started.taskId) }.getOrNull()
                    val pollSucceeded = polled != null && polled.status.lowercase() in setOf("success", "ok", "done", "confirmed", "logged_in", "configured")
                    if (pollSucceeded) {
                        activeQrProvider = ""
                        activeTaskId = ""
                        activeQrUrl = ""
                        loggedInChanged = true
                        statusIsError = false
                        statusMessage = polled?.message?.ifBlank { null } ?: "${spec.label}登录成功，已解锁 4K 原画播放"
                        refreshStatusInternal(ep)
                        return@launch
                    }
                    // 双保险状态兜底：当 pollLogin 瞬时超时/任务已消费或每 2 轮轮询时，主动核对后端实时配置状态
                    if (polled == null || polled.terminal || tick % 2 == 0) {
                        val latest = runCatching { PanConfigClient.fetchStatus(ep.localPort) }.getOrNull()
                        if (latest != null) {
                            status = latest
                            val after = latest.providers[spec.id]
                            val becameConfigured = after != null && after.configured &&
                                (!wasConfigured || (after.lengthHint > 0 && after.lengthHint != beforeLength))
                            if (becameConfigured) {
                                activeQrProvider = ""
                                activeTaskId = ""
                                activeQrUrl = ""
                                loggedInChanged = true
                                statusIsError = false
                                statusMessage = "${spec.label}登录成功（${after.statusText}），已解锁 4K 原画播放"
                                return@launch
                            }
                        }
                    }
                    if (polled != null && polled.terminal) {
                        activeQrProvider = ""
                        activeTaskId = ""
                        activeQrUrl = ""
                        statusIsError = true
                        statusMessage = polled.message.ifBlank { "二维码已失效，请重新生成" }
                        refreshStatusInternal(ep)
                        return@launch
                    }
                    if (polled != null && polled.message.isNotBlank()) statusMessage = polled.message
                }
            } catch (err: CancellationException) {
                throw err
            } catch (err: Throwable) {
                statusIsError = true
                statusMessage = "扫码登录异常：${err.message?.take(60) ?: "请重试"}"
            }
        }
    }

    LaunchedEffect(request.source.id) {
        loading = true
        statusMessage = "正在启动配置中心服务…"
        statusIsError = false
        runCatching { repo.proxyInfo(request.source) }
            .onSuccess { ep ->
                endpoint = ep
                refreshStatusInternal(ep)
                if (request.autoStartQr) {
                    PAN_PROVIDER_SPECS.firstOrNull { it.id == selectedTab }?.let(::startQrLogin)
                }
            }
            .onFailure { err ->
                loading = false
                statusIsError = true
                statusMessage = "无法启动配置中心：${err.message?.take(80) ?: "请先在来源页批准配置中心运行包"}"
            }
        runCatching { primaryActionFocus.requestFocus() }
    }

    // 当停留在「手机扫码完整配置页」时，每 3 秒通过本地回环静默检查一次状态，手机端登录完成后电视自动刷新
    LaunchedEffect(selectedTab, endpoint) {
        val ep = endpoint ?: return@LaunchedEffect
        if (selectedTab != PAN_TAB_WEB) return@LaunchedEffect
        while (isActive) {
            delay(3_000)
            refreshStatusInternal(ep, silent = true)
        }
    }

    val webConfigUrl = endpoint?.lanConfigUrl?.takeIf { it.isNotBlank() }
        ?: request.fallbackWebUrl.takeIf { it.isNotBlank() }
        ?: ""
    val selectedSpec = remember(selectedTab) { PAN_PROVIDER_SPECS.firstOrNull { it.id == selectedTab } }

    TvDialog(
        onDismissRequest = { onClose(loggedInChanged) },
        properties = androidx.compose.ui.window.DialogProperties(usePlatformDefaultWidth = false),
        constrainToViewport = false,
    ) {
        Box(Modifier.fillMaxSize().tvControlPadding(display), contentAlignment = Alignment.Center) {
            TvGlassDialogSurface(Modifier.fillMaxWidth(0.90f).fillMaxHeight(0.88f)) {
            Column(
                Modifier
                    .fillMaxSize()
                    .padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Column(Modifier.weight(1f)) {
                        Text("4K 网盘配置中心", color = Ink, fontSize = 23.sp, fontWeight = FontWeight.SemiBold)
                        val goInfo = status?.goProxy
                        val sub = if (goInfo != null) {
                            "代理模式：${status?.threadProxyModeText.orEmpty()} · Go服务：${goInfo.statusText}" +
                                if (goInfo.architectureText.isNotBlank()) "（${goInfo.architectureText}）" else ""
                        } else "扫码登录夸克 / UC / 115 / 百度等网盘，解锁 4K 原画直播"
                        Text(sub, color = Muted, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    TvAction("刷新状态", enabled = !loading && endpoint != null) {
                        endpoint?.let { ep -> scope.launch { refreshStatusInternal(ep) } }
                    }
                    TvAction("关闭", Modifier.focusRequester(closeFocus), onClick = { onClose(loggedInChanged) })
                }

                TvSurfaceCard(focused = false, modifier = Modifier.fillMaxWidth(), cornerRadius = 10.dp) {
                    Box(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 9.dp)) {
                        Text(
                            statusMessage,
                            color = if (statusIsError) ErrorText else Amber,
                            fontSize = 15.sp,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }

                Row(Modifier.fillMaxWidth().weight(1f), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                    // 左栏：网盘与代理模式列表
                    LazyColumn(
                        Modifier.width(280.dp).fillMaxHeight(),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                        contentPadding = PaddingValues(4.dp),
                    ) {
                        items(PAN_PROVIDER_SPECS, key = { it.id }) { spec ->
                            val st = status?.providers?.get(spec.id)
                            val tag = st?.statusText ?: "读取中"
                            TvAction(
                                "${spec.label} · $tag",
                                Modifier.fillMaxWidth(),
                                selected = selectedTab == spec.id,
                            ) {
                                if (selectedTab != spec.id) {
                                    cancelActiveQr(quiet = true)
                                    selectedTab = spec.id
                                }
                            }
                        }
                        item(key = PAN_TAB_PROXY) {
                            TvAction(
                                "多线程代理 · ${status?.threadProxyModeText ?: "Go多线程"}",
                                Modifier.fillMaxWidth(),
                                selected = selectedTab == PAN_TAB_PROXY,
                            ) {
                                cancelActiveQr(quiet = true)
                                selectedTab = PAN_TAB_PROXY
                            }
                        }
                        item(key = PAN_TAB_WEB) {
                            TvAction(
                                "手机扫码完整配置页",
                                Modifier.fillMaxWidth(),
                                selected = selectedTab == PAN_TAB_WEB,
                                glyph = ActionGlyph.QR,
                            ) {
                                cancelActiveQr(quiet = true)
                                selectedTab = PAN_TAB_WEB
                            }
                        }
                    }

                    // 右栏：当前网盘扫码区 / 代理设置 / 完整网页二维码
                    TvSurfaceCard(focused = false, modifier = Modifier.weight(1f).fillMaxHeight(), cornerRadius = 14.dp) {
                    Column(
                        Modifier
                            .fillMaxSize()
                            .verticalScroll(rememberScrollState())
                            .padding(18.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        when {
                            selectedSpec != null -> {
                                val st = status?.providers?.get(selectedSpec.id)
                                Text(selectedSpec.label, color = Ink, fontSize = 22.sp, fontWeight = FontWeight.SemiBold)
                                Text(
                                    "当前状态：${st?.statusText ?: "读取中"}",
                                    color = if (st?.configured == true) Success else Amber,
                                    fontSize = 16.sp,
                                )
                                Text(selectedSpec.qrHint, color = Muted, fontSize = 15.sp)
                                FlowRow(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                    TvAction(
                                        if (activeQrProvider == selectedSpec.id && activeQrUrl.isNotBlank()) "刷新二维码" else "生成扫码登录二维码",
                                        Modifier.focusRequester(primaryActionFocus),
                                        primary = true,
                                        enabled = endpoint != null && !loading,
                                    ) { startQrLogin(selectedSpec) }
                                    if (activeQrProvider == selectedSpec.id && activeQrUrl.isNotBlank()) {
                                        TvAction("取消扫码") { cancelActiveQr(quiet = false) }
                                    }
                                    if (st?.configured == true) {
                                        TvAction("清除登录", enabled = endpoint != null) {
                                            val ep = endpoint ?: return@TvAction
                                            cancelActiveQr(quiet = true)
                                            scope.launch {
                                                runCatching { PanConfigClient.clearProvider(ep.localPort, selectedSpec.clearAction) }
                                                    .onSuccess { msg ->
                                                        loggedInChanged = true
                                                        statusIsError = false
                                                        statusMessage = msg
                                                        refreshStatusInternal(ep)
                                                    }
                                                    .onFailure { err ->
                                                        statusIsError = true
                                                        statusMessage = "清除失败：${err.message?.take(60) ?: "请重试"}"
                                                    }
                                            }
                                        }
                                    }
                                }
                                if (activeQrProvider == selectedSpec.id && activeQrUrl.isNotBlank()) {
                                    Row(
                                        Modifier.fillMaxWidth().padding(top = 6.dp),
                                        horizontalArrangement = Arrangement.spacedBy(18.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        PanQrVisual(activeQrUrl, sizeDp = if (display.compactHeight) 172.dp else 220.dp)
                                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                            Text("请用手机对应网盘 App 扫一扫", color = Ink, fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
                                            Text("扫码并在手机端点击确认后，电视将自动检测登录成功并保存 Cookie。", color = Muted, fontSize = 14.sp)
                                        }
                                    }
                                }
                            }
                            selectedTab == PAN_TAB_PROXY -> {
                                val mode = status?.threadProxyMode ?: "go"
                                val go = status?.goProxy
                                Text("4K 多线程代理模式", color = Ink, fontSize = 22.sp, fontWeight = FontWeight.SemiBold)
                                Text(
                                    "当前模式：${status?.threadProxyModeText ?: "Go多线程"} · Go 服务：${go?.statusText ?: "未知"}",
                                    color = Amber,
                                    fontSize = 16.sp,
                                )
                                Text(
                                    "Go 多线程代理性能更高，适合 4K 原画高码率；若某些影片出现 Go 代理断流，可一键切至 Java 内置多线程代理。",
                                    color = Muted,
                                    fontSize = 15.sp,
                                )
                                if (go != null && go.lastError.isNotBlank()) {
                                    Text("Go 最近错误：${go.lastError}", color = ErrorText, fontSize = 14.sp)
                                }
                                FlowRow(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                    TvAction(
                                        "切换到 Go 多线程",
                                        Modifier.focusRequester(primaryActionFocus),
                                        primary = mode != "go",
                                        selected = mode == "go",
                                        enabled = endpoint != null,
                                    ) {
                                        val ep = endpoint ?: return@TvAction
                                        scope.launch {
                                            runCatching { PanConfigClient.setThreadProxyMode(ep.localPort, "go") }
                                                .onSuccess { statusMessage = it; statusIsError = false; refreshStatusInternal(ep) }
                                                .onFailure { statusMessage = "切换失败"; statusIsError = true }
                                        }
                                    }
                                    TvAction(
                                        "切换到 Java 多线程",
                                        primary = mode == "go",
                                        selected = mode == "java",
                                        enabled = endpoint != null,
                                    ) {
                                        val ep = endpoint ?: return@TvAction
                                        scope.launch {
                                            runCatching { PanConfigClient.setThreadProxyMode(ep.localPort, "java") }
                                                .onSuccess { statusMessage = it; statusIsError = false; refreshStatusInternal(ep) }
                                                .onFailure { statusMessage = "切换失败"; statusIsError = true }
                                        }
                                    }
                                }
                            }
                            else -> {
                                Text("手机扫码打开网页版完整配置中心", color = Ink, fontSize = 22.sp, fontWeight = FontWeight.SemiBold)
                                Text(
                                    "如需配置移动/迅雷短信验证码登录、123 网盘账号密码、Emby/AList/WebDAV 或手动粘贴 Cookie，请用手机扫码打开完整网页配置中心。",
                                    color = Muted,
                                    fontSize = 15.sp,
                                )
                                if (webConfigUrl.isNotBlank()) {
                                    Row(
                                        Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.spacedBy(18.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        PairingQrCodeCard(webConfigUrl, sizeDp = if (display.compactHeight) 168.dp else 210.dp)
                                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                            Text(webConfigUrl, color = Amber, fontSize = 15.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                            Text("请确保手机与电视连接同一 Wi-Fi / 局域网。", color = Muted, fontSize = 14.sp)
                                            TvAction(
                                                "在电视内直接打开网页",
                                                Modifier.focusRequester(primaryActionFocus),
                                                primary = true,
                                            ) { webDialogOpen = true }
                                        }
                                    }
                                } else {
                                    Text("配置中心地址尚未就绪，请点击右上角「刷新状态」。", color = Amber, fontSize = 15.sp)
                                }
                            }
                        }
                    }
                    }
                }
            }
            }
        }
    }

    if (webDialogOpen && webConfigUrl.isNotBlank()) {
        LocalConfigWebDialog(webConfigUrl) {
            webDialogOpen = false
            endpoint?.let { ep -> scope.launch { refreshStatusInternal(ep) } }
        }
    }
}

@Composable
internal fun PanQrVisual(qrUrl: String, sizeDp: androidx.compose.ui.unit.Dp = 210.dp) {
    if (qrUrl.startsWith("data:image/", ignoreCase = true)) {
        val bitmap = remember(qrUrl) {
            runCatching {
                val base64Part = qrUrl.substringAfter("base64,", "")
                if (base64Part.isBlank()) null
                else {
                    val bytes = Base64.decode(base64Part, Base64.DEFAULT)
                    BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.asImageBitmap()
                }
            }.getOrNull()
        }
        if (bitmap != null) {
            Box(
                Modifier
                    .size(sizeDp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(Color.White)
                    .border(1.dp, Color(0xFFE2E8F0), RoundedCornerShape(12.dp))
                    .padding(10.dp),
                contentAlignment = Alignment.Center,
            ) {
                Image(bitmap, contentDescription = "扫码登录二维码", modifier = Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
            }
            return
        }
    }
    PairingQrCodeCard(qrUrl, sizeDp = sizeDp)
}

@Composable
internal fun ActionQrDialog(title: String, qrText: String, onClose: () -> Unit) {
    val closeFocus = remember { FocusRequester() }
    val compactHeight = LocalTvDisplay.current.compactHeight
    TvDialog(onDismissRequest = onClose) {
        TvGlassDialogSurface(Modifier.fillMaxWidth().widthIn(max = 560.dp)) {
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(title.ifBlank { "扫码操作" }, color = Ink, fontSize = 22.sp, fontWeight = FontWeight.SemiBold)
            PanQrVisual(qrText, sizeDp = if (compactHeight) 168.dp else 232.dp)
            if (!qrText.startsWith("data:image/", ignoreCase = true)) {
                Text(qrText, color = Amber, fontSize = 14.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
            TvAction("关闭", Modifier.focusRequester(closeFocus), primary = true, onClick = onClose)
        }
        }
        LaunchedEffect(Unit) { closeFocus.requestFocus() }
    }
}
