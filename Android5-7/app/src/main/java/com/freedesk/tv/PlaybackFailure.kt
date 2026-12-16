package com.freedesk.tv

import androidx.media3.common.PlaybackException
import androidx.media3.datasource.HttpDataSource

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal fun playbackFailureMessage(error: PlaybackException): String {
    val causes = generateSequence<Throwable>(error) { it.cause }.take(8).toList()
    val status = causes.filterIsInstance<HttpDataSource.InvalidResponseCodeException>().firstOrNull()?.responseCode
        // MediaSession may reconstruct a remote HTTP exception as RemoteException with only its message.
        ?: if (error.errorCode == PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS) causes.firstNotNullOfOrNull {
            Regex("Response code: (\\d{3})").matchEntire(it.message.orEmpty())?.groupValues?.get(1)?.toIntOrNull()
        } else null
    val unrecognized = error.errorCode == PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED ||
        causes.any { it is androidx.media3.exoplayer.source.UnrecognizedInputFormatException }
    return when (status) {
        660 -> "播放失败（HTTP 660）：频道服务器拒绝当前地址；请重抓频道后重试，仍失败请更换来源"
        null -> when {
            unrecognized -> "格式暂不支持直接解码（如加密原盘、压缩包或非标准流）；请切换其他 .mkv/.mp4 线路或来源"
            error.errorCode in 2000..2999 -> "MEDIA_HTTP · 媒体请求失败：${error.errorCodeName}"
            error.errorCode in 3000..3999 -> "MANIFEST · 媒体容器或清单解析失败：${error.errorCodeName}；可切换其他线路重试"
            error.errorCode in 4000..4999 -> "DECODER · 当前设备无法解码此编码或 HDR：${error.errorCodeName}；可切换 1080p SDR 或更换线路"
            else -> "播放失败：${error.errorCodeName} · 可重试或更换线路"
        }
        else -> "播放失败（HTTP $status）：媒体服务器未接受请求；可重试或更换线路"
    }
}



internal enum class PlaybackFailureStage(val label: String) {
    RUNTIME_GATE("运行包未通过当前版本审核"), SPIDER_INIT("来源插件初始化失败"),
    PLAYER_CONTENT("来源未返回有效播放任务"), WEB_SNIFF("网页嗅探未发现媒体"),
    PROXY_LEASE("播放代理失效"), MEDIA_HTTP("媒体服务器请求失败"),
    MANIFEST("媒体清单无法解析"), DECODER("设备无法解码当前编码或 HDR"), FIRST_FRAME("未能渲染首帧"), PLAYER("播放器处理失败")
}
internal class SourcePlaybackFailure(
    val stage: PlaybackFailureStage,
    cause: Throwable,
    detail: String = stage.label,
) : java.io.IOException("${stage.name} · $detail", cause)

internal fun sourcePlaybackFailure(source: Source, failure: Exception): SourcePlaybackFailure {
    if (failure is SourcePlaybackFailure) return failure
    val msg = failure.message.orEmpty()
    // Raw URLs, cookies, and upstream responses never become user-visible diagnostics.
    val stage = when {
        source.kind == 3 && !source.runtimeApproved -> PlaybackFailureStage.RUNTIME_GATE
        msg.contains("档案") || msg.contains("批准") || msg.contains("摘要") -> PlaybackFailureStage.RUNTIME_GATE
        msg.contains("初始化") || msg.contains("保护壳") || msg.contains("保护运行包") || msg.contains("保护初始化类") || msg.contains("Spider ABI") -> PlaybackFailureStage.SPIDER_INIT
        msg.contains("嗅探") -> PlaybackFailureStage.WEB_SNIFF
        msg.contains("代理") -> PlaybackFailureStage.PROXY_LEASE
        else -> PlaybackFailureStage.PLAYER_CONTENT
    }
    val safeDetail = when {
        stage == PlaybackFailureStage.RUNTIME_GATE -> stage.label
        msg.contains("保护壳初始化失败[") || msg.contains("保护壳二级加载器未建立[") ||
            msg.contains("保护运行包未建立有效加载器[") || msg.contains("保护初始化类并非来自已审核运行包[") ||
            msg.contains("Spider ABI 不匹配[") ->
            msg.substringAfterLast(" · ").take(100)
        failure is kotlinx.coroutines.TimeoutCancellationException ||
            failure is java.net.SocketTimeoutException ||
            msg.contains("超时") -> "来源解析超时，请重试或更换线路"
        msg.contains("没有返回播放地址") || msg.contains("未返回有效播放地址") ->
            "来源未返回播放地址（网盘可能未登录/Cookie失效或资源已下架）"
        msg.contains("未启用网页嗅探") -> "此来源未开启网页嗅探，请在「来源」页开启后重试"
        msg.contains("自动轮询") -> "已自动轮询可用解析器均不可用，请切换线路或来源"
        msg.contains("代理") -> "来源本地播放代理失败，请返回重试或切换线路"
        msg.contains("网络") -> "解析网络请求失败，请检查网络或切换线路"
        else -> stage.label
    }
    return SourcePlaybackFailure(stage, failure, safeDetail)
}
