package com.freedesk.tv

import android.annotation.SuppressLint
import android.os.Bundle
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.tv.material3.Text
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext

/** Visible login for web play parsing: the page renders on TV; cookies stay Keystore-encrypted per source. */
class LoginActivity : ComponentActivity() {
    private val closed = java.util.concurrent.CountDownLatch(1)
    private var ready by mutableStateOf(false)
    private var saving by mutableStateOf(false)
    private var notice by mutableStateOf("")
    private var browser: WebView? = null
    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val sourceId = intent.getStringExtra("sourceId").orEmpty()
        val source = (application as FreedeskApplication).library.source(sourceId)
        if (source == null || !WebSessions.allowed(source)) { finish(); return }
        val target = intent.getStringExtra("url").orEmpty().takeIf { runCatching { WebSessions.origin(it) }.isSuccess }.orEmpty()
        setContent {
            val display = rememberTvDisplay() ?: return@setContent
            LoginScreen(display, target, ready, saving, notice, { browser = it }) { result ->
                if (result == null) finish()
                else {
                    saving = true
                    lifecycleScope.launch {
                        try {
                            withContext(Dispatchers.IO) { WebSessions.save(this@LoginActivity, source, result.first, result.second) }
                            finish()
                        } catch (failure: kotlinx.coroutines.CancellationException) { throw failure }
                        catch (failure: Exception) { notice = "登录态保存失败，请核对来源批准后重试" }
                        finally { saving = false }
                    }
                }
            }
        }
        lifecycleScope.launch {
            try {
                runInterruptible(Dispatchers.IO) {
                    WebCookieSession.use(this@LoginActivity, sourceId, target, onCancel = { runOnUiThread { finish() } }) {
                        if (!WebSessions.matches(this@LoginActivity, source)) {
                            runOnUiThread { finish() }
                            return@use
                        }
                        runOnUiThread { if (!isDestroyed && !isFinishing) ready = true }
                        closed.await()
                    }
                }
            } catch (failure: kotlinx.coroutines.CancellationException) { throw failure }
            catch (failure: Exception) { ready = false; notice = "网页任务初始化失败，请关闭后重试" }
        }
    }
    override fun onDestroy() {
        runCatching { browser?.stopLoading(); browser?.destroy() }; browser = null
        closed.countDown()
        super.onDestroy()
    }
}

@SuppressLint("SetJavaScriptEnabled")
@Composable internal fun LoginScreen(display: TvDisplaySettings, target: String, ready: Boolean, saving: Boolean, notice: String,
    onBrowser: (WebView?) -> Unit, close: (Pair<String, String>?) -> Unit) {
    TvDisplayTheme(display) {
        var address by remember { mutableStateOf(target) }
        var input by remember { mutableStateOf(target) }
        var webview by remember { mutableStateOf<WebView?>(null) }
        var error by remember { mutableStateOf("") }
        val addressFocus = remember { FocusRequester() }
        TvThemeBackdrop(Modifier.fillMaxSize()) {
        BoxWithConstraints(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.systemBars.union(WindowInsets.displayCutout)).tvControlPadding(LocalTvDisplay.current)) {
            val shortWindow = maxHeight < 360.dp * LocalTvDisplay.current.effectiveFontScale.coerceAtLeast(1f)
            val pageHeight = maxHeight
            Column(Modifier.fillMaxSize().then(if (shortWindow) Modifier.verticalScroll(rememberScrollState()) else Modifier),
                verticalArrangement = Arrangement.spacedBy(10.dp)) {
                val domain = runCatching { java.net.URI(address).host.orEmpty() }.getOrDefault("")
                // 规范 48dp+ 紧凑宿主拟态玻璃工具栏：返回 / 域名安全锁 / 刷新 / 完成并保存
                TvSurfaceCard(focused = false, modifier = Modifier.fillMaxWidth(), cornerRadius = 14.dp) {
                    FlowRow(
                        Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 8.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                        itemVerticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
                    ) {
                        TvAction("返回", enabled = !saving, glyph = ActionGlyph.BACK, categoryChip = true) { close(null) }
                        ActionIcon(ActionGlyph.LOCK, Amber, Modifier.size(18.dp))
                        Text(
                            if (domain.isNotBlank()) "受控登录 · $domain" else "受控网页登录",
                            color = Ink,
                            fontSize = 18.sp,
                            fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false),
                        )
                        TvAction("刷新", enabled = ready && !saving, glyph = ActionGlyph.REFRESH, categoryChip = true) { webview?.reload() }
                        TvAction("完成并保存登录态", enabled = ready && !saving, primary = true, glyph = ActionGlyph.SAVE, categoryChip = true) {
                            val url = webview?.url.orEmpty()
                            if (runCatching { WebSessions.origin(url) }.isFailure) error = "请先打开登录网页"
                            else {
                                val cookie = CookieManager.getInstance().getCookie(url).orEmpty()
                                if (cookie.isBlank()) error = "当前网页没有可保存的 Cookie，请先完成登录"
                                else close(url to cookie)
                            }
                        }
                    }
                }
                androidx.compose.foundation.layout.Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    InputField(input, { input = it }, "输入 HTTP 或 HTTPS 登录网页地址",
                        Modifier.weight(1f).focusRequester(addressFocus), keyboardType = androidx.compose.ui.text.input.KeyboardType.Uri)
                    TvAction("打开地址", enabled = ready && !saving) {
                        val url = input.trim()
                        if (runCatching { WebSessions.origin(url) }.isSuccess) { error = ""; webview?.loadUrl(url) }
                        else error = "请输入有效的 HTTP 或 HTTPS 登录地址"
                    }
                }
                LaunchedEffect(Unit) { addressFocus.requestFocus() }
                if (notice.isNotBlank() || error.isNotBlank()) StatusPanel(notice.ifBlank { error }, failed = true)
                val browserArea = Modifier.fillMaxWidth().then(if (shortWindow) Modifier.height((pageHeight * .55f).coerceAtLeast(120.dp)) else Modifier.weight(1f))
                if (ready) AndroidView(factory = { context ->
                    WebView(context).apply {
                        layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
                        settings.javaScriptEnabled = true
                        settings.domStorageEnabled = true
                        settings.cacheMode = android.webkit.WebSettings.LOAD_NO_CACHE
                        CookieManager.getInstance().setAcceptThirdPartyCookies(this, false)
                        webViewClient = object : WebViewClient() {
                            override fun onPageFinished(view: WebView, finished: String) { address = finished }
                        }
                        if (target.isNotBlank()) loadUrl(target)
                    }.also { webview = it; onBrowser(it) }
                }, onRelease = { view -> runCatching { view.stopLoading(); view.destroy() }; webview = null; onBrowser(null) }, modifier = browserArea)
                else StatusPanel("正在准备独立登录会话…")
            }
        }
        }
    }
}
