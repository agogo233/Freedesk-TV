package com.freedesk.tv.youtube

import android.content.Context
import com.eclipsesource.v8.V8
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.Executors
import com.freedesk.tv.readBytesBounded
import android.util.AtomicFile

/** Pinned MIT/ISC solver in a short-lived V8 engine with no host bindings. Cache only extracted code. */
internal class YouTubeTvNDecoder(context: Context) {
    private val assets = context.applicationContext.assets
    private val cache = AtomicFile(java.io.File(context.applicationContext.cacheDir, "youtube-tcl-n.json"))
    private val debug = context.applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE != 0
    private val lock = Mutex()
    private var cachedPlayer = ""
    private var cachedCode: String? = null

    suspend fun decode(playerUrl: String, playerCode: String, parameters: List<String>): Map<String, String> = lock.withLock {
        val startedAt = System.nanoTime()
        require(parameters.size <= 10 && parameters.all { it.matches(Regex("[A-Za-z0-9_-]{1,4096}")) })
        require(playerCode.length <= 8 * 1024 * 1024)
        val digest = java.security.MessageDigest.getInstance("SHA-256").digest(playerCode.toByteArray()).joinToString("") { "%02x".format(it) }
        if (cachedPlayer != playerUrl) withContext(Dispatchers.IO) {
            runCatching { cache.openRead().use { JSONObject(it.readBytesBounded(16 * 1024 * 1024).toString(Charsets.UTF_8)) } }
                .getOrNull()?.takeIf { it.optInt("solverRevision") == 1 && it.optString("player") == playerUrl && it.optString("sha256") == digest }
                ?.optString("code")?.takeIf { it.isNotBlank() && it.length <= 8 * 1024 * 1024 }?.let { cachedPlayer = playerUrl; cachedCode = it }
        }
        val challenges = parameters.distinct().associateWith { "https://www.youtube.com/videoplayback?n=$it" }
        val request = JSONObject().put("challenges", JSONArray(challenges.values.toList()))
        if (cachedPlayer == playerUrl && cachedCode != null) request.put("type", "preprocessed").put("preprocessed_player", cachedCode)
        else request.put("type", "player").put("player", playerCode).put("output_preprocessed", true)
        Executors.newSingleThreadExecutor { task -> Thread(task, "youtube-n-decoder").apply { isDaemon = true } }
            .asCoroutineDispatcher().use { dispatcher -> withContext(dispatcher) {
                val engine = try {
                    V8.setFlags("--max-old-space-size=192")
                    V8.createV8Runtime()
                } catch (_: LinkageError) { throw IOException("当前设备无法加载 YouTube 电视解析运行库") }
                val timer = Executors.newSingleThreadScheduledExecutor { task -> Thread(task, "youtube-n-timeout").apply { isDaemon = true } }
                val guard = Any()
                var active = true
                val cancellation = CoroutineScope(coroutineContext).launch(Dispatchers.IO) {
                    try { awaitCancellation() }
                    finally { synchronized(guard) { if (active) engine.terminateExecution() } }
                }
                val deadline = timer.schedule({ synchronized(guard) { if (active) engine.terminateExecution() } },
                    if (cachedPlayer == playerUrl && cachedCode != null) 8L else 45L, java.util.concurrent.TimeUnit.SECONDS)
                var phase = "初始化"
                try {
                    val libraries = if (request.optString("type") == "preprocessed") listOf("polyfill.js", "tcl.solver.js")
                        else listOf("polyfill.js", "meriyah-6.1.4.min.js", "astring-1.9.0.min.js", "tcl.solver.js")
                    if (request.optString("type") == "preprocessed") engine.executeVoidScript("var meriyah = null; var astring = null;")
                    for (name in libraries) {
                        phase = name
                        val code = assets.open("youtube-n/$name").bufferedReader().use { it.readText() }
                        engine.executeVoidScript(code, name, 0)
                    }
                    phase = "转换"
                    val output = JSONObject(engine.executeStringScript("JSON.stringify(tclSolver($request))", "youtube-n-request.js", 0))
                    if (output.optString("type") != "result") {
                        val detail = output.optString("error").lineSequence().firstOrNull().orEmpty()
                            .replace(Regex("https?://\\S+"), "[URL omitted]")
                            .replace(Regex("[A-Za-z0-9_-]{12,}"), "[identifier omitted]")
                            .replace(Regex("[^A-Za-z0-9 _.,:()'\"$\\[\\]-]"), " ").take(180)
                        val step = output.optString("phase").takeIf { it in setOf("preprocess.parse", "preprocess.globals", "preprocess.callsite", "preprocess.dependencies", "preprocess.emit", "compile", "evaluate") }.orEmpty()
                        throw IOException("YouTube 当前电视播放器的 n 参数转换未成功（$step / $detail）")
                    }
                    val rows = output.optJSONObject("results") ?: throw IOException("YouTube n 参数转换返回空结果")
                    val result = challenges.mapValues { (original, challenge) ->
                        rows.optString(challenge).takeIf { it.matches(Regex("[A-Za-z0-9_-]{1,4096}")) && it != original && !it.startsWith("enhanced_except_") }
                            ?: throw IOException("YouTube n 参数转换未返回有效结果")
                    }
                    coroutineContext.ensureActive()
                    val extracted = output.optString("preprocessed_player")
                    if (debug) android.util.Log.d("FreedeskYouTubePrep", "nTransformMode=${request.optString("type")} extractedChars=${extracted.length} elapsedMs=${(System.nanoTime() - startedAt) / 1_000_000}")
                    extracted.takeIf { it.isNotBlank() && it.length <= 8 * 1024 * 1024 }?.let {
                        cachedPlayer = playerUrl; cachedCode = it
                        val bytes = JSONObject().put("solverRevision", 1).put("player", playerUrl).put("sha256", digest).put("code", it).toString().toByteArray()
                        if (bytes.size <= 16 * 1024 * 1024) withContext(Dispatchers.IO) {
                            var stream: java.io.FileOutputStream? = null
                            try { stream = cache.startWrite(); stream.write(bytes); cache.finishWrite(stream) }
                            catch (_: Exception) { stream?.let(cache::failWrite) }
                        }
                    }
                    result
                } catch (e: CancellationException) { throw e }
                catch (e: IOException) { coroutineContext.ensureActive(); throw e }
                catch (e: Exception) {
                    coroutineContext.ensureActive()
                    val detail = e.message.orEmpty().lowercase()
                    val reason = when {
                        "memory" in detail -> "内存上限"
                        "timeout" in detail || "timed out" in detail || "interrupt" in detail || "terminat" in detail -> "执行超时"
                        "stack" in detail -> "栈上限"
                        "convert" in detail -> "返回类型"
                        else -> e.javaClass.simpleName.take(60)
                    }
                    throw IOException("YouTube n 参数转换失败（$phase / $reason），未发送未转换的媒体地址")
                }
                finally {
                    deadline.cancel(false); timer.shutdownNow()
                    synchronized(guard) { active = false; engine.release(false) }
                    cancellation.cancel()
                }
            } }
    }

    fun clear() { cachedPlayer = ""; cachedCode = null }
}
