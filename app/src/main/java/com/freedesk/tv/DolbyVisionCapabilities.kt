@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package com.freedesk.tv

import android.content.Context
import android.media.MediaCodecList
import android.os.Build
import androidx.media3.common.MimeTypes
import java.util.concurrent.atomic.AtomicReference

/** 双层杜比视界 (Profile 7) 用户策略。 */
internal enum class DolbyVisionP7Mode(val key: String, val label: String, val summary: String) {
    AUTO("AUTO", "智能适配", "按电视与芯片能力自动选最优（推荐）"),
    CONVERT_P8("CONVERT_P8", "强制转 P8.1", "实时剥离增强层并转单层杜比点亮电视 DV"),
    HDR10_BASE("HDR10_BASE", "HDR10 基础层", "仅解码 10-bit 基础层，最高兼容性兜底"),
    PASSTHROUGH("PASSTHROUGH", "原始 P7 直通", "原样透传双层流（仅限原生支持 P7 设备）"),
    ;

    companion object {
        fun fromKey(key: String?): DolbyVisionP7Mode = entries.firstOrNull { it.key == key } ?: AUTO
    }
}

/** 双层杜比视界实际生效的处理路径。 */
internal enum class DolbyVisionP7Route(val badgeShort: String, val displayLabel: String) {
    PASSTHROUGH_P7("DV P7 原生", "原生 P7 直通"),
    CONVERT_P7_TO_P81("→P8.1", "实时转 P8.1 点亮杜比视界"),
    STRIP_TO_HDR10_BL("HDR10 · P7基础层", "回退 4K HDR10 基础层"),
    STRIP_WITH_L1_FOR_SDR("→SDR(动态L1)", "提取 L1 动态映射转 SDR"),
}

/** 探测到的杜比视界源层结构类型。 */
internal enum class DolbyVisionLayerType(val label: String) {
    UNKNOWN(""),
    SINGLE("单层"),
    P7_MEL("P7(MEL)"),
    P7_FEL("P7(FEL)"),
}

/** 硬件显示端 + 芯片解码器杜比视界能力快照。 */
internal data class DolbyVisionDeviceCaps(
    val displaySupportsDv: Boolean,
    val displaySupportsHdr10: Boolean,
    val displaySupportsHlg: Boolean,
    val codecSupportsP5: Boolean,
    val codecSupportsP7: Boolean,
    val codecSupportsP8: Boolean,
    val codecSupportsP10: Boolean,
    val dvDecoderNames: List<String> = emptyList(),
) {
    fun summaryLabel(): String {
        val displayParts = buildList {
            if (displaySupportsDv) add("DV")
            if (displaySupportsHdr10) add("HDR10")
            if (displaySupportsHlg) add("HLG")
            if (isEmpty()) add("SDR")
        }.joinToString("/")
        val codecParts = buildList {
            if (codecSupportsP5) add("P5")
            if (codecSupportsP7) add("P7")
            if (codecSupportsP8) add("P8")
            if (codecSupportsP10) add("P10")
            if (isEmpty()) add("无DV硬解")
        }.joinToString("/")
        return "显示 $displayParts · 硬解 $codecParts"
    }
}

/** 播放器当前视频的杜比视界实时状态快照（无锁跨线程供 UI 徽章与诊断抽屉读取）。 */
internal data class DvPlaybackRuntimeState(
    val mediaId: String = "",
    val sourceProfile: Int = -1,
    val layerType: DolbyVisionLayerType = DolbyVisionLayerType.UNKNOWN,
    val hasCm40: Boolean = false,
    val hasL5: Boolean = false,
    val activeRoute: DolbyVisionP7Route? = null,
    val isDualTrackTs: Boolean = false,
    val convertedFrames: Long = 0L,
    val rpuFailures: Int = 0,
    val circuitBroken: Boolean = false,
    val latestL1MaxNits: Float = 0f,
    val dynamicL1Active: Boolean = false,
) {
    val isP7Detected: Boolean
        get() = sourceProfile == 7 || layerType == DolbyVisionLayerType.P7_MEL || layerType == DolbyVisionLayerType.P7_FEL
}

internal object DvRuntimeTracker {
    private val ref = AtomicReference(DvPlaybackRuntimeState())

    fun snapshot(): DvPlaybackRuntimeState = ref.get()

    fun reset(mediaId: String) {
        ref.set(DvPlaybackRuntimeState(mediaId = mediaId))
    }

    fun update(transform: (DvPlaybackRuntimeState) -> DvPlaybackRuntimeState) {
        while (true) {
            val prev = ref.get()
            val next = transform(prev)
            if (ref.compareAndSet(prev, next)) return
        }
    }
}

// Dolby Vision MediaCodecInfo.CodecProfileLevel 整数掩码常量（避免低 minSdk 触发 InlinedApi Lint）
private const val DV_PROFILE_DVHE_STN = 0x20   // Profile 5
private const val DV_PROFILE_DVHE_DTR = 0x40   // Profile 4/7 legacy
private const val DV_PROFILE_DVHE_DTB = 0x80   // Profile 7 (BL+EL+RPU)
private const val DV_PROFILE_DVHE_ST = 0x100   // Profile 8.1 / 8.4
private const val DV_PROFILE_DVAV1_10 = 0x400  // Profile 10 (AV1 DV)

@Volatile
private var cachedDvCaps: DolbyVisionDeviceCaps? = null

internal fun invalidateDolbyVisionDeviceCapsCache() {
    cachedDvCaps = null
}

/** 查询电视 HDR/DV 能力与芯片 MediaCodec 硬件 DV Profile 掩码（进程级缓存）。 */
internal fun queryDolbyVisionDeviceCaps(context: Context): DolbyVisionDeviceCaps {
    cachedDvCaps?.let { return it }
    val display = queryDisplayHdrSupport(context)
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) {
        return DolbyVisionDeviceCaps(
            displaySupportsDv = false,
            displaySupportsHdr10 = false,
            displaySupportsHlg = false,
            codecSupportsP5 = false,
            codecSupportsP7 = false,
            codecSupportsP8 = false,
            codecSupportsP10 = false,
        ).also { cachedDvCaps = it }
    }
    var p5 = false
    var p7 = false
    var p8 = false
    var p10 = false
    val decoderNames = mutableListOf<String>()
    runCatching {
        val list = MediaCodecList(MediaCodecList.REGULAR_CODECS)
        for (info in list.codecInfos) {
            if (info.isEncoder) continue
            val name = info.name.orEmpty()
            val lower = name.lowercase()
            // 排除软解器，仅统计硬件 DV 解码器
            if (lower.startsWith("c2.android.") || lower.startsWith("omx.google.")) continue
            val dvType = info.supportedTypes.firstOrNull { it.equals(MimeTypes.VIDEO_DOLBY_VISION, ignoreCase = true) }
                ?: continue
            decoderNames += name
            val caps = runCatching { info.getCapabilitiesForType(dvType) }.getOrNull() ?: continue
            val profiles = caps.profileLevels ?: continue
            for (pl in profiles) {
                val p = pl.profile
                if ((p and DV_PROFILE_DVHE_STN) != 0) p5 = true
                if ((p and (DV_PROFILE_DVHE_DTB or DV_PROFILE_DVHE_DTR)) != 0) p7 = true
                if ((p and DV_PROFILE_DVHE_ST) != 0) p8 = true
                if ((p and DV_PROFILE_DVAV1_10) != 0) p10 = true
            }
        }
    }
    return DolbyVisionDeviceCaps(
        displaySupportsDv = display.supportsDolbyVision,
        displaySupportsHdr10 = display.supportsHdr10,
        displaySupportsHlg = display.supportsHlg,
        codecSupportsP5 = p5,
        codecSupportsP7 = p7,
        codecSupportsP8 = p8,
        codecSupportsP10 = p10,
        dvDecoderNames = decoderNames.distinct(),
    ).also { cachedDvCaps = it }
}

/**
 * 纯 Kotlin 双层杜比视界 (Profile 7) 路由决策真值表（可供纯 JVM 单测）。
 *
 * @param caps 设备显示端 + 芯片解码器能力快照
 * @param userP7Mode 用户设置的 P7 策略
 * @param userHdrColorMode 用户设置的 HDR/DV 色彩模式
 * @param nativeRpuAvailable MIT libdovi_rpu.so 是否可用
 * @param isCircuitBroken 本条视频是否已触发 DV 熔断（熔断后强制走 HDR10/SDR 基础层）
 * @param preferConvertAfterP7Retry AUTO 模式下原生 P7 失败一次后的单步降级标志
 */
internal fun decideDolbyVisionP7Route(
    caps: DolbyVisionDeviceCaps,
    userP7Mode: DolbyVisionP7Mode,
    userHdrColorMode: HdrColorMode,
    nativeRpuAvailable: Boolean,
    isCircuitBroken: Boolean = false,
    preferConvertAfterP7Retry: Boolean = false,
    hasHardwareHdrToSdr: Boolean = false,
): DolbyVisionP7Route {
    // 1. 已触发熔断：强制脱离 DV 解码路径，保证 4K 基础层不断播
    if (isCircuitBroken) {
        return if ((!caps.displaySupportsHdr10 && !hasHardwareHdrToSdr) || userHdrColorMode == HdrColorMode.FORCE_SDR) {
            DolbyVisionP7Route.STRIP_WITH_L1_FOR_SDR
        } else {
            DolbyVisionP7Route.STRIP_TO_HDR10_BL
        }
    }
    // 2. 用户显式强制转 SDR：提取 L1 动态元数据供 GLES 2.0 校正
    if (userHdrColorMode == HdrColorMode.FORCE_SDR) {
        return DolbyVisionP7Route.STRIP_WITH_L1_FOR_SDR
    }
    // 3. 用户指定仅播 HDR10 基础层
    if (userP7Mode == DolbyVisionP7Mode.HDR10_BASE) {
        return if (!caps.displaySupportsHdr10 && !hasHardwareHdrToSdr && userHdrColorMode != HdrColorMode.PASSTHROUGH) {
            DolbyVisionP7Route.STRIP_WITH_L1_FOR_SDR
        } else {
            DolbyVisionP7Route.STRIP_TO_HDR10_BL
        }
    }
    // 4. 用户指定原始 P7 直通
    if (userP7Mode == DolbyVisionP7Mode.PASSTHROUGH) {
        return DolbyVisionP7Route.PASSTHROUGH_P7
    }
    // 5. 用户指定强制转 P8.1
    if (userP7Mode == DolbyVisionP7Mode.CONVERT_P8) {
        return if (nativeRpuAvailable) {
            DolbyVisionP7Route.CONVERT_P7_TO_P81
        } else {
            DolbyVisionP7Route.STRIP_TO_HDR10_BL
        }
    }
    // 6. AUTO 模式：非 DV 电视 -> 有 HDR10 或硬件 VPP HDR→SDR 管线则直通 10-bit 基础层，否则提取 L1 动态映射转 SDR
    if (!caps.displaySupportsDv) {
        return if (caps.displaySupportsHdr10 || hasHardwareHdrToSdr || userHdrColorMode == HdrColorMode.PASSTHROUGH) {
            DolbyVisionP7Route.STRIP_TO_HDR10_BL
        } else {
            DolbyVisionP7Route.STRIP_WITH_L1_FOR_SDR
        }
    }
    // 7. AUTO 模式且电视支持 DV：若原生 P7 已失败过一次，或芯片仅支持 P8 不支持 P7 -> 实时转 P8.1
    if ((preferConvertAfterP7Retry || !caps.codecSupportsP7) && caps.codecSupportsP8) {
        return if (nativeRpuAvailable) {
            DolbyVisionP7Route.CONVERT_P7_TO_P81
        } else {
            DolbyVisionP7Route.STRIP_TO_HDR10_BL
        }
    }
    // 8. AUTO 模式且芯片声明支持 P7 -> 走原生直通（受 3 秒首帧 + CodecException 熔断保护）
    if (caps.codecSupportsP7) {
        return DolbyVisionP7Route.PASSTHROUGH_P7
    }
    // 9. 电视支持 DV 但设备无可用硬件 DV 解码器 -> 回退基础层
    return if (caps.displaySupportsHdr10 || userHdrColorMode == HdrColorMode.PASSTHROUGH) {
        DolbyVisionP7Route.STRIP_TO_HDR10_BL
    } else {
        DolbyVisionP7Route.STRIP_WITH_L1_FOR_SDR
    }
}
