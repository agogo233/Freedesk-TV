package com.freedesk.tv

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DolbyVisionP7Test {

    private class FakeRpuBackend(
        override val isNativeAvailable: Boolean = true,
        override val version: String = "mock-libdovi",
        var probeResult: RpuProbeResult = RpuProbeResult(valid = true, profile = 7, isFel = true, hasCm40 = true, hasL5 = true),
        var convertHandler: (ByteArray, Boolean) -> ByteArray? = { src, removeL5 ->
            byteArrayOf(0x7C.toByte(), 0x01, if (removeL5) 0x85.toByte() else 0x81.toByte(), src.size.toByte())
        },
        var l1Triplet: IntArray? = intArrayOf(0, 3079, 1500),
    ) : RpuTransformBackend {
        override fun probeRpu(data: ByteArray, offset: Int, length: Int): RpuProbeResult = probeResult
        override fun convertP7ToP81(data: ByteArray, offset: Int, length: Int, removeL5: Boolean): ByteArray? =
            convertHandler(data.copyOfRange(offset, offset + length), removeL5)
        override fun extractL1Pq(data: ByteArray, offset: Int, length: Int, outL1: IntArray): Boolean {
            val v = l1Triplet ?: return false
            outL1[0] = v[0]; outL1[1] = v[1]; outL1[2] = v[2]
            return true
        }
    }

    private class RecordingBlSink : BlurayBlFrameSink {
        var upgradedToDvP81Count = 0
        val frames = mutableListOf<Pair<Long, ByteArray>>()
        override fun onUpgradeToDvP81() { upgradedToDvP81Count++ }
        override fun emitFrame(bytes: ByteArray, timeUs: Long, flags: Int) {
            frames += timeUs to bytes.copyOf()
        }
    }

    private fun buildHvccFrame(vararg nalus: ByteArray): ByteArray {
        val total = nalus.sumOf { 4 + it.size }
        val out = ByteArray(total)
        var pos = 0
        for (nalu in nalus) {
            HevcDvBitStream.writeIntBe(out, pos, nalu.size)
            System.arraycopy(nalu, 0, out, pos + 4, nalu.size)
            pos += 4 + nalu.size
        }
        return out
    }

    private fun nalu(type: Int, vararg payload: Int): ByteArray {
        val out = ByteArray(2 + payload.size)
        out[0] = ((type and 0x3F) shl 1).toByte()
        out[1] = 0x01
        for (i in payload.indices) out[2 + i] = payload[i].toByte()
        return out
    }

    // ---- 1. 设备能力与路由真值表（6 例）----

    @Test
    fun routeSelectsConvertP81WhenTvSupportsDvAndCodecOnlySupportsP8() {
        val caps = DolbyVisionDeviceCaps(
            displaySupportsDv = true, displaySupportsHdr10 = true, displaySupportsHlg = true,
            codecSupportsP5 = true, codecSupportsP7 = false, codecSupportsP8 = true, codecSupportsP10 = false,
        )
        assertEquals(
            DolbyVisionP7Route.CONVERT_P7_TO_P81,
            decideDolbyVisionP7Route(caps, DolbyVisionP7Mode.AUTO, HdrColorMode.AUTO, nativeRpuAvailable = true),
        )
    }

    @Test
    fun routeSelectsPassthroughWhenDeviceNativelySupportsP7AndStepsDownOnRetry() {
        val caps = DolbyVisionDeviceCaps(
            displaySupportsDv = true, displaySupportsHdr10 = true, displaySupportsHlg = true,
            codecSupportsP5 = true, codecSupportsP7 = true, codecSupportsP8 = true, codecSupportsP10 = false,
        )
        assertEquals(
            DolbyVisionP7Route.PASSTHROUGH_P7,
            decideDolbyVisionP7Route(caps, DolbyVisionP7Mode.AUTO, HdrColorMode.AUTO, nativeRpuAvailable = true),
        )
        assertEquals(
            DolbyVisionP7Route.CONVERT_P7_TO_P81,
            decideDolbyVisionP7Route(
                caps, DolbyVisionP7Mode.AUTO, HdrColorMode.AUTO,
                nativeRpuAvailable = true, preferConvertAfterP7Retry = true,
            ),
        )
    }

    @Test
    fun routeFallsBackToHdr10BaseOnNonDvHdr10Tv() {
        val caps = DolbyVisionDeviceCaps(
            displaySupportsDv = false, displaySupportsHdr10 = true, displaySupportsHlg = true,
            codecSupportsP5 = false, codecSupportsP7 = false, codecSupportsP8 = false, codecSupportsP10 = false,
        )
        assertEquals(
            DolbyVisionP7Route.STRIP_TO_HDR10_BL,
            decideDolbyVisionP7Route(caps, DolbyVisionP7Mode.AUTO, HdrColorMode.AUTO, nativeRpuAvailable = true),
        )
    }

    @Test
    fun routeSelectsDynamicL1SdrOnPureSdrTvOrForceSdr() {
        val sdrCaps = DolbyVisionDeviceCaps(
            displaySupportsDv = false, displaySupportsHdr10 = false, displaySupportsHlg = false,
            codecSupportsP5 = false, codecSupportsP7 = false, codecSupportsP8 = false, codecSupportsP10 = false,
        )
        assertEquals(
            DolbyVisionP7Route.STRIP_WITH_L1_FOR_SDR,
            decideDolbyVisionP7Route(sdrCaps, DolbyVisionP7Mode.AUTO, HdrColorMode.AUTO, nativeRpuAvailable = true),
        )
        val dvCaps = sdrCaps.copy(displaySupportsDv = true, displaySupportsHdr10 = true, codecSupportsP8 = true)
        assertEquals(
            DolbyVisionP7Route.STRIP_WITH_L1_FOR_SDR,
            decideDolbyVisionP7Route(dvCaps, DolbyVisionP7Mode.AUTO, HdrColorMode.FORCE_SDR, nativeRpuAvailable = true),
        )
    }

    @Test
    fun routeFallsBackToHdr10WhenNativeRpuUnavailable() {
        val caps = DolbyVisionDeviceCaps(
            displaySupportsDv = true, displaySupportsHdr10 = true, displaySupportsHlg = false,
            codecSupportsP5 = true, codecSupportsP7 = false, codecSupportsP8 = true, codecSupportsP10 = false,
        )
        assertEquals(
            DolbyVisionP7Route.STRIP_TO_HDR10_BL,
            decideDolbyVisionP7Route(caps, DolbyVisionP7Mode.CONVERT_P8, HdrColorMode.AUTO, nativeRpuAvailable = false),
        )
    }

    @Test
    fun routeCircuitBreakerForcesNonDvBaseLayer() {
        val caps = DolbyVisionDeviceCaps(
            displaySupportsDv = true, displaySupportsHdr10 = true, displaySupportsHlg = true,
            codecSupportsP5 = true, codecSupportsP7 = true, codecSupportsP8 = true, codecSupportsP10 = false,
        )
        assertEquals(
            DolbyVisionP7Route.STRIP_TO_HDR10_BL,
            decideDolbyVisionP7Route(
                caps, DolbyVisionP7Mode.AUTO, HdrColorMode.AUTO,
                nativeRpuAvailable = true, isCircuitBroken = true,
            ),
        )
    }

    // ---- 2. Codec 字符串、dvcC 改写与 RPU 探查位掩码（3 例）----

    @Test
    fun codecStringRewritesProfile7ToProfile81PreservingLevel() {
        assertEquals("dvhe.08.06", HevcDvBitStream.rewriteDvCodecStringToP81("dvhe.07.06"))
        assertEquals("dvh1.08.09", HevcDvBitStream.rewriteDvCodecStringToP81("dvh1.07.09"))
        assertEquals("dvhe.08.06", HevcDvBitStream.rewriteDvCodecStringToP81("dvhe.07"))
        assertEquals("dvhe.08.06", HevcDvBitStream.rewriteDvCodecStringToP81(null))
    }

    @Test
    fun dvccBoxRewritesProfile7ElFlagAndBlCompatId() {
        val box = ByteArray(24)
        box[0] = 1; box[1] = 0
        box[2] = 0x0E // profile=7
        box[3] = 0x37 // level=6, rpu=1, el=1, bl=1
        box[4] = 0x00

        val rewritten = HevcDvBitStream.rewriteDvccBoxToP81(box)
        assertEquals(8, (rewritten[2].toInt() ushr 1) and 0x7F)
        assertEquals(0, rewritten[3].toInt() and 0x02) // el_present_flag cleared
        assertEquals(0x05, rewritten[3].toInt() and 0x05) // rpu + bl retained
        assertEquals(1, (rewritten[4].toInt() ushr 4) and 0x0F) // HDR10 compat id = 1
    }

    @Test
    fun probeFlagsBitmaskDecodesProfileFelCm4AndL5() {
        val flags = 0x01 or (7 shl 1) or 0x20 or 0x40 or 0x80
        val res = decodeRpuProbeFlags(flags)
        assertTrue(res.valid)
        assertEquals(7, res.profile)
        assertTrue(res.isFel)
        assertTrue(res.hasCm40)
        assertTrue(res.hasL5)
        assertFalse(decodeRpuProbeFlags(0).valid)
    }

    // ---- 3. MKV/MP4 单轨 HVCC 拦截、加密直通与 5 帧熔断（4 例）----

    @Test
    fun hvccProcessorStripsElAndConvertsRpuToP81() {
        DvRuntimeTracker.reset("m1")
        val cfg = DolbyVisionInterceptConfig(
            mediaId = "m1",
            route = DolbyVisionP7Route.CONVERT_P7_TO_P81,
            removeL5 = true,
            snoopL1ForSingleLayer = false,
            backend = FakeRpuBackend(),
            l1Queue = DynamicL1MetadataQueue(16),
        )
        val processor = DvSingleTrackProcessor(cfg)

        val bl = nalu(19, 0xAA, 0xBB, 0xCC)
        val el = nalu(63, 0x11, 0x22, 0x33, 0x44)
        val rpu = nalu(62, 0x19, 0x08, 0x09)
        val frame = buildHvccFrame(bl, el, rpu)

        val (outBuf, outLen) = processor.processFrame(frame, 0, frame.size, 100_000L, snoopL1Only = false, isEncrypted = false)
        assertEquals(17, outLen)
        assertEquals(5, HevcDvBitStream.readIntBe(outBuf, 0))
        assertEquals(19, HevcDvBitStream.hevcNaluType(outBuf[4]))
        assertEquals(4, HevcDvBitStream.readIntBe(outBuf, 9))
        assertEquals(62, HevcDvBitStream.hevcNaluType(outBuf[13]))
        assertEquals(0x85.toByte(), outBuf[15]) // removeL5 = true 生效

        val snap = DvRuntimeTracker.snapshot()
        assertEquals(DolbyVisionLayerType.P7_FEL, snap.layerType)
        assertTrue(snap.hasCm40)
        assertEquals(1L, snap.convertedFrames)
    }

    @Test
    fun hvccProcessorPassesThroughEncryptedAndMalformedFramesSafely() {
        val cfg = DolbyVisionInterceptConfig(
            mediaId = "m2",
            route = DolbyVisionP7Route.CONVERT_P7_TO_P81,
            removeL5 = false,
            snoopL1ForSingleLayer = false,
            backend = FakeRpuBackend(),
            l1Queue = DynamicL1MetadataQueue(16),
        )
        val processor = DvSingleTrackProcessor(cfg)

        val rawCrypto = byteArrayOf(1, 2, 3, 4, 5, 6)
        val (outCrypto, lenCrypto) = processor.processFrame(rawCrypto, 0, rawCrypto.size, 1_000L, snoopL1Only = false, isEncrypted = true)
        assertArrayEquals(rawCrypto, outCrypto.copyOf(lenCrypto))

        val malformed = byteArrayOf(0x7F, 0x00, 0x00, 0x50, 0x11, 0x22)
        val (outMal, lenMal) = processor.processFrame(malformed, 0, malformed.size, 2_000L, snoopL1Only = false, isEncrypted = false)
        assertArrayEquals(malformed, outMal.copyOf(lenMal))
    }

    @Test
    fun hvccProcessorTripsCircuitBreakerAfterFiveConsecutiveRpuFailures() {
        DvRuntimeTracker.reset("m3")
        var brokenReason = ""
        val failingBackend = FakeRpuBackend(convertHandler = { _, _ -> null })
        val cfg = DolbyVisionInterceptConfig(
            mediaId = "m3",
            route = DolbyVisionP7Route.CONVERT_P7_TO_P81,
            removeL5 = false,
            snoopL1ForSingleLayer = false,
            backend = failingBackend,
            l1Queue = DynamicL1MetadataQueue(16),
            onCircuitBreak = { brokenReason = it },
        )
        val processor = DvSingleTrackProcessor(cfg)

        val frame = buildHvccFrame(nalu(19, 1, 2), nalu(62, 3, 4))
        repeat(5) { idx ->
            processor.processFrame(frame, 0, frame.size, idx * 41_667L, snoopL1Only = false, isEncrypted = false)
        }
        assertTrue(brokenReason.isNotBlank())
        assertTrue(DvRuntimeTracker.snapshot().circuitBroken)
    }

    @Test
    fun hvccStripWithL1ExtractsDynamicMetadataAndOutputsPureBl() {
        val l1Queue = DynamicL1MetadataQueue(16)
        val cfg = DolbyVisionInterceptConfig(
            mediaId = "m4",
            route = DolbyVisionP7Route.STRIP_WITH_L1_FOR_SDR,
            removeL5 = false,
            snoopL1ForSingleLayer = false,
            backend = FakeRpuBackend(l1Triplet = intArrayOf(12, 3079, 1400)),
            l1Queue = l1Queue,
        )
        val processor = DvSingleTrackProcessor(cfg)

        val bl = nalu(19, 9, 8)
        val frame = buildHvccFrame(bl, nalu(63, 7, 7), nalu(62, 5, 5))
        val (_, outLen) = processor.processFrame(frame, 0, frame.size, 50_000L, snoopL1Only = false, isEncrypted = false)
        assertEquals(4 + bl.size, outLen)

        val latest = l1Queue.latest()
        assertNotNull(latest)
        assertEquals(3079, latest!!.maxPq)
        assertEquals(1400, latest.avgPq)
    }

    // ---- 4. 蓝光双轨合流与描述符识别（4 例）----

    @Test
    fun blurayDvDescriptorRecognizesDoviRegistrationAnd0xB0Tag() {
        val regDesc = byteArrayOf(0x05, 0x04, 'D'.code.toByte(), 'O'.code.toByte(), 'V'.code.toByte(), 'I'.code.toByte())
        assertTrue(BlurayDvDescriptorUtil.hasDolbyVisionDescriptor(regDesc))
        val tagB0 = byteArrayOf(0xB0.toByte(), 0x04, 0x01, 0x00, 0x0E, 0x37)
        assertTrue(BlurayDvDescriptorUtil.hasDolbyVisionDescriptor(tagB0))
        val nonDv = byteArrayOf(0x05, 0x04, 'H'.code.toByte(), 'D'.code.toByte(), 'M'.code.toByte(), 'V'.code.toByte())
        assertFalse(BlurayDvDescriptorUtil.hasDolbyVisionDescriptor(nonDv))
    }

    @Test
    fun blurayCoordinatorMatchesLateElRpuWithinToleranceAndUpgradesFormat() {
        DvRuntimeTracker.reset("bd1")
        val sink = RecordingBlSink()
        val cfg = DolbyVisionInterceptConfig(
            mediaId = "bd1",
            route = DolbyVisionP7Route.CONVERT_P7_TO_P81,
            removeL5 = false,
            snoopL1ForSingleLayer = false,
            backend = FakeRpuBackend(),
            l1Queue = DynamicL1MetadataQueue(16),
        )
        val coord = BlurayDvSessionCoordinator(cfg)
        coord.registerElTrack()

        val blPayload = byteArrayOf(0, 0, 0, 1, 0x26, 0x01, 0x55)
        coord.onBlFrame(blPayload, 1_000_000L, 1, sink)
        assertEquals(0, sink.frames.size)

        coord.offerElRpu(1_001_200L, nalu(62, 0x19, 0x01))
        assertEquals(1, sink.frames.size)
        assertEquals(1, sink.upgradedToDvP81Count)
        assertEquals(blPayload.size + 4 + 4, sink.frames[0].second.size)
        assertTrue(DvRuntimeTracker.snapshot().isDualTrackTs)
    }

    @Test
    fun blurayCoordinatorBypassesWhenNoElArrivesForPlainHdr10Disc() {
        val sink = RecordingBlSink()
        val cfg = DolbyVisionInterceptConfig(
            mediaId = "bd2",
            route = DolbyVisionP7Route.CONVERT_P7_TO_P81,
            removeL5 = false,
            snoopL1ForSingleLayer = false,
            backend = FakeRpuBackend(),
            l1Queue = DynamicL1MetadataQueue(16),
        )
        val coord = BlurayDvSessionCoordinator(cfg)
        coord.registerElTrack()

        val bl = byteArrayOf(0, 0, 0, 1, 0x26, 0x01)
        repeat(BlurayDvSessionCoordinator.NO_EL_BYPASS_THRESHOLD + 5) { idx ->
            coord.onBlFrame(bl, idx * 41_667L, 0, sink)
        }
        assertTrue(coord.bypassed)
        assertEquals(BlurayDvSessionCoordinator.NO_EL_BYPASS_THRESHOLD + 5, sink.frames.size)
    }

    @Test
    fun blurayElParserExtractsOnlyNalu62AndSeekClearsBuffers() {
        val sink = RecordingBlSink()
        val cfg = DolbyVisionInterceptConfig(
            mediaId = "bd3",
            route = DolbyVisionP7Route.CONVERT_P7_TO_P81,
            removeL5 = false,
            snoopL1ForSingleLayer = false,
            backend = FakeRpuBackend(),
            l1Queue = DynamicL1MetadataQueue(16),
        )
        val coord = BlurayDvSessionCoordinator(cfg)
        coord.registerElTrack()

        val parser = BlurayElAnnexBParser { pts, rpu -> coord.offerElRpu(pts, rpu) }
        val elStream = byteArrayOf(
            0, 0, 0, 1, 0x02, 0x01, 0x99.toByte(), 0x88.toByte(),
            0, 0, 0, 1, 0x7C, 0x01, 0x19, 0x00, 0x2A,
            0, 0, 1, 0x02, 0x01, 0x77,
        )
        parser.packetStarted(2_000_000L)
        parser.consume(elStream, 0, elStream.size)
        parser.packetFinished()

        val bl = byteArrayOf(0, 0, 0, 1, 0x26, 0x01)
        coord.onBlFrame(bl, 2_000_000L, 1, sink)
        assertEquals(1L, coord.matchedFrames)

        coord.offerElRpu(3_000_000L, nalu(62, 0x19, 0x02))
        parser.reset()
        coord.onSeek()
        coord.onBlFrame(bl, 3_000_000L, 0, sink)
        assertEquals(1L, coord.matchedFrames)
    }

    // ---- 5. PQ 12-bit 转换、动态 L1 滤波与徽章/诊断文案（3 例）----

    @Test
    fun pq12BitToNitsMatchesSmpteSt2084ReferenceAnchors() {
        assertEquals(0f, pq12BitToNits(0), 0.01f)
        assertEquals(100f, pq12BitToNits(2081), 3f)
        assertEquals(1000f, pq12BitToNits(3079), 15f)
        assertEquals(10000f, pq12BitToNits(4095), 1f)
    }

    @Test
    fun dynamicToneMapControllerAdaptsHighlightsAndDarkScenesSmoothly() {
        val ctrl = DynamicToneMapController()
        val (expBright, liftBright) = ctrl.step(DynamicL1Sample(1L, minPq = 0, maxPq = 3696, avgPq = 2600))
        assertTrue(expBright < DynamicToneMapController.DEFAULT_EXPOSURE)
        assertEquals(0f, liftBright, 0.0001f)

        var expDark = expBright
        var liftDark = 0f
        repeat(8) {
            val pair = ctrl.step(DynamicL1Sample(it * 41_667L, minPq = 0, maxPq = 2465, avgPq = 1230))
            expDark = pair.first
            liftDark = pair.second
        }
        assertTrue(expDark > DynamicToneMapController.DEFAULT_EXPOSURE)
        assertTrue(liftDark > 0f)
    }

    @Test
    fun videoBadgeAndDiagnosticsReflectP7ConversionAndDynamicL1() {
        val felConverted = DvPlaybackRuntimeState(
            mediaId = "v1",
            sourceProfile = 7,
            layerType = DolbyVisionLayerType.P7_FEL,
            hasCm40 = true,
            activeRoute = DolbyVisionP7Route.CONVERT_P7_TO_P81,
            convertedFrames = 120L,
        )
        assertEquals(
            "3840×2160 · DV P7(FEL)→P8.1",
            formatVideoBadge(3840, 2160, "video/dolby-vision", "dvhe.08.06", isPq = false, isHlg = false, VideoColorTransform.NONE, felConverted),
        )

        val sdrDynamic = felConverted.copy(
            activeRoute = DolbyVisionP7Route.STRIP_WITH_L1_FOR_SDR,
            latestL1MaxNits = 1480f,
            dynamicL1Active = true,
        )
        assertEquals(
            "3840×2160 · DV P7(FEL)→SDR(动态L1)",
            formatVideoBadge(3840, 2160, "video/hevc", null, isPq = true, isHlg = false, VideoColorTransform.HDR10_PQ_TO_SDR, sdrDynamic),
        )

        val caps = DolbyVisionDeviceCaps(true, true, true, true, false, true, false)
        val diag = dolbyVisionDiagnosticLines(caps, felConverted, "libdovi-3.4")
        assertEquals(2, diag.size)
        assertTrue(diag[0].contains("libdovi-3.4"))
        assertTrue(diag[1].contains("P7(FEL)"))
        assertTrue(diag[1].contains("CM4"))
    }

    @Test
    fun amlogicHardwareHdrToSdrAvoidsGlBlackScreenInAutoMode() {
        assertTrue(isHardwareHdrToSdrPlatform("amlogic", "s5"))
        assertFalse(isHardwareHdrToSdrPlatform("qcom", "kona"))
        val sdrOnly = DisplayHdrCapabilitiesInfo(supportsDolbyVision = false, supportsHdr10 = false, supportsHlg = false)
        val pq = 6 // C.COLOR_TRANSFER_ST2084
        val hlg = 7 // C.COLOR_TRANSFER_HLG
        val bt2020 = 6 // C.COLOR_SPACE_BT2020
        // Amlogic 硬件盒子在 AUTO 模式下，4K HDR10 / HLG / DV5 必须保持原生 SurfaceView 直通，杜绝 Mali TRANSLATION_FAULT 黑屏
        assertEquals(
            VideoColorTransform.NONE,
            decideVideoColorTransform("video/hevc", "hev1.2.4", bt2020, pq, sdrOnly, HdrColorMode.AUTO, hasHardwareHdrToSdr = true, videoWidth = 3840, videoHeight = 1608),
        )
        assertEquals(
            VideoColorTransform.NONE,
            decideVideoColorTransform("video/hevc", "hev1.2.4", bt2020, hlg, sdrOnly, HdrColorMode.AUTO, hasHardwareHdrToSdr = true, videoWidth = 3840, videoHeight = 2160),
        )
        assertEquals(
            VideoColorTransform.NONE,
            decideVideoColorTransform("video/dolby-vision", "dvhe.05.09", bt2020, pq, sdrOnly, HdrColorMode.AUTO, hasHardwareHdrToSdr = true, videoWidth = 3840, videoHeight = 2160),
        )
        val sdrBoxCaps = DolbyVisionDeviceCaps(false, false, false, true, false, true, true)
        assertEquals(
            DolbyVisionP7Route.STRIP_TO_HDR10_BL,
            decideDolbyVisionP7Route(sdrBoxCaps, DolbyVisionP7Mode.AUTO, HdrColorMode.AUTO, nativeRpuAvailable = true, hasHardwareHdrToSdr = true),
        )
    }
}
