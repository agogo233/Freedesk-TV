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
        val showSpeedHudWhenHidden = boolean("showSpeedHudWhenHidden", false)
        val showMiniProgressWhenHidden = boolean("showMiniProgressWhenHidden", false)
        val danmakuEnabled = boolean("danmakuEnabled", false)
        val danmakuArea = text("danmakuArea", "TOP_QUARTER")
        val danmakuAlpha = number("danmakuAlpha", 75)
        val danmakuFontSize = number("danmakuFontSize", 24)
        val danmakuSpeedPct = number("danmakuSpeedPct", 100)
        val danmakuFilterSpecial = boolean("danmakuFilterSpecial", false)
        val audioOffsetMs = number("audioOffsetMs", 0)
        val audioDecoderMode = text("audioDecoderMode", "AUTO")
        val hdrColorMode = text("hdrColorMode", "AUTO")
        val dolbyVisionP7Mode = text("dolbyVisionP7Mode", "AUTO")
        val dolbyVisionRemoveL5 = boolean("dolbyVisionRemoveL5", false)
        val subtitleStylePreset = text("subtitleStylePreset", "BOX", "subtitle")
        val udpxyUrl = text("udpxyUrl", "")
        val searchConcurrency = number("searchConcurrency", 8)
        val disabledSearchSourceIds = text("disabledSearchSourceIds", "")
        val dlnaReceiverEnabled = boolean("dlnaReceiverEnabled", false)
        val dohEnabled = boolean("dohEnabled", true)
        val subtitleSize = number("fontSizeSp", 27, "subtitle")
        /** 手机扫码远程助手开机自启：默认关闭；开启后启动 App 即在后台自动监听局域网远程连接（0% 空闲 CPU）。 */
        val remoteAssistantAutoStart = boolean("remoteAssistantAutoStart", false)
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

    fun <T : Any> enqueue(key: Key<T>, change: (T) -> T): CompatFuture<Void> =
        CompatFuture.runAsync({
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

    fun submit(key: Any, operation: () -> CompatFuture<Void>): Boolean {
        // 同一设置项正在落盘时防重复提交；不同设置项允许串行排队，避免遥控器连续操作被静默丢弃。
        if (!savingKeys.add(key)) return false
        updateStatus("正在保存播放设置…")
        operation().whenComplete { _, failure ->
            scope.launch {
                savingKeys.remove(key)
                val reason = failure?.cause ?: failure
                updateStatus(when {
                    reason != null -> (reason as? IOException)?.message ?: (failure as? IOException)?.message ?: "播放设置保存失败，请重试"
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
