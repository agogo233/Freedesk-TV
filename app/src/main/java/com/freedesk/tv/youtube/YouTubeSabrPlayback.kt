@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
package com.freedesk.tv.youtube

import android.content.Context
import android.net.Uri
import androidx.media3.common.C
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import okhttp3.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.util.TreeMap
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong

/** Ephemeral protocol configuration. Credentials and signed URLs never enter disk metadata or player URIs. */
internal class SabrConfig(val id: String, val url: String, val version: String, val ustreamer: ByteArray,
    val formats: List<SabrFormat>, val reload: suspend (String) -> SabrConfig, val poToken: ByteArray = byteArrayOf(), val urlDecoded: Boolean = false)

/** Fixed-size disk blocks preserve original absolute container offsets, including gaps after a seek. */
internal class SabrSpool(private val folder: File, val length: Long, private val maxBlocks: Int = 17) : Closeable {
    private class Block(val file: File) {
        val io = RandomAccessFile(file, "rw")
        val ranges = TreeMap<Int, Int>()
        fun close() { io.close(); file.delete() }
    }
    private val blocks = LinkedHashMap<Long, Block>(32, .75f, true)
    var progress = 0L; private set
    init { require(length in 1..(8L * 1024 * 1024 * 1024)); check(folder.mkdirs() || folder.isDirectory) }
    fun write(position: Long, data: ByteArray, offset: Int, count: Int, demand: Long) {
        if (position < 0 || position >= length || offset < 0 || count < 0 || offset + count > data.size) throw IOException("SABR 媒体范围无效")
        var current = position; var source = offset; var remaining = count.coerceAtMost((length - position).coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
        while (remaining > 0) {
            val index = current / BLOCK; val local = (current % BLOCK).toInt(); val size = remaining.coerceAtMost(BLOCK - local)
            val block = blocks.getOrPut(index) { Block(File(folder, "$index.part")) }
            val previous = block.ranges.floorEntry(local)
            if (previous == null || previous.value < local + size) progress += size
            block.io.seek(local.toLong()); block.io.write(data, source, size)
            var start = local; var end = local + size
            block.ranges.floorEntry(start)?.takeIf { it.value >= start }?.let { start = it.key; end = maxOf(end, it.value); block.ranges.remove(it.key) }
            var next = block.ranges.ceilingEntry(start)
            while (next != null && next.key <= end) { end = maxOf(end, next.value); block.ranges.remove(next.key); next = block.ranges.ceilingEntry(start) }
            block.ranges[start] = end
            while (blocks.size > maxBlocks) {
                val victim = blocks.keys.firstOrNull { it != 0L && it != index && it != demand / BLOCK } ?: break
                blocks.remove(victim)?.close()
            }
            source += size; current += size; remaining -= size
        }
    }
    fun covered(position: Long): Boolean {
        if (position >= length) return true
        val block = blocks[position / BLOCK] ?: return false
        val local = (position % BLOCK).toInt()
        return block.ranges.floorEntry(local)?.value?.let { it > local } == true
    }
    fun read(position: Long, target: ByteArray, offset: Int, count: Int): Int {
        if (position >= length) return -1
        val block = blocks[position / BLOCK] ?: return 0
        val local = (position % BLOCK).toInt(); val range = block.ranges.floorEntry(local) ?: return 0
        val size = minOf(count, range.value - local, (length - position).coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
        if (size <= 0) return 0
        block.io.seek(local.toLong()); block.io.readFully(target, offset, size); return size
    }
    override fun close() { blocks.values.forEach(Block::close); blocks.clear(); folder.delete() }
    companion object { const val BLOCK = 4 * 1024 * 1024 }
}

/** One selected rendition, paced by the extractor's demand. Closing a DataSource does not kill a seek/reopen. */
private class SabrTrack(private var config: SabrConfig, val format: SabrFormat, folder: File,
    private val http: OkHttpClient, private val playerTime: AtomicLong, private val debug: Boolean, private val paired: SabrFormat?) : Closeable {
    private val lock = Object()
    private val spool = SabrSpool(folder, format.contentLength, if (format.height > 0) 35 else 5)
    private var closed = false; private var failure: IOException? = null
    private var worker: Thread? = null; private var call: Call? = null
    private var demand = 0L; private var reset = 0; private var requestedPosition = 0L
    private var readers = 0
    private var windowStart = Long.MAX_VALUE; private var windowEnd = 0L
    fun open(position: Long) = synchronized(lock) {
        if (position < 0 || position > format.contentLength) throw IOException("SABR 定位超出资源范围")
        if (closed) throw IOException("高清播放已关闭")
        readers++; failure = null
        demand = position; requestedPosition = position
        if (!spool.covered(position)) {
            reset++; failure = null; call?.cancel()
        }
        if (worker?.isAlive != true) {
            worker = Thread({ run() }, "youtube-sabr-${format.itag}").apply { isDaemon = true; start() }
        }
        lock.notifyAll()
    }
    fun releaseReader() = synchronized(lock) { if (readers > 0) readers--; lock.notifyAll() }
    fun idle(): Boolean = synchronized(lock) { readers == 0 }
    fun read(position: Long, target: ByteArray, offset: Int, count: Int): Int = synchronized(lock) {
        demand = position; lock.notifyAll()
        val deadline = System.nanoTime() + 45_000_000_000L
        while (true) {
            if (closed) throw IOException("高清播放已关闭")
            val size = spool.read(position, target, offset, count)
            if (size != 0) { demand = position + maxOf(size, 0); lock.notifyAll(); return@synchronized size }
            // A backward seek can begin in cached init data and then reach an evicted/missing region without another open().
            if (windowStart != Long.MAX_VALUE && (position < windowStart || windowEnd > position + ahead())) {
                requestedPosition = position; reset++; windowStart = Long.MAX_VALUE; call?.cancel(); lock.notifyAll()
            }
            failure?.let { throw it }
            if (System.nanoTime() >= deadline) throw IOException("YouTube 高清分段等待超时")
            try { lock.wait(250) } catch (e: InterruptedException) { Thread.currentThread().interrupt(); throw IOException("高清读取已取消", e) }
        }
        @Suppress("UNREACHABLE_CODE") 0
    }
    private fun ahead() = if (format.height > 0) 8L * 1024 * 1024 else 1024L * 1024
    private fun run() {
        var generation = -1; var target = 0L; var margin = 10_000L; var landings = 0
        var time = 0L; var firstTime = -1L; var endTime = 0L; var firstSequence = -1L; var endSequence = -1L
        var cookie = byteArrayOf(); val contexts = linkedMapOf<Int, ByteArray>()
        var currentUrl = config.url; var requestNumber = 0; var dry = 0; var protection = 0L; var reloads = 0
        var pendingReset = true; var initialized = false
        try {
            while (true) {
                synchronized(lock) {
                    if (closed) return
                    if (generation != reset || pendingReset) {
                        generation = reset; pendingReset = false; target = requestedPosition
                        val hint = if (playerTime.get() > 0) playerTime.get() else if (format.durationMs > 0) target * format.durationMs / format.contentLength else 0
                        time = if (target == 0L) 0 else (hint - margin).coerceAtLeast(0)
                        firstTime = -1; endTime = time; firstSequence = -1; endSequence = -1
                        windowStart = Long.MAX_VALUE; windowEnd = 0; dry = 0
                    }
                    while (!closed && generation == reset && (readers == 0 || windowEnd > demand + ahead() ||
                        (windowEnd > demand && endTime > playerTime.get() + 30_000))) lock.wait()
                    if (closed) return
                    if (generation != reset) continue
                }
                val ranges = if (firstSequence < 0) emptyList() else listOf(SabrProto().bytes(1, format.identity())
                    .number(2, firstTime.coerceAtLeast(0)).number(3, (endTime - firstTime).coerceAtLeast(0))
                    .number(4, firstSequence).number(5, endSequence).build())
                val request = Request.Builder().url(currentUrl.toHttpUrl().newBuilder().setQueryParameter("rn", (requestNumber++).toString()).build())
                    .header("User-Agent", YouTubeTvProvider.TV_AGENT).header("Origin", "https://www.youtube.com")
                    .post(sabrRequest(config.version, config.ustreamer, format, time, ranges, initialized, cookie, contexts, paired, config.poToken)
                        .toRequestBody("application/x-protobuf".toMediaType())).build()
                val pending = http.newCall(request)
                synchronized(lock) { if (closed) return; if (generation != reset) continue; call = pending }
                val headers = mutableMapOf<Long, Header>(); var backoff = 0L; var reload = ""; var count = 0
                val types = sortedMapOf<Int, Int>(); var responseStart = -1L; var responseEnd = -1L
                val before = synchronized(lock) { spool.progress }
                try {
                    pending.execute().use { reply ->
                        if (!reply.isSuccessful) throw IOException("YouTube 高清传输 HTTP ${reply.code}")
                        SabrUmp.parts(requireNotNull(reply.body).byteStream()) { type, data ->
                            types[type] = (types[type] ?: 0) + 1
                            synchronized(lock) { if (closed || generation != reset) throw IOException("高清请求已取消") }
                            when (type) {
                                20 -> {
                                    val fields = SabrProto.read(data)
                                    val identity = SabrProto.read(fields.bytes(13))
                                    val itag = fields.number(3, identity.number(1))
                                    val timing = SabrProto.read(fields.bytes(15)); val scale = timing.number(3, 1000).coerceAtLeast(1)
                                    if (fields.number(7) != 0L) throw IOException("SABR 压缩媒体暂不支持")
                                    if (itag == format.itag.toLong()) {
                                        initialized = true
                                        val header = Header(fields.number(6, -1), fields.number(8) != 0L, fields.number(9, -1),
                                            fields.number(11, timing.number(1) * 1000 / scale), fields.number(12, timing.number(2) * 1000 / scale))
                                        if (header.start < 0) throw IOException("SABR 分段缺少绝对位置")
                                        headers[fields.number(1)] = header
                                        if (!header.initial) synchronized(lock) {
                                            responseStart = if (responseStart < 0) header.time else minOf(responseStart, header.time)
                                            responseEnd = maxOf(responseEnd, header.time + header.duration)
                                            windowStart = minOf(windowStart, header.start)
                                            if (!spool.covered(target) && windowStart > target && target > 0 && landings < 5 && time > 0) {
                                                margin = (margin * 2).coerceAtMost(format.durationMs.coerceAtLeast(120_000)); landings++; pendingReset = true
                                            }
                                        }
                                    }
                                }
                                21 -> {
                                    val input = data.inputStream(); val id = SabrUmp.integer(input) ?: throw IOException("SABR 分段编号缺失")
                                    headers[id]?.let { header ->
                                        val prefix = data.size - input.available()
                                        synchronized(lock) {
                                            spool.write(header.start + header.received, data, prefix, input.available(), demand)
                                            header.received += input.available()
                                            if (!header.initial) windowEnd = maxOf(windowEnd, header.start + header.received)
                                            lock.notifyAll()
                                        }
                                    }
                                }
                                22 -> {
                                    val id = SabrUmp.integer(data.inputStream())
                                    headers.remove(id)?.let { header -> if (!header.initial && header.received > 0) {
                                        firstTime = if (firstTime < 0) header.time else minOf(firstTime, header.time)
                                        endTime = maxOf(endTime, header.time + header.duration)
                                        firstSequence = if (firstSequence < 0) header.sequence else minOf(firstSequence, header.sequence)
                                        endSequence = maxOf(endSequence, header.sequence); count++
                                    } }
                                }
                                35 -> { val policy = SabrProto.read(data); cookie = policy.bytes(7); backoff = maxOf(backoff, policy.number(4)) }
                                42 -> {
                                    val identity = SabrProto.read(SabrProto.read(data).bytes(2))
                                    if (identity.number(1) == format.itag.toLong()) initialized = true
                                }
                                43 -> { val redirect = SabrProto.read(data).text(1); requireSabrUrl(redirect); currentUrl = redirect }
                                44 -> throw IOException("YouTube 高清传输返回协议错误")
                                46 -> reload = SabrProto.read(SabrProto.read(data).bytes(1)).text(1)
                                57 -> { val update = SabrProto.read(data); if (contexts.size >= 32) throw IOException("SABR 上下文过多"); contexts[update.number(1).toInt()] = update.bytes(3) }
                                58 -> protection = SabrProto.read(data).number(1)
                            }
                        }
                    }
                } catch (e: IOException) { synchronized(lock) { if (closed) return; if (generation != reset) continue }; throw e }
                finally { synchronized(lock) { if (call === pending) call = null } }
                if (debug) android.util.Log.d("FreedeskSabr", "itag=${format.itag} rn=$requestNumber time=$time returned=$responseStart..$responseEnd progress=${synchronized(lock) { spool.progress - before }} status=$protection cookieBytes=${cookie.size} contexts=${contexts.size} selected=$initialized backoff=$backoff parts=$types")
                if (reload.isNotBlank()) {
                    if (++reloads > 3) throw IOException("YouTube 高清服务反复要求刷新，请稍后重试")
                    val updated = kotlinx.coroutines.runBlocking { config.reload(reload) }
                    if (updated.formats.none { it.itag == format.itag && it.lastModified == format.lastModified }) throw IOException("YouTube 高清资源版本已变化，请重开视频")
                    config = updated; currentUrl = updated.url; cookie = byteArrayOf(); contexts.clear(); initialized = false; pendingReset = true; continue
                }
                if (backoff > 30_000) throw IOException("YouTube 高清服务等待时间过长")
                if (backoff > 0) Thread.sleep(backoff)
                if (pendingReset) continue
                val advanced = synchronized(lock) { spool.progress > before }
                dry = if (advanced) 0 else dry + 1
                if (dry >= 3 && protection >= 3) throw IOException("当前高清资源需要额外播放验证")
                if (dry >= 6) throw IOException("YouTube 高清分段未继续返回")
                if (dry > 0 && backoff == 0L) Thread.sleep(200)
                time = if (endTime > 0) endTime + 1 else time
                synchronized(lock) {
                    if (windowEnd >= format.contentLength) {
                        while (!closed && generation == reset) lock.wait()
                    }
                }
            }
        } catch (_: InterruptedException) { Thread.currentThread().interrupt() }
        catch (e: Exception) { synchronized(lock) { if (!closed) failure = if (e is IOException) e else IOException("YouTube 高清传输未成功", e); lock.notifyAll() } }
        finally { synchronized(lock) { worker = null; lock.notifyAll() } }
    }
    override fun close() = synchronized(lock) {
        if (!closed) { closed = true; call?.cancel(); worker?.interrupt(); lock.notifyAll(); spool.close() }
    }
    private class Header(val start: Long, val initial: Boolean, val sequence: Long, val time: Long, val duration: Long, var received: Int = 0)
}

internal fun requireSabrUrl(url: String) { if (tvMediaUrl(url) == null) throw IOException("YouTube 高清服务地址无效") }

internal class YouTubeSabrPlayback(context: Context, private val http: OkHttpClient) : Closeable {
    private val debug = context.applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE != 0
    private val segmentHttp = http.newBuilder().callTimeout(25, java.util.concurrent.TimeUnit.SECONDS).build()
    val playerTime = AtomicLong(0)
    private val folder = File(context.cacheDir, "youtube-sabr-${UUID.randomUUID()}")
    private val tracks = linkedMapOf<String, SabrTrack>()
    @Synchronized private fun track(config: SabrConfig, format: SabrFormat, paired: SabrFormat?): SabrTrack {
        val key = config.id + ":" + format.key
        tracks.remove(key)?.let { tracks[key] = it; return it }
        return tracks.getOrPut(key) {
            // Different languages can share an itag. Keep their identities and spool files separate.
            if (tracks.size >= 4) {
                val oldest = (tracks.entries.firstOrNull { it.value.format.height > 0 && it.value.idle() }
                    ?: tracks.entries.firstOrNull { it.value.idle() })?.key
                    ?: throw IOException("高清音轨仍在使用，请重新打开视频")
                tracks.remove(oldest)?.close()
            }
            SabrTrack(config, format, File(folder, "${config.id}-${format.key}"), segmentHttp, playerTime, debug, paired)
        }
    }
    fun factory(config: SabrConfig, format: SabrFormat, paired: SabrFormat? = null): DataSource.Factory = DataSource.Factory {
        object : BaseDataSource(true) {
            private var selected: SabrTrack? = null; private var position = 0L; private var remaining = 0L; private var uri: Uri? = null
            override fun open(dataSpec: DataSpec): Long {
                transferInitializing(dataSpec)
                val value = track(config, format, paired)
                value.open(dataSpec.position); selected = value; position = dataSpec.position
                remaining = if (dataSpec.length == C.LENGTH_UNSET.toLong()) format.contentLength - position else minOf(dataSpec.length, format.contentLength - position)
                uri = dataSpec.uri; transferStarted(dataSpec); return remaining
            }
            override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                if (length == 0) return 0
                if (remaining == 0L) return C.RESULT_END_OF_INPUT
                val size = requireNotNull(selected).read(position, buffer, offset, minOf(length.toLong(), remaining).toInt())
                if (size > 0) { position += size; remaining -= size; bytesTransferred(size) }; return size
            }
            override fun getUri(): Uri? = uri
            override fun close() { if (selected != null) { selected?.releaseReader(); selected = null; uri = null; transferEnded() } }
        }
    }
    @Synchronized override fun close() { tracks.values.forEach(SabrTrack::close); tracks.clear(); folder.delete() }
}
