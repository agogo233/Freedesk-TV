package com.freedesk.tv.youtube

import org.junit.Assert.*
import org.junit.Test

class YouTubeHdmiHdrTest {
    @Test fun verifiedVp9AliasesAndCompleteHdr10DescriptionsRequireTheHdrProfile() {
        val expected = "video/x-vnd.on2.vp9" to 4096
        val template = TvDefaultFormat(height = 2160, fps = 60, hdr = "HDR10", codec = "vp09").option()
        assertEquals(expected, youtubeHdmiHdrCodecSpec(template.codecs, template.hdr))
        for (codec in listOf("vp9.2", "vp09.02.51.10", "vp09.02.52.12", "vp09.02.51.10.01.09.16.09.00", "vp09.02.51.10.00.09.16.09.00", "vp09.02.51.10.01.09.16.09.01"))
            assertEquals(expected, youtubeHdmiHdrCodecSpec(codec, "HDR10"))
    }

    @Test fun incorrectProfilesMissingHdrAndContradictoryOrUnsupportedDescriptionsGrantNothing() {
        for (codec in listOf("", "vp9", "vp9.0", "vp9.3", "vp09.00.51.08", "vp09.02", "vp09.2.51.10", "vp09.02.99.10", "vp09.02.51.08",
            "vp09.02.51.10.01", "vp09.02.51.10.01.09.18.09.00", "vp09.02.51.10.01.01.16.09.00", "vp09.02.51.10.03.09.16.09.00",
            "vp09.02.00.10", "av01.0.13M.10", "hvc1.2.4.L153.B0", "avc1.640033", "vp9.2\n"))
            assertNull(youtubeHdmiHdrCodecSpec(codec, "HDR10"))
        for (hdr in listOf("", "SDR", "HLG", "DOLBY_VISION", "hdr10")) for (codec in listOf("vp9.2", "vp09", "vp09.02.51.10"))
            assertNull(youtubeHdmiHdrCodecSpec(codec, hdr))
    }

    @Test fun validStaticMetadataGrantsOnlyDeclaredPqAndHlgAcrossOptionalLuminanceFields() {
        for ((eotf, expected) in listOf(4 to setOf(2), 8 to setOf(3), 12 to setOf(2, 3), 3 to emptySet())) {
            for (optional in 0..3) {
                val payload = listOf(6, eotf, 1) + List(optional) { 80 + it }
                val text = hex(edid(cta(listOf(0xe0 + payload.size) + payload)))
                assertEquals(expected, parseYouTubeHdmiHdrTypes(text))
                assertEquals(expected, parseYouTubeHdmiHdrTypes(text.uppercase().chunked(64).joinToString(" \r\n\t")))
            }
        }
    }

    @Test fun absentHdrAndEmptyCtaDoNotInventDisplayCapabilities() {
        assertTrue(parseYouTubeHdmiHdrTypes(hex(edid())).isEmpty())
        assertTrue(parseYouTubeHdmiHdrTypes(hex(edid(cta(emptyList())))).isEmpty())
        val noData = cta(emptyList()).apply { this[2] = 0; checksum(this) }
        assertTrue(parseYouTubeHdmiHdrTypes(hex(edid(noData))).isEmpty())
        val otherExtension = cta(listOf(0xe3, 6, 12, 1)).apply { this[0] = 0x70; checksum(this) }
        assertTrue(parseYouTubeHdmiHdrTypes(hex(edid(otherExtension))).isEmpty())
        assertTrue(parseYouTubeHdmiHdrTypes(hex(edid(cta(listOf(0xe3, 6, 4, 0))))).isEmpty())
        assertEquals(setOf(3), parseYouTubeHdmiHdrTypes(hex(edid(cta(listOf(0xe3, 6, 12, 0))))))
    }

    @Test fun everyDeclaredBlockHeaderLengthAndChecksumMustValidateBeforeGrantingHdr() {
        val valid = edid(cta(listOf(0xe3, 6, 12, 1)))
        assertEquals(setOf(2, 3), parseYouTubeHdmiHdrTypes(hex(valid)))
        val maximum = hex(edid(*(listOf(cta(listOf(0xe3, 6, 12, 1))) + List(30) { cta(emptyList()) }).toTypedArray()))
        assertEquals(8192, maximum.length)
        assertEquals(setOf(2, 3), parseYouTubeHdmiHdrTypes(maximum))
        assertTrue(parseYouTubeHdmiHdrTypes(maximum + '\n').isEmpty())
        val badHeader = valid.copyOf().apply { this[0] = 1; checksum(this, 0) }
        val badBaseChecksum = valid.copyOf().apply { this[127] = (this[127].toInt() xor 1).toByte() }
        val badExtensionChecksum = valid.copyOf().apply { this[255] = (this[255].toInt() xor 1).toByte() }
        val undeclaredExtension = valid.copyOf().apply { this[126] = 0; checksum(this, 0) }
        val missingExtension = valid.copyOf().apply { this[126] = 2; checksum(this, 0) }
        val excessiveCount = valid.copyOf().apply { this[126] = 32; checksum(this, 0) }
        val laterCorrupt = edid(cta(listOf(0xe3, 6, 12, 1)), cta(emptyList())).apply { this[lastIndex] = (this[lastIndex].toInt() xor 1).toByte() }
        for (bytes in listOf(badHeader, badBaseChecksum, badExtensionChecksum, undeclaredExtension, missingExtension, excessiveCount, laterCorrupt, valid.dropLast(1).toByteArray()))
            assertTrue(parseYouTubeHdmiHdrTypes(hex(bytes)).isEmpty())
        for (text in listOf(hex(valid) + "00", hex(valid) + "x", hex(valid) + '\u0000', hex(valid) + '\uff10', "0".repeat(8193)))
            assertTrue(parseYouTubeHdmiHdrTypes(text).isEmpty())
    }

    @Test fun ctaOverrunsHiddenDataUnsupportedBitsAndConflictingHdrBlocksFailClosed() {
        val hdr = listOf(0xe3, 6, 12, 1)
        for (end in listOf(0, 1, 2, 3, 7, 128)) {
            val invalid = cta(hdr).apply { this[2] = end.toByte(); checksum(this) }
            assertTrue(parseYouTubeHdmiHdrTypes(hex(edid(invalid))).isEmpty())
        }
        for (data in listOf(listOf(0xe1, 6), listOf(0xe2, 6, 12), listOf(0xe3, 6, 0x1c, 1),
            listOf(0xe3, 6, 12, 3), listOf(0, 0xe3, 6, 12, 1), hdr + listOf(0xe3, 6, 4, 1), hdr + hdr))
            assertTrue(parseYouTubeHdmiHdrTypes(hex(edid(cta(data)))).isEmpty())
        val oldRevision = cta(hdr).apply { this[1] = 2; checksum(this) }
        assertTrue(parseYouTubeHdmiHdrTypes(hex(edid(oldRevision))).isEmpty())
        assertTrue(parseYouTubeHdmiHdrTypes(hex(edid(cta(hdr), cta(listOf(0xe3, 6, 4, 1))))).isEmpty())
    }

    private fun cta(data: List<Int>) = ByteArray(128).apply {
        require(data.size <= 123)
        this[0] = 2; this[1] = 3; this[2] = (4 + data.size).toByte()
        data.forEachIndexed { index, value -> this[4 + index] = value.toByte() }
        checksum(this)
    }

    private fun edid(vararg extensions: ByteArray) = ByteArray(128 * (extensions.size + 1)).apply {
        listOf(0, 255, 255, 255, 255, 255, 255, 0).forEachIndexed { index, value -> this[index] = value.toByte() }
        this[18] = 1; this[19] = 4; this[126] = extensions.size.toByte(); checksum(this, 0)
        extensions.forEachIndexed { index, bytes -> require(bytes.size == 128); bytes.copyInto(this, (index + 1) * 128) }
    }

    private fun checksum(bytes: ByteArray, start: Int = 0) {
        val sum = (start until start + 127).sumOf { bytes[it].toInt() and 255 }
        bytes[start + 127] = ((256 - (sum and 255)) and 255).toByte()
    }

    private fun hex(bytes: ByteArray) = bytes.joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }
}
