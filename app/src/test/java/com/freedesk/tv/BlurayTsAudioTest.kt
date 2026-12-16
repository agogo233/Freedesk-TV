package com.freedesk.tv

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BlurayTsAudioTest {
    private fun buildExtendedPesHeader(
        streamId: Int,
        withPts: Boolean,
        streamIdExtension: Int?,
    ): ByteArray {
        val out = ArrayList<Byte>()
        // start_code_prefix = 0x000001
        out.add(0x00); out.add(0x00); out.add(0x01)
        out.add(streamId.toByte())
        out.add(0x00); out.add(0x00) // PES_packet_length
        out.add(0x84.toByte()) // flags1
        val flags2 = (if (withPts) 0x80 else 0x00) or (if (streamIdExtension != null) 0x01 else 0x00)
        out.add(flags2.toByte())
        val opt = ArrayList<Byte>()
        if (withPts) {
            repeat(5) { opt.add(0x21.toByte()) }
        }
        if (streamIdExtension != null) {
            opt.add(0x01.toByte()) // PES_extension_flag_2 = 1
            opt.add(0x81.toByte()) // marker=1, extension_field_length=1
            opt.add((streamIdExtension and 0x7F).toByte()) // stream_id_extension_flag=0 | ext
        }
        out.add(opt.size.toByte())
        out.addAll(opt)
        // 附带几个模拟载荷字节
        out.add(0x0B.toByte()); out.add(0x77.toByte())
        return out.toByteArray()
    }

    @Test
    fun parsesBlurayExtendedPesSubstreamIdsAccurately() {
        // 1. Dolby TrueHD (0x83): 0x76 为 AC-3 Core，0x72 为 TrueHD MLP
        val ac3Core = buildExtendedPesHeader(0xFD, withPts = true, streamIdExtension = 0x76)
        assertEquals(0x76, BlurayTsAudioUtil.parsePesStreamIdExtension(ac3Core, 0, ac3Core.size))

        val truehdMlp = buildExtendedPesHeader(0xFD, withPts = true, streamIdExtension = 0x72)
        assertEquals(0x72, BlurayTsAudioUtil.parsePesStreamIdExtension(truehdMlp, 0, truehdMlp.size))

        // 2. DTS-HD / Blu-ray E-AC3: 0x71 为 Core，0x72 为 Extension
        val dtsCore = buildExtendedPesHeader(0xFD, withPts = false, streamIdExtension = 0x71)
        assertEquals(0x71, BlurayTsAudioUtil.parsePesStreamIdExtension(dtsCore, 0, dtsCore.size))

        // 3. 常规 private_stream_1 (0xBD) 返回 null，交由过滤器默认放行
        val private1 = buildExtendedPesHeader(0xBD, withPts = true, streamIdExtension = null)
        assertNull(BlurayTsAudioUtil.parsePesStreamIdExtension(private1, 0, private1.size))
    }

    @Test
    fun parsesHdmvLpcmHeaderAndConverts16And24BitToLittleEndianPcm16() {
        // 5.1 (code=9), 48kHz (code=1), 24-bit (code=3), payload=3600
        val hdr51 = byteArrayOf(0x0E, 0x10, 0x91.toByte(), 0xC0.toByte())
        val parsed51 = BlurayTsAudioUtil.parseHdmvLpcmHeader(hdr51, 0, hdr51.size)
        assertNotNull(parsed51)
        assertEquals(3600, parsed51!!.payloadBytes)
        assertEquals(6, parsed51.channelCount)
        assertEquals(48_000, parsed51.sampleRate)
        assertEquals(24, parsed51.bitsPerSample)

        // 24-bit 2ch 大端: ch0 = [0x12, 0x34, 0x56], ch1 = [0xAB, 0xCD, 0xEF]
        // 转为小端 16-bit（取高 16 位）: ch0 = [0x34, 0x12], ch1 = [0xCD, 0xAB]
        val src24 = byteArrayOf(0x12, 0x34, 0x56, 0xAB.toByte(), 0xCD.toByte(), 0xEF.toByte())
        val le24 = BlurayTsAudioUtil.convertHdmvLpcmToPcm16Le(src24, 0, src24.size, channelCount = 2, bitsPerSample = 24)
        assertArrayEquals(byteArrayOf(0x34, 0x12, 0xCD.toByte(), 0xAB.toByte()), le24)

        // 16-bit 奇数 3ch（蓝光打包 4ch，第 4 声道为静音填充 0x0000 需剔除）
        val src3ch = byteArrayOf(
            0x01, 0x02, // ch0
            0x03, 0x04, // ch1
            0x05, 0x06, // ch2
            0x00, 0x00, // padding ch3
        )
        val le3ch = BlurayTsAudioUtil.convertHdmvLpcmToPcm16Le(src3ch, 0, src3ch.size, channelCount = 3, bitsPerSample = 16)
        assertArrayEquals(byteArrayOf(0x02, 0x01, 0x04, 0x03, 0x06, 0x05), le3ch)
    }

    @Test
    fun detectsM2tsTargetsWithoutFalsePositives() {
        assertTrue(BlurayTsAudioUtil.looksLikeM2ts("00001.m2ts"))
        assertTrue(BlurayTsAudioUtil.looksLikeM2ts("http://127.0.0.1:9978/proxy/00800.M2TS?token=1"))
        assertFalse(BlurayTsAudioUtil.looksLikeM2ts("https://example.com/live/channel.ts"))
        assertFalse(BlurayTsAudioUtil.looksLikeM2ts("https://example.com/movie.mkv"))
    }
}
