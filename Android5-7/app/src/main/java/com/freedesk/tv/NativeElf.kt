package com.freedesk.tv

import java.nio.ByteBuffer
import java.nio.ByteOrder

data class NativeLibraryInfo(val entry: String, val abi: String, val sha256: String, val loadSegments: Int,
                             val aligned16kb: Boolean, val soname: String = "", val needed: List<String> = emptyList())
data class NativeDependencyInfo(val library: String, val abi: String, val needed: String,
                                val packagedEntry: String, val packagedSha256: String)

/** Edges inside this archive only. An unbundled name may be a system or host library. */
internal fun nativeDependencyEdges(libraries: List<NativeLibraryInfo>): List<NativeDependencyInfo> {
    val byName = libraries.groupBy { it.abi to it.soname.ifBlank { it.entry.substringAfterLast('/') } }
    return libraries.flatMap { library -> library.needed.map { name ->
        val matches = byName[library.abi to name].orEmpty()
        require(matches.size <= 1) { "同一 ABI 的原生依赖名称不唯一：$name" }
        NativeDependencyInfo(library.entry, library.abi, name, matches.singleOrNull()?.entry.orEmpty(), matches.singleOrNull()?.sha256.orEmpty())
    } }
}

/** Structural checks only. Never loads the ELF or calls JNI. */
internal object NativeElf {
    data class Layout(val abi: String, val loadSegments: Int, val aligned16kb: Boolean,
                      val soname: String = "", val needed: List<String> = emptyList(),
                      val minimumLoadAlignment: Long = 0) {
        fun supportsPageSize(pageSize: Long): Boolean = pageSize >= 4096 &&
            pageSize and (pageSize - 1) == 0L && minimumLoadAlignment >= pageSize
    }
    private data class Segment(val kind: Long, val fileOffset: Long, val address: Long, val fileSize: Long)
    fun inspect(bytes: ByteArray): Layout {
        require(bytes.size >= 52 && bytes.copyOfRange(0, 4).contentEquals(byteArrayOf(0x7f, 0x45, 0x4c, 0x46))) { "原生库 ELF 头无效" }
        require(bytes[5] == 1.toByte() && bytes[6] == 1.toByte()) { "原生库 ELF 字节序或版本不支持" }
        val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        fun u16(at: Int) = buffer.getShort(at).toInt() and 0xffff
        fun u32(at: Int) = buffer.getInt(at).toLong() and 0xffffffffL
        fun u64(at: Int) = buffer.getLong(at).also { require(it >= 0) { "ELF 数值超限" } }
        val wide = when (bytes[4].toInt()) { 1 -> false; 2 -> true; else -> error("原生库 ELF 位宽不支持") }
        require(bytes.size >= if (wide) 64 else 52) { "原生库 ELF 头被截断" }
        require(u16(16) == 3 && u32(20) == 1L) { "原生库不是有效 ELF 共享库" }
        val abi = when (u16(18)) { 40 -> "armeabi-v7a"; 183 -> "arm64-v8a"; 3 -> "x86"; 62 -> "x86_64"; else -> "unknown:${u16(18)}" }
        if (!abi.startsWith("unknown:")) require(wide == (abi in setOf("arm64-v8a", "x86_64"))) { "原生库 ABI 与 ELF 位宽不一致" }
        val offset = if (wide) u64(32) else u32(28)
        val size = u16(if (wide) 54 else 42)
        val count = u16(if (wide) 56 else 44)
        require(count in 1..1024 && size >= if (wide) 56 else 32) { "ELF 程序头数量或大小无效" }
        require(offset >= (if (wide) 64 else 52) && offset <= bytes.size.toLong() - count.toLong() * size) { "ELF 程序头越界" }
        var loads = 0; var aligned = true; var minimumAlignment = Long.MAX_VALUE
        val segments = mutableListOf<Segment>()
        repeat(count) { index ->
            val at = (offset + index.toLong() * size).toInt()
            val kind = u32(at)
            if (kind == 1L || kind == 2L) {
                val fileOffset = if (wide) u64(at + 8) else u32(at + 4)
                val address = if (wide) u64(at + 16) else u32(at + 8)
                val fileSize = if (wide) u64(at + 32) else u32(at + 16)
                val memorySize = if (wide) u64(at + 40) else u32(at + 20)
                val alignment = if (wide) u64(at + 48) else u32(at + 28)
                require(fileOffset <= bytes.size && fileSize <= bytes.size - fileOffset && memorySize >= fileSize) { "ELF 载入段越界" }
                require(alignment <= 1 || alignment and (alignment - 1) == 0L && address % alignment == fileOffset % alignment) { "ELF 载入段对齐无效" }
                segments += Segment(kind, fileOffset, address, fileSize)
                if (kind == 1L) {
                    loads++
                    minimumAlignment = minOf(minimumAlignment, alignment.coerceAtLeast(1))
                    aligned = aligned && alignment >= 16384 && address % 16384 == fileOffset % 16384
                }
            }
        }
        require(loads > 0) { "原生库没有 ELF 载入段" }
        fun filePosition(address: Long, length: Long): Int {
            val matches = segments.filter { it.kind == 1L && address >= it.address &&
                address - it.address <= it.fileSize && length <= it.fileSize - (address - it.address) }
                .map { it.fileOffset + (address - it.address) }.distinct()
            require(matches.size == 1) { "ELF 动态数据未映射至唯一文件载入段" }
            return matches.single().toInt()
        }
        val dynamic = segments.filter { it.kind == 2L }
        require(dynamic.size <= 1) { "ELF 动态段重复" }
        if (dynamic.isEmpty()) return Layout(abi, loads, aligned, minimumLoadAlignment = minimumAlignment)
        val table = dynamic.single()
        val stride = if (wide) 16 else 8
        require(table.fileSize in stride.toLong()..(4096L * stride) && table.fileSize % stride == 0L) { "ELF 动态表大小无效或超限" }
        require(filePosition(table.address, table.fileSize).toLong() == table.fileOffset) { "ELF 动态表映射不一致" }
        var stringAddress: Long? = null; var stringSize: Long? = null; var sonameOffset: Long? = null
        val neededOffsets = mutableListOf<Long>()
        var terminated = false
        for (index in 0 until (table.fileSize / stride).toInt()) {
            val at = table.fileOffset.toInt() + index * stride
            val tag = if (wide) buffer.getLong(at) else buffer.getInt(at).toLong()
            if (tag == 0L) { terminated = true; break }
            if (tag !in setOf(1L, 5L, 10L, 14L)) continue
            val value = if (wide) u64(at + 8) else u32(at + 4)
            when (tag) {
                1L -> { require(neededOffsets.size < 256) { "ELF 原生依赖数量超限" }; neededOffsets += value }
                5L -> { require(stringAddress == null) { "ELF 字符串表重复" }; stringAddress = value }
                10L -> { require(stringSize == null) { "ELF 字符串表大小重复" }; stringSize = value }
                14L -> { require(sonameOffset == null) { "ELF SONAME 重复" }; sonameOffset = value }
            }
        }
        require(terminated) { "ELF 动态表缺少终止标记" }
        if (neededOffsets.isEmpty() && sonameOffset == null) return Layout(abi, loads, aligned, minimumLoadAlignment = minimumAlignment)
        val length = stringSize ?: error("ELF 依赖缺少字符串表大小")
        require(length in 1..(1024L * 1024)) { "ELF 动态字符串表超限" }
        val start = filePosition(stringAddress ?: error("ELF 依赖缺少字符串表"), length)
        fun name(at: Long): String {
            require(at < length) { "ELF 依赖字符串索引越界" }
            var end = start + at.toInt()
            while (end < start + length && bytes[end] != 0.toByte()) {
                require(end - start - at < 1024 && bytes[end].toInt() in 32..126) { "ELF 依赖名称无效或超限" }
                end++
            }
            require(end < start + length && end > start + at) { "ELF 依赖名称为空或未终止" }
            return bytes.copyOfRange(start + at.toInt(), end).toString(Charsets.US_ASCII)
        }
        return Layout(abi, loads, aligned, sonameOffset?.let(::name).orEmpty(), neededOffsets.map(::name), minimumAlignment)
    }
}
