package com.freedesk.tv.youtube

import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import java.io.File

private const val MAX_EDID_HEX_BYTES = 8192
private val HDMI_VP9_HDR10_CODECS = Regex("vp09\\.02\\.(?:10|11|20|21|30|31|40|41|50|51|52|60|61|62)\\.(?:10|12)(?:\\.0[01]\\.09\\.16\\.09\\.0[01])?")

private const val COMPAT_VP9_PROFILE_2_HDR = 0x1000
private const val COMPAT_KEY_COLOR_STANDARD = "color-standard"
private const val COMPAT_COLOR_STANDARD_BT2020 = 6
private const val COMPAT_KEY_COLOR_TRANSFER = "color-transfer"
private const val COMPAT_COLOR_TRANSFER_ST2084 = 6
private const val COMPAT_KEY_COLOR_RANGE = "color-range"
private const val COMPAT_COLOR_RANGE_FULL = 1
private const val COMPAT_COLOR_RANGE_LIMITED = 2

/** The initial fallback supports VP9 HDR10 only; short forms rely on the source's separate HDR label. */
internal fun youtubeHdmiHdrCodecSpec(codecs: String, hdr: String): Pair<String, Int>? {
    if (hdr != "HDR10" || codecs.length > 80) return null
    if (codecs != "vp9.2" && codecs != "vp09" && !HDMI_VP9_HDR10_CODECS.matches(codecs)) return null
    return "video/x-vnd.on2.vp9" to COMPAT_VP9_PROFILE_2_HDR
}

/** Names must also match the original Media3 format check; a different eligible codec grants nothing. */
internal fun youtubeHdmiHdrDecoderNames(option: TvStreamOption): Set<String> {
    if (android.os.Build.VERSION.SDK_INT < 24) return emptySet()
    val spec = youtubeHdmiHdrCodecSpec(option.codecs, option.hdr) ?: return emptySet()
    if (option.width <= 0 || option.height <= 0 || option.fps <= 0) return emptySet()
    return try {
        val fullRange = option.codecs.split('.').let { it.size == 9 && it[8] == "01" }
        val format = MediaFormat.createVideoFormat(spec.first, option.width, option.height).apply {
            setInteger(MediaFormat.KEY_PROFILE, spec.second)
            setInteger(MediaFormat.KEY_FRAME_RATE, option.fps)
            setInteger(COMPAT_KEY_COLOR_STANDARD, COMPAT_COLOR_STANDARD_BT2020)
            setInteger(COMPAT_KEY_COLOR_TRANSFER, COMPAT_COLOR_TRANSFER_ST2084)
            setInteger(COMPAT_KEY_COLOR_RANGE, if (fullRange) COMPAT_COLOR_RANGE_FULL else COMPAT_COLOR_RANGE_LIMITED)
        }
        MediaCodecList(MediaCodecList.ALL_CODECS).codecInfos.asSequence()
            .filter { !it.isEncoder && spec.first in it.supportedTypes }
            .mapNotNull { codec ->
                try {
                    val capabilities = codec.getCapabilitiesForType(spec.first)
                    codec.name.takeIf { capabilities.profileLevels.any { it.profile == spec.second } && capabilities.isFormatSupported(format) }
                } catch (_: Exception) { null }
            }.toSet()
    } catch (_: Exception) { emptySet() }
}

/** Android Display.HdrCapabilities types: HDR10=2, HLG=3. Unknown or malformed EDIDs grant nothing. */
internal fun parseYouTubeHdmiHdrTypes(edidHex: String): Set<Int> {
    if (edidHex.length !in 256..MAX_EDID_HEX_BYTES) return emptySet()
    val hex = StringBuilder(edidHex.length)
    for (char in edidHex) when (char) {
        in '0'..'9', in 'a'..'f', in 'A'..'F' -> hex.append(char)
        ' ', '\t', '\r', '\n' -> Unit
        else -> return emptySet()
    }
    if (hex.length < 256 || hex.length % 256 != 0) return emptySet()
    val bytes = IntArray(hex.length / 2) { index -> hex[index * 2].digitToInt(16) * 16 + hex[index * 2 + 1].digitToInt(16) }
    val header = intArrayOf(0, 255, 255, 255, 255, 255, 255, 0)
    if (header.indices.any { bytes[it] != header[it] }) return emptySet()
    val blocks = bytes[126] + 1
    if (blocks > 32 || bytes.size != blocks * 128) return emptySet()
    for (block in 0 until blocks) {
        var sum = 0
        for (index in block * 128 until (block + 1) * 128) sum += bytes[index]
        if (sum and 255 != 0) return emptySet()
    }
    var hdrEotf: Int? = null
    var staticMetadataType1 = false
    for (block in 1 until blocks) {
        val start = block * 128
        if (bytes[start] != 2) continue
        // Only CTA revision 3+ has the data-block layout understood here.
        if (bytes[start + 1] < 3) return emptySet()
        val end = bytes[start + 2]
        if (end == 0) {
            if ((start + 4 until start + 127).any { bytes[it] != 0 }) return emptySet()
            continue
        }
        if (end !in 4..127) return emptySet()
        var offset = 4
        while (offset < end) {
            val tagLength = bytes[start + offset]
            if (tagLength == 0) {
                if ((start + offset until start + end).any { bytes[it] != 0 }) return emptySet()
                break
            }
            val tag = tagLength shr 5
            val length = tagLength and 31
            val payload = offset + 1
            if (length == 0 || payload + length > end) return emptySet()
            if (tag == 7 && bytes[start + payload] == 6) {
                if (length < 3 || hdrEotf != null) return emptySet()
                val eotf = bytes[start + payload + 1]
                val descriptors = bytes[start + payload + 2]
                // Unknown EOTF/descriptor bits and repeated HDR blocks are outside this fallback's policy.
                if (eotf and 0xf0 != 0 || descriptors and 0xfe != 0) return emptySet()
                hdrEotf = eotf
                staticMetadataType1 = descriptors and 1 != 0
            }
            offset = payload + length
        }
    }
    val eotf = hdrEotf ?: return emptySet()
    return buildSet {
        if (eotf and 4 != 0 && staticMetadataType1) add(2)
        if (eotf and 8 != 0) add(3)
    }
}

/** Fresh fixed-node read on every call; no EDID, serial number or result survives an HDMI change. */
internal fun readYouTubeHdmiHdrTypes(): Set<Int> = try {
    File("/sys/class/amhdmitx/amhdmitx0/rawedid").inputStream().use { input ->
        val bytes = ByteArray(MAX_EDID_HEX_BYTES + 1)
        var size = 0
        while (size < bytes.size) {
            val count = input.read(bytes, size, bytes.size - size)
            if (count < 0) break
            if (count == 0) return@use emptySet()
            size += count
        }
        if (size > MAX_EDID_HEX_BYTES || (0 until size).any { bytes[it].toInt() and 255 > 127 }) emptySet()
        else parseYouTubeHdmiHdrTypes(String(bytes, 0, size, Charsets.US_ASCII))
    }
} catch (_: Exception) { emptySet() }
