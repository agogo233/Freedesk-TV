package com.freedesk.tv

import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import org.json.JSONObject
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.ServerSocket
import java.security.SecureRandom
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

internal enum class PairingPayloadKind(val label: String) {
    JSON("JSON 配置"),
    URL("配置链接"),
    FILE("本地文件"),
}

internal data class PairingRequest(
    val id: String,
    val sourceAddress: String,
    val config: String,
    val receivedAt: Long,
    val kind: PairingPayloadKind = PairingPayloadKind.JSON,
    val fileName: String = "",
)

internal data class PairingQrMatrix(val size: Int, val modules: BooleanArray) {
    fun isDark(x: Int, y: Int): Boolean = modules[y * size + x]
}

/** 使用 ZXing 生成标准 QR 码黑白模块矩阵，纯 JVM 无 Android UI 依赖，便于主机单测与 Compose 绘制。 */
internal fun encodePairingQrMatrix(content: String, margin: Int = 2): PairingQrMatrix? {
    if (content.isBlank()) return null
    return runCatching {
        val hints = mapOf(
            EncodeHintType.CHARACTER_SET to "UTF-8",
            EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.M,
            EncodeHintType.MARGIN to margin.coerceIn(1, 4),
        )
        val matrix = QRCodeWriter().encode(content, BarcodeFormat.QR_CODE, 0, 0, hints)
        val width = matrix.width
        val height = matrix.height
        require(width > 0 && width == height)
        val modules = BooleanArray(width * height) { idx -> matrix.get(idx % width, idx / width) }
        PairingQrMatrix(width, modules)
    }.getOrNull()
}

internal fun sanitizePairedFileName(raw: String): String {
    val base = raw.substringAfterLast('/').substringAfterLast('\\')
        .filter { !it.isISOControl() && it !in setOf('<', '>', ':', '"', '|', '?', '*') }
        .trim()
    return base.take(80).ifBlank { "pairing-config.json" }
}

/**
 * Phone pairing: a LAN HTTP endpoint that only exists while the pairing wizard is open.
 * It carries non-sensitive configuration text only; the TV confirms before anything is imported,
 * the manual short code is rate-limited, and everything is revoked on exit or TTL.
 * This HTTP fallback is not an encrypted or cryptographically bound pairing channel.
 */
internal class PairingServer(private val monotonicMs: () -> Long = { System.nanoTime() / 1_000_000 }) {
    private val random = SecureRandom()
    private val running = AtomicBoolean(false)
    @Volatile private var socket: ServerSocket? = null
    private val connections = ConcurrentHashMap.newKeySet<java.net.Socket>()
    private var expiry: ScheduledFuture<*>? = null
    @Volatile private var expiresAt = 0L
    private val attempts = mutableListOf<Long>()
    private var lockUntil = 0L
    @Volatile private var nonceValue = ""
    @Volatile private var codeValue = ""
    val pending = ConcurrentLinkedQueue<PairingRequest>()
    @Volatile var onPending: (() -> Unit)? = null

    // Public form-session binding, not a confidential QR secret or encryption key.
    val nonce: String get() = nonceValue
    val shortCode: String get() = codeValue

    @Synchronized fun start(ttlMs: Long = 5 * 60 * 1000): Int {
        require(ttlMs in 1..(5 * 60 * 1000))
        if (isRunning()) return socket?.localPort ?: 0
        stop()
        val server = ServerSocket()
        server.reuseAddress = true
        try { server.bind(InetSocketAddressEmpty(), 0) }
        catch (failure: Throwable) { runCatching { server.close() }; throw failure }
        socket = server
        nonceValue = hex(16)
        codeValue = (1..6).map { random.nextInt(10) }.joinToString("")
        attempts.clear(); lockUntil = 0
        expiresAt = monotonicMs() + ttlMs
        running.set(true)
        expiry = timer.schedule({ synchronized(this) { if (socket === server) stop() } }, ttlMs, TimeUnit.MILLISECONDS)
        Thread({
            while (running.get() && !server.isClosed) {
                try {
                    val connection = server.accept()
                    connections.add(connection)
                    try {
                        if (socket !== server || !isRunning()) connection.close()
                        else runCatching { handle(connection, server) }.onFailure {
                            runCatching { respond(connection, 400, "{\"ok\":false,\"message\":\"请求不完整或格式无效\"}") }
                        }
                    } finally { connections.remove(connection); runCatching { connection.close() } }
                } catch (_: Exception) { if (!running.get()) return@Thread }
            }
        }, "freedesk-pairing").apply { isDaemon = true; start() }
        return server.localPort
    }

    @Synchronized fun stop() {
        running.set(false)
        runCatching { socket?.close() }
        socket = null
        expiry?.cancel(false); expiry = null
        connections.forEach { runCatching { it.close() } }; connections.clear()
        nonceValue = ""; codeValue = ""
        pending.clear()
        expiresAt = 0
    }

    fun isRunning() = running.get() && monotonicMs() < expiresAt
    fun remainingMs(): Long = if (running.get()) (expiresAt - monotonicMs()).coerceAtLeast(0) else 0

    @Synchronized fun takeRequest(id: String): PairingRequest? {
        if (!isRunning()) return null
        val request = pending.firstOrNull { it.id == id } ?: return null
        return request.takeIf { pending.remove(it) }
    }

    fun lanAddress(): String {
        val interfaces = runCatching { NetworkInterface.getNetworkInterfaces() }.getOrNull() ?: return ""
        val candidates = mutableListOf<NetworkCandidate>()
        while (interfaces.hasMoreElements()) {
            val iface = interfaces.nextElement() ?: continue
            val isUp = runCatching { iface.isUp }.getOrDefault(false)
            val isLoopback = runCatching { iface.isLoopback }.getOrDefault(false)
            val isPointToPoint = runCatching { iface.isPointToPoint }.getOrDefault(false)
            val isVirtual = runCatching { iface.isVirtual }.getOrDefault(false)
            val name = iface.name.orEmpty()
            val addresses = runCatching { iface.inetAddresses }.getOrNull() ?: continue
            while (addresses.hasMoreElements()) {
                val address = addresses.nextElement()
                if (!address.isLoopbackAddress && address is Inet4Address && address.isSiteLocalAddress) {
                    candidates += NetworkCandidate(
                        name = name,
                        address = address.hostAddress.orEmpty(),
                        isUp = isUp,
                        isLoopback = isLoopback,
                        isPointToPoint = isPointToPoint,
                        isVirtual = isVirtual,
                        isSiteLocal = true,
                    )
                }
            }
        }
        return selectLanAddress(candidates)
    }

    private fun hex(bytes: Int): String {
        val buffer = ByteArray(bytes)
        random.nextBytes(buffer)
        return buffer.joinToString("") { "%02x".format(it) }
    }

    private fun handle(connection: java.net.Socket, server: ServerSocket) {
        connection.soTimeout = 10_000
        val input = connection.getInputStream()
        fun line(): String {
            val value = StringBuilder()
            while (true) {
                val byte = input.read(); require(byte >= 0)
                if (byte == 10) return value.toString().removeSuffix("\r")
                require(byte in 1..127 && value.length < 8192); value.append(byte.toChar())
            }
        }
        val parts = line().split(' ')
        require(parts.size == 3 && parts[2] in setOf("HTTP/1.0", "HTTP/1.1"))
        val path = java.net.URI(parts[1])
        require(!path.isAbsolute && path.rawQuery == null && path.rawFragment == null)
        val headers = linkedMapOf<String, String>()
        var budget = 0
        while (true) {
            val header = line(); if (header.isEmpty()) break
            budget += header.length; require(budget <= 16 * 1024 && headers.size < 64 && ':' in header)
            val key = header.substringBefore(':').lowercase()
            require(key.matches(Regex("[a-z0-9-]+")) && key !in headers)
            headers[key] = header.substringAfter(':').trim()
        }
        require("transfer-encoding" !in headers && "expect" !in headers)
        // Pairing currently supports the literal IPv4 address displayed by the TV.
        val authority = "${connection.localAddress.hostAddress}:${connection.localPort}"
        if (headers["host"] != authority || headers["origin"]?.let { it != "http://$authority" } == true) {
            respond(connection, 403, "{\"ok\":false,\"message\":\"请使用电视显示的地址打开配对页面\"}"); return
        }
        if (socket !== server || !isRunning()) { respond(connection, 410, "{\"ok\":false,\"message\":\"配对已结束\"}"); return }
        when {
            parts[0] == "GET" && path.path in setOf("/", "/index.html") -> respond(connection, 200, page())
            parts[0] == "GET" && path.path == "/status" -> respond(connection, 200, JSONObject()
                .put("ok", true).put("remainingSec", remainingMs() / 1000)
                .put("requests", pending.size).toString())
            parts[0] == "POST" && path.path == "/submit" -> {
                require(headers["content-type"]?.substringBefore(';')?.trim()?.lowercase() == "application/x-www-form-urlencoded")
                val length = headers["content-length"]?.toIntOrNull() ?: 0
                require(length in 1..(512 * 1024))
                val bytes = ByteArray(length)
                var offset = 0
                while (offset < length) {
                    val count = input.read(bytes, offset, length - offset); require(count > 0); offset += count
                }
                val body = Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString()
                val fields = body.split('&'); require(fields.size <= 8)
                val form = linkedMapOf<String, String>()
                fields.forEach { field ->
                    val key = field.substringBefore('=').urlDecode(); require(key !in form)
                    form[key] = field.substringAfter('=', "").urlDecode()
                }
                val mode = form["mode"].orEmpty().trim().lowercase().ifBlank { "json" }
                val rawConfig = form["config"].orEmpty().trim()
                val (status, detail) = submitPayload(
                    activeServer = server,
                    session = form["session"].orEmpty(),
                    code = form["code"].orEmpty(),
                    mode = mode,
                    rawConfig = rawConfig,
                    sourceAddress = connection.inetAddress.hostAddress.orEmpty(),
                )
                if (status == 200) runCatching { onPending?.invoke() }
                respond(connection, status, JSONObject().put("ok", status == 200).put("message", detail).toString())
            }
            parts[0] == "POST" && path.path == "/upload" -> {
                require(headers["content-type"]?.substringBefore(';')?.trim()?.lowercase() == "application/json")
                val length = headers["content-length"]?.toIntOrNull() ?: 0
                require(length in 1..(6 * 1024 * 1024))
                val bytes = ByteArray(length)
                var offset = 0
                while (offset < length) {
                    val count = input.read(bytes, offset, length - offset); require(count > 0); offset += count
                }
                val body = Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString()
                val payload = JSONObject(body)
                val (status, detail) = uploadPayload(
                    activeServer = server,
                    session = payload.optString("session"),
                    code = payload.optString("code"),
                    rawFileName = payload.optString("filename"),
                    content = payload.optString("content"),
                    sourceAddress = connection.inetAddress.hostAddress.orEmpty(),
                )
                if (status == 200) runCatching { onPending?.invoke() }
                respond(connection, status, JSONObject().put("ok", status == 200).put("message", detail).toString())
            }
            else -> respond(connection, 404, "{\"ok\":false,\"message\":\"未找到\"}")
        }
    }

    internal fun submitPayload(
        session: String,
        code: String,
        mode: String,
        rawConfig: String,
        sourceAddress: String,
        activeServer: ServerSocket? = socket,
    ): Pair<Int, String> = synchronized(this) {
        when {
            activeServer == null || socket !== activeServer || !isRunning() -> 410 to "配对会话已变化，请重新打开电视显示的页面"
            session != nonceValue || nonceValue.isBlank() -> 401 to "配对会话已变化，请重新打开电视显示的页面"
            !codeAllowed(code) -> 429 to "短码错误、尝试过于频繁或待确认列表已满"
            pending.size >= 8 -> 429 to "待确认列表已满，请先在电视上处理已有推送"
            mode == "url" -> {
                val normalizedUrl = if (rawConfig.length <= 2048) runCatching { CatalogParser.httpUrl(rawConfig) }.getOrNull() else null
                if (normalizedUrl == null) {
                    400 to "链接无效：仅支持不含账号密码的 HTTP / HTTPS 地址"
                } else {
                    pending.add(PairingRequest(hex(8), sourceAddress, normalizedUrl, System.currentTimeMillis(), PairingPayloadKind.URL))
                    200 to "链接已提交，请在电视上核对后确认导入"
                }
            }
            mode == "json" -> {
                if (rawConfig.isEmpty() || rawConfig.toByteArray(Charsets.UTF_8).size > 512 * 1024 || runCatching { JSONObject(rawConfig) }.isFailure) {
                    400 to "配置为空、过大或不是有效JSON"
                } else {
                    pending.add(PairingRequest(hex(8), sourceAddress, rawConfig, System.currentTimeMillis(), PairingPayloadKind.JSON))
                    200 to "已提交，请在电视上核对设备地址后确认导入"
                }
            }
            else -> 400 to "不支持的推送类型"
        }
    }

    internal fun uploadPayload(
        session: String,
        code: String,
        rawFileName: String,
        content: String,
        sourceAddress: String,
        activeServer: ServerSocket? = socket,
    ): Pair<Int, String> {
        val safeName = sanitizePairedFileName(rawFileName)
        val contentBytes = content.toByteArray(Charsets.UTF_8).size
        return synchronized(this) {
            when {
                activeServer == null || socket !== activeServer || !isRunning() -> 410 to "配对会话已变化，请重新打开电视显示的页面"
                session != nonceValue || nonceValue.isBlank() -> 401 to "配对会话已变化，请重新打开电视显示的页面"
                !codeAllowed(code) -> 429 to "短码错误、尝试过于频繁或待确认列表已满"
                pending.size >= 8 -> 429 to "待确认列表已满，请先在电视上处理已有推送"
                content.isBlank() || contentBytes > 4 * 1024 * 1024 -> 400 to "文件内容为空或超过 4 MB 上限"
                else -> {
                    val validation = runCatching { CatalogParser.import(content, "file:///pairing-preview/$safeName") }
                    if (validation.isFailure) {
                        400 to (validation.exceptionOrNull()?.message ?: "不是可识别的 JSON 配置、M3U 或分组直播文件")
                    } else {
                        pending.add(PairingRequest(hex(8), sourceAddress, content, System.currentTimeMillis(), PairingPayloadKind.FILE, safeName))
                        200 to "文件「$safeName」已提交，请在电视上确认导入"
                    }
                }
            }
        }
    }

    private fun codeAllowed(code: String): Boolean {
        val now = monotonicMs()
        attempts.removeAll { now - it > 10 * 60 * 1000 }
        if (now < lockUntil) return false
        if (code != codeValue || code.isBlank()) {
            attempts += now
            if (attempts.size >= 5) { lockUntil = now + 60_000; attempts.clear() }
            return false
        }
        attempts.clear()
        return true
    }

    private fun respond(connection: java.net.Socket, code: Int, body: String) {
        val bytes = body.toByteArray(Charsets.UTF_8)
        val head = "HTTP/1.1 $code ${if (code == 200) "OK" else "Error"}\r\nContent-Type: ${if (body.startsWith("<")) "text/html" else "application/json"}; charset=utf-8\r\nContent-Length: ${bytes.size}\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n"
        connection.getOutputStream().use { output: java.io.OutputStream ->
            output.write(head.toByteArray(Charsets.UTF_8)); output.write(bytes); output.flush()
        }
        connection.close()
    }

    private fun page(): String = """
        <!DOCTYPE html><html><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
        <title>Freedesk-TV 扫码推送</title><style>
        *{box-sizing:border-box}
        body{background:#121714;color:#f1f4f0;font-family:-apple-system,BlinkMacSystemFont,"Segoe UI",sans-serif;margin:0;padding:20px;max-width:640px;margin-inline:auto}
        h2{margin:0 0 8px;font-size:22px}
        .card{background:#1b231e;border:1px solid #303d35;border-radius:14px;padding:16px;margin-top:14px}
        .tabs{display:flex;gap:8px;margin-top:14px}
        .tab{flex:1;padding:10px 8px;border-radius:10px;border:1px solid #38483e;background:#18201b;color:#b8c4bc;font-size:15px;font-weight:600;cursor:pointer}
        .tab.active{background:#f1f4f0;color:#121714;border-color:#f1f4f0}
        label{display:block;font-size:14px;color:#b8c4bc;margin-bottom:6px}
        input,textarea{width:100%;background:#111613;color:#f1f4f0;border:1px solid #44564b;border-radius:10px;padding:12px;font-size:16px;margin:0 0 12px}
        input[type=file]{padding:10px;border-style:dashed}
        button.primary{width:100%;background:#e9bb72;color:#15120e;border:0;border-radius:24px;padding:13px 20px;font-size:16px;font-weight:700;cursor:pointer}
        button.primary:disabled{opacity:.55;cursor:not-allowed}
        .panel{display:none}.panel.active{display:block}
        .muted{color:#9aa89f;font-size:13px;line-height:1.5;margin:6px 0}
        .status{margin-top:12px;padding:12px;border-radius:10px;font-size:14px;display:none}
        .status.ok{display:block;background:#193525;border:1px solid #3c8c5e;color:#d6f5e3}
        .status.err{display:block;background:#3a1d1d;border:1px solid #a84848;color:#ffdada}
        </style></head><body>
        <h2>Freedesk-TV 手机推送</h2>
        <p class="muted">仅局域网传输非敏感配置（链接、JSON / M3U / TXT 文件）。动态代码批准与导入确认均在电视上完成。</p>
        <div class="card">
          <label for="sharedCode">电视屏幕上显示的 6 位配对短码</label>
          <input id="sharedCode" inputmode="numeric" pattern="[0-9]*" maxlength="6" placeholder="请输入 6 位数字短码" autocomplete="one-time-code">
          <div class="tabs">
            <button type="button" class="tab active" data-tab="url">推送链接</button>
            <button type="button" class="tab" data-tab="file">上传文件</button>
            <button type="button" class="tab" data-tab="json">粘贴 JSON</button>
          </div>
        </div>
        <div id="panel-url" class="card panel active">
          <label for="urlInput">配置或直播地址（HTTP / HTTPS）</label>
          <input id="urlInput" type="url" placeholder="https://example.com/config.json 或 .m3u">
          <button type="button" class="primary" id="btnUrl">推送链接到电视</button>
        </div>
        <div id="panel-file" class="card panel">
          <label for="fileInput">选择手机本地配置文件（支持 .json / .m3u / .m3u8 / .txt，最大 4 MB）</label>
          <input id="fileInput" type="file" accept=".json,.m3u,.m3u8,.txt,application/json,text/plain">
          <p class="muted" id="fileInfo">尚未选择文件</p>
          <button type="button" class="primary" id="btnFile">上传文件到电视</button>
        </div>
        <div id="panel-json" class="card panel">
          <form id="jsonForm" method="post" action="/submit">
            <input type="hidden" name="session" value="$nonceValue">
            <input type="hidden" name="mode" value="json">
            <input type="hidden" name="code" id="jsonCode">
            <label for="jsonInput">粘贴来源配置 JSON（最大 512 KB）</label>
            <textarea id="jsonInput" name="config" rows="8" placeholder="粘贴来源配置 JSON" required></textarea>
            <button type="submit" class="primary" id="btnJson">提交 JSON 到电视</button>
          </form>
        </div>
        <div id="statusBox" class="status"></div>
        <p class="muted">提交后请在电视上点击「确认导入」；退出电视配对弹窗会立即停止监听。</p>
        <script>
        (function(){
          var session = "$nonceValue";
          var codeEl = document.getElementById("sharedCode");
          var statusEl = document.getElementById("statusBox");
          function showStatus(ok, msg){ statusEl.className = "status " + (ok ? "ok" : "err"); statusEl.textContent = msg; }
          function requireCode(){
            var c = (codeEl.value || "").trim();
            if(!/^\d{6}$/.test(c)){ showStatus(false, "请先输入电视屏幕上的 6 位数字短码"); codeEl.focus(); return null; }
            return c;
          }
          document.querySelectorAll(".tab").forEach(function(btn){
            btn.addEventListener("click", function(){
              var t = btn.getAttribute("data-tab");
              document.querySelectorAll(".tab").forEach(function(b){ b.classList.toggle("active", b === btn); });
              document.querySelectorAll(".panel").forEach(function(p){ p.classList.toggle("active", p.id === "panel-" + t); });
            });
          });
          document.getElementById("btnUrl").addEventListener("click", function(){
            var code = requireCode(); if(!code) return;
            var u = (document.getElementById("urlInput").value || "").trim();
            if(!u){ showStatus(false, "请输入配置或直播链接"); return; }
            var btn = this; btn.disabled = true;
            var body = "session=" + encodeURIComponent(session) + "&mode=url&code=" + encodeURIComponent(code) + "&config=" + encodeURIComponent(u);
            fetch("/submit", { method:"POST", headers:{"Content-Type":"application/x-www-form-urlencoded"}, body:body })
              .then(function(r){ return r.json(); })
              .then(function(j){ showStatus(!!j.ok, j.message || "提交完成"); })
              .catch(function(){ showStatus(false, "网络异常，请确认手机与电视在同一局域网"); })
              .finally(function(){ btn.disabled = false; });
          });
          var fileInput = document.getElementById("fileInput");
          var fileInfo = document.getElementById("fileInfo");
          fileInput.addEventListener("change", function(){
            var f = fileInput.files && fileInput.files[0];
            fileInfo.textContent = f ? ("已选：" + f.name + "（" + Math.max(1, Math.round(f.size/1024)) + " KB）") : "尚未选择文件";
          });
          document.getElementById("btnFile").addEventListener("click", function(){
            var code = requireCode(); if(!code) return;
            var f = fileInput.files && fileInput.files[0];
            if(!f){ showStatus(false, "请先选择要上传的本地文件"); return; }
            if(f.size > 4 * 1024 * 1024){ showStatus(false, "文件超过 4 MB 上限，请拆分后上传"); return; }
            var btn = this; btn.disabled = true; showStatus(true, "正在读取并上传文件…");
            var reader = new FileReader();
            reader.onload = function(){
              fetch("/upload", {
                method:"POST",
                headers:{"Content-Type":"application/json"},
                body: JSON.stringify({ session: session, code: code, filename: f.name, content: String(reader.result || "") })
              }).then(function(r){ return r.json(); })
                .then(function(j){ showStatus(!!j.ok, j.message || "上传完成"); })
                .catch(function(){ showStatus(false, "上传失败，请确认手机与电视在同一局域网"); })
                .finally(function(){ btn.disabled = false; });
            };
            reader.onerror = function(){ showStatus(false, "无法读取所选文件"); btn.disabled = false; };
            reader.readAsText(f, "utf-8");
          });
          document.getElementById("jsonForm").addEventListener("submit", function(ev){
            ev.preventDefault();
            var code = requireCode(); if(!code) return;
            document.getElementById("jsonCode").value = code;
            var txt = (document.getElementById("jsonInput").value || "").trim();
            if(!txt){ showStatus(false, "请粘贴来源配置 JSON"); return; }
            var btn = document.getElementById("btnJson"); btn.disabled = true;
            var body = "session=" + encodeURIComponent(session) + "&mode=json&code=" + encodeURIComponent(code) + "&config=" + encodeURIComponent(txt);
            fetch("/submit", { method:"POST", headers:{"Content-Type":"application/x-www-form-urlencoded"}, body:body })
              .then(function(r){ return r.json(); })
              .then(function(j){ showStatus(!!j.ok, j.message || "提交完成"); })
              .catch(function(){ showStatus(false, "提交失败，请确认手机与电视在同一局域网"); })
              .finally(function(){ btn.disabled = false; });
          });
        })();
        </script>
        </body></html>
    """.trimIndent()

    private fun String.urlDecode(): String = java.net.URLDecoder.decode(this, "UTF-8")

    companion object {
        private val timer = ScheduledThreadPoolExecutor(1) { task -> Thread(task, "pairing-expiry").apply { isDaemon = true } }
            .apply { removeOnCancelPolicy = true }
    }
    private fun InetSocketAddressEmpty() = java.net.InetSocketAddress(0)
}

internal data class NetworkCandidate(
    val name: String,
    val address: String,
    val isUp: Boolean = true,
    val isLoopback: Boolean = false,
    val isPointToPoint: Boolean = false,
    val isVirtual: Boolean = false,
    val isSiteLocal: Boolean = true,
)

private val virtualInterfacePrefixes = listOf(
    "tun", "tap", "ppp", "utun", "wg", "clash", "flclash", "mihomo",
    "tailscale", "veth", "docker", "br-", "virbr", "dummy", "rmnet", "ccmni",
)
private val preferredLanPrefixes = listOf("wlan", "eth", "en", "wifi")

/** 优先选择物理局域网 IPv4，跳过 VPN/TUN/容器虚拟网卡，无命中时再回退。 */
internal fun selectLanAddress(candidates: List<NetworkCandidate>): String {
    val usable = candidates.filter { it.isUp && !it.isLoopback && it.isSiteLocal && it.address.isNotBlank() }
    if (usable.isEmpty()) return ""
    fun isVirtualLike(candidate: NetworkCandidate): Boolean {
        val lower = candidate.name.lowercase()
        return candidate.isPointToPoint || candidate.isVirtual ||
            virtualInterfacePrefixes.any { lower.startsWith(it) } ||
            lower.contains("clash") || lower.contains("vpn")
    }
    val physical = usable.filterNot(::isVirtualLike)
    val preferred = physical.firstOrNull { candidate ->
        val lower = candidate.name.lowercase()
        preferredLanPrefixes.any { lower.startsWith(it) }
    }
    return (preferred ?: physical.firstOrNull() ?: usable.first()).address
}

internal fun pairingLanHint(address: String, port: Int) = if (address.isBlank()) "当前网络没有局域网地址" else "http://$address:$port"

private val localConfigUrlRegex = Regex("""https?://((?:localhost|127\.\d+\.\d+\.\d+|10\.\d+\.\d+\.\d+|192\.168\.\d+\.\d+|172\.(?:1[6-9]|2\d|3[0-1])\.\d+\.\d+):\d{2,5}(?:/[^\s"'<>，。；）)\]]*)?)""", RegexOption.IGNORE_CASE)

/** 从配置中心详情简介中提取本机或局域网私有 IP 配置页地址，避免误识别外部公网链接。 */
internal fun extractLocalConfigUrl(text: String): String? {
    if (text.isBlank()) return null
    val raw = localConfigUrlRegex.find(text)?.value ?: return null
    return runCatching { CatalogParser.httpUrl(raw) }.getOrNull()
}
