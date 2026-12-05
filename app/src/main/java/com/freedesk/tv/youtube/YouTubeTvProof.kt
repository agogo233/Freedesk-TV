package com.freedesk.tv.youtube

import android.annotation.SuppressLint
import android.content.Context
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference

/** Executes Google's TV challenge in a network/file-blocked WebView. No account credentials enter JavaScript. */
internal class YouTubeTvProof(private val context: Context,
    private val request: suspend (String, String?) -> String) {
    class Result(val token: String, val bytes: ByteArray, val expiresAt: Long)
    private data class Pending(val id: String, val result: CompletableDeferred<String>)
    private val pending = AtomicReference<Pending?>()
    private class Reply(private val current: AtomicReference<Pending?>) {
        @JavascriptInterface fun reply(id: String, ok: Boolean, value: String) {
            val waiting = current.get()?.takeIf { it.id == id } ?: return
            if (value.length > 1024 * 1024) waiting.result.completeExceptionally(IOException("电视播放验证响应过大"))
            else if (ok) waiting.result.complete(value)
            else waiting.result.completeExceptionally(IOException("电视播放验证脚本未成功"))
        }
    }
    @SuppressLint("SetJavaScriptEnabled", "JavascriptInterface")
    suspend fun generate(requestKey: String, livingRoomId: String, challenge: JSONObject): Result {
        var stage = "script_download"
        fun phase(value: String) { stage = value
            if (context.applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE != 0) android.util.Log.d("FreedeskTvProof", "phase=$value")
        }
        return try { withTimeout(30_000) {
        require(requestKey.length in 1..512 && livingRoomId.length in 1..1024)
        val bg = challenge.optJSONObject("bgChallenge") ?: throw IOException("电视服务没有返回播放验证挑战")
        val rawUrl = bg.optJSONObject("interpreterUrl")?.optString("privateDoNotAccessOrElseTrustedResourceUrlWrappedValue").orEmpty()
        val url = if (rawUrl.startsWith("//")) "https:$rawUrl" else rawUrl
        val parsed = java.net.URI(url)
        require(parsed.scheme == "https" && parsed.host == "www.google.com" &&
            (parsed.rawPath.startsWith("/js/bg/") || parsed.rawPath.startsWith("/js/th/")) && parsed.userInfo == null && parsed.port in listOf(-1, 443)) {
            "电视验证脚本地址不支持（${parsed.host}${parsed.rawPath.substringBeforeLast('/').take(80)}）"
        }
        phase("script_download"); val script = request(url, null)
        val prepared = JSONObject().put("globalName", bg.getString("globalName")).put("program", bg.getString("program"))
            .put("interpreterJavascript", JSONObject().put("privateDoNotAccessOrElseSafeScriptWrappedValue", script))
        val loaded = CompletableDeferred<Unit>()
        var browser: WebView? = null
        try {
            withContext(Dispatchers.Main) {
                browser = WebView(context).apply {
                    settings.javaScriptEnabled = true
                    settings.userAgentString = YouTubeTvProvider.TV_AGENT
                    settings.blockNetworkLoads = true; settings.allowFileAccess = false; settings.allowContentAccess = false
                    settings.domStorageEnabled = false; settings.cacheMode = android.webkit.WebSettings.LOAD_NO_CACHE
                    settings.javaScriptCanOpenWindowsAutomatically = false; settings.setSupportMultipleWindows(false)
                    addJavascriptInterface(Reply(pending), "FreedeskProofReply")
                    webChromeClient = object : WebChromeClient() { override fun onConsoleMessage(message: android.webkit.ConsoleMessage?) = true }
                    webViewClient = object : WebViewClient() {
                        override fun onPageFinished(view: WebView?, url: String?) { loaded.complete(Unit) }
                        override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?) = true
                        override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?) = WebResourceResponse("text/plain", "utf-8", byteArrayOf().inputStream())
                    }
                    loadDataWithBaseURL("https://www.youtube.com", context.assets.open("youtube-sabr/po_token.html").bufferedReader().use { it.readText() }, "text/html", "utf-8", null)
                }
            }
            phase("document_ready"); loaded.await()
            suspend fun evaluate(expression: String): String {
                val id = UUID.randomUUID().toString(); val result = CompletableDeferred<String>()
                pending.set(Pending(id, result))
                val quoted = JSONObject.quote(id)
                withContext(Dispatchers.Main) { requireNotNull(browser).evaluateJavascript("""
                    (function(){try{Promise.resolve($expression).then(function(v){FreedeskProofReply.reply($quoted,true,JSON.stringify(v));},function(){FreedeskProofReply.reply($quoted,false,'script_failure');});}catch(e){FreedeskProofReply.reply($quoted,false,'script_failure');}})();
                """.trimIndent(), null) }
                return result.await()
            }
            phase("snapshot")
            val snapshot = JSONArray("[${evaluate("runBotGuard($prepared).then(function(v){window.__freedeskSignal=v.webPoSignalOutput;return v.botguardResponse;})")}]").getString(0)
            phase("integrity_http")
            val endpoint = "https://jnn-pa.googleapis.com/" + "$" + "rpc/google.internal.waa.v1.Waa/GenerateIT"
            val integrity = JSONArray(request(endpoint, JSONArray().put(requestKey).put(snapshot).toString()))
            val integrityBytes = decodeTvProofBase64(integrity.getString(0))
            val identity = livingRoomId.toByteArray(Charsets.UTF_8)
            fun u8(bytes: ByteArray) = "new Uint8Array([${bytes.joinToString(",") { (it.toInt() and 255).toString() }}])"
            phase("mint")
            val raw = evaluate("""(function(){var stage='signal';try{
                if(!window.__freedeskSignal || typeof window.__freedeskSignal[0]!=='function')return {failure:stage};
                stage='integrity';var getMinter=window.__freedeskSignal[0];var mint=getMinter(${u8(integrityBytes)});
                if(typeof mint!=='function')return {failure:stage};
                stage='identity';var out=mint(${u8(identity)});stage='output';
                return Array.prototype.slice.call(out);
            }catch(e){return {failure:stage,errorType:['TypeError','RangeError','Error'].indexOf(e.name)>=0?e.name:'Other'};}
            finally{window.__freedeskSignal=null;}})()""".trimIndent())
            if (raw.startsWith("{")) {
                val diagnostic = JSONObject(raw)
                val phase = diagnostic.optString("failure").takeIf { it in listOf("signal", "integrity", "identity", "output") }.orEmpty()
                val type = diagnostic.optString("errorType").takeIf { it in listOf("TypeError", "RangeError", "Error", "Other") }.orEmpty()
                throw IOException("电视播放验证输出不可用（$phase/$type）")
            }
            val values = JSONArray(raw)
            if (values.length() !in 1..8192) throw IOException("电视播放验证令牌无效")
            val bytes = ByteArray(values.length()) { values.getInt(it).also { number -> require(number in 0..255) }.toByte() }
            val seconds = (integrity.optLong(1, 600) - 300).coerceIn(60, 3600)
            Result(java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(bytes), bytes, System.currentTimeMillis() + seconds * 1000)
        } finally {
            pending.getAndSet(null)?.result?.cancel()
            withContext(NonCancellable + Dispatchers.Main) { browser?.apply {
                stopLoading(); removeJavascriptInterface("FreedeskProofReply"); loadUrl("about:blank"); removeAllViews(); destroy()
            }; browser = null }
        }
        } } catch (e: TimeoutCancellationException) { throw IOException("电视播放验证超时（$stage）", e) }
    }
}

internal fun decodeTvProofBase64(value: String): ByteArray {
    require(value.length <= 1024 * 1024)
    val normalized = value.replace('-', '+').replace('_', '/').replace('.', '=')
    return java.util.Base64.getDecoder().decode(normalized)
}
