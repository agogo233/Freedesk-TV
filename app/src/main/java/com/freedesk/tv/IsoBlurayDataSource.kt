package com.freedesk.tv

import android.net.Uri
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import java.io.EOFException
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ConcurrentHashMap

/** 蓝光 ISO 内单个物理区间：[offset, offset + length)。 */
internal data class IsoExtent(val offset: Long, val length: Long)

/** 解析出的蓝光主正片虚拟文件描述。 */
internal data class IsoMainFeature(
    val path: String,
    val rawSize: Long,
    val extents: List<IsoExtent>,
    val stripM2tsHeader: Boolean,
) {
    /** 对外呈现的连续流长度：若剥离蓝光 192B 包头，则为 (rawSize / 192) * 188。 */
    val virtualLength: Long
        get() = if (stripM2tsHeader) (rawSize / 192L) * 188L else rawSize
}

/** 抽象随机读接口，便于在纯 JVM 单元测试与 HTTP Range / 本地文件之间复用。 */
internal fun interface IsoRandomAccessReader {
    @Throws(IOException::class)
    fun readAt(offset: Long, length: Int): ByteArray
}

internal object IsoBlurayHint {
    private val isoPattern = Regex("\\.iso(?:\\b|[\\s\\]】)?&#]|$)", RegexOption.IGNORE_CASE)

    fun looksLikeIso(vararg candidates: String): Boolean = candidates.any { raw ->
        val text = raw.trim()
        if (text.isEmpty()) return@any false
        val noQuery = text.substringBefore('?').substringBefore('#')
        noQuery.endsWith(".iso", ignoreCase = true) ||
            text.contains(".iso", ignoreCase = true) && isoPattern.containsMatchIn(text)
    }
}

/**
 * 纯 Kotlin 蓝光原盘 ISO（UDF 1.02–2.60 含 UDF 2.50 Metadata Partition + ISO-9660 兜底）主正片定位器。
 * 仅通过少量随机小块读取定位 `/BDMV/STREAM/` 中体积最大的主正片 `.m2ts` 物理区间，
 * 并自动探测 192 字节蓝光 M2TS 包格式以便透明转为 Media3 原生可硬件解码的 188 字节 MPEG-TS 流。
 */
internal object IsoBlurayParser {
    private const val SECTOR_SIZE = 2048L
    private const val MAX_DIR_BYTES = 2 * 1024 * 1024
    private val VIDEO_EXTENSIONS = setOf(".m2ts", ".mts", ".mkv", ".mp4", ".ts", ".vob", ".mpg", ".mpeg")

    @Throws(IOException::class)
    fun parseMainFeature(reader: IsoRandomAccessReader, totalIsoSize: Long = -1L): IsoMainFeature? {
        val candidate = runCatching { parseUdf(reader, totalIsoSize) }.getOrNull()
            ?: runCatching { parseIso9660(reader) }.getOrNull()
            ?: return null
        if (candidate.extents.isEmpty() || candidate.rawSize <= 0L) return null
        val stripM2ts = detect192ByteM2ts(reader, candidate)
        return candidate.copy(stripM2tsHeader = stripM2ts)
    }

    /** 探测前 1920 字节是否符合蓝光 192 字节 M2TS 同步特征（偏移 4, 196, 388, 580 处均为 0x47）。 */
    internal fun detect192ByteM2ts(reader: IsoRandomAccessReader, feature: IsoMainFeature): Boolean {
        if (feature.rawSize < 192L * 5L) return false
        val sample = readVirtualRaw(reader, feature.extents, 0L, 192 * 6)
        if (sample.size < 192 * 5) return false
        var hits192 = 0
        for (i in 0 until 5) {
            if (sample[i * 192 + 4] == 0x47.toByte()) hits192++
        }
        if (hits192 == 5) {
            // 排除巧合的 188B 标准 TS（偏移 0, 188, 376, 564 均为 0x47）。
            var hits188 = 0
            for (i in 0 until 5) {
                if (sample[i * 188] == 0x47.toByte()) hits188++
            }
            return hits188 < 5
        }
        return false
    }

    private fun readVirtualRaw(reader: IsoRandomAccessReader, extents: List<IsoExtent>, offset: Long, length: Int): ByteArray {
        val out = ByteArray(length)
        var written = 0
        var cur = offset
        for (ext in extents) {
            if (written >= length) break
            if (cur >= ext.length) {
                cur -= ext.length
                continue
            }
            val take = minOf((length - written).toLong(), ext.length - cur).toInt()
            val chunk = reader.readAt(ext.offset + cur, take)
            if (chunk.isEmpty()) break
            val copyLen = minOf(chunk.size, take)
            System.arraycopy(chunk, 0, out, written, copyLen)
            written += copyLen
            cur = 0L
            if (chunk.size < take) break
        }
        return if (written == length) out else out.copyOf(written)
    }

    // ==================== UDF (ECMA-167 / UDF 1.02 ~ 2.60) ====================

    private data class UdfPartition(val number: Int, val startSector: Long, val lengthSectors: Long)
    private data class UdfLongAd(val length: Long, val type: Int, val block: Long, val partRef: Int)
    private data class UdfFileEntry(
        val fileType: Int,
        val infoLength: Long,
        val adType: Int,
        val inlineData: ByteArray?,
        val extents: List<UdfLongAd>,
    )

    private sealed interface UdfPartMap {
        data class Physical(val partNumber: Int) : UdfPartMap
        data class Metadata(val partNumber: Int, val metaFileBlock: Long, val mirrorFileBlock: Long) : UdfPartMap
    }

    private fun parseUdf(reader: IsoRandomAccessReader, totalIsoSize: Long): IsoMainFeature? {
        val avdpSector = locateAvdp(reader, totalIsoSize) ?: return null
        val avdp = reader.readAt(avdpSector * SECTOR_SIZE, 512)
        if (avdp.size < 24 || u16(avdp, 0) != 2) return null
        val mvdsLen = u32(avdp, 16).coerceIn(SECTOR_SIZE, 256 * 1024L).toInt()
        val mvdsLoc = u32(avdp, 20)
        val mvdsBytes = reader.readAt(mvdsLoc * SECTOR_SIZE, mvdsLen)

        val partitions = linkedMapOf<Int, UdfPartition>()
        var blockSize = SECTOR_SIZE
        var fsdAd: UdfLongAd? = null
        val partMaps = mutableListOf<UdfPartMap>()

        var pos = 0
        while (pos + 512 <= mvdsBytes.size) {
            val tag = u16(mvdsBytes, pos)
            if (tag == 8) break // Terminating Descriptor
            when (tag) {
                5 -> { // Partition Descriptor
                    val partNum = u16(mvdsBytes, pos + 22)
                    val startLoc = u32(mvdsBytes, pos + 188)
                    val partLen = u32(mvdsBytes, pos + 192)
                    partitions[partNum] = UdfPartition(partNum, startLoc, partLen)
                }
                6 -> { // Logical Volume Descriptor
                    val bs = u32(mvdsBytes, pos + 212)
                    if (bs in 512L..65536L) blockSize = bs
                    fsdAd = parseLongAd(mvdsBytes, pos + 248)
                    val mapTableLen = u32(mvdsBytes, pos + 264).toInt()
                    val numMaps = u32(mvdsBytes, pos + 268).toInt().coerceIn(0, 16)
                    var mp = pos + 440
                    val mapEnd = minOf(mvdsBytes.size, pos + 440 + mapTableLen)
                    partMaps.clear()
                    repeat(numMaps) {
                        if (mp + 2 > mapEnd) return@repeat
                        val mapType = mvdsBytes[mp].toInt() and 0xFF
                        val mapLen = mvdsBytes[mp + 1].toInt() and 0xFF
                        if (mapLen <= 0 || mp + mapLen > mapEnd) return@repeat
                        if (mapType == 1 && mapLen >= 6) {
                            partMaps += UdfPartMap.Physical(u16(mvdsBytes, mp + 4))
                        } else if (mapType == 2 && mapLen >= 48) {
                            val idText = String(mvdsBytes, mp + 4, 24, Charsets.ISO_8859_1)
                            val pNum = u16(mvdsBytes, mp + 38)
                            if (idText.contains("Metadata", ignoreCase = true)) {
                                partMaps += UdfPartMap.Metadata(pNum, u32(mvdsBytes, mp + 40), u32(mvdsBytes, mp + 44))
                            } else {
                                partMaps += UdfPartMap.Physical(pNum)
                            }
                        }
                        mp += mapLen
                    }
                }
            }
            pos += SECTOR_SIZE.toInt()
        }
        val fsdTarget = fsdAd ?: return null
        if (partitions.isEmpty()) return null
        if (partMaps.isEmpty()) {
            val firstNum = partitions.keys.first()
            partMaps += UdfPartMap.Physical(firstNum)
        }

        // 解析 Metadata Partition 映射表（UDF 2.50 蓝光原盘标准结构）
        val metadataExtentsByRef = hashMapOf<Int, List<IsoExtent>>()
        fun physicalOffset(partNumber: Int, block: Long): Long {
            val part = partitions[partNumber] ?: partitions.values.first()
            return part.startSector * SECTOR_SIZE + block * blockSize
        }

        partMaps.forEachIndexed { refIdx, pm ->
            if (pm is UdfPartMap.Metadata) {
                val metaFe = runCatching {
                    val bytes = reader.readAt(physicalOffset(pm.partNumber, pm.metaFileBlock), blockSize.toInt())
                    parseFileEntry(bytes, refIdx, reader) { extAd ->
                        val off = physicalOffset(pm.partNumber, extAd.block)
                        reader.readAt(off, extAd.length.coerceAtMost(65536L).toInt())
                    }
                }.getOrNull() ?: runCatching {
                    val bytes = reader.readAt(physicalOffset(pm.partNumber, pm.mirrorFileBlock), blockSize.toInt())
                    parseFileEntry(bytes, refIdx, reader) { extAd ->
                        val off = physicalOffset(pm.partNumber, extAd.block)
                        reader.readAt(off, extAd.length.coerceAtMost(65536L).toInt())
                    }
                }.getOrNull()
                if (metaFe != null) {
                    metadataExtentsByRef[refIdx] = metaFe.extents.filter { it.type == 0 && it.length > 0 }.map { ad ->
                        IsoExtent(physicalOffset(pm.partNumber, ad.block), ad.length)
                    }
                }
            }
        }

        fun resolveExtentToPhysical(partRef: Int, logicalBlock: Long, byteLength: Long): List<IsoExtent> {
            val map = partMaps.getOrNull(partRef) ?: partMaps.first()
            return when (map) {
                is UdfPartMap.Physical -> listOf(IsoExtent(physicalOffset(map.partNumber, logicalBlock), byteLength))
                is UdfPartMap.Metadata -> {
                    val metaExtents = metadataExtentsByRef[partRef] ?: return emptyList()
                    var start = logicalBlock * blockSize
                    var remaining = byteLength
                    val out = mutableListOf<IsoExtent>()
                    for (me in metaExtents) {
                        if (remaining <= 0L) break
                        if (start >= me.length) {
                            start -= me.length
                            continue
                        }
                        val take = minOf(remaining, me.length - start)
                        out += IsoExtent(me.offset + start, take)
                        remaining -= take
                        start = 0L
                    }
                    out
                }
            }
        }

        fun readLogicalBytes(partRef: Int, block: Long, length: Int): ByteArray {
            val exts = resolveExtentToPhysical(partRef, block, length.toLong())
            return readVirtualRaw(reader, exts, 0L, length)
        }

        fun readFe(icb: UdfLongAd): UdfFileEntry? {
            val feBytes = readLogicalBytes(icb.partRef, icb.block, blockSize.toInt())
            return parseFileEntry(feBytes, icb.partRef, reader) { nextAd ->
                readLogicalBytes(nextAd.partRef, nextAd.block, nextAd.length.coerceAtMost(65536L).toInt())
            }
        }

        fun readFileContent(fe: UdfFileEntry, maxBytes: Int): ByteArray {
            if (fe.inlineData != null) return fe.inlineData.copyOf(minOf(fe.inlineData.size, maxBytes))
            val want = minOf(fe.infoLength, maxBytes.toLong()).toInt()
            if (want <= 0) return ByteArray(0)
            val phys = fe.extents.filter { it.type == 0 && it.length > 0L }.flatMap { ad ->
                resolveExtentToPhysical(ad.partRef, ad.block, ad.length)
            }
            return readVirtualRaw(reader, phys, 0L, want)
        }

        fun filePhysicalExtents(fe: UdfFileEntry): List<IsoExtent> {
            var remaining = fe.infoLength
            val merged = mutableListOf<IsoExtent>()
            for (ad in fe.extents) {
                if (remaining <= 0L) break
                if (ad.type != 0 || ad.length <= 0L) continue
                val take = minOf(remaining, ad.length)
                for (pe in resolveExtentToPhysical(ad.partRef, ad.block, take)) {
                    val prev = merged.lastOrNull()
                    if (prev != null && prev.offset + prev.length == pe.offset) {
                        merged[merged.lastIndex] = IsoExtent(prev.offset, prev.length + pe.length)
                    } else {
                        merged += pe
                    }
                }
                remaining -= take
            }
            return merged
        }

        // 读取 FSD (Tag 256)
        val fsdBytes = readLogicalBytes(fsdTarget.partRef, fsdTarget.block, blockSize.toInt())
        if (fsdBytes.size < 416 || u16(fsdBytes, 0) != 256) return null
        val rootIcb = parseLongAd(fsdBytes, 400)

        fun listDir(dirIcb: UdfLongAd): List<Triple<String, Boolean, UdfLongAd>> {
            val fe = readFe(dirIcb) ?: return emptyList()
            if (fe.fileType != 4) return emptyList()
            val dirData = readFileContent(fe, MAX_DIR_BYTES)
            val entries = mutableListOf<Triple<String, Boolean, UdfLongAd>>()
            var off = 0
            while (off + 38 <= dirData.size) {
                val tag = u16(dirData, off)
                if (tag != 257) break
                val chars = dirData[off + 18].toInt() and 0xFF
                val lFi = dirData[off + 19].toInt() and 0xFF
                val childIcb = parseLongAd(dirData, off + 20)
                val lIu = u16(dirData, off + 36)
                val nameStart = off + 38 + lIu
                val recLen = ((38 + lIu + lFi + 3) / 4) * 4
                if (recLen <= 0 || nameStart + lFi > dirData.size) break
                val deleted = (chars and 0x04) != 0
                val parent = (chars and 0x08) != 0
                val isDir = (chars and 0x02) != 0
                if (!deleted && !parent && lFi > 0) {
                    val name = decodeOstaCs0(dirData, nameStart, lFi)
                    if (name.isNotBlank()) entries += Triple(name, isDir, childIcb)
                }
                off += recLen
            }
            return entries
        }

        // 优先查找标准蓝光目录 /BDMV/STREAM
        val rootEntries = listDir(rootIcb)
        val bdmvEntry = rootEntries.firstOrNull { it.second && it.first.equals("BDMV", ignoreCase = true) }
        val streamEntries = bdmvEntry?.let { bdmv ->
            listDir(bdmv.third).firstOrNull { it.second && it.first.equals("STREAM", ignoreCase = true) }
                ?.let { streamDir -> listDir(streamDir.third).map { "/BDMV/STREAM/${it.first}" to it } }
        }.orEmpty()

        val searchPool = if (streamEntries.isNotEmpty()) {
            streamEntries
        } else {
            // 兜底：检查 /VIDEO_TS 或根目录直接视频文件
            val videoTs = rootEntries.firstOrNull { it.second && it.first.equals("VIDEO_TS", ignoreCase = true) }
                ?.let { dir -> listDir(dir.third).map { "/VIDEO_TS/${it.first}" to it } }.orEmpty()
            videoTs + rootEntries.filter { !it.second }.map { "/${it.first}" to it }
        }

        var best: IsoMainFeature? = null
        for ((fullPath, entry) in searchPool) {
            if (entry.second) continue
            val lower = entry.first.lowercase()
            if (VIDEO_EXTENSIONS.none { lower.endsWith(it) }) continue
            val fe = readFe(entry.third) ?: continue
            if (fe.infoLength <= (best?.rawSize ?: 0L)) continue
            val exts = filePhysicalExtents(fe)
            if (exts.isNotEmpty()) {
                best = IsoMainFeature(fullPath, fe.infoLength, exts, stripM2tsHeader = false)
            }
        }
        return best
    }

    private fun locateAvdp(reader: IsoRandomAccessReader, totalIsoSize: Long): Long? {
        val candidates = mutableListOf(256L)
        if (totalIsoSize > SECTOR_SIZE * 300L) {
            val lastSector = (totalIsoSize / SECTOR_SIZE) - 1L
            candidates += lastSector - 256L
            candidates += lastSector
        }
        for (sector in candidates) {
            if (sector < 0L) continue
            val buf = runCatching { reader.readAt(sector * SECTOR_SIZE, 32) }.getOrNull() ?: continue
            if (buf.size >= 24 && u16(buf, 0) == 2) return sector
        }
        return null
    }

    private fun parseFileEntry(
        bytes: ByteArray,
        currentPartRef: Int,
        reader: IsoRandomAccessReader,
        readAllocExtent: (UdfLongAd) -> ByteArray,
    ): UdfFileEntry? {
        if (bytes.size < 176) return null
        val tag = u16(bytes, 0)
        if (tag != 261 && tag != 266) return null
        val fileType = bytes[27].toInt() and 0xFF
        val flags = u16(bytes, 34)
        val adType = flags and 0x07
        val infoLength = u64(bytes, 56)
        val lEa = if (tag == 261) u32(bytes, 168).toInt() else u32(bytes, 208).toInt()
        val lAd = if (tag == 261) u32(bytes, 172).toInt() else u32(bytes, 212).toInt()
        val adStart = (if (tag == 261) 176 else 216) + lEa
        if (adStart < 0 || adStart > bytes.size) return null
        val adEnd = minOf(bytes.size, adStart + lAd)
        if (adType == 3) {
            return UdfFileEntry(fileType, infoLength, adType, bytes.copyOfRange(adStart, adEnd), emptyList())
        }
        val extents = mutableListOf<UdfLongAd>()
        fun collectAds(buf: ByteArray, start: Int, end: Int, depth: Int) {
            if (depth > 8) return
            when (adType) {
                0 -> { // Short AD (8 bytes)
                    var p = start
                    while (p + 8 <= end) {
                        val rawLen = u32(buf, p)
                        val len = rawLen and 0x3FFFFFFFL
                        val extType = ((rawLen ushr 30) and 0x03L).toInt()
                        val loc = u32(buf, p + 4)
                        val ad = UdfLongAd(len, extType, loc, currentPartRef)
                        if (extType == 3 && len > 0) {
                            val nextBytes = runCatching { readAllocExtent(ad) }.getOrNull()
                            if (nextBytes != null && nextBytes.size >= 24 && u16(nextBytes, 0) == 258) {
                                val nextLen = u32(nextBytes, 20).toInt()
                                collectAds(nextBytes, 24, minOf(nextBytes.size, 24 + nextLen), depth + 1)
                            }
                            break
                        } else if (len > 0) {
                            extents += ad
                        }
                        p += 8
                    }
                }
                1 -> { // Long AD (16 bytes)
                    var p = start
                    while (p + 16 <= end) {
                        val ad = parseLongAd(buf, p)
                        if (ad.type == 3 && ad.length > 0) {
                            val nextBytes = runCatching { readAllocExtent(ad) }.getOrNull()
                            if (nextBytes != null && nextBytes.size >= 24 && u16(nextBytes, 0) == 258) {
                                val nextLen = u32(nextBytes, 20).toInt()
                                collectAds(nextBytes, 24, minOf(nextBytes.size, 24 + nextLen), depth + 1)
                            }
                            break
                        } else if (ad.length > 0) {
                            extents += ad
                        }
                        p += 16
                    }
                }
            }
        }
        collectAds(bytes, adStart, adEnd, 0)
        return UdfFileEntry(fileType, infoLength, adType, null, extents)
    }

    private fun parseLongAd(buf: ByteArray, offset: Int): UdfLongAd {
        val rawLen = u32(buf, offset)
        val len = rawLen and 0x3FFFFFFFL
        val extType = ((rawLen ushr 30) and 0x03L).toInt()
        val block = u32(buf, offset + 4)
        val partRef = u16(buf, offset + 8)
        return UdfLongAd(len, extType, block, partRef)
    }

    private fun decodeOstaCs0(buf: ByteArray, offset: Int, length: Int): String {
        if (length <= 1) return ""
        val compId = buf[offset].toInt() and 0xFF
        return when (compId) {
            8 -> String(buf, offset + 1, length - 1, Charsets.ISO_8859_1)
            16 -> String(buf, offset + 1, (length - 1) and 0xFFFE, Charsets.UTF_16BE)
            else -> String(buf, offset, length, Charsets.UTF_8)
        }
    }

    // ==================== ISO-9660 兜底解析 ====================

    private fun parseIso9660(reader: IsoRandomAccessReader): IsoMainFeature? {
        val pvd = reader.readAt(16L * SECTOR_SIZE, SECTOR_SIZE.toInt())
        if (pvd.size < 190 || pvd[0] != 1.toByte()) return null
        val ident = String(pvd, 1, 5, Charsets.US_ASCII)
        if (ident != "CD001") return null
        val rootLba = u32(pvd, 156 + 2)
        val rootSize = u32(pvd, 156 + 10)

        data class IsoEntry(val name: String, val isDir: Boolean, val lba: Long, val size: Long)

        fun readIsoDir(lba: Long, size: Long): List<IsoEntry> {
            val capped = size.coerceAtMost(MAX_DIR_BYTES.toLong()).toInt()
            if (capped <= 0) return emptyList()
            val data = reader.readAt(lba * SECTOR_SIZE, capped)
            val list = mutableListOf<IsoEntry>()
            var p = 0
            while (p < data.size) {
                val recLen = data[p].toInt() and 0xFF
                if (recLen == 0) {
                    val nextSector = ((p / 2048) + 1) * 2048
                    if (nextSector >= data.size) break
                    p = nextSector
                    continue
                }
                if (p + 33 > data.size || p + recLen > data.size) break
                val extLba = u32(data, p + 2)
                val dataLen = u32(data, p + 10)
                val flags = data[p + 25].toInt() and 0xFF
                val nameLen = data[p + 32].toInt() and 0xFF
                if (nameLen > 0 && p + 33 + nameLen <= data.size) {
                    val isSpecial = nameLen == 1 && (data[p + 33] == 0.toByte() || data[p + 33] == 1.toByte())
                    if (!isSpecial) {
                        val rawName = String(data, p + 33, nameLen, Charsets.ISO_8859_1).substringBefore(';')
                        list += IsoEntry(rawName, (flags and 0x02) != 0, extLba, dataLen)
                    }
                }
                p += recLen
            }
            return list
        }

        val root = readIsoDir(rootLba, rootSize)
        val bdmv = root.firstOrNull { it.isDir && it.name.equals("BDMV", ignoreCase = true) }
        val streamFiles = bdmv?.let { b ->
            readIsoDir(b.lba, b.size).firstOrNull { it.isDir && it.name.equals("STREAM", ignoreCase = true) }
                ?.let { s -> readIsoDir(s.lba, s.size).map { "/BDMV/STREAM/${it.name}" to it } }
        }.orEmpty()
        val pool = streamFiles.ifEmpty {
            val vts = root.firstOrNull { it.isDir && it.name.equals("VIDEO_TS", ignoreCase = true) }
                ?.let { d -> readIsoDir(d.lba, d.size).map { "/VIDEO_TS/${it.name}" to it } }.orEmpty()
            vts + root.filter { !it.isDir }.map { "/${it.name}" to it }
        }
        val best = pool.filter { !it.second.isDir && VIDEO_EXTENSIONS.any { ext -> it.second.name.lowercase().endsWith(ext) } }
            .maxByOrNull { it.second.size } ?: return null
        return IsoMainFeature(
            path = best.first,
            rawSize = best.second.size,
            extents = listOf(IsoExtent(best.second.lba * SECTOR_SIZE, best.second.size)),
            stripM2tsHeader = false,
        )
    }

    private fun u16(buf: ByteArray, offset: Int): Int =
        (buf[offset].toInt() and 0xFF) or ((buf[offset + 1].toInt() and 0xFF) shl 8)

    private fun u32(buf: ByteArray, offset: Int): Long =
        (buf[offset].toLong() and 0xFFL) or
            ((buf[offset + 1].toLong() and 0xFFL) shl 8) or
            ((buf[offset + 2].toLong() and 0xFFL) shl 16) or
            ((buf[offset + 3].toLong() and 0xFFL) shl 24)

    private fun u64(buf: ByteArray, offset: Int): Long =
        ByteBuffer.wrap(buf, offset, 8).order(ByteOrder.LITTLE_ENDIAN).long
}

/**
 * 纯 JVM 虚拟流读取器：负责将跨 Extent 的蓝光 `.m2ts`（192B/包）按需透明转为连续 188B 标准 MPEG-TS 字节流，
 * 并精确支持任意字节偏移 Seek。
 */
internal class IsoVirtualStreamMapper(
    private val feature: IsoMainFeature,
    initialVirtualPosition: Long,
    initialVirtualLength: Long,
) {
    private val endVirtualPos: Long = if (initialVirtualLength == C.LENGTH_UNSET.toLong()) {
        feature.virtualLength
    } else {
        minOf(feature.virtualLength, initialVirtualPosition + initialVirtualLength)
    }
    var virtualPosition: Long = initialVirtualPosition.coerceIn(0L, feature.virtualLength)
        private set

    /** 当剥离 192B 蓝光包头时，进入下一个 188B 包前尚需跳过的 0..4 字节头计数。 */
    var pendingHeaderSkip: Int = 0
        private set

    val remainingVirtualBytes: Long get() = (endVirtualPos - virtualPosition).coerceAtLeast(0L)

    fun advanceVirtual(bytes: Long) {
        virtualPosition = (virtualPosition + bytes).coerceAtMost(endVirtualPos)
    }

    /** 将虚拟位置转换为底层 `.m2ts` 原始文件内的字节位置（若开启 192B 剥离，定位至 188B 有效载荷内）。 */
    fun toRawPosition(vPos: Long): Long = if (!feature.stripM2tsHeader) vPos else {
        val packet = vPos / 188L
        val offsetIn188 = vPos % 188L
        packet * 192L + 4L + offsetIn188
    }

    /** 查找原始偏移 `rawPos` 在 `feature.extents` 中对应的物理 `.iso` 偏移与该区间剩余可读字节数。 */
    fun locatePhysicalExtent(rawPos: Long): Pair<Long, Long>? {
        var cur = rawPos
        for (ext in feature.extents) {
            if (cur < ext.length) return (ext.offset + cur) to (ext.length - cur)
            cur -= ext.length
        }
        return null
    }

    /** 消费 rawBuf[rawOffset until rawOffset + rawCount]，剥离 4B 蓝光头并零错位写入 out。 */
    fun copyFromRawStream(
        rawBuf: ByteArray,
        rawOffset: Int,
        rawCount: Int,
        out: ByteArray,
        outOffset: Int,
        maxOut: Int,
    ): Pair<Int, Int> {
        if (!feature.stripM2tsHeader) {
            val take = minOf(rawCount, maxOut, remainingVirtualBytes.coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
            System.arraycopy(rawBuf, rawOffset, out, outOffset, take)
            virtualPosition += take
            return take to take
        }
        var consumed = 0
        var written = 0
        val outLimit = minOf(maxOut, remainingVirtualBytes.coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
        while (written < outLimit && consumed < rawCount) {
            if (pendingHeaderSkip > 0) {
                val skip = minOf(pendingHeaderSkip, rawCount - consumed)
                consumed += skip
                pendingHeaderSkip -= skip
                if (pendingHeaderSkip > 0) break
                continue
            }
            val in188 = (virtualPosition % 188L).toInt()
            val payloadRemain = 188 - in188
            val take = minOf(payloadRemain, outLimit - written, rawCount - consumed)
            System.arraycopy(rawBuf, rawOffset + consumed, out, outOffset + written, take)
            consumed += take
            written += take
            virtualPosition += take
            if ((virtualPosition % 188L) == 0L) {
                pendingHeaderSkip = 4
            }
        }
        return written to consumed
    }
}

/**
 * Media3 透明蓝光 ISO DataSource：
 * 当资源为 `.iso` 蓝光原盘时，通过少量 HTTP Range / 随机读解析 UDF/ISO-9660 主正片 `.m2ts`，
 * 并将后续所有 open/read/seek 透明映射为标准 188B MPEG-TS 流喂给 Media3 硬件解码器。
 */
internal fun checkNotPrematureIsoEof(bytesRead: Int, remainingVirtualBytes: Long) {
    if (bytesRead <= 0 && remainingVirtualBytes > 0L) {
        throw java.io.EOFException("Unexpected EOF during ISO stream read (remaining=$remainingVirtualBytes)")
    }
}

@OptIn(UnstableApi::class)
internal class IsoBlurayDataSource(
    private val upstreamFactory: () -> DataSource,
    private val cacheKey: String,
    private val enabled: Boolean,
) : DataSource {
    private val listeners = mutableListOf<TransferListener>()
    private var delegate: DataSource? = null
    private var activeUri: Uri? = null
    private var baseSpec: DataSpec? = null
    private var feature: IsoMainFeature? = null
    private var mapper: IsoVirtualStreamMapper? = null

    // 当前打开的底层物理区间流状态（128KB 暂存缓冲减少 4K 高码率 192B->188B 剥离循环读次数）
    private var currentRawPos: Long = 0L
    private var currentExtentRemaining: Long = 0L
    private val staging = ByteArray(128 * 1024)
    private var stagingPos = 0
    private var stagingLimit = 0

    override fun addTransferListener(transferListener: TransferListener) {
        listeners += transferListener
        delegate?.addTransferListener(transferListener)
    }

    private fun newUpstream(): DataSource = upstreamFactory().also { ds ->
        listeners.forEach(ds::addTransferListener)
    }

    override fun open(dataSpec: DataSpec): Long {
        close()
        activeUri = dataSpec.uri
        baseSpec = dataSpec
        if (!enabled) {
            val ds = newUpstream().also { delegate = it }
            return ds.open(dataSpec)
        }
        val resolvedFeature = featureCache[cacheKey] ?: run {
            val parsed = resolveIsoFeature(dataSpec)
            if (parsed != null) {
                if (featureCache.size > 16) featureCache.clear()
                featureCache[cacheKey] = parsed
                Log.i("FreedeskIso", "parsed main feature path=${parsed.path} rawMB=${parsed.rawSize / (1024 * 1024)} strip192=${parsed.stripM2tsHeader} extents=${parsed.extents.size}")
            }
            parsed
        }
        if (resolvedFeature == null) {
            Log.w("FreedeskIso", "UDF/ISO9660 main feature not found; falling back to raw upstream")
            val ds = newUpstream().also { delegate = it }
            return ds.open(dataSpec)
        }
        feature = resolvedFeature
        val m = IsoVirtualStreamMapper(resolvedFeature, dataSpec.position, dataSpec.length)
        mapper = m
        stagingPos = 0
        stagingLimit = 0
        currentRawPos = m.toRawPosition(m.virtualPosition)
        currentExtentRemaining = 0L
        if (m.remainingVirtualBytes > 0L) {
            openPhysicalAt(dataSpec, currentRawPos)
        }
        return m.remainingVirtualBytes
    }

    private fun resolveIsoFeature(originSpec: DataSpec): IsoMainFeature? {
        var totalIsoSize = -1L
        val rawReader = IsoRandomAccessReader { offset, length ->
            val ds = newUpstream()
            try {
                val spec = originSpec.buildUpon()
                    .setPosition(offset)
                    .setLength(length.toLong())
                    .build()
                val opened = ds.open(spec)
                if (totalIsoSize < 0L) {
                    val cr = ds.responseHeaders["Content-Range"]?.firstOrNull()
                        ?: ds.responseHeaders["content-range"]?.firstOrNull()
                    cr?.substringAfterLast('/')?.toLongOrNull()?.let { totalIsoSize = it }
                }
                val target = if (opened > 0L) minOf(opened, length.toLong()).toInt() else length
                val buf = ByteArray(target)
                var got = 0
                while (got < target) {
                    val n = ds.read(buf, got, target - got)
                    if (n == C.RESULT_END_OF_INPUT || n <= 0) break
                    got += n
                }
                if (got == target) buf else buf.copyOf(got)
            } finally {
                runCatching { ds.close() }
            }
        }
        // 64KB 对齐块读缓存（上限 16 块 = 1 MiB）：将 UDF 目录树遍历产生的数十次 2KB 随机小读合并为少量连续读。
        val blockSize = 64 * 1024L
        val blockCache = object : LinkedHashMap<Long, ByteArray>(16, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, ByteArray>?): Boolean = size > 16
        }
        val reader = IsoRandomAccessReader { offset, length ->
            if (length <= 0 || length > 32 * 1024) {
                rawReader.readAt(offset, length)
            } else {
                val blockIdx = offset / blockSize
                val blockStart = blockIdx * blockSize
                val inBlock = (offset - blockStart).toInt()
                if (inBlock + length <= blockSize.toInt()) {
                    val block = blockCache[blockIdx] ?: rawReader.readAt(blockStart, blockSize.toInt()).also {
                        if (it.isNotEmpty()) blockCache[blockIdx] = it
                    }
                    if (inBlock >= block.size) ByteArray(0)
                    else block.copyOfRange(inBlock, minOf(block.size, inBlock + length))
                } else {
                    rawReader.readAt(offset, length)
                }
            }
        }
        return IsoBlurayParser.parseMainFeature(reader, totalIsoSize)
    }

    private fun openPhysicalAt(originSpec: DataSpec, rawPos: Long) {
        val m = mapper ?: return
        val located = m.locatePhysicalExtent(rawPos) ?: run {
            currentExtentRemaining = 0L
            return
        }
        val (physOffset, physRemain) = located
        delegate?.let { runCatching { it.close() } }
        val ds = newUpstream().also { delegate = it }
        val spec = originSpec.buildUpon()
            .setPosition(physOffset)
            .setLength(physRemain)
            .build()
        ds.open(spec)
        currentRawPos = rawPos
        currentExtentRemaining = physRemain
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        val f = feature
        val m = mapper
        if (f == null || m == null) {
            return delegate?.read(buffer, offset, length) ?: C.RESULT_END_OF_INPUT
        }
        if (m.remainingVirtualBytes <= 0L) return C.RESULT_END_OF_INPUT

        // 未剥离 192B 包头时，直接从物理区间零拷贝透传。
        if (!f.stripM2tsHeader) {
            if (currentExtentRemaining <= 0L) {
                val origin = baseSpec ?: activeUri?.let(::DataSpec) ?: return C.RESULT_END_OF_INPUT
                openPhysicalAt(origin, m.toRawPosition(m.virtualPosition))
                if (currentExtentRemaining <= 0L) return C.RESULT_END_OF_INPUT
            }
            val want = minOf(length.toLong(), m.remainingVirtualBytes, currentExtentRemaining).toInt()
            val n = delegate?.read(buffer, offset, want) ?: C.RESULT_END_OF_INPUT
            checkNotPrematureIsoEof(n, m.remainingVirtualBytes)
            if (n <= 0) return C.RESULT_END_OF_INPUT
            currentExtentRemaining -= n
            currentRawPos += n
            m.advanceVirtual(n.toLong())
            return n
        }

        // 192B M2TS -> 188B 标准 TS 实时剥离路径（零临时数组分配）
        var totalWritten = 0
        while (totalWritten < length && m.remainingVirtualBytes > 0L) {
            if (stagingPos >= stagingLimit) {
                if (!refillStaging()) {
                    if (totalWritten > 0) return totalWritten
                    checkNotPrematureIsoEof(C.RESULT_END_OF_INPUT, m.remainingVirtualBytes)
                    return C.RESULT_END_OF_INPUT
                }
            }
            val (written, consumed) = m.copyFromRawStream(
                staging,
                stagingPos,
                stagingLimit - stagingPos,
                buffer,
                offset + totalWritten,
                length - totalWritten,
            )
            stagingPos += consumed
            totalWritten += written
            if (written == 0 && consumed == 0) break
        }
        return if (totalWritten > 0) totalWritten else C.RESULT_END_OF_INPUT
    }

    private fun refillStaging(): Boolean {
        stagingPos = 0
        stagingLimit = 0
        val origin = baseSpec ?: activeUri?.let(::DataSpec) ?: return false
        while (stagingLimit < staging.size) {
            if (currentExtentRemaining <= 0L) {
                openPhysicalAt(origin, currentRawPos)
                if (currentExtentRemaining <= 0L) break
            }
            val room = minOf((staging.size - stagingLimit).toLong(), currentExtentRemaining).toInt()
            val n = delegate?.read(staging, stagingLimit, room) ?: C.RESULT_END_OF_INPUT
            if (n == C.RESULT_END_OF_INPUT || n <= 0) break
            stagingLimit += n
            currentRawPos += n
            currentExtentRemaining -= n
            // 读到至少 16 KB 或填满缓冲区即返回给解码器，降低首帧延迟
            if (stagingLimit >= 16 * 1024) break
        }
        return stagingLimit > stagingPos
    }

    override fun getUri(): Uri? = activeUri

    override fun getResponseHeaders(): Map<String, List<String>> =
        if (feature != null) emptyMap() else delegate?.responseHeaders.orEmpty()

    override fun close() {
        delegate?.let { runCatching { it.close() } }
        delegate = null
        mapper = null
        feature = null
        baseSpec = null
        stagingPos = 0
        stagingLimit = 0
        currentExtentRemaining = 0L
    }

    companion object {
        private val featureCache = ConcurrentHashMap<String, IsoMainFeature>()
        fun clearCache() { featureCache.clear() }
    }
}
