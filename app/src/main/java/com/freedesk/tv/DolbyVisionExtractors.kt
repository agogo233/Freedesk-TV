@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package com.freedesk.tv

import android.net.Uri
import android.util.Log
import androidx.media3.common.C
import androidx.media3.common.DataReader
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorInput
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.ExtractorsFactory
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.TrackOutput
import androidx.media3.extractor.mkv.MatroskaExtractor
import androidx.media3.extractor.mp4.FragmentedMp4Extractor
import androidx.media3.extractor.mp4.Mp4Extractor
import java.io.EOFException
import kotlin.math.max

/**
 * 包装 Media3 ExtractorsFactory：仅对 MatroskaExtractor / Mp4Extractor / FragmentedMp4Extractor
 * 挂载视频轨单层/双层杜比拦截器，非 DV 或音频/字幕轨零开销直接透传。
 */
internal class DolbyVisionExtractorsFactory(
    private val delegate: ExtractorsFactory,
    private val configProvider: () -> DolbyVisionInterceptConfig,
) : ExtractorsFactory {

    override fun createExtractors(): Array<Extractor> = wrapExtractors(delegate.createExtractors())

    override fun createExtractors(uri: Uri, responseHeaders: MutableMap<String, MutableList<String>>): Array<Extractor> =
        wrapExtractors(delegate.createExtractors(uri, responseHeaders))

    private fun wrapExtractors(raw: Array<Extractor>): Array<Extractor> =
        Array(raw.size) { idx ->
            val ext = raw[idx]
            if (ext is MatroskaExtractor || ext is Mp4Extractor || ext is FragmentedMp4Extractor) {
                DolbyVisionInterceptingExtractor(ext, configProvider)
            } else {
                ext
            }
        }
}

private class DolbyVisionInterceptingExtractor(
    private val delegate: Extractor,
    private val configProvider: () -> DolbyVisionInterceptConfig,
) : Extractor {
    private val videoOutputs = mutableListOf<DolbyVisionVideoTrackOutput>()

    override fun sniff(input: ExtractorInput): Boolean = delegate.sniff(input)

    override fun init(output: ExtractorOutput) {
        val config = configProvider()
        delegate.init(object : ExtractorOutput {
            override fun track(id: Int, type: Int): TrackOutput {
                val real = output.track(id, type)
                if (type != C.TRACK_TYPE_VIDEO) return real
                return DolbyVisionVideoTrackOutput(real, config).also { videoOutputs += it }
            }

            override fun endTracks() = output.endTracks()
            override fun seekMap(seekMap: SeekMap) = output.seekMap(seekMap)
        })
    }

    override fun read(input: ExtractorInput, seekPosition: PositionHolder): Int = delegate.read(input, seekPosition)

    override fun seek(position: Long, timeUs: Long) {
        for (out in videoOutputs) out.onSeek()
        delegate.seek(position, timeUs)
    }

    override fun release() {
        videoOutputs.clear()
        delegate.release()
    }

    override fun getUnderlyingImplementation(): Extractor = delegate.underlyingImplementation
}

/** MKV / MP4 视频轨单轨双层杜比 Media3 TrackOutput 适配器（核心位流逻辑委派给纯 Kotlin DvSingleTrackProcessor）。 */
internal class DolbyVisionVideoTrackOutput(
    private val downstream: TrackOutput,
    private val config: DolbyVisionInterceptConfig,
) : TrackOutput {

    private enum class Mode {
        PASSTHROUGH,
        PROBE_UNLABELED_HEVC,
        SNOOP_L1_SINGLE_LAYER,
        INTERCEPT_P7,
    }

    private val processor = DvSingleTrackProcessor(config)
    private var mode: Mode = Mode.PASSTHROUGH
    private var sourceFormat: Format? = null
    private var probeFramesLeft = 0
    private var inBuf = ByteArray(0)
    private var inLen = 0
    private val outPba = ParsableByteArray()

    fun onSeek() {
        inLen = 0
        processor.onSeek()
    }

    override fun format(format: Format) {
        sourceFormat = format
        inLen = 0
        processor.resetForFormat()
        val dvProfile = parseDolbyVisionProfile(format.sampleMimeType, format.codecs)
        when {
            dvProfile == 7 -> activateP7Mode(format)
            dvProfile in setOf(5, 8, 10) -> {
                DvRuntimeTracker.update {
                    it.copy(
                        mediaId = config.mediaId,
                        sourceProfile = dvProfile ?: -1,
                        layerType = DolbyVisionLayerType.SINGLE,
                        activeRoute = null,
                        isDualTrackTs = false,
                    )
                }
                mode = if (config.snoopL1ForSingleLayer && config.backend.isNativeAvailable) {
                    Mode.SNOOP_L1_SINGLE_LAYER
                } else {
                    Mode.PASSTHROUGH
                }
                downstream.format(format)
            }
            format.sampleMimeType.equals(MimeTypes.VIDEO_H265, ignoreCase = true) -> {
                mode = Mode.PROBE_UNLABELED_HEVC
                probeFramesLeft = 3
                downstream.format(format)
            }
            else -> {
                mode = Mode.PASSTHROUGH
                downstream.format(format)
            }
        }
    }

    private fun activateP7Mode(original: Format) {
        mode = Mode.INTERCEPT_P7
        DvRuntimeTracker.update {
            it.copy(
                mediaId = config.mediaId,
                sourceProfile = 7,
                activeRoute = config.route,
                isDualTrackTs = false,
            )
        }
        val outFormat = when (config.route) {
            DolbyVisionP7Route.PASSTHROUGH_P7 -> original
            DolbyVisionP7Route.CONVERT_P7_TO_P81 -> original.buildUpon()
                .setSampleMimeType(MimeTypes.VIDEO_DOLBY_VISION)
                .setCodecs(HevcDvBitStream.rewriteDvCodecStringToP81(original.codecs))
                .setInitializationData(HevcDvBitStream.rewriteInitializationDataToP81(original.initializationData))
                .build()
            DolbyVisionP7Route.STRIP_TO_HDR10_BL,
            DolbyVisionP7Route.STRIP_WITH_L1_FOR_SDR -> original.buildUpon()
                .setSampleMimeType(MimeTypes.VIDEO_H265)
                .setCodecs(null)
                .setInitializationData(HevcDvBitStream.stripDvccInitializationData(original.initializationData))
                .build()
        }
        runCatching {
            Log.i(
                "FreedeskDv",
                "MKV/MP4 P7 detected codecs=${original.codecs.orEmpty()} route=${config.route.name} -> outMime=${outFormat.sampleMimeType.orEmpty()} outCodecs=${outFormat.codecs.orEmpty()}",
            )
        }
        downstream.format(outFormat)
    }

    override fun sampleData(
        input: DataReader,
        length: Int,
        allowEndOfInput: Boolean,
        sampleDataPart: Int,
    ): Int {
        if (mode == Mode.PASSTHROUGH || sampleDataPart != TrackOutput.SAMPLE_DATA_PART_MAIN) {
            return downstream.sampleData(input, length, allowEndOfInput, sampleDataPart)
        }
        if (length <= 0) return 0
        if (inLen + length > MAX_BUFFERED_FRAME_BYTES) {
            flushRawAndSwitchPassthrough()
            return downstream.sampleData(input, length, allowEndOfInput, sampleDataPart)
        }
        ensureInCapacity(inLen + length)
        val read = input.read(inBuf, inLen, length)
        if (read == C.RESULT_END_OF_INPUT) {
            if (allowEndOfInput) return C.RESULT_END_OF_INPUT
            throw EOFException()
        }
        inLen += read
        return read
    }

    override fun sampleData(data: ParsableByteArray, length: Int, sampleDataPart: Int) {
        if (mode == Mode.PASSTHROUGH || sampleDataPart != TrackOutput.SAMPLE_DATA_PART_MAIN) {
            downstream.sampleData(data, length, sampleDataPart)
            return
        }
        if (length <= 0) return
        if (inLen + length > MAX_BUFFERED_FRAME_BYTES) {
            flushRawAndSwitchPassthrough()
            downstream.sampleData(data, length, sampleDataPart)
            return
        }
        ensureInCapacity(inLen + length)
        data.readBytes(inBuf, inLen, length)
        inLen += length
    }

    override fun sampleMetadata(
        timeUs: Long,
        flags: Int,
        size: Int,
        offset: Int,
        cryptoData: TrackOutput.CryptoData?,
    ) {
        if (mode == Mode.PASSTHROUGH) {
            downstream.sampleMetadata(timeUs, flags, size, offset, cryptoData)
            return
        }
        val frameEnd = inLen - offset
        val frameStart = frameEnd - size
        if (size <= 0 || frameStart < 0 || frameEnd > inLen) {
            val fallbackLen = inLen
            inLen = 0
            if (fallbackLen > 0) {
                outPba.reset(inBuf, fallbackLen)
                downstream.sampleData(outPba, fallbackLen)
            }
            downstream.sampleMetadata(timeUs, flags, size, offset, cryptoData)
            return
        }
        if (mode == Mode.PROBE_UNLABELED_HEVC) {
            if (HevcDvBitStream.hvccContainsDvNalu(inBuf, frameStart, size)) {
                sourceFormat?.let { activateP7Mode(it) }
            } else {
                probeFramesLeft--
                if (probeFramesLeft <= 0) mode = Mode.PASSTHROUGH
                emitSlice(inBuf, frameStart, size, timeUs, flags, cryptoData)
                compactTail(frameEnd)
                return
            }
        }
        val (outBuf, outLen) = processor.processFrame(
            input = inBuf,
            offset = frameStart,
            length = size,
            timeUs = timeUs,
            snoopL1Only = mode == Mode.SNOOP_L1_SINGLE_LAYER,
            isEncrypted = cryptoData != null,
        )
        emitSlice(outBuf, 0, outLen, timeUs, flags, cryptoData)
        compactTail(frameEnd)
    }

    private fun emitSlice(
        buf: ByteArray,
        offset: Int,
        length: Int,
        timeUs: Long,
        flags: Int,
        cryptoData: TrackOutput.CryptoData?,
    ) {
        if (length > 0) {
            outPba.reset(buf, offset + length)
            outPba.setPosition(offset)
            downstream.sampleData(outPba, length)
        }
        downstream.sampleMetadata(timeUs, flags, length, 0, cryptoData)
    }

    private fun compactTail(consumedEnd: Int) {
        val remain = inLen - consumedEnd
        if (remain > 0 && consumedEnd > 0) System.arraycopy(inBuf, consumedEnd, inBuf, 0, remain)
        inLen = remain.coerceAtLeast(0)
    }

    private fun flushRawAndSwitchPassthrough() {
        if (inLen > 0) {
            outPba.reset(inBuf, inLen)
            downstream.sampleData(outPba, inLen)
            inLen = 0
        }
        mode = Mode.PASSTHROUGH
    }

    private fun ensureInCapacity(required: Int) {
        if (inBuf.size >= required) return
        val next = ByteArray(max(required, inBuf.size * 2).coerceAtLeast(64 * 1024))
        if (inLen > 0) System.arraycopy(inBuf, 0, next, 0, inLen)
        inBuf = next
    }

    companion object {
        private const val MAX_BUFFERED_FRAME_BYTES = 16 * 1024 * 1024
    }
}
