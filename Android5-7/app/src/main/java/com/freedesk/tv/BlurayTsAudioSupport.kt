@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package com.freedesk.tv

import android.util.Log
import android.util.SparseArray
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.common.util.TimestampAdjuster
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.ExtractorsFactory
import androidx.media3.extractor.TrackOutput
import androidx.media3.extractor.ts.Ac3Reader
import androidx.media3.extractor.ts.DefaultTsPayloadReaderFactory
import androidx.media3.extractor.ts.DtsReader
import androidx.media3.extractor.ts.ElementaryStreamReader
import androidx.media3.extractor.ts.PesReader
import androidx.media3.extractor.ts.TsExtractor
import androidx.media3.extractor.ts.TsPayloadReader

/** 蓝光 BDMV / HDMV MPEG-TS 音频流类型常量与纯字节工具（可供纯 JVM 单测）。 */
internal object BlurayTsAudioUtil {
    const val STREAM_TYPE_HDMV_LPCM = 0x80      // 128: Blu-ray HDMV LPCM
    const val STREAM_TYPE_AC3 = 0x81            // 129: Dolby Digital AC-3
    const val STREAM_TYPE_HDMV_DTS = 0x82       // 130: Blu-ray DTS Core
    const val STREAM_TYPE_TRUEHD = 0x83         // 131: Dolby TrueHD + AC-3 Core (0x76=AC3, 0x72=TrueHD)
    const val STREAM_TYPE_BLURAY_EAC3 = 0x84    // 132: Blu-ray E-AC3 (0x71=independent core, 0x72=dependent)
    const val STREAM_TYPE_DTS_HD_HR = 0x85      // 133: Blu-ray DTS-HD High Resolution (0x71=core, 0x72=ext)
    const val STREAM_TYPE_DTS_HD_MA = 0x86      // 134: Blu-ray DTS-HD Master Audio (0x71=core, 0x72=ext)
    const val STREAM_TYPE_SECONDARY_EAC3 = 0xA1 // 161: Blu-ray Secondary E-AC3
    const val STREAM_TYPE_SECONDARY_DTS = 0xA2  // 162: Blu-ray Secondary DTS Express

    const val PES_EXT_CORE = 0x71
    const val PES_EXT_AC3_CORE_IN_TRUEHD = 0x76

    private val m2tsPattern = Regex("\\.(?:m2ts|mts)(?:\\b|[\\s\\]】)?&#]|$)", RegexOption.IGNORE_CASE)

    fun looksLikeM2ts(vararg candidates: String): Boolean = candidates.any { raw ->
        val text = raw.trim()
        if (text.isEmpty()) return@any false
        val noQuery = text.substringBefore('?').substringBefore('#')
        noQuery.endsWith(".m2ts", ignoreCase = true) ||
            noQuery.endsWith(".mts", ignoreCase = true) ||
            m2tsPattern.containsMatchIn(text)
    }

    /**
     * 解析蓝光 PES 包头中的 extended_stream_id（ISO/IEC 13818-1 Table 2-21）。
     * - 仅当 start_code == 0x000001 且 stream_id == 0xFD 且带 PES_extension_flag_2 时返回 7-bit stream_id_extension；
     * - 其他常规 PES 包或长度不足时返回 null（调用方默认放行，避免误伤非标重封装流）。
     */
    fun parsePesStreamIdExtension(data: ByteArray, offset: Int, limit: Int): Int? {
        if (limit - offset < 9) return null
        if (data[offset] != 0.toByte() || data[offset + 1] != 0.toByte() || data[offset + 2] != 1.toByte()) return null
        val streamId = data[offset + 3].toInt() and 0xFF
        if (streamId != 0xFD) return null
        val flags2 = data[offset + 7].toInt() and 0xFF
        val pesExtensionFlag = (flags2 and 0x01) != 0
        if (!pesExtensionFlag) return null
        val headerDataLen = data[offset + 8].toInt() and 0xFF
        val headerEnd = minOf(limit, offset + 9 + headerDataLen)

        var pos = offset + 9
        val ptsDtsFlags = (flags2 ushr 6) and 0x03
        if (ptsDtsFlags == 0x02) pos += 5 else if (ptsDtsFlags == 0x03) pos += 10
        if ((flags2 and 0x20) != 0) pos += 6 // ESCR
        if ((flags2 and 0x10) != 0) pos += 3 // ES_rate
        if ((flags2 and 0x08) != 0) pos += 1 // DSM_trick_mode
        if ((flags2 and 0x04) != 0) pos += 1 // additional_copy_info
        if ((flags2 and 0x02) != 0) pos += 2 // PES_CRC
        if (pos >= headerEnd) return null

        val extFlags = data[pos++].toInt() and 0xFF
        if ((extFlags and 0x80) != 0) pos += 16 // PES_private_data
        if ((extFlags and 0x40) != 0) { // pack_header_field
            if (pos >= headerEnd) return null
            val packLen = data[pos++].toInt() and 0xFF
            pos += packLen
        }
        if ((extFlags and 0x20) != 0) pos += 2 // program_packet_sequence_counter
        if ((extFlags and 0x10) != 0) pos += 2 // P-STD_buffer
        if ((extFlags and 0x01) == 0) return null // PES_extension_flag_2
        if (pos + 2 > headerEnd) return null

        val extFieldLen = data[pos++].toInt() and 0x7F
        if (extFieldLen < 1 || pos >= headerEnd) return null
        val extByte = data[pos].toInt() and 0xFF
        // bit 7 == 0 表示 stream_id_extension_flag 生效，低 7 位即 stream_id_extension
        return if ((extByte and 0x80) == 0) (extByte and 0x7F) else null
    }

    internal data class HdmvLpcmHeader(
        val payloadBytes: Int,
        val channelCount: Int,
        val sampleRate: Int,
        val bitsPerSample: Int,
    )

    /** 解析蓝光 HDMV LPCM（0x80）PES 载荷起始的 4 字节头。 */
    fun parseHdmvLpcmHeader(data: ByteArray, offset: Int, limit: Int): HdmvLpcmHeader? {
        if (limit - offset < 4) return null
        val payloadBytes = ((data[offset].toInt() and 0xFF) shl 8) or (data[offset + 1].toInt() and 0xFF)
        val b2 = data[offset + 2].toInt() and 0xFF
        val b3 = data[offset + 3].toInt() and 0xFF
        val channelCode = (b2 ushr 4) and 0x0F
        val freqCode = b2 and 0x0F
        val bitsCode = (b3 ushr 6) and 0x03

        val channelCount = when (channelCode) {
            1 -> 1
            3 -> 2
            4, 5 -> 3
            6, 7 -> 4
            8 -> 5
            9 -> 6
            10 -> 7
            11 -> 8
            else -> return null
        }
        val sampleRate = when (freqCode) {
            1 -> 48_000
            4 -> 96_000
            5 -> 192_000
            else -> return null
        }
        val bitsPerSample = when (bitsCode) {
            1 -> 16
            2 -> 20
            3 -> 24
            else -> return null
        }
        return HdmvLpcmHeader(payloadBytes, channelCount, sampleRate, bitsPerSample)
    }

    /**
     * 将蓝光 HDMV LPCM 大端采样（16-bit 或 20/24-bit 3字节打包）转为标准小端 PCM 16-bit。
     * 注意：蓝光 LPCM 对奇数声道在尾部填充了 1 个静音通道，需按有效 channelCount 剔除填充声道。
     */
    fun convertHdmvLpcmToPcm16Le(
        src: ByteArray,
        srcOffset: Int,
        srcLength: Int,
        channelCount: Int,
        bitsPerSample: Int,
    ): ByteArray {
        val bytesPerSampleIn = if (bitsPerSample == 16) 2 else 3
        val codedChannels = if (channelCount % 2 == 1) channelCount + 1 else channelCount
        val inFrameBytes = codedChannels * bytesPerSampleIn
        if (inFrameBytes <= 0 || srcLength < inFrameBytes) return ByteArray(0)
        val frames = srcLength / inFrameBytes
        val out = ByteArray(frames * channelCount * 2)
        var inPos = srcOffset
        var outPos = 0
        for (f in 0 until frames) {
            for (ch in 0 until codedChannels) {
                if (ch < channelCount) {
                    // 大端 16-bit（[hi, lo]）或大端 20/24-bit（[hi, mid, lo] 取高 16 位）→ 小端 16-bit（[lo, hi]）
                    val hi = src[inPos]
                    val lo = src[inPos + 1]
                    out[outPos++] = lo
                    out[outPos++] = hi
                }
                inPos += bytesPerSampleIn
            }
        }
        return out
    }
}

/**
 * 蓝光交错子流 PES 过滤器：
 * 蓝光 0x83 (TrueHD+AC3)、0x84 (E-AC3)、0x85/0x86 (DTS-HD) 在同一 PID 中通过 PES stream_id=0xFD 的
 * stream_id_extension 交错携带核心流与扩展子流。此类在 TsPayloadReader 层按 PUSI 过滤非目标子流，
 * 只向底层 PesReader(Ac3Reader/DtsReader) 投喂纯净核心流，彻底消除杂音、倍速或解码失败。
 */
internal class BlurayPesSubstreamFilterReader(
    private val delegate: TsPayloadReader,
    private val allowedExtension: Int,
) : TsPayloadReader {
    private var acceptCurrentPes = true

    override fun init(
        timestampAdjuster: TimestampAdjuster,
        extractorOutput: ExtractorOutput,
        idGenerator: TsPayloadReader.TrackIdGenerator,
    ) {
        delegate.init(timestampAdjuster, extractorOutput, idGenerator)
    }

    override fun seek() {
        acceptCurrentPes = true
        delegate.seek()
    }

    override fun consume(data: ParsableByteArray, flags: Int) {
        val isPusi = (flags and TsPayloadReader.FLAG_PAYLOAD_UNIT_START_INDICATOR) != 0
        if (isPusi) {
            val ext = BlurayTsAudioUtil.parsePesStreamIdExtension(data.data, data.position, data.limit())
            acceptCurrentPes = ext == null || ext == allowedExtension
        }
        if (acceptCurrentPes) {
            delegate.consume(data, flags)
        } else {
            data.setPosition(data.limit())
        }
    }
}

/**
 * 蓝光 HDMV LPCM（stream_type = 0x80）音频流读取器：
 * 剥离每个 PES 包开头的 4 字节 HDMV LPCM 头并将大端 16/20/24-bit 转为小端 PCM 16-bit 产出。
 */
internal class BlurayLpcmReader(
    private val language: String?,
    private val roleFlags: Int,
) : ElementaryStreamReader {
    private var trackId: String = ""
    private var output: TrackOutput? = null
    private var currentFormat: Format? = null
    private var headerParsedForPacket = false
    private val headerScratch = ByteArray(4)
    private var headerScratchPos = 0
    private var packetTimeUs: Long = C.TIME_UNSET
    private var channelCount = 0
    private var sampleRate = 0
    private var bitsPerSample = 0
    private val frameRemainder = ByteArray(24) // 最大 8ch * 3B = 24B
    private var remainderSize = 0
    private val scratchOut = ParsableByteArray()

    override fun seek() {
        headerParsedForPacket = false
        headerScratchPos = 0
        packetTimeUs = C.TIME_UNSET
        remainderSize = 0
    }

    override fun createTracks(extractorOutput: ExtractorOutput, idGenerator: TsPayloadReader.TrackIdGenerator) {
        idGenerator.generateNewId()
        trackId = idGenerator.formatId
        output = extractorOutput.track(idGenerator.trackId, C.TRACK_TYPE_AUDIO)
    }

    override fun packetStarted(pesTimeUs: Long, flags: Int) {
        headerParsedForPacket = false
        headerScratchPos = 0
        remainderSize = 0
        if (pesTimeUs != C.TIME_UNSET) packetTimeUs = pesTimeUs
    }

    override fun consume(data: ParsableByteArray) {
        val track = output ?: return
        while (data.bytesLeft() > 0) {
            if (!headerParsedForPacket) {
                val need = 4 - headerScratchPos
                val take = minOf(need, data.bytesLeft())
                data.readBytes(headerScratch, headerScratchPos, take)
                headerScratchPos += take
                if (headerScratchPos < 4) return
                val hdr = BlurayTsAudioUtil.parseHdmvLpcmHeader(headerScratch, 0, 4)
                if (hdr == null) {
                    data.setPosition(data.limit())
                    return
                }
                headerParsedForPacket = true
                if (currentFormat == null || channelCount != hdr.channelCount || sampleRate != hdr.sampleRate || bitsPerSample != hdr.bitsPerSample) {
                    channelCount = hdr.channelCount
                    sampleRate = hdr.sampleRate
                    bitsPerSample = hdr.bitsPerSample
                    val fmt = Format.Builder()
                        .setId(trackId)
                        .setContainerMimeType(MimeTypes.VIDEO_MP2T)
                        .setSampleMimeType(MimeTypes.AUDIO_RAW)
                        .setChannelCount(channelCount)
                        .setSampleRate(sampleRate)
                        .setPcmEncoding(C.ENCODING_PCM_16BIT)
                        .setLanguage(language)
                        .setRoleFlags(roleFlags)
                        .build()
                    currentFormat = fmt
                    track.format(fmt)
                }
            }
            if (data.bytesLeft() <= 0 || channelCount <= 0 || sampleRate <= 0) return

            val bytesPerSampleIn = if (bitsPerSample == 16) 2 else 3
            val codedChannels = if (channelCount % 2 == 1) channelCount + 1 else channelCount
            val inFrameBytes = codedChannels * bytesPerSampleIn
            val avail = data.bytesLeft()
            val combined = ByteArray(remainderSize + avail)
            if (remainderSize > 0) System.arraycopy(frameRemainder, 0, combined, 0, remainderSize)
            data.readBytes(combined, remainderSize, avail)

            val fullFrames = combined.size / inFrameBytes
            val consumed = fullFrames * inFrameBytes
            remainderSize = combined.size - consumed
            if (remainderSize > 0 && remainderSize <= frameRemainder.size) {
                System.arraycopy(combined, consumed, frameRemainder, 0, remainderSize)
            } else {
                remainderSize = 0
            }
            if (fullFrames > 0) {
                val pcm16 = BlurayTsAudioUtil.convertHdmvLpcmToPcm16Le(combined, 0, consumed, channelCount, bitsPerSample)
                if (pcm16.isNotEmpty()) {
                    scratchOut.reset(pcm16)
                    track.sampleData(scratchOut, pcm16.size)
                    val pts = if (packetTimeUs != C.TIME_UNSET) packetTimeUs else 0L
                    track.sampleMetadata(pts, C.BUFFER_FLAG_KEY_FRAME, pcm16.size, 0, null)
                    if (packetTimeUs != C.TIME_UNSET) {
                        packetTimeUs += (fullFrames.toLong() * 1_000_000L) / sampleRate
                    }
                }
            }
        }
    }

    override fun packetFinished(isEndOfInput: Boolean) {
        headerParsedForPacket = false
        headerScratchPos = 0
        remainderSize = 0
    }
}

/**
 * 蓝光专用 TsPayloadReader.Factory：
 * 补齐 Media3 原生 DefaultTsPayloadReaderFactory 在蓝光 BDMV .m2ts 中缺失或误判的全部音轨流类型
 * （0x80 LPCM、0x82 DTS、0x83 TrueHD+AC3 Core、0x84 Blu-ray E-AC3、0x85 DTS-HD HR、0x86 DTS-HD MA、0xA1/0xA2 副音轨），
 * 其余视频/音频/字幕类型继续委派给 Media3 默认实现。
 */
internal class BlurayTsPayloadReaderFactory(
    private val dvCoordinator: BlurayDvSessionCoordinator? = null,
) : TsPayloadReader.Factory {
    private val delegate = DefaultTsPayloadReaderFactory(
        DefaultTsPayloadReaderFactory.FLAG_ENABLE_HDMV_DTS_AUDIO_STREAMS,
    )
    private var hevcVideoTrackCount = 0

    override fun createInitialPayloadReaders(): SparseArray<TsPayloadReader> =
        delegate.createInitialPayloadReaders()

    override fun createPayloadReader(streamType: Int, esInfo: TsPayloadReader.EsInfo): TsPayloadReader? {
        val lang = esInfo.language
        val role = esInfo.roleFlags
        if (dvCoordinator != null) {
            if (streamType == TsExtractor.TS_STREAM_TYPE_H265) {
                hevcVideoTrackCount++
                if (hevcVideoTrackCount == 1) {
                    val blReader = delegate.createPayloadReader(streamType, esInfo) ?: return null
                    return BlurayDvBlWrapperReader(blReader, dvCoordinator)
                }
                Log.i("FreedeskIso", "PMT video streamType=0x24 #2 (Blu-ray DV EL/RPU)")
                return PesReader(BlurayDvElElementaryReader(dvCoordinator))
            }
            if (streamType == 0x06 && BlurayDvDescriptorUtil.hasDolbyVisionDescriptor(esInfo.descriptorBytes)) {
                Log.i("FreedeskIso", "PMT private streamType=0x06 (Blu-ray DV EL/RPU)")
                return PesReader(BlurayDvElElementaryReader(dvCoordinator))
            }
        }
        return when (streamType) {
            BlurayTsAudioUtil.STREAM_TYPE_HDMV_LPCM -> {
                Log.i("FreedeskIso", "PMT audio streamType=0x80 (HDMV LPCM) lang=${lang.orEmpty()}")
                PesReader(BlurayLpcmReader(lang, role))
            }
            BlurayTsAudioUtil.STREAM_TYPE_TRUEHD -> {
                Log.i("FreedeskIso", "PMT audio streamType=0x83 (Dolby TrueHD -> AC-3 Core) lang=${lang.orEmpty()}")
                BlurayPesSubstreamFilterReader(
                    delegate = PesReader(Ac3Reader(lang, role, MimeTypes.VIDEO_MP2T)),
                    allowedExtension = BlurayTsAudioUtil.PES_EXT_AC3_CORE_IN_TRUEHD,
                )
            }
            BlurayTsAudioUtil.STREAM_TYPE_BLURAY_EAC3 -> {
                Log.i("FreedeskIso", "PMT audio streamType=0x84 (Blu-ray E-AC3) lang=${lang.orEmpty()}")
                BlurayPesSubstreamFilterReader(
                    delegate = PesReader(Ac3Reader(lang, role, MimeTypes.VIDEO_MP2T)),
                    allowedExtension = BlurayTsAudioUtil.PES_EXT_CORE,
                )
            }
            BlurayTsAudioUtil.STREAM_TYPE_DTS_HD_HR,
            BlurayTsAudioUtil.STREAM_TYPE_DTS_HD_MA -> {
                val label = if (streamType == BlurayTsAudioUtil.STREAM_TYPE_DTS_HD_MA) "DTS-HD MA" else "DTS-HD HR"
                Log.i("FreedeskIso", "PMT audio streamType=0x${streamType.toString(16)} ($label -> DTS Core) lang=${lang.orEmpty()}")
                BlurayPesSubstreamFilterReader(
                    delegate = PesReader(DtsReader(lang, role, 4096, MimeTypes.VIDEO_MP2T)),
                    allowedExtension = BlurayTsAudioUtil.PES_EXT_CORE,
                )
            }
            BlurayTsAudioUtil.STREAM_TYPE_SECONDARY_EAC3 -> {
                Log.i("FreedeskIso", "PMT audio streamType=0xA1 (Secondary E-AC3) lang=${lang.orEmpty()}")
                PesReader(Ac3Reader(lang, role, MimeTypes.VIDEO_MP2T))
            }
            BlurayTsAudioUtil.STREAM_TYPE_SECONDARY_DTS -> {
                Log.i("FreedeskIso", "PMT audio streamType=0xA2 (Secondary DTS) lang=${lang.orEmpty()}")
                PesReader(DtsReader(lang, role, 4096, MimeTypes.VIDEO_MP2T))
            }
            else -> delegate.createPayloadReader(streamType, esInfo)
        }
    }
}

/** 构造蓝光 ISO / M2TS 专用 ExtractorsFactory：蓝光 TsExtractor 置顶（含双轨 DV RPU 合流），后接默认提取器以兼容内嵌 MKV/MP4 的 ISO。 */
internal fun buildBlurayExtractorsFactory(
    dvConfigProvider: (() -> DolbyVisionInterceptConfig)? = null,
): ExtractorsFactory {
    val baseFallback: ExtractorsFactory = if (dvConfigProvider != null) {
        DolbyVisionExtractorsFactory(DefaultExtractorsFactory(), dvConfigProvider)
    } else {
        DefaultExtractorsFactory()
    }
    return ExtractorsFactory {
        val coordinator = dvConfigProvider?.let { BlurayDvSessionCoordinator(it()) }
        val blurayTs = TsExtractor(
            TsExtractor.MODE_SINGLE_PMT,
            TimestampAdjuster(0),
            BlurayTsPayloadReaderFactory(coordinator),
            4 * 1024 * 1024,
        )
        val others = baseFallback.createExtractors().filterNot { it is TsExtractor }
        (listOf<Extractor>(blurayTs) + others).toTypedArray()
    }
}
