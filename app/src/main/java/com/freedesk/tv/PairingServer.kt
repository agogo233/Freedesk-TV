package com.freedesk.tv

import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import org.json.JSONObject
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.io.BufferedInputStream
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.SocketTimeoutException
import java.security.SecureRandom
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

internal enum class PairingPayloadKind(val label: String) {
    JSON("JSON 配置"),
    URL("配置链接"),
    FILE("本地文件"),
    REMOTE_AUTH("遥控授权"),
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
 * 局域网免配对码手机远程助手服务端（支持常驻后台保活与优先固定端口 9978）：
 * - 扫码直达即连，无需手动输入 6 位配对码；
 * - 支持虚拟遥控、手机搜片、视频推流以及来源配置/文件/JSON 推送（高敏配置导入仍需电视端确认）；
 * - 严格校验 Host/Origin 同源头，默认按需开启或用户主动开启后台常驻。
 */
internal class PairingServer(private val monotonicMs: () -> Long = { System.nanoTime() / 1_000_000 }) {
    private val random = SecureRandom()
    private val running = AtomicBoolean(false)
    @Volatile private var socket: ServerSocket? = null
    @Volatile private var workerPool: ExecutorService? = null
    private val connections = java.util.Collections.newSetFromMap(ConcurrentHashMap<java.net.Socket, Boolean>())
    private var expiry: ScheduledFuture<*>? = null
    @Volatile private var expiresAt = 0L
    private val attempts = mutableListOf<Long>()
    private var lockUntil = 0L
    @Volatile private var nonceValue = ""
    @Volatile private var codeValue = ""
    @Volatile private var lastClientAddr = ""
    @Volatile private var lastClientSeenAt = 0L
    // 电视端显式批准过遥控权限的设备 IP（会话级，start/stop 时清空）；未批准设备的 remote-* 请求一律 403。
    private val approvedClients = mutableSetOf<String>()
    val pending = ConcurrentLinkedQueue<PairingRequest>()
    @Volatile var onPending: (() -> Unit)? = null
    @Volatile var onRemoteSearch: ((String) -> Unit)? = null
    @Volatile var onRemotePlay: ((url: String, title: String) -> Unit)? = null
    @Volatile var onRemoteKey: ((String) -> Unit)? = null
    @Volatile var onClientActivity: ((String) -> Unit)? = null
    @Volatile var statusProvider: (() -> Pair<String, Boolean>)? = null

    /** 是否强制要求 6 位短码：默认 false（免配对码扫码直连），保留字段供单测验证兼容。 */
    @Volatile var requireShortCode: Boolean = false

    val nonce: String get() = nonceValue
    val shortCode: String get() = codeValue
    val localPort: Int get() = socket?.localPort ?: 0
    val lastClientAddress: String get() = lastClientAddr
    val hasActiveClient: Boolean get() = lastClientAddr.isNotBlank() && (monotonicMs() - lastClientSeenAt) < 120_000L

    @Synchronized fun start(ttlMs: Long = 0L, preferredPort: Int = DEFAULT_PREFERRED_PORT): Int {
        require(ttlMs == 0L || ttlMs in 1..(30 * 60 * 1000))
        if (isRunning()) return socket?.localPort ?: 0
        stop()
        val server = bindPreferredOrEphemeral(preferredPort)
        socket = server
        nonceValue = hex(16)
        codeValue = (1..6).map { random.nextInt(10) }.joinToString("")
        attempts.clear(); lockUntil = 0
        lastClientAddr = ""; lastClientSeenAt = 0L
        approvedClients.clear()
        expiresAt = if (ttlMs == 0L) Long.MAX_VALUE else monotonicMs() + ttlMs
        running.set(true)
        if (ttlMs > 0L) {
            expiry = timer.schedule({ synchronized(this) { if (socket === server) stop() } }, ttlMs, TimeUnit.MILLISECONDS)
        }
        val workerSeq = AtomicInteger(0)
        // 使用 SynchronousQueue 有界弹性池（0 常驻、最多 16 并发）：浏览器空闲预连接绝不会阻塞新到达的按键请求。
        val pool = ThreadPoolExecutor(
            0,
            16,
            30L,
            TimeUnit.SECONDS,
            SynchronousQueue(),
            ThreadFactory { task -> Thread(task, "freedesk-pairing-w${workerSeq.incrementAndGet()}").apply { isDaemon = true } },
            ThreadPoolExecutor.AbortPolicy(),
        )
        workerPool = pool
        Thread({
            while (running.get() && !server.isClosed) {
                try {
                    val connection = server.accept()
                    runCatching { connection.tcpNoDelay = true }
                    connections.add(connection)
                    val submitted = runCatching {
                        pool.execute {
                            try {
                                if (socket !== server || !isRunning()) runCatching { connection.close() }
                                else handleConnectionLoop(connection, server)
                            } finally {
                                connections.remove(connection)
                                runCatching { connection.close() }
                            }
                        }
                    }.isSuccess
                    if (!submitted) {
                        connections.remove(connection)
                        runCatching { connection.close() }
                    }
                } catch (_: Exception) { if (!running.get()) return@Thread }
            }
        }, "freedesk-pairing").apply { isDaemon = true; start() }
        return server.localPort
    }

    private fun bindPreferredOrEphemeral(preferredPort: Int): ServerSocket {
        if (preferredPort in 1024..65500) {
            for (candidate in preferredPort..(preferredPort + 10).coerceAtMost(65535)) {
                val s = ServerSocket()
                s.reuseAddress = true
                val ok = runCatching { s.bind(java.net.InetSocketAddress(candidate), 64) }.isSuccess
                if (ok) return s
                runCatching { s.close() }
            }
        }
        val fallback = ServerSocket()
        fallback.reuseAddress = true
        try { fallback.bind(InetSocketAddressEmpty(), 64) }
        catch (failure: Throwable) { runCatching { fallback.close() }; throw failure }
        return fallback
    }

    @Synchronized fun stop() {
        running.set(false)
        runCatching { socket?.close() }
        socket = null
        runCatching { workerPool?.shutdownNow() }
        workerPool = null
        expiry?.cancel(false); expiry = null
        connections.forEach { runCatching { it.close() } }; connections.clear()
        nonceValue = ""; codeValue = ""
        lastClientAddr = ""; lastClientSeenAt = 0L
        approvedClients.clear()
        pending.clear()
        expiresAt = 0
    }

    fun isRunning() = running.get() && (expiresAt == Long.MAX_VALUE || monotonicMs() < expiresAt)
    fun remainingMs(): Long = when {
        !running.get() -> 0L
        expiresAt == Long.MAX_VALUE -> Long.MAX_VALUE
        else -> (expiresAt - monotonicMs()).coerceAtLeast(0L)
    }

    private fun noteClient(address: String) {
        if (address.isBlank()) return
        val changed = lastClientAddr != address || !hasActiveClient
        lastClientAddr = address
        lastClientSeenAt = monotonicMs()
        if (changed) runCatching { onClientActivity?.invoke(address) }
    }

    @Synchronized fun takeRequest(id: String): PairingRequest? {
        if (!isRunning()) return null
        val request = pending.firstOrNull { it.id == id } ?: return null
        return request.takeIf { pending.remove(it) }
    }

    @Synchronized fun approveClient(address: String, expectedNonce: String = nonceValue) {
        if (address.isBlank() || !isRunning() || nonceValue.isBlank() || nonceValue != expectedNonce) return
        approvedClients += address
    }

    @Synchronized fun rejectRequest(id: String) {
        pending.removeAll { it.id == id }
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

    private fun handleConnectionLoop(connection: java.net.Socket, server: ServerSocket) {
        val input = BufferedInputStream(connection.getInputStream(), 8192)
        var handledCount = 0
        while (handledCount < MAX_KEEP_ALIVE_REQUESTS && running.get() && socket === server && !connection.isClosed) {
            connection.soTimeout = if (handledCount == 0) FIRST_REQUEST_TIMEOUT_MS else KEEP_ALIVE_IDLE_TIMEOUT_MS
            val firstByte = try {
                input.read()
            } catch (_: SocketTimeoutException) {
                break
            } catch (_: Exception) {
                break
            }
            if (firstByte < 0) break
            val keepGoing = try {
                handleSingleRequest(connection, input, firstByte, server, handledCount)
            } catch (_: SocketTimeoutException) {
                false
            } catch (_: Exception) {
                runCatching { respond(connection, 400, "{\"ok\":false,\"message\":\"请求不完整或格式无效\"}", keepAlive = false) }
                false
            }
            handledCount++
            if (!keepGoing) break
        }
    }

    private fun handleSingleRequest(
        connection: java.net.Socket,
        input: BufferedInputStream,
        firstByte: Int,
        server: ServerSocket,
        handledCount: Int,
    ): Boolean {
        connection.soTimeout = 10_000
        fun line(initialByte: Int = -1): String {
            val value = StringBuilder()
            var next = initialByte
            while (true) {
                val byte = if (next >= 0) { val cur = next; next = -1; cur } else input.read()
                require(byte >= 0)
                if (byte == 10) return value.toString().removeSuffix("\r")
                require(byte in 1..127 && value.length < 8192); value.append(byte.toChar())
            }
        }
        val parts = line(firstByte).split(' ')
        require(parts.size == 3 && parts[2] in setOf("HTTP/1.0", "HTTP/1.1"))
        val path = java.net.URI(parts[1])
        require(!path.isAbsolute && path.rawFragment == null)
        if (path.rawQuery != null) {
            require(parts[0] == "GET" && path.path in setOf("/", "/index.html") && path.rawQuery.length <= 256)
        }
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
        val keepAlive = parts[2] == "HTTP/1.1" &&
            !headers["connection"].orEmpty().contains("close", ignoreCase = true) &&
            handledCount < MAX_KEEP_ALIVE_REQUESTS - 1 &&
            socket === server && isRunning()
        // Pairing currently supports the literal IPv4 address displayed by the TV.
        val authority = "${connection.localAddress.hostAddress}:${connection.localPort}"
        if (headers["host"] != authority || headers["origin"]?.let { it != "http://$authority" } == true) {
            respond(connection, 403, "{\"ok\":false,\"message\":\"请使用电视显示的地址打开配对页面\"}", keepAlive = false); return false
        }
        if (socket !== server || !isRunning()) { respond(connection, 410, "{\"ok\":false,\"message\":\"远程服务已停止\"}", keepAlive = false); return false }
        val remoteIp = connection.inetAddress.hostAddress.orEmpty()
        noteClient(remoteIp)
        when {
            parts[0] == "GET" && path.path in setOf("/", "/index.html") -> respond(connection, 200, page(), keepAlive)
            parts[0] == "GET" && path.path == "/ping" -> {
                val (playingTitle, playing) = runCatching { statusProvider?.invoke() }.getOrNull() ?: ("" to false)
                respond(
                    connection,
                    200,
                    JSONObject()
                        .put("ok", true)
                        .put("device", android.os.Build.MODEL ?: "Freedesk-TV")
                        .put("playingTitle", playingTitle)
                        .put("isPlaying", playing)
                        .put("session", nonceValue)
                        .put("port", server.localPort)
                        .toString(),
                    keepAlive,
                )
            }
            parts[0] == "GET" && path.path == "/status" -> respond(connection, 200, JSONObject()
                .put("ok", true).put("remainingSec", if (expiresAt == Long.MAX_VALUE) -1 else remainingMs() / 1000)
                .put("persistent", expiresAt == Long.MAX_VALUE)
                .put("requests", pending.size).toString(), keepAlive)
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
                respond(connection, status, JSONObject().put("ok", status == 200).put("message", detail).toString(), keepAlive)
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
                respond(connection, status, JSONObject().put("ok", status == 200).put("message", detail).toString(), keepAlive)
            }
            parts[0] == "POST" && path.path in setOf("/remote-play", "/remote-search", "/remote-key") -> {
                require(headers["content-type"]?.substringBefore(';')?.trim()?.lowercase() == "application/json")
                val length = headers["content-length"]?.toIntOrNull() ?: 0
                require(length in 1..(32 * 1024))
                val bytes = ByteArray(length)
                var offset = 0
                while (offset < length) {
                    val count = input.read(bytes, offset, length - offset); require(count > 0); offset += count
                }
                val body = Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString()
                val payload = JSONObject(body)
                val (status, detail) = when (path.path) {
                    "/remote-play" -> handleRemotePlay(
                        activeServer = server,
                        session = payload.optString("session"),
                        code = payload.optString("code"),
                        sourceAddress = connection.inetAddress.hostAddress.orEmpty(),
                        rawUrl = payload.optString("url"),
                        rawTitle = payload.optString("title"),
                    )
                    "/remote-search" -> handleRemoteSearch(
                        activeServer = server,
                        session = payload.optString("session"),
                        code = payload.optString("code"),
                        sourceAddress = connection.inetAddress.hostAddress.orEmpty(),
                        rawQuery = payload.optString("query"),
                    )
                    else -> handleRemoteKey(
                        activeServer = server,
                        session = payload.optString("session"),
                        code = payload.optString("code"),
                        sourceAddress = connection.inetAddress.hostAddress.orEmpty(),
                        rawKey = payload.optString("key"),
                    )
                }
                val respBody = if (path.path == "/remote-key" && status == 200) {
                    "{\"ok\":true}"
                } else {
                    JSONObject().put("ok", status == 200).put("message", detail).toString()
                }
                respond(connection, status, respBody, keepAlive)
            }
            else -> respond(connection, 404, "{\"ok\":false,\"message\":\"未找到\"}", keepAlive)
        }
        return keepAlive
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

    internal fun handleRemotePlay(
        session: String,
        code: String,
        sourceAddress: String,
        rawUrl: String,
        rawTitle: String = "",
        activeServer: ServerSocket? = socket,
    ): Pair<Int, String> {
        val url = rawUrl.trim()
        val title = rawTitle.trim().take(80)
        var approvalEnqueued = false
        val result = synchronized(this) {
            when {
                activeServer == null || socket !== activeServer || !isRunning() -> 410 to "配对会话已结束，请重新扫码"
                session != nonceValue || nonceValue.isBlank() -> 401 to "配对会话已变化，请刷新页面"
                !codeAllowed(code) -> 429 to "短码错误或尝试过于频繁"
                sourceAddress.isBlank() -> 403 to "无法识别设备地址"
                !clientApproved(sourceAddress) -> {
                    if (pending.size >= 8) 429 to "待确认列表已满，请先在电视上处理已有请求"
                    else {
                        approvalEnqueued = requestClientApproval(sourceAddress)
                        403 to "该设备尚未获得遥控授权，请在电视上确认"
                    }
                }
                url.isBlank() || url.length > 4096 ||
                    !(url.startsWith("http://", true) || url.startsWith("https://", true) ||
                        url.startsWith("rtmp://", true) || url.startsWith("rtsp://", true) || url.startsWith("smb://", true)) ->
                    400 to "视频地址无效：支持 http/https/rtmp/rtsp/smb 直链"
                else -> 200 to "已推送至电视播放${if (title.isNotBlank()) "：$title" else ""}"
            }
        }
        if (approvalEnqueued) runCatching { onPending?.invoke() }
        if (result.first == 200) runCatching { onRemotePlay?.invoke(url, title.ifBlank { "手机推流视频" }) }
        return result
    }

    internal fun handleRemoteSearch(
        session: String,
        code: String,
        sourceAddress: String,
        rawQuery: String,
        activeServer: ServerSocket? = socket,
    ): Pair<Int, String> {
        val query = rawQuery.trim().take(60)
        var approvalEnqueued = false
        val result = synchronized(this) {
            when {
                activeServer == null || socket !== activeServer || !isRunning() -> 410 to "配对会话已结束，请重新扫码"
                session != nonceValue || nonceValue.isBlank() -> 401 to "配对会话已变化，请刷新页面"
                !codeAllowed(code) -> 429 to "短码错误或尝试过于频繁"
                sourceAddress.isBlank() -> 403 to "无法识别设备地址"
                !clientApproved(sourceAddress) -> {
                    if (pending.size >= 8) 429 to "待确认列表已满，请先在电视上处理已有请求"
                    else {
                        approvalEnqueued = requestClientApproval(sourceAddress)
                        403 to "该设备尚未获得遥控授权，请在电视上确认"
                    }
                }
                query.isBlank() -> 400 to "请输入要搜索的影片名或关键词"
                else -> 200 to "已发送到电视搜索：$query"
            }
        }
        if (approvalEnqueued) runCatching { onPending?.invoke() }
        if (result.first == 200) runCatching { onRemoteSearch?.invoke(query) }
        return result
    }

    internal fun handleRemoteKey(
        session: String,
        code: String,
        sourceAddress: String,
        rawKey: String,
        activeServer: ServerSocket? = socket,
    ): Pair<Int, String> {
        val key = rawKey.trim().uppercase()
        var approvalEnqueued = false
        val result = synchronized(this) {
            when {
                activeServer == null || socket !== activeServer || !isRunning() -> 410 to "配对会话已结束，请重新扫码"
                session != nonceValue || nonceValue.isBlank() -> 401 to "配对会话已变化，请刷新页面"
                !codeAllowed(code) -> 429 to "短码错误或尝试过于频繁"
                sourceAddress.isBlank() -> 403 to "无法识别设备地址"
                !clientApproved(sourceAddress) -> {
                    if (pending.size >= 8) 429 to "待确认列表已满，请先在电视上处理已有请求"
                    else {
                        approvalEnqueued = requestClientApproval(sourceAddress)
                        403 to "该设备尚未获得遥控授权，请在电视上确认"
                    }
                }
                key !in ALLOWED_REMOTE_KEYS -> 400 to "不支持的遥控按键：$key"
                else -> 200 to "已发送按键：$key"
            }
        }
        if (approvalEnqueued) runCatching { onPending?.invoke() }
        if (result.first == 200) runCatching { onRemoteKey?.invoke(key) }
        return result
    }

    private fun codeAllowed(code: String): Boolean {
        // 默认免配对码扫码直连：同局域网打开网页即可操作；仅当显式启用 requireShortCode 或传入了错误非空短码时校验。
        if (!requireShortCode && code.isBlank()) return true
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

    private fun clientApproved(address: String): Boolean = address.isNotBlank() && address in approvedClients

    private fun requestClientApproval(address: String): Boolean {
        if (address.isBlank() || pending.any { it.kind == PairingPayloadKind.REMOTE_AUTH && it.sourceAddress == address }) return false
        if (pending.size >= 8) return false
        pending.add(PairingRequest(hex(8), address, "", System.currentTimeMillis(), PairingPayloadKind.REMOTE_AUTH))
        return true
    }

    private fun respond(connection: java.net.Socket, code: Int, body: String, keepAlive: Boolean = false) {
        val bytes = body.toByteArray(Charsets.UTF_8)
        val connHeader = if (keepAlive) "Connection: keep-alive\r\nKeep-Alive: timeout=15, max=$MAX_KEEP_ALIVE_REQUESTS\r\n" else "Connection: close\r\n"
        val head = "HTTP/1.1 $code ${if (code == 200) "OK" else "Error"}\r\nContent-Type: ${if (body.startsWith("<")) "text/html" else "application/json"}; charset=utf-8\r\nContent-Length: ${bytes.size}\r\nCache-Control: no-store\r\n$connHeader\r\n"
        val output = connection.getOutputStream()
        output.write(head.toByteArray(Charsets.UTF_8))
        output.write(bytes)
        output.flush()
        if (!keepAlive) runCatching { connection.close() }
    }

    private fun page(): String = """
        <!DOCTYPE html><html><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1,maximum-scale=1,user-scalable=no">
        <title>Freedesk-TV 远程助手</title><style>
        *{box-sizing:border-box;-webkit-tap-highlight-color:transparent}
        html,body{touch-action:manipulation}
        .wheel,.wbtn,.rbtn,.tab,.subtab,button.primary{touch-action:manipulation;user-select:none;-webkit-user-select:none;-webkit-touch-callout:none}
        body{background:radial-gradient(circle at top,#221b14 0%,#120f0c 60%,#0c0a08 100%);color:#f6efe4;font-family:-apple-system,BlinkMacSystemFont,"Segoe UI",sans-serif;margin:0;padding:16px 14px 28px;max-width:520px;margin-inline:auto;min-height:100vh}
        .topbar{display:flex;align-items:center;justify-content:space-between;background:rgba(34,27,20,.88);border:1px solid rgba(232,184,88,.34);border-radius:14px;padding:10px 14px}
        .conn{display:flex;align-items:center;gap:8px;font-size:13px;font-weight:600;color:#e6f7ef}
        .dot{width:9px;height:9px;border-radius:50%;background:#34d399;box-shadow:0 0 8px #34d399;flex-shrink:0}
        .dot.off{background:#f87171;box-shadow:0 0 8px #f87171}
        .pill{font-size:11px;color:#1b150e;background:#e8b858;border-radius:999px;padding:3px 9px;font-weight:700}
        .tabs{display:grid;grid-template-columns:repeat(4,1fr);gap:8px;margin-top:12px}
        .tab{padding:10px 4px;border-radius:12px;border:1px solid rgba(232,184,88,.25);background:rgba(30,24,18,.82);color:#c7b8a3;font-size:13px;font-weight:600;cursor:pointer}
        .tab.active{background:linear-gradient(135deg,#f2c86b,#d79f3e);color:#19130c;border-color:#f5d58c;box-shadow:0 4px 14px rgba(232,184,88,.28)}
        .card{background:rgba(28,22,17,.9);border:1px solid rgba(232,184,88,.24);border-radius:16px;padding:16px;margin-top:12px}
        .panel{display:none}.panel.active{display:block}
        label{display:block;font-size:13px;color:#c7b8a3;margin-bottom:6px}
        input,textarea{width:100%;background:#120e0b;color:#f6efe4;border:1px solid rgba(232,184,88,.32);border-radius:11px;padding:11px 12px;font-size:15px;margin:0 0 11px;outline:none}
        input:focus,textarea:focus{border-color:#f2c86b}
        input[type=file]{padding:10px;border-style:dashed}
        button.primary{width:100%;background:linear-gradient(135deg,#f2c86b,#d79f3e);color:#19130c;border:0;border-radius:24px;padding:12px 18px;font-size:15px;font-weight:700;cursor:pointer}
        button.primary:disabled{opacity:.55;cursor:not-allowed}
        .wheel{position:relative;width:236px;height:236px;margin:6px auto 14px;border-radius:50%;background:radial-gradient(circle,#2b2219 0%,#1a140f 75%);border:1.5px solid rgba(232,184,88,.38);box-shadow:inset 0 0 24px rgba(0,0,0,.55),0 8px 24px rgba(0,0,0,.45)}
        .wbtn{position:absolute;background:transparent;border:0;color:#f3dfc0;font-size:18px;font-weight:700;cursor:pointer;display:flex;align-items:center;justify-content:center}
        .wbtn:active,.wbtn.pressing{color:#f5c767;transform:scale(.94)}
        .w-up{top:10px;left:50%;transform:translateX(-50%);width:76px;height:56px}
        .w-up:active,.w-up.pressing{transform:translateX(-50%) scale(.94)}
        .w-down{bottom:10px;left:50%;transform:translateX(-50%);width:76px;height:56px}
        .w-down:active,.w-down.pressing{transform:translateX(-50%) scale(.94)}
        .w-left{left:10px;top:50%;transform:translateY(-50%);width:56px;height:76px}
        .w-left:active,.w-left.pressing{transform:translateY(-50%) scale(.94)}
        .w-right{right:10px;top:50%;transform:translateY(-50%);width:56px;height:76px}
        .w-right:active,.w-right.pressing{transform:translateY(-50%) scale(.94)}
        .w-ok{top:50%;left:50%;transform:translate(-50%,-50%);width:86px;height:86px;border-radius:50%;background:linear-gradient(135deg,#f3cb72,#cf9635);color:#1a130b;font-size:18px;font-weight:800;border:2px solid #fae2a8;box-shadow:0 4px 16px rgba(232,184,88,.35)}
        .w-ok:active,.w-ok.pressing{transform:translate(-50%,-50%) scale(.94)}
        .rrow{display:grid;grid-template-columns:repeat(3,1fr);gap:9px;margin-top:9px}
        .rbtn{background:rgba(42,33,24,.92);color:#f5ebd9;border:1px solid rgba(232,184,88,.28);border-radius:12px;padding:12px 6px;font-size:14px;font-weight:600;cursor:pointer}
        .rbtn:active,.rbtn.pressing{background:#e8b858;color:#18120b}
        .quick-bar{display:flex;gap:8px;margin-top:14px}
        .quick-bar input{margin:0;flex:1}
        .quick-bar button{width:auto;padding:0 16px;border-radius:11px;white-space:nowrap}
        .subtabs{display:flex;gap:8px;margin-bottom:12px}
        .subtab{flex:1;padding:8px;border-radius:9px;border:1px solid rgba(232,184,88,.25);background:#17120e;color:#c7b8a3;font-size:13px;cursor:pointer}
        .subtab.active{background:rgba(232,184,88,.22);color:#f6d488;border-color:#e8b858}
        .subpanel{display:none}.subpanel.active{display:block}
        .muted{color:#a89a87;font-size:12px;line-height:1.5;margin:6px 0 0}
        .status{margin-top:10px;padding:10px 12px;border-radius:10px;font-size:13px;display:none}
        .status.ok{display:block;background:rgba(24,58,40,.9);border:1px solid #34d399;color:#d6f5e3}
        .status.err{display:block;background:rgba(68,26,26,.9);border:1px solid #f87171;color:#ffdada}
        </style></head><body>
        <div class="topbar">
          <div class="conn"><span id="connDot" class="dot"></span><span id="connText">已连接 Freedesk-TV</span></div>
          <span class="pill">免码直连</span>
        </div>
        <div class="tabs">
          <button type="button" class="tab active" data-tab="remote">虚拟遥控</button>
          <button type="button" class="tab" data-tab="search">搜片</button>
          <button type="button" class="tab" data-tab="play">推流</button>
          <button type="button" class="tab" data-tab="config">推配置</button>
        </div>
        <div id="panel-remote" class="card panel active">
          <div class="wheel">
            <button type="button" class="wbtn w-up" data-key="UP">▲</button>
            <button type="button" class="wbtn w-down" data-key="DOWN">▼</button>
            <button type="button" class="wbtn w-left" data-key="LEFT">◀</button>
            <button type="button" class="wbtn w-right" data-key="RIGHT">▶</button>
            <button type="button" class="wbtn w-ok" data-key="OK">OK</button>
          </div>
          <div class="rrow">
            <button type="button" class="rbtn" data-key="BACK">返回</button>
            <button type="button" class="rbtn" data-key="HOME">主页</button>
            <button type="button" class="rbtn" data-key="MENU">菜单</button>
          </div>
          <div class="rrow">
            <button type="button" class="rbtn" data-key="VOL_DOWN">音量 −</button>
            <button type="button" class="rbtn" data-key="PLAY_PAUSE">播放/暂停</button>
            <button type="button" class="rbtn" data-key="VOL_UP">音量 +</button>
          </div>
          <div class="rrow">
            <button type="button" class="rbtn" data-key="SEEK_BACK">快退 10s</button>
            <div></div>
            <button type="button" class="rbtn" data-key="SEEK_FWD">快进 10s</button>
          </div>
          <div class="quick-bar">
            <input id="quickSearchInput" type="search" placeholder="输入片名一键发往电视搜索…">
            <button type="button" class="primary" id="btnQuickSearch">搜片</button>
          </div>
        </div>
        <div id="panel-search" class="card panel">
          <label for="searchInput">输入影片名、演员或关键词，电视立即全仓搜片</label>
          <input id="searchInput" type="search" placeholder="例如：沙丘2、庆余年、哪吒、三体">
          <button type="button" class="primary" id="btnSearch">在电视上搜索</button>
        </div>
        <div id="panel-play" class="card panel">
          <label for="playUrlInput">视频直链 / M3U8 / 网盘直链（http / https / rtmp / rtsp / smb）</label>
          <input id="playUrlInput" type="url" placeholder="https://example.com/movie.m3u8 或直链">
          <label for="playTitleInput">片名备注（可选）</label>
          <input id="playTitleInput" type="text" placeholder="例如：沙丘2 4K">
          <button type="button" class="primary" id="btnPlay">立即推送到电视播放</button>
        </div>
        <div id="panel-config" class="card panel">
          <div class="subtabs">
            <button type="button" class="subtab active" data-sub="url">推送链接</button>
            <button type="button" class="subtab" data-sub="file">上传文件</button>
            <button type="button" class="subtab" data-sub="json">粘贴 JSON</button>
          </div>
          <div id="sub-url" class="subpanel active">
            <label for="urlInput">配置或直播地址（HTTP / HTTPS）</label>
            <input id="urlInput" type="url" placeholder="https://example.com/config.json 或 .m3u">
            <button type="button" class="primary" id="btnUrl">推送链接到电视</button>
          </div>
          <div id="sub-file" class="subpanel">
            <label for="fileInput">选择手机本地配置文件（.json / .m3u / .m3u8 / .txt，最大 4 MB）</label>
            <input id="fileInput" type="file" accept=".json,.m3u,.m3u8,.txt,application/json,text/plain">
            <p class="muted" id="fileInfo">尚未选择文件</p>
            <button type="button" class="primary" id="btnFile" style="margin-top:10px">上传文件到电视</button>
          </div>
          <div id="sub-json" class="subpanel">
            <label for="jsonInput">粘贴来源配置 JSON（最大 512 KB）</label>
            <textarea id="jsonInput" rows="7" placeholder="粘贴来源配置 JSON"></textarea>
            <button type="button" class="primary" id="btnJson">提交 JSON 到电视</button>
          </div>
        </div>
        <div id="statusBox" class="status"></div>
        <p class="muted">扫码直连免输配对码；可收藏本页为书签，电视关闭二维码弹窗后依然保持连接。</p>
        <script>
        (function(){
          var session = "$nonceValue";
          var statusEl = document.getElementById("statusBox");
          var connDot = document.getElementById("connDot");
          var connText = document.getElementById("connText");
          if (window.history && window.location.search) { try { window.history.replaceState(null, "", "/"); } catch(e){} }
          function showStatus(ok, msg){ statusEl.className = "status " + (ok ? "ok" : "err"); statusEl.textContent = msg; }
          function vibrate(){ if (navigator.vibrate) { try { navigator.vibrate(14); } catch(e){} } }
          function ping(){
            fetch("/ping").then(function(r){ return r.json(); }).then(function(j){
              if (j && j.ok) {
                if (j.session) session = j.session;
                connDot.className = "dot";
                connText.textContent = "已连接 " + (j.device || "Freedesk-TV") + (j.playingTitle ? (" · " + j.playingTitle.slice(0,12)) : "");
              }
            }).catch(function(){
              connDot.className = "dot off";
              connText.textContent = "连接已断开 · 请确认电视端远程服务已开启";
            });
          }
          ping();
          setInterval(ping, 8000);
          document.addEventListener("visibilitychange", function(){ if (!document.hidden) ping(); });
          function postJson(path, obj, btn){
            if(btn) btn.disabled = true;
            obj.session = session;
            return fetch(path, { method:"POST", headers:{"Content-Type":"application/json"}, body: JSON.stringify(obj) })
              .then(function(r){ return r.json(); })
              .then(function(j){
                if (j && !j.ok && /会话已变化/.test(j.message || "")) { ping(); }
                showStatus(!!j.ok, j.message || "操作完成");
              })
              .catch(function(){ connDot.className = "dot off"; showStatus(false, "网络异常，请确认手机与电视在同一局域网"); })
              .finally(function(){ if(btn) btn.disabled = false; });
          }
          document.querySelectorAll(".tab").forEach(function(btn){
            btn.addEventListener("click", function(){
              var t = btn.getAttribute("data-tab");
              document.querySelectorAll(".tab").forEach(function(b){ b.classList.toggle("active", b === btn); });
              document.querySelectorAll(".panel").forEach(function(p){ p.classList.toggle("active", p.id === "panel-" + t); });
            });
          });
          document.querySelectorAll(".subtab").forEach(function(btn){
            btn.addEventListener("click", function(){
              var t = btn.getAttribute("data-sub");
              document.querySelectorAll(".subtab").forEach(function(b){ b.classList.toggle("active", b === btn); });
              document.querySelectorAll(".subpanel").forEach(function(p){ p.classList.toggle("active", p.id === "sub-" + t); });
            });
          });
          var keyQueue = [];
          var keySending = false;
          var repeatKeys = { UP:1, DOWN:1, LEFT:1, RIGHT:1, VOL_UP:1, VOL_DOWN:1, SEEK_BACK:1, SEEK_FWD:1 };
          function flushKeys(){
            if(keySending || keyQueue.length === 0) return;
            keySending = true;
            var k = keyQueue.shift();
            fetch("/remote-key", {
              method:"POST",
              headers:{"Content-Type":"application/json"},
              body: JSON.stringify({ session: session, key: k })
            })
              .then(function(r){ return r.json(); })
              .then(function(j){
                if(j && !j.ok){
                  if(/会话已变化/.test(j.message || "")) ping();
                  showStatus(false, j.message || "按键发送失败");
                }
              })
              .catch(function(){
                connDot.className = "dot off";
                showStatus(false, "网络异常，请确认手机与电视在同一局域网");
                keyQueue.length = 0;
              })
              .finally(function(){
                keySending = false;
                if(keyQueue.length > 0) flushKeys();
              });
          }
          function enqueueKey(k){
            if(!k) return;
            if(keyQueue.length >= 16) keyQueue.shift();
            keyQueue.push(k);
            flushKeys();
          }
          document.querySelectorAll("[data-key]").forEach(function(btn){
            var key = btn.getAttribute("data-key");
            var canRepeat = !!repeatKeys[key];
            var holdTimer = null, repeatTimer = null;
            function stopHold(){
              if(holdTimer){ clearTimeout(holdTimer); holdTimer = null; }
              if(repeatTimer){ clearInterval(repeatTimer); repeatTimer = null; }
              btn.classList.remove("pressing");
            }
            function startPress(e){
              if(e && e.cancelable) e.preventDefault();
              stopHold();
              btn.classList.add("pressing");
              vibrate();
              enqueueKey(key);
              if(canRepeat){
                holdTimer = setTimeout(function(){
                  repeatTimer = setInterval(function(){ enqueueKey(key); }, 110);
                }, 360);
              }
            }
            if(window.PointerEvent){
              btn.addEventListener("pointerdown", startPress);
              btn.addEventListener("pointerup", stopHold);
              btn.addEventListener("pointercancel", stopHold);
              btn.addEventListener("pointerleave", stopHold);
            } else {
              var touched = false;
              btn.addEventListener("touchstart", function(e){ touched = true; startPress(e); }, { passive:false });
              btn.addEventListener("touchend", stopHold);
              btn.addEventListener("touchcancel", stopHold);
              btn.addEventListener("mousedown", function(e){ if(touched){ touched = false; return; } startPress(e); });
              btn.addEventListener("mouseup", stopHold);
              btn.addEventListener("mouseleave", stopHold);
            }
            btn.addEventListener("contextmenu", function(e){ e.preventDefault(); });
          });
          function doSearch(inputEl, btn){
            var q = (inputEl.value || "").trim();
            if(!q){ showStatus(false, "请输入搜索关键词"); return; }
            postJson("/remote-search", { query: q }, btn);
          }
          document.getElementById("btnQuickSearch").addEventListener("click", function(){ doSearch(document.getElementById("quickSearchInput"), this); });
          document.getElementById("quickSearchInput").addEventListener("keydown", function(e){ if(e.key === "Enter") doSearch(this, document.getElementById("btnQuickSearch")); });
          document.getElementById("btnSearch").addEventListener("click", function(){ doSearch(document.getElementById("searchInput"), this); });
          document.getElementById("searchInput").addEventListener("keydown", function(e){ if(e.key === "Enter") doSearch(this, document.getElementById("btnSearch")); });
          document.getElementById("btnPlay").addEventListener("click", function(){
            var u = (document.getElementById("playUrlInput").value || "").trim();
            var t = (document.getElementById("playTitleInput").value || "").trim();
            if(!u){ showStatus(false, "请输入视频直链地址"); return; }
            postJson("/remote-play", { url: u, title: t }, this);
          });
          document.getElementById("btnUrl").addEventListener("click", function(){
            var u = (document.getElementById("urlInput").value || "").trim();
            if(!u){ showStatus(false, "请输入配置或直播链接"); return; }
            var btn = this; btn.disabled = true;
            var body = "session=" + encodeURIComponent(session) + "&mode=url&code=&config=" + encodeURIComponent(u);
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
            var f = fileInput.files && fileInput.files[0];
            if(!f){ showStatus(false, "请先选择要上传的本地文件"); return; }
            if(f.size > 4 * 1024 * 1024){ showStatus(false, "文件超过 4 MB 上限，请拆分后上传"); return; }
            var btn = this; btn.disabled = true; showStatus(true, "正在读取并上传文件…");
            var reader = new FileReader();
            reader.onload = function(){
              postJson("/upload", { filename: f.name, content: String(reader.result || "") }, btn);
            };
            reader.onerror = function(){ showStatus(false, "无法读取所选文件"); btn.disabled = false; };
            reader.readAsText(f, "utf-8");
          });
          document.getElementById("btnJson").addEventListener("click", function(){
            var txt = (document.getElementById("jsonInput").value || "").trim();
            if(!txt){ showStatus(false, "请粘贴来源配置 JSON"); return; }
            var btn = this; btn.disabled = true;
            var body = "session=" + encodeURIComponent(session) + "&mode=json&code=&config=" + encodeURIComponent(txt);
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
        internal const val DEFAULT_PREFERRED_PORT = 9978
        private const val FIRST_REQUEST_TIMEOUT_MS = 3_000
        private const val KEEP_ALIVE_IDLE_TIMEOUT_MS = 15_000
        private const val MAX_KEEP_ALIVE_REQUESTS = 200
        internal val ALLOWED_REMOTE_KEYS: Set<String> = setOf(
            "UP", "DOWN", "LEFT", "RIGHT", "OK", "BACK", "HOME", "MENU",
            "PLAY_PAUSE", "SEEK_BACK", "SEEK_FWD", "VOL_UP", "VOL_DOWN",
        )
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
