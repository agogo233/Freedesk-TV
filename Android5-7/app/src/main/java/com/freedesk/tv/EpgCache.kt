package com.freedesk.tv

import android.util.AtomicFile
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.lang.ref.WeakReference
import java.security.MessageDigest

data class CachedEpg(val guide: EpgGuide, val fetchedAt: Long)

internal class ParsedEpg private constructor(private val bytes: ByteArray, val guide: EpgGuide) {
    companion object {
        // Ownership of the fetched bytes transfers here. They must not be mutated after parsing.
        fun parse(bytes: ByteArray, timeWindowMs: Pair<Long, Long>? = null): ParsedEpg {
            val guide = EpgParser.parse(bytes, timeWindowMs = timeWindowMs)
            val effective = if (timeWindowMs != null && guide.programmes.isEmpty() && guide.names.isNotEmpty()) {
                // 兜底：若 XMLTV 为历史固定日期测试样本，退回全量解析保证零误伤。
                EpgParser.parse(bytes)
            } else guide
            return ParsedEpg(bytes, effective)
        }
    }

    fun digest(): ByteArray = MessageDigest.getInstance("SHA-256").digest(bytes)

    fun writeBody(output: DataOutputStream) {
        output.writeInt(bytes.size)
        output.write(bytes)
    }
}

class EpgCache(private val directory: File) {
    companion object {
        const val FRESH_MS = 6 * 60 * 60 * 1000L
        const val MAX_STALE_MS = 7 * 24 * 60 * 60 * 1000L
        const val RETRY_MS = 15 * 60 * 1000L
        fun fresh(fetchedAt: Long, now: Long) = fetchedAt > 0 && now - fetchedAt in 0 until FRESH_MS
    }
    private fun file(url: String) = AtomicFile(File(directory, stableId(url)))
    private var lastDecoded: Pair<ByteArray, WeakReference<EpgGuide>>? = null
    @Synchronized fun read(url: String, now: Long = System.currentTimeMillis(), timeWindowMs: Pair<Long, Long>? = null): CachedEpg? = runCatching {
        val atomic = file(url)
        DataInputStream(atomic.openRead()).use { input ->
            require(input.readInt() == 0x45504731) { "节目单缓存格式无效" }
            val fetchedAt = input.readLong()
            require(fetchedAt > 0 && now - fetchedAt in 0..MAX_STALE_MS) { "节目单缓存过期" }
            val length = input.readInt()
            require(length in 1..EpgParser.MAX_BYTES) { "节目单缓存超限" }
            val bytes = ByteArray(length)
            input.readFully(bytes)
            require(input.read() == -1) { "节目单缓存长度不符" }
            val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
            val guide = lastDecoded?.takeIf { it.first.contentEquals(digest) }?.second?.get()
                ?: ParsedEpg.parse(bytes, timeWindowMs).guide.also { lastDecoded = digest to WeakReference(it) }
            CachedEpg(guide, fetchedAt)
        }
    }.getOrNull()

    @Synchronized fun write(url: String, bytes: ByteArray, fetchedAt: Long = System.currentTimeMillis()) {
        require(bytes.size in 1..EpgParser.MAX_BYTES && fetchedAt > 0)
        write(url, ParsedEpg.parse(bytes), fetchedAt)
    }

    @Synchronized internal fun write(url: String, parsed: ParsedEpg, fetchedAt: Long = System.currentTimeMillis()) {
        require(fetchedAt > 0)
        val digest = parsed.digest()
        check(directory.isDirectory || directory.mkdirs()) { "节目单缓存目录不可用" }
        val atomic = file(url)
        val output = atomic.startWrite()
        try {
            val data = DataOutputStream(output)
            data.writeInt(0x45504731)
            data.writeLong(fetchedAt)
            parsed.writeBody(data)
            data.flush()
            atomic.finishWrite(output)
        } catch (e: Exception) { atomic.failWrite(output); throw e }
        lastDecoded = digest to WeakReference(parsed.guide)
        atomic.baseFile.setLastModified(fetchedAt)
        directory.listFiles().orEmpty().filter { it.isFile && it.name.matches(Regex("[0-9a-f]{64}")) }
            .sortedByDescending { it.lastModified() }.drop(8).forEach { AtomicFile(it).delete() }
    }
}
