@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package com.freedesk.tv

import android.os.Bundle
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.Tracks

internal fun selectedPlaybackFormat(tracks: Tracks, type: Int): Format? = tracks.groups.filter { it.type == type }
    .flatMap { group -> (0 until group.length).filter { group.isTrackSelected(it) }.map { group.getTrackFormat(it) } }.singleOrNull()

internal fun pcmLabel(encoding: Int): String = when (encoding) {
    C.ENCODING_PCM_8BIT -> "PCM 8位"
    C.ENCODING_PCM_16BIT -> "PCM 16位"
    C.ENCODING_PCM_24BIT -> "PCM 24位"
    C.ENCODING_PCM_32BIT -> "PCM 32位"
    C.ENCODING_PCM_FLOAT -> "PCM 浮点"
    C.ENCODING_AC3 -> "AC3"
    C.ENCODING_E_AC3 -> "E-AC3"
    C.ENCODING_DTS -> "DTS"
    C.ENCODING_DTS_HD -> "DTS-HD"
    else -> "编码未知"
}

private fun rateLabel(value: Int) = if (value > 0) "$value Hz" else "采样率未知"
private fun channelsLabel(value: Int) = if (value > 0) "$value 声道" else "声道数未知"
private fun codecLabel(format: Format) = format.codecs?.takeIf(String::isNotBlank)
    ?: format.sampleMimeType?.takeIf(String::isNotBlank) ?: "格式未知"

internal fun formatVideoBadge(
    width: Int,
    height: Int,
    mimeType: String?,
    codecs: String?,
    isPq: Boolean,
    isHlg: Boolean,
    activeTransform: VideoColorTransform = VideoColorTransform.NONE,
    dvState: DvPlaybackRuntimeState? = null,
): String {
    if (width <= 0 || height <= 0) return ""
    val dvProfile = parseDolbyVisionProfile(mimeType, codecs)
    val p7Active = dvState?.isP7Detected == true
    val layerTag = dvState?.layerType?.label?.takeIf { it.isNotBlank() } ?: "P7"
    val range = when {
        activeTransform != VideoColorTransform.NONE -> {
            val l1Suffix = if (dvState?.dynamicL1Active == true) "(动态L1)" else ""
            when {
                p7Active -> " · DV $layerTag→SDR$l1Suffix"
                activeTransform == VideoColorTransform.DV_PROFILE5_TO_SDR && l1Suffix.isNotEmpty() -> " · DV5→SDR$l1Suffix"
                else -> " · ${activeTransform.badgeLabel}"
            }
        }
        p7Active && dvState.activeRoute == DolbyVisionP7Route.CONVERT_P7_TO_P81 -> " · DV $layerTag→P8.1"
        p7Active && dvState.activeRoute == DolbyVisionP7Route.PASSTHROUGH_P7 -> " · DV $layerTag 原生"
        p7Active && dvState.activeRoute == DolbyVisionP7Route.STRIP_TO_HDR10_BL -> " · HDR10 ($layerTag 基础层)"
        dvProfile != null -> " · 杜比视界"
        isPq -> " · HDR10"
        isHlg -> " · HLG"
        else -> ""
    }
    return "${width}×${height}$range"
}

internal fun currentVideoBadge(
    width: Int,
    height: Int,
    format: Format?,
    activeTransform: VideoColorTransform = VideoColorTransform.NONE,
    dvState: DvPlaybackRuntimeState? = null,
): String = formatVideoBadge(
    width = width,
    height = height,
    mimeType = format?.sampleMimeType,
    codecs = format?.codecs,
    isPq = format?.colorInfo?.colorTransfer == C.COLOR_TRANSFER_ST2084,
    isHlg = format?.colorInfo?.colorTransfer == C.COLOR_TRANSFER_HLG,
    activeTransform = activeTransform,
    dvState = dvState,
)

/** 构造播放器「播放信息」面板中的杜比视界能力与双层管线诊断行（纯函数可单测）。 */
internal fun dolbyVisionDiagnosticLines(
    caps: DolbyVisionDeviceCaps,
    dvState: DvPlaybackRuntimeState,
    engineVersion: String,
): List<String> {
    val lines = mutableListOf<String>()
    lines += "杜比视界能力 · ${caps.summaryLabel()} · RPU引擎 $engineVersion"
    if (dvState.isP7Detected || dvState.sourceProfile > 0 || dvState.dynamicL1Active) {
        val srcDesc = buildString {
            when {
                dvState.layerType != DolbyVisionLayerType.UNKNOWN -> append("DV ${dvState.layerType.label}")
                dvState.sourceProfile > 0 -> append("DV P${dvState.sourceProfile}")
                else -> append("HDR/DV")
            }
            if (dvState.isDualTrackTs) append(" 蓝光双轨")
            if (dvState.hasCm40) append(" CM4")
        }
        val routeDesc = dvState.activeRoute?.displayLabel ?: if (dvState.dynamicL1Active) "动态 L1 映射" else "直通"
        val details = buildList {
            if (dvState.convertedFrames > 0L) add("已转 ${dvState.convertedFrames} 帧")
            if (dvState.latestL1MaxNits > 0f) add("L1峰值 ${dvState.latestL1MaxNits.toInt()} nits")
            if (dvState.circuitBroken) add("已触发安全熔断")
        }.joinToString(" · ")
        lines += "双层杜比管线 · $srcDesc → $routeDesc${if (details.isNotBlank()) " · $details" else ""}"
    }
    return lines
}

internal fun declaredVideoInfo(format: Format?): String = if (format == null) "所选视频轨道声明 · 未报告单一格式" else
    "所选视频轨道声明 · ${if (format.width > 0 && format.height > 0) "${format.width}×${format.height}" else "尺寸未知"} · ${codecLabel(format)} · ${if (format.bitrate > 0) "${format.bitrate / 1000} kbps" else "码率未知"}"

internal fun declaredAudioInfo(format: Format?): String = if (format == null) "所选音轨声明 · 未报告单一格式" else
    "所选音轨声明 · ${format.label?.takeIf(String::isNotBlank) ?: format.language?.takeIf(String::isNotBlank) ?: "标签未知"} · ${codecLabel(format)} · ${channelsLabel(format.channelCount)} · ${rateLabel(format.sampleRate)}"

internal fun measuredAudioInfo(snapshot: Bundle?, mediaId: String): List<String> {
    val valid = snapshot?.takeIf { mediaId.isNotBlank() && it.getString("nativeMediaId") == mediaId }
    val input = if (valid?.getBoolean("audioInputKnown") == true) "解码输入 · ${valid.getString("audioInputMime").orEmpty().ifBlank { "格式未知" }} · ${rateLabel(valid.getInt("audioInputSampleRate", -1))} · ${channelsLabel(valid.getInt("audioInputChannels", -1))} · ${if (valid.getString("audioInputMime") == "audio/raw") pcmLabel(valid.getInt("audioInputEncoding", -1)) else "PCM位深未报告"}" else "解码输入 · 未报告当前媒体格式"
    val decoder = "解码器 · ${valid?.getString("audioDecoder")?.takeIf(String::isNotBlank) ?: "未报告"}"
    val output = if (valid?.getBoolean("audioOutputKnown") == true) "最近初始化的播放器输出配置 · ${rateLabel(valid.getInt("audioOutputSampleRate", -1))} · ${channelsLabel(valid.getInt("audioOutputChannels", -1))} · ${pcmLabel(valid.getInt("audioOutputEncoding", -1))} · 卸载配置：${if (valid.getBoolean("audioOutputOffload")) "开" else "关"} · 隧道配置：${if (valid.getBoolean("audioOutputTunneling")) "开" else "关"}" else "播放器输出配置 · 当前尚无已初始化的AudioTrack记录"
    return listOf(input, decoder, output, "以上分别是媒体输入和播放器AudioTrack配置；设备最终输出采样率与是否重采样尚未测量，不能据此判断无损直出。")
}

/** 识别高规格音轨简称（供非阻塞音轨回退提示使用，纯函数可单测）。 */
internal fun highSpecAudioCodecName(mimeOrCodec: String?): String? {
    val lower = mimeOrCodec?.lowercase()?.trim().orEmpty()
    if (lower.isEmpty()) return null
    return when {
        "true-hd" in lower || "truehd" in lower || "mlp" in lower -> "TrueHD"
        "dts-hd" in lower || "dtshd" in lower || "vnd.dts.hd" in lower -> "DTS-HD"
        "dts" in lower -> "DTS"
        "eac3" in lower || "ec-3" in lower -> "E-AC3"
        "ac3" in lower || "ac-3" in lower -> "AC3"
        else -> null
    }
}

/** 评估高规格音轨被设备过滤后的非阻塞提示文案（纯函数可单测）。 */
internal fun evaluateHighSpecAudioFallback(unsupportedHighSpecCodecs: List<String>, hasSupportedAudio: Boolean): String {
    val distinct = unsupportedHighSpecCodecs.distinct()
    if (distinct.isEmpty()) return ""
    val label = distinct.take(2).joinToString("/")
    return if (hasSupportedAudio) "已跳过设备不支持的 $label 音轨，自动切换可用音轨"
    else "设备不支持当前 $label 音轨解码，已保持画面播放"
}

/** 从 Media3 Tracks 实时检测是否有高规格音轨不被支持并生成非阻塞提示。 */
internal fun detectHighSpecAudioNotice(tracks: Tracks): String {
    val audioGroups = tracks.groups.filter { it.type == C.TRACK_TYPE_AUDIO }
    if (audioGroups.isEmpty()) return ""
    val unsupported = mutableListOf<String>()
    var hasSupported = false
    for (group in audioGroups) {
        for (i in 0 until group.length) {
            if (group.isTrackSupported(i)) {
                hasSupported = true
            } else {
                val format = group.getTrackFormat(i)
                val codec = highSpecAudioCodecName(format.sampleMimeType) ?: highSpecAudioCodecName(format.codecs)
                if (codec != null) unsupported += codec
            }
        }
    }
    return evaluateHighSpecAudioFallback(unsupported, hasSupported)
}
