package com.freedesk.tv.youtube

import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream

/** SABR wire fields follow SmartTube's MIT-licensed proto schemas; see assets/youtube-sabr. */
internal class SabrProto {
    private val output = ByteArrayOutputStream()
    private fun raw(value: Long) {
        var rest = value
        while (rest and -128L != 0L) { output.write((rest.toInt() and 127) or 128); rest = rest ushr 7 }
        output.write(rest.toInt())
    }
    fun number(field: Int, value: Long): SabrProto = apply { require(field > 0); raw(field.toLong() shl 3); raw(value) }
    fun bytes(field: Int, value: ByteArray): SabrProto = apply { require(field > 0); raw((field.toLong() shl 3) or 2); raw(value.size.toLong()); output.write(value) }
    fun text(field: Int, value: String) = bytes(field, value.toByteArray(Charsets.UTF_8))
    fun build(): ByteArray = output.toByteArray()

    data class Field(val id: Int, val number: Long = 0, val bytes: ByteArray = byteArrayOf())
    companion object {
        fun read(data: ByteArray): List<Field> {
            if (data.size > 2 * 1024 * 1024) throw IOException("SABR 元数据过大")
            var position = 0
            fun varint(): Long {
                var result = 0L
                for (shift in 0..63 step 7) {
                    if (position >= data.size) throw EOFException("SABR 元数据不完整")
                    val next = data[position++].toInt() and 255
                    if (shift == 63 && next > 1) throw IOException("SABR 整数溢出")
                    result = result or ((next and 127).toLong() shl shift)
                    if (next and 128 == 0) return result
                }
                throw IOException("SABR 整数过长")
            }
            val fields = mutableListOf<Field>()
            while (position < data.size) {
                if (fields.size >= 4096) throw IOException("SABR 字段过多")
                val key = varint(); val id = (key ushr 3).toInt()
                if (id <= 0) throw IOException("SABR 字段无效")
                when ((key and 7).toInt()) {
                    0 -> fields += Field(id, varint())
                    1, 5 -> {
                        val size = if (key and 7 == 1L) 8 else 4
                        if (data.size - position < size) throw EOFException("SABR 固定字段不完整")
                        position += size
                    }
                    2 -> {
                        val length = varint()
                        if (length < 0 || length > data.size - position) throw EOFException("SABR 字段长度无效")
                        fields += Field(id, bytes = data.copyOfRange(position, position + length.toInt()))
                        position += length.toInt()
                    }
                    else -> throw IOException("SABR 字段编码不支持")
                }
            }
            return fields
        }
    }
}

internal fun List<SabrProto.Field>.number(id: Int, fallback: Long = 0) = firstOrNull { it.id == id }?.number ?: fallback
internal fun List<SabrProto.Field>.bytes(id: Int) = firstOrNull { it.id == id }?.bytes ?: byteArrayOf()
internal fun List<SabrProto.Field>.text(id: Int) = bytes(id).toString(Charsets.UTF_8)

internal object SabrUmp {
    /** UMP is a leading-bits length encoding, NOT protobuf LEB128. */
    fun integer(input: InputStream): Long? {
        val first = input.read()
        if (first < 0) return null
        val size = when { first < 128 -> 1; first < 192 -> 2; first < 224 -> 3; first < 240 -> 4; else -> 5 }
        var shift = if (size == 5) 0 else 8 - size
        var value = if (size == 5) 0L else (first and ((1 shl shift) - 1)).toLong()
        repeat(size - 1) {
            val next = input.read(); if (next < 0) throw EOFException("SABR UMP 整数不完整")
            value = value or (next.toLong() shl shift); shift += 8
        }
        return value
    }
    fun parts(input: InputStream, consume: (Int, ByteArray) -> Unit) {
        var total = 0L; var count = 0
        while (true) {
            val type = integer(input) ?: return
            val size = integer(input) ?: throw EOFException("SABR UMP 长度缺失")
            total += size
            if (++count > 8192 || type > 1000 || size > 16 * 1024 * 1024 || total > 128 * 1024 * 1024) throw IOException("SABR 响应超过处理上限")
            val data = ByteArray(size.toInt()); var offset = 0
            while (offset < data.size) {
                val read = input.read(data, offset, data.size - offset)
                if (read < 0) throw EOFException("SABR UMP 数据不完整")
                offset += read
            }
            consume(type.toInt(), data)
        }
    }
}

internal data class SabrFormat(val itag: Int, val lastModified: Long, val xtags: String, val contentLength: Long,
    val durationMs: Long, val mime: String, val height: Int, val width: Int, val fps: Int, val codecs: String, val hdr: String = "",
    val audioId: String = "", val audioLabel: String = "", val audioLanguage: String = "") {
    val key: String get() = if (height > 0 || (audioId.isBlank() && xtags.isBlank())) itag.toString() else "$itag-" +
        java.security.MessageDigest.getInstance("SHA-256").digest("$audioId|$xtags".toByteArray()).take(8).joinToString("") { "%02x".format(it) }
    fun identity() = SabrProto().number(1, itag.toLong()).number(2, lastModified).apply { if (xtags.isNotBlank()) text(3, xtags) }.build()
}

internal fun sabrRequest(version: String, config: ByteArray, format: SabrFormat, timeMs: Long = 0,
    ranges: List<ByteArray> = emptyList(), selected: Boolean = false, cookie: ByteArray = byteArrayOf(),
    contexts: Map<Int, ByteArray> = emptyMap(), paired: SabrFormat? = null, poToken: ByteArray = byteArrayOf()): ByteArray {
    val state = SabrProto().number(28, timeMs).number(40, if (format.height > 0) 2 else 1)
        .number(22, 0).number(46, 0).apply { if (format.height > 0) number(16, format.height.toLong()).number(21, format.height.toLong()) }
    val client = SabrProto().number(16, 7).text(17, version).text(1, "zh-CN").text(2, "US").build()
    val streamer = SabrProto().bytes(1, client).apply {
        if (poToken.isNotEmpty()) bytes(2, poToken)
        if (cookie.isNotEmpty()) bytes(3, cookie)
        contexts.forEach { (type, value) -> bytes(5, SabrProto().number(1, type.toLong()).bytes(2, value).build()) }
    }.build()
    return SabrProto().bytes(1, state.build()).bytes(5, config).bytes(if (format.height > 0) 17 else 16, format.identity())
        .bytes(19, streamer).apply {
            if (selected) bytes(2, format.identity())
            if (paired != null) {
                bytes(if (paired.height > 0) 17 else 16, paired.identity())
                bytes(2, paired.identity())
                bytes(3, SabrProto().bytes(1, paired.identity()).number(2, 0).number(3, Int.MAX_VALUE.toLong())
                    .number(4, Int.MAX_VALUE.toLong()).number(5, Int.MAX_VALUE.toLong()).build())
            }
            if (timeMs > 0) number(4, timeMs)
            ranges.forEach { bytes(3, it) }
        }.build()
}
