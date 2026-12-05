package com.freedesk.tv

import android.os.Bundle
import android.util.LruCache

/** Bounded, per-queue-item counters; never retain request URLs or headers. */
internal class PlaybackLoadTiming {
    private class Entry {
        var selectedAt = 0L; var resolutionMs = -1L; var required = false
        var firstFrameMs = -1L; var bytes = 0L; var loadMs = 0L; var loads = 0; var errors = 0
    }
    private val entries = LruCache<String, Entry>(64)
    @Synchronized fun start(id: String, required: Boolean = false) { entries.put(id, Entry().apply { this.required = required }) }
    @Synchronized fun resolved(id: String, durationMs: Long, required: Boolean) {
        entries.get(id)?.apply { resolutionMs = durationMs; this.required = required }
    }
    @Synchronized fun selected(id: String, at: Long) { entries.get(id)?.apply { if (selectedAt == 0L) selectedAt = at } }
    @Synchronized fun frame(id: String, at: Long) {
        entries.get(id)?.apply { if (firstFrameMs < 0 && selectedAt > 0 && at >= selectedAt) firstFrameMs = at - selectedAt }
    }
    @Synchronized fun loaded(id: String, bytes: Long, durationMs: Long) {
        entries.get(id)?.apply { this.bytes += bytes.coerceAtLeast(0); loadMs += durationMs.coerceAtLeast(0); loads++ }
    }
    @Synchronized fun error(id: String) { entries.get(id)?.apply { errors++ } }
    @Synchronized fun snapshot(id: String): Bundle = Bundle().apply {
        entries.get(id)?.let {
            putBoolean("loadTimingKnown", true); putBoolean("sourceResolutionRequired", it.required)
            putLong("sourceResolutionMs", it.resolutionMs); putLong("selectedToFirstFrameMs", it.firstFrameMs)
            putLong("completedLoadBytes", it.bytes); putLong("completedLoadDurationMs", it.loadMs)
            putInt("completedLoads", it.loads); putInt("mediaLoadErrors", it.errors)
        }
    }
}

internal fun measuredLoadInfo(snapshot: Bundle?, mediaId: String): List<String> {
    val valid = snapshot?.takeIf { mediaId.isNotBlank() && it.getString("nativeMediaId") == mediaId && it.getBoolean("loadTimingKnown") }
        ?: return listOf("加载阶段 · 尚无当前媒体记录")
    val resolution = if (!valid.getBoolean("sourceResolutionRequired")) "无需来源解析" else valid.getLong("sourceResolutionMs", -1).let { if (it >= 0) "$it ms" else "尚未完成" }
    val frame = valid.getLong("selectedToFirstFrameMs", -1).let { if (it >= 0) "$it ms" else "尚未报告视频首帧" }
    return listOf("来源解析 · $resolution", "进入播放项至视频首帧 · $frame",
        "媒体加载 · 已完成 ${valid.getInt("completedLoads")} 次 · ${valid.getLong("completedLoadBytes") / 1024} KiB · 累计 ${valid.getLong("completedLoadDurationMs")} ms · 出错 ${valid.getInt("mediaLoadErrors")} 次",
        "加载统计属于当前播放项，包含已完成的清单和媒体请求；并行请求耗时相加，不能当作带宽或下载速度。")
}
