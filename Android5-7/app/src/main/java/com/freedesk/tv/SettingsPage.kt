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

private enum class AppearanceRow { THEME, TEXT_SCALE, SAFE_INSET, MOTION, LAYOUT }
private val appearanceScales = listOf(100, 125, 150, 175, 200)
private val appearanceInsets = listOf(0, 16, 32, 48)

@Composable internal fun SettingsPage(state: AppState, model: AppModel, firstAction: FocusRequester,
    themesEnabled: Boolean, onSeason: (TvSeason) -> Unit,
    textScale: Int, onTextScale: (Int) -> Unit, safeInset: Int, onSafeInset: (Int) -> Unit,
    reduceMotion: Boolean, onReduceMotion: () -> Unit, lowPower: Boolean, onLowPower: () -> Unit,
    showSources: Boolean, onShowSources: () -> Unit, showChannels: Boolean, onShowChannels: () -> Unit, showHistory: Boolean, onShowHistory: () -> Unit,
    requestLan: () -> Unit, openDiagnostics: () -> Unit, openMusicTab: (String) -> Unit,
    openPairing: () -> Unit = {}, exportMigration: () -> Unit = {}, importMigrationFile: () -> Unit = {},
    compactLayout: Boolean = false, onCompactLayout: () -> Unit = {}, onResetDisplay: () -> Unit = {}) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val groups = listOf("外观", "播放", "音乐", "网络", "来源与运行时", "存储", "更新", "诊断", "关于")
    var group by rememberSaveable { mutableStateOf("外观") }
    // Keep each lazy content pass tied to the group from this composition.
    val selectedGroup = group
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
                "播放" -> PlaybackPreferences.revision.collect {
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
        TvAction(name, categoryModifier, selected = group == name, listRow = listRow, glyph = glyph, horizontalPadding = horizontalPadding,
            contentAlignment = if (listRow) Alignment.CenterStart else Alignment.Center) { group = name; cleanResult = "" }
    }
    @Composable fun settingsContent(modifier: Modifier) {
        val rowSpacing = Arrangement.spacedBy(12.dp)
        val currentPlayback = playback
        val currentUpdates = updates
        LazyColumn(modifier.focusRequester(settingsContentFocus).focusRestorer().focusGroup().testTag("settings-content"),
            state = settingsList, contentPadding = PaddingValues(8.dp),
            verticalArrangement = if (selectedGroup == "外观") Arrangement.spacedBy(4.dp) else rowSpacing) {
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
                        BoxWithConstraints(Modifier.fillMaxWidth()) {
                            val columns = if (maxWidth >= (340 * fontScale).dp && fontScale < 1.5f) 2 else 1
                            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text("主题", fontSize = 24.sp, fontWeight = FontWeight.SemiBold)
                                TvSeason.entries.chunked(columns).forEach { row ->
                                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                        row.forEach { option ->
                                            ThemeSwatch(option, option == LocalTvDisplay.current.season, themesEnabled, Modifier.weight(1f)) { onSeason(option) }
                                        }
                                    }
                                }
                            }
                        }
                    }
                    item(key = "appearance-text-scale") {
                        AppearanceValueRow("字号", "$textScale%", appearanceScaleFocus) { appearancePicker = AppearanceRow.TEXT_SCALE }
                    }
                    item(key = "appearance-inset") {
                        AppearanceValueRow("安全边距", if (safeInset == 0) "关闭" else "${safeInset}dp", appearanceInsetFocus) {
                            appearancePicker = AppearanceRow.SAFE_INSET
                        }
                    }
                    item(key = "appearance-motion") {
                        AppearanceValueRow("动效", if (reduceMotion) "减少动态" else "跟随系统", appearancePerformanceFocus) {
                            appearancePicker = AppearanceRow.MOTION
                        }
                    }
                    item(key = "appearance-layout") {
                        TvAction(if (compactLayout) "界面空间：自适应比例" else "界面空间：系统原始比例",
                            Modifier.fillMaxWidth().focusRequester(appearanceFirstAction), listRow = true, contentAlignment = Alignment.CenterStart) {
                            keepAppearanceFocus(AppearanceRow.LAYOUT, appearanceFirstAction)
                            onCompactLayout()
                        }
                    }
                    item(key = "appearance-low-power") {
                        TvAction(if (lowPower) "低配模式：开" else "低配模式：关", Modifier.fillMaxWidth(), selected = lowPower,
                            listRow = true, contentAlignment = Alignment.CenterStart) { onLowPower() }
                    }
                    item(key = "appearance-reset") {
                        Column(Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text("主应用与 YouTube 共用 · 当前视口 ${LocalTvDisplay.current.layoutWidth.toInt()}×${LocalTvDisplay.current.layoutHeight.toInt()}dp · 有效字号 ${(LocalTvDisplay.current.effectiveFontScale * 100).toInt()}%", color = Muted, fontSize = 15.sp)
                            Text("低配模式降低封面分辨率并关闭装饰动效。安全边距只移动控件，视频保留原画幅。", color = Muted, fontSize = 15.sp)
                            TvAction("恢复默认显示", onClick = onResetDisplay)
                        }
                    }
                    item(key = "appearance-home") {
                        Column(verticalArrangement = rowSpacing) {
                            Text("首页行显示", fontSize = 20.sp)
                            Row(Modifier.focusRestorer().horizontalScroll(rememberScrollState()).padding(8.dp),
                                horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                TvAction(if (showSources) "来源快捷入口：显示" else "来源快捷入口：隐藏", selected = showSources) { onShowSources() }
                                TvAction(if (showChannels) "常用频道：显示" else "常用频道：隐藏", selected = showChannels) { onShowChannels() }
                                TvAction(if (showHistory) "继续观看：显示" else "继续观看：隐藏", selected = showHistory) { onShowHistory() }
                            }
                        }
                    }
                }
                "播放" -> with(requireNotNull(currentPlayback)) {
                    item {
                        Column {
                            Text("播放", fontSize = 22.sp)
                            if (playbackEdit.status.isNotBlank()) Text(playbackEdit.status, color = Amber)
                        }
                    }
                    item { Text("默认音轨语言（下次打开影视／直播生效）", fontSize = 18.sp) }
                    item { LazyRow(modifier = Modifier.focusRestorer(), contentPadding = PaddingValues(8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) { items(listOf("" to "自动", "zh" to "中文", "en" to "英语", "ja" to "日语")) { (code, label) ->
                        TvAction(label, selected = audioLanguage == code) { playbackEdit.set(PlaybackPreferences.audioLanguage, code) }
                    } } }
                    item { Text("默认内嵌字幕语言", fontSize = 18.sp) }
                    item { LazyRow(modifier = Modifier.focusRestorer(), contentPadding = PaddingValues(8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) { items(listOf("" to "自动", "off" to "关闭", "zh" to "中文", "en" to "英语", "ja" to "日语")) { (code, label) ->
                        TvAction(label, selected = subtitleLanguage == code) { playbackEdit.set(PlaybackPreferences.subtitleLanguage, code) }
                    } } }
                    item { Text("外挂字幕字号", fontSize = 18.sp) }
                    item { LazyRow(modifier = Modifier.focusRestorer(), contentPadding = PaddingValues(8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) { items(listOf(20, 24, 27, 32)) { value ->
                        TvAction("$value", selected = subtitleSize == value) { playbackEdit.set(PlaybackPreferences.subtitleSize, value) }
                    } } }
                    item { Text("外挂字幕距底部（控件显示时自动避让）", fontSize = 18.sp) }
                    item { LazyRow(modifier = Modifier.focusRestorer(), contentPadding = PaddingValues(8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) { items(listOf(48, 80, 120, 150, 240)) { value ->
                        TvAction("$value", selected = subtitleBottom == value) { playbackEdit.set(PlaybackPreferences.subtitleBottom, value) }
                    } } }
                    item { Text("快进／快退步长", fontSize = 18.sp) }
                    item { LazyRow(modifier = Modifier.focusRestorer(), contentPadding = PaddingValues(8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) { items(listOf(5, 10, 30)) { seconds ->
                        TvAction("${seconds}秒", selected = seekStep == seconds) { playbackEdit.set(PlaybackPreferences.seekStep, seconds) }
                    } } }
                    item { Text("播放控件自动隐藏", fontSize = 18.sp) }
                    item { LazyRow(modifier = Modifier.focusRestorer(), contentPadding = PaddingValues(8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) { items(listOf(0, 3, 5, 10)) { seconds ->
                        TvAction(if (seconds == 0) "保持显示" else "${seconds}秒", selected = controlsHide == seconds) { playbackEdit.set(PlaybackPreferences.hideSeconds, seconds) }
                    } } }
                    item { TvAction(if (autoNext) "自动下一集：开" else "自动下一集：关", selected = autoNext) {
                        playbackEdit.toggle(PlaybackPreferences.autoNext)
                    } }
                    item { TvAction(if (liveMute) "直播预览静音：开" else "直播预览静音：关", selected = liveMute) {
                        playbackEdit.toggle(PlaybackPreferences.previewMute)
                    } }
                    item { TvAction(if (compatibilityOutput) "兼容显示：开" else "兼容显示：关", selected = compatibilityOutput) {
                        playbackEdit.toggle(PlaybackPreferences.compatibilityOutput)
                    } }
                    item { Text("部分盒子出现黑屏或截图异常时可尝试兼容显示。播放中也可在更多菜单切换，保留当前进度。", color = Muted, fontSize = 15.sp) }
                    item { Text("自动下一集在剧集自然结束后继续；直播预览默认静音只影响三栏预览，进入全屏自动恢复声音。字幕、音轨、倍速与画面比例在全屏播放器右侧面板操作。", color = Muted, fontSize = 15.sp) }
                }
                "音乐" -> {
                    item { Text("音乐", fontSize = 22.sp) }
                    item { LazyRow(modifier = Modifier.focusRestorer(), contentPadding = PaddingValues(8.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        item { TvAction("本地音乐") { openMusicTab("本地音乐") } }
                        item { TvAction("本地／USB 目录") { openMusicTab("本地／USB 目录") } }
                        item { TvAction("音乐位置管理") { openMusicTab("音乐位置") } }
                        item { TvAction("索引曲库") { openMusicTab("索引曲库") } }
                    } }
                    item { Text("音乐位置管理可添加 NAS／WebDAV／SAF 目录、重绑失联位置；索引曲库在扫描后提供歌曲／专辑／歌手浏览。", color = Muted, fontSize = 15.sp) }
                }
                "网络" -> {
                    item { Text("网络与局域网", fontSize = 22.sp) }
                    item { TvAction("局域网访问权限", onClick = requestLan) }
                    item { TvAction("手机配对", onClick = openPairing) }
                    item { Text("Android 17 目标版本下，访问 NAS、局域网来源与手机导入需要局域网权限。首次拒绝、永久拒绝或系统撤销后可在此重新请求；拒绝后公网来源与本地媒体仍可用，不会误报为密码错误。", color = Muted, fontSize = 15.sp) }
                    item { Text("配对只在向导打开时监听局域网，5 分钟自动关闭；只传输非敏感配置文本，电视确认后才导入，退出立即撤销。", color = Muted, fontSize = 15.sp) }
                }
                "来源与运行时" -> {
                    item { Text("来源与运行时", fontSize = 22.sp) }
                    item { TvAction("刷新本地状态") { model.refresh(); model.message("已重新读取本地收藏、历史和来源") } }
                    item { Text("已批准运行包执行：${state.sources.count { it.runtimeApproved }} 个来源", fontSize = 17.sp) }
                    item { Text("导入配置与执行代码是两次决策：配置保存不执行代码；运行包须预检并显式批准，批准绑定站点、配置摘要与包摘要，任何变化即失效。独立来源进程与应用同 UID，不是安全沙箱。", color = Muted, fontSize = 15.sp) }
                }
                "存储" -> {
                    item { Text("存储与缓存", fontSize = 22.sp) }
                    item { Text("缓存可安全清理；收藏、历史、歌单、已绑定歌词／封面和已批准运行包不在此范围。", color = Muted, fontSize = 15.sp) }
                    items(cacheSizes.keys.toList()) { label ->
                        val size = cacheSizes[label] ?: 0L
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            Text("$label · ${size / 1024} KiB", Modifier.weight(1f), fontSize = 17.sp)
                            if (label != "运行包（已批准）" && size > 0) TvAction("清理") { confirmClean = label }
                        }
                    }
                    if (cleanResult.isNotBlank()) item { Text(cleanResult, color = Amber, fontSize = 16.sp) }
                    item { Text("跨设备迁移", fontSize = 20.sp) }
                    item { Text("迁移包为带 schemaVersion 的 JSON：收藏、历史、歌单、来源配置与搜索词。Windows 路径、UNC、凭证、执行批准与缓存不迁移。", color = Muted, fontSize = 15.sp) }
                    item { LazyRow(modifier = Modifier.focusRestorer(), contentPadding = PaddingValues(8.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        item { TvAction("导出迁移包", onClick = exportMigration) }
                        item { TvAction("从迁移包恢复", onClick = importMigrationFile) }
                        if (state.migrationUndoAvailable) item { TvAction("撤销最近一次迁移", onClick = model::previewMigrationUndo) }
                    } }
                    if (!state.migrationUndoAvailable) item { Text("暂无可撤销的成功迁移", color = Muted, fontSize = 15.sp) }
                }
                "更新" -> with(requireNotNull(currentUpdates)) {
                    item { Text("应用更新", fontSize = 22.sp) }
                    item { Text("选择更新渠道 → 检查新版本 → 校验后交给系统安装。不会静默安装或清除现有数据。", color = Muted, fontSize = 16.sp) }
                    item { LazyRow(modifier = Modifier.focusRestorer(), contentPadding = PaddingValues(8.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        items(listOf("stable" to "稳定渠道", "test" to "测试渠道")) { (value, label) -> TvAction(label, selected = updateChannel == value) { updateChannel = value; updatePreferences.edit().putString("channel", value).apply(); model.clearUpdateOffer() } }
                    } }
                    item { InputField(feedUrl, { feedUrl = it; model.clearUpdateOffer() }, "更新清单地址（HTTPS JSON）", Modifier.fillMaxWidth(), keyboardType = androidx.compose.ui.text.input.KeyboardType.Uri) }
                    item { TvAction("检查渠道更新", enabled = !state.busy && feedUrl.isNotBlank()) { model.checkUpdateFeed(feedUrl, updateChannel) } }
                    if (feedUrl.isBlank()) item { Text("当前包未配置发行更新地址。管理员可填写自有 HTTPS 清单，或使用下方 APK 地址更新。", color = Muted, fontSize = 15.sp) }
                    state.updateOffer?.let { offer ->
                        item { Text("发现 ${offer.release.versionName} · ${offer.asset.abi} · ${offer.asset.bytes / 1024 / 1024}MB", color = Amber, fontSize = 20.sp) }
                        if (offer.release.notes.isNotBlank()) item { Text(offer.release.notes, color = Muted, fontSize = 16.sp) }
                        item { TvAction("下载此版本并校验", enabled = !state.busy) { model.downloadOfferedUpdate() } }
                    }
                    item { Text("手动 APK 更新", fontSize = 19.sp) }
                    item { InputField(updateUrl, { updateUrl = it }, "APK 下载地址（https://…）", Modifier.fillMaxWidth(), keyboardType = androidx.compose.ui.text.input.KeyboardType.Uri) }
                    item { TvAction(if (state.updateProgress in 0..99) "下载中 ${state.updateProgress}%" else "下载并校验更新", enabled = !state.busy) {
                        if (state.updateProgress !in 0..99 && updateUrl.isNotBlank()) model.updateApk(updateUrl)
                    } }
                    state.updateReady?.let { (readyPath, version) ->
                        item { Text("已通过校验 · 版本 $version · 包名与签名一致 · 版本、包名与签名通过核查", color = Amber, fontSize = 16.sp) }
                        item { TvAction("交给系统安装器") { model.installUpdate(readyPath) } }
                    }
                    item { Text("只接受同包名、同签名且版本不低于当前的 APK；安装由系统安装器确认，不自动绕过。当前为开发调试包，正式签名、升级链与分发未完成。", color = Muted, fontSize = 15.sp) }
                }
                "诊断" -> {
                    item { Text("诊断", fontSize = 22.sp) }
                    item { TvAction("预览与导出脱敏诊断", onClick = openDiagnostics) }
                    item { Text("只导出系统／应用版本与可选数量统计，可先预览再选择位置导出；不包含来源地址、凭证、文件路径、播放地址或原始日志。", color = Muted, fontSize = 15.sp) }
                }
                "关于" -> {
                    val releasePageUrl = "https://github.com/cwe88108/Freedesk-TV/releases"
                    item { Text("关于", fontSize = 22.sp) }
                    item { Text("Freedesk-TV V${appVersion()} · 包名 ${LocalContext.current.packageName}", fontSize = 17.sp) }
                    item { Text("由 AI 从零搭建的原生 Android TV 应用（低版本兼容版）：Kotlin、Compose for TV、Media3。最低支持 Android 5.0（API 21），目标 API 37。", color = Muted, fontSize = 15.sp) }
                    item { Text("开源仓库与更新发布页：$releasePageUrl", color = Ink, fontSize = 15.sp) }
                    if (BuildConfig.UPDATE_FEED_URL.isNotBlank()) {
                        item { Text("默认渠道更新清单：${BuildConfig.UPDATE_FEED_URL}", color = Muted, fontSize = 14.sp) }
                    }
                    item { Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        TvAction("前往检查更新", primary = true) { group = "更新" }
                        TvAction("打开 GitHub Release") {
                            runCatching {
                                context.startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse(releasePageUrl)))
                            }.onFailure { model.message("当前设备未安装浏览器，请访问 $releasePageUrl") }
                        }
                    } }
                    item { Text("本软件为纯开源空壳媒体播放器，不内置或提供任何第三方影视接口与内容。", color = Muted, fontSize = 14.sp) }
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
                items(groups) { category(it, Key.DirectionDown, horizontalPadding = if (normalText) 10.dp else null) }
            }
            settingsContent(Modifier.weight(1f))
        } else Row(horizontalArrangement = Arrangement.spacedBy(24.dp)) {
            val categoryFocus = remember { List(groups.size) { FocusRequester() } }
            Column(Modifier.width(200.dp)) {
                Text("设置", fontSize = 28.sp)
                Column(
                    Modifier.focusRestorer().focusGroup()
                        .background(Surface, RoundedCornerShape(12.dp))
                        .border(1.dp, ControlOutline, RoundedCornerShape(12.dp))
                        .verticalScroll(rememberScrollState())
                        .padding(8.dp).testTag("settings-categories"),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    groups.forEachIndexed { index, name ->
                        category(name, Key.DirectionRight, Modifier.fillMaxWidth().focusRequester(categoryFocus[index]).focusProperties {
                            up = categoryFocus.getOrNull(index - 1) ?: FocusRequester.Default
                            down = categoryFocus.getOrNull(index + 1) ?: FocusRequester.Default
                        }, listRow = true)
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
        Column(Modifier.widthIn(max = 620.dp).background(Raised, RoundedCornerShape(16.dp)).padding(24.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Text("清理${label}", fontSize = 24.sp)
            Text("将删除该缓存目录内容（约 ${(cacheSizes[label] ?: 0L) / 1024} KiB）。只删除可重新生成的缓存，不影响收藏、历史、歌单、已绑定歌词／封面和已批准运行包。", color = Muted)
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                TvAction("确认清理", Modifier.focusRequester(confirm)) {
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
        LaunchedEffect(Unit) { confirm.requestFocus() }
    } }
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
