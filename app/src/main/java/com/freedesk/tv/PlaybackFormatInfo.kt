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

internal fun currentVideoBadge(width: Int, height: Int, format: Format?): String {
    if (width <= 0 || height <= 0) return ""
    val range = when (format?.colorInfo?.colorTransfer) {
        C.COLOR_TRANSFER_ST2084 -> " · HDR"
        C.COLOR_TRANSFER_HLG -> " · HLG"
        else -> ""
    }
    return "${width}×${height}$range"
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
