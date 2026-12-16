package com.freedesk.tv

import android.content.*
import android.os.*
import kotlinx.coroutines.*
import org.json.JSONObject
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

class SourceRuntimeClient(private val context: Context) {
    private class RuntimeProcessDisconnectedException(message: String) : IllegalStateException(message)
    private data class Pending(val source: Source, val operation: String, val args: JSONObject, val continuation: CancellableContinuation<String>, var sent: Boolean = false)
    private val main = Handler(Looper.getMainLooper())
    private val pending = linkedMapOf<Int, Pending>()
    private var nextId = 0
    private var bound = false
    private var keepAliveCount = 0
    private var remote: Messenger? = null
    private val idle = Runnable { if (pending.isEmpty() && keepAliveCount <= 0) disconnect() }
    private val replies = Messenger(Handler(Looper.getMainLooper()) { message ->
        val request = pending.remove(message.arg1) ?: return@Handler true
        val error = message.data.getString("error").orEmpty()
        @Suppress("DEPRECATION")
        val resultFd = if (Build.VERSION.SDK_INT >= 33) {
            message.data.getParcelable("resultFd", ParcelFileDescriptor::class.java)
        } else {
            message.data.getParcelable("resultFd")
        }
        if (request.continuation.isActive) {
            if (error.isBlank()) {
                if (resultFd != null) {
                    // 大体积响应在 IO 线程读取文件描述符并立即关闭，避免阻塞主线程。
                    CoroutineScope(Dispatchers.IO).launch {
                        val payload = runCatching {
                            ParcelFileDescriptor.AutoCloseInputStream(resultFd).use { input ->
                                input.readBytes().toString(Charsets.UTF_8)
                            }
                        }
                        if (request.continuation.isActive) {
                            payload.onSuccess { text ->
                                RuntimeAudit.record(request.source, "call", "CALL_OK", request.source.runtimeSha256)
                                request.continuation.resume(text)
                            }.onFailure {
                                RuntimeAudit.record(request.source, "call", "CALL_FAILED", request.source.runtimeSha256)
                                request.continuation.resumeWithException(IllegalStateException("来源大响应读取失败，请重试"))
                            }
                        }
                    }
                } else {
                    RuntimeAudit.record(request.source, "call", "CALL_OK", request.source.runtimeSha256)
                    request.continuation.resume(message.data.getString("result").orEmpty())
                }
            } else {
                runCatching { resultFd?.close() }
                RuntimeAudit.record(request.source, "call", "CALL_FAILED", request.source.runtimeSha256)
                request.continuation.resumeWithException(IllegalStateException(error))
            }
        } else {
            runCatching { resultFd?.close() }
        }
        if (pending.isEmpty() && keepAliveCount <= 0) main.postDelayed(idle, IDLE_UNBIND_DELAY_MS)
        true
    })
    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            remote = Messenger(service)
            pending.keys.toList().forEach(::send)
        }
        override fun onServiceDisconnected(name: ComponentName?) { failAll("来源进程已退出，可重试；应用与播放服务仍可用", disconnected = true) }
        override fun onBindingDied(name: ComponentName?) { failAll("来源进程连接失效，请重试", disconnected = true) }
        override fun onNullBinding(name: ComponentName?) { failAll("来源进程无法连接") }
    }
    suspend fun call(source: Source, operation: String, args: JSONObject = JSONObject()): String = withTimeout(32_000) {
        val retryable = operation in IDEMPOTENT_OPERATIONS
        var attempt = 0
        while (true) {
            try {
                return@withTimeout callOnce(source, operation, args)
            } catch (disconnected: RuntimeProcessDisconnectedException) {
                if (!retryable || attempt >= 1) throw IllegalStateException(disconnected.message ?: "来源进程已退出，请重试", disconnected)
                attempt++
                delay(150)
            }
        }
        error("unreachable")
    }
    private suspend fun callOnce(source: Source, operation: String, args: JSONObject): String {
        require(source.enabled && source.runtimeApproved) { "此来源尚未批准执行当前配置与运行包" }
        require(source.json().toString().toByteArray().size + args.toString().toByteArray().size <= 192 * 1024) { "站点请求超过来源进程限额" }
        return withContext(Dispatchers.Main.immediate) {
            suspendCancellableCoroutine { continuation ->
                main.removeCallbacks(idle)
                val id = ++nextId
                pending[id] = Pending(source, operation, args, continuation)
                continuation.invokeOnCancellation { main.post {
                    pending.remove(id)?.let { request ->
                        if (request.sent) runCatching { remote?.send(Message.obtain(null, SourceRuntimeService.CANCEL, id, 0)) }
                    }
                    if (pending.isEmpty() && keepAliveCount <= 0) main.postDelayed(idle, IDLE_UNBIND_DELAY_MS)
                } }
                if (!bound) {
                    bound = context.bindService(
                        Intent(context, SourceRuntimeService::class.java),
                        connection,
                        Context.BIND_AUTO_CREATE or Context.BIND_IMPORTANT,
                    )
                    if (!bound) failAll("来源进程启动失败")
                }
                if (remote != null) send(id)
            }
        }
    }
    private fun send(id: Int) {
        val request = pending[id] ?: return
        if (request.sent) return
        try {
            remote?.send(Message.obtain(null, SourceRuntimeService.CALL, id, 0).apply {
                replyTo = replies
                data = Bundle().apply { putString("source", request.source.json().toString()); putString("operation", request.operation); putString("args", request.args.toString()) }
            })
            request.sent = true
        } catch (_: Exception) { failAll("来源进程通信失败，请重试", disconnected = true) }
    }
    /** 首页首帧完成后静默预绑定 :sources 进程，并可选预加载当前仓保护壳/类加载器，消除首次进入 4K 子源时的冷启等待。 */
    fun warmup(prewarmSource: Source? = null) {
        main.post {
            if (!bound) {
                bound = runCatching {
                    context.bindService(
                        Intent(context, SourceRuntimeService::class.java),
                        connection,
                        Context.BIND_AUTO_CREATE or Context.BIND_IMPORTANT,
                    )
                }.getOrDefault(false)
                if (bound && pending.isEmpty() && keepAliveCount <= 0) {
                    main.removeCallbacks(idle)
                    main.postDelayed(idle, IDLE_UNBIND_DELAY_MS)
                }
            }
        }
        if (prewarmSource != null && prewarmSource.enabled && prewarmSource.runtimeApproved && prewarmSource.kind == 3) {
            CoroutineScope(Dispatchers.IO).launch {
                runCatching { call(prewarmSource, "warmup") }
            }
        }
    }
    /** 停留于配置中心/扫码页面期间保活 :sources 代理服务，防止空闲解绑导致局域网配置页断连。 */
    fun acquireKeepAlive(): () -> Unit {
        val released = java.util.concurrent.atomic.AtomicBoolean(false)
        main.post {
            keepAliveCount += 1
            main.removeCallbacks(idle)
            if (!bound) {
                bound = context.bindService(
                    Intent(context, SourceRuntimeService::class.java),
                    connection,
                    Context.BIND_AUTO_CREATE or Context.BIND_IMPORTANT,
                )
            }
        }
        return {
            if (released.compareAndSet(false, true)) {
                main.post {
                    keepAliveCount = (keepAliveCount - 1).coerceAtLeast(0)
                    if (pending.isEmpty() && keepAliveCount <= 0) main.postDelayed(idle, IDLE_UNBIND_DELAY_MS)
                }
            }
        }
    }
    fun reset() { main.post {
        WebCookieSession.cancelAll()
        runCatching { remote?.send(Message.obtain(null, SourceRuntimeService.CANCEL, 0, 0)) }
        failAll("来源执行已撤销", disconnected = false)
    } }
    fun release(source: Source, lease: String) { main.post {
        // A missing connection leaves only the bounded expiry; release never rebinds a dead process.
        runCatching { remote?.send(Message.obtain(null, SourceRuntimeService.CALL, ++nextId, 0).apply {
            data = Bundle().apply { putString("source", source.json().toString()); putString("operation", "leaseRelease"); putString("args", JSONObject().put("lease", lease).toString()) }
        }) }
    } }
    fun setPlaybackActive(active: Boolean) { main.post {
        // 仅通知已连接的 :sources 进程，绝不拉起已退出的进程。
        runCatching { remote?.send(Message.obtain(null, SourceRuntimeService.PLAYBACK_STATE, if (active) 1 else 0, 0)) }
    } }
    private fun failAll(message: String, disconnected: Boolean = false) {
        val calls = pending.values.toList(); pending.clear()
        disconnect()
        calls.forEach {
            if (it.continuation.isActive) {
                val failure = if (disconnected) RuntimeProcessDisconnectedException(message) else IllegalStateException(message)
                it.continuation.resumeWithException(failure)
            }
        }
    }
    private fun disconnect() {
        main.removeCallbacks(idle)
        if (bound) runCatching { context.unbindService(connection) }
        bound = false; remote = null
    }
    companion object {
        private const val IDLE_UNBIND_DELAY_MS = 1_800_000L
        private val IDEMPOTENT_OPERATIONS = setOf("warmup", "home", "category", "detail", "search", "player", "leaseKeep", "proxyInfo")
    }
}

