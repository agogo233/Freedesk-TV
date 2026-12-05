package com.freedesk.tv.youtube

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.unit.dp
import androidx.tv.material3.Text
import com.freedesk.tv.*
import kotlinx.coroutines.*
import java.io.IOException
import java.util.concurrent.CompletableFuture

@Composable internal fun YouTubeModuleSettings(settings: YouTubeSettings, close: () -> Unit,
    channelId: String = "", channelTitle: String = "", openOAuth: (() -> Unit)? = null, openAccount: (() -> Unit)? = null,
    checkNetwork: (suspend () -> String)? = null, cachedItems: () -> Int = { 0 }, clearCache: (() -> Unit)? = null,
    clearQueue: (() -> Unit)? = null, oauthConfigOpen: Boolean = false) {
    var section by remember { mutableStateOf(if (channelId.isNotBlank()) "频道覆盖" else "") }
    var revision by remember { mutableIntStateOf(0) }
    val context = LocalContext.current
    var format by remember(section) { mutableStateOf(TvDefaultFormat.parse(settings.preferredFormat()) ?: TvDefaultFormat(height = settings.preferredHeight().takeIf { it > 0 } ?: 720)) }
    val formatSupported = remember(format, section, revision) { section == "默认完整格式" && supportedTvQuality(format.option(), context) }
    val height = remember(revision) { settings.preferredHeight() }
    var report by remember { mutableStateOf("") }; var networkBusy by remember { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    var languageQuery by remember(section) { mutableStateOf("") }
    val scope = rememberCoroutineScope(); var networkJob by remember { mutableStateOf<Job?>(null) }
    val first = remember(section) { FocusRequester() }
    val oauthFocus = remember { FocusRequester() }
    var restoreOAuthFocus by remember { mutableStateOf(false) }
    val listState = remember(section) { androidx.compose.foundation.lazy.LazyListState() }
    val localCounts by produceState<Pair<Int, Int>?>(null, settings, section, revision) {
        value = null
        if (section == "账号与本机资料") try {
            value = withContext(Dispatchers.IO) { settings.readHistory().size to settings.queue().size }
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { report = "读取本机资料失败，请重试" }
    }
    fun back() {
        if (saving) return
        if (section.isBlank() || channelId.isNotBlank() && section == "频道覆盖") close() else section = when (section) {
            "字幕语言", "音轨语言" -> "字幕与音轨"
            "首页专题" -> "常规与目录"
            "频道字幕语言" -> "频道覆盖"
            "默认完整格式" -> "播放与画面"
            else -> ""
        }
    }
    LaunchedEffect(section) { networkJob?.cancel(); networkBusy = false; withFrameNanos { }; first.requestFocus() }
    val actions = mutableListOf<Triple<String, ActionGlyph, () -> Unit>>()
    fun row(label: String, icon: ActionGlyph = ActionGlyph.SETTINGS, action: () -> Unit) {
        actions += Triple(label, icon) { if (!saving) action() }
    }
    fun changed(action: () -> Unit) { if (!saving) { action(); revision++ } }
    fun finishSave(failure: Throwable?, afterSaved: () -> Unit = {}) {
        saving = false
        if (failure == null) { revision++; report = "本机资料已更新"; afterSaved() }
        else report = (failure as? IOException)?.message ?: "本机资料保存失败，请重试"
    }
    fun savePreference(afterSaved: () -> Unit = {}, enqueue: () -> com.freedesk.tv.CompatFuture<SnapshotWriteQueue.Result>) {
        if (saving) return
        saving = true; report = ""
        val pending = try { enqueue() } catch (failure: Exception) { finishSave(failure); return }
        pending.whenComplete { _, failure -> scope.launch { finishSave(failure, afterSaved) } }
    }
    fun saveChannel(change: (TvChannelPreference) -> TvChannelPreference) =
        savePreference { settings.enqueueChannelPreference(channelId, change) }
    fun changedOnIo(action: () -> Unit) {
        if (saving) return
        saving = true; report = ""
        scope.launch {
            try { withContext(Dispatchers.IO) { action() }; finishSave(null) }
            catch (failure: CancellationException) { throw failure }
            catch (failure: Exception) { finishSave(failure) }
            finally { saving = false }
        }
    }
    fun <T> cycle(values: List<T>, value: T) = values[(values.indexOf(value) + 1).mod(values.size)]
    fun names(values: List<String>): String = values.joinToString("、") { youtubeLanguages[it] ?: java.util.Locale.forLanguageTag(it).getDisplayName(java.util.Locale.SIMPLIFIED_CHINESE).ifBlank { it } }.ifBlank { "来源默认" }
    val channel = remember(settings, channelId, revision) { settings.channelPreference(channelId) }
    when (section) {
        "" -> for ((name, icon) in listOf("常规与目录" to ActionGlyph.HOME, "播放与画面" to ActionGlyph.PLAY,
            "字幕与音轨" to ActionGlyph.SUBTITLE, "遥控与控制条" to ActionGlyph.SETTINGS, "账号与本机资料" to ActionGlyph.USER, "网络与诊断" to ActionGlyph.NETWORK)) row(name, icon) { section = name }
        "常规与目录" -> {
            row("启动栏目：${settings.startSection()}") { changed { settings.saveStartSection(cycle(listOf("首页", "音乐", "直播", "短视频", "订阅", "历史"), settings.startSection())) } }
            row("滚动自动加载下一批：${if (settings.autoLoad()) "开启" else "关闭"}", ActionGlyph.NEXT) { changed { settings.saveAutoLoad(!settings.autoLoad()) } }
            row("首页专题显隐与顺序", ActionGlyph.SOURCES) { section = "首页专题" }
            row("目录排序：${if (settings.newestFirst()) "最新发布优先" else "来源顺序"}", ActionGlyph.SORT) { changed { settings.saveNewestFirst(!settings.newestFirst()) } }
            row("清理目录及播放准备缓存", ActionGlyph.DELETE) { clearCache?.invoke(); revision++; report = "已清理目录及播放准备缓存，当前分页状态保留" }
        }
        "播放与画面" -> {
            row("默认画质：${if (height == 0) "来源默认" else "${height}p"}${if (settings.preferredFormat().isNotBlank()) "（保留已选完整格式）" else ""}", ActionGlyph.DISPLAY) {
                changed { settings.savePreferredHeight(cycle(listOf(0, 144, 240, 360, 480, 720, 1080, 1440, 2160), height)); settings.clearPreferredFormat() }
            }
            row("默认完整格式：${TvDefaultFormat.parse(settings.preferredFormat())?.let { "${it.height}p/${it.fps}fps ${it.hdr.ifBlank { "SDR" }}" } ?: "来源默认"}", ActionGlyph.FILM) { section = "默认完整格式" }
            row("HDMI HDR兼容：${if (settings.hdmiHdrCompatibilityEnabled()) "开启" else "关闭"}", ActionGlyph.DISPLAY) {
                savePreference(enqueue = settings::enqueueToggleHdmiHdrCompatibility)
            }
            row("默认倍速：${settings.playbackSpeed()}×", ActionGlyph.SPEED) { changed { settings.savePlaybackSpeed(cycle(listOf(.5f, .75f, 1f, 1.25f, 1.5f, 2f), settings.playbackSpeed())) } }
            row("画面比例：${when (settings.aspect()) { "fill" -> "填充"; "zoom" -> "裁切放大"; else -> "保持完整" }}", ActionGlyph.ASPECT) { changed { settings.saveAspect(cycle(listOf("fit", "fill", "zoom"), settings.aspect())) } }
            row("单个视频循环：${if (settings.repeatVideo()) "开启" else "关闭"}", ActionGlyph.REPEAT) { changed { settings.saveRepeatVideo(!settings.repeatVideo()) } }
            row("自动下一视频：${if (settings.autoNext()) "开启" else "关闭"}", ActionGlyph.NEXT) { changed { settings.saveAutoNext(!settings.autoNext()) } }
            row("队列结束行为：${when (settings.queueMode()) { "loop" -> "列表循环"; "reverse" -> "倒序"; "random" -> "随机"; "exit" -> "返回列表"; else -> "顺序到末尾停止" }}", ActionGlyph.EPISODES) {
                changed { settings.saveQueueMode(cycle(listOf("next", "loop", "reverse", "random", "exit"), settings.queueMode())) }
            }
            row("播放后保留队列项目：${if (settings.keepPlayed()) "开启" else "关闭"}", ActionGlyph.EPISODES) { changed { settings.saveKeepPlayed(!settings.keepPlayed()) } }
        }
        "字幕与音轨" -> {
            row("默认字幕：${if (settings.captionsEnabled()) "开启" else "关闭"}", ActionGlyph.SUBTITLE) { changed { settings.saveCaptionsEnabled(!settings.captionsEnabled()) } }
            row("字幕优先语言：${names(settings.captionLanguages())}", ActionGlyph.SUBTITLE) { section = "字幕语言" }
            row("音轨优先语言：${names(settings.audioLanguages())}", ActionGlyph.AUDIO) { section = "音轨语言" }
            row("接受自动字幕：${if (settings.allowAutomaticCaptions()) "开启" else "关闭"}", ActionGlyph.SUBTITLE) { changed { settings.saveAllowAutomaticCaptions(!settings.allowAutomaticCaptions()) } }
            row("字幕大小：${settings.subtitleSize()}sp", ActionGlyph.DISPLAY) { changed { settings.saveSubtitleSize(cycle(listOf(16, 18, 22, 26, 32, 40), settings.subtitleSize())) } }
            row("字幕样式：${when (settings.subtitleStyle()) { "yellow" -> "黄字黑底"; "outline" -> "白字描边"; else -> "白字黑底" }}", ActionGlyph.SUBTITLE) { changed { settings.saveSubtitleStyle(cycle(listOf("standard", "yellow", "outline"), settings.subtitleStyle())) } }
            row("字幕底部位置：${settings.subtitleBottom()}%", ActionGlyph.SUBTITLE) { changed { settings.saveSubtitleBottom(cycle(listOf(8, 18, 28), settings.subtitleBottom())) } }
        }
        "默认完整格式" -> {
            row("画质高度：${format.height}p", ActionGlyph.DISPLAY) { format = format.copy(height = cycle(listOf(144, 240, 360, 480, 720, 1080, 1440, 2160), format.height)) }
            row("帧率：${format.fps}fps", ActionGlyph.DISPLAY) { format = format.copy(fps = cycle(listOf(24, 25, 30, 50, 60, 120), format.fps)) }
            row("颜色：${format.hdr.ifBlank { "SDR" }}", ActionGlyph.DISPLAY) { val hdr = cycle(listOf("", "HDR10", "HLG"), format.hdr); format = format.copy(hdr = hdr, codec = if (hdr.isNotBlank() && format.codec == "avc1") "vp09" else format.codec) }
            row("编码：${when (format.codec) { "vp09" -> "VP9"; "av01" -> "AV1"; "hvc1", "hev1" -> "HEVC"; else -> "H.264" }}", ActionGlyph.FILM) { val codec = cycle(listOf("avc1", "vp09", "av01", "hvc1"), format.codec); format = format.copy(codec = codec, hdr = if (codec == "avc1") "" else format.hdr) }
        }
        "遥控与控制条" -> {
            row("快进步长：${settings.seekSeconds()}秒", ActionGlyph.FORWARD) { changed { settings.saveSeekSeconds(cycle(listOf(5, 10, 15, 30, 60), settings.seekSeconds())) } }
            row("自动隐藏：${if (settings.hideSeconds() == 0) "保持显示" else "${settings.hideSeconds()}秒"}") { changed { settings.saveHideSeconds(cycle(listOf(0, 3, 4, 5, 10), settings.hideSeconds())) } }
            row("控制条：${if (settings.compactControls()) "紧凑图标" else "图标与文字"}") { changed { settings.saveCompactControls(!settings.compactControls()) } }
            row("快进快退按钮：${if (settings.controlVisible("seek")) "显示" else "隐藏"}", ActionGlyph.FORWARD) { changed { settings.saveControlVisible("seek", !settings.controlVisible("seek")) } }
            row("上下视频按钮：${if (settings.controlVisible("next")) "显示" else "隐藏"}", ActionGlyph.NEXT) { changed { settings.saveControlVisible("next", !settings.controlVisible("next")) } }
            row("恢复控制条默认", ActionGlyph.RESTORE) { changed { settings.resetControls() } }
        }
        "账号与本机资料" -> {
            if (openAccount != null) row("扫码与账号授权", ActionGlyph.LOGIN, openAccount)
            if (openOAuth != null) row("电视设备OAuth配置", ActionGlyph.SETTINGS) { restoreOAuthFocus = true; openOAuth() }
            row("清空本机观看历史" + localCounts?.first?.let { "（$it）" }.orEmpty(), ActionGlyph.DELETE) { changedOnIo { settings.clearHistory() } }
            if (clearQueue != null) row("清空本机待播队列" + localCounts?.second?.let { "（$it）" }.orEmpty(), ActionGlyph.DELETE) { clearQueue(); revision++ }
            row("清除全部频道播放偏好", ActionGlyph.RESTORE) { savePreference(enqueue = settings::enqueueClearChannelPreferences) }
        }
        "网络与诊断" -> {
            if (checkNetwork != null) row(if (networkBusy) "正在检查连接…" else "检查Google与YouTube连接", ActionGlyph.NETWORK) {
                if (!networkBusy) {
                    networkBusy = true; report = ""
                    networkJob = scope.launch { try { report = checkNetwork() } catch (e: CancellationException) { throw e } catch (_: Exception) { report = "连接检查失败，请稍后重试" } finally { networkBusy = false } }
                }
            }
            row("清理目录及播放准备缓存（${cachedItems()}个目录条目）", ActionGlyph.DELETE) { clearCache?.invoke(); revision++; report = "缓存已清理" }
        }
        "频道覆盖" -> {
            row("本频道倍速：${channel.speed?.let { "$it×" } ?: "使用全局"}", ActionGlyph.SPEED) { saveChannel { it.copy(speed = cycle(listOf(null, .5f, .75f, 1f, 1.25f, 1.5f, 2f), it.speed)) } }
            row("本频道字幕：${when (channel.captions) { true -> "开启"; false -> "关闭"; null -> "使用全局" }}", ActionGlyph.SUBTITLE) { saveChannel { it.copy(captions = cycle(listOf(null, true, false), it.captions)) } }
            row("本频道字幕语言：${channel.languages?.let(::names) ?: "使用全局"}", ActionGlyph.SUBTITLE) { section = "频道字幕语言" }
            row("本频道全部使用全局设置", ActionGlyph.RESTORE) { saveChannel { TvChannelPreference() } }
        }
    }
    if (oauthConfigOpen) return
    TvDialog(::back) {
        val windowFocused = LocalWindowInfo.current.isWindowFocused
        LaunchedEffect(windowFocused, restoreOAuthFocus) {
            if (windowFocused && restoreOAuthFocus) {
                repeat(8) {
                    withFrameNanos { }
                    if (runCatching { oauthFocus.requestFocus() }.getOrDefault(false)) {
                        restoreOAuthFocus = false
                        return@LaunchedEffect
                    }
                }
            }
        }
      Column(Modifier.widthIn(max = 720.dp).heightIn(max = 480.dp).background(Raised).padding(22.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(if (section.isBlank()) "YouTube模块设置" else section, color = Amber)
        LazyColumn(Modifier.weight(1f, fill = false), state = listState, verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (channelId.isNotBlank()) item { Text("${channelTitle.ifBlank { "本频道" }}：对后续打开的视频生效；本次手动选择优先。", color = Muted) }
            if (section == "遥控与控制条") item { Text("播放、设置和博主入口始终保留。方向键移动，确认执行；返回逐级关闭。隐藏按钮不禁用媒体快捷键。", color = Muted) }
            if (section == "播放与画面") item { Text("电视支持HDR但菜单无HDR时可开启；重新打开视频生效。", color = Muted) }
            if (section == "播放与画面") item { Text("当前兼容VP9 HDR10；其他HDR格式继续按系统能力判断。", color = Muted) }
            if (section == "首页专题") item { Text("推荐固定保留；确认切换专题显隐，上下移调整顺序。", color = Muted) }
            if (section in listOf("字幕语言", "音轨语言", "频道字幕语言")) {
                val values = when (section) { "音轨语言" -> settings.audioLanguages(); "频道字幕语言" -> channel.languages ?: settings.captionLanguages(); else -> settings.captionLanguages() }
                fun save(values: List<String>, afterSaved: () -> Unit = {}) {
                    when (section) {
                        "频道字幕语言" -> {
                            val languages = values.toList()
                            savePreference(afterSaved) { settings.enqueueChannelPreference(channelId) { it.copy(languages = languages) } }
                        }
                        "音轨语言" -> changed { settings.saveAudioLanguages(values); afterSaved() }
                        else -> changed { settings.saveCaptionLanguages(values); afterSaved() }
                    }
                }
                val options = (values.filterNot { it in youtubeLanguages }.map { it to java.util.Locale.forLanguageTag(it).getDisplayName(java.util.Locale.SIMPLIFIED_CHINESE) } + youtubeLanguages.toList())
                    .filter { languageQuery.isBlank() || it.first.contains(languageQuery, true) || it.second.contains(languageQuery, true) }
                val firstEnabled = options.indexOfFirst { values.size < 8 || it.first in values }
                item { Text("最多8种，依次回退，最后使用来源默认。当前：${names(values)}", color = Muted) }
                item { InputField(languageQuery, { languageQuery = it.take(40) }, "查找语言名称或代码", Modifier.fillMaxWidth()) }
                val customLanguage = tvLanguageList(listOf(languageQuery)).singleOrNull()?.takeIf { it !in youtubeLanguages && it !in values && values.size < 8 }
                if (customLanguage != null) item { TvAction("添加语言：${java.util.Locale.forLanguageTag(customLanguage).getDisplayName(java.util.Locale.SIMPLIFIED_CHINESE)}", glyph = ActionGlyph.PLUS) {
                    save(values + customLanguage) { languageQuery = ""; scope.launch { withFrameNanos { }; first.requestFocus() } }
                } }
                item { TvAction(if (section == "频道字幕语言") "字幕语言使用全局" else if (section == "音轨语言") "音轨语言使用来源默认" else "字幕语言使用来源默认", Modifier.then(if (firstEnabled < 0) Modifier.focusRequester(first) else Modifier), glyph = ActionGlyph.RESTORE) {
                    if (section == "频道字幕语言") saveChannel { it.copy(languages = null) } else save(emptyList())
                } }
                itemsIndexed(options, key = { _, entry -> entry.first }) { index, (code, label) ->
                    val rank = values.indexOf(code)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        TvAction(if (rank >= 0) "${rank + 1}. $label" else label, Modifier.weight(1f).then(if (index == firstEnabled) Modifier.focusRequester(first) else Modifier), selected = rank >= 0, enabled = rank >= 0 || values.size < 8, showIcon = false) { save(if (rank >= 0) values - code else values + code) }
                        TvAction("上移$label", enabled = rank > 0, glyph = ActionGlyph.UP, compact = true) { val moved = values.toMutableList(); moved.add(rank - 1, moved.removeAt(rank)); save(moved) }
                        TvAction("下移$label", enabled = rank >= 0 && rank < values.lastIndex, glyph = ActionGlyph.DOWN, compact = true) { val moved = values.toMutableList(); moved.add(rank + 1, moved.removeAt(rank)); save(moved) }
                    }
                }
            } else if (section == "首页专题") {
                val ids = settings.homeTopicIds()
                itemsIndexed(youtubeHomeTopics) { index, topic ->
                    val rank = ids.indexOf(topic.id)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        TvAction(if (rank >= 0) "${rank + 1}. ${topic.label}" else topic.label, Modifier.weight(1f).then(if (index == 1) Modifier.focusRequester(first) else Modifier), enabled = topic.id != "default", selected = rank >= 0, showIcon = false) { changed { settings.saveHomeTopicIds(if (rank >= 0) ids - topic.id else ids + topic.id) } }
                        TvAction("上移${topic.label}", enabled = rank > 1, glyph = ActionGlyph.UP, compact = true) { changed { val moved = ids.toMutableList(); moved.add(rank - 1, moved.removeAt(rank)); settings.saveHomeTopicIds(moved) } }
                        TvAction("下移${topic.label}", enabled = rank > 0 && rank < ids.lastIndex, glyph = ActionGlyph.DOWN, compact = true) { changed { val moved = ids.toMutableList(); moved.add(rank + 1, moved.removeAt(rank)); settings.saveHomeTopicIds(moved) } }
                    }
                }
                item { TvAction("恢复全部首页专题", glyph = ActionGlyph.RESTORE) { changed { settings.saveHomeTopicIds(youtubeHomeTopics.map { it.id }) } } }
            } else itemsIndexed(actions) { index, action ->
                TvAction(action.first, Modifier.fillMaxWidth().then(if (index == 0) Modifier.focusRequester(first) else Modifier)
                    .then(if (action.first == "电视设备OAuth配置") Modifier.focusRequester(oauthFocus) else Modifier), glyph = action.second, onClick = action.third)
            }
            if (section == "默认完整格式") {
                item { Text(if (formatSupported) "优先匹配此格式；来源缺少时回退至可播放格式。" else "当前设备未声明支持此组合，请调整选项。", color = Muted) }
                item { TvAction("应用默认完整格式", Modifier.fillMaxWidth(), enabled = formatSupported, glyph = ActionGlyph.CHECK) {
                    changed { settings.savePreferredHeight(format.height); settings.savePreferredFormat(format.option()) }; section = "播放与画面"
                } }
                item { TvAction("默认格式使用来源默认", Modifier.fillMaxWidth(), glyph = ActionGlyph.RESTORE) { changed { settings.savePreferredHeight(0); settings.clearPreferredFormat() }; section = "播放与画面" } }
            }
        }
        if (saving || report.isNotBlank()) Text(if (saving) "正在保存本机资料…" else report, color = Amber)
        TvAction(if (section.isBlank() || channelId.isNotBlank() && section == "频道覆盖") "关闭设置" else "返回设置", Modifier.fillMaxWidth(), glyph = ActionGlyph.BACK, onClick = ::back)
      }
    }
}
