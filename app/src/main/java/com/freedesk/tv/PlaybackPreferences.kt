package com.freedesk.tv

import android.app.Activity
import android.content.Context
import android.content.SharedPreferences
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import java.io.IOException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/** Existing playback, subtitle and live preference files, with a single writer. */
internal class PlaybackPreferences(context: Context) {
    private val storeContext: Context = if (context is Activity) context.applicationContext else context

    class Key<T : Any> internal constructor(
        internal val file: String, internal val name: String,
        internal val read: (SharedPreferences) -> T, internal val put: (SharedPreferences.Editor, T) -> Unit,
    )

    companion object {
        private fun boolean(name: String, default: Boolean, file: String = "playback") =
            Key(file, name, { it.getBoolean(name, default) }) { editor, value -> editor.putBoolean(name, value) }
        private fun number(name: String, default: Int, file: String = "playback") =
            Key(file, name, { it.getInt(name, default) }) { editor, value -> editor.putInt(name, value) }
        private fun language(name: String) =
            Key("playback", name, { it.getString(name, "").orEmpty() }) { editor, value -> editor.putString(name, value) }
        private fun text(name: String, default: String, file: String = "playback") =
            Key(file, name, { it.getString(name, default) ?: default }) { editor, value -> editor.putString(name, value) }

        val autoNext = boolean("autoNext", true)
        val compatibilityOutput = boolean("compatibilityOutput", false)
        val seekStep = number("seekStepSeconds", 10)
        val hideSeconds = number("controlsHideSeconds", 6)
        val aspectMode = text("aspectMode", "FIT")
        val bufferPreset = text("bufferPreset", "BALANCED")
        val multiThreadRange = boolean("multiThreadRange", true)
        /** 控条隐藏后右上角「网速 + 时间」极简微 HUD：默认关闭，保持纯净观影与静置 0 帧。 */
        val showSpeedHudWhenHidden = boolean("showSpeedHudWhenHidden", false)
        /** 控条隐藏后底边 4dp「迷你进度条」：默认关闭，保持纯净观影与静置 0 帧。 */
        val showMiniProgressWhenHidden = boolean("showMiniProgressWhenHidden", false)
        /** 弹幕总开关：默认关闭，按需开启。 */
        val danmakuEnabled = boolean("danmakuEnabled", false)
        /** 弹幕显示区域：TOP_QUARTER / TOP_HALF / FULL */
        val danmakuArea = text("danmakuArea", "TOP_QUARTER")
        /** 弹幕不透明度百分比：50 / 75 / 90 / 100 */
        val danmakuAlpha = number("danmakuAlpha", 75)
        /** 弹幕字号 sp：20 / 24 / 28 */
        val danmakuFontSize = number("danmakuFontSize", 24)
        /** 弹幕滚动速度（百分数）：80 / 100 / 125 */
        val danmakuSpeedPct = number("danmakuSpeedPct", 100)
        /** 屏蔽底部/彩色弹幕 */
        val danmakuFilterSpecial = boolean("danmakuFilterSpecial", false)
        /** 音画同步偏移（毫秒）：-2000 .. +2000，步进 50ms */
        val audioOffsetMs = number("audioOffsetMs", 0)
        /** 音频解码策略：AUTO（硬解+FFmpeg） / FFMPEG_PREFER（音频软解优先） */
        val audioDecoderMode = text("audioDecoderMode", "AUTO")
        /** HDR / 杜比视界色彩策略：AUTO（自动匹配） / FORCE_SDR（HDR/DV→SDR 校正） / PASSTHROUGH（原始直通） */
        val hdrColorMode = text("hdrColorMode", "AUTO")
        /** 双层杜比视界 (Profile 7) 策略：AUTO / CONVERT_P8 / HDR10_BASE / PASSTHROUGH */
        val dolbyVisionP7Mode = text("dolbyVisionP7Mode", "AUTO")
        /** P7→P8.1 实时转译时移除 L5 有效画面裁剪元数据（避免个别片源遮黑字幕或控条） */
        val dolbyVisionRemoveL5 = boolean("dolbyVisionRemoveL5", false)
        /** 外挂字幕外观预设：OUTLINE（白字描边） / BOX（柔和黑底框） / CINEMA_GOLD（暖黄影院字） */
        val subtitleStylePreset = text("subtitleStylePreset", "BOX", "subtitle")
        /** 局域网 udpxy 组播代理地址（如 http://192.168.1.1:4022） */
        val udpxyUrl = text("udpxyUrl", "")
        /** 多源搜索并发线程数：默认 8（可选 4 / 8 / 12）。 */
        val searchConcurrency = number("searchConcurrency", 8)
        /** 聚合搜索中用户主动屏蔽的来源 ID（逗号分隔），默认为空（全部已启用源均参与搜索）。 */
        val disabledSearchSourceIds = text("disabledSearchSourceIds", "")
        /** DLNA / UPnP 投屏接收端开关：默认关闭，开启后在局域网广播 Freedesk-TV 接收投屏。 */
        val dlnaReceiverEnabled = boolean("dlnaReceiverEnabled", false)
        /** 手机扫码远程助手开机自启：默认关闭；开启后启动 App 即在后台自动监听局域网远程连接（0% 空闲 CPU）。 */
        val remoteAssistantAutoStart = boolean("remoteAssistantAutoStart", false)
        /** 安全 DNS（DoH）总开关：默认开启。 */
        val dohEnabled = boolean("dohEnabled", true)
        val subtitleSize = number("fontSizeSp", 27, "subtitle")
        val subtitleBottom = number("bottomInsetDp", 150, "subtitle")
        val audioLanguage = language("audioLanguage")
        val subtitleLanguage = language("subtitleLanguage")
        val previewMute = boolean("previewMute", false, "live")

        private val executor = Executors.newSingleThreadExecutor { task ->
            Thread(task, "playback-preferences").apply { isDaemon = true }
        }
        private val publication = Any()
        private data class Pending(val prefs: SharedPreferences, val key: Key<*>, val previous: Any)
        private var pending: Pending? = null
        private val committed = MutableStateFlow(0L)
        val revision = committed.asStateFlow()
        private val committedAutoNext = MutableStateFlow(0L)
        val autoNextRevision = committedAutoNext.asStateFlow()
    }

    private val playback by lazy { storeContext.getSharedPreferences("playback", Context.MODE_PRIVATE) }
    private val subtitle by lazy { storeContext.getSharedPreferences("subtitle", Context.MODE_PRIVATE) }
    private val live by lazy { storeContext.getSharedPreferences("live", Context.MODE_PRIVATE) }
    private fun prefs(key: Key<*>) = when (key.file) {
        "subtitle" -> subtitle
        "live" -> live
        else -> playback
    }

    operator fun <T : Any> get(key: Key<T>): T {
        val target = prefs(key)
        return synchronized(publication) {
            val writing = pending
            if (writing?.prefs === target && writing.key === key) {
                // The very same typed key stored this value.
                @Suppress("UNCHECKED_CAST")
                writing.previous as T
            } else key.read(target)
        }
    }

    fun <T : Any> enqueue(key: Key<T>, change: (T) -> T): CompletableFuture<Void> =
        CompletableFuture.runAsync({
            val target = prefs(key)
            val previous = key.read(target)
            val next = change(previous)
            if (previous != next) {
                val present = target.contains(key.name)
                synchronized(publication) { pending = Pending(target, key, previous) }
                try {
                    if (!target.edit().also { key.put(it, next) }.commit()) {
                        val restored = target.edit().also {
                            if (present) key.put(it, previous) else it.remove(key.name)
                        }.commit()
                        throw IOException(if (restored) "播放设置保存失败，请重试" else "原播放设置恢复未能保存，请重试")
                    }
                } finally {
                    synchronized(publication) { pending = null }
                }
                committed.value++
                if (key === autoNext) committedAutoNext.value++
                if (key === dohEnabled && next is Boolean) NetworkRulesStore.setDohEnabled(next)
                if (key === audioOffsetMs && next is Int) AudioSyncController.setOffsetMs(next)
            }
        }, executor)
}

@Composable internal fun rememberPlaybackPreferences(): PlaybackPreferences {
    val raw = LocalContext.current
    val target = if (raw is Activity) raw.applicationContext else raw
    return remember(target) { PlaybackPreferences(target) }
}

internal class KeyedSaveQueue(private val scope: CoroutineScope, private val onStatus: (String) -> Unit = {}) {
    var status: String = ""
        private set
    private val savingKeys = mutableSetOf<Any>()

    private fun updateStatus(value: String) {
        status = value
        onStatus(value)
    }

    fun submit(key: Any, operation: () -> CompletableFuture<Void>): Boolean {
        // 同一设置项正在落盘时防重复提交；不同设置项允许串行排队，避免遥控器连续操作被静默丢弃。
        if (!savingKeys.add(key)) return false
        updateStatus("正在保存播放设置…")
        operation().whenComplete { _, failure ->
            scope.launch {
                savingKeys.remove(key)
                val reason = (failure as? java.util.concurrent.CompletionException)?.cause ?: failure
                updateStatus(when {
                    reason != null -> (reason as? IOException)?.message ?: "播放设置保存失败，请重试"
                    savingKeys.isNotEmpty() -> "正在保存播放设置…"
                    else -> ""
                })
            }
        }
        return true
    }
}

@Stable
internal class PlaybackPreferenceEditor(private val store: PlaybackPreferences, scope: CoroutineScope) {
    var status by mutableStateOf("")
        private set
    private val queue = KeyedSaveQueue(scope) { status = it }

    fun <T : Any> set(key: PlaybackPreferences.Key<T>, value: T) = save(key) { value }
    fun toggle(key: PlaybackPreferences.Key<Boolean>) = save(key) { !it }

    private fun <T : Any> save(key: PlaybackPreferences.Key<T>, change: (T) -> T) {
        queue.submit(key) { store.enqueue(key, change) }
    }
}

@Composable internal fun rememberPlaybackPreferenceEditor(store: PlaybackPreferences): PlaybackPreferenceEditor {
    val scope = rememberCoroutineScope()
    return remember(store, scope) { PlaybackPreferenceEditor(store, scope) }
}
