@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package com.freedesk.tv

import androidx.media3.common.C
import androidx.media3.common.DataReader
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.common.util.TimestampAdjuster
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.TrackOutput
import androidx.media3.extractor.ts.ElementaryStreamReader
import androidx.media3.extractor.ts.TsPayloadReader
import java.io.EOFException
import kotlin.math.max

/** 蓝光 EL 增强层 Media3 ElementaryStreamReader 适配器（解析器委派给纯 Kotlin BlurayElAnnexBParser）。 */
internal class BlurayDvElElementaryReader(
    private val coordinator: BlurayDvSessionCoordinator,
) : ElementaryStreamReader {
    private val parser = BlurayElAnnexBParser { ptsUs, rpuNalu -> coordinator.offerElRpu(ptsUs, rpuNalu) }

    override fun seek() {
        parser.reset()
        coordinator.onSeek()
    }

    override fun createTracks(extractorOutput: ExtractorOutput, idGenerator: TsPayloadReader.TrackIdGenerator) {
        // 不注册可见视频轨，避免轨道选择器看到 1080p EL
        coordinator.registerElTrack()
    }

    override fun packetStarted(pesTimeUs: Long, flags: Int) {
        parser.packetStarted(if (pesTimeUs == C.TIME_UNSET) DV_TIME_UNSET else pesTimeUs)
    }

    override fun consume(data: ParsableByteArray) {
        parser.consume(data.data, data.position, data.limit())
        data.setPosition(data.limit())
    }

    override fun packetFinished() {
        parser.packetFinished()
    }
}

/** 包装蓝光 BL（0x1011）TsPayloadReader，在 init 时挂接 BlurayDvBlMergeTrackOutput。 */
internal class BlurayDvBlWrapperReader(
    private val delegate: TsPayloadReader,
    private val coordinator: BlurayDvSessionCoordinator,
) : TsPayloadReader {
    private var blOutput: BlurayDvBlMergeTrackOutput? = null

    override fun init(
        timestampAdjuster: TimestampAdjuster,
        extractorOutput: ExtractorOutput,
        idGenerator: TsPayloadReader.TrackIdGenerator,
    ) {
        val wrapped = object : ExtractorOutput {
            override fun track(id: Int, type: Int): TrackOutput {
                val real = extractorOutput.track(id, type)
                if (type != C.TRACK_TYPE_VIDEO) return real
                return BlurayDvBlMergeTrackOutput(real, coordinator).also { blOutput = it }
            }

            override fun endTracks() = extractorOutput.endTracks()
            override fun seekMap(seekMap: SeekMap) = extractorOutput.seekMap(seekMap)
        }
        delegate.init(timestampAdjuster, wrapped, idGenerator)
    }

    override fun seek() {
        blOutput?.onSeek()
        coordinator.onSeek()
        delegate.seek()
    }

    override fun consume(data: ParsableByteArray, flags: Int) {
        delegate.consume(data, flags)
    }
}

private class BlurayDvBlMergeTrackOutput(
    private val downstream: TrackOutput,
    private val coordinator: BlurayDvSessionCoordinator,
) : TrackOutput {
    private var blOriginalFormat: Format? = null
    private var inBuf = ByteArray(0)
    private var inLen = 0
    private val outPba = ParsableByteArray()

    private val sink = object : BlurayBlFrameSink {
        override fun onUpgradeToDvP81() {
            val base = blOriginalFormat ?: return
            val upgraded = base.buildUpon()
                .setSampleMimeType(MimeTypes.VIDEO_DOLBY_VISION)
                .setCodecs("dvhe.08.06")
                .build()
            downstream.format(upgraded)
        }

        override fun emitFrame(bytes: ByteArray, timeUs: Long, flags: Int) {
            if (bytes.isNotEmpty()) {
                outPba.reset(bytes, bytes.size)
                downstream.sampleData(outPba, bytes.size)
            }
            downstream.sampleMetadata(timeUs, flags, bytes.size, 0, null)
        }
    }

    fun onSeek() {
        inLen = 0
    }

    override fun format(format: Format) {
        inLen = 0
        blOriginalFormat = format
        coordinator.onBlFormatReset()
        downstream.format(format)
    }

    override fun sampleData(
        input: DataReader,
        length: Int,
        allowEndOfInput: Boolean,
        sampleDataPart: Int,
    ): Int {
        if (!coordinator.elTrackRegistered || coordinator.bypassed || sampleDataPart != TrackOutput.SAMPLE_DATA_PART_MAIN) {
            return downstream.sampleData(input, length, allowEndOfInput, sampleDataPart)
        }
        if (length <= 0) return 0
        ensureCapacity(inLen + length)
        val read = input.read(inBuf, inLen, length)
        if (read == C.RESULT_END_OF_INPUT) {
            if (allowEndOfInput) return C.RESULT_END_OF_INPUT
            throw EOFException()
        }
        inLen += read
        return read
    }

    override fun sampleData(data: ParsableByteArray, length: Int, sampleDataPart: Int) {
        if (!coordinator.elTrackRegistered || coordinator.bypassed || sampleDataPart != TrackOutput.SAMPLE_DATA_PART_MAIN) {
            downstream.sampleData(data, length, sampleDataPart)
            return
        }
        if (length <= 0) return
        ensureCapacity(inLen + length)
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
        if (!coordinator.elTrackRegistered || coordinator.bypassed) {
            downstream.sampleMetadata(timeUs, flags, size, offset, cryptoData)
            return
        }
        val frameEnd = inLen - offset
        val frameStart = frameEnd - size
        if (size <= 0 || frameStart < 0 || frameEnd > inLen || cryptoData != null) {
            val fallback = if (inLen > 0) inBuf.copyOf(inLen) else ByteArray(0)
            inLen = 0
            if (fallback.isNotEmpty()) {
                outPba.reset(fallback, fallback.size)
                downstream.sampleData(outPba, fallback.size)
            }
            downstream.sampleMetadata(timeUs, flags, size, offset, cryptoData)
            return
        }
        val frameBytes = inBuf.copyOfRange(frameStart, frameEnd)
        val remain = inLen - frameEnd
        if (remain > 0) System.arraycopy(inBuf, frameEnd, inBuf, 0, remain)
        inLen = remain.coerceAtLeast(0)
        coordinator.onBlFrame(frameBytes, timeUs, flags, sink)
    }

    private fun ensureCapacity(required: Int) {
        if (inBuf.size >= required) return
        val next = ByteArray(max(required, inBuf.size * 2).coerceAtLeast(64 * 1024))
        if (inLen > 0) System.arraycopy(inBuf, 0, next, 0, inLen)
        inBuf = next
    }
}
