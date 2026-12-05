package com.freedesk.tv

import android.content.Context
import android.os.Handler
import android.os.Looper
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.selected
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.gestures.BringIntoViewSpec
import androidx.compose.foundation.gestures.LocalBringIntoViewSpec
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.runtime.*
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.runtime.snapshots.SnapshotStateMap
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusRestorer
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.unit.Density
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.input.key.*
import androidx.media3.session.MediaController
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.findViewTreeLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import androidx.tv.material3.*
import coil.compose.AsyncImage
import kotlinx.coroutines.launch
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

@Composable internal fun appVersion(): String {
    val context = LocalContext.current
    return remember(context) { context.packageManager.getPackageInfo(context.packageName, 0).versionName.orEmpty() }
}

private val destinations = listOf("首页", "影视", "直播", "YouTube", "音乐", "搜索", "我的", "来源", "设置")
private val personalDataPages = setOf("首页", "我的", "搜索")
private val LocalPlainSettingsLabels = staticCompositionLocalOf { false }

@Composable
private fun AppNavigationRail(
    selectedPage: String,
    denseTv: Boolean,
    expanded: Boolean,
    layoutTextScale: Int,
    navigationFocus: Map<String, FocusRequester>,
    contentFocus: FocusRequester,
    onFocus: (Boolean) -> Unit,
    onSelect: (String) -> Unit,
) {
    val scroll = rememberScrollState()
    val selectedItem = remember { BringIntoViewRequester() }
    LaunchedEffect(selectedPage) {
        if (selectedPage != "首页" || scroll.value != 0) {
            selectedItem.bringIntoView()
        }
    }
    val railWidth = when {
        expanded -> (if (denseTv) 168f else (180f * layoutTextScale / 100).coerceAtMost(236f)).dp
        else -> 64.dp
    }
    Column(
        Modifier.width(railWidth).fillMaxHeight()
            .then(
                if (expanded) Modifier.background(Surface.copy(alpha = 0.96f), TvPanelShape)
                    .border(1.dp, SubtleOutline, TvPanelShape)
                    .padding(horizontal = 10.dp, vertical = 10.dp)
                else Modifier.padding(horizontal = 4.dp, vertical = 10.dp)
            )
            .onFocusChanged { onFocus(it.hasFocus) }.focusProperties {
                onEnter = {
                    if (requestedFocusDirection == FocusDirection.Left) navigationFocus.getValue(selectedPage).requestFocus()
                }
            }.focusGroup(),
        verticalArrangement = Arrangement.spacedBy((if (denseTv) 6 else 10).dp),
    ) {
        if (expanded) {
            TvLabel("Freedesk-TV", color = Amber, fontSize = 16.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            TvLabel("V${appVersion()}", color = Muted, fontSize = 12.sp, maxLines = 1)
        } else {
            TvLabel("FD", color = Amber, fontSize = 15.sp, maxLines = 1)
            TvLabel(appVersion().substringAfterLast('.'), color = Muted, fontSize = 11.sp, maxLines = 1)
        }
        Column(Modifier.weight(1f).verticalScroll(scroll), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            destinations.forEach { name ->
                TvAction(name, Modifier.fillMaxWidth().focusRequester(navigationFocus.getValue(name))
                    .then(if (selectedPage == name) Modifier.bringIntoViewRequester(selectedItem) else Modifier)
                    .focusProperties { left = FocusRequester.Cancel }
                    .onPreviewKeyEvent { event ->
                        if (event.type == KeyEventType.KeyDown && event.key == Key.DirectionRight) {
                            runCatching { contentFocus.requestFocus(FocusDirection.Right) }.getOrDefault(false)
                        } else false
                    }, selected = selectedPage == name, compact = !expanded, navigationItem = true) { onSelect(name) }
            }
        }
    }
}

@Composable
internal fun MigrationUndoDialog(preview: MigrationUndoPreview, busy: Boolean = false, error: String = "",
                                 onDismiss: () -> Unit, onConfirm: (Boolean) -> Unit) {
    val cancel = remember { FocusRequester() }
    val confirm = remember { FocusRequester() }
    var keepConflicts by remember(preview.token) { mutableStateOf(false) }
    TvDialog(onDismissRequest = { if (!busy) onDismiss() }) {
        Column(Modifier.widthIn(max = 760.dp).heightIn(max = 620.dp).background(Raised, RoundedCornerShape(16.dp))
            .verticalScroll(rememberScrollState()).padding(24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("撤销最近一次迁移", fontSize = 25.sp)
            Text("迁移于 ${java.time.Instant.ofEpochMilli(preview.createdAt).atZone(java.time.ZoneId.systemDefault()).format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm"))}", color = Muted, fontSize = 15.sp)
            Text("可撤销 ${preview.restorable} 条记录 · ${preview.counts.entries.joinToString(" · ") { "${it.key} ${it.value}" }}", fontSize = 17.sp)
            Text("仅撤销这次迁移的改动，保留后来新增的其他资料。恢复的动态来源会停用，执行与网页解析批准不会恢复。", color = Muted, fontSize = 15.sp)
            if (preview.conflicts > 0) {
                Text("${preview.conflicts} 条记录已有后续修改；歌单替换发生冲突时整组保留。", color = Amber, fontSize = 17.sp)
                if (!busy && preview.restorable > 0) TvAction("保留后续修改，仅撤销其余记录",
                    Modifier.focusProperties { down = if (keepConflicts) confirm else cancel }, selected = keepConflicts) { keepConflicts = true }
            }
            if (error.isNotBlank()) Text(error, color = Amber, fontSize = 16.sp)
            if (busy) Text("正在撤销，请稍候…", color = Amber, fontSize = 17.sp)
            else Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                if (preview.restorable > 0 && (preview.conflicts == 0 || keepConflicts)) TvAction("确认撤销", Modifier.focusRequester(confirm)) { onConfirm(keepConflicts) }
                TvAction("取消", Modifier.focusRequester(cancel), onClick = onDismiss)
            }
        }
    }
    LaunchedEffect(preview.token, busy) { if (!busy) cancel.requestFocus() }
}

@Composable
fun TvAction(text: String, modifier: Modifier = Modifier, selected: Boolean? = null, supportingText: String = "", enabled: Boolean = true, glyph: ActionGlyph? = null, compact: Boolean = false, uiScale: Float = 1f, primary: Boolean = false, showIcon: Boolean? = null, categoryChip: Boolean = false,
    contentAlignment: Alignment = Alignment.Center, focusBorder: Color = FocusOutline, leadingText: String = "",
    endLabel: String? = null, listRow: Boolean = false, progress: Float? = null, navigationItem: Boolean = false,
    horizontalPadding: Dp? = null, onClick: () -> Unit) {
    val resolvedGlyph = glyph ?: remember(text) { actionGlyph(text) }
    val showGlyph = showIcon ?: (resolvedGlyph != ActionGlyph.OPEN)
    var focused by remember { mutableStateOf(false) }
    val showFocus = focused && LocalWindowInfo.current.isWindowFocused
    val interaction = remember { androidx.compose.foundation.interaction.MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val largeText = LocalTvDisplay.current.largeText
    val denseTv = LocalTvDisplay.current.denseTv
    val isSelected = enabled && selected == true
    val isPrimary = enabled && primary
    // Android TV 四态视觉彻底解耦：
    // 1. 当前遥控焦点（全屏唯一）：高饱和主题亮色实底 + 3dp 纯白醒目外框 + 深色高对比文字；
    // 2. 主按钮（未聚焦）：深底 + 1.5dp 主题边框 + 主题色文字，绝不用实心亮底冒充焦点；
    // 3. 已选定模块（未聚焦）：克制微透深底 + 低饱和细边 + 左侧主题色标，与当前焦点一眼区分；
    // 4. 普通态：标准深底 + 细描边 + 常规文字。
    val foreground = when {
        !enabled -> Muted.copy(alpha = 0.55f)
        showFocus -> Back
        isPrimary -> Amber
        isSelected -> Ink
        else -> Ink
    }
    val backgroundColor = when {
        !enabled -> Surface.copy(alpha = 0.45f)
        showFocus && pressed -> androidx.compose.ui.graphics.lerp(FocusFill, Color.White, .22f)
        showFocus -> FocusFill
        pressed -> FocusedSurface
        isPrimary -> Raised
        isSelected -> SelectedSurface
        listRow -> Raised
        navigationItem -> Color.Transparent
        else -> Surface
    }
    val borderWidth = when {
        showFocus -> 3.dp
        isPrimary -> 1.5.dp
        else -> 1.dp
    }
    val borderColor = when {
        showFocus -> if (focusBorder == FocusOutline) Color.White else focusBorder
        isPrimary -> Amber.copy(alpha = 0.80f)
        isSelected -> SelectedBorder
        listRow || navigationItem -> Color.Transparent
        !enabled -> Color.Transparent
        else -> SubtleOutline
    }
    val shape = when {
        navigationItem -> TvNavShape
        categoryChip -> TvChipShape
        else -> TvButtonShape
    }
    Box(modifier.then(if (listRow || navigationItem) Modifier else Modifier.tvFocusMotion(showFocus, pressed)).onFocusChanged { focused = it.isFocused }
        .semantics(mergeDescendants = true) {
            selected?.let { this.selected = it }
            if (leadingText.isNotBlank()) contentDescription = "$text · $leadingText"
            else if (compact || denseTv) contentDescription = text
        }
        .background(backgroundColor, shape)
        .border(borderWidth, borderColor, shape)
        .clickable(interactionSource = interaction, indication = null, enabled = enabled, role = Role.Button, onClick = onClick)
        .defaultMinSize(
            minWidth = ((if (compact) 46f else if (categoryChip) 56f else 68f) * uiScale).dp,
            minHeight = (if (primary) 46 else if (categoryChip) 36 else if (denseTv) 42 else 48).dp,
        )
        .padding(
            horizontal = horizontalPadding ?: ((if (compact) 10f else if (denseTv) 12f else 14f) * uiScale).dp,
            vertical = ((if (categoryChip) 6 else if (denseTv) 7 else 10) * uiScale).dp,
        ),
        contentAlignment = if (navigationItem && !compact) Alignment.CenterStart else contentAlignment) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy((8 * uiScale).dp)) {
            if (isSelected && !showFocus) {
                if (navigationItem) {
                    Box(Modifier.width(3.dp).height(18.dp).background(Amber, TvChipShape))
                } else if (!compact) {
                    Box(Modifier.size(7.dp).background(Amber, TvChipShape))
                }
            }
            if (showGlyph || compact) ActionIcon(resolvedGlyph, foreground, Modifier.size(((if (denseTv) 20 else 22) * uiScale).dp))
            if (leadingText.isNotBlank()) TvLabel(leadingText, color = foreground, fontSize = 18.sp, maxLines = 1)
            if (!compact) Column(if (endLabel != null || progress != null) Modifier.weight(1f) else Modifier,
                verticalArrangement = Arrangement.spacedBy(3.dp)) {
                val labelSize = (if (denseTv) 16 else 18).sp
                val lineHeight = if (denseTv) 20.sp else if (uiScale < 1f) maxOf(12f, 20 * uiScale).sp else androidx.compose.ui.unit.TextUnit.Unspecified
                val maxLines = if (denseTv || endLabel != null) 1 else if (largeText) 3 else 2
                TvLabel(text, color = foreground, fontSize = labelSize, lineHeight = lineHeight, maxLines = maxLines, overflow = TextOverflow.Ellipsis)
                if (supportingText.isNotEmpty()) TvLabel(supportingText, color = if (showFocus) Back.copy(alpha = 0.78f) else Muted, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (progress != null) Box(Modifier.fillMaxWidth().height(3.dp).background(ControlOutline)) {
                    Box(Modifier.fillMaxWidth(progress).fillMaxHeight().background(Amber))
                }
            }
            if (!endLabel.isNullOrEmpty()) TvLabel(endLabel, color = if (showFocus) Back else Amber, fontSize = 14.sp, maxLines = 1)
        }
    }
}

@Composable
fun FreedeskApp(state: AppState, model: AppModel, controller: MediaController?, pickConfig: () -> Unit,
                pickMedia: () -> Unit, requestLan: () -> Unit, pickLyrics: (String) -> Unit, lyricsRevision: Int, requestNotifications: () -> Unit = {}, pickMusicFolder: () -> Unit = {}, folderRevision: Int = 0,
                exportDiagnostics: (String) -> Unit = {}, pickArtwork: (String) -> Unit = {}, artworkRevision: Int = 0,
                safRevision: Int = 0, pickSafTree: (String?) -> Unit = {},
                pickSubtitle: (String) -> Unit = {}, subtitleRevision: Int = 0,
                exportMigration: () -> Unit = {}, importMigrationFile: () -> Unit = {}, pickLocalConfig: () -> Unit = {},
                playbackSessionError: String = "", clearPlaybackSessionError: () -> Unit = {}) {
    var navigationFocused by remember { mutableStateOf(false) }
    var returnNavigation by remember { mutableStateOf(false) }
    var fullPlayer by rememberSaveable { mutableStateOf(false) }
    val lifecycle = LocalView.current.findViewTreeLifecycleOwner()?.lifecycle
    val showsPersonalData = !fullPlayer && (state.detail != null || state.page in personalDataPages)
    LaunchedEffect(model, lifecycle, showsPersonalData) {
        if (showsPersonalData) lifecycle?.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            model.observePersonalChanges()
        }
    }
    var liveFullscreenReturn by rememberSaveable { mutableIntStateOf(0) }
    var handledPlaybackMessage by rememberSaveable { mutableStateOf("") }
    var handledReminderNavigation by rememberSaveable { mutableIntStateOf(0) }
    LaunchedEffect(state.message) {
        if (state.message != handledPlaybackMessage && state.message.startsWith("来源解析失败")) fullPlayer = false
        handledPlaybackMessage = state.message
    }
    LaunchedEffect(state.reminderNavigation) {
        if (state.reminderNavigation > handledReminderNavigation) fullPlayer = false
        handledReminderNavigation = state.reminderNavigation
    }
    var importDialog by remember { mutableStateOf(false) }
    var repositoryDialog by remember { mutableStateOf(false) }
    var diagnostics by remember { mutableStateOf(false) }
    var pairingOpen by remember { mutableStateOf(false) }
    val contentState = rememberSaveableStateHolder()
    val firstAction = remember(state.page, state.detail?.id, state.activeRepository, state.enabledRepositoryOrigins) { FocusRequester() }
    val nowPlayingFocus = remember { FocusRequester() }
    var returnToNowPlaying by rememberSaveable { mutableStateOf(false) }
    val context = LocalContext.current
    val playbackPreferences = rememberPlaybackPreferences()
    val scope = rememberCoroutineScope()
    val windowInfo = LocalWindowInfo.current
    var playbackRestoreApplied by remember { mutableStateOf(false) }
    LaunchedEffect(controller) {
        playbackRestoreApplied = false
        if (controller != null) {
            val snapshot = withContext(Dispatchers.IO) { PlaybackRestoreStore.snapshot(context)?.takeIf { it.fresh() } }
            if (snapshot != null) {
                withTimeoutOrNull(10_000) {
                    while (true) {
                        val item = controller.currentMediaItem
                        val mediaId = playbackIdentity(item)?.mediaId
                        if (item?.mediaMetadata?.extras?.getBoolean("processRestored") == true && mediaId == snapshot.mediaId) break
                        delay(50)
                    }
                }
                val item = controller.currentMediaItem
                val mediaId = playbackIdentity(item)?.mediaId
                if (item?.mediaMetadata?.extras?.getBoolean("processRestored") == true && mediaId == snapshot.mediaId) {
                    fullPlayer = withContext(Dispatchers.IO) { PlaybackRestoreStore.route(context)?.fullPlayer == true }
                }
            }
        }
        playbackRestoreApplied = true
    }
    LaunchedEffect(state.page, state.selectedSource, state.selectedSourceDigest, state.category, state.pageNumber,
        state.liveAnchor, fullPlayer, controller, playbackRestoreApplied) {
        if (!playbackRestoreApplied) return@LaunchedEffect
        val current = controller?.currentMediaItem ?: return@LaunchedEffect
        val domain = current.mediaMetadata.extras?.getString("domain")
        if (domain !in setOf("vod", "live")) return@LaunchedEffect
        val route = PlaybackReturnRoute(state.page, state.selectedSource, state.selectedSourceDigest,
            state.category, state.pageNumber, state.liveAnchor, fullPlayer)
        val savedAt = PlaybackRestoreStore.captureTime()
        withContext(Dispatchers.IO) { PlaybackRestoreStore.saveRoute(context, route, savedAt) }
    }
    var addingMusic by remember { mutableStateOf(false) }
    var homeAnchor by rememberSaveable { mutableStateOf("") }
    var homeRestorePending by rememberSaveable { mutableStateOf(false) }
    val homeRestoreFocus = remember { FocusRequester() }
    val homeList = rememberLazyListState()
    val homeContinueList = rememberLazyListState()
    val homeFavoriteList = rememberLazyListState()
    val displayPreferences = remember(context) { context.getSharedPreferences("display", android.content.Context.MODE_PRIVATE) }
    val configuration = LocalConfiguration.current
    val leanback = remember(context) { context.packageManager.hasSystemFeature(android.content.pm.PackageManager.FEATURE_LEANBACK) }
    val television = configuration.uiMode and android.content.res.Configuration.UI_MODE_TYPE_MASK == android.content.res.Configuration.UI_MODE_TYPE_TELEVISION || leanback
    var compactLayout by remember {
        mutableStateOf(
            run {
                if (!displayPreferences.getBoolean("adaptiveLayoutMigratedV1", false)) {
                    val editor = displayPreferences.edit().putBoolean("adaptiveLayoutMigratedV1", true)
                    if (!television && displayPreferences.contains("compactLayout") && !displayPreferences.getBoolean("compactLayout", true)) {
                        editor.putBoolean("compactLayout", true)
                    }
                    editor.apply()
                }
                displayPreferences.getBoolean("compactLayout", true)
            },
        )
    }
    val navigationFocus = remember { destinations.associateWith { FocusRequester() } }
    val contentFocus = remember(state.page, state.detail?.id) { FocusRequester() }
    var textScale by remember { mutableIntStateOf(displayPreferences.getInt("textScale", 100).takeIf { it in listOf(100, 125, 150, 175, 200) } ?: 100) }
    var safeInset by remember { mutableIntStateOf(displayPreferences.getInt("safeInset", 0).takeIf { it in listOf(0, 16, 32, 48) } ?: 0) }
    var reduceMotion by remember { mutableStateOf(displayPreferences.getBoolean("reduceMotion", false)) }
    var lowPower by remember { mutableStateOf(displayPreferences.getBoolean("lowPower", false)) }
    var posterWall by remember { mutableStateOf(displayPreferences.getBoolean("posterWall", true)) }
    var season by remember { mutableStateOf(TvSeason.fromId(displayPreferences.getString("season", null))) }
    var seasonReady by remember { mutableStateOf(false) }
    val seasonWrites = remember { Mutex() }
    LaunchedEffect(context) {
        seasonWrites.withLock {
            season = withContext(Dispatchers.IO) { DisplaySettingsStore.read(context).season }
            seasonReady = true
        }
    }
    val display = TvDisplaySettings(textScale, safeInset, reduceMotion, lowPower, compactLayout, posterWall, season = season)
    LaunchedEffect(display, seasonReady) { if (seasonReady) withContext(Dispatchers.IO) { DisplaySettingsStore.publish(context, display) } }
    fun chooseSeason(target: TvSeason) {
        scope.launch {
            seasonWrites.withLock {
                if (season == target) return@withLock
                val saved = withContext(Dispatchers.IO) { runCatching { DisplaySettingsStore.saveSeason(context, display.copy(season = target)) } }
                if (saved.isSuccess) {
                    season = target
                    displayPreferences.edit().putString("season", target.id).apply()
                } else model.message("主题保存失败，请重试")
            }
        }
    }
    val homePreferences = remember(context) { context.getSharedPreferences("home", android.content.Context.MODE_PRIVATE) }
    var homeShowSources by remember { mutableStateOf(homePreferences.getBoolean("showSources", true)) }
    var homeShowChannels by remember { mutableStateOf(homePreferences.getBoolean("showChannels", true)) }
    var homeShowHistory by remember { mutableStateOf(homePreferences.getBoolean("showHistory", true)) }
    var musicSessionExists by remember { mutableStateOf(false) }
    var musicTab by rememberSaveable { mutableStateOf("本地音乐") }
    val homeContinuing = remember(state.history, homeShowHistory) {
        if (homeShowHistory) state.history.asSequence().filter { it.media.domain == "vod" }.take(12).toList()
        else emptyList()
    }
    val homeFavorites = remember(state.favorites) {
        state.favorites.asSequence().filter { it.domain == "vod" }.take(12).toList()
    }
    val homeSources = if (state.page == "首页") remember(state.sources, state.enabledRepositoryOrigins) {
        state.contentSources.filter { it.enabled && it.supported }
    } else emptyList()
    val homeChannels = if (state.page == "首页" && homeShowChannels) remember(state.favorites) {
        state.favorites.filter { it.domain == "live" }
    } else emptyList()
    LaunchedEffect(fullPlayer) { if (!fullPlayer) musicSessionExists = withContext(Dispatchers.IO) { (context.applicationContext as FreedeskApplication).library.musicSession() != null } }
    LaunchedEffect(state.page, state.selectedSource, controller, fullPlayer) {
        val current = playbackIdentity(controller?.currentMediaItem)
        if (!fullPlayer && current?.domain == "live" && (state.page != "直播" || current.sourceId != state.selectedSource)) {
            // Pausing alone keeps the HLS playlist refreshing while another page is visible.
            // Keep the selected item; LivePage prepares it again on explicit channel selection.
            controller?.pause()
            controller?.stop()
        }
    }
    TvDisplayTheme(display) {
        val layout = LocalTvDisplay.current
        val denseTv = layout.denseTv
        BackHandler(enabled = !fullPlayer && (!navigationFocused || state.page != "首页" || state.detail != null)) {
            if (!navigationFocused && state.detail == null && state.page == "首页" && homeList.firstVisibleItemIndex > 0) {
                scope.launch { homeList.scrollToItem(0); runCatching { firstAction.requestFocus() } }
                return@BackHandler
            }
            when (rootBackAction(state.detail != null, navigationFocused, state.page == "首页")) {
                RootBackAction.CLOSE_DETAIL -> model.closeDetail()
                RootBackAction.FOCUS_NAVIGATION -> navigationFocus.getValue(state.page).requestFocus()
                RootBackAction.GO_HOME -> { returnNavigation = true; model.page("首页") }
                RootBackAction.SYSTEM -> Unit
            }
        }
        fun play(media: Media, episode: Episode, line: String = "") {
            returnToNowPlaying = false
            clearPlaybackSessionError()
            if (controller == null) { model.message("播放服务尚未就绪"); return }
            // 换集/换线前先停掉旧流：低内存盒子上「边播边解析」会让 :sources 的解析挤不进
            // 30 秒死线，服务自杀后整个换线失败。暂停旧流即为「停当前解析」腾出算力。
            if (controller.isPlaying) controller.pause()
            if (media.domain == "music") (musicFormatIssue(episode.url) ?: musicFormatIssue(episode.name))?.let { model.message(it); return }
            val valid = if (media.domain == "music") isMusicPlaybackUrl(episode.url) else
                episode.url.startsWith("content:") || runCatching { CatalogParser.httpUrl(episode.url) }.isSuccess
            if (!valid && !(media.domain == "vod" && state.sources.any { it.id == media.sourceId && it.kind in setOf(3, 4) && it.supported && it.enabled })) { model.message("此播放地址需要额外解析运行时，尚不能直接播放"); return }
            val history = state.history.firstOrNull { it.media.id == media.id && it.episode == episode.name }
            val position = if (history != null && history.duration > 0 && history.position < history.duration - 5000) history.position else 0
            if (media.domain == "music") {
                val queue = state.music.filter { it.domain == "music" && it.lines.firstOrNull()?.episodes?.firstOrNull() != null }
                val index = queue.indexOfFirst { it.id == media.id }
                if (index >= 0) controller.setMediaItems(queue.map { playbackItem(it, it.lines.first().episodes.first(), it.lines.first().name) }, index, position)
                else controller.setMediaItem(playbackItem(media, episode, line), position)
            } else controller.setMediaItem(playbackItem(media, episode, line), position)
            controller.prepare(); controller.play()
            fullPlayer = true
        }
        fun cueMusic(songs: List<Media>, index: Int) {
            if (controller == null) { model.message("播放服务尚未就绪"); return }
            if (index !in songs.indices) return
            controller.setMediaItems(songs.map { song -> val line = song.lines.first(); playbackItem(song, line.episodes.first(), line.name) }, index, 0)
            controller.prepare(); controller.play(); returnToNowPlaying = false; fullPlayer = true
        }
        fun restoreMusic() {
            if (controller == null) { model.message("播放服务尚未就绪"); return }
            scope.launch {
                runCatching {
                    val future = controller.sendCustomCommand(androidx.media3.session.SessionCommand(RESTORE_MUSIC, android.os.Bundle.EMPTY), android.os.Bundle.EMPTY)
                    withContext(Dispatchers.IO) { future.get(15, java.util.concurrent.TimeUnit.SECONDS) }
                }.onSuccess { result ->
                    if (result.resultCode == androidx.media3.session.SessionResult.RESULT_SUCCESS) { returnToNowPlaying = true; fullPlayer = true }
                    else model.message(result.extras.getString("message") ?: "暂无音乐队列")
                }.onFailure { model.message("音乐队列恢复失败，请重试") }
            }
        }
        fun directoryMusic(songs: List<Media>, start: Boolean) {
            if (controller == null) { model.message("播放服务尚未就绪"); return }
            if (songs.isEmpty()) { model.message("当前目录没有可播放音频"); return }
            if (addingMusic) { model.message("正在加入队列，请稍候"); return }
            if (start) {
                cueMusic(songs, 0)
            } else {
                addingMusic = true
                scope.launch {
                    try {
                        val json = withContext(Dispatchers.IO) { org.json.JSONArray(songs.map { it.json() }).toString() }
                        require(json.length <= 128 * 1024) { "本次队列数据过大，请改选较小目录" }
                        val future = controller.sendCustomCommand(androidx.media3.session.SessionCommand(ENQUEUE_MUSIC, android.os.Bundle.EMPTY), android.os.Bundle().apply { putString("songs", json) })
                        val result = withContext(Dispatchers.IO) { future.get(15, java.util.concurrent.TimeUnit.SECONDS) }
                        model.message(if (result.resultCode == androidx.media3.session.SessionResult.RESULT_SUCCESS) "已加入 ${songs.size} 首，当前播放保持不变" else result.extras.getString("message") ?: "加入队列失败")
                    } catch (e: Exception) { model.message(e.message?.take(150) ?: "加入队列失败") }
                    finally { addingMusic = false }
                }
            }
        }
        @OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
        CompositionLocalProvider(LocalBringIntoViewSpec provides TvPivotBringIntoViewSpec) {
        Box(Modifier.fillMaxSize().background(if (lowPower) androidx.compose.ui.graphics.SolidColor(Back) else LocalTvPalette.current.backgroundBrush)) {
            if (!fullPlayer) {
            // 折叠浮层侧栏：仅在「大屏 + 用户主动开启大字号」下常驻展开；手机/窄分屏默认收起，避免挤占内容区。
            val expandRailPersistently = layout.userLargeText && layout.layoutWidth >= 720f
            val railExpanded = navigationFocused || expandRailPersistently
            val contentStartInset = if (expandRailPersistently) (180f * layout.layoutTextScale / 100).coerceAtMost(236f).dp + 16.dp else 76.dp
            Box(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.systemBars.union(WindowInsets.displayCutout)).tvControlPadding(layout)) {
                val currentPage = state.page
                // Page-local state must not recreate the shared navigation rail.
                contentState.SaveableStateProvider(state.page + ":" + state.activeRepository + ":" + state.enabledRepositoryOrigins.sorted().joinToString("|") + ":" + (state.detail?.id ?: "catalog")) {
                Column(Modifier.fillMaxSize().padding(start = contentStartInset).focusRequester(contentFocus).focusProperties {
                    onEnter = {
                        // Explicit card restoration must not be redirected to the saved outer child.
                        if (requestedFocusDirection == FocusDirection.Right) contentFocus.restoreFocusedChild()
                    }
                    onExit = { contentFocus.saveFocusedChild() }
                }.focusGroup(), verticalArrangement = Arrangement.spacedBy((if (denseTv) 6 else 12).dp)) {
                val preflightRunning = state.runtimeBatchPreflight?.takeIf { it.running }
                if (state.busy || state.message.isNotBlank() || preflightRunning != null) Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    val statusText = when {
                        preflightRunning != null -> "正在自动预检并启用运行包（${preflightRunning.completedPackages}/${preflightRunning.totalPackages}）…"
                        state.busy -> "正在加载…"
                        else -> state.message
                    }
                    TvLabel(statusText, color = Amber, fontSize = 15.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    if (state.busy) TvAction("取消", categoryChip = true) { if (state.page == "搜索") model.cancelSearch() else model.cancel() }
                }
                if (state.detail != null) DetailPage(state, model, firstAction, ::play, controller)
                else when (state.page) {
                    "YouTube" -> {
                        val youtubeContext = LocalContext.current
                        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            Text("YouTube 内置电视客户端", color = Amber, fontSize = 24.sp)
                            TvAction("打开 YouTube", Modifier.focusRequester(firstAction)) {
                                controller?.pause()
                                youtubeContext.startActivity(android.content.Intent(youtubeContext, com.freedesk.tv.youtube.YouTubeClientActivity::class.java))
                            }
                        }
                    }
                    "首页" -> LazyColumn(state = homeList, modifier = Modifier.testTag("home-content"),
                        verticalArrangement = Arrangement.spacedBy((if (denseTv) 10 else 18).dp)) {
                        item(key = "home-resume") {
                            val recent = state.history.firstOrNull { it.media.domain == "vod" }
                            val resume = recent?.let { homeResume(it, state.sources, state.enabledRepositoryOrigins) }
                            val browse = if (recent == null) remember(homeSources, state.activeRepository) {
                                homeBrowseSource(homeSources, state.activeRepository)
                            } else null
                            val emptyAction = when (browse?.kind) {
                                null -> "添加来源"
                                -1 -> "浏览直播"
                                else -> "浏览影视"
                            }
                            HomeResumeHeader(recent, resume != null, emptyAction, firstAction, navigationFocus.getValue("首页"), pickMedia,
                                if (musicSessionExists) ::restoreMusic else null) {
                                if (resume != null) play(resume.media, resume.episode, resume.line)
                                else if (recent != null) model.detail(recent.media) else model.openHomeBrowse()
                            }
                        }
                        if (homeContinuing.isNotEmpty()) {
                            item(key = "home-continue-title") { Text("继续观看", fontSize = (if (denseTv) 20 else 22).sp) }
                            item(key = "home-continue") { BoxWithConstraints(Modifier.fillMaxWidth()) {
                                val padding = if (denseTv) HOME_POSTER_SIDE_PADDING.dp else 16.dp
                                val gap = if (denseTv) HOME_POSTER_GAP.dp else 18.dp
                                val historyWidth = if (denseTv) with(LocalDensity.current) {
                                    homePosterWidth(constraints.maxWidth, padding.roundToPx(), gap.roundToPx(),
                                        DENSE_POSTER_MIN_WIDTH.dp.roundToPx()).toDp()
                                }
                                    else televisionCardWidth(174f, layout.layoutTextScale).dp.coerceAtMost((maxWidth - padding * 2).coerceAtLeast(1.dp))
                                LazyRow(Modifier.focusRestorer().testTag("home-continue"), state = homeContinueList,
                                    contentPadding = PaddingValues(padding),
                                    horizontalArrangement = Arrangement.spacedBy(gap)) {
                                    items(homeContinuing, key = { it.media.id }) { history ->
                                        MediaCard(history.media, true, Modifier.width(historyWidth)
                                            .then(if (homeAnchor == "continue:" + history.media.id) Modifier.focusRequester(homeRestoreFocus) else Modifier),
                                            history = history, poster = true) {
                                            homeAnchor = "continue:" + history.media.id
                                            homeRestorePending = true
                                            val resume = homeResume(history, state.sources, state.enabledRepositoryOrigins)
                                            if (resume != null) play(resume.media, resume.episode, resume.line) else model.detail(history.media)
                                        }
                                    }
                                }
                            } }
                        }
                        item(key = "home-shortcuts-title") { Text("常用入口", fontSize = (if (denseTv) 20 else 22).sp) }
                        item(key = "home-shortcuts") { FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            listOf("影视", "直播", "音乐", "来源").forEach { name ->
                                TvAction(name, Modifier.widthIn(min = 136.dp), contentAlignment = Alignment.CenterStart) { model.page(name) }
                            }
                        } }
                        if (homeFavorites.isNotEmpty()) {
                            item(key = "home-favorites-title") { Text("我的收藏", fontSize = (if (denseTv) 20 else 22).sp) }
                            item(key = "home-favorites") { LazyRow(Modifier.focusRestorer().testTag("home-favorites"), state = homeFavoriteList,
                                contentPadding = PaddingValues(16.dp), horizontalArrangement = Arrangement.spacedBy(18.dp)) {
                                items(homeFavorites, key = { it.id }) { media ->
                                    MediaCard(media, true, Modifier.width(televisionCardWidth(180f, layout.layoutTextScale).dp)
                                        .then(if (homeAnchor == "favorite:" + media.id) Modifier.focusRequester(homeRestoreFocus) else Modifier), poster = true) {
                                        homeAnchor = "favorite:" + media.id
                                        homeRestorePending = true
                                        model.detail(media)
                                    }
                                }
                            } }
                        }
                        if (homeShowSources && homeSources.isNotEmpty()) {
                            item { Text("来源快捷入口 · ${homeSources.size} 个已启用", fontSize = (if (denseTv) 20 else 22).sp) }
                            item { LazyRow(modifier = Modifier.focusRestorer(), contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                items(homeSources, key = { it.id }) { source -> TvAction(source.name, Modifier.widthIn(min = 124.dp, max = 220.dp), categoryChip = true) { model.openSource(source) } }
                            } }
                        }
                        if (homeChannels.isNotEmpty()) {
                            item { Text("常用频道 · 收藏的直播", fontSize = 22.sp) }
                            item { LazyRow(modifier = Modifier.focusRestorer(), contentPadding = PaddingValues(8.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                items(homeChannels, key = { it.id }) { channel -> TvAction(channel.title, Modifier.width(170.dp)) { model.locateSource(channel) } }
                            } }
                        }

                    }
                    "直播" -> key(state.reminderNavigation, state.activeRepository, state.enabledRepositoryOrigins) { LivePage(state, model, controller, firstAction, requestNotifications, liveFullscreenReturn) { fullPlayer = true } }
                    "影视" -> Column(verticalArrangement = Arrangement.spacedBy((if (denseTv) 6 else 12).dp)) {
                        val enabledOrigins = state.enabledRepositoryOrigins
                        val sources = remember(state.sources, enabledOrigins) {
                            state.sources.filter { it.origin in enabledOrigins && it.enabled && it.kind != -1 }
                        }
                        val sourceRevisions = remember(sources) { sources.map { it.id to it.configDigest } }
                        var localFilters by key(state.selectedSource, state.selectedSourceDigest, state.category) {
                            rememberSaveable { mutableStateOf(hashMapOf<String, String>()) }
                        }
                        var filterOpen by remember(state.selectedSource, state.selectedSourceDigest, state.category) { mutableStateOf(false) }
                        val filterFocus = remember { FocusRequester() }
                        var restoreFilterFocus by remember(state.selectedSource, state.selectedSourceDigest, state.category) { mutableStateOf(false) }
                        fun closeLocalFilter() {
                            filterOpen = false
                            restoreFilterFocus = true
                        }
                        LaunchedEffect(restoreFilterFocus) {
                            if (restoreFilterFocus && sources.isNotEmpty()) {
                                snapshotFlow { windowInfo.isWindowFocused }.first { it }
                                withFrameNanos { }
                                filterFocus.requestFocus()
                                restoreFilterFocus = false
                            }
                        }
                        var sourcePickerOverride by rememberSaveable { mutableStateOf<Boolean?>(null) }
                        val sourcePicker = sourcePickerOverride ?: (state.selectedSource.isBlank() && !state.catalogRestoring)
                        LaunchedEffect(state.selectedSource) { if (state.selectedSource.isNotBlank()) sourcePickerOverride = false }
                        var sourceFilterOpen by remember(state.selectedSource, state.category) { mutableStateOf(false) }
                        LaunchedEffect(state.selectedSource, state.activeRepository, sourceRevisions) {
                            if (state.selectedSource.isBlank() && state.detail == null) model.restoreVodPage()
                        }
                        val filterSummary = remember(localFilters) {
                            listOfNotNull(localFilters["year"], localFilters["area"], localFilters["language"]).joinToString(" · ")
                        }
                        val currentSource = sources.firstOrNull { it.id == state.selectedSource }
                        if (sources.isEmpty()) {
                            Text("影视", color = Ink, fontSize = 24.sp, fontWeight = FontWeight.SemiBold)
                            EmptyPage("尚未添加影视来源", firstAction) { model.page("来源") }
                        }
                        else {
                            FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp),
                                itemVerticalAlignment = Alignment.CenterVertically) {
                                Text("影视", Modifier.then(if (denseTv) Modifier.weight(1f) else Modifier).padding(end = 8.dp),
                                    color = Ink, fontSize = 24.sp, fontWeight = FontWeight.SemiBold)
                                TvAction(currentSource?.name ?: "选择来源", Modifier.focusRequester(firstAction).widthIn(max = 260.dp), glyph = ActionGlyph.SOURCES,
                                    showIcon = true, categoryChip = true) { sourcePickerOverride = true }
                                TvAction("筛选", Modifier.focusRequester(filterFocus), selected = localFilters.isNotEmpty(),
                                    categoryChip = true) { filterOpen = true }
                                TvAction(if (posterWall) "海报浏览" else "紧凑浏览", selected = posterWall, categoryChip = true) {
                                    posterWall = !posterWall
                                    displayPreferences.edit().putBoolean("posterWall", posterWall).apply()
                                }
                                if ((denseTv || currentSource?.kind in listOf(3, 4)) && state.sourceFilters[state.category].orEmpty().isNotEmpty()) {
                                    TvAction("来源筛选", selected = state.selectedFilters.isNotEmpty(), categoryChip = true) { sourceFilterOpen = true }
                                }
                                if (localFilters.isNotEmpty()) TvAction("清除筛选", categoryChip = true) {
                                    localFilters = hashMapOf()
                                    restoreFilterFocus = true
                                }
                                if (filterSummary.isNotEmpty()) key(filterSummary) {
                                    Text("已筛选 · $filterSummary", Modifier.horizontalScroll(rememberScrollState()),
                                        color = Muted, fontSize = 15.sp, softWrap = false)
                                }
                            }
                            if (sourcePicker) TvDialog(
                                onDismissRequest = { sourcePickerOverride = false },
                                properties = androidx.compose.ui.window.DialogProperties(usePlatformDefaultWidth = false),
                            ) {
                                val selectedIndex = remember(sources, state.selectedSource) {
                                    sources.indexOfFirst { it.id == state.selectedSource }.coerceAtLeast(0)
                                }
                                val pickerGrid = rememberLazyGridState(initialFirstVisibleItemIndex = selectedIndex)
                                val selectedSourceFocus = remember(state.selectedSource, sources.size) { FocusRequester() }
                                BoxWithConstraints(Modifier.fillMaxWidth(0.94f).widthIn(max = 1080.dp).heightIn(max = 580.dp)
                                    .background(Raised, RoundedCornerShape(16.dp)).padding(20.dp)) {
                                    val pickerColumns = when {
                                        layout.userLargeText || maxWidth < 460.dp -> 1
                                        maxWidth < 760.dp -> 2
                                        else -> 3
                                    }
                                    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                                            Text("选择来源", color = Ink, fontSize = 23.sp, fontWeight = FontWeight.SemiBold)
                                            Text("共 ${sources.size} 个来源 · 当前：${currentSource?.name ?: "未选择"}", color = Muted, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                        }
                                        LazyVerticalGrid(
                                            columns = GridCells.Fixed(pickerColumns),
                                            modifier = Modifier.weight(1f, fill = false).fillMaxWidth(),
                                            state = pickerGrid,
                                            contentPadding = PaddingValues(6.dp),
                                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                                            verticalArrangement = Arrangement.spacedBy(10.dp),
                                        ) {
                                            itemsIndexed(sources, key = { _, source -> source.id }) { index, source ->
                                                val isCurrent = state.selectedSource == source.id
                                                TvAction(
                                                    text = source.name,
                                                    modifier = Modifier.fillMaxWidth().then(
                                                        if (index == selectedIndex) Modifier.focusRequester(selectedSourceFocus) else Modifier,
                                                    ),
                                                    selected = isCurrent,
                                                    showIcon = false,
                                                    endLabel = if (isCurrent) "当前" else null,
                                                    contentAlignment = Alignment.CenterStart,
                                                ) { sourcePickerOverride = false; model.browse(source) }
                                            }
                                        }
                                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                                            TvAction("取消") { sourcePickerOverride = false }
                                        }
                                    }
                                }
                                LaunchedEffect(selectedIndex, sources.size) {
                                    if (sources.isNotEmpty()) {
                                        pickerGrid.scrollToItem(selectedIndex)
                                        withFrameNanos { }
                                        runCatching { selectedSourceFocus.requestFocus() }
                                    }
                                }
                            }
                            val cmsHierarchy = currentSource?.kind in listOf(0, 1)
                            val topCategories = remember(state.categories, cmsHierarchy) { if (cmsHierarchy) categoryRoots(state.categories) else state.categories }
                            val rootCategory = remember(state.categories, state.category, cmsHierarchy) { if (cmsHierarchy) categoryRootId(state.categories, state.category) else state.category }
                            val subCategories = remember(state.categories, rootCategory, cmsHierarchy) { if (cmsHierarchy && rootCategory.isNotBlank()) categoryDescendants(state.categories, rootCategory) else emptyList() }
                            if (state.categories.isNotEmpty()) LazyRow(modifier = Modifier.focusRestorer(), contentPadding = if (denseTv) PaddingValues(horizontal = 8.dp, vertical = 2.dp) else PaddingValues(8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                item { TvAction("全部", selected = state.category.isBlank(), categoryChip = true) { sources.find { it.id == state.selectedSource }?.let { model.browse(it) } } }
                                items(topCategories, key = { it.id }) { category -> TvAction(category.name, selected = rootCategory == category.id, categoryChip = true) { sources.find { it.id == state.selectedSource }?.let { model.browse(it, category.id) } } }
                            }
                            if (subCategories.isNotEmpty()) LazyRow(modifier = Modifier.focusRestorer(), contentPadding = if (denseTv) PaddingValues(horizontal = 8.dp, vertical = 2.dp) else PaddingValues(8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                items(subCategories, key = { it.id }) { category -> TvAction(category.name, selected = state.category == category.id, categoryChip = true) { sources.find { it.id == state.selectedSource }?.let { model.browse(it, category.id) } } }
                            }
                            val visible = remember(state.items, localFilters) {
                                if (localFilters.isEmpty()) state.items
                                else state.items.filter { media ->
                                    (localFilters["year"]?.let { it == media.vodYear } ?: true) &&
                                        (localFilters["area"]?.let { it == media.vodArea } ?: true) &&
                                        (localFilters["language"]?.let { it == media.vodLang } ?: true)
                                }
                            }
                            val appendFailed = state.catalogAppendError.isNotBlank()
                            MediaGrid(visible, Modifier.weight(1f), true, state.catalogAnchor, state.catalogAnchorIndex,
                                routeKey = state.catalogRoute, onColumns = model::catalogColumns, onFocused = model::catalogFocused,
                                onNearEnd = { if (!appendFailed) model.loadMoreCatalog() }, open = model::detail)
                            if (visible.isEmpty() && state.items.isNotEmpty()) Text("当前筛选无结果，可清除筛选或翻页加载更多", color = Muted)
                            if (state.selectedSource.isNotBlank()) Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                if (appendFailed) Text(state.catalogAppendError, color = Amber, fontSize = 14.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp),
                                    verticalArrangement = Arrangement.spacedBy(4.dp), itemVerticalAlignment = Alignment.CenterVertically) {
                                    Text("已加载 ${state.items.size} 项 · ${state.pageNumber}/${state.pageCount} 源页",
                                        Modifier.then(if (denseTv) Modifier.weight(1f) else Modifier), color = Muted, fontSize = (if (denseTv) 14 else 16).sp)
                                    TvAction(if (state.catalogLoadingMore) "正在加载…" else if (appendFailed && state.catalogHasMore) "重试加载" else if (state.catalogHasMore) "继续加载" else "已到末尾",
                                        enabled = state.catalogHasMore, categoryChip = true, onClick = model::loadMoreCatalog)
                                }
                            }
                        }
                        if (sourceFilterOpen) SourceFilterDialog(state.sourceFilters[state.category].orEmpty(), state.selectedFilters,
                            dismiss = { sourceFilterOpen = false }, apply = { sourceFilterOpen = false; model.applySourceFilters(it) })
                        if (filterOpen) {
                            val menus = remember(state.items) {
                                fun options(values: Sequence<String>, descending: Boolean = false): List<CatalogFilterOption> {
                                    val unique = values.filter(String::isNotBlank).toSet()
                                    return (if (descending) unique.sortedDescending() else unique.sorted()).map { CatalogFilterOption(it, it) }
                                }
                                listOf(CatalogFilter("year", "年份", options(state.items.asSequence().map { it.vodYear }, descending = true)),
                                    CatalogFilter("area", "地区", options(state.items.asSequence().map { it.vodArea })),
                                    CatalogFilter("language", "语言", options(state.items.asSequence().map { it.vodLang })))
                            }
                            CatalogFilterDialog("筛选", "仅筛选当前来源已加载的内容，翻页后可选条件会增加。", "不限", "应用",
                                menus, localFilters, ::closeLocalFilter) { applied ->
                                localFilters = HashMap(applied)
                                closeLocalFilter()
                            }
                        }
                    }
                    "音乐" -> Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        val musicSourceFocus = remember { FocusRequester() }
                        LazyRow(modifier = Modifier.focusRestorer(), contentPadding = PaddingValues(8.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            items(listOf("本地音乐", "本地／USB 目录", "NAS 音乐", "WebDAV", "我的歌单", "音乐位置", "索引曲库")) { name -> TvAction(name, if (name == "本地音乐") Modifier.focusRequester(musicSourceFocus) else Modifier, selected = musicTab == name) { musicTab = name } }
                        }
                        if (musicTab == "我的歌单") PlaylistBrowser(state.music, queue = {
                            controller?.let { c -> (0 until c.mediaItemCount).mapNotNull { index ->
                                val item = c.getMediaItemAt(index); val extras = item.mediaMetadata.extras
                                if (extras?.getString("domain") != "music") null else runCatching {
                                    Media.from(org.json.JSONObject(extras.getString("media")!!)).copy(lines = listOf(PlayLine(extras.getString("line").orEmpty(), listOf(Episode(extras.getString("episode").orEmpty(), item.localConfiguration!!.uri.toString())))))
                                }.getOrNull()
                            } }.orEmpty()
                        }, onRootBack = { musicTab = "本地音乐"; musicSourceFocus.requestFocus() }, play = { songs, index ->
                            if (controller == null) model.message("播放服务尚未就绪")
                            else {
                                val episode = songs[index].lines.first().episodes.first()
                                val issue = musicFormatIssue(episode.url) ?: musicFormatIssue(episode.name)
                                if (issue != null) model.message(issue) else {
                                    controller.setMediaItems(songs.map { song -> val line = song.lines.first(); playbackItem(song, line.episodes.first(), line.name) }, index, 0)
                                    controller.prepare(); controller.play(); returnToNowPlaying = false; fullPlayer = true
                                }
                            }
                        }, append = { directoryMusic(it, false) })
                        else if (musicTab == "NAS 音乐") NasBrowser(onRootBack = { musicTab = "本地音乐"; musicSourceFocus.requestFocus() }, batch = ::directoryMusic, startCue = ::cueMusic) { media, episode -> play(media, episode, "NAS") }
                        else if (musicTab == "WebDAV") WebDavBrowser(onRootBack = { musicTab = "本地音乐"; musicSourceFocus.requestFocus() }, batch = ::directoryMusic, startCue = ::cueMusic) { media, episode -> play(media, episode, "WebDAV") }
                        else if (musicTab == "音乐位置") MusicLocationBrowser(onRootBack = { musicTab = "本地音乐"; musicSourceFocus.requestFocus() }, stop = { id ->
                            controller?.let { player ->
                                if (playbackIdentity(player.currentMediaItem)?.sourceId == id) {
                                    player.pause()
                                    player.stop()
                                }
                            }
                        }, batch = ::directoryMusic, startCue = ::cueMusic, safRevision = safRevision, pickSafTree = pickSafTree, play = { media, episode -> play(media, episode, media.lines.first().name) })
                        else if (musicTab == "索引曲库") MusicIndexBrowser(onRootBack = { musicTab = "本地音乐"; musicSourceFocus.requestFocus() }) { media, episode -> play(media, episode, media.lines.first().name) }
                        else if (musicTab == "本地／USB 目录") LocalFileBrowser(folderRevision, pickMusicFolder, ::directoryMusic, startCue = ::cueMusic, play = { media, episode -> play(media, episode, "本地目录") })
                        else BoxWithConstraints(Modifier.fillMaxSize()) {
                            val showSummary = maxWidth >= 700.dp && !LocalTvDisplay.current.largeText
                            Row(horizontalArrangement = Arrangement.spacedBy(20.dp)) {
                                Column(Modifier.weight(0.65f), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                                    FlowRow(horizontalArrangement = Arrangement.spacedBy(10.dp),
                                        verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                        TvAction("添加本地媒体", Modifier.focusRequester(firstAction).focusProperties { up = musicSourceFocus }, onClick = pickMedia)
                                        TvAction("正在播放", Modifier.focusRequester(nowPlayingFocus)) {
                                            if (controller == null) model.message("播放服务尚未就绪")
                                            else if (controller.currentMediaItem?.mediaMetadata?.extras?.getString("domain") == "music") { returnToNowPlaying = true; fullPlayer = true }
                                            else restoreMusic()
                                        }
                                    }
                                    LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                        if (!showSummary) item { Text("${state.music.size} 个本地媒体", color = Muted, fontSize = 16.sp) }
                                        items(state.music, key = { it.id }) { song ->
                                            TvAction(song.title, Modifier.fillMaxWidth(), supportingText = song.summary,
                                                glyph = ActionGlyph.MUSIC, listRow = true, contentAlignment = Alignment.CenterStart) {
                                                song.lines.firstOrNull()?.episodes?.firstOrNull()?.let { play(song, it) }
                                            }
                                        }
                                    }
                                }
                                if (showSummary) Column(Modifier.weight(0.35f).background(Surface, RoundedCornerShape(16.dp)).padding(20.dp),
                                    verticalArrangement = Arrangement.spacedBy(16.dp)) {
                                    Text("音乐库", color = Amber, fontSize = 25.sp)
                                    Text("${state.music.size} 个本地媒体", color = Muted)
                                    Text("重启后保留上次音乐队列与进度；选择“正在播放”，再按播放继续。", color = Muted, fontSize = 16.sp)
                                    Text("通过系统文件选择器授权读取；文件仍保存在原位置。", color = Muted, fontSize = 16.sp)
                                }
                            }
                        }
                    }
                    "搜索" -> Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        var query by remember { mutableStateOf(state.searchText) }
                        LaunchedEffect(state.searchText) {
                            if (state.searchText.isNotBlank() && query != state.searchText) query = state.searchText
                        }
                        val voiceLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
                            val text = result.data?.getStringArrayListExtra(android.speech.RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()
                            if (!text.isNullOrBlank()) { query = text; model.search(text) }
                        }
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            InputField(query, { query = it; if (state.busy && state.searchStatuses.isNotEmpty()) model.cancelSearch() }, "输入影片名称", Modifier.weight(1f).focusRequester(firstAction))
                            TvAction("语音") {
                                val intent = android.content.Intent(android.speech.RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                                    putExtra(android.speech.RecognizerIntent.EXTRA_LANGUAGE_MODEL, android.speech.RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                                    putExtra(android.speech.RecognizerIntent.EXTRA_LANGUAGE, "zh-CN")
                                    putExtra(android.speech.RecognizerIntent.EXTRA_MAX_RESULTS, 1)
                                }
                                runCatching { voiceLauncher.launch(intent) }.onFailure { model.message("语音输入不可用，请手动输入") }
                            }
                            TvAction("搜索") { model.search(query) }
                        }
                        Text("搜索范围：已启用且支持搜索的来源 · ${state.searchStatuses.count { it.state != "pending" }}/${state.searchStatuses.size} 已结束${if (state.searchText.isBlank()) "" else " · 当前结果：${state.searchText}"}", color = Muted, fontSize = 15.sp)
                        if (state.searchStatuses.isNotEmpty()) LazyRow(modifier = Modifier.focusRestorer(), contentPadding = PaddingValues(8.dp), horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                            items(state.searchStatuses, key = { it.sourceId }) { status ->
                                val label = when (status.state) {
                                    "pending" -> "${status.name} · 等待响应"
                                    "cancelled" -> "${status.name} · 已取消"
                                    "failed" -> "${status.name} · 失败"
                                    else -> "${status.name} · ${status.count} 项"
                                }
                                Text(if (status.state == "failed") "$label（${status.error}）" else label,
                                    color = if (status.state == "failed") Amber else Muted, fontSize = 14.sp, maxLines = 2)
                            }
                        }
                        if (state.searchStatuses.isEmpty()) {
                            if (state.items.isEmpty() && state.searches.isNotEmpty()) LazyRow(modifier = Modifier.focusRestorer(), contentPadding = PaddingValues(8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                items(state.searches) { term -> TvAction(term) { query = term; model.search(term) } }
                            }
                            MediaGrid(state.items, Modifier.weight(1f), true, state.catalogAnchor, state.catalogAnchorIndex) { media, _ -> model.detail(media) }
                        } else {
                            SearchResultRows(state, true, Modifier.weight(1f)) { model.detail(it) }
                        }
                    }
                    "我的" -> MyLibraryPage(state, model, play = { media, episode -> play(media, episode) })
                    "来源" -> {
                        var sourceQuery by rememberSaveable { mutableStateOf("") }
                        var sourceScopeCurrent by rememberSaveable { mutableStateOf(false) }
                        var statusFilter by rememberSaveable { mutableStateOf(SourceResultFilter.ALL.name) }
                        var managementOpen by rememberSaveable { mutableStateOf(false) }
                        val filter = SourceResultFilter.valueOf(statusFilter)
                        val sourceOrigin = state.activeRepository.takeIf { sourceScopeCurrent }
                        val visibleSources = if (filter == SourceResultFilter.ALL && sourceQuery.isBlank() && sourceOrigin == null) state.sources else {
                            val results = if (filter.usesResults) state.sourceBatch?.results.orEmpty() else emptyMap()
                            produceState<List<Source>>(emptyList(), state.sources, results, sourceQuery, filter, sourceOrigin) {
                                value = withContext(Dispatchers.Default) { filterSourceResults(state.sources, results, sourceQuery, filter, sourceOrigin) }
                            }.value
                        }
                        LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(horizontal = 6.dp, vertical = 4.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            item("source-tools") { Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        BoxWithConstraints(Modifier.fillMaxWidth()) {
                            val stacked = maxWidth < 600.dp || LocalTvDisplay.current.largeText
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp), itemVerticalAlignment = Alignment.CenterVertically) {
                                InputField(sourceQuery, { sourceQuery = it.take(100) }, "搜索来源名称",
                                    if (stacked) Modifier.fillMaxWidth() else Modifier.weight(1f))
                                TvAction(if (sourceScopeCurrent) "范围：当前仓" else "范围：全部仓") { sourceScopeCurrent = !sourceScopeCurrent }
                                TvAction(if (managementOpen) "收起仓库管理" else "仓库管理", Modifier.focusRequester(firstAction)) { managementOpen = !managementOpen }
                            }
                        }
                        Row(modifier = Modifier.focusRestorer().horizontalScroll(rememberScrollState()).padding(8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            SourceResultFilter.entries.forEach { value -> TvAction(value.label, selected = value == filter) { statusFilter = value.name } }
                        }
                        if (managementOpen)
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            TvAction("添加配置地址") { importDialog = true }
                            TvAction("扫码推送", glyph = ActionGlyph.QR) { pairingOpen = true }
                            TvAction("选择 JSON 文件", onClick = pickConfig)
                            // TV ROMs whose documents picker returns an unreadable content URI are
                            // handled here: jump straight to the app-owned browse, no failing detour.
                            TvAction("配置目录导入", onClick = pickLocalConfig)
                            TvAction("切换仓库") { repositoryDialog = true }
                            if (state.repositories.any { it.origin == state.activeRepository && it.warehouses > 0 }) TvAction("打开仓库目录", onClick = model::openSavedRepository)
                            if (state.repositories.any { it.origin == state.activeRepository && it.warehouses > 0 } && state.activeRepository?.startsWith("http") == true)
                                TvAction("更新当前仓库") { model.importUrl(state.activeRepository!!) }
                            if (state.activeRepository != null) TvAction("修订记录", onClick = model::showRevisions)
                            if (state.activeRepository != null) TvAction("删除当前仓库", onClick = model::previewRepositoryDeletion)
                            if (state.activeRepository != null) TvAction(if (state.activeRepository in state.enabledRepositoryOrigins) "停用当前仓" else "启用当前仓", onClick = model::toggleActiveRepository)
                        }
                        SourceBatchControls(state, model, currentScopeOnly = sourceScopeCurrent)
                        Text("已启用 ${state.enabledRepositoryOrigins.size} 个仓库 · ${state.contentSources.size} 个来源 · 共保存 ${state.sources.size} 个 · 导入配置与执行代码分别审核", color = Muted, fontSize = 16.sp)
                        Text("当前管理仓：${state.activeRepository?.ifBlank { "本地与旧版来源" } ?: "尚无仓库"}", color = Muted, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text("显示 ${visibleSources.size} / ${state.sources.size} 个来源", color = Muted, fontSize = 14.sp)
                            } }
                            items(visibleSources, key = { it.id }) { source ->
                                var expanded by rememberSaveable(source.id) { mutableStateOf(false) }
                                val preflightFocus = remember(source.id) { FocusRequester() }
                                val checkFocus = remember(source.id) { FocusRequester() }
                                val revokeFocus = remember(source.id) { FocusRequester() }
                                val typeLabel = if (source.kind == -1) "直播列表" else "类型 ${source.kind}"
                                val statusLabel = when {
                                    !source.enabled -> "已停用"
                                    source.kind == 3 && !source.runtimeApproved -> "等待执行批准"
                                    !source.supported -> "当前版本不支持"
                                    else -> "已启用"
                                }
                                val searchLabel = if (source.kind != -1 && !source.searchable) " · 搜索关闭" else ""
                                val revision = state.revisions[source.origin]
                                val healthLabel = if (revision != null && revision > 0) "${source.health} · 修订 $revision" else source.health
                                val summaryLine = "$typeLabel · $statusLabel$searchLabel · $healthLabel"
                                Column(
                                    Modifier.fillMaxWidth().background(Surface, TvNavShape).padding(horizontal = 14.dp, vertical = 7.dp),
                                    verticalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    if (layout.largeText) {
                                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                            Text(source.name, fontSize = 20.sp, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                            Text(summaryLine, color = if (!source.supported) ErrorText else Muted, fontSize = 14.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                                TvAction(if (expanded) "收起" else "管理此源", selected = expanded) { expanded = !expanded }
                                                TvAction(if (source.enabled) "停用" else "启用") { model.toggle(source) }
                                            }
                                        }
                                    } else {
                                        // 紧凑单行左右平行布局：高度压缩至原版约 1/2，功能按键与信息区平行放置且严格防溢出。
                                        Row(
                                            Modifier.fillMaxWidth(),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                                        ) {
                                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                                Text(source.name, fontSize = 18.sp, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                                Text(summaryLine, color = if (!source.supported) ErrorText else Muted, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                            }
                                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                                                TvAction(if (expanded) "收起" else "管理此源", selected = expanded) { expanded = !expanded }
                                                TvAction(if (source.enabled) "停用" else "启用") { model.toggle(source) }
                                            }
                                        }
                                    }
                                    if (expanded && source.checkedAt > 0) Text("最近检查：" + java.time.Instant.ofEpochMilli(source.checkedAt).atZone(java.time.ZoneId.systemDefault()).format(java.time.format.DateTimeFormatter.ofPattern("MM-dd HH:mm")), color = Muted, fontSize = 13.sp)
                                    if (expanded) FlowRow(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                        if (source.kind == 3) TvAction("运行包预检", Modifier.focusRequester(preflightFocus).focusProperties {
                                            if (source.runtimeApproved) right = checkFocus
                                        }.onPreviewKeyEvent { event ->
                                            if (source.runtimeApproved && event.key == Key.DirectionRight) {
                                                if (event.type == KeyEventType.KeyDown) checkFocus.requestFocus()
                                                true
                                            } else false
                                        }) { model.inspectRuntime(source) }
                                        else TvAction("核查") { model.checkSource(source) }
                                        if (source.runtimeApproved) {
                                            TvAction("核查目录", Modifier.focusRequester(checkFocus).focusProperties { left = preflightFocus; right = revokeFocus }) { model.checkSource(source) }
                                            TvAction("撤销执行", Modifier.focusRequester(revokeFocus).focusProperties { left = checkFocus }) { model.revokeRuntime(source) }
                                        }
                                        if (source.runtimeApproved || source.kind == 4) {
                                            TvAction(if (source.webParseApproved) "网页嗅探：开" else "网页嗅探：关") { model.toggleWebParse(source) }
                                            if (source.webParseApproved) TvAction("网页登录") {
                                                context.startActivity(android.content.Intent(context, LoginActivity::class.java)
                                                    .putExtra("sourceId", source.id).putExtra("url", source.url.ifBlank { source.origin }))
                                            }
                                        }
                                        // 直播源支持远程与本地文件，两者都允许直接重抓；VOD/运行包仍走「刷新配置」。
                                        if (source.enabled && source.supported && source.kind != -1) TvAction("深度检查一个样本", enabled = !state.busy) { model.deepCheckSource(source) }
                                        if (source.kind == -1) TvAction("重新抓取频道") { model.browse(source, refresh = true) }
                                        else if (source.origin.startsWith("http://") || source.origin.startsWith("https://")) TvAction("刷新配置") { model.importUrl(source.origin, source.name) }
                                        TvAction("删除") { model.delete(source) }
                                    }
                                }
                            }
                        }
                    }
                    "设置" -> CompositionLocalProvider(LocalPlainSettingsLabels provides true) {
                        SettingsPage(state, model, firstAction,
                            themesEnabled = seasonReady, onSeason = ::chooseSeason,
                            textScale = textScale, onTextScale = { textScale = it; displayPreferences.edit().putInt("textScale", it).apply() },
                            safeInset = safeInset, onSafeInset = { safeInset = it; displayPreferences.edit().putInt("safeInset", it).apply() },
                            reduceMotion = reduceMotion, onReduceMotion = { reduceMotion = !reduceMotion; displayPreferences.edit().putBoolean("reduceMotion", reduceMotion).apply() },
                            lowPower = lowPower, onLowPower = { lowPower = !lowPower; displayPreferences.edit().putBoolean("lowPower", lowPower).apply() },
                            showSources = homeShowSources, onShowSources = { homeShowSources = !homeShowSources; homePreferences.edit().putBoolean("showSources", homeShowSources).apply() },
                            showChannels = homeShowChannels, onShowChannels = { homeShowChannels = !homeShowChannels; homePreferences.edit().putBoolean("showChannels", homeShowChannels).apply() },
                            showHistory = homeShowHistory, onShowHistory = { homeShowHistory = !homeShowHistory; homePreferences.edit().putBoolean("showHistory", homeShowHistory).apply() },
                            requestLan = requestLan, openDiagnostics = { diagnostics = true }, openMusicTab = { tab -> musicTab = tab; model.page("音乐") },
                            openPairing = { pairingOpen = true }, exportMigration = exportMigration, importMigrationFile = importMigrationFile,
                            compactLayout = compactLayout, onCompactLayout = { compactLayout = !compactLayout; displayPreferences.edit().putBoolean("compactLayout", compactLayout).apply() },
                            onResetDisplay = { textScale = 100; safeInset = 0; reduceMotion = false; lowPower = false; compactLayout = true; posterWall = true
                                chooseSeason(TvSeason.AUTUMN)
                                displayPreferences.edit().putInt("textScale", 100).putInt("safeInset", 0).putBoolean("reduceMotion", false).putBoolean("lowPower", false).putBoolean("compactLayout", true).putBoolean("posterWall", true).apply() })
                    }
                }
            }
            }
                AppNavigationRail(currentPage, denseTv, railExpanded, layout.layoutTextScale, navigationFocus, contentFocus,
                    onFocus = { navigationFocused = it }) { name ->
                    if (name == "YouTube") {
                        controller?.pause()
                        context.startActivity(android.content.Intent(context, com.freedesk.tv.youtube.YouTubeClientActivity::class.java))
                    } else if (currentPage == name) {
                        runCatching { contentFocus.requestFocus() }
                    } else {
                        model.page(name)
                    }
                }
            }
            }
            if (fullPlayer && controller != null) PlaybackScreen(controller, pickLyrics, lyricsRevision, onExit = {
                if (state.page == "直播") {
                    liveFullscreenReturn++
                    if (controller.currentMediaItem?.mediaMetadata?.extras?.getString("domain") == "live") {
                        val previewMute = playbackPreferences[PlaybackPreferences.previewMute]
                        controller.volume = if (previewMute) 0f else 1f
                    }
                }
                fullPlayer = false
                // Video playback changes history, not the repository or music catalogue.
                // Keep the existing music refresh path for edits made in its player.
                if (controller.currentMediaItem?.mediaMetadata?.extras?.getString("domain") == "music") model.refresh()
                else model.refreshPersonal()
            }, onChannelStep = { step ->
                val current = playbackIdentity(controller.currentMediaItem)
                val channels = playableLiveChannels(state.items, current?.sourceId.orEmpty())
                val index = channels.indexOfFirst { it.id == current?.mediaId }
                val next = if (index >= 0) channels.getOrNull(index + step) else null
                if (next != null) liveChannelEpisode(next)?.let { (line, episode) -> play(next, episode, line.name) }
            }, safeInset = safeInset, pickArtwork = pickArtwork, artworkRevision = artworkRevision, pickSubtitle = pickSubtitle, subtitleRevision = subtitleRevision, liveSources = state.contentSources,
                liveChannels = if (state.contentSources.any { it.id == state.selectedSource && it.configDigest == state.selectedSourceDigest }) state.items else emptyList(), requestNotifications = requestNotifications,
                sessionError = playbackSessionError, onClearSessionError = clearPlaybackSessionError)
        }
        if (diagnostics) DiagnosticsPanel(close = { diagnostics = false }, export = exportDiagnostics)
        if (pairingOpen) PairingDialog(model, requestLan) { pairingOpen = false }
        state.migrationPreview?.let { preview -> TvDialog(onDismissRequest = model::dismissMigration) {
            val confirm = remember { FocusRequester() }
            var replaceConflicts by remember(preview) { mutableStateOf(false) }
            Column(Modifier.widthIn(max = 680.dp).heightIn(max = 640.dp).background(Raised, RoundedCornerShape(16.dp)).verticalScroll(rememberScrollState()).padding(24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("迁移包预览", fontSize = 26.sp)
                Text("schemaVersion ${preview.schemaVersion}${if (preview.exportedAt > 0) " · 导出于 ${java.time.Instant.ofEpochMilli(preview.exportedAt).atZone(java.time.ZoneId.systemDefault()).format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm"))}" else ""}", color = Muted, fontSize = 15.sp)
                Text("收藏 ${preview.favorites} · 历史 ${preview.history} · 歌单 ${preview.playlists} · 来源 ${preview.sources} · 搜索词 ${preview.searches}", fontSize = 17.sp)
                preview.warnings.forEach { Text(it, color = Amber, fontSize = 15.sp) }
                TvAction("冲突保留本机：已有记录不变，跳过对应迁入记录", selected = !replaceConflicts) { replaceConflicts = false }
                TvAction("冲突采用迁入：覆盖同身份记录或同名歌单，其他资料保留", selected = replaceConflicts) { replaceConflicts = true }
                Text("合并前保存私有备份；应用失败保留原库。成功后可在设置→存储中撤销最近一次有变更的迁移，后续修改会先核对冲突。", color = Muted, fontSize = 15.sp)
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    TvAction("确认合并", Modifier.focusRequester(confirm)) { model.confirmMigration(replaceConflicts) }
                    TvAction("取消", onClick = model::dismissMigration)
                }
            }
            LaunchedEffect(Unit) { confirm.requestFocus() }
        } }
        state.migrationUndoPreview?.let { preview -> MigrationUndoDialog(preview, state.busy, state.message,
            model::dismissMigrationUndo, model::confirmMigrationUndo) }
        if (importDialog) TextDialog("添加配置地址", "https://…", { importDialog = false }, { importDialog = false; model.importUrl(it) }, keyboardType = androidx.compose.ui.text.input.KeyboardType.Uri)
        if (repositoryDialog) RepositoryChoiceDialog(state.repositories, state.activeRepository, state.enabledRepositoryOrigins, { repositoryDialog = false }) { origin ->
            repositoryDialog = false; model.selectRepository(origin)
        }
        state.runtimePreview?.let { (name, inspection) -> TvDialog(onDismissRequest = model::dismissRuntime) {
            val closeFocus = remember { FocusRequester() }
            Column(Modifier.widthIn(max = 760.dp).heightIn(max = 620.dp).background(Raised, RoundedCornerShape(16.dp)).verticalScroll(rememberScrollState()).padding(24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("运行包预检 · $name", fontSize = 25.sp)
                Text(inspection.summary + if (inspection.rejectionReason.isNotBlank()) "\n不兼容原因：${inspection.rejectionReason}" else "", color = Amber, fontSize = 20.sp)
                if (inspection.profile == Profile.JS) {
                    Text("${inspection.bytes / 1024} KiB · 单文件 JS · SHA-256\n${inspection.sha256}", color = Ink, fontSize = 14.sp)
                    Text("JS 档案在宿主提供的 QuickJS 运行时内执行，只暴露白名单宿主 API（req／getHeaders／setResult／pdfa／pdfh／pd／local）；无文件、进程、模块加载能力。", color = Muted, fontSize = 14.sp)
                } else {
                    Text("${inspection.bytes / 1024} KiB · ${inspection.dexCount} 个 DEX · ${inspection.classCount} 个类\n站点类：${if (inspection.siteClassFound) "已找到" else "未找到"}\nMD5：${if (inspection.md5HintMismatch) "缓存提示未命中，以实际SHA-256审核" else if (inspection.md5Checked) "与配置一致" else "配置未提供"}\n原生架构：${inspection.nativeAbis.joinToString().ifBlank { "无" }}", color = Ink)
                    Text("SHA-256\n${inspection.sha256}", color = Muted, fontSize = 14.sp)
                    Text("二级DEX加载引用：${if (inspection.dexLoading) "有" else "未发现"} · 原生加载引用：${if (inspection.nativeLoading) "有" else "未发现"} · 进程执行引用：${if (inspection.processExecution) "有" else "未发现"}", color = Muted, fontSize = 14.sp)
                    if (inspection.unpackagedNativeLoading && !inspection.restrictedDexExecutable && !inspection.remoteProtectedDexExecutable) Text("包内没有原生库，不代表不会下载或加载二级原生库；完整依赖图仍需核查。", color = Amber, fontSize = 14.sp)
                    if (inspection.restrictedDexExecutable) Text("此固定档案不会运行全局初始化或包级静态代理钩子，排除类：${RestrictedDexProfiles.deniedClasses(inspection.restrictedDexProfile).joinToString("、")}。其他来源或包更新不继承该规则。来源进程仍共享应用权限，这不是任意插件的安全沙箱。", color = Amber, fontSize = 14.sp)
                    val devicePageKb = remember { runCatching { android.system.Os.sysconf(android.system.OsConstants._SC_PAGESIZE) / 1024L }.getOrDefault(4L) }
                    inspection.nativeLibraries.forEach { library ->
                        val alignNote = if (library.aligned16kb) "对齐" else if (devicePageKb <= 4L) "未对齐（当前${devicePageKb}KB设备兼容）" else "未对齐（16KB设备不兼容）"
                        Text("${library.entry.substringAfterLast('/')} · ${library.abi} · ELF载入段16KB：$alignNote", color = Muted, fontSize = 14.sp)
                        Text("原生依赖：${library.needed.joinToString("、").ifBlank { "未声明" }}", color = Muted, fontSize = 14.sp)
                    }
                    if (inspection.nativeDependencies.any { it.packagedEntry.isEmpty() }) {
                        Text(if (inspection.nativeExecutable || inspection.genericNativeDexExecutable || inspection.genericProtectedDexExecutable)
                            "包含设备 NDK 系统库依赖，运行时会严格核对本机 ABI、依赖白名单与只读权限。"
                            else "部分原生依赖未打包；仍需核对系统／宿主是否提供及API版本，不能据此批准加载。", color = Muted, fontSize = 14.sp)
                    }
                    inspection.protectedPayloads.forEach { payload ->
                        Text("保护载荷：${payload.entry} · ${payload.bytes / 1024} KiB\nSHA-256\n${payload.sha256}", color = Muted, fontSize = 14.sp)
                    }
                    if (inspection.protectedPayloads.isNotEmpty()) {
                        Text(when {
                            inspection.protectedDexExecutable -> "已匹配固定保护加载档案；初始化会载入包内二级代码，搜索与播放仍需分别验证。"
                            inspection.genericProtectedDexExecutable -> "已识别通用保护壳 DEX／JNI 契约（运行时由包内原生库解密加载二级代码）。仅在信任配置来源时批准；包更新导致 SHA-256 变化后自动失效。"
                            else -> "保护载荷缺少匹配的原生库或 Init 入口，无法安全加载。"
                        }, color = Amber, fontSize = 14.sp)
                    }
                    Text("此检查不执行代码，也不代表目录或播放兼容。ELF载入段对齐检查不能代替原生库的系统版本与实际加载验收。", color = Muted)
                    Text("额外代码加载引用：${if (inspection.codeLoading) "有" else "未发现"} · 进程执行引用：${if (inspection.processExecution) "有" else "未发现"}\n符号引用检查不能证明代码安全，也不代表这些路径一定会执行。", color = Muted, fontSize = 14.sp)
                }
                when {
                    inspection.eggpDexExecutable -> Text("已匹配 eggp 站点初始化档案；配置和运行包摘要变化后须重新核对。来源进程共享应用权限。", color = Amber)
                    inspection.restrictedDexExecutable -> Text("固定受限DEX档案可进入执行批准。批准绑定此站点、配置、根包摘要及当前规则版本；不会因此放行其他入口或被排除的辅助类。", color = Amber)
                    inspection.protectedDexExecutable -> Text("此保护加载档案绑定固定整包与声明站点。允许后会初始化原生库和包内二级代码；配置或摘要变化即失效。来源进程共享应用权限，不是安全沙箱。", color = Amber)
                    inspection.genericProtectedDexExecutable -> Text("通用保护壳 DEX 可进入执行批准：将在独立 :sources 进程加载本机原生库并调用 Init 引导二级代码；仅绑定当前 SHA-256，包更新自动失效。独立进程仍共享应用权限，请确认信任后批准。", color = Amber)
                    inspection.remoteProtectedDexExecutable -> Text("远程保护壳引导 DEX 可进入执行批准：运行时将在独立 :sources 进程按本机 ABI 拉取校验后的加密载荷与原生解密库并调用 Init 引导；仅绑定当前 SHA-256，包更新自动失效。请确认信任后批准。", color = Amber)
                    inspection.nativeExecutable -> Text("已匹配原生审核白名单 ${inspection.nativeExecutionProfile}。仍需允许此站点、配置与整包摘要执行；运行时重新核对 ABI、依赖、只读文件及当前设备内存页。来源进程共享应用权限，不是安全沙箱。", color = Amber)
                    inspection.genericNativeDexExecutable -> Text("通用原生／扩展 DEX 可进入执行批准：运行时会在独立 :sources 进程核对本机 ABI、只读原生库与配置摘要；仅在信任来源时批准。", color = Amber)
                    inspection.jsExecutable -> Text("JS 档案可进入执行批准。仅在已核查脚本来源时允许；脚本在受限运行时内执行但共享应用网络身份。批准仅绑定此站点、配置与上方摘要，配置或文件变化即失效。", color = Amber)
                    inspection.plainExecutable -> Text("普通 DEX 可进入执行批准。仅在已核查并信任作者时允许；独立来源进程共享应用权限，不是安全沙箱。批准仅绑定此站点、配置与上方摘要，配置变化即失效。", color = Amber)
                }
                if (inspection.protectedDexProfile == ProtectedDexProfiles.CURRENT) Text("新版固定包实验适配：尚未完成本机播放验收。仅在信任此插件时批准；首次运行仍可能遇到初始化或登录问题。", color = Amber)
                if (inspection.executable) TvAction("我已核查并信任，允许此摘要执行", primary = true, onClick = model::approveRuntime)
                TvAction("关闭", Modifier.focusRequester(closeFocus), onClick = model::dismissRuntime)
            }
            LaunchedEffect(Unit) { closeFocus.requestFocus() }
        } }
        state.runtimeBatchPreflight?.takeIf { it.showDialog }?.let { preflight ->
            TvDialog(onDismissRequest = model::dismissRuntimeBatchPreflight) {
                val closeFocus = remember { FocusRequester() }
                val totalPending = preflight.groups.sumOf { it.pendingApproveSources.size }
                Column(
                    Modifier.fillMaxWidth().widthIn(max = 920.dp).heightIn(max = 640.dp)
                        .background(Raised, RoundedCornerShape(16.dp)).padding(22.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp, Alignment.Start), verticalArrangement = Arrangement.spacedBy(4.dp), itemVerticalAlignment = Alignment.CenterVertically) {
                        Text("运行包批量预检汇总", fontSize = 24.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(end = 8.dp))
                        Text("共 ${preflight.groups.size} 个运行包 · 覆盖 ${preflight.totalDynamicSources} 个动态源", color = Muted, fontSize = 14.sp)
                    }
                    Text("同一仓库共用同一个运行包仅下载校验一次；点击批准将按该包 SHA-256 原子授权，包更新后自动失效。", color = Muted, fontSize = 14.sp)
                    LazyColumn(Modifier.fillMaxWidth().weight(1f, fill = false), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        items(preflight.groups, key = { it.key }) { group ->
                            val pendingCount = group.pendingApproveSources.size
                            Column(
                                Modifier.fillMaxWidth().background(Surface, TvNavShape).padding(14.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                        Text("${group.displayName}  ·  ${group.tierLabel}", color = Ink, fontSize = 17.sp, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                        val sizeInfo = if (group.bytes > 0) "${(group.bytes / 1024).coerceAtLeast(1)} KiB · SHA-256 ${group.sha256.take(16)}…" else group.networkError.ifBlank { "无有效运行包" }
                                        Text(sizeInfo, color = Muted, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                        if (group.nativeSummary.isNotBlank()) {
                                            Text(group.nativeSummary, color = Muted, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                        }
                                        Text(
                                            "可批准 ${group.executableSources.size} 个（已批准 ${group.alreadyApprovedCount} · 待批准 $pendingCount）· 不兼容/失败 ${group.incompatibleSources.size} 个",
                                            color = if (pendingCount > 0) Amber else Muted,
                                            fontSize = 13.sp,
                                        )
                                    }
                                    if (pendingCount > 0 && group.sha256.isNotBlank()) {
                                        TvAction("批准此包 $pendingCount 个源", primary = true) {
                                            model.approveRuntimeBatchGroup(group.key)
                                        }
                                    }
                                }
                                if (group.riskHint.isNotBlank() && group.executableSources.isNotEmpty()) {
                                    Text(group.riskHint, color = Amber, fontSize = 12.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                }
                                if (group.incompatibleSources.isNotEmpty()) {
                                    val sampleErr = group.incompatibleSources.take(2).joinToString("；") { "${it.first.name}(${it.second})" }
                                    Text("未通过示例：$sampleErr", color = ErrorText, fontSize = 12.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                }
                            }
                        }
                    }
                    FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp, Alignment.End), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (totalPending > 0) {
                            TvAction("一键批准全部兼容源（$totalPending）", primary = true, onClick = model::approveAllCompatibleRuntimeGroups)
                        }
                        TvAction("关闭", Modifier.focusRequester(closeFocus), onClick = model::dismissRuntimeBatchPreflight)
                    }
                }
                LaunchedEffect(Unit) { closeFocus.requestFocus() }
            }
        }
        state.importPreview?.let { preview -> ImportPreviewDialog(preview, state.importChain,
            model::dismissImport, { model.confirmImport(autoPrepareRuntimes = true) }, busy = state.busy, error = state.message, back = model::backImport, showParent = state.importHasParent, restoreWarehouseUrl = state.importReturnTarget,
            openWarehouse = model::openWarehouse) }
        state.repositoryDeletion?.let { preview -> RepositoryDeletionDialog(preview, state.busy, state.message,
            model::dismissRepositoryDeletion, model::confirmRepositoryDeletion) }
        if (state.revisionRestore == null) state.revisionHistory?.let { history -> RevisionHistoryDialog(history, state.busy, state.message,
            model::dismissRevisions, model::previewRevisionRestore) }
        state.revisionRestore?.let { plan -> ImportPreviewDialog(plan.preview, emptyList(),
            model::dismissRevisionRestore, model::confirmRevisionRestore, title = "预览恢复修订", confirmLabel = "确认恢复",
            busy = state.busy, error = state.message, allowOpenWarehouses = false, allowConfirm = true) { _, _ -> } }
        LaunchedEffect(state.page, state.detail?.id, state.activeRepository, fullPlayer, if (state.page == "直播") state.selectedSource else "") {
            if (!fullPlayer) {
                snapshotFlow { windowInfo.isWindowFocused }.first { it }
                withFrameNanos { }
                if (returnNavigation) { navigationFocus.getValue("首页").requestFocus(); returnNavigation = false }
                else if (state.page == "首页" && state.detail == null && homeRestorePending) {
                    val fromContinue = homeAnchor.startsWith("continue:")
                    val targetId = homeAnchor.substringAfter(':')
                    val index = if (fromContinue) homeContinuing.indexOfFirst { it.media.id == targetId }
                        else homeFavorites.indexOfFirst { it.id == targetId }
                    if (index >= 0) {
                        val sectionKey = if (fromContinue) "home-continue" else "home-favorites"
                        val row = if (fromContinue) homeContinueList else homeFavoriteList
                        val viewport = homeList.layoutInfo
                        val section = viewport.visibleItemsInfo.firstOrNull { it.key == sectionKey }
                        if (section == null || section.offset < viewport.viewportStartOffset ||
                            section.offset + section.size > viewport.viewportEndOffset) {
                            // Summary, then the optional continuation section, then shortcuts and favorites.
                            val sectionIndex = if (fromContinue) 2 else if (homeContinuing.isEmpty()) 4 else 6
                            homeList.scrollToItem(sectionIndex)
                        }
                        withFrameNanos { }
                        val rowInfo = row.layoutInfo
                        if (index < rowInfo.totalItemsCount) {
                            val card = rowInfo.visibleItemsInfo.firstOrNull { it.key == targetId }
                            if (card == null || card.offset < rowInfo.viewportStartOffset ||
                                card.offset + card.size > rowInfo.viewportEndOffset) row.scrollToItem(index)
                            withFrameNanos { }
                        }
                    }
                    if (index < 0 || !runCatching { homeRestoreFocus.requestFocus() }.getOrDefault(false)) {
                        homeList.scrollToItem(0)
                        withFrameNanos { }
                        runCatching { firstAction.requestFocus() }
                    }
                    homeRestorePending = false
                }
                else if (returnToNowPlaying && state.page == "音乐" && state.detail == null) nowPlayingFocus.requestFocus()
                else if (state.detail == null && state.page != "YouTube" && state.page != "我的" && !(state.page == "直播" && state.selectedSource.isNotBlank()) &&
                    !(state.page in listOf("影视", "搜索") && state.catalogAnchorIndex >= 0 && state.items.isNotEmpty())) runCatching { firstAction.requestFocus() }
                returnToNowPlaying = false
            }
        }
        }
        }
}

@Composable internal fun SourceFilterDialog(filters: List<CatalogFilter>, selected: Map<String, String>, dismiss: () -> Unit, apply: (Map<String, String>) -> Unit) {
    key(filters) {
        CatalogFilterDialog("来源筛选", "向来源请求筛选后的内容；翻页保留条件。", "默认", "应用来源筛选", filters, selected, dismiss, apply)
    }
}

@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable private fun CatalogFilterDialog(title: String, hint: String, defaultLabel: String, applyLabel: String,
    filters: List<CatalogFilter>, selected: Map<String, String>, dismiss: () -> Unit, apply: (Map<String, String>) -> Unit) {
    var draft by remember(selected) { mutableStateOf(selected) }
    val cancelFocus = remember { FocusRequester() }
    TvDialog(onDismissRequest = dismiss) {
        val parentScroll = LocalBringIntoViewSpec.current
        val railPadding = 8.dp
        val railInset = with(LocalDensity.current) { railPadding.toPx() }
        val optionScroll = remember(parentScroll, railInset) {
            object : BringIntoViewSpec {
                override fun calculateScrollDistance(offset: Float, size: Float, containerSize: Float): Float {
                    // LazyRow scrolls the layout bounds, while the focus ring follows the scaled button.
                    val focusOverflow = size * (TvButtonFocusScale - 1f) / 2f
                    val gutter = ((containerSize - size) / 2f).coerceIn(0f, railInset + focusOverflow)
                    return parentScroll.calculateScrollDistance(offset - gutter, size + 2 * gutter, containerSize)
                }
            }
        }
        Column(Modifier.widthIn(max = 760.dp).heightIn(max = 620.dp).background(Raised, RoundedCornerShape(16.dp)).padding(24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(title, color = Ink, fontSize = 25.sp)
            Text(hint, color = Muted, fontSize = 15.sp)
            LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                items(filters, key = { it.key }) { filter ->
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(filter.name, color = Amber, fontSize = 17.sp)
                        CompositionLocalProvider(LocalBringIntoViewSpec provides optionScroll) {
                            BoxWithConstraints(Modifier.fillMaxWidth()) {
                                val contentWidth = maxWidth - railPadding * 2
                                val optionWidth = ((contentWidth - railPadding * 2) / TvButtonFocusScale).coerceAtLeast(1.dp)
                                LazyRow(modifier = Modifier.focusRestorer(), contentPadding = PaddingValues(railPadding), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    item { TvAction(defaultLabel, selected = filter.key !in draft) { draft = draft - filter.key } }
                                    items(filter.options, key = { it.value }) { option ->
                                        TvAction(option.name.ifBlank { option.value }, Modifier.widthIn(max = optionWidth),
                                            selected = draft[filter.key] == option.value) { draft = draft + (filter.key to option.value) }
                                    }
                                }
                            }
                        }
                    }
                }
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                TvAction("取消", Modifier.focusRequester(cancelFocus), onClick = dismiss)
                TvAction("重置") { draft = emptyMap() }
                TvAction(applyLabel) { apply(draft) }
            }
        }
        LaunchedEffect(Unit) { cancelFocus.requestFocus() }
    }
}

@Composable private fun EmptyPage(text: String, focus: FocusRequester, add: () -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(16.dp)) { Text(text, fontSize = 25.sp); TvAction("添加来源", Modifier.focusRequester(focus), onClick = add) }
}

@Composable internal fun PairingQrCodeCard(url: String, sizeDp: androidx.compose.ui.unit.Dp = 184.dp) {
    val matrix = remember(url) { encodePairingQrMatrix(url) }
    if (matrix == null) return
    Box(
        Modifier
            .size(sizeDp)
            .background(Color.White, RoundedCornerShape(12.dp))
            .padding(10.dp),
        contentAlignment = Alignment.Center,
    ) {
        Canvas(Modifier.fillMaxSize()) {
            val cell = size.minDimension / matrix.size.toFloat()
            val dark = Color(0xFF111111)
            for (y in 0 until matrix.size) {
                for (x in 0 until matrix.size) {
                    if (matrix.isDark(x, y)) {
                        drawRect(
                            color = dark,
                            topLeft = Offset(x * cell, y * cell),
                            size = Size(cell + 0.5f, cell + 0.5f),
                        )
                    }
                }
            }
        }
    }
}

private fun pairingSummary(request: PairingRequest, kb: Int = (request.config.toByteArray(Charsets.UTF_8).size / 1024).coerceAtLeast(1)): String = when (request.kind) {
    PairingPayloadKind.URL -> request.config
    PairingPayloadKind.FILE -> "${request.fileName.ifBlank { "未命名文件" }}（$kb KB）"
    PairingPayloadKind.JSON -> "JSON 配置文本（$kb KB）"
}

@Composable private fun PairingDialog(model: AppModel, requestLan: () -> Unit, close: () -> Unit) {
    val server = remember { PairingServer() }
    val mainHandler = remember { Handler(Looper.getMainLooper()) }
    val scope = rememberCoroutineScope()
    var address by remember { mutableStateOf("") }
    var port by remember { mutableIntStateOf(0) }
    var remaining by remember { mutableLongStateOf(0) }
    var requests by remember { mutableStateOf(emptyList<PairingRequest>()) }
    var failure by remember { mutableStateOf("") }
    val closeFocus = remember { FocusRequester() }
    val firstConfirmFocus = remember { FocusRequester() }
    LaunchedEffect(Unit) {
        val started = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            runCatching { server.start() to server.lanAddress() }
        }
        started.onSuccess { (p, addr) ->
            port = p
            address = addr
            remaining = server.remainingMs()
            while (remaining > 0) {
                delay(500)
                remaining = server.remainingMs()
            }
            close()
        }.onFailure {
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { runCatching { server.stop() } }
            port = 0
            failure = "无法开启手机配对，请检查局域网权限和网络连接后重试"
        }
    }
    DisposableEffect(Unit) {
        server.onPending = {
            val snapshot = server.pending.toList()
            mainHandler.post { requests = snapshot }
        }
        onDispose {
            server.onPending = null
            mainHandler.removeCallbacksAndMessages(null)
            scope.launch(kotlinx.coroutines.Dispatchers.IO) { runCatching { server.stop() } }
        }
    }
    val pairingUrl = remember(address, port) { if (address.isNotBlank() && port > 0) pairingLanHint(address, port) else "" }
    val display = LocalTvDisplay.current
    TvDialog(onDismissRequest = close) {
        BoxWithConstraints(Modifier.fillMaxWidth().widthIn(max = 880.dp).heightIn(max = 640.dp).background(Raised, RoundedCornerShape(16.dp)).padding(20.dp)) {
            val stacked = maxWidth < 600.dp
            val qrSize = if (display.compactHeight || stacked) 140.dp else 184.dp
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("手机扫码推送（链接 / 文件 / JSON）", fontSize = 22.sp, fontWeight = FontWeight.SemiBold)
                    if (failure.isBlank() && port > 0) {
                        Text("剩余 ${remaining / 1000} 秒", color = Muted, fontSize = 15.sp)
                    }
                }
                if (failure.isNotBlank()) {
                    Text(failure, color = Amber, fontSize = 17.sp)
                    TvAction("局域网访问权限", onClick = requestLan)
                } else {
                    @Composable fun qrPane(paneModifier: Modifier) {
                        Column(paneModifier, horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            if (pairingUrl.isNotBlank()) {
                                PairingQrCodeCard(pairingUrl, sizeDp = qrSize)
                                Text("手机扫码或浏览器访问", color = Muted, fontSize = 14.sp)
                                Text(pairingUrl, color = Amber, fontSize = 14.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            } else {
                                Text("当前网络没有局域网地址，请连接 Wi-Fi 或网线后重试", color = Amber, fontSize = 16.sp)
                            }
                            Box(Modifier.fillMaxWidth().background(Surface, RoundedCornerShape(10.dp)).padding(vertical = 8.dp, horizontal = 12.dp), contentAlignment = Alignment.Center) {
                                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                    Text("6 位配对短码", color = Muted, fontSize = 13.sp)
                                    Text(server.shortCode, fontSize = 26.sp, fontWeight = FontWeight.Bold, color = Ink)
                                }
                            }
                        }
                    }
                    @Composable fun queuePane(paneModifier: Modifier, listModifier: Modifier) {
                        Column(paneModifier, verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            Text("支持推送 HTTP/HTTPS 链接、上传 .json / .m3u / .txt 文件（最大 4 MB）或粘贴 JSON；所有推送均需在设备端确认导入。", color = Muted, fontSize = 14.sp)
                            LazyColumn(listModifier, verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                if (requests.isEmpty()) {
                                    item {
                                        Box(Modifier.fillMaxWidth().background(Surface, RoundedCornerShape(12.dp)).padding(16.dp)) {
                                            Text("等待手机提交链接或文件…", color = Muted, fontSize = 16.sp)
                                        }
                                    }
                                }
                                itemsIndexed(requests, key = { _, it -> it.id }) { index, request ->
                                    Column(Modifier.fillMaxWidth().background(Surface, RoundedCornerShape(12.dp)).padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                            Text(request.kind.label, color = Amber, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                                            Text("来自 ${request.sourceAddress} · ${timeLabel(request.receivedAt)}", color = Muted, fontSize = 14.sp)
                                        }
                                        val summary = remember(request.id, request.config) { pairingSummary(request) }
                                        Text(summary, color = Ink, fontSize = 15.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                            TvAction("确认导入", if (index == 0) Modifier.focusRequester(firstConfirmFocus) else Modifier, primary = true) {
                                                val confirmed = server.takeRequest(request.id)
                                                requests = server.pending.toList()
                                                if (confirmed != null) {
                                                    close()
                                                    when (confirmed.kind) {
                                                        PairingPayloadKind.URL -> model.importUrl(confirmed.config)
                                                        PairingPayloadKind.FILE -> model.importPairedFile(confirmed.fileName, confirmed.config)
                                                        PairingPayloadKind.JSON -> model.importText(confirmed.config)
                                                    }
                                                } else {
                                                    model.message("配对已结束或请求已处理，请重新提交"); close()
                                                }
                                            }
                                            TvAction("拒绝") {
                                                server.pending.remove(request)
                                                requests = server.pending.toList()
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                    if (stacked) {
                        Column(Modifier.fillMaxWidth().weight(1f, fill = false).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                            qrPane(Modifier.fillMaxWidth())
                            queuePane(Modifier.fillMaxWidth(), Modifier.fillMaxWidth().heightIn(min = 120.dp, max = 260.dp))
                        }
                    } else {
                        Row(Modifier.fillMaxWidth().weight(1f, fill = false), horizontalArrangement = Arrangement.spacedBy(22.dp), verticalAlignment = Alignment.Top) {
                            qrPane(Modifier.width(220.dp))
                            queuePane(Modifier.weight(1f), Modifier.fillMaxWidth().heightIn(min = 150.dp, max = 340.dp))
                        }
                    }
                }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                TvAction("停止配对", Modifier.focusRequester(closeFocus), onClick = close)
            }
        }
        }
        LaunchedEffect(requests.firstOrNull()?.id) {
            withFrameNanos { }
            if (requests.isNotEmpty()) runCatching { firstConfirmFocus.requestFocus() }
            else runCatching { closeFocus.requestFocus() }
        }
    }
}

@Composable private fun HomeResumeHeader(recent: History?, resumable: Boolean, emptyAction: String, firstAction: FocusRequester,
    navigationFocus: FocusRequester, pickMedia: () -> Unit, restoreMusic: (() -> Unit)?, open: () -> Unit) {
    val display = LocalTvDisplay.current
    val primary = when {
        recent == null -> emptyAction
        !resumable -> "查看详情"
        recent.duration > 0 && recent.position >= recent.duration - 5000 -> "重新播放"
        else -> "继续播放"
    }
    @Composable fun actions() {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            TvAction(primary, Modifier.focusRequester(firstAction).focusProperties { left = navigationFocus },
                glyph = if (resumable) ActionGlyph.PLAY else actionGlyph(primary), primary = true, onClick = open)
            TvAction("本地媒体", onClick = pickMedia)
            if (restoreMusic != null) TvAction("音乐续播", onClick = restoreMusic)
        }
    }
    @Composable fun summary(history: History, modifier: Modifier) {
        Row(modifier, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            if (!display.largeText && !display.lowPower && history.media.poster.isNotBlank()) {
                val context = LocalContext.current
                val request = remember(context, history.media.poster) {
                    buildPosterImageRequest(context, history.media.poster, 192, 288)
                }
                AsyncImage(request, null, Modifier.width(116.dp).aspectRatio(16f / 9f)
                    .clip(RoundedCornerShape(8.dp)).background(Raised), contentScale = ContentScale.Fit)
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(history.media.title, color = Ink, fontSize = 22.sp, fontWeight = FontWeight.SemiBold, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text("继续上次播放 · ${history.episode}", color = Muted, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (history.duration > 0) Text("${timeLabel(history.position)} / ${timeLabel(history.duration)}", color = Muted, fontSize = 14.sp)
            }
        }
    }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("首页", color = Ink, fontSize = 24.sp, fontWeight = FontWeight.SemiBold)
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val panel = if (recent == null) Modifier else Modifier.background(Surface, RoundedCornerShape(12.dp)).padding(12.dp)
            // Keep the same focusable buttons mounted when the history query finishes.
            if (maxWidth >= 744.dp && !display.largeText) Row(Modifier.fillMaxWidth().then(panel), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                if (recent != null) summary(recent, Modifier.weight(1f))
                actions()
            } else Column(Modifier.fillMaxWidth().then(panel), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (recent != null) summary(recent, Modifier.fillMaxWidth())
                actions()
            }
        }
    }
}

@Composable private fun MediaGrid(media: List<Media>, modifier: Modifier, showImages: Boolean, restoreAnchor: String = "", restoreIndex: Int = -1, routeKey: String = "", onColumns: (Int) -> Unit = {}, onNearEnd: () -> Unit = {}, onFocused: (String, Int) -> Unit = { _, _ -> }, open: (Media, Int) -> Unit) {
    key(routeKey) {
        val grid = rememberLazyGridState()
        val restoreFocus = remember { FocusRequester() }
        val inputMode = LocalInputModeManager.current.inputMode
        val targetIndex = remember(media, restoreAnchor, restoreIndex) {
            val anchorIndex = if (restoreAnchor.isEmpty()) -1 else media.indexOfFirst { it.id == restoreAnchor }
            if (anchorIndex >= 0) anchorIndex else restoreIndex.coerceAtMost(media.lastIndex)
        }
        val targetId = media.getOrNull(targetIndex)?.id
        var pendingRestore by remember(restoreAnchor, restoreIndex) { mutableStateOf(restoreAnchor.isNotBlank() || restoreIndex >= 0) }
        LaunchedEffect(restoreAnchor, restoreIndex, inputMode, media.isEmpty()) {
            if (pendingRestore && targetIndex >= 0) {
                if (grid.layoutInfo.visibleItemsInfo.none { it.key == targetId }) grid.scrollToItem(targetIndex)
                withFrameNanos { }
                if (inputMode == InputMode.Keyboard && restoreFocus.requestFocus()) pendingRestore = false
            }
        }
        val display = LocalTvDisplay.current
        val densePosterWall = display.posterWall && (display.denseTv || display.compactWideLayout)
        val baseCardWidth = if (densePosterWall) DENSE_POSTER_MIN_WIDTH else if (display.posterWall) 156f else 280f
        val cardWidth = televisionCardWidth(baseCardWidth, display.layoutTextScale).dp
        val latestOnColumns by rememberUpdatedState(onColumns)
        LaunchedEffect(grid) {
            snapshotFlow { grid.layoutInfo.maxSpan }.collect { columns ->
                if (columns > 0) latestOnColumns(columns)
            }
        }
        val latestNearEnd by rememberUpdatedState(onNearEnd)
        val nearEnd by remember(media, grid) { derivedStateOf {
            val layout = grid.layoutInfo
            val lastVisible = layout.visibleItemsInfo.lastOrNull()
            media.isNotEmpty() && lastVisible != null && lastVisible.index >= media.size - layout.maxSpan * 2
        } }
        LaunchedEffect(nearEnd, media.size) { if (nearEnd) latestNearEnd() }
        val uniqueMedia = remember(media) { media.distinctBy { it.id } }
        @Composable fun catalogGrid(columns: GridCells, gridModifier: Modifier) {
            LazyVerticalGrid(columns, gridModifier, state = grid,
                contentPadding = if (display.denseTv || display.compactWideLayout) PaddingValues(horizontal = 10.dp, vertical = DENSE_POSTER_GRID_VERTICAL_PADDING.dp) else PaddingValues(12.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(DENSE_POSTER_GRID_GAP.dp)) {
                itemsIndexed(uniqueMedia, key = { _, item -> item.id }) { index, item ->
                    MediaCard(item, showImages,
                        Modifier.fillMaxWidth().onFocusChanged {
                            if (it.isFocused) {
                                onFocused(item.id, index)
                                if (index >= uniqueMedia.size - grid.layoutInfo.maxSpan * 2) latestNearEnd()
                            }
                        }.then(if (item.id == targetId) Modifier.focusRequester(restoreFocus) else Modifier),
                        poster = display.posterWall) { open(item, index) }
                }
            }
        }
        BoxWithConstraints(modifier.fillMaxSize()) {
            val columns = when {
                densePosterWall && maxWidth >= 1020.dp -> TvGridColumns(144.dp, 7)
                display.posterWall -> {
                    val targetMinWidth = when {
                        display.compactHeight -> 132.dp
                        maxWidth < 520.dp -> 124.dp
                        else -> maxOf(cardWidth, 148.dp)
                    }
                    TvGridColumns(targetMinWidth, 7)
                }
                else -> GridCells.Adaptive(cardWidth.coerceAtMost((maxWidth - 24.dp).coerceAtLeast(180.dp)))
            }
            catalogGrid(columns, Modifier.fillMaxSize())
        }
    }
}
@Composable private fun SearchResultRows(state: AppState, showImages: Boolean, modifier: Modifier, open: (Media) -> Unit) {
    val groups = remember(state.items) { (state.items as? GroupedSearchResults)?.bySource ?: state.items.groupBy { it.sourceId } }
    val sections = state.searchStatuses.filter { groups[it.sourceId].orEmpty().isNotEmpty() }
    val originalGroup = groups[state.catalogAnchorSource].orEmpty()
    val target = if (state.catalogAnchorIndex < 0) null else state.items.firstOrNull { it.id == state.catalogAnchor }
        ?: originalGroup.getOrNull(state.catalogAnchorGroupIndex.coerceAtMost(originalGroup.lastIndex))
        ?: state.items.getOrNull(state.catalogAnchorIndex.coerceAtMost(state.items.lastIndex))
    val list = rememberLazyListState()
    val inputMode = LocalInputModeManager.current.inputMode
    var pendingScroll by remember(state.catalogAnchor) { mutableStateOf(state.catalogAnchor.isNotBlank()) }
    LaunchedEffect(state.catalogAnchor, target?.sourceId) {
        val groupIndex = sections.indexOfFirst { it.sourceId == target?.sourceId }
        if (pendingScroll && groupIndex >= 0) {
            if (list.layoutInfo.visibleItemsInfo.none { it.key == "row:${target?.sourceId}" }) list.scrollToItem(groupIndex * 2 + 1)
            pendingScroll = false
        }
    }
    LazyColumn(modifier, state = list, verticalArrangement = Arrangement.spacedBy(10.dp)) {
        sections.forEach { status ->
            val rows = groups.getValue(status.sourceId).distinctBy { it.id }
            item(key = "header:${status.sourceId}") { Text("${status.name} · ${rows.size} 项${if (status.state == "failed") "（部分失败）" else ""}", fontSize = 19.sp, color = Amber) }
            item(key = "row:${status.sourceId}") {
                val row = rememberLazyListState()
                val focus = remember { FocusRequester() }
                var pendingFocus by remember(state.catalogAnchor) { mutableStateOf(target?.sourceId == status.sourceId) }
                LaunchedEffect(state.catalogAnchor, inputMode) {
                    val index = rows.indexOfFirst { it.id == target?.id }
                    if (pendingFocus && index >= 0) {
                        if (row.layoutInfo.visibleItemsInfo.none { it.key == target?.id }) row.scrollToItem(index)
                        withFrameNanos { }
                        if (inputMode == InputMode.Keyboard && focus.requestFocus()) pendingFocus = false
                    }
                }
                LazyRow(modifier = Modifier.focusRestorer(), contentPadding = PaddingValues(16.dp), state = row, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    items(rows, key = { it.id }) { media -> MediaCard(media, showImages,
                        Modifier.widthIn(min = 280.dp, max = 380.dp).then(if (media.id == target?.id) Modifier.focusRequester(focus) else Modifier)) { open(media) } }
                }
            }
        }
    }
}
@Composable internal fun MediaCard(media: Media, showImages: Boolean, modifier: Modifier = Modifier,
    poster: Boolean = false, history: History? = null, librarySlotRatio: Float? = null,
    artworkModifier: Modifier = Modifier, open: () -> Unit) {
    val context = LocalContext.current
    val display = LocalTvDisplay.current
    val windowInfo = LocalWindowInfo.current
    val palette = LocalTvPalette.current
    val densePoster = poster && (display.denseTv || display.compactWideLayout || display.compactHeight)
    val landscape = librarySlotRatio != null && media.domain == "live"
    // 零重组焦点态：不在组合阶段读取 focusedState.value，仅在 graphicsLayer / drawWithContent 绘制阶段消费，
    // 方向键在海报墙间移动时实现 0 次 Composition、0 次 Measure/Layout！
    val focusedState = remember(media.id) { mutableStateOf(false) }
    val progress = history?.let { watchProgress(it.position, it.duration) }
    val interaction = remember { androidx.compose.foundation.interaction.MutableInteractionSource() }
    val target = modifier
        .graphicsLayer {
            val active = focusedState.value && windowInfo.isWindowFocused
            val scale = if (active && !display.staticMotion) TvButtonFocusScale else 1f
            scaleX = scale
            scaleY = scale
        }
        .onFocusChanged { focusedState.value = it.isFocused }
        .semantics(mergeDescendants = true) { contentDescription = media.title + (history?.let { " · ${it.episode} · ${timeLabel(it.position)}" } ?: "") }
        .background(palette.surface, TvCardShape)
        .drawWithContent {
            val active = focusedState.value && windowInfo.isWindowFocused
            val radius = 12.dp.toPx()
            if (active) {
                drawRoundRect(color = palette.focusedSurface, cornerRadius = CornerRadius(radius, radius))
            }
            drawContent()
            drawRoundRect(
                color = if (active) palette.focus else palette.subtleOutline,
                cornerRadius = CornerRadius(radius, radius),
                style = Stroke(width = (if (active) 3.dp else 1.dp).toPx()),
            )
        }
        .clickable(interactionSource = interaction, indication = null, role = Role.Button, onClick = open)
    @Composable fun artwork(modifier: Modifier) {
        Box(modifier.then(artworkModifier).background(Raised, TvNavShape).clip(TvNavShape), contentAlignment = Alignment.Center) {
            ActionIcon(if (media.domain == "music") ActionGlyph.MUSIC else if (media.domain == "live") ActionGlyph.LIVE else ActionGlyph.FILM, Muted)
            if (showImages && media.poster.isNotBlank()) {
                val width = if (display.lowPower) 128 else if (poster && !landscape) 192 else 384
                val height = when { landscape -> width * 9 / 16; media.domain == "music" -> width; else -> width * 3 / 2 }
                val request = remember(context, media.poster, width, height) {
                    buildPosterImageRequest(context, media.poster, width, height)
                }
                AsyncImage(request, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
            }
        }
    }
    @Composable fun information() {
        TvLabel(media.title, color = Ink, fontSize = (if (densePoster) 15 else 18).sp,
            lineHeight = if (densePoster) 18.sp else androidx.compose.ui.unit.TextUnit.Unspecified, maxLines = 2,
            overflow = TextOverflow.Ellipsis)
        val subtitle = history?.let { "${it.episode} · ${timeLabel(it.position)}" } ?: listOf(media.vodYear, media.remark).filter { it.isNotBlank() }.joinToString(" · ")
        if (densePoster && history != null) Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            TvLabel(history.episode, color = Muted, fontSize = 13.sp, lineHeight = 16.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Spacer(Modifier.weight(1f))
            TvLabel(timeLabel(history.position), color = Muted, fontSize = 13.sp, lineHeight = 16.sp, maxLines = 1)
        } else if (subtitle.isNotBlank()) TvLabel(subtitle, color = Muted, fontSize = (if (densePoster) 13 else 15).sp, lineHeight = if (densePoster) 16.sp else androidx.compose.ui.unit.TextUnit.Unspecified, maxLines = 1, overflow = TextOverflow.Ellipsis)
        if (progress != null) Box(Modifier.fillMaxWidth().height(3.dp).background(Back)) {
            if (progress > 0f) Box(Modifier.fillMaxWidth(progress).fillMaxHeight().background(Amber))
        }
    }
    if (poster) Column(target.padding(horizontal = (if (densePoster) 6 else 8).dp, vertical = (if (densePoster) 1 else 8).dp), verticalArrangement = Arrangement.spacedBy((if (densePoster) 2 else 8).dp)) {
        val artRatio = if (landscape) 16f / 9f else if (media.domain == "music") 1f else 2f / 3f
        val portraitWidth = Modifier.align(Alignment.CenterHorizontally)
            .then(if (display.largeText) Modifier.widthIn(max = 192.dp) else Modifier)
            .fillMaxWidth(if (densePoster) .93f else 1f)
        if (librarySlotRatio != null && artRatio != librarySlotRatio) {
            // Reserve the same artwork line in a mixed shelf without cropping a cover or a channel preview.
            Box(portraitWidth.aspectRatio(librarySlotRatio), contentAlignment = Alignment.Center) {
                artwork(Modifier.fillMaxWidth().aspectRatio(artRatio))
            }
        } else {
            val width = if (librarySlotRatio == null && media.domain == "music") Modifier.fillMaxWidth() else portraitWidth
            artwork(width.aspectRatio(artRatio))
        }
        information()
    } else Row(target.heightIn(min = 104.dp).padding(10.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        artwork(if (media.domain == "music") Modifier.size(76.dp) else Modifier.size(58.dp, 84.dp))
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) { information() }
    }
}

@Composable fun TextDialog(title: String, hint: String, close: () -> Unit, confirm: (String) -> Unit, initial: String = "", action: String = "读取配置", error: String = "",
                          keyboardType: androidx.compose.ui.text.input.KeyboardType = androidx.compose.ui.text.input.KeyboardType.Text) {
    var value by remember { mutableStateOf(initial) }
    val focus = remember { FocusRequester() }
    val readFocus = remember { FocusRequester() }
    val errorFocus = remember { FocusRequester() }
    val scroll = rememberScrollState(); val scope = rememberCoroutineScope()
    var errorFocused by remember { mutableStateOf(false) }
    TvDialog(close) { Column(Modifier.widthIn(max = 660.dp).heightIn(max = 620.dp).background(Raised, RoundedCornerShape(16.dp)).padding(24.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
        Text(title, color = Ink, fontSize = 26.sp)
        Column(Modifier.weight(1f, fill = false).verticalScroll(scroll), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        if (error.isNotBlank()) Text(error, color = Amber, modifier = Modifier.focusRequester(errorFocus).onFocusChanged { errorFocused = it.isFocused }
            .dialogReadingFocus(errorFocused)
            .semantics { contentDescription = "输入错误说明" }.onPreviewKeyEvent { event ->
                if (event.type != KeyEventType.KeyDown) false else when (event.key) {
                    Key.DirectionUp -> { scope.launch { scroll.scrollTo((scroll.value - scroll.viewportSize * 0.7f).toInt().coerceAtLeast(0)) }; true }
                    Key.DirectionDown -> { scope.launch { scroll.scrollTo((scroll.value + scroll.viewportSize * 0.7f).toInt().coerceAtMost(scroll.maxValue)) }; true }
                    Key.DirectionRight -> { focus.requestFocus(); true }
                    else -> false
                }
            }.focusable())
        InputField(value, { value = it }, hint, Modifier.fillMaxWidth().focusRequester(focus), keyboardType = keyboardType,
            imeAction = androidx.compose.ui.text.input.ImeAction.Done, onDone = { readFocus.requestFocus() })
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) { TvAction(action, Modifier.focusRequester(readFocus)) { confirm(value) }; TvAction("取消", onClick = close) }
    } }
    LaunchedEffect(Unit) { focus.requestFocus() }
}



