package com.freedesk.tv

import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.focusRestorer
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private class PlaybackSettings(preferences: PlaybackPreferences) {
    val autoNext = preferences[PlaybackPreferences.autoNext]
    val seekStep = preferences[PlaybackPreferences.seekStep]
    val controlsHide = preferences[PlaybackPreferences.hideSeconds]
    val aspectMode = preferences[PlaybackPreferences.aspectMode]
    val bufferPreset = preferences[PlaybackPreferences.bufferPreset]
    val multiThreadRange = preferences[PlaybackPreferences.multiThreadRange]
    val showSpeedHud = preferences[PlaybackPreferences.showSpeedHudWhenHidden]
    val showMiniProgress = preferences[PlaybackPreferences.showMiniProgressWhenHidden]
    val danmakuEnabled = preferences[PlaybackPreferences.danmakuEnabled]
    val searchConcurrency = preferences[PlaybackPreferences.searchConcurrency]
    val dlnaReceiverEnabled = preferences[PlaybackPreferences.dlnaReceiverEnabled]
    val remoteAssistantAutoStart = preferences[PlaybackPreferences.remoteAssistantAutoStart]
    val dohEnabled = preferences[PlaybackPreferences.dohEnabled]
    val udpxyUrl = preferences[PlaybackPreferences.udpxyUrl]
    val audioOffsetMs = preferences[PlaybackPreferences.audioOffsetMs]
    val audioDecoderMode = preferences[PlaybackPreferences.audioDecoderMode]
    val dolbyVisionP7Mode = preferences[PlaybackPreferences.dolbyVisionP7Mode]
    val dolbyVisionRemoveL5 = preferences[PlaybackPreferences.dolbyVisionRemoveL5]
    val audioLanguage = preferences[PlaybackPreferences.audioLanguage]
    val subtitleLanguage = preferences[PlaybackPreferences.subtitleLanguage]
    val compatibilityOutput = preferences[PlaybackPreferences.compatibilityOutput]
    val subtitleSize = preferences[PlaybackPreferences.subtitleSize]
    val subtitleBottom = preferences[PlaybackPreferences.subtitleBottom]
    val liveMute = preferences[PlaybackPreferences.previewMute]
}

private class UpdateSettings(context: Context) {
    val updatePreferences = context.getSharedPreferences("updates", Context.MODE_PRIVATE)
    var feedUrl by mutableStateOf(updatePreferences.getString("feed", "").orEmpty().ifBlank { BuildConfig.UPDATE_FEED_URL })
    var updateChannel by mutableStateOf(updatePreferences.getString("channel", if (BuildConfig.DEBUG) "test" else "stable") ?: "stable")
    var updateUrl by mutableStateOf("")
}

private enum class AppearanceRow { THEME, DAY_NIGHT, TEXT_SCALE, SAFE_INSET, MOTION, LAYOUT }
private val appearanceScales = listOf(100, 125, 150, 175, 200)
private val appearanceInsets = listOf(0, 16, 32, 48)

@Composable internal fun SettingsPage(state: AppState, model: AppModel, firstAction: FocusRequester,
    themesEnabled: Boolean, onSeason: (TvSeason) -> Unit,
    textScale: Int, onTextScale: (Int) -> Unit, safeInset: Int, onSafeInset: (Int) -> Unit,
    reduceMotion: Boolean, onReduceMotion: () -> Unit, lowPower: Boolean, onLowPower: () -> Unit,
    showSources: Boolean, onShowSources: () -> Unit, showChannels: Boolean, onShowChannels: () -> Unit, showHistory: Boolean, onShowHistory: () -> Unit,
    requestLan: () -> Unit, openDiagnostics: () -> Unit, openMusicTab: (String) -> Unit,
    openPairing: () -> Unit = {}, remoteStatusSummary: String = "", exportMigration: () -> Unit = {}, importMigrationFile: () -> Unit = {},
    compactLayout: Boolean = false, onCompactLayout: () -> Unit = {}, onResetDisplay: () -> Unit = {},
    autoDayNight: Boolean = false, onAutoDayNight: () -> Unit = {}, onPreviewTheme: (TvThemeId?) -> Unit = {},
    leftRailFocus: FocusRequester? = null) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val groups = listOf("外观", "播放", "音乐", "网络", "来源与运行时", "存储", "更新", "诊断", "关于")
    var group by rememberSaveable { mutableStateOf("外观") }
    // Keep each lazy content pass tied to the group from this composition.
    val selectedGroup = group
    DisposableEffect(Unit) { onDispose { onPreviewTheme(null) } }
    LaunchedEffect(selectedGroup) { if (selectedGroup != "外观") onPreviewTheme(null) }
    val groupFocus = remember { FocusRequester() }
    val settingsContentFocus = remember { FocusRequester() }
    val settingsList = key(selectedGroup) { rememberLazyListState() }
    val appearanceFirstAction = remember { FocusRequester() }
    val appearanceScaleFocus = remember { FocusRequester() }
    val appearanceInsetFocus = remember { FocusRequester() }
    val appearancePerformanceFocus = remember { FocusRequester() }
    val inputMode = LocalInputModeManager.current.inputMode
    val settingsWindowFocused = LocalWindowInfo.current.isWindowFocused
    var appearancePicker by rememberSaveable { mutableStateOf<AppearanceRow?>(null) }
    var pendingAppearanceFocus by remember { mutableStateOf<Pair<AppearanceRow, FocusRequester>?>(null) }
    fun keepAppearanceFocus(row: AppearanceRow, target: FocusRequester) {
        pendingAppearanceFocus = row to target
    }
    fun closeAppearancePicker() {
        when (appearancePicker) {
            AppearanceRow.TEXT_SCALE -> keepAppearanceFocus(AppearanceRow.TEXT_SCALE, appearanceScaleFocus)
            AppearanceRow.SAFE_INSET -> keepAppearanceFocus(AppearanceRow.SAFE_INSET, appearanceInsetFocus)
            AppearanceRow.MOTION -> keepAppearanceFocus(AppearanceRow.MOTION, appearancePerformanceFocus)
            else -> Unit
        }
        appearancePicker = null
    }
    LaunchedEffect(pendingAppearanceFocus, group, textScale, safeInset, compactLayout, settingsWindowFocused) {
        val (row, target) = pendingAppearanceFocus ?: return@LaunchedEffect
        if (!settingsWindowFocused) return@LaunchedEffect
        if (group == "外观") {
            withFrameNanos { }
            val layout = settingsList.layoutInfo
            val visible = layout.visibleItemsInfo.firstOrNull { it.index == row.ordinal }
            if (visible == null || visible.offset < layout.viewportStartOffset || visible.offset + visible.size > layout.viewportEndOffset)
                settingsList.scrollToItem(row.ordinal)
            if (inputMode == InputMode.Keyboard) {
                for (frame in 1..8) {
                    withFrameNanos { }
                    if (runCatching { target.requestFocus() }.getOrDefault(false)) break
                }
            }
        }
        pendingAppearanceFocus = null
    }
    val playbackPreferences = rememberPlaybackPreferences()
    val playbackEdit = rememberPlaybackPreferenceEditor(playbackPreferences)
    var playback by remember(playbackPreferences) { mutableStateOf<PlaybackSettings?>(null) }
    var updates by remember(context) { mutableStateOf<UpdateSettings?>(null) }
    var preferenceRetry by remember { mutableIntStateOf(0) }
    var preferenceReadFailed by remember(context, selectedGroup, preferenceRetry) { mutableStateOf(false) }
    LaunchedEffect(context, selectedGroup, preferenceRetry) {
        try {
            when (selectedGroup) {
                "播放", "网络" -> PlaybackPreferences.revision.collect {
                    playback = withContext(Dispatchers.IO) { PlaybackSettings(playbackPreferences) }
                }
                "更新" -> if (updates == null) {
                    updates = withContext(Dispatchers.IO) { UpdateSettings(context) }
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            preferenceReadFailed = true
        }
    }
    var confirmClean by remember { mutableStateOf<String?>(null) }
    var showWebDavBackup by remember { mutableStateOf(false) }
    var udpxyDraft by remember { mutableStateOf("") }
    var udpxyInitialized by remember { mutableStateOf(false) }
    var udpxyStatus by remember { mutableStateOf("") }
    LaunchedEffect(playback?.udpxyUrl) {
        val saved = playback?.udpxyUrl ?: return@LaunchedEffect
        if (!udpxyInitialized) {
            udpxyDraft = saved
            udpxyInitialized = true
        }
    }
    var cacheSizes by remember { mutableStateOf(mapOf<String, Long>()) }
    var cleanResult by remember { mutableStateOf("") }
    fun reloadSizes() { scope.launch { cacheSizes = withContext(Dispatchers.IO) { computeCacheSizes(context) } } }
    LaunchedEffect(group) {
        if (group == "存储") cacheSizes = withContext(Dispatchers.IO) { computeCacheSizes(context) }
    }
    @Composable fun category(name: String, enterContent: Key, modifier: Modifier = Modifier, listRow: Boolean = false,
                             horizontalPadding: Dp? = null) {
        val categoryModifier = modifier.then(if (name == "外观") Modifier.focusRequester(firstAction).focusRequester(groupFocus) else Modifier)
            .onPreviewKeyEvent { event ->
                event.type == KeyEventType.KeyDown && event.key == enterContent && settingsContentFocus.requestFocus()
            }
        val glyph = when (name) {
            "外观" -> ActionGlyph.DISPLAY
            "来源与运行时" -> ActionGlyph.SOURCES
            "存储" -> ActionGlyph.DATABASE
            "更新" -> ActionGlyph.REFRESH
            else -> actionGlyph(name)
        }
        TvAction(name, categoryModifier, selected = group == name, listRow = listRow, navigationItem = listRow, glyph = glyph, horizontalPadding = horizontalPadding,
            contentAlignment = if (listRow) Alignment.CenterStart else Alignment.Center) { group = name; cleanResult = "" }
    }
    @Composable fun settingsContent(modifier: Modifier) {
        val rowSpacing = Arrangement.spacedBy(12.dp)
        val currentPlayback = playback
        val currentUpdates = updates
        LazyColumn(modifier.focusRequester(settingsContentFocus).focusRestorer().focusGroup().testTag("settings-content"),
            state = settingsList, contentPadding = PaddingValues(start = 8.dp, top = 6.dp, end = 8.dp, bottom = 28.dp),
            verticalArrangement = if (selectedGroup == "外观") Arrangement.spacedBy(8.dp) else rowSpacing) {
            val awaitingPreferences = (selectedGroup == "播放" && currentPlayback == null) ||
                (selectedGroup == "更新" && currentUpdates == null)
            if (awaitingPreferences || preferenceReadFailed) {
                item {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(if (selectedGroup == "更新") "应用更新" else selectedGroup, fontSize = 22.sp)
                        if (preferenceReadFailed) {
                            Text("${selectedGroup}设置读取失败", color = Amber)
                            TvAction("重试读取") { preferenceRetry++ }
                        } else {
                            Text("正在读取${selectedGroup}设置…", color = Muted)
                        }
                    }
                }
                return@LazyColumn
            }
            when (selectedGroup) {
                "外观" -> {
                    item(key = "appearance-theme") {
                        val fontScale = LocalTvDisplay.current.effectiveFontScale.coerceAtLeast(1f)
                        val activeTheme = LocalTvDisplay.current.season
                        val effectiveTheme = LocalEffectiveTheme.current
                        BoxWithConstraints(Modifier.fillMaxWidth().onFocusChanged { if (!it.hasFocus) onPreviewTheme(null) }) {
                            val glassColumns = if (maxWidth >= (340 * fontScale).dp && fontScale < 1.5f) 2 else 1
                            val seasonColumns = when {
                                fontScale >= 1.5f || maxWidth < (340 * fontScale).dp -> 1
                                maxWidth >= (680 * fontScale).dp -> 4
                                else -> 2
                            }
                            Column(verticalArrangement = Arrangement.spacedBy(7.dp)) {
                                FlowRow(
                                    Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                                    verticalArrangement = Arrangement.spacedBy(4.dp),
                                    itemVerticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Text("主题风格", fontSize = 24.sp, fontWeight = FontWeight.SemiBold)
                                    val statusNote = if (autoDayNight) {
                                        "当前生效：${effectiveTheme.title}（跟随日夜自动切换）"
                                    } else {
                                        "当前：${activeTheme.title} · 遥控器移动可实时预览"
                                    }
                                    Text(statusNote, color = Muted, fontSize = 14.sp)
                                }
                                Text("旗舰液态玻璃（2 套 · 柔雾流光背景）", color = Muted, fontSize = 14.sp, fontWeight = FontWeight.Medium)
                                TvThemeId.glassThemes.chunked(glassColumns).forEach { row ->
                                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                        row.forEach { option ->
                                            ThemeSwatch(
                                                season = option,
                                                active = option == activeTheme,
                                                enabled = themesEnabled,
                                                modifier = Modifier.weight(1f),
                                                onFocused = { onPreviewTheme(option) },
                                            ) {
                                                onPreviewTheme(null)
                                                onSeason(option)
                                            }
                                        }
                                    }
                                }
                                Text("四季极简纯色（4 套 · 零背景图 · 极致流畅）", color = Muted, fontSize = 14.sp, fontWeight = FontWeight.Medium)
                                TvThemeId.seasonThemes.chunked(seasonColumns).forEach { row ->
                                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                        row.forEach { option ->
                                            ThemeSwatch(
                                                season = option,
                                                active = option == activeTheme,
                                                enabled = themesEnabled,
                                                modifier = Modifier.weight(1f),
                                                onFocused = { onPreviewTheme(option) },
                                            ) {
                                                onPreviewTheme(null)
                                                onSeason(option)
                                            }
                                        }
                                        repeat(seasonColumns - row.size) { Spacer(Modifier.weight(1f)) }
                                    }
                                }
                            }
                        }
                    }
                    item(key = "appearance-daynight") {
                        TvSettingRow(
                            title = "日夜自动切换旗舰主题",
                            valueText = if (autoDayNight) "已开启" else "关闭",
                            supportingText = "开启后 19:00–07:00 自动使用黑金曜石，07:00–19:00 自动使用晴空棱镜",
                            active = autoDayNight,
                            onClick = onAutoDayNight,
                        )
                    }
                    item(key = "appearance-text-scale") {
                        TvSettingRow(
                            title = "字号缩放",
                            valueText = "$textScale%",
                            modifier = Modifier.focusRequester(appearanceScaleFocus),
                            onClick = { appearancePicker = AppearanceRow.TEXT_SCALE },
                        )
                    }
                    item(key = "appearance-inset") {
                        TvSettingRow(
                            title = "安全边距",
                            valueText = if (safeInset == 0) "关闭" else "${safeInset}dp",
                            modifier = Modifier.focusRequester(appearanceInsetFocus),
                            onClick = { appearancePicker = AppearanceRow.SAFE_INSET },
                        )
                    }
                    item(key = "appearance-motion") {
                        TvSettingRow(
                            title = "动效策略",
                            valueText = if (reduceMotion) "减少动态" else "跟随系统",
                            modifier = Modifier.focusRequester(appearancePerformanceFocus),
                            onClick = { appearancePicker = AppearanceRow.MOTION },
                        )
                    }
                    item(key = "appearance-layout") {
                        TvSettingRow(
                            title = "界面空间比例",
                            valueText = if (compactLayout) "自适应比例" else "系统原始比例",
                            modifier = Modifier.focusRequester(appearanceFirstAction),
                            active = compactLayout,
                            onClick = {
                                keepAppearanceFocus(AppearanceRow.LAYOUT, appearanceFirstAction)
                                onCompactLayout()
                            },
                        )
                    }
                    item(key = "appearance-low-power") {
                        TvSettingRow(
                            title = "低配模式",
                            valueText = if (lowPower) "已开启" else "关闭",
                            supportingText = "关闭背景图与装饰动效、降低封面分辨率，适合老旧低内存盒子",
                            active = lowPower,
                            onClick = onLowPower,
                        )
                    }
                    item(key = "appearance-reset") {
                        TvSurfaceCard(focused = false, modifier = Modifier.fillMaxWidth(), cornerRadius = 14.dp) {
                            Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text("主应用与 YouTube 共用 · 当前视口 ${LocalTvDisplay.current.layoutWidth.toInt()}×${LocalTvDisplay.current.layoutHeight.toInt()}dp · 有效字号 ${(LocalTvDisplay.current.effectiveFontScale * 100).toInt()}%", color = Muted, fontSize = 14.sp)
                                Text("安全边距只移动控件，视频保留原画幅。", color = Muted, fontSize = 14.sp)
                                TvAction("恢复默认显示", onClick = onResetDisplay)
                            }
                        }
                    }
                    item(key = "appearance-home") {
                        TvSurfaceCard(focused = false, modifier = Modifier.fillMaxWidth(), cornerRadius = 14.dp) {
                            Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                Text("首页行显示", color = Ink, fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
                                FlowRow(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                    TvAction(if (showSources) "来源快捷入口：显示" else "来源快捷入口：隐藏", selected = showSources, categoryChip = true) { onShowSources() }
                                    TvAction(if (showChannels) "常用频道：显示" else "常用频道：隐藏", selected = showChannels, categoryChip = true) { onShowChannels() }
                                    TvAction(if (showHistory) "继续观看：显示" else "继续观看：隐藏", selected = showHistory, categoryChip = true) { onShowHistory() }
                                }
                            }
                        }
                    }
                }
                "播放" -> with(requireNotNull(currentPlayback)) {
                    item {
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            Text("播放设置", color = Ink, fontSize = 24.sp, fontWeight = FontWeight.SemiBold)
                            if (playbackEdit.status.isNotBlank()) TvBadgePill(playbackEdit.status, tint = Amber, solidTint = true)
                        }
                    }
                    @Composable fun playbackChoiceCard(title: String, subtitle: String = "", content: @Composable () -> Unit) {
                        TvSurfaceCard(focused = false, modifier = Modifier.fillMaxWidth(), cornerRadius = 14.dp) {
                            Row(
                                Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(16.dp),
                            ) {
                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Text(title, color = Ink, fontSize = 17.sp, fontWeight = FontWeight.Medium)
                                    if (subtitle.isNotBlank()) Text(subtitle, color = Muted, fontSize = 13.sp)
                                }
                                content()
                            }
                        }
                    }
                    item {
                        playbackChoiceCard("默认音轨语言", "下次打开影视／直播生效") {
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                listOf("" to "自动", "zh" to "中文", "en" to "英语", "ja" to "日语").forEach { (code, label) ->
                                    TvAction(label, selected = audioLanguage == code, categoryChip = true, showIcon = false) { playbackEdit.set(PlaybackPreferences.audioLanguage, code) }
                                }
                            }
                        }
                    }
                    item {
                        playbackChoiceCard("默认内嵌字幕语言") {
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                listOf("" to "自动", "off" to "关闭", "zh" to "中文", "en" to "英语", "ja" to "日语").forEach { (code, label) ->
                                    TvAction(label, selected = subtitleLanguage == code, categoryChip = true, showIcon = false) { playbackEdit.set(PlaybackPreferences.subtitleLanguage, code) }
                                }
                            }
                        }
                    }
                    item {
                        playbackChoiceCard("外挂字幕字号") {
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                listOf(20, 24, 27, 32).forEach { value ->
                                    TvAction("$value", selected = subtitleSize == value, categoryChip = true, showIcon = false) { playbackEdit.set(PlaybackPreferences.subtitleSize, value) }
                                }
                            }
                        }
                    }
                    item {
                        playbackChoiceCard("外挂字幕距底部", "控件显示时自动避让") {
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                listOf(48, 80, 120, 150, 240).forEach { value ->
                                    TvAction("$value", selected = subtitleBottom == value, categoryChip = true, showIcon = false) { playbackEdit.set(PlaybackPreferences.subtitleBottom, value) }
                                }
                            }
                        }
                    }
                    item {
                        playbackChoiceCard("快进／快退步长") {
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                listOf(5, 10, 30).forEach { seconds ->
                                    TvAction("${seconds}秒", selected = seekStep == seconds, categoryChip = true, showIcon = false) { playbackEdit.set(PlaybackPreferences.seekStep, seconds) }
                                }
                            }
                        }
                    }
                    item {
                        playbackChoiceCard("播放控件自动隐藏") {
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                listOf(0, 3, 6, 10).forEach { seconds ->
                                    TvAction(if (seconds == 0) "保持显示" else "${seconds}秒", selected = controlsHide == seconds, categoryChip = true, showIcon = false) { playbackEdit.set(PlaybackPreferences.hideSeconds, seconds) }
                                }
                            }
                        }
                    }
                    item {
                        playbackChoiceCard("默认画面比例", "支持 6 档比例，播放中可在「更多」实时切换") {
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                PlaybackAspectMode.entries.forEach { mode ->
                                    TvAction(mode.label, selected = aspectMode == mode.key, categoryChip = true, showIcon = false) {
                                        playbackEdit.set(PlaybackPreferences.aspectMode, mode.key)
                                    }
                                }
                            }
                        }
                    }
                    item {
                        playbackChoiceCard("播放器缓冲模式", "下次起播生效；高码率 4K 弱网建议选大缓冲") {
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                PlaybackBufferPreset.entries.forEach { preset ->
                                    TvAction("${preset.label} (${preset.summary})", selected = bufferPreset == preset.key, categoryChip = true, showIcon = false) {
                                        playbackEdit.set(PlaybackPreferences.bufferPreset, preset.key)
                                    }
                                }
                            }
                        }
                    }
                    item {
                        TvSettingRow("4K 多线程分片加速（4 线程）", if (multiThreadRange) "已开启" else "关闭", supportingText = "自动对支持 Range 206 的大文件直链启用 4 线程并发预读，不支持自动回退单流", active = multiThreadRange) {
                            playbackEdit.toggle(PlaybackPreferences.multiThreadRange)
                        }
                    }
                    item {
                        TvSettingRow("纯净观影 · 控条隐藏后显示网速/时间", if (showSpeedHud) "已开启" else "关闭（默认）", supportingText = "默认关闭以保持纯净观影与静置 0 帧；开启后右上角显示微胶囊", active = showSpeedHud) {
                            playbackEdit.toggle(PlaybackPreferences.showSpeedHudWhenHidden)
                        }
                    }
                    item {
                        TvSettingRow("纯净观影 · 控条隐藏后显示迷你进度条", if (showMiniProgress) "已开启" else "关闭（默认）", supportingText = "默认关闭以保持纯净观影与静置 0 帧；开启后底边显示 4dp 细进度条", active = showMiniProgress) {
                            playbackEdit.toggle(PlaybackPreferences.showMiniProgressWhenHidden)
                        }
                    }
                    item {
                        TvSettingRow("自动下一集", if (autoNext) "已开启" else "关闭", supportingText = "剧集自然播放结束后自动切入下一集", active = autoNext) {
                            playbackEdit.toggle(PlaybackPreferences.autoNext)
                        }
                    }
                    item {
                        TvSettingRow("直播预览静音", if (liveMute) "已开启" else "关闭", supportingText = "仅影响三栏预览，进入全屏自动恢复声音", active = liveMute) {
                            playbackEdit.toggle(PlaybackPreferences.previewMute)
                        }
                    }
                    item {
                        TvSettingRow("兼容显示模式", if (compatibilityOutput) "已开启" else "关闭", supportingText = "部分盒子黑屏或截图异常时可开启，播放中可随时切换", active = compatibilityOutput) {
                            playbackEdit.toggle(PlaybackPreferences.compatibilityOutput)
                        }
                    }
                    item {
                        playbackChoiceCard("双层杜比视界 (Profile 7) 策略", "本地、局域网与线上 4K 网盘原盘/Remux 通用；智能适配自动转 P8.1 点亮电视杜比视界") {
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                DolbyVisionP7Mode.entries.forEach { mode ->
                                    TvAction(mode.label, selected = dolbyVisionP7Mode == mode.key, categoryChip = true, showIcon = false) {
                                        playbackEdit.set(PlaybackPreferences.dolbyVisionP7Mode, mode.key)
                                    }
                                }
                            }
                        }
                    }
                    item {
                        TvSettingRow(
                            "杜比视界移除 L5 画面裁剪",
                            if (dolbyVisionRemoveL5) "已开启" else "关闭（默认）",
                            supportingText = "P7 转 P8.1 时清除 L5 黑边遮罩，避免个别片源字幕或控条被裁黑",
                            active = dolbyVisionRemoveL5,
                        ) {
                            playbackEdit.toggle(PlaybackPreferences.dolbyVisionRemoveL5)
                        }
                    }
                }
                "音乐" -> {
                    item { Text("音乐", color = Ink, fontSize = 24.sp, fontWeight = FontWeight.SemiBold) }
                    item {
                        TvSurfaceCard(focused = false, modifier = Modifier.fillMaxWidth(), cornerRadius = 14.dp) {
                            Column(Modifier.fillMaxWidth().padding(18.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                                FlowRow(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                    TvAction("本地音乐", primary = true) { openMusicTab("本地音乐") }
                                    TvAction("本地／USB 目录") { openMusicTab("本地／USB 目录") }
                                    TvAction("音乐位置管理") { openMusicTab("音乐位置") }
                                    TvAction("索引曲库") { openMusicTab("索引曲库") }
                                }
                                Text("音乐位置管理可添加 NAS／WebDAV／SAF 目录、重绑失联位置；索引曲库在扫描后提供歌曲／专辑／歌手浏览。", color = Muted, fontSize = 14.sp)
                            }
                        }
                    }
                }
                "网络" -> {
                    item { Text("网络与局域网", color = Ink, fontSize = 24.sp, fontWeight = FontWeight.SemiBold) }
                    val netSettings = playback
                    if (netSettings != null) {
                        item {
                            TvSettingRow(
                                "安全 DNS (DoH) 与配置 Hosts",
                                if (netSettings.dohEnabled) "已开启" else "关闭",
                                supportingText = "双进程共享生效（${NetworkRulesStore.summary()}），自动规避域名污染",
                                active = netSettings.dohEnabled,
                            ) {
                                playbackEdit.toggle(PlaybackPreferences.dohEnabled)
                            }
                        }
                        item {
                            TvSettingRow(
                                "DLNA / UPnP 投屏接收端",
                                if (netSettings.dlnaReceiverEnabled) "已开启（局域网可发现）" else "关闭（省电零占端口）",
                                supportingText = "开启后手机视频 App 可搜索「Freedesk-TV」一键投屏到本机播放；默认关闭",
                                active = netSettings.dlnaReceiverEnabled,
                            ) {
                                playbackEdit.toggle(PlaybackPreferences.dlnaReceiverEnabled)
                            }
                        }
                        item {
                            val active = remoteStatusSummary.isNotBlank()
                            TvSettingRow(
                                "手机扫码远程助手",
                                if (active) remoteStatusSummary else "打开二维码",
                                supportingText = "微信 / 浏览器扫码免配对码直连，支持虚拟遥控、搜片、推流与推配置；首次遥控需在电视上允许授权，关闭弹窗后继续在后台保活",
                                active = active,
                                onClick = openPairing,
                            )
                        }
                        item {
                            TvSettingRow(
                                "远程助手开机自动就绪",
                                if (netSettings.remoteAssistantAutoStart) "已开启（固定端口优先）" else "关闭（按需扫码启动）",
                                supportingText = "开启后进入软件自动在后台就绪远程助手，手机收藏书签即可随时遥控，空闲零 CPU 占用",
                                active = netSettings.remoteAssistantAutoStart,
                            ) {
                                playbackEdit.toggle(PlaybackPreferences.remoteAssistantAutoStart)
                            }
                        }
                        item {
                            TvSurfaceCard(focused = false, modifier = Modifier.fillMaxWidth(), cornerRadius = 14.dp) {
                                Row(
                                    Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                                ) {
                                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                        Text("多源搜索与快速换源并发线程", color = Ink, fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
                                        Text("线程越高出结果越快，默认 8 线程", color = Muted, fontSize = 13.sp)
                                    }
                                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                        listOf(4, 8, 12).forEach { threads ->
                                            TvAction("${threads} 线程", selected = netSettings.searchConcurrency == threads, categoryChip = true, showIcon = false) {
                                                playbackEdit.set(PlaybackPreferences.searchConcurrency, threads)
                                            }
                                        }
                                    }
                                }
                            }
                        }
                        item {
                            TvSurfaceCard(focused = false, modifier = Modifier.fillMaxWidth(), cornerRadius = 14.dp) {
                                Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                    Text("局域网组播代理 (udpxy)", color = Ink, fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
                                    Text("为 IPTV 的 rtp:// 或 udp:// 组播地址自动重写为局域网 HTTP 代理流（例如 http://192.168.1.1:4022）。留空则保持原始地址直连。", color = Muted, fontSize = 13.sp)
                                    InputField(
                                        udpxyDraft,
                                        { udpxyDraft = it; udpxyStatus = "" },
                                        "http://192.168.1.1:4022",
                                        Modifier.fillMaxWidth(),
                                        keyboardType = androidx.compose.ui.text.input.KeyboardType.Uri,
                                    )
                                    FlowRow(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                        TvAction("保存 udpxy 地址", primary = true, categoryChip = true) {
                                            val normalized = LiveCatchupAndProtocol.normalizeUdpxyBase(udpxyDraft)
                                            if (udpxyDraft.isNotBlank() && normalized.isBlank()) {
                                                udpxyStatus = "地址格式无效，请以 http:// 或 https:// 开头"
                                            } else {
                                                udpxyDraft = normalized
                                                playbackEdit.set(PlaybackPreferences.udpxyUrl, normalized)
                                                udpxyStatus = if (normalized.isBlank()) "已清除 udpxy 代理地址" else "已保存 udpxy：$normalized"
                                            }
                                        }
                                        TvAction("清除", categoryChip = true) {
                                            udpxyDraft = ""
                                            playbackEdit.set(PlaybackPreferences.udpxyUrl, "")
                                            udpxyStatus = "已清除 udpxy 代理地址"
                                        }
                                    }
                                    if (udpxyStatus.isNotBlank()) Text(udpxyStatus, color = Amber, fontSize = 14.sp)
                                }
                            }
                        }
                    }
                    item {
                        TvSettingRow("局域网访问权限", "去授权", supportingText = "访问 NAS、局域网来源与手机远程助手所需的本地网络权限", onClick = requestLan)
                    }
                }
                "来源与运行时" -> {
                    item { Text("来源与运行时", color = Ink, fontSize = 24.sp, fontWeight = FontWeight.SemiBold) }
                    item {
                        TvSurfaceCard(focused = false, modifier = Modifier.fillMaxWidth(), cornerRadius = 14.dp) {
                            Column(Modifier.fillMaxWidth().padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                    Text("已批准运行包执行", color = Ink, fontSize = 17.sp, fontWeight = FontWeight.Medium)
                                    TvBadgePill("${state.sources.count { it.runtimeApproved }} 个来源", tint = Amber, solidTint = true)
                                }
                                Text("导入配置与执行代码是两次决策：配置保存不执行代码；运行包须预检并显式批准，批准绑定站点、配置摘要与包摘要，任何变化即失效。", color = Muted, fontSize = 14.sp)
                                TvAction("刷新本地状态", primary = true) { model.refresh() }
                            }
                        }
                    }
                }
                "存储" -> {
                    item { Text("存储与缓存", color = Ink, fontSize = 24.sp, fontWeight = FontWeight.SemiBold) }
                    item {
                        TvSurfaceCard(focused = false, modifier = Modifier.fillMaxWidth(), cornerRadius = 14.dp) {
                            Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                Text("缓存可安全清理；收藏、历史、歌单、已绑定歌词／封面和已批准运行包不在此范围。", color = Muted, fontSize = 14.sp)
                                cacheSizes.keys.toList().forEach { label ->
                                    val size = cacheSizes[label] ?: 0L
                                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                        Text(label, Modifier.weight(1f), color = Ink, fontSize = 16.sp)
                                        TvBadgePill("${size / 1024} KiB", tint = Muted)
                                        if (label != "运行包（已批准）" && size > 0) TvAction("清理", categoryChip = true) { confirmClean = label }
                                    }
                                }
                                if (cleanResult.isNotBlank()) Text(cleanResult, color = Amber, fontSize = 15.sp)
                            }
                        }
                    }
                    item {
                        TvSurfaceCard(focused = false, modifier = Modifier.fillMaxWidth(), cornerRadius = 14.dp) {
                            Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                Text("WebDAV 云端备份与一键还原", color = Ink, fontSize = 19.sp, fontWeight = FontWeight.SemiBold)
                                Text("支持坚果云、群晖 / 威联通 / 飞牛 NAS 等标准 WebDAV，一键云端同步收藏、历史、来源配置、歌单与片头片尾记忆。", color = Muted, fontSize = 14.sp)
                                TvAction("配置 WebDAV 云端备份", primary = true) { showWebDavBackup = true }
                            }
                        }
                    }
                    item {
                        TvSurfaceCard(focused = false, modifier = Modifier.fillMaxWidth(), cornerRadius = 14.dp) {
                            Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                Text("跨设备迁移", color = Ink, fontSize = 19.sp, fontWeight = FontWeight.SemiBold)
                                Text("迁移包为带 schemaVersion 的 JSON：收藏、历史、歌单、来源配置与搜索词。Windows 路径、凭证、执行批准与缓存不迁移。", color = Muted, fontSize = 14.sp)
                                FlowRow(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                    TvAction("导出迁移包", primary = true, onClick = exportMigration)
                                    TvAction("从迁移包恢复", onClick = importMigrationFile)
                                    if (state.migrationUndoAvailable) TvAction("撤销最近一次迁移", onClick = model::previewMigrationUndo)
                                }
                                if (!state.migrationUndoAvailable) Text("暂无可撤销的成功迁移", color = Muted, fontSize = 13.sp)
                            }
                        }
                    }
                }
                "更新" -> with(requireNotNull(currentUpdates)) {
                    item { Text("应用更新", color = Ink, fontSize = 24.sp, fontWeight = FontWeight.SemiBold) }
                    item {
                        TvSurfaceCard(focused = false, modifier = Modifier.fillMaxWidth(), cornerRadius = 14.dp) {
                            Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                Text("选择更新渠道 → 检查新版本 → 校验后交给系统安装。不会静默安装或清除现有数据。", color = Muted, fontSize = 14.sp)
                                FlowRow(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                    listOf("stable" to "稳定渠道", "test" to "测试渠道").forEach { (value, label) ->
                                        TvAction(label, selected = updateChannel == value, categoryChip = true) { updateChannel = value; updatePreferences.edit().putString("channel", value).apply(); model.clearUpdateOffer() }
                                    }
                                }
                                InputField(feedUrl, { feedUrl = it; model.clearUpdateOffer() }, "更新清单地址（HTTPS JSON）", Modifier.fillMaxWidth(), keyboardType = androidx.compose.ui.text.input.KeyboardType.Uri)
                                TvAction("检查渠道更新", enabled = !state.busy && feedUrl.isNotBlank(), primary = true) { model.checkUpdateFeed(feedUrl, updateChannel) }
                                if (feedUrl.isBlank()) Text("当前包未配置发行更新地址。管理员可填写自有 HTTPS 清单，或使用下方 APK 地址更新。", color = Muted, fontSize = 14.sp)
                                state.updateOffer?.let { offer ->
                                    Text("发现 ${offer.release.versionName} · ${offer.asset.abi} · ${offer.asset.bytes / 1024 / 1024}MB", color = Amber, fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
                                    if (offer.release.notes.isNotBlank()) Text(offer.release.notes, color = Muted, fontSize = 14.sp)
                                    TvAction("下载此版本并校验", enabled = !state.busy, primary = true) { model.downloadOfferedUpdate() }
                                }
                            }
                        }
                    }
                    item {
                        TvSurfaceCard(focused = false, modifier = Modifier.fillMaxWidth(), cornerRadius = 14.dp) {
                            Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                Text("手动 APK 更新", color = Ink, fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
                                InputField(updateUrl, { updateUrl = it }, "APK 下载地址（https://…）", Modifier.fillMaxWidth(), keyboardType = androidx.compose.ui.text.input.KeyboardType.Uri)
                                TvAction(if (state.updateProgress in 0..99) "下载中 ${state.updateProgress}%" else "下载并校验更新", enabled = !state.busy) {
                                    if (state.updateProgress !in 0..99 && updateUrl.isNotBlank()) model.updateApk(updateUrl)
                                }
                                state.updateReady?.let { (readyPath, version) ->
                                    Text("已通过校验 · 版本 $version · 包名与签名一致", color = Amber, fontSize = 15.sp)
                                    TvAction("交给系统安装器", primary = true) { model.installUpdate(readyPath) }
                                }
                                Text("只接受同包名、同签名且版本不低于当前的 APK；安装由系统安装器确认。", color = Muted, fontSize = 13.sp)
                            }
                        }
                    }
                }
                "诊断" -> {
                    item { Text("诊断", color = Ink, fontSize = 24.sp, fontWeight = FontWeight.SemiBold) }
                    item {
                        TvSurfaceCard(focused = false, modifier = Modifier.fillMaxWidth(), cornerRadius = 14.dp) {
                            Column(Modifier.fillMaxWidth().padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                Text("只导出系统／应用版本与可选数量统计，可先预览再选择位置导出；不包含来源地址、凭证、文件路径、播放地址或原始日志。", color = Muted, fontSize = 14.sp)
                                TvAction("预览与导出脱敏诊断", primary = true, onClick = openDiagnostics)
                            }
                        }
                    }
                }
                "关于" -> {
                    val releasePageUrl = "https://github.com/cwe88108/Freedesk-TV/releases"
                    item { Text("关于", color = Ink, fontSize = 24.sp, fontWeight = FontWeight.SemiBold) }
                    item {
                        TvSurfaceCard(focused = false, modifier = Modifier.fillMaxWidth(), cornerRadius = 14.dp) {
                            Column(Modifier.fillMaxWidth().padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                Text("Freedesk-TV V${appVersion()} · 包名 ${LocalContext.current.packageName}", color = Ink, fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
                                Text("由 AI 从零搭建的原生 Android TV 应用：Kotlin、Compose for TV、Media3。最低支持 Android 8.0（API 26），目标 API 37。", color = Muted, fontSize = 14.sp)
                                Text("开源仓库与更新发布页：$releasePageUrl", color = Ink, fontSize = 14.sp)
                                if (BuildConfig.UPDATE_FEED_URL.isNotBlank()) {
                                    Text("默认渠道更新清单：${BuildConfig.UPDATE_FEED_URL}", color = Muted, fontSize = 13.sp)
                                }
                                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                    TvAction("前往检查更新", primary = true) { group = "更新" }
                                    TvAction("打开 GitHub Release") {
                                        runCatching {
                                            context.startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse(releasePageUrl)))
                                        }.onFailure { model.message("当前设备未安装浏览器，请访问 $releasePageUrl") }
                                    }
                                }
                                Text("本软件为纯开源空壳媒体播放器，不内置或提供任何第三方影视接口与内容。", color = Muted, fontSize = 13.sp)
                            }
                        }
                    }
                }
            }
        }
    }
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val single = maxWidth < 1000.dp || LocalTvDisplay.current.largeText
        if (single) Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            val normalText = LocalTvDisplay.current.effectiveFontScale <= 1.05f
            Text("设置", fontSize = 28.sp)
            LazyRow(Modifier.focusRestorer().testTag("settings-categories"), contentPadding = PaddingValues(8.dp),
                horizontalArrangement = Arrangement.spacedBy(if (normalText) 6.dp else 8.dp)) {
                items(groups) { name ->
                    val leftMod = if (name == groups.firstOrNull() && leftRailFocus != null) {
                        Modifier.focusProperties { left = leftRailFocus }
                    } else Modifier
                    category(name, Key.DirectionDown, leftMod, horizontalPadding = if (normalText) 10.dp else null)
                }
            }
            settingsContent(Modifier.weight(1f))
        } else Row(horizontalArrangement = Arrangement.spacedBy(24.dp)) {
            val categoryFocus = remember { List(groups.size) { FocusRequester() } }
            Column(Modifier.width(216.dp)) {
                Text("设置", fontSize = 28.sp, fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.height(8.dp))
                TvSurfaceCard(focused = false, cornerRadius = 14.dp) {
                    Column(
                        Modifier.focusRestorer().focusGroup()
                            .verticalScroll(rememberScrollState())
                            .padding(8.dp).testTag("settings-categories"),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        groups.forEachIndexed { index, name ->
                            category(name, Key.DirectionRight, Modifier.fillMaxWidth().focusRequester(categoryFocus[index]).focusProperties {
                                up = categoryFocus.getOrNull(index - 1) ?: FocusRequester.Default
                                down = categoryFocus.getOrNull(index + 1) ?: FocusRequester.Default
                                if (leftRailFocus != null) left = leftRailFocus
                            }, listRow = true)
                        }
                    }
                }
            }
            settingsContent(Modifier.weight(1f))
        }
    }
    when (appearancePicker) {
        AppearanceRow.TEXT_SCALE -> AppearanceChoiceDialog("字号", appearanceScales.map { "$it%" },
            appearanceScales.indexOf(textScale).coerceAtLeast(0), ::closeAppearancePicker) { index ->
            onTextScale(appearanceScales[index])
            closeAppearancePicker()
        }
        AppearanceRow.SAFE_INSET -> AppearanceChoiceDialog("安全边距", appearanceInsets.map { if (it == 0) "关闭" else "${it}dp" },
            appearanceInsets.indexOf(safeInset).coerceAtLeast(0), ::closeAppearancePicker) { index ->
            onSafeInset(appearanceInsets[index])
            closeAppearancePicker()
        }
        AppearanceRow.MOTION -> AppearanceChoiceDialog("动效", listOf("跟随系统", "减少动态"),
            if (reduceMotion) 1 else 0, ::closeAppearancePicker) { index ->
            if (reduceMotion != (index == 1)) onReduceMotion()
            closeAppearancePicker()
        }
        else -> Unit
    }
    confirmClean?.let { label -> TvDialog(onDismissRequest = { confirmClean = null }) {
        val confirm = remember { FocusRequester() }
        TvGlassDialogSurface(Modifier.widthIn(max = 620.dp)) {
        Column(Modifier.fillMaxWidth().padding(24.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Text("清理${label}", color = Ink, fontSize = 24.sp, fontWeight = FontWeight.SemiBold)
            Text("将删除该缓存目录内容（约 ${(cacheSizes[label] ?: 0L) / 1024} KiB）。只删除可重新生成的缓存，不影响收藏、历史、歌单、已绑定歌词／封面和已批准运行包。", color = Muted, fontSize = 15.sp)
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                TvAction("确认清理", Modifier.focusRequester(confirm), primary = true) {
                    val target = cacheTarget(context, label)
                    confirmClean = null
                    scope.launch {
                        val freed = withContext(Dispatchers.IO) { target?.listFiles()?.sumOf { deleteRecursive(it) } ?: 0L }
                        reloadSizes(); cleanResult = "已清理${label}，释放 ${freed / 1024} KiB"
                    }
                }
                TvAction("取消") { confirmClean = null }
            }
        }
        }
        LaunchedEffect(Unit) { confirm.requestFocus() }
    } }
    if (showWebDavBackup) {
        WebDavBackupDialog(onClose = { showWebDavBackup = false })
    }
}

private fun cacheLabel(name: String) = when (name) { "image_cache" -> "封面图片缓存"; "music-assets-v1" -> "音乐资源缓存"; else -> name }
private fun computeCacheSizes(context: android.content.Context): Map<String, Long> = buildMap {
    put("音乐资源缓存", dirSize(java.io.File(context.cacheDir, "music-assets-v1")))
    put("节目单缓存", dirSize(java.io.File(context.filesDir, "epg-cache")))
    context.cacheDir.listFiles()?.filter { it.isDirectory && it.name != "music-assets-v1" }?.forEach { put(cacheLabel(it.name), dirSize(it)) }
    put("运行包（已批准）", dirSize(java.io.File(context.filesDir, "source-runtime")))
}
private fun cacheTarget(context: android.content.Context, label: String): java.io.File? = when (label) {
    "音乐资源缓存" -> java.io.File(context.cacheDir, "music-assets-v1")
    "节目单缓存" -> java.io.File(context.filesDir, "epg-cache")
    "运行包（已批准）" -> null
    else -> context.cacheDir.listFiles()?.firstOrNull { it.isDirectory && cacheLabel(it.name) == label }
}
private fun dirSize(file: java.io.File?): Long = when {
    file == null || !file.exists() -> 0L
    file.isFile -> file.length()
    else -> file.listFiles()?.sumOf { dirSize(it) } ?: 0L
}
private fun deleteRecursive(file: java.io.File): Long {
    var size = 0L
    if (file.isDirectory) file.listFiles()?.forEach { size += deleteRecursive(it) }
    val length = file.length()
    if (file.delete()) size += length
    return size
}
