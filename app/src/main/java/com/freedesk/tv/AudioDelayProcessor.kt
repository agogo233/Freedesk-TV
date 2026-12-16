package com.freedesk.tv

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor.AudioFormat
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicInteger

/** 跨界面热同步音画偏移值（-2000ms .. +2000ms），供 AudioDelayProcessor 实时生效无需重建播放器。 */
internal object AudioSyncController {
    const val MIN_OFFSET_MS = -2000
    const val MAX_OFFSET_MS = 2000
    const val STEP_MS = 50

    private val targetOffsetMs = AtomicInteger(0)

    fun currentOffsetMs(): Int = targetOffsetMs.get()

    fun setOffsetMs(offsetMs: Int): Int {
        val clamped = offsetMs.coerceIn(MIN_OFFSET_MS, MAX_OFFSET_MS)
        targetOffsetMs.set(clamped)
        return clamped
    }

    internal fun bytesForMs(ms: Int, sampleRate: Int, channelCount: Int, bytesPerSample: Int = 2): Long {
        if (ms == 0 || sampleRate <= 0 || channelCount <= 0 || bytesPerSample <= 0) return 0L
        val frameSize = channelCount * bytesPerSample
        val frames = (ms.toLong() * sampleRate.toLong()) / 1000L
        return frames * frameSize.toLong()
    }
}

/**
 * 实时音画同步偏移处理器（基于 Media3 BaseAudioProcessor，API 21+ 兼容，零额外依赖）。
 *
 * - `offsetMs == 0`：零开销直通；
 * - `offsetMs > 0`（音频推迟）：按增量注入对应毫秒 PCM 静音帧；
 * - `offsetMs < 0`（音频提前）：按增量丢弃对应毫秒 PCM 样本；
 * - 播放过程中调节偏移时按差值实时生效，无需中断或重建 ExoPlayer。
 */
@OptIn(UnstableApi::class)
internal class AudioDelayProcessor : BaseAudioProcessor() {
    private var appliedOffsetMs: Int = 0
    private var pendingSilenceBytes: Long = 0L
    private var pendingDropBytes: Long = 0L

    override fun onConfigure(inputAudioFormat: AudioFormat): AudioFormat {
        if (inputAudioFormat.encoding != C.ENCODING_PCM_16BIT) {
            return AudioFormat.NOT_SET
        }
        return inputAudioFormat
    }

    override fun onFlush() {
        appliedOffsetMs = 0
        pendingSilenceBytes = 0L
        pendingDropBytes = 0L
        syncTargetDelta()
    }

    override fun onReset() {
        appliedOffsetMs = 0
        pendingSilenceBytes = 0L
        pendingDropBytes = 0L
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        if (!inputBuffer.hasRemaining()) return
        syncTargetDelta()

        val frameSize = (inputAudioFormat.channelCount * 2).coerceAtLeast(2)

        // 1. 负偏移：丢弃指定字节数（按整帧对齐）使音频前移
        if (pendingDropBytes > 0L) {
            val available = inputBuffer.remaining().toLong()
            val toDrop = minOf(available, pendingDropBytes).let { (it / frameSize) * frameSize }
            if (toDrop > 0L) {
                inputBuffer.position(inputBuffer.position() + toDrop.toInt())
                pendingDropBytes -= toDrop
            }
            if (!inputBuffer.hasRemaining()) return
        }

        // 2. 正偏移：分片注入静音帧使音频延后（每次最多注入 32 KiB 避免单次缓冲过大）
        val silenceChunk = if (pendingSilenceBytes > 0L) {
            minOf(pendingSilenceBytes, 32_768L).let { (it / frameSize) * frameSize }.toInt()
        } else 0

        val remaining = inputBuffer.remaining()
        val out = replaceOutputBuffer(silenceChunk + remaining)
        if (silenceChunk > 0) {
            repeat(silenceChunk) { out.put(0) }
            pendingSilenceBytes -= silenceChunk.toLong()
        }
        out.put(inputBuffer)
        out.flip()
    }

    private fun syncTargetDelta() {
        val target = AudioSyncController.currentOffsetMs()
        val delta = target - appliedOffsetMs
        if (delta == 0) return
        val bytes = AudioSyncController.bytesForMs(
            ms = kotlin.math.abs(delta),
            sampleRate = inputAudioFormat.sampleRate,
            channelCount = inputAudioFormat.channelCount,
        )
        if (delta > 0) {
            pendingSilenceBytes += bytes
        } else {
            pendingDropBytes += bytes
        }
        appliedOffsetMs = target
    }
}
