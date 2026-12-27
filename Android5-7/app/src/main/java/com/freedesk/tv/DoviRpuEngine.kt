@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package com.freedesk.tv

import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReferenceArray
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.pow

/** JNI 桥接声明（对应 native/dovi-rpu/src/lib.rs，已由 runtime-abi-rules.pro 保护防 R8 混淆）。 */
internal object DoviRpuNative {
    const val FLAG_DO_PROBE = 0x01
    const val FLAG_CONVERT_P7_TO_81 = 0x02
    const val FLAG_REMOVE_L5 = 0x04
    const val FLAG_EXTRACT_L1 = 0x08
    const val FLAG_SNOOP_L1_ONLY = 0x10

    const val ROUTE_PASSTHROUGH_P7 = 0
    const val ROUTE_CONVERT_P7_TO_81 = 1
    const val ROUTE_STRIP_TO_HDR10_BL = 2
    const val ROUTE_STRIP_WITH_L1_FOR_SDR = 3

    const val STATUS_SAW_RPU = 0x01
    const val STATUS_SAW_EL = 0x02
    const val STATUS_RPU_CONVERTED = 0x04
    const val STATUS_RPU_CONVERT_FAILED = 0x08
    const val STATUS_EXTRACTED_L1 = 0x10
    const val STATUS_PASSTHROUGH = 0x20

    @JvmStatic
    external fun nativeGetVersion(): String?

    @JvmStatic
    external fun nativeProbeRpu(data: ByteArray, offset: Int, length: Int): Int

    @JvmStatic
    external fun nativeConvertP7ToP81(data: ByteArray, offset: Int, length: Int, removeL5: Boolean): ByteArray?

    @JvmStatic
    external fun nativeExtractL1Pq(data: ByteArray, offset: Int, length: Int, outL1: IntArray): Boolean

    @JvmStatic
    external fun nativeTransformRpuDirect(
        inBuf: java.nio.ByteBuffer,
        inLen: Int,
        flags: Int,
        outBuf: java.nio.ByteBuffer,
        outMeta: IntArray,
    ): Int

    @JvmStatic
    external fun nativeProcessHvccFrameDirect(
        inBuf: java.nio.ByteBuffer,
        inLen: Int,
        routeMode: Int,
        flags: Int,
        outBuf: java.nio.ByteBuffer,
        outMeta: IntArray,
    ): Int
}

/** RPU 头探查结果（纯 Kotlin 值对象）。 */
internal data class RpuProbeResult(
    val valid: Boolean,
    val profile: Int,
    val isFel: Boolean,
    val hasCm40: Boolean,
    val hasL5: Boolean,
)

internal fun decodeRpuProbeFlags(flags: Int): RpuProbeResult {
    if ((flags and 0x01) == 0) {
        return RpuProbeResult(valid = false, profile = -1, isFel = false, hasCm40 = false, hasL5 = false)
    }
    return RpuProbeResult(
        valid = true,
        profile = (flags ushr 1) and 0x0F,
        isFel = (flags and 0x20) != 0,
        hasCm40 = (flags and 0x40) != 0,
        hasL5 = (flags and 0x80) != 0,
    )
}

/** 单次 Parse 融合 RPU 变换结果（用于一次跨 JNI 完成 Probe + L1 + P7->P8.1 转换）。 */
internal data class FusedRpuResult(
    val probe: RpuProbeResult?,
    val convertedBytes: ByteArray?,
    val convertedLength: Int,
    val extractedL1: Boolean,
    val l1MinPq: Int,
    val l1MaxPq: Int,
    val l1AvgPq: Int,
)

/** RPU 转换后端接口（便于纯 JVM 单元测试注入 Mock，运行期默认使用 DoviRpuEngine）。 */
internal interface RpuTransformBackend {
    val isNativeAvailable: Boolean
    val version: String
    fun probeRpu(data: ByteArray, offset: Int, length: Int): RpuProbeResult
    fun convertP7ToP81(data: ByteArray, offset: Int, length: Int, removeL5: Boolean): ByteArray?
    fun extractL1Pq(data: ByteArray, offset: Int, length: Int, outL1: IntArray): Boolean

    /** 默认委托回单步接口（兼容纯 JVM Mock）；真实 DoviRpuEngine 覆写为单次 DirectByteBuffer JNI 融合调用。 */
    fun transformRpuFused(
        data: ByteArray,
        offset: Int,
        length: Int,
        needProbe: Boolean,
        convertTo81: Boolean,
        removeL5: Boolean,
        extractL1: Boolean,
        outConvertedScratch: ByteArray? = null,
    ): FusedRpuResult {
        val probe = if (needProbe) probeRpu(data, offset, length) else null
        var extracted = false
        var minPq = 0
        var maxPq = 0
        var avgPq = 0
        if (extractL1) {
            val l1 = IntArray(3)
            if (extractL1Pq(data, offset, length, l1)) {
                extracted = true
                minPq = l1[0]
                maxPq = l1[1]
                avgPq = l1[2]
            }
        }
        val converted = if (convertTo81) convertP7ToP81(data, offset, length, removeL5) else null
        return FusedRpuResult(
            probe = probe,
            convertedBytes = converted,
            convertedLength = converted?.size ?: 0,
            extractedL1 = extracted,
            l1MinPq = minPq,
            l1MaxPq = maxPq,
            l1AvgPq = avgPq,
        )
    }

    /** 整帧 HVCC 原生融合入口（默认返回 null 走纯 Kotlin 实现，真实 DoviRpuEngine 覆写为单次 DirectByteBuffer JNI）。 */
    fun processHvccFrameFused(
        input: ByteArray,
        offset: Int,
        length: Int,
        route: DolbyVisionP7Route,
        removeL5: Boolean,
        needProbe: Boolean,
        snoopL1Only: Boolean,
        outScratch: ByteArray,
        outHolder: Array<ByteArray>,
    ): HevcDvBitStream.HvccProcessStats? = null
}

internal const val DV_TIME_UNSET: Long = Long.MIN_VALUE + 1L

/** 单次播放的杜比视界拦截会话参数（纯 Kotlin，无 Media3 依赖，便于纯 JVM 单测）。 */
internal data class DolbyVisionInterceptConfig(
    val mediaId: String,
    val route: DolbyVisionP7Route,
    val removeL5: Boolean,
    val snoopL1ForSingleLayer: Boolean,
    val backend: RpuTransformBackend = DoviRpuEngine,
    val l1Queue: DynamicL1MetadataQueue = DvDynamicL1Bus.queue,
    val onCircuitBreak: (String) -> Unit = {},
)

/**
 * 纯 Kotlin 单轨双层杜比帧处理器（处理 HVCC 帧改写、EL 剥离、L1 提取、首帧探查与连续 5 帧熔断）。
 * 由 DolbyVisionVideoTrackOutput 委托调用，同时可在纯 JVM 单测中直接完整测试。
 */
internal class DvSingleTrackProcessor(
    private val config: DolbyVisionInterceptConfig,
) {
    private var probedRpu = false
    private var consecutiveFailures = 0
    private var circuitBrokenNotified = false
    private var convertedFrames = 0L
    private var outScratch = ByteArray(0)
    private val outHolder = arrayOf(ByteArray(0))

    fun resetForFormat() {
        probedRpu = false
        consecutiveFailures = 0
    }

    fun onSeek() {
        config.l1Queue.clear()
    }

    fun processFrame(
        input: ByteArray,
        offset: Int,
        length: Int,
        timeUs: Long,
        snoopL1Only: Boolean,
        isEncrypted: Boolean,
    ): Pair<ByteArray, Int> {
        if (isEncrypted) {
            return input.copyOfRange(offset, offset + length) to length
        }
        val stats = HevcDvBitStream.processHvccAccessUnit(
            input = input,
            offset = offset,
            length = length,
            route = config.route,
            removeL5 = config.removeL5,
            needProbe = !probedRpu,
            snoopL1Only = snoopL1Only,
            backend = config.backend,
            outScratch = outScratch,
            outHolder = outHolder,
        )
        outScratch = outHolder[0]

        val probe = stats.probe
        if (probe != null && probe.valid) {
            probedRpu = true
            val layer = when {
                probe.profile == 7 && probe.isFel -> DolbyVisionLayerType.P7_FEL
                probe.profile == 7 -> DolbyVisionLayerType.P7_MEL
                else -> DolbyVisionLayerType.SINGLE
            }
            DvRuntimeTracker.update {
                it.copy(
                    sourceProfile = if (probe.profile > 0) probe.profile else it.sourceProfile,
                    layerType = layer,
                    hasCm40 = probe.hasCm40,
                    hasL5 = probe.hasL5,
                )
            }
        } else if (!probedRpu && stats.sawEl && !config.backend.isNativeAvailable) {
            probedRpu = true
            DvRuntimeTracker.update { it.copy(sourceProfile = 7, layerType = DolbyVisionLayerType.P7_MEL) }
        }

        if (stats.extractedL1) {
            config.l1Queue.offer(timeUs, stats.l1MinPq, stats.l1MaxPq, stats.l1AvgPq)
            val maxNits = pq12BitToNits(stats.l1MaxPq)
            DvRuntimeTracker.update { it.copy(latestL1MaxNits = maxNits, dynamicL1Active = true) }
        }

        if (stats.rpuConverted) {
            consecutiveFailures = 0
            convertedFrames++
            if (convertedFrames == 1L || convertedFrames % 24L == 0L) {
                val count = convertedFrames
                DvRuntimeTracker.update { it.copy(convertedFrames = count) }
            }
        } else if (stats.rpuConvertFailed) {
            consecutiveFailures++
            val failCount = consecutiveFailures
            DvRuntimeTracker.update { it.copy(rpuFailures = it.rpuFailures + 1) }
            if (failCount >= RPU_FAILURE_CIRCUIT_THRESHOLD && !circuitBrokenNotified) {
                circuitBrokenNotified = true
                DvRuntimeTracker.update { it.copy(circuitBroken = true) }
                config.onCircuitBreak("连续 $failCount 帧 RPU 转译失败")
            }
        }
        return outScratch to stats.outputLength
    }

    companion object {
        const val RPU_FAILURE_CIRCUIT_THRESHOLD = 5
    }
}

/** 蓝光双轨 BL 输出抽象（纯 Kotlin，使合流核心逻辑脱离 Media3 TrackOutput 可纯 JVM 单测）。 */
internal interface BlurayBlFrameSink {
    fun onUpgradeToDvP81()
    fun emitFrame(bytes: ByteArray, timeUs: Long, flags: Int)
}

/** 蓝光 TS 私有流/增强层 Dolby Vision PMT 描述符识别工具（纯 Kotlin 可单测）。 */
internal object BlurayDvDescriptorUtil {
    private const val DESCRIPTOR_TAG_REGISTRATION = 0x05
    private const val DESCRIPTOR_TAG_DOVI_VIDEO_STREAM = 0xB0

    fun hasDolbyVisionDescriptor(descriptorBytes: ByteArray?): Boolean {
        val bytes = descriptorBytes ?: return false
        var pos = 0
        while (pos + 2 <= bytes.size) {
            val tag = bytes[pos].toInt() and 0xFF
            val len = bytes[pos + 1].toInt() and 0xFF
            val payloadStart = pos + 2
            val next = payloadStart + len
            if (next > bytes.size) break
            if (tag == DESCRIPTOR_TAG_DOVI_VIDEO_STREAM && len >= 4) return true
            if (tag == DESCRIPTOR_TAG_REGISTRATION && len >= 4) {
                if (bytes[payloadStart] == 'D'.code.toByte() &&
                    bytes[payloadStart + 1] == 'O'.code.toByte() &&
                    bytes[payloadStart + 2] == 'V'.code.toByte() &&
                    bytes[payloadStart + 3] == 'I'.code.toByte()
                ) return true
            }
            pos = next
        }
        return false
    }
}

/** 蓝光 EL 增强层纯 Kotlin Annex-B RPU 增量抽取器（只抽 NALU 62，瞬时跳过 EL 图像数据）。 */
internal class BlurayElAnnexBParser(
    private val onRpu: (ptsUs: Long, rpuNalu: ByteArray) -> Unit,
) {
    private enum class ParseState { SKIP_NALU, WAIT_HEADER, COLLECT_RPU }

    private var state = ParseState.SKIP_NALU
    private var currentPtsUs = DV_TIME_UNSET
    private var zeroRun = 0
    private var rpuBuf = ByteArray(1024)
    private var rpuLen = 0
    private var pendingZeros = 0

    fun reset() {
        state = ParseState.SKIP_NALU
        currentPtsUs = DV_TIME_UNSET
        zeroRun = 0
        rpuLen = 0
        pendingZeros = 0
    }

    fun packetStarted(pesTimeUs: Long) {
        flush()
        state = ParseState.SKIP_NALU
        zeroRun = 0
        pendingZeros = 0
        if (pesTimeUs != DV_TIME_UNSET) currentPtsUs = pesTimeUs
    }

    fun consume(raw: ByteArray, startOffset: Int, limit: Int) {
        var pos = startOffset
        while (pos < limit) {
            val b = raw[pos++]
            val u = b.toInt() and 0xFF
            when (state) {
                ParseState.SKIP_NALU -> {
                    if (u == 0) zeroRun++
                    else if (u == 1 && zeroRun >= 2) {
                        zeroRun = 0
                        state = ParseState.WAIT_HEADER
                    } else zeroRun = 0
                }
                ParseState.WAIT_HEADER -> {
                    if (HevcDvBitStream.hevcNaluType(b) == HevcDvBitStream.NALU_TYPE_RPU) {
                        rpuLen = 0
                        pendingZeros = 0
                        appendByte(b)
                        state = ParseState.COLLECT_RPU
                    } else {
                        zeroRun = if (u == 0) 1 else 0
                        state = ParseState.SKIP_NALU
                    }
                }
                ParseState.COLLECT_RPU -> {
                    if (u == 0) {
                        pendingZeros++
                    } else if (u == 1 && pendingZeros >= 2) {
                        flush()
                        pendingZeros = 0
                        state = ParseState.WAIT_HEADER
                    } else {
                        if (pendingZeros > 0) {
                            repeat(pendingZeros) { appendByte(0) }
                            pendingZeros = 0
                        }
                        appendByte(b)
                    }
                }
            }
        }
    }

    fun packetFinished() {
        flush()
        state = ParseState.SKIP_NALU
        zeroRun = 0
        pendingZeros = 0
    }

    private fun appendByte(b: Byte) {
        if (rpuLen >= MAX_RPU_BYTES) return
        if (rpuLen >= rpuBuf.size) rpuBuf = rpuBuf.copyOf(minOf(MAX_RPU_BYTES, rpuBuf.size * 2))
        rpuBuf[rpuLen++] = b
    }

    private fun flush() {
        if (rpuLen >= 2) onRpu(currentPtsUs, rpuBuf.copyOf(rpuLen))
        rpuLen = 0
    }

    companion object {
        private const val MAX_RPU_BYTES = 16 * 1024
    }
}

/** 蓝光双轨（0x1011 BL + 0x1015 EL/RPU）纯 Kotlin 同步与合流协调器（100% 可纯 JVM 单测）。 */
internal class BlurayDvSessionCoordinator(
    private val config: DolbyVisionInterceptConfig,
) {
    private data class RpuSlot(val ptsUs: Long, val rpuNalu: ByteArray)
    private data class PendingBlFrame(
        val blBytes: ByteArray,
        val timeUs: Long,
        val flags: Int,
        val sink: BlurayBlFrameSink,
    )

    private val rpuRing = ArrayDeque<RpuSlot>(RPU_RING_CAPACITY)
    private val pendingBl = ArrayDeque<PendingBlFrame>(MAX_PENDING_BL_FRAMES + 1)

    var elTrackRegistered: Boolean = false
        private set
    var bypassed: Boolean = false
        private set
    var matchedFrames: Long = 0L
        private set

    private var upgradedFormatEmitted = false
    private var probedRpu = false
    private var unmatchedBlStreak = 0
    private var consecutiveFailures = 0
    private var circuitBrokenNotified = false
    private val l1Buf = IntArray(3)
    private var rpuOutScratch = ByteArray(4096)
    private var mergeOutScratch = ByteArray(0)

    fun registerElTrack() {
        elTrackRegistered = true
        bypassed = false
    }

    fun onBlFormatReset() {
        upgradedFormatEmitted = false
    }

    fun onSeek() {
        rpuRing.clear()
        pendingBl.clear()
        unmatchedBlStreak = 0
        config.l1Queue.clear()
    }

    fun offerElRpu(ptsUs: Long, rpuNalu: ByteArray) {
        if (bypassed || rpuNalu.size < 2 || ptsUs == DV_TIME_UNSET) return
        while (rpuRing.size >= RPU_RING_CAPACITY) rpuRing.removeFirst()
        rpuRing.addLast(RpuSlot(ptsUs, rpuNalu))
        drainMatchedPendingBl()
    }

    fun onBlFrame(blBytes: ByteArray, timeUs: Long, flags: Int, sink: BlurayBlFrameSink) {
        if (!elTrackRegistered || bypassed) {
            sink.emitFrame(blBytes, timeUs, flags)
            return
        }
        val matched = takeMatchingRpu(timeUs)
        if (matched != null) {
            while (pendingBl.isNotEmpty()) {
                val head = pendingBl.removeFirst()
                val headRpu = takeMatchingRpu(head.timeUs)
                if (headRpu != null) emitMergedBl(head.blBytes, head.timeUs, head.flags, head.sink, headRpu)
                else head.sink.emitFrame(head.blBytes, head.timeUs, head.flags)
            }
            emitMergedBl(blBytes, timeUs, flags, sink, matched)
            return
        }

        pendingBl.addLast(PendingBlFrame(blBytes.copyOf(), timeUs, flags, sink))
        while (pendingBl.size > MAX_PENDING_BL_FRAMES) {
            val oldest = pendingBl.removeFirst()
            val retryRpu = takeMatchingRpu(oldest.timeUs)
            if (retryRpu != null) {
                emitMergedBl(oldest.blBytes, oldest.timeUs, oldest.flags, oldest.sink, retryRpu)
            } else {
                oldest.sink.emitFrame(oldest.blBytes, oldest.timeUs, oldest.flags)
                unmatchedBlStreak++
                if (matchedFrames == 0L && unmatchedBlStreak >= NO_EL_BYPASS_THRESHOLD) {
                    bypassed = true
                    while (pendingBl.isNotEmpty()) {
                        val h = pendingBl.removeFirst()
                        h.sink.emitFrame(h.blBytes, h.timeUs, h.flags)
                    }
                    return
                }
            }
        }
    }

    private fun drainMatchedPendingBl() {
        while (pendingBl.isNotEmpty()) {
            val head = pendingBl.first()
            val rpu = takeMatchingRpu(head.timeUs) ?: break
            pendingBl.removeFirst()
            emitMergedBl(head.blBytes, head.timeUs, head.flags, head.sink, rpu)
        }
    }

    private fun takeMatchingRpu(blPtsUs: Long): ByteArray? {
        if (rpuRing.isEmpty() || blPtsUs == DV_TIME_UNSET) return null
        while (rpuRing.isNotEmpty() && rpuRing.first().ptsUs < blPtsUs - STALE_RPU_WINDOW_US) {
            rpuRing.removeFirst()
        }
        var bestIdx = -1
        var bestDelta = Long.MAX_VALUE
        for (i in rpuRing.indices) {
            val delta = abs(rpuRing[i].ptsUs - blPtsUs)
            if (delta <= PTS_MATCH_TOLERANCE_US && delta < bestDelta) {
                bestDelta = delta
                bestIdx = i
            }
        }
        return if (bestIdx < 0) null else rpuRing.removeAt(bestIdx).rpuNalu
    }

    private fun emitMergedBl(
        blBytes: ByteArray,
        timeUs: Long,
        flags: Int,
        sink: BlurayBlFrameSink,
        rpuNalu: ByteArray,
    ) {
        unmatchedBlStreak = 0
        matchedFrames++
        val doProbe = !probedRpu
        if (doProbe) probedRpu = true
        val needConvert = config.route == DolbyVisionP7Route.CONVERT_P7_TO_P81
        val needL1 = config.route == DolbyVisionP7Route.STRIP_WITH_L1_FOR_SDR
        val fused = if (doProbe || needConvert || needL1) {
            config.backend.transformRpuFused(
                data = rpuNalu,
                offset = 0,
                length = rpuNalu.size,
                needProbe = doProbe,
                convertTo81 = needConvert,
                removeL5 = config.removeL5,
                extractL1 = needL1,
                outConvertedScratch = rpuOutScratch,
            )
        } else null

        if (doProbe) {
            val probe = fused?.probe
            val layer = if (probe != null && probe.valid && probe.isFel) DolbyVisionLayerType.P7_FEL else DolbyVisionLayerType.P7_MEL
            DvRuntimeTracker.update {
                it.copy(
                    mediaId = config.mediaId,
                    sourceProfile = 7,
                    layerType = layer,
                    hasCm40 = probe?.hasCm40 == true,
                    hasL5 = probe?.hasL5 == true,
                    activeRoute = config.route,
                    isDualTrackTs = true,
                )
            }
        }
        when (config.route) {
            DolbyVisionP7Route.CONVERT_P7_TO_P81 -> {
                val convBuf = fused?.convertedBytes
                val convLen = fused?.convertedLength ?: 0
                if (convBuf != null && convLen > 0) {
                    if (convBuf.size > rpuOutScratch.size) rpuOutScratch = convBuf
                    consecutiveFailures = 0
                    if (!upgradedFormatEmitted) {
                        upgradedFormatEmitted = true
                        sink.onUpgradeToDvP81()
                    }
                    val total = blBytes.size + 4 + convLen
                    if (mergeOutScratch.size != total) {
                        mergeOutScratch = ByteArray(total)
                    }
                    val combined = mergeOutScratch
                    System.arraycopy(blBytes, 0, combined, 0, blBytes.size)
                    combined[blBytes.size] = 0
                    combined[blBytes.size + 1] = 0
                    combined[blBytes.size + 2] = 0
                    combined[blBytes.size + 3] = 1
                    System.arraycopy(convBuf, 0, combined, blBytes.size + 4, convLen)
                    sink.emitFrame(combined, timeUs, flags)
                    if (matchedFrames == 1L || matchedFrames % 24L == 0L) {
                        val count = matchedFrames
                        DvRuntimeTracker.update { it.copy(convertedFrames = count) }
                    }
                    return
                } else {
                    consecutiveFailures++
                    val fails = consecutiveFailures
                    DvRuntimeTracker.update { it.copy(rpuFailures = it.rpuFailures + 1) }
                    if (fails >= DvSingleTrackProcessor.RPU_FAILURE_CIRCUIT_THRESHOLD && !circuitBrokenNotified) {
                        circuitBrokenNotified = true
                        DvRuntimeTracker.update { it.copy(circuitBroken = true) }
                        config.onCircuitBreak("蓝光双轨连续 $fails 帧 RPU 转译失败")
                    }
                }
            }
            DolbyVisionP7Route.STRIP_WITH_L1_FOR_SDR -> {
                if (fused != null && fused.extractedL1) {
                    config.l1Queue.offer(timeUs, fused.l1MinPq, fused.l1MaxPq, fused.l1AvgPq)
                    val maxNits = pq12BitToNits(fused.l1MaxPq)
                    DvRuntimeTracker.update { it.copy(latestL1MaxNits = maxNits, dynamicL1Active = true) }
                }
            }
            DolbyVisionP7Route.PASSTHROUGH_P7,
            DolbyVisionP7Route.STRIP_TO_HDR10_BL -> Unit
        }
        sink.emitFrame(blBytes, timeUs, flags)
    }

    companion object {
        const val RPU_RING_CAPACITY = 16
        const val MAX_PENDING_BL_FRAMES = 2
        const val PTS_MATCH_TOLERANCE_US = 2_000L
        const val STALE_RPU_WINDOW_US = 500_000L
        const val NO_EL_BYPASS_THRESHOLD = 30
    }
}

internal object DoviRpuEngine : RpuTransformBackend {
    private const val MAX_RPU_DIRECT_BYTES = 65_536
    private const val MAX_FRAME_DIRECT_BYTES = 16 * 1024 * 1024

    private class DirectWorkspace {
        val rpuIn: java.nio.ByteBuffer = java.nio.ByteBuffer.allocateDirect(MAX_RPU_DIRECT_BYTES)
        val rpuOut: java.nio.ByteBuffer = java.nio.ByteBuffer.allocateDirect(MAX_RPU_DIRECT_BYTES)
        var frameIn: java.nio.ByteBuffer = java.nio.ByteBuffer.allocateDirect(256 * 1024)
        var frameOut: java.nio.ByteBuffer = java.nio.ByteBuffer.allocateDirect(256 * 1024)
        val meta = IntArray(6)

        fun ensureFrameCapacity(inNeed: Int, outNeed: Int): Boolean {
            if (inNeed > MAX_FRAME_DIRECT_BYTES || outNeed > MAX_FRAME_DIRECT_BYTES) return false
            if (frameIn.capacity() < inNeed) {
                val cap = max(inNeed, frameIn.capacity() * 2).coerceAtMost(MAX_FRAME_DIRECT_BYTES)
                frameIn = java.nio.ByteBuffer.allocateDirect(cap)
            }
            if (frameOut.capacity() < outNeed) {
                val cap = max(outNeed, frameOut.capacity() * 2).coerceAtMost(MAX_FRAME_DIRECT_BYTES)
                frameOut = java.nio.ByteBuffer.allocateDirect(cap)
            }
            return true
        }
    }

    private val workspace = ThreadLocal<DirectWorkspace>()
    private fun localWorkspace(): DirectWorkspace =
        workspace.get() ?: DirectWorkspace().also { workspace.set(it) }

    override val isNativeAvailable: Boolean
    override val version: String

    init {
        val loaded = runCatching {
            System.loadLibrary("dovi_rpu")
            DoviRpuNative.nativeGetVersion()?.takeIf { it.isNotBlank() }
        }.getOrNull()
        isNativeAvailable = loaded != null
        version = loaded ?: "kotlin-strip-fallback"
    }

    override fun probeRpu(data: ByteArray, offset: Int, length: Int): RpuProbeResult {
        if (!isNativeAvailable || offset < 0 || length <= 0 || offset + length > data.size) {
            return RpuProbeResult(valid = false, profile = -1, isFel = false, hasCm40 = false, hasL5 = false)
        }
        return decodeRpuProbeFlags(runCatching { DoviRpuNative.nativeProbeRpu(data, offset, length) }.getOrDefault(0))
    }

    override fun convertP7ToP81(data: ByteArray, offset: Int, length: Int, removeL5: Boolean): ByteArray? {
        if (!isNativeAvailable || offset < 0 || length <= 0 || offset + length > data.size) return null
        return runCatching { DoviRpuNative.nativeConvertP7ToP81(data, offset, length, removeL5) }.getOrNull()
    }

    override fun extractL1Pq(data: ByteArray, offset: Int, length: Int, outL1: IntArray): Boolean {
        if (!isNativeAvailable || outL1.size < 3 || offset < 0 || length <= 0 || offset + length > data.size) return false
        return runCatching { DoviRpuNative.nativeExtractL1Pq(data, offset, length, outL1) }.getOrDefault(false)
    }

    override fun transformRpuFused(
        data: ByteArray,
        offset: Int,
        length: Int,
        needProbe: Boolean,
        convertTo81: Boolean,
        removeL5: Boolean,
        extractL1: Boolean,
        outConvertedScratch: ByteArray?,
    ): FusedRpuResult {
        if (!isNativeAvailable || offset < 0 || length <= 0 || offset + length > data.size || length > MAX_RPU_DIRECT_BYTES) {
            return FusedRpuResult(null, null, 0, false, 0, 0, 0)
        }
        val ws = localWorkspace()
        ws.rpuIn.clear()
        ws.rpuIn.put(data, offset, length)
        ws.rpuOut.clear()
        var flags = 0
        if (needProbe) flags = flags or DoviRpuNative.FLAG_DO_PROBE
        if (convertTo81) flags = flags or DoviRpuNative.FLAG_CONVERT_P7_TO_81
        if (removeL5) flags = flags or DoviRpuNative.FLAG_REMOVE_L5
        if (extractL1) flags = flags or DoviRpuNative.FLAG_EXTRACT_L1
        val rc = runCatching {
            DoviRpuNative.nativeTransformRpuDirect(ws.rpuIn, length, flags, ws.rpuOut, ws.meta)
        }.getOrDefault(-1)
        if (rc == -1) return FusedRpuResult(null, null, 0, false, 0, 0, 0)
        val probe = if (needProbe && ws.meta[1] != 0) decodeRpuProbeFlags(ws.meta[1]) else null
        val extracted = extractL1 && ws.meta[2] != 0
        val outLen = if (rc > 0) rc else 0
        var outArr: ByteArray? = null
        if (convertTo81 && outLen > 0) {
            val target = if (outConvertedScratch != null && outConvertedScratch.size >= outLen) outConvertedScratch else ByteArray(outLen)
            ws.rpuOut.position(0)
            ws.rpuOut.get(target, 0, outLen)
            outArr = target
        }
        return FusedRpuResult(
            probe = probe,
            convertedBytes = outArr,
            convertedLength = outLen,
            extractedL1 = extracted,
            l1MinPq = ws.meta[3],
            l1MaxPq = ws.meta[4],
            l1AvgPq = ws.meta[5],
        )
    }

    override fun processHvccFrameFused(
        input: ByteArray,
        offset: Int,
        length: Int,
        route: DolbyVisionP7Route,
        removeL5: Boolean,
        needProbe: Boolean,
        snoopL1Only: Boolean,
        outScratch: ByteArray,
        outHolder: Array<ByteArray>,
    ): HevcDvBitStream.HvccProcessStats? {
        if (!isNativeAvailable || offset < 0 || length <= 0 || offset + length > input.size) return null
        val ws = localWorkspace()
        val outNeed = (length + 2048).coerceAtMost(MAX_FRAME_DIRECT_BYTES)
        if (!ws.ensureFrameCapacity(length, outNeed)) return null
        ws.frameIn.clear()
        ws.frameIn.put(input, offset, length)
        ws.frameOut.clear()
        val routeMode = when (route) {
            DolbyVisionP7Route.PASSTHROUGH_P7 -> DoviRpuNative.ROUTE_PASSTHROUGH_P7
            DolbyVisionP7Route.CONVERT_P7_TO_P81 -> DoviRpuNative.ROUTE_CONVERT_P7_TO_81
            DolbyVisionP7Route.STRIP_TO_HDR10_BL -> DoviRpuNative.ROUTE_STRIP_TO_HDR10_BL
            DolbyVisionP7Route.STRIP_WITH_L1_FOR_SDR -> DoviRpuNative.ROUTE_STRIP_WITH_L1_FOR_SDR
        }
        var flags = 0
        if (needProbe) flags = flags or DoviRpuNative.FLAG_DO_PROBE
        if (removeL5) flags = flags or DoviRpuNative.FLAG_REMOVE_L5
        if (snoopL1Only) flags = flags or DoviRpuNative.FLAG_SNOOP_L1_ONLY
        val rc = runCatching {
            DoviRpuNative.nativeProcessHvccFrameDirect(ws.frameIn, length, routeMode, flags, ws.frameOut, ws.meta)
        }.getOrDefault(-1)
        if (rc < 0) return null
        val outLen = ws.meta[0]
        val status = ws.meta[1]
        val out = if (outScratch.size >= outLen) outScratch else ByteArray(max(outLen, outScratch.size * 2).coerceAtLeast(4096))
        if ((status and DoviRpuNative.STATUS_PASSTHROUGH) != 0) {
            System.arraycopy(input, offset, out, 0, outLen)
        } else if (outLen > 0) {
            ws.frameOut.position(0)
            ws.frameOut.get(out, 0, outLen)
        }
        outHolder[0] = out
        val probe = if (needProbe && ws.meta[2] != 0) decodeRpuProbeFlags(ws.meta[2]) else null
        return HevcDvBitStream.HvccProcessStats(
            outputLength = outLen,
            sawRpu = (status and DoviRpuNative.STATUS_SAW_RPU) != 0,
            sawEl = (status and DoviRpuNative.STATUS_SAW_EL) != 0,
            rpuConverted = (status and DoviRpuNative.STATUS_RPU_CONVERTED) != 0,
            rpuConvertFailed = (status and DoviRpuNative.STATUS_RPU_CONVERT_FAILED) != 0,
            probe = probe,
            extractedL1 = (status and DoviRpuNative.STATUS_EXTRACTED_L1) != 0,
            l1MinPq = ws.meta[3],
            l1MaxPq = ws.meta[4],
            l1AvgPq = ws.meta[5],
        )
    }
}

internal object HevcDvBitStream {
    const val NALU_TYPE_RPU = 62
    const val NALU_TYPE_EL = 63

    private val DV_P7_CODEC_REGEX = Regex("""^(dvhe|dvh1)\.07(\.\d{2})?$""", RegexOption.IGNORE_CASE)

    /** 将 dvhe.07.xx / dvh1.07.xx 重写为 Profile 8.1 声明（保留原 Level，兜底 dvhe.08.06）。 */
    fun rewriteDvCodecStringToP81(codecs: String?): String {
        val trimmed = codecs?.trim().orEmpty()
        val match = DV_P7_CODEC_REGEX.matchEntire(trimmed)
        if (match != null) {
            val prefix = match.groupValues[1].lowercase()
            val level = match.groupValues[2].ifEmpty { ".06" }
            return "$prefix.08$level"
        }
        return "dvhe.08.06"
    }

    /**
     * 按 Dolby Vision ISO/IEC 14496-15 规范改写 24 字节 dvcC 配置块为 Profile 8.1：
     * - byte[2] bits 7..1: dv_profile 7 -> 8（保留 bit 0 即 dv_level MSB）
     * - byte[3] bit 1 (0x02): el_present_flag 清 0（保留 rpu_present=bit2、bl_present=bit0）
     * - byte[4] bits 7..4: dv_bl_signal_compatibility_id 置 1（HDR10 兼容基础层）
     */
    fun rewriteDvccBoxToP81(box: ByteArray): ByteArray {
        if (box.size != 24) return box
        val profile = (box[2].toInt() ushr 1) and 0x7F
        if (profile != 7) return box
        val copy = box.copyOf()
        copy[2] = ((8 shl 1) or (copy[2].toInt() and 0x01)).toByte()
        copy[3] = (copy[3].toInt() and 0xFD).toByte()
        copy[4] = ((copy[4].toInt() and 0x0F) or 0x10).toByte()
        return copy
    }

    fun rewriteInitializationDataToP81(initData: List<ByteArray>): List<ByteArray> =
        if (initData.isEmpty()) initData else initData.map(::rewriteDvccBoxToP81)

    fun stripDvccInitializationData(initData: List<ByteArray>): List<ByteArray> =
        initData.filterNot { bytes -> bytes.size == 24 && (((bytes[2].toInt() ushr 1) and 0x7F) in setOf(5, 7, 8)) }

    /** 提取 HEVC NALU 类型（首字节 bits 6..1）。 */
    fun hevcNaluType(firstByte: Byte): Int = (firstByte.toInt() ushr 1) and 0x3F

    /** 检查 HVCC（4 字节大端长度前缀）帧内是否包含 NALU 62 或 63。 */
    fun hvccContainsDvNalu(data: ByteArray, offset: Int, length: Int): Boolean {
        val end = offset + length
        var pos = offset
        while (pos + 5 <= end) {
            val naluLen = readIntBe(data, pos)
            if (naluLen <= 0 || pos + 4L + naluLen > end) return false
            val nalType = hevcNaluType(data[pos + 4])
            if (nalType == NALU_TYPE_RPU || nalType == NALU_TYPE_EL) return true
            pos += 4 + naluLen
        }
        return false
    }

    internal data class HvccProcessStats(
        val outputLength: Int,
        val sawRpu: Boolean,
        val sawEl: Boolean,
        val rpuConverted: Boolean,
        val rpuConvertFailed: Boolean,
        val probe: RpuProbeResult?,
        val extractedL1: Boolean,
        val l1MinPq: Int,
        val l1MaxPq: Int,
        val l1AvgPq: Int,
    )

    /**
     * 处理单个 HVCC（4 字节大端长度前缀）Access Unit：
     * - 仅对标准合规 HVCC 帧做 NALU 级过滤/改写；若遇畸形长度，安全原样透传。
     * - 调用方可复用 [outScratch] 并在返回后从 [outHolder] 取实际使用的输出数组，避免每帧分配。
     */
    fun processHvccAccessUnit(
        input: ByteArray,
        offset: Int,
        length: Int,
        route: DolbyVisionP7Route,
        removeL5: Boolean,
        needProbe: Boolean,
        snoopL1Only: Boolean,
        backend: RpuTransformBackend,
        outScratch: ByteArray,
        outHolder: Array<ByteArray>,
    ): HvccProcessStats {
        // 原生整帧融合零拷贝热路径（单次 JNI 完成结构校验、EL 剥离与 RPU 单次 Parse 变换）
        backend.processHvccFrameFused(
            input = input,
            offset = offset,
            length = length,
            route = route,
            removeL5 = removeL5,
            needProbe = needProbe,
            snoopL1Only = snoopL1Only,
            outScratch = outScratch,
            outHolder = outHolder,
        )?.let { return it }

        val end = offset + length
        // 预校验 HVCC 长度结构完整性，防止误伤非标准封装
        var scanPos = offset
        var hasRpu = false
        var hasEl = false
        while (scanPos + 4 <= end) {
            val naluLen = readIntBe(input, scanPos)
            if (naluLen <= 0 || scanPos + 4L + naluLen > end) {
                return passthroughCopy(input, offset, length, outScratch, outHolder)
            }
            val nalType = hevcNaluType(input[scanPos + 4])
            if (nalType == NALU_TYPE_RPU) hasRpu = true
            else if (nalType == NALU_TYPE_EL) hasEl = true
            scanPos += 4 + naluLen
        }
        if (scanPos != end) {
            return passthroughCopy(input, offset, length, outScratch, outHolder)
        }
        if (!hasRpu && !hasEl) {
            return passthroughCopy(input, offset, length, outScratch, outHolder)
        }

        var probeResult: RpuProbeResult? = null
        var extractedL1 = false
        val l1Buf = IntArray(3)

        // 仅窃听模式（原生 P7 首帧探测，或 P5/P8 在 SDR 校正下仅抽 L1）：不改动码流字节
        if (snoopL1Only || route == DolbyVisionP7Route.PASSTHROUGH_P7) {
            var pos = offset
            while (pos + 4 <= end) {
                val naluLen = readIntBe(input, pos)
                val nalStart = pos + 4
                if (hevcNaluType(input[nalStart]) == NALU_TYPE_RPU) {
                    if (needProbe && probeResult == null) {
                        probeResult = backend.probeRpu(input, nalStart, naluLen)
                    }
                    if (snoopL1Only && !extractedL1) {
                        extractedL1 = backend.extractL1Pq(input, nalStart, naluLen, l1Buf)
                    }
                }
                pos = nalStart + naluLen
            }
            val base = passthroughCopy(input, offset, length, outScratch, outHolder)
            return base.copy(
                sawRpu = hasRpu,
                sawEl = hasEl,
                probe = probeResult,
                extractedL1 = extractedL1,
                l1MinPq = l1Buf[0],
                l1MaxPq = l1Buf[1],
                l1AvgPq = l1Buf[2],
            )
        }

        // 改写 / 剥离模式
        var out = ensureCapacity(outScratch, length + 512)
        var outPos = 0
        var rpuConverted = false
        var rpuFailed = false
        var pos = offset
        while (pos + 4 <= end) {
            val naluLen = readIntBe(input, pos)
            val nalStart = pos + 4
            val nalType = hevcNaluType(input[nalStart])
            when (nalType) {
                NALU_TYPE_EL -> {
                    // 跳过 1080p 增强层，释放硬件解码器输入带宽
                }
                NALU_TYPE_RPU -> {
                    if (needProbe && probeResult == null) {
                        probeResult = backend.probeRpu(input, nalStart, naluLen)
                    }
                    when (route) {
                        DolbyVisionP7Route.CONVERT_P7_TO_P81 -> {
                            val converted = backend.convertP7ToP81(input, nalStart, naluLen, removeL5)
                            if (converted != null && converted.isNotEmpty()) {
                                out = ensureCapacity(out, outPos + 4 + converted.size)
                                writeIntBe(out, outPos, converted.size)
                                System.arraycopy(converted, 0, out, outPos + 4, converted.size)
                                outPos += 4 + converted.size
                                rpuConverted = true
                            } else {
                                rpuFailed = true
                            }
                        }
                        DolbyVisionP7Route.STRIP_WITH_L1_FOR_SDR -> {
                            if (!extractedL1) {
                                extractedL1 = backend.extractL1Pq(input, nalStart, naluLen, l1Buf)
                            }
                        }
                        DolbyVisionP7Route.STRIP_TO_HDR10_BL,
                        DolbyVisionP7Route.PASSTHROUGH_P7 -> {
                            // 剥离 RPU，仅保留纯净 BL
                        }
                    }
                }
                else -> {
                    val chunkSize = 4 + naluLen
                    out = ensureCapacity(out, outPos + chunkSize)
                    System.arraycopy(input, pos, out, outPos, chunkSize)
                    outPos += chunkSize
                }
            }
            pos = nalStart + naluLen
        }
        outHolder[0] = out
        return HvccProcessStats(
            outputLength = outPos,
            sawRpu = hasRpu,
            sawEl = hasEl,
            rpuConverted = rpuConverted,
            rpuConvertFailed = rpuFailed,
            probe = probeResult,
            extractedL1 = extractedL1,
            l1MinPq = l1Buf[0],
            l1MaxPq = l1Buf[1],
            l1AvgPq = l1Buf[2],
        )
    }

    private fun passthroughCopy(
        input: ByteArray,
        offset: Int,
        length: Int,
        outScratch: ByteArray,
        outHolder: Array<ByteArray>,
    ): HvccProcessStats {
        val out = ensureCapacity(outScratch, length)
        System.arraycopy(input, offset, out, 0, length)
        outHolder[0] = out
        return HvccProcessStats(
            outputLength = length,
            sawRpu = false,
            sawEl = false,
            rpuConverted = false,
            rpuConvertFailed = false,
            probe = null,
            extractedL1 = false,
            l1MinPq = 0,
            l1MaxPq = 0,
            l1AvgPq = 0,
        )
    }

    private fun ensureCapacity(buf: ByteArray, required: Int): ByteArray =
        if (buf.size >= required) buf else ByteArray(max(required, buf.size * 2).coerceAtLeast(4096))

    fun readIntBe(data: ByteArray, offset: Int): Int =
        ((data[offset].toInt() and 0xFF) shl 24) or
            ((data[offset + 1].toInt() and 0xFF) shl 16) or
            ((data[offset + 2].toInt() and 0xFF) shl 8) or
            (data[offset + 3].toInt() and 0xFF)

    fun writeIntBe(data: ByteArray, offset: Int, value: Int) {
        data[offset] = (value ushr 24).toByte()
        data[offset + 1] = (value ushr 16).toByte()
        data[offset + 2] = (value ushr 8).toByte()
        data[offset + 3] = value.toByte()
    }
}

/** SMPTE ST.2084 12-bit PQ 码值（0..4095）转线性亮度 nits（0..10000）。 */
internal fun pq12BitToNits(pq12: Int): Float {
    val clamped = pq12.coerceIn(0, 4095)
    if (clamped == 0) return 0f
    val v = clamped.toDouble() / 4095.0
    val invM1 = 16384.0 / 2610.0
    val invM2 = 32.0 / 2523.0
    val c1 = 3424.0 / 4096.0
    val c2 = 2413.0 / 128.0
    val c3 = 2392.0 / 128.0
    val vp = v.pow(invM2)
    val num = max(vp - c1, 0.0)
    val den = max(c2 - c3 * vp, 1e-9)
    return (10000.0 * (num / den).pow(invM1)).toFloat().coerceIn(0f, 10000f)
}

internal data class DynamicL1Sample(
    val ptsUs: Long,
    val minPq: Int,
    val maxPq: Int,
    val avgPq: Int,
)

/** 无锁 32 槽环形队列：Extractor 线程写入逐帧 L1，GL 渲染线程零锁读取。 */
internal class DynamicL1MetadataQueue(capacityPowerOfTwo: Int = 32) {
    private val cap = capacityPowerOfTwo.coerceAtLeast(8)
    private val mask = cap - 1
    private val slots = AtomicReferenceArray<DynamicL1Sample?>(cap)
    private val writeSeq = AtomicInteger(0)

    fun offer(ptsUs: Long, minPq: Int, maxPq: Int, avgPq: Int) {
        val idx = writeSeq.getAndIncrement() and mask
        slots.set(idx, DynamicL1Sample(ptsUs, minPq, maxPq, avgPq))
    }

    fun latest(): DynamicL1Sample? {
        val seq = writeSeq.get()
        if (seq <= 0) return null
        return slots.get((seq - 1) and mask)
    }

    fun clear() {
        for (i in 0 until cap) slots.set(i, null)
        writeSeq.set(0)
    }
}

/** 播放进程共享的动态 L1 通道（Seek/切源时立即清空）。 */
internal object DvDynamicL1Bus {
    val queue = DynamicL1MetadataQueue(32)
}

/**
 * 动态 L1 色调映射时间平滑控制器（借鉴 CB1 temporal slew limit 理念）：
 * - 无 L1 元数据时平滑回到 V2.0.0 默认静态参数（exposure=26.0, blackLift=0.0）；
 * - 场景硬切（曝光差 >= 6.0）快速收敛（alpha=0.55），同镜头缓慢平滑（alpha=0.12），杜绝呼吸闪烁。
 */
internal class DynamicToneMapController {
    var currentExposure: Float = DEFAULT_EXPOSURE
        private set
    var currentBlackLift: Float = DEFAULT_BLACK_LIFT
        private set
    var lastMaxNits: Float = 0f
        private set

    fun reset() {
        currentExposure = DEFAULT_EXPOSURE
        currentBlackLift = DEFAULT_BLACK_LIFT
        lastMaxNits = 0f
    }

    fun step(sample: DynamicL1Sample?): Pair<Float, Float> {
        if (sample == null || sample.maxPq <= 0) {
            currentExposure += (DEFAULT_EXPOSURE - currentExposure) * 0.15f
            currentBlackLift += (DEFAULT_BLACK_LIFT - currentBlackLift) * 0.15f
            return currentExposure to currentBlackLift
        }
        val maxNits = pq12BitToNits(sample.maxPq).coerceIn(200f, 10000f)
        val avgNits = pq12BitToNits(sample.avgPq).coerceIn(5f, 1500f)
        val minNits = pq12BitToNits(sample.minPq)
        lastMaxNits = maxNits

        val highlightGain = 26.0 * (1000.0 / maxNits.toDouble()).pow(0.28)
        val midFactor = (80.0 / avgNits.toDouble()).pow(0.12).coerceIn(0.85, 1.20)
        val targetExposure = (highlightGain * midFactor).toFloat().coerceIn(14.0f, 38.0f)
        val targetBlackLift = if (minNits < 0.05f && avgNits < 25f) 0.004f else 0.0f

        val alpha = if (abs(targetExposure - currentExposure) >= 6.0f) 0.55f else 0.12f
        currentExposure += (targetExposure - currentExposure) * alpha
        currentBlackLift += (targetBlackLift - currentBlackLift) * alpha
        return currentExposure to currentBlackLift
    }

    companion object {
        const val DEFAULT_EXPOSURE = 26.0f
        const val DEFAULT_BLACK_LIFT = 0.0f
    }
}
