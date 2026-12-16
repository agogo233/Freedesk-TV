package com.freedesk.tv

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class LegacyAudioCompatTest {
    @Test
    fun stereoMonoAndHiResFormatsBypassDownmix() {
        val pcm16 = LegacyAudioDownmix.PCM_16BIT_ENCODING
        assertFalse(LegacyAudioDownmix.shouldDownmix(pcm16, 1))
        assertFalse(LegacyAudioDownmix.shouldDownmix(pcm16, 2))
        assertFalse(LegacyAudioDownmix.shouldDownmix(21, 6)) // PCM_24BIT
        assertFalse(LegacyAudioDownmix.shouldDownmix(4, 6))  // PCM_FLOAT
        assertTrue(LegacyAudioDownmix.shouldDownmix(pcm16, 6))
        assertTrue(LegacyAudioDownmix.shouldDownmix(pcm16, 8))
    }

    @Test
    fun downmix51PreservesCenterDialogueAndSeparatesSurrounds() {
        // 仅中置声道（FC = 10000）应均衡进入左右声道，保留清晰对白人声
        val centerPacked = LegacyAudioDownmix.mixFrameToStereoPacked(
            channels = 6,
            fl = 0, fr = 0, c2 = 10_000, c3 = 0, c4 = 0, c5 = 0,
        )
        val centerL = (centerPacked ushr 16).toShort().toInt()
        val centerR = (centerPacked and 0xFFFF).toShort().toInt()
        assertEquals(centerL, centerR)
        assertTrue("center vocal should stay audible: $centerL", centerL in 4000..5500)

        // 仅左后环绕（BL = 10000）只进入左声道
        val blPacked = LegacyAudioDownmix.mixFrameToStereoPacked(
            channels = 6,
            fl = 0, fr = 0, c2 = 0, c3 = 0, c4 = 10_000, c5 = 0,
        )
        assertTrue((blPacked ushr 16).toShort().toInt() > 4000)
        assertEquals(0, (blPacked and 0xFFFF).toShort().toInt())

        // 满幅峰值不发生 16-bit 整数回绕爆音
        val peakPacked = LegacyAudioDownmix.mixFrameToStereoPacked(
            channels = 6,
            fl = 32_767, fr = -32_768, c2 = 32_767, c3 = 32_767, c4 = 32_767, c5 = -32_768,
        )
        assertEquals(Short.MAX_VALUE.toInt(), (peakPacked ushr 16).toShort().toInt())
        assertTrue((peakPacked and 0xFFFF).toShort().toInt() in Short.MIN_VALUE..Short.MAX_VALUE)
    }

    @Test
    fun bufferDownmixConverts71FramesToStereoPcm16() {
        // 2 帧 7.1（8ch * 2B = 16B/帧，共 32B）
        val input = ByteBuffer.allocateDirect(32).order(ByteOrder.nativeOrder())
        // 第 1 帧：仅 FL = 10000
        input.putShort(10_000).putShort(0).putShort(0).putShort(0).putShort(0).putShort(0).putShort(0).putShort(0)
        // 第 2 帧：仅 SR = 10000
        input.putShort(0).putShort(0).putShort(0).putShort(0).putShort(0).putShort(0).putShort(0).putShort(10_000)
        input.flip()

        val output = ByteBuffer.allocateDirect(8).order(ByteOrder.nativeOrder())
        LegacyAudioDownmix.mixBuffer(input, output, channels = 8, frames = 2)
        output.flip()

        assertEquals(0, input.remaining())
        assertEquals(8, output.remaining()) // 2 帧 * 2ch * 2B = 8B

        val f1L = output.short.toInt()
        val f1R = output.short.toInt()
        val f2L = output.short.toInt()
        val f2R = output.short.toInt()
        assertTrue(f1L > 5000)
        assertEquals(0, f1R)
        assertEquals(0, f2L)
        assertTrue(f2R > 3000)
    }
}
