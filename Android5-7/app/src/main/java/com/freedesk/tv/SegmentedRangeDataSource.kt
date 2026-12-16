package com.freedesk.tv

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/** 记录多线程分片加速引擎是否在当前播放中激活，供播放器元数据栏展示徽章。 */
internal object SegmentedRangeTelemetry {
    @Volatile
    var activeThreads: Int = 0
        private set
    private val lastActiveAtMs = AtomicLong(0L)

    fun markActive(threads: Int) {
        activeThreads = threads
        lastActiveAtMs.set(System.currentTimeMillis())
    }

    fun reset() {
        activeThreads = 0
        lastActiveAtMs.set(0L)
    }

    fun isRecentlyActive(windowMs: Long = 10 * 60_000L): Boolean =
        activeThreads > 1 && (System.currentTimeMillis() - lastActiveAtMs.get() <= windowMs)
}

/**
 * 宿主级可选多线程 HTTP Range 分片预读数据源（API 21+ 兼容，零外部依赖）。
 *
 * - 仅对支持 `206 Partial Content` 且总大小 >= 8 MiB 的非 HLS/DASH 大文件直链激活；
 * - 使用 4 线程守护池预读后续 6 个 1 MiB 分片（上限 ~6 MiB 内存滑窗，低内存 32 位盒子安全不 OOM）；
 * - 任意不满足 206、小于 8 MiB 或分片拉取异常自动透明回退单流 [fallbackFactory]；
 * - `close()` / Seek 立即取消所有在途 OkHttp 请求并释放内存。
 */
@OptIn(UnstableApi::class)
internal class SegmentedRangeDataSource(
    private val client: OkHttpClient,
    private val defaultHeaders: Map<String, String>,
    private val fallbackFactory: DataSource.Factory,
    private val threadCount: Int = 4,
    private val chunkSize: Int = CHUNK_SIZE_BYTES,
    private val prefetchWindowChunks: Int = PREFETCH_CHUNKS,
) : BaseDataSource(/* isNetwork = */ true) {

    class Factory(
        private val client: OkHttpClient,
        private val defaultHeaders: Map<String, String>,
        private val fallbackFactory: DataSource.Factory,
        private val threadCount: Int = 4,
    ) : DataSource.Factory {
        override fun createDataSource(): DataSource =
            SegmentedRangeDataSource(client, defaultHeaders, fallbackFactory, threadCount)
    }

    private class ChunkSlot(val index: Long, val start: Long, val end: Long) {
        val latch = CountDownLatch(1)
        val data = AtomicReference<ByteArray?>(null)
        val error = AtomicReference<IOException?>(null)
        val callRef = AtomicReference<Call?>(null)
        val cancelled = AtomicBoolean(false)

        fun cancel() {
            if (cancelled.compareAndSet(false, true)) {
                callRef.get()?.cancel()
                latch.countDown()
            }
        }
    }

    private var delegateFallback: DataSource? = null
    private var currentUri: Uri? = null
    private var requestHeaders: Map<String, String> = emptyMap()
    private var totalFileSize: Long = -1L
    private var readPosition: Long = 0L
    private var readEndExclusive: Long = Long.MAX_VALUE
    private val closed = AtomicBoolean(false)
    private val chunks = ConcurrentHashMap<Long, ChunkSlot>()
    private var activeChunk: ChunkSlot? = null
    private var activeChunkBytes: ByteArray? = null
    private var openedSegmented = false

    override fun open(dataSpec: DataSpec): Long {
        closed.set(false)
        openedSegmented = false
        val uri = dataSpec.uri
        val urlStr = uri.toString()
        // 对短小 Range 探测（如 MKV/MP4 头与尾部 moov/cues 索引读取）直通单流，避免每次起播 seek 都同步阻塞下载整块。
        if (!isEligibleUrl(urlStr) || dataSpec.httpMethod != DataSpec.HTTP_METHOD_GET ||
            (dataSpec.length != C.LENGTH_UNSET.toLong() && dataSpec.length in 1L..FIRST_PROBE_BYTES)
        ) {
            return openFallback(dataSpec)
        }

        val merged = linkedMapOf<String, String>()
        merged.putAll(defaultHeaders)
        dataSpec.httpRequestHeaders.forEach { (k, v) ->
            if (!k.equals("Range", ignoreCase = true)) merged[k] = v
        }
        val start = dataSpec.position.coerceAtLeast(0L)
        // 首块仅拉取 256 KiB 探测并快速交付首帧，后续分片由 4 线程按 1 MiB 异步预读。
        val probeEnd = start + FIRST_PROBE_BYTES - 1L

        val probeReq = buildRangeRequest(urlStr, merged, start, probeEnd)
        val firstResponse = try {
            client.newCall(probeReq).execute()
        } catch (_: Throwable) {
            return openFallback(dataSpec)
        }

        if (firstResponse.code != 206) {
            firstResponse.close()
            return openFallback(dataSpec)
        }
        val contentRange = firstResponse.header("Content-Range").orEmpty()
        val parsedTotal = parseContentRangeTotal(contentRange)
        if (parsedTotal == null || parsedTotal < MIN_TOTAL_BYTES) {
            firstResponse.close()
            return openFallback(dataSpec)
        }

        val firstBytes = try {
            firstResponse.use { resp ->
                resp.body?.bytes() ?: throw IOException("空分片响应")
            }
        } catch (_: Throwable) {
            return openFallback(dataSpec)
        }

        // 探测成功：进入 4 线程分片预读模式
        transferInitializing(dataSpec)
        currentUri = uri
        requestHeaders = merged
        totalFileSize = parsedTotal
        readPosition = start
        readEndExclusive = if (dataSpec.length != C.LENGTH_UNSET.toLong()) {
            minOf(parsedTotal, start + dataSpec.length)
        } else {
            parsedTotal
        }
        openedSegmented = true
        SegmentedRangeTelemetry.markActive(threadCount)

        val firstChunkIdx = start / chunkSize
        // 若 start 与 chunkSize 对齐则缓存整块；否则将本次探测字节作为临时首块放入
        val firstSlot = ChunkSlot(firstChunkIdx, start, start + firstBytes.size - 1L).apply {
            data.set(firstBytes)
            latch.countDown()
        }
        activeChunk = firstSlot
        activeChunkBytes = firstBytes

        schedulePrefetch(start + firstBytes.size)
        transferStarted(dataSpec)
        return (readEndExclusive - readPosition).coerceAtLeast(0L)
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        delegateFallback?.let { return it.read(buffer, offset, length) }
        if (length == 0) return 0
        if (closed.get() || readPosition >= readEndExclusive) return C.RESULT_END_OF_INPUT

        val slot = ensureChunkFor(readPosition) ?: return C.RESULT_END_OF_INPUT
        val bytes = activeChunkBytes ?: return C.RESULT_END_OF_INPUT
        val innerOffset = (readPosition - slot.start).toInt()
        if (innerOffset < 0 || innerOffset >= bytes.size) {
            // 当前块已消费完毕，清理并切下一块
            chunks.remove(slot.index)
            activeChunk = null
            activeChunkBytes = null
            return read(buffer, offset, length)
        }

        val maxByChunk = bytes.size - innerOffset
        val maxByLimit = (readEndExclusive - readPosition).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        val toCopy = minOf(length, maxByChunk, maxByLimit)
        System.arraycopy(bytes, innerOffset, buffer, offset, toCopy)
        readPosition += toCopy
        bytesTransferred(toCopy)

        if (readPosition > slot.end) {
            chunks.remove(slot.index)
            activeChunk = null
            activeChunkBytes = null
            schedulePrefetch(readPosition)
        }
        return toCopy
    }

    override fun getUri(): Uri? = delegateFallback?.uri ?: currentUri

    override fun close() {
        delegateFallback?.let {
            try { it.close() } finally { delegateFallback = null }
            return
        }
        closed.set(true)
        chunks.values.forEach { it.cancel() }
        chunks.clear()
        activeChunk?.cancel()
        activeChunk = null
        activeChunkBytes = null
        if (openedSegmented) {
            openedSegmented = false
            transferEnded()
        }
        currentUri = null
    }

    private fun openFallback(dataSpec: DataSpec): Long {
        val fb = fallbackFactory.createDataSource()
        delegateFallback = fb
        return fb.open(dataSpec)
    }

    private fun ensureChunkFor(position: Long): ChunkSlot? {
        val current = activeChunk
        val currentBytes = activeChunkBytes
        if (current != null && currentBytes != null && position >= current.start && position <= current.end) {
            return current
        }

        val idx = position / chunkSize
        val alignedStart = idx * chunkSize
        val alignedEnd = minOf(readEndExclusive - 1L, alignedStart + chunkSize - 1L)
        if (alignedStart > alignedEnd) return null

        val slot = chunks[idx] ?: startChunkFetch(idx, alignedStart, alignedEnd)
        schedulePrefetch(alignedEnd + 1L)

        while (!closed.get()) {
            if (slot.latch.await(250, TimeUnit.MILLISECONDS)) break
        }
        if (closed.get()) throw IOException("分段读取已取消")
        slot.error.get()?.let { throw it }
        val bytes = slot.data.get() ?: throw IOException("分段数据缺失")
        activeChunk = slot
        activeChunkBytes = bytes
        return slot
    }

    private fun schedulePrefetch(fromPosition: Long) {
        if (closed.get() || fromPosition >= readEndExclusive) return
        val firstIdx = fromPosition / chunkSize
        for (i in 0 until prefetchWindowChunks) {
            val idx = firstIdx + i
            val start = idx * chunkSize
            if (start >= readEndExclusive) break
            if (chunks.containsKey(idx)) continue
            val end = minOf(readEndExclusive - 1L, start + chunkSize - 1L)
            startChunkFetch(idx, start, end)
        }
        // 清理远远落后当前消费位置的残留分片，确保内存滑窗有界
        val minKeep = (readPosition / chunkSize) - 1
        chunks.keys.filter { it < minKeep }.forEach { oldKey ->
            chunks.remove(oldKey)?.cancel()
        }
    }

    private fun startChunkFetch(index: Long, start: Long, end: Long): ChunkSlot {
        val created = ChunkSlot(index, start, end)
        val existing = chunks.putIfAbsent(index, created)
        if (existing != null) return existing

        val urlStr = currentUri?.toString().orEmpty()
        val hdrs = requestHeaders
        sharedExecutor.execute {
            if (closed.get() || created.cancelled.get()) {
                created.latch.countDown()
                return@execute
            }
            var lastError: IOException? = null
            for (attempt in 0..1) {
                if (closed.get() || created.cancelled.get()) break
                try {
                    val call = client.newCall(buildRangeRequest(urlStr, hdrs, start, end))
                    created.callRef.set(call)
                    call.execute().use { resp ->
                        if (resp.code != 206 && resp.code != 200) {
                            throw IOException("HTTP ${resp.code}")
                        }
                        val bodyBytes = resp.body?.bytes() ?: throw IOException("空响应体")
                        created.data.set(bodyBytes)
                        lastError = null
                    }
                    break
                } catch (e: IOException) {
                    lastError = e
                } catch (e: Throwable) {
                    lastError = IOException(e.message ?: "分段拉取异常", e)
                }
            }
            if (lastError != null && created.data.get() == null) {
                created.error.set(lastError)
            }
            created.latch.countDown()
        }
        return created
    }

    private fun buildRangeRequest(url: String, headers: Map<String, String>, start: Long, end: Long): Request {
        val builder = Request.Builder().url(url)
        var hasUa = false
        headers.forEach { (k, v) ->
            if (k.equals("User-Agent", ignoreCase = true)) hasUa = true
            builder.header(k, v)
        }
        if (!hasUa) builder.header("User-Agent", "Freedesk-TV/1.0.0")
        builder.header("Range", "bytes=$start-$end")
        return builder.build()
    }

    companion object {
        private const val FIRST_PROBE_BYTES = 256 * 1024 // 256 KiB 首块快返
        private const val CHUNK_SIZE_BYTES = 1024 * 1024 // 1 MiB
        private const val PREFETCH_CHUNKS = 6 // 6 MiB 滑窗，兼顾 4K 吞吐与 32 位盒子低内存
        private const val MIN_TOTAL_BYTES = 8L * 1024 * 1024 // <8 MiB 不拆分
        private val CONTENT_RANGE_TOTAL = Regex("bytes\\s+\\d+-\\d+/(\\d+)", RegexOption.IGNORE_CASE)
        private val PRIVATE_IPV4_REGEX = Regex("^(10\\.|192\\.168\\.|169\\.254\\.|127\\.|172\\.(1[6-9]|2\\d|3[01])\\.)")
        private val threadId = AtomicInteger(1)
        private val sharedExecutor = Executors.newFixedThreadPool(4) { task ->
            Thread(task, "freedesk-range-${threadId.getAndIncrement()}").apply { isDaemon = true }
        }

        internal fun parseContentRangeTotal(header: String): Long? =
            CONTENT_RANGE_TOTAL.find(header.trim())?.groupValues?.getOrNull(1)?.toLongOrNull()

        internal fun isEligibleUrl(url: String): Boolean {
            if (!url.startsWith("http://", true) && !url.startsWith("https://", true)) return false
            val lowerPath = url.substringBefore('?').substringBefore('#').lowercase()
            if (lowerPath.endsWith(".m3u8") || lowerPath.endsWith(".m3u") ||
                lowerPath.endsWith(".mpd") || lowerPath.endsWith(".ism") ||
                lowerPath.endsWith(".ts") || lowerPath.endsWith(".m2ts")
            ) return false
            // 本地及局域网代理地址（127.0.0.1 / 192.168.x.x / 10.x.x.x 等 wex GoProxy）自身已有并发代理，不叠加重复分片
            val host = runCatching { java.net.URI(url).host?.lowercase() }.getOrNull().orEmpty()
            if (host == "127.0.0.1" || host == "localhost" || host == "::1" ||
                host.endsWith(".local") || host.endsWith(".lan") || PRIVATE_IPV4_REGEX.containsMatchIn(host)
            ) return false
            return true
        }
    }
}
