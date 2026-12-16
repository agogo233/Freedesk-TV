package com.freedesk.tv

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.util.concurrent.ConcurrentHashMap

/**
 * 直播源两级 SWR 缓存（内存 + 磁盘）与编码自适应解码器：
 * - 内存命中 <1ms、磁盘命中 <30ms，供直播页、全屏频道抽屉与全屏节目单共享，彻底消除重复下载整份 M3U；
 * - 默认 TTL 20 分钟；用户主动点击「重新抓取频道」时绕过缓存并覆盖写入最新快照；
 * - 兼容国内老旧 GBK / GB18030 TXT 直播源自动解码。
 */
internal object LiveCatalogCache {
    internal const val TTL_MS = 20L * 60L * 1000L
    private const val DIR_NAME = "live-catalog-cache"
    private const val MAX_DISK_FILES = 16

    internal data class Entry(
        val key: String,
        val digest: String,
        val savedAtMs: Long,
        val page: CatalogPage,
    )

    private val memory = ConcurrentHashMap<String, Entry>()

    private fun cacheKey(source: Source): String = stableId("live-cache", source.id, source.url)

    /** 仅从内存瞬间读取（供全屏节目单/频道面板零 IO 复用，避免二次拉取整份 M3U）。 */
    fun peek(source: Source): CatalogPage? {
        val hit = memory[cacheKey(source)] ?: return null
        if (hit.digest != source.configDigest) return null
        return hit.page
    }

    /** 读取新鲜缓存（内存优先，其次磁盘）。 */
    fun read(context: Context?, source: Source, nowMs: Long = System.currentTimeMillis()): CatalogPage? {
        val key = cacheKey(source)
        val mem = memory[key]
        if (mem != null && mem.digest == source.configDigest && nowMs - mem.savedAtMs in 0..TTL_MS) {
            return mem.page
        }
        val ctx = context ?: return null
        val file = File(File(ctx.cacheDir, DIR_NAME), "$key.json")
        if (!file.isFile) return null
        return runCatching {
            val root = JSONObject(file.readText(Charsets.UTF_8))
            val savedAt = root.optLong("savedAt", 0L)
            val digest = root.optString("digest")
            if (digest != source.configDigest || nowMs - savedAt !in 0..TTL_MS) return null
            val epgUrl = root.optString("epgUrl")
            val rawMedia = root.optJSONArray("media") ?: JSONArray()
            val media = ArrayList<Media>(rawMedia.length())
            for (i in 0 until rawMedia.length()) {
                val obj = rawMedia.optJSONObject(i) ?: continue
                media += Media.from(obj)
            }
            if (media.isEmpty()) return null
            val page = CatalogPage(emptyList(), media, 1, 1, epgUrl)
            memory[key] = Entry(key, digest, savedAt, page)
            page
        }.getOrNull()
    }

    /** 写入内存与磁盘缓存。 */
    fun write(context: Context?, source: Source, page: CatalogPage, nowMs: Long = System.currentTimeMillis()) {
        if (page.media.isEmpty()) return
        val key = cacheKey(source)
        memory[key] = Entry(key, source.configDigest, nowMs, page)
        val ctx = context ?: return
        runCatching {
            val dir = File(ctx.cacheDir, DIR_NAME).apply { mkdirs() }
            val arr = JSONArray()
            page.media.forEach { arr.put(it.json()) }
            val root = JSONObject()
                .put("savedAt", nowMs)
                .put("digest", source.configDigest)
                .put("epgUrl", page.epgUrl)
                .put("media", arr)
            val tmp = File(dir, "$key.tmp")
            val dst = File(dir, "$key.json")
            tmp.writeText(root.toString(), Charsets.UTF_8)
            if (!tmp.renameTo(dst)) {
                dst.writeText(root.toString(), Charsets.UTF_8)
                tmp.delete()
            }
            val files = dir.listFiles { f -> f.isFile && f.name.endsWith(".json") }
            if (files != null && files.size > MAX_DISK_FILES) {
                files.sortedBy { it.lastModified() }.take(files.size - MAX_DISK_FILES).forEach { it.delete() }
            }
        }
    }

    fun invalidate(context: Context?, source: Source) {
        val key = cacheKey(source)
        memory.remove(key)
        context?.let { runCatching { File(File(it.cacheDir, DIR_NAME), "$key.json").delete() } }
    }

    /** 自动识别 UTF-8 / GB18030 / GBK 编码，兼容国内传统 TXT 直播列表。 */
    fun decodeLivePlaylistBytes(bytes: ByteArray): String {
        if (bytes.isEmpty()) return ""
        if (bytes.size >= 3 && bytes[0] == 0xEF.toByte() && bytes[1] == 0xBB.toByte() && bytes[2] == 0xBF.toByte()) {
            return String(bytes, 3, bytes.size - 3, Charsets.UTF_8)
        }
        val strictUtf8 = runCatching {
            Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes))
                .toString()
        }.getOrNull()
        if (strictUtf8 != null) return strictUtf8
        val gb = runCatching { Charset.forName("GB18030") }.getOrElse {
            runCatching { Charset.forName("GBK") }.getOrDefault(Charsets.UTF_8)
        }
        return String(bytes, gb)
    }
}
