@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package com.freedesk.tv

import android.content.Context
import android.os.Handler
import android.util.Log
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor.AudioFormat
import androidx.media3.common.audio.BaseAudioProcessor
import io.github.anilbeesetti.nextlib.media3ext.ffdecoder.FfmpegAudioRenderer
import io.github.anilbeesetti.nextlib.media3ext.ffdecoder.FfmpegLibrary
import io.github.anilbeesetti.nextlib.media3ext.ffdecoder.FfmpegVideoRenderer
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.audio.AudioRendererEventListener
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import java.nio.ByteBuffer
import kotlin.math.roundToInt

/** 纯 Kotlin 多声道 PCM-16 立体声下混算法（不依赖 Android/Media3 类，便于纯 JVM 单测与零堆分配复用）。 */
internal object LegacyAudioDownmix {
    private const val INV_SQRT2 = 0.70710678f
    internal const val PCM_16BIT_ENCODING = 2 // 等同 androidx.media3.common.C.ENCODING_PCM_16BIT

    internal fun shouldDownmix(encoding: Int, channelCount: Int): Boolean =
        encoding == PCM_16BIT_ENCODING && channelCount in 3..8

    private fun clampPcm16(value: Float): Int =
        value.roundToInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())

    /** 将单帧 3~8 声道 PCM-16 样本下混为立体声，高 16 位为左声道，低 16 位为右声道（零堆分配）。 */
    internal fun mixFrameToStereoPacked(
        channels: Int,
        fl: Int,
        fr: Int,
        c2: Int,
        c3: Int = 0,
        c4: Int = 0,
        c5: Int = 0,
        c6: Int = 0,
        c7: Int = 0,
    ): Int {
        val left: Float
        val right: Float
        when (channels) {
            3 -> {
                // FL, FR, FC
                left = (fl + INV_SQRT2 * c2) * 0.75f
                right = (fr + INV_SQRT2 * c2) * 0.75f
            }
            4 -> {
                // FL, FR, BL, BR
                left = (fl + INV_SQRT2 * c2) * 0.75f
                right = (fr + INV_SQRT2 * c3) * 0.75f
            }
            5 -> {
                // FL, FR, FC, BL, BR
                left = (fl + INV_SQRT2 * c2 + INV_SQRT2 * c3) * 0.65f
                right = (fr + INV_SQRT2 * c2 + INV_SQRT2 * c4) * 0.65f
            }
            6 -> {
                // 5.1: FL, FR, FC, LFE, BL, BR
                val lfe = 0.25f * c3
                left = (fl + INV_SQRT2 * c2 + INV_SQRT2 * c4 + lfe) * 0.65f
                right = (fr + INV_SQRT2 * c2 + INV_SQRT2 * c5 + lfe) * 0.65f
            }
            7 -> {
                // 6.1: FL, FR, FC, LFE, BC, SL, SR
                val common = INV_SQRT2 * c2 + 0.5f * c4 + 0.25f * c3
                left = (fl + common + INV_SQRT2 * c5) * 0.60f
                right = (fr + common + INV_SQRT2 * c6) * 0.60f
            }
            else -> {
                // 7.1: FL, FR, FC, LFE, BL, BR, SL, SR
                val common = INV_SQRT2 * c2 + 0.25f * c3
                left = (fl + common + 0.60f * c4 + 0.60f * c6) * 0.58f
                right = (fr + common + 0.60f * c5 + 0.60f * c7) * 0.58f
            }
        }
        val l = clampPcm16(left) and 0xFFFF
        val r = clampPcm16(right) and 0xFFFF
        return (l shl 16) or r
    }

    /** 批量下混 PCM-16 多声道缓冲并推进 inputBuffer.position。 */
    internal fun mixBuffer(inputBuffer: ByteBuffer, outputBuffer: ByteBuffer, channels: Int, frames: Int) {
        val bytesPerFrame = channels * 2
        var pos = inputBuffer.position()
        val end = pos + frames * bytesPerFrame
        while (pos < end) {
            val fl = inputBuffer.getShort(pos).toInt()
            val fr = inputBuffer.getShort(pos + 2).toInt()
            val c2 = inputBuffer.getShort(pos + 4).toInt()
            val c3 = if (channels >= 4) inputBuffer.getShort(pos + 6).toInt() else 0
            val c4 = if (channels >= 5) inputBuffer.getShort(pos + 8).toInt() else 0
            val c5 = if (channels >= 6) inputBuffer.getShort(pos + 10).toInt() else 0
            val c6 = if (channels >= 7) inputBuffer.getShort(pos + 12).toInt() else 0
            val c7 = if (channels >= 8) inputBuffer.getShort(pos + 14).toInt() else 0
            val packed = mixFrameToStereoPacked(channels, fl, fr, c2, c3, c4, c5, c6, c7)
            outputBuffer.putShort((packed ushr 16).toShort())
            outputBuffer.putShort((packed and 0xFFFF).toShort())
            pos += bytesPerFrame
        }
        inputBuffer.position(end)
    }
}

/**
 * 面向 Android 5.0-7.0 老旧电视/盒子的多声道 PCM 立体声下混处理器：
 * 仅对 3~8 声道 PCM 16-bit 软解流按 ITU-R BS.775 / Dolby 权重混音为 2 声道立体声，
 * 避免老芯片 AudioTrack 初始化 5.1/7.1 PCM 失败或丢失中置人声；
 * 对 1/2 声道、24-bit/32-bit/Float 音乐及 HDMI 比特流直通完全透明旁路。
 */
internal class LegacyMultichannelDownmixProcessor : BaseAudioProcessor() {
    override fun onConfigure(inputAudioFormat: AudioFormat): AudioFormat {
        if (!LegacyAudioDownmix.shouldDownmix(inputAudioFormat.encoding, inputAudioFormat.channelCount)) {
            return AudioFormat.NOT_SET
        }
        return AudioFormat(inputAudioFormat.sampleRate, 2, C.ENCODING_PCM_16BIT)
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val channels = inputAudioFormat.channelCount
        val bytesPerFrame = inputAudioFormat.bytesPerFrame
        if (channels !in 3..8 || bytesPerFrame <= 0) return
        val remaining = inputBuffer.remaining()
        val frames = remaining / bytesPerFrame
        if (frames <= 0) return

        val output = replaceOutputBuffer(frames * 4)
        LegacyAudioDownmix.mixBuffer(inputBuffer, output, channels, frames)
        output.flip()
    }
}

/**
 * 构建 Android 5.0-7.0 兼容版渲染器工厂：
 * - 优先使用系统硬解/HDMI 直通，不支持时自动无缝回落至内置 FFmpeg 软解（支持 E-AC3/E-AC3-JOC/AC-3/DTS/TrueHD）；
 * - 显式双保险挂载 FfmpegAudioRenderer，防止反射路径受限；
 * - 对多声道 PCM 软解流启用立体声下混，保障老电视/老盒子稳定出声与清晰人声。
 */
internal fun buildLegacyRenderersFactory(context: Context, preferFfmpeg: Boolean = false): DefaultRenderersFactory {
    return object : DefaultRenderersFactory(context) {
        override fun buildVideoRenderers(
            context: Context,
            extensionRendererMode: Int,
            mediaCodecSelector: MediaCodecSelector,
            enableDecoderFallback: Boolean,
            eventHandler: Handler,
            eventListener: androidx.media3.exoplayer.video.VideoRendererEventListener,
            allowedVideoJoiningTimeMs: Long,
            out: ArrayList<Renderer>,
        ) {
            out.add(
                HdrAwareVideoRenderer(
                    context,
                    codecAdapterFactory,
                    mediaCodecSelector,
                    allowedVideoJoiningTimeMs,
                    enableDecoderFallback,
                    eventHandler,
                    eventListener,
                    MAX_DROPPED_VIDEO_FRAME_COUNT_TO_NOTIFY,
                ),
            )
            val ffmpegVideoReady = runCatching { FfmpegLibrary.isAvailable() }.getOrDefault(false)
            if (ffmpegVideoReady) {
                out.add(
                    FfmpegVideoRenderer(
                        allowedVideoJoiningTimeMs,
                        eventHandler,
                        eventListener,
                        MAX_DROPPED_VIDEO_FRAME_COUNT_TO_NOTIFY,
                    ),
                )
            }
            Log.i("FreedeskPlayback", "legacy videoRenderers=${out.size} ffmpegVideoReady=$ffmpegVideoReady")
        }

        override fun buildAudioSink(
            context: Context,
            enableFloatOutput: Boolean,
            enableAudioTrackPlaybackParams: Boolean,
        ): AudioSink {
            return DefaultAudioSink.Builder(context)
                .setEnableFloatOutput(enableFloatOutput)
                .setEnableAudioTrackPlaybackParams(enableAudioTrackPlaybackParams)
                .setAudioProcessors(arrayOf(LegacyMultichannelDownmixProcessor(), AudioDelayProcessor()))
                .build()
        }

        override fun buildAudioRenderers(
            context: Context,
            extensionRendererMode: Int,
            mediaCodecSelector: MediaCodecSelector,
            enableDecoderFallback: Boolean,
            audioSink: AudioSink,
            eventHandler: Handler,
            eventListener: AudioRendererEventListener,
            out: ArrayList<Renderer>,
        ) {
            super.buildAudioRenderers(
                context,
                extensionRendererMode,
                mediaCodecSelector,
                enableDecoderFallback,
                audioSink,
                eventHandler,
                eventListener,
                out,
            )
            val ffmpegAvailable = runCatching { FfmpegLibrary.isAvailable() }.getOrDefault(false)
            if (ffmpegAvailable && out.none { it is FfmpegAudioRenderer }) {
                val renderer = FfmpegAudioRenderer(eventHandler, eventListener, audioSink)
                if (extensionRendererMode == EXTENSION_RENDERER_MODE_PREFER) out.add(0, renderer) else out.add(renderer)
            }
            val hasFfmpegRenderer = out.any { it is FfmpegAudioRenderer }
            val eac3Supported = if (ffmpegAvailable) runCatching { FfmpegLibrary.supportsFormat("audio/eac3") }.getOrDefault(false) else false
            Log.i(
                "FreedeskPlayback",
                "audioRenderers=${out.size} ffmpegAvailable=$ffmpegAvailable hasFfmpegRenderer=$hasFfmpegRenderer eac3SoftDecode=$eac3Supported version=${if (ffmpegAvailable) FfmpegLibrary.getVersion() else "none"}",
            )
        }
    }
        .setExtensionRendererMode(
            if (preferFfmpeg) DefaultRenderersFactory.EXTENSION_RENDERER_MODE_PREFER
            else DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON,
        )
        .setEnableDecoderFallback(true)
}
