package com.freedesk.tv.youtube

import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.webkit.*
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.tv.material3.Text
import com.freedesk.tv.Amber
import com.freedesk.tv.Muted
import com.freedesk.tv.TvAction
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONObject

internal fun youtubePlayerHtml(id: String, packageName: String, startSeconds: Int = 0): String {
    require(youtubeVideoId(id) == id)
    require(packageName.matches(Regex("[a-zA-Z0-9_.]+")))
    require(startSeconds in 0..86400)
    // Keep official controls, branding and ads. No JavaScript interface is exposed to frames.
    return """<!doctype html><html><head><meta name="viewport" content="width=device-width,initial-scale=1">
        <meta name="referrer" content="strict-origin-when-cross-origin">
        <style>html,body,#player{margin:0;width:100%;height:100%;background:black;overflow:hidden}</style></head>
        <body><div id="player"></div><script>
        var player; window.freedeskPlayerState={ready:false,error:0,playing:false,playerState:-1,stage:'page',runtimeError:false};
        window.addEventListener('error',function(e){if(e.target===window)window.freedeskPlayerState.runtimeError=true;},true);
        function onYouTubeIframeAPIReady(){window.freedeskPlayerState.stage='api-ready';try{player=new YT.Player('player',{width:'100%',height:'100%',videoId:'$id',
          playerVars:{playsinline:1,autoplay:0,controls:1,start:$startSeconds,origin:'https://$packageName'},events:{
            onReady:function(){window.freedeskPlayerState.ready=true;window.freedeskPlayerState.stage='ready';},
            onStateChange:function(e){window.freedeskPlayerState.playerState=e.data;window.freedeskPlayerState.playing=e.data===1;},
            onError:function(e){window.freedeskPlayerState.error=e.data;window.freedeskPlayerState.stage='player-error';},
            onAutoplayBlocked:function(){window.freedeskPlayerState.blocked=true;}}});}catch(e){window.freedeskPlayerState.runtimeError=true;}}
        var tag=document.createElement('script');tag.src='https://www.youtube.com/iframe_api';
        tag.onerror=function(){window.freedeskPlayerState.error=-1;window.freedeskPlayerState.stage='script-error';};document.head.appendChild(tag);
        tag.onload=function(){if(window.freedeskPlayerState.stage==='page')window.freedeskPlayerState.stage='script-loaded';};
        </script></body></html>""".trimIndent()
}

internal fun youtubePlayerError(code: Int): String = when (code) {
    100 -> "视频不存在或未公开"
    101, 150 -> "该视频不允许嵌入播放，可在 YouTube 中打开"
    153 -> "播放器未接受应用身份，请检查 WebView 与客户端配置"
    5 -> "当前 WebView 无法播放此视频"
    2 -> "视频参数无效"
    -1 -> "无法加载 YouTube 播放器，请检查网络"
    else -> "YouTube 播放失败（$code）"
}

internal fun youtubePlayerResourceLabel(host: String?): String? {
    val normalized = host?.lowercase()?.trimEnd('.') ?: return null
    return when {
        normalized == "youtube.com" || normalized.endsWith(".youtube.com") ||
            normalized == "youtube-nocookie.com" || normalized.endsWith(".youtube-nocookie.com") -> "YouTube 播放器"
        normalized == "googlevideo.com" || normalized.endsWith(".googlevideo.com") -> "YouTube 视频流"
        else -> null
    }
}

internal fun youtubePlayerWebError(errorCode: Int, host: String?, mainFrame: Boolean): String? {
    val label = youtubePlayerResourceLabel(host) ?: if (mainFrame) "播放器网页" else return null
    val reason = when (errorCode) {
        WebViewClient.ERROR_HOST_LOOKUP -> "域名解析失败"
        WebViewClient.ERROR_TIMEOUT -> "请求超时"
        WebViewClient.ERROR_CONNECT -> "无法建立连接"
        WebViewClient.ERROR_FAILED_SSL_HANDSHAKE -> "TLS 握手失败"
        else -> "网络加载失败（$errorCode）"
    }
    return "$label：$reason"
}

internal fun youtubePlayerHttpError(statusCode: Int, host: String?, mainFrame: Boolean): String? {
    if (statusCode < 400) return null
    val label = youtubePlayerResourceLabel(host) ?: if (mainFrame) "播放器网页" else return null
    return "$label 请求失败（HTTP $statusCode）"
}

internal fun youtubePlayerStateLabel(state: Int): String = when (state) {
    -1 -> "未开始"
    0 -> "已结束"
    1 -> "正在播放"
    2 -> "已暂停"
    3 -> "正在缓冲"
    5 -> "已就绪，等待播放"
    else -> "未知（$state）"
}

@SuppressLint("SetJavaScriptEnabled")
@Composable
internal fun YouTubePlayer(item: YouTubeItem, onStarted: () -> Unit, onClose: () -> Unit) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val closeFocus = remember { FocusRequester() }
    var web by remember { mutableStateOf<WebView?>(null) }
    var ready by remember(item.id) { mutableStateOf(false) }
    var message by remember(item.id) { mutableStateOf("正在连接官方播放器…") }
    var remembered by remember(item.id) { mutableStateOf(false) }
    var resumeSeconds by remember(item.id) { mutableIntStateOf(0) }
    var suspended by remember { mutableStateOf(false) }
    var attempt by remember { mutableIntStateOf(0) }
    var playerState by remember(item.id, attempt) { mutableIntStateOf(-1) }
    var stage by remember(item.id, attempt) { mutableStateOf("等待网页响应") }
    var webIssue by remember(item.id, attempt) { mutableStateOf("") }
    var rendererGone by remember(item.id, attempt) { mutableStateOf(false) }
    var scriptIssue by remember(item.id, attempt) { mutableStateOf("") }
    var diagnostics by remember { mutableStateOf(false) }
    var connection by remember { mutableStateOf("") }
    var checking by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val repository = remember { YouTubeRepository() }
    BackHandler(onBack = onClose)
    DisposableEffect(lifecycle, web) {
        val target = web
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE) {
                // Abandon the document as well as requesting pause: no hidden iframe may keep audio alive.
                target?.evaluateJavascript("if(window.player&&player.pauseVideo)player.pauseVideo()", null)
                target?.loadUrl("about:blank"); target?.onPause(); suspended = true
            }
            if (event == Lifecycle.Event.ON_RESUME && suspended) { suspended = false; ready = false; attempt++ }
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    LaunchedEffect(web, item.id, attempt) {
        val target = web ?: return@LaunchedEffect
        var polls = 0
        while (isActive) {
            target.evaluateJavascript("(function(){var s=window.freedeskPlayerState||{};if(window.player&&player.getCurrentTime)s.position=player.getCurrentTime();return JSON.stringify(s);})()") { value ->
                runCatching {
                    val decoded = org.json.JSONTokener(value).nextValue() as? String ?: return@runCatching
                    val state = JSONObject(decoded)
                    ready = state.optBoolean("ready")
                    playerState = state.optInt("playerState", -1)
                    val position = state.optDouble("position", -1.0)
                    if (position.isFinite() && position >= 0) resumeSeconds = position.toInt().coerceIn(0, 86400)
            stage = when (state.optString("stage")) { "page" -> "应用网页已启动，等待官方脚本"; "script-loaded" -> "官方脚本已加载，等待 API"; "api-ready" -> "官方 API 已加载，等待播放器"; "ready" -> "官方播放器已就绪"; "player-error" -> "YouTube 播放器返回错误"; "script-error" -> "YouTube 官方播放器脚本加载失败"; else -> "等待网页响应" }
                    if (state.optInt("error") != 0) message = youtubePlayerError(state.getInt("error"))
                    else if (state.optBoolean("runtimeError")) message = "播放器网页运行失败，请检查或更新系统 WebView"
                    else if (ready) message = if (state.optBoolean("blocked")) "请在官方播放器中点击播放" else "使用官方播放器控件开始播放；按返回退出"
                    if (state.optBoolean("playing") && !remembered) { remembered = true; onStarted() }
                }
            }
            delay(500)
            if (!ready && ++polls == 40 && webIssue.isBlank()) message = "播放器尚未就绪，请打开连接诊断检查网络与系统 WebView"
        }
    }
    Column(Modifier.fillMaxSize().background(androidx.compose.ui.graphics.Color.Black).padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            TvAction("返回 YouTube", Modifier.focusRequester(closeFocus), onClick = onClose)
            TvAction("重试连接") { ready = false; message = "正在重新连接…"; attempt++ }
            TvAction("连接诊断") { diagnostics = !diagnostics }
            TvAction("在 YouTube 中打开") {
                val intent = Intent(Intent.ACTION_VIEW, Uri.parse("https://www.youtube.com/watch?v=${item.id}"))
                    .addCategory(Intent.CATEGORY_BROWSABLE)
                val handler = runCatching {
                    context.packageManager.resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY)?.activityInfo?.packageName
                }.getOrNull()
                val problem = youtubeExternalHandlerProblem(handler)
                if (problem != null) message = problem
                else runCatching { context.startActivity(intent) }
                    .onFailure { message = "无法打开 YouTube，请检查应用或浏览器是否已启用" }
            }
        }
        Text(message, color = Amber, maxLines = 2)
        if (webIssue.isNotBlank()) Text(webIssue, color = Amber, maxLines = 2)
        if (diagnostics) Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            val webVersion = remember {
                runCatching {
                    if (android.os.Build.VERSION.SDK_INT >= 26) WebView.getCurrentWebViewPackage()?.versionName.orEmpty() else "系统内置"
                }.getOrDefault("未知")
            }
            Text("$stage · 系统 WebView $webVersion", color = Muted)
            Text("YouTube 播放器 Cookie：已允许第三方 Cookie", color = Muted)
            Text("播放器状态：${youtubePlayerStateLabel(playerState)} · 位置 ${resumeSeconds} 秒", color = Muted)
            if (scriptIssue.isNotBlank()) Text(scriptIssue, color = Muted, maxLines = 2)
            Text(connection, color = Muted, maxLines = 2)
            TvAction(if (checking) "正在检测…" else "检测官方接口连接", enabled = !checking) {
                checking = true
                scope.launch { try { connection = repository.checkPlayerConnection() } finally { checking = false } }
            }
        }
        key(item.id, attempt) {
            if (!rendererGone) {
            AndroidView(factory = { ctx -> WebView(ctx).apply {
                settings.javaScriptEnabled = true; settings.domStorageEnabled = true
                settings.allowFileAccess = false; settings.allowContentAccess = false
                settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                settings.mediaPlaybackRequiresUserGesture = true
                CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
                webViewClient = object : WebViewClient() {
                    override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean = request.isForMainFrame
                    override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                        if (android.os.Build.VERSION.SDK_INT >= 23) {
                            youtubePlayerWebError(error.errorCode, request.url.host, request.isForMainFrame)?.let { webIssue = it }
                        }
                    }
                    @Suppress("DEPRECATION")
                    override fun onReceivedError(view: WebView, errorCode: Int, description: String?, failingUrl: String?) {
                        if (android.os.Build.VERSION.SDK_INT < 23) {
                            val host = failingUrl?.let { runCatching { Uri.parse(it).host }.getOrNull() }
                            youtubePlayerWebError(errorCode, host, true)?.let { webIssue = it }
                        }
                    }
                    override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, errorResponse: WebResourceResponse) {
                        youtubePlayerHttpError(errorResponse.statusCode, request.url.host, request.isForMainFrame)?.let { webIssue = it }
                    }
                    override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                        webIssue = "播放器网页进程已退出，请重试连接"; rendererGone = true; return true
                    }
                }
                webChromeClient = object : WebChromeClient() {
                    override fun onConsoleMessage(consoleMessage: ConsoleMessage): Boolean {
                        if (consoleMessage.messageLevel() == ConsoleMessage.MessageLevel.ERROR) {
                            val label = youtubePlayerResourceLabel(Uri.parse(consoleMessage.sourceId()).host)
                            if (label != null) scriptIssue = "$label 页面脚本异常（第 ${consoleMessage.lineNumber()} 行）"
                        }
                        return true
                    }
                }
                loadDataWithBaseURL("https://${ctx.packageName}/", youtubePlayerHtml(item.id, ctx.packageName, resumeSeconds), "text/html", "UTF-8", null)
                web = this
            } }, modifier = Modifier.fillMaxWidth().weight(1f), onRelease = { view ->
                if (web === view) web = null
                view.stopLoading(); view.loadUrl("about:blank"); view.destroy()
            })
            }
        }
    }
    LaunchedEffect(item.id) { withFrameNanos { }; closeFocus.requestFocus() }
}
