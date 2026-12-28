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
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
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
import androidx.compose.ui.zIndex
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.asImageBitmap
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
    blockFocus: Boolean = false,
    onToggleExpand: (() -> Unit)? = null,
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
    val palette = LocalTvPalette.current
    val lowPower = LocalTvDisplay.current.lowPower
    val railWidth = when {
        expanded -> (if (denseTv) 184f else (196f * layoutTextScale / 100).coerceAtMost(236f)).dp
        else -> 72.dp
    }
    val railBrush = when {
        lowPower && expanded -> androidx.compose.ui.graphics.SolidColor(palette.raised)
        lowPower -> androidx.compose.ui.graphics.SolidColor(palette.surface)
        expanded -> palette.railExpandedBrush
        else -> palette.railCollapsedBrush
    }
    val primaryDestinations = remember { destinations.filterNot { it == "设置" } }
    Row(Modifier.fillMaxHeight().zIndex(if (expanded) 10f else 2f)) {
    Column(
        Modifier.width(railWidth).fillMaxHeight()
            .clip(TvPanelShape)
            .background(brush = railBrush)
            .drawWithContent {
                drawContent()
                val strokePx = (if (expanded) 1.2.dp else 1.dp).toPx()
                val inset = strokePx / 2f
                val radiusPx = 14.dp.toPx()
                drawRoundRect(
                    brush = when {
                        lowPower -> palette.subtleOutlineSolidBrush
                        expanded -> palette.railExpandedRimBrush
                        else -> palette.subtleRimBrush
                    },
                    topLeft = Offset(inset, inset),
                    size = Size(size.width - strokePx, size.height - strokePx),
                    cornerRadius = CornerRadius(radiusPx, radiusPx),
                    style = Stroke(width = strokePx),
                )
            }
            .padding(horizontal = if (expanded) 10.dp else 6.dp, vertical = 12.dp)
            .onFocusChanged { if (!blockFocus) onFocus(it.hasFocus) }.focusProperties {
                onEnter = {
                    if (blockFocus) cancelFocusChange()
                    else if (requestedFocusDirection == FocusDirection.Left) navigationFocus.getValue(selectedPage).requestFocus()
                }
            }.focusGroup(),
        verticalArrangement = Arrangement.spacedBy((if (denseTv) 6 else 10).dp),
        horizontalAlignment = if (expanded) Alignment.Start else Alignment.CenterHorizontally,
    ) {
        val headerInteraction = remember { androidx.compose.foundation.interaction.MutableInteractionSource() }
        val headerModifier = if (onToggleExpand != null) {
            Modifier.fillMaxWidth().clip(TvNavShape)
                .focusProperties { canFocus = false }
                .clickable(interactionSource = headerInteraction, indication = null, role = Role.Button, onClick = onToggleExpand)
        } else Modifier.fillMaxWidth()
        if (expanded) {
            Row(
                headerModifier.padding(horizontal = 6.dp, vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    TvLabel("Freedesk-TV", color = Amber, fontSize = 16.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    TvLabel("V${appVersion()}", color = Muted, fontSize = 12.sp, maxLines = 1)
                }
                if (onToggleExpand != null) {
                    TvLabel("‹", color = Muted, fontSize = 18.sp, maxLines = 1)
                }
            }
        } else {
            Column(headerModifier.padding(vertical = 2.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(1.dp)) {
                TvLabel("FD", color = Amber, fontSize = 15.sp, maxLines = 1)
                TvLabel(if (onToggleExpand != null) "›" else appVersion().substringAfterLast('.'), color = Muted, fontSize = 11.sp, maxLines = 1)
            }
        }
        @Composable fun navButton(name: String) {
            TvAction(name, Modifier.fillMaxWidth().focusRequester(navigationFocus.getValue(name))
                .then(if (selectedPage == name) Modifier.bringIntoViewRequester(selectedItem) else Modifier)
                .focusProperties {
                    canFocus = !blockFocus
                    left = FocusRequester.Cancel
                }
                .onPreviewKeyEvent { event ->
                    if (event.type == KeyEventType.KeyDown && event.key == Key.DirectionRight) {
                        runCatching { contentFocus.requestFocus(FocusDirection.Right) }.getOrDefault(false)
                    } else false
                }, selected = selectedPage == name, compact = !expanded, navigationItem = true) { onSelect(name) }
        }
        Column(Modifier.weight(1f).verticalScroll(scroll), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            primaryDestinations.forEach { name -> navButton(name) }
        }
        Box(Modifier.fillMaxWidth().height(1.dp).background(palette.subtleOutline.copy(alpha = 0.7f)))
        navButton("设置")
    }
    if (expanded && !lowPower) {
        Box(
            Modifier.width(20.dp).fillMaxHeight()
                .padding(vertical = 8.dp)
                .background(palette.railExpandedShadowBrush)
        )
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
        TvGlassDialogSurface(Modifier.widthIn(max = 760.dp).heightIn(max = 620.dp)) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("撤销最近一次迁移", color = Ink, fontSize = 25.sp, fontWeight = FontWeight.SemiBold)
            Text("迁移于 ${java.time.Instant.ofEpochMilli(preview.createdAt).atZone(java.time.ZoneId.systemDefault()).format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm"))}", color = Muted, fontSize = 15.sp)
            Text("可撤销 ${preview.restorable} 条记录 · ${preview.counts.entries.joinToString(" · ") { "${it.key} ${it.value}" }}", fontSize = 17.sp)
            Text("仅撤销这次迁移的改动，保留后来新增的其他资料。恢复的动态来源会停用，执行与网页解析批准不会恢复。", color = Muted, fontSize = 15.sp)
            if (preview.conflicts > 0) {
                Text("${preview.conflicts} 条记录已有后续修改；歌单替换发生冲突时整组保留。", color = Amber, fontSize = 17.sp)
                if (!busy && preview.restorable > 0) TvAction("保留后续修改，仅撤销其余记录",
                    Modifier.focusProperties { down = if (keepConflicts) confirm else cancel }, selected = keepConflicts) { keepConflicts = true }
            }
            if (error.isNotBlank()) Text(error, color = ErrorText, fontSize = 16.sp)
            if (busy) Text("正在撤销，请稍候…", color = Amber, fontSize = 17.sp)
            else Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                if (preview.restorable > 0 && (preview.conflicts == 0 || keepConflicts)) TvAction("确认撤销", Modifier.focusRequester(confirm), primary = true) { onConfirm(keepConflicts) }
                TvAction("取消", Modifier.focusRequester(cancel), onClick = onDismiss)
            }
        }
        }
    }
    LaunchedEffect(preview.token, busy) { if (!busy) cancel.requestFocus() }
}

@Composable
fun TvAction(text: String, modifier: Modifier = Modifier, selected: Boolean? = null, supportingText: String = "", enabled: Boolean = true, glyph: ActionGlyph? = null, compact: Boolean = false, uiScale: Float = 1f, primary: Boolean = false, showIcon: Boolean? = null, categoryChip: Boolean = false,
    contentAlignment: Alignment = Alignment.Center, focusBorder: Color = FocusOutline, leadingText: String = "",
    endLabel: String? = null, listRow: Boolean = false, progress: Float? = null, navigationItem: Boolean = false,
    horizontalPadding: Dp? = null, tabStyle: Boolean = false, onClick: () -> Unit) {
    val resolvedGlyph = glyph ?: remember(text) { actionGlyph(text) }
    val showGlyph = showIcon ?: (resolvedGlyph != ActionGlyph.OPEN && !tabStyle)
    var focused by remember { mutableStateOf(false) }
    val showFocus = focused && LocalWindowInfo.current.isWindowFocused
    val interaction = remember { androidx.compose.foundation.interaction.MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val display = LocalTvDisplay.current
    val largeText = display.largeText
    val denseTv = display.denseTv
    val lowPower = display.lowPower
    val palette = LocalTvPalette.current
    val isSelected = enabled && selected == true
    val isPrimary = enabled && primary
    // Android TV 四态拟态玻璃彻底解耦（全系 1 深 + 5 浅主题 WCAG 2.1 验算通过）：
    // 1. 唯一遥控焦点：全饱和液态主题渐变实底 + onAccent 深墨/纯白字 + 2.5dp 暖金/主题高光内描边 + 零延迟缩放；
    // 2. 主按钮（未聚焦）：克制液态琥珀金渐变实底（88-90%）+ onAccent 高对比字 + 1dp 柔和折射边（无粗环无缩放）；
    // 3. 已选定态（未聚焦）：半透明调和玻璃底 + 左侧 3.5dp 竖条（导航/列表）或底部指示线（轻盈 Tab）；
    // 4. 普通按钮/胶囊：烟熏半透明玻璃渐变底 + 1.2dp 左上→右下光学折射细边（低配自动回退实底）。
    val foreground = when {
        !enabled -> palette.secondary.copy(alpha = 0.45f)
        showFocus -> palette.onAccent
        isPrimary -> palette.primaryIdleText
        tabStyle && isSelected -> palette.accent
        tabStyle -> palette.secondary
        else -> palette.text
    }
    val subForeground = when {
        !enabled -> palette.secondary.copy(alpha = 0.40f)
        showFocus -> palette.onAccent.copy(alpha = 0.82f)
        isPrimary -> palette.primaryIdleText.copy(alpha = 0.80f)
        else -> palette.secondary
    }
    val backgroundBrush: androidx.compose.ui.graphics.Brush = when {
        !enabled -> palette.disabledSurfaceBrush
        showFocus && pressed -> palette.focusedPressedBrush
        showFocus -> palette.accentBrush
        pressed -> if (lowPower) palette.focusedSolidBrush else palette.focusedCardBrush
        isPrimary -> palette.primaryIdleBrush
        tabStyle && isSelected -> palette.tabSelectedBgBrush
        tabStyle -> palette.transparentBrush
        isSelected -> palette.selectedCardBrush
        navigationItem -> palette.transparentBrush
        lowPower -> palette.surfaceSolidBrush
        else -> palette.surfaceCardBrush
    }
    val borderWidth = when {
        showFocus -> 2.5.dp
        isPrimary -> 1.dp
        else -> 1.2.dp
    }
    // 必须在条件分支外无条件 remember，严禁将 remember 写入 when/if 内嵌分支，避免触发 Compose 槽表组不对称卸载 Box 导致失焦闪烁。
    val customFocusBorderBrush = remember(focusBorder) { androidx.compose.ui.graphics.SolidColor(focusBorder) }
    val borderBrush: androidx.compose.ui.graphics.Brush? = when {
        showFocus -> if (focusBorder == palette.focus) palette.focusRimBrush else customFocusBorderBrush
        !enabled || navigationItem -> null
        tabStyle -> if (isSelected) palette.tabSelectedBorderBrush else null
        isPrimary -> palette.primaryRimBrush
        isSelected -> palette.selectedBorderBrush
        lowPower -> palette.subtleOutlineSolidBrush
        else -> palette.subtleRimBrush
    }
    val cornerDp = when {
        navigationItem -> 10.dp
        tabStyle -> 10.dp
        categoryChip -> 20.dp
        else -> 12.dp
    }
    val shape = when {
        navigationItem || tabStyle -> TvNavShape
        categoryChip -> TvChipShape
        else -> TvButtonShape
    }
    Box(modifier.then(if (listRow || navigationItem) Modifier else Modifier.tvFocusMotion(showFocus, pressed)).onFocusChanged { focused = it.isFocused }
        .semantics(mergeDescendants = true) {
            selected?.let { this.selected = it }
            if (leadingText.isNotBlank()) contentDescription = "$text · $leadingText"
            else if (compact || denseTv) contentDescription = text
        }
        .clip(shape)
        .background(brush = backgroundBrush)
        .drawWithContent {
            drawContent()
            if (tabStyle && isSelected && !showFocus) {
                val indicatorH = 2.5.dp.toPx()
                val padX = 12.dp.toPx().coerceAtMost(size.width * 0.2f)
                drawRoundRect(
                    brush = palette.accentBrush,
                    topLeft = Offset(padX, size.height - indicatorH),
                    size = Size((size.width - padX * 2f).coerceAtLeast(8f), indicatorH),
                    cornerRadius = CornerRadius(indicatorH, indicatorH),
                )
            }
            if (borderBrush != null) {
                val strokePx = borderWidth.toPx()
                val inset = strokePx / 2f
                val radiusPx = cornerDp.toPx().coerceAtLeast(0f)
                drawRoundRect(
                    brush = borderBrush,
                    topLeft = Offset(inset, inset),
                    size = Size(size.width - strokePx, size.height - strokePx),
                    cornerRadius = CornerRadius(radiusPx, radiusPx),
                    style = Stroke(width = strokePx),
                )
            }
        }
        .clickable(interactionSource = interaction, indication = null, enabled = enabled, role = Role.Button, onClick = onClick)
        .defaultMinSize(
            minWidth = ((if (compact) 46f else if (tabStyle) 52f else if (categoryChip) 56f else 68f) * uiScale).dp,
            minHeight = (if (primary) 46 else if (tabStyle || categoryChip) 36 else if (denseTv) 42 else 48).dp,
        )
        .padding(
            horizontal = horizontalPadding ?: ((if (compact) 10f else if (tabStyle) 12f else if (denseTv) 12f else 14f) * uiScale).dp,
            vertical = ((if (tabStyle || categoryChip) 6 else if (denseTv) 7 else 10) * uiScale).dp,
        ),
        contentAlignment = if (navigationItem && !compact) Alignment.CenterStart else contentAlignment) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy((8 * uiScale).dp)) {
            if (isSelected && !showFocus && !tabStyle) {
                if (navigationItem || listRow) {
                    Box(Modifier.width(3.5.dp).height(18.dp).background(Amber, TvChipShape))
                } else if (!compact && !categoryChip) {
                    Box(Modifier.width(3.dp).height(14.dp).background(Amber, TvChipShape))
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
                if (supportingText.isNotEmpty()) TvLabel(supportingText, color = subForeground, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (progress != null) Box(Modifier.fillMaxWidth().height(3.dp).background(ControlOutline.copy(alpha = 0.55f))) {
                    Box(Modifier.fillMaxWidth(progress).fillMaxHeight().background(if (showFocus) palette.onAccent else if (isPrimary) palette.primaryIdleText else Amber))
                }
            }
            if (!endLabel.isNullOrEmpty()) TvLabel(endLabel, color = if (showFocus) palette.onAccent else if (isPrimary) palette.primaryIdleText else Amber, fontSize = 14.sp, maxLines = 1)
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
    var cloudDriveOpen by rememberSaveable { mutableStateOf(false) }
    val appPrefRevision by PlaybackPreferences.revision.collectAsState()
    val dlnaEnabled = remember(playbackPreferences, appPrefRevision) { playbackPreferences[PlaybackPreferences.dlnaReceiverEnabled] }
    val remoteAutoStart = remember(playbackPreferences, appPrefRevision) { playbackPreferences[PlaybackPreferences.remoteAssistantAutoStart] }
    // 按需懒加载 DLNA 与局域网远程助手实例：未开启时冷启动 0 构造、0 后台协程。
    val dlnaReceiver = remember(dlnaEnabled) {
        if (dlnaEnabled) DlnaReceiver(deviceName = "Freedesk-TV (${android.os.Build.MODEL.take(20)})") else null
    }
    var remoteServer by remember { mutableStateOf<PairingServer?>(null) }
    fun obtainRemoteServer(): PairingServer = remoteServer ?: PairingServer().also { remoteServer = it }
    var remoteRunning by remember { mutableStateOf(false) }
    var remoteAddress by remember { mutableStateOf("") }
    var remotePort by remember { mutableIntStateOf(0) }
    var remoteError by remember { mutableStateOf("") }
    var remoteLastClient by remember { mutableStateOf("") }
    var remoteRequests by remember { mutableStateOf<List<PairingRequest>>(emptyList()) }
    var detailCloseSeq by remember { mutableIntStateOf(0) }
    var restoringFromDetail by remember { mutableStateOf(false) }
    var searchSelectedSourceId by rememberSaveable { mutableStateOf("") }
    LaunchedEffect(restoringFromDetail) {
        if (restoringFromDetail) {
            kotlinx.coroutines.delay(360L)
            restoringFromDetail = false
        }
    }
    fun closeDetailPreserveFocus() {
        restoringFromDetail = true
        navigationFocused = false
        detailCloseSeq++
        model.closeDetail()
    }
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
    var season by remember { mutableStateOf(TvThemeId.fromId(displayPreferences.getString("season", null))) }
    var autoDayNight by remember { mutableStateOf(displayPreferences.getBoolean("autoDayNight", false)) }
    var rawPreviewTheme by remember { mutableStateOf<TvThemeId?>(null) }
    var previewTheme by remember { mutableStateOf<TvThemeId?>(null) }
    var seasonReady by remember { mutableStateOf(false) }
    val seasonWrites = remember { Mutex() }
    LaunchedEffect(rawPreviewTheme) {
        if (rawPreviewTheme == null) {
            previewTheme = null
        } else {
            // 220ms 防抖：方向键快速划过主题色卡时不触发全应用 staticCompositionLocalOf 整树强制重组
            kotlinx.coroutines.delay(220L)
            previewTheme = rawPreviewTheme
        }
    }
    LaunchedEffect(state.page) { if (state.page != "设置") { rawPreviewTheme = null; previewTheme = null } }
    LaunchedEffect(context) {
        seasonWrites.withLock {
            val saved = withContext(Dispatchers.IO) { DisplaySettingsStore.read(context) }
            season = saved.season
            autoDayNight = saved.autoDayNight
            seasonReady = true
        }
    }
    val display = TvDisplaySettings(textScale, safeInset, reduceMotion, lowPower, compactLayout, posterWall, season = season, autoDayNight = autoDayNight)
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
    TvDisplayTheme(display, previewTheme = previewTheme) {
        val layout = LocalTvDisplay.current
        val denseTv = layout.denseTv
        val focusManager = LocalFocusManager.current
        val currentInputMode = LocalInputModeManager.current.inputMode
        val touchNavigation = shouldAutoCollapseRailOnSelect(layout.television, currentInputMode == InputMode.Touch)
        var railTouchExpanded by remember { mutableStateOf(false) }
        // 折叠浮层侧栏：仅在「大屏 + 用户主动开启大字号」下常驻展开；手机/平板/窄分屏默认收起，避免挤占内容区。
        val expandRailPersistently = layout.userLargeText && layout.layoutWidth >= 720f
        // 平板/手机等非电视设备仅在用户主动点开或常驻大字号时展开侧栏，彻底杜绝输入框回车/弹窗关闭导致的焦点漂移误弹。
        val railExpanded = if (layout.television) {
            navigationFocused || railTouchExpanded || expandRailPersistently
        } else {
            railTouchExpanded || expandRailPersistently
        }
        val inputModeManager = LocalInputModeManager.current
        fun dismissFloatingRail() {
            railTouchExpanded = false
            navigationFocused = false
            if (!layout.television) inputModeManager.requestInputMode(InputMode.Touch)
            focusManager.clearFocus(force = true)
        }
        BackHandler(
            enabled = !fullPlayer && if (touchNavigation) {
                state.detail != null || (railExpanded && !expandRailPersistently) || state.page != "首页"
            } else {
                !navigationFocused || state.page != "首页" || state.detail != null
            },
        ) {
            if (touchNavigation) {
                when (touchRootBackAction(state.detail != null, railExpanded && !expandRailPersistently, state.page == "首页")) {
                    TouchRootBackAction.CLOSE_DETAIL -> closeDetailPreserveFocus()
                    TouchRootBackAction.COLLAPSE_RAIL -> dismissFloatingRail()
                    TouchRootBackAction.GO_HOME -> {
                        dismissFloatingRail()
                        model.page("首页")
                    }
                    TouchRootBackAction.SYSTEM -> Unit
                }
                return@BackHandler
            }
            if (!navigationFocused && state.detail == null && state.page == "首页" && homeList.firstVisibleItemIndex > 0) {
                scope.launch { homeList.scrollToItem(0); runCatching { firstAction.requestFocus() } }
                return@BackHandler
            }
            when (rootBackAction(state.detail != null, navigationFocused, state.page == "首页")) {
                RootBackAction.CLOSE_DETAIL -> closeDetailPreserveFocus()
                RootBackAction.FOCUS_NAVIGATION -> navigationFocus.getValue(state.page).requestFocus()
                RootBackAction.GO_HOME -> { returnNavigation = true; model.page("首页") }
                RootBackAction.SYSTEM -> Unit
            }
        }
        fun play(media: Media, episode: Episode, line: String = "") {
            returnToNowPlaying = false
            clearPlaybackSessionError()
            model.message("")
            if (controller == null) { model.message("播放服务尚未就绪"); return }
            // 换集/换线前先停掉旧流：低内存盒子上「边播边解析」会让 :sources 的解析挤不进
            // 30 秒死线，服务自杀后整个换线失败。暂停旧流即为「停当前解析」腾出算力。
            if (controller.isPlaying) controller.pause()
            if (media.domain == "music") (musicFormatIssue(episode.url) ?: musicFormatIssue(episode.name))?.let { model.message(it); return }
            val valid = if (media.domain == "music") isMusicPlaybackUrl(episode.url) else
                episode.url.startsWith("content:") ||
                    episode.url.startsWith("smb://", ignoreCase = true) ||
                    episode.url.startsWith("rtmp://", ignoreCase = true) ||
                    episode.url.startsWith("rtmps://", ignoreCase = true) ||
                    episode.url.startsWith("rtsp://", ignoreCase = true) ||
                    episode.url.startsWith("rtsps://", ignoreCase = true) ||
                    episode.url.startsWith("rtp://", ignoreCase = true) ||
                    episode.url.startsWith("udp://", ignoreCase = true) ||
                    runCatching { CatalogParser.httpUrl(episode.url) }.isSuccess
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
        val mainUiHandler = remember { Handler(Looper.getMainLooper()) }
        var lastRemoteKeyUptime by remember { mutableLongStateOf(0L) }
        fun dispatchVirtualRemoteKey(key: String) {
            val audioMgr = context.getSystemService(android.content.Context.AUDIO_SERVICE) as? android.media.AudioManager
            when (key) {
                "HOME" -> {
                    fullPlayer = false
                    if (state.detail != null) closeDetailPreserveFocus()
                    model.page("首页")
                }
                "VOL_UP" -> audioMgr?.adjustStreamVolume(android.media.AudioManager.STREAM_MUSIC, android.media.AudioManager.ADJUST_RAISE, android.media.AudioManager.FLAG_SHOW_UI)
                "VOL_DOWN" -> audioMgr?.adjustStreamVolume(android.media.AudioManager.STREAM_MUSIC, android.media.AudioManager.ADJUST_LOWER, android.media.AudioManager.FLAG_SHOW_UI)
                "PLAY_PAUSE" -> controller?.let { c -> if (c.isPlaying) c.pause() else c.play() }
                "SEEK_BACK" -> controller?.let { c -> if (c.isCurrentMediaItemSeekable) c.seekTo((c.currentPosition - 10_000L).coerceAtLeast(0L)) }
                "SEEK_FWD" -> controller?.let { c -> if (c.isCurrentMediaItemSeekable) c.seekTo((c.currentPosition + 10_000L).coerceAtMost(c.duration.coerceAtLeast(0L))) }
                else -> {
                    val keyCode = when (key) {
                        "UP" -> android.view.KeyEvent.KEYCODE_DPAD_UP
                        "DOWN" -> android.view.KeyEvent.KEYCODE_DPAD_DOWN
                        "LEFT" -> android.view.KeyEvent.KEYCODE_DPAD_LEFT
                        "RIGHT" -> android.view.KeyEvent.KEYCODE_DPAD_RIGHT
                        "OK" -> android.view.KeyEvent.KEYCODE_DPAD_CENTER
                        "BACK" -> android.view.KeyEvent.KEYCODE_BACK
                        "MENU" -> android.view.KeyEvent.KEYCODE_MENU
                        else -> 0
                    }
                    if (keyCode != 0) {
                        val activity = context as? android.app.Activity
                        val rawNow = android.os.SystemClock.uptimeMillis()
                        val now = if (rawNow <= lastRemoteKeyUptime) lastRemoteKeyUptime + 1L else rawNow
                        lastRemoteKeyUptime = now
                        activity?.dispatchKeyEvent(android.view.KeyEvent(now, now, android.view.KeyEvent.ACTION_DOWN, keyCode, 0))
                        activity?.dispatchKeyEvent(android.view.KeyEvent(now, now, android.view.KeyEvent.ACTION_UP, keyCode, 0))
                    }
                }
            }
        }
        DisposableEffect(dlnaEnabled, dlnaReceiver, controller) {
            val receiver = dlnaReceiver
            if (!dlnaEnabled || receiver == null) {
                onDispose {}
            } else {
                receiver.onPlayUri = { uri, title ->
                    mainUiHandler.post {
                        val (media, ep) = buildCloudVodMedia("dlna", "DLNA 投屏", title, uri)
                        play(media, ep, "DLNA 投屏")
                    }
                }
                receiver.onControl = { action, arg ->
                    mainUiHandler.post {
                        val audioMgr = context.getSystemService(android.content.Context.AUDIO_SERVICE) as? android.media.AudioManager
                        when (action) {
                            "PLAY" -> controller?.play()
                            "PAUSE" -> controller?.pause()
                            "STOP" -> { controller?.stop(); fullPlayer = false }
                            "SEEK" -> controller?.seekTo(arg.coerceAtLeast(0L))
                            "VOLUME" -> if (audioMgr != null) {
                                val max = audioMgr.getStreamMaxVolume(android.media.AudioManager.STREAM_MUSIC).coerceAtLeast(1)
                                audioMgr.setStreamVolume(android.media.AudioManager.STREAM_MUSIC, ((arg * max) / 100L).toInt().coerceIn(0, max), android.media.AudioManager.FLAG_SHOW_UI)
                            }
                            "MUTE" -> if (audioMgr != null) {
                                audioMgr.adjustStreamVolume(
                                    android.media.AudioManager.STREAM_MUSIC,
                                    if (arg == 1L) android.media.AudioManager.ADJUST_MUTE else android.media.AudioManager.ADJUST_UNMUTE,
                                    0,
                                )
                            }
                        }
                    }
                }
                receiver.stateProvider = {
                    val audioMgr = context.getSystemService(android.content.Context.AUDIO_SERVICE) as? android.media.AudioManager
                    val maxVol = audioMgr?.getStreamMaxVolume(android.media.AudioManager.STREAM_MUSIC)?.coerceAtLeast(1) ?: 100
                    val curVol = audioMgr?.getStreamVolume(android.media.AudioManager.STREAM_MUSIC) ?: (maxVol / 2)
                    val c = controller
                    val st = when {
                        c == null || c.playbackState == androidx.media3.common.Player.STATE_IDLE || c.playbackState == androidx.media3.common.Player.STATE_ENDED -> "STOPPED"
                        c.playbackState == androidx.media3.common.Player.STATE_BUFFERING -> "TRANSITIONING"
                        c.isPlaying -> "PLAYING"
                        else -> "PAUSED_PLAYBACK"
                    }
                    DlnaTransportSnapshot(
                        state = st,
                        currentUri = c?.currentMediaItem?.localConfiguration?.uri?.toString().orEmpty(),
                        durationMs = c?.duration?.coerceAtLeast(0L) ?: 0L,
                        positionMs = c?.currentPosition?.coerceAtLeast(0L) ?: 0L,
                        volumePercent = (curVol * 100 / maxVol).coerceIn(0, 100),
                        muted = curVol == 0,
                    )
                }
                scope.launch(Dispatchers.IO) { runCatching { receiver.start() } }
                onDispose {
                    receiver.onPlayUri = null
                    receiver.onControl = null
                    receiver.stateProvider = null
                    scope.launch(Dispatchers.IO) { runCatching { receiver.stop() } }
                }
            }
        }
        fun startRemoteAssistant() {
            val srv = obtainRemoteServer()
            scope.launch(Dispatchers.IO) {
                try {
                    val port = srv.start(ttlMs = 0L)
                    val ip = srv.lanAddress()
                    withContext(Dispatchers.Main) {
                        remotePort = port
                        remoteAddress = ip
                        remoteRunning = srv.isRunning()
                        remoteError = ""
                        remoteRequests = srv.pending.toList()
                    }
                } catch (e: Exception) {
                    withContext(Dispatchers.Main) {
                        remoteRunning = false
                        remoteError = e.message ?: "无法启动局域网远程助手"
                    }
                }
            }
        }
        fun stopRemoteAssistant() {
            val srv = remoteServer
            scope.launch(Dispatchers.IO) {
                runCatching { srv?.stop() }
                withContext(Dispatchers.Main) {
                    remoteRunning = false
                    remotePort = 0
                    remoteLastClient = ""
                    remoteRequests = emptyList()
                }
            }
        }
        DisposableEffect(remoteServer, controller) {
            val srv = remoteServer
            if (srv == null) {
                onDispose {}
            } else {
                srv.onPending = {
                    val snap = srv.pending.toList()
                    mainUiHandler.post {
                        remoteRequests = snap
                        if (snap.isNotEmpty() && !pairingOpen) {
                            pairingOpen = true
                            val hasAuth = snap.any { it.kind == PairingPayloadKind.REMOTE_AUTH }
                            val hasConfig = snap.any { it.kind != PairingPayloadKind.REMOTE_AUTH }
                            model.message(when {
                                hasAuth && hasConfig -> "有新的遥控授权与配置推送待确认"
                                hasAuth -> "有设备请求遥控授权，请在电视上确认"
                                else -> "收到手机推送的配置，请确认导入"
                            })
                        }
                    }
                }
                srv.onRemotePlay = { url, title ->
                    mainUiHandler.post {
                        pairingOpen = false
                        val (media, ep) = buildCloudVodMedia("remote_push", "手机推流", title, url)
                        play(media, ep, "手机推流")
                    }
                }
                srv.onRemoteSearch = { q ->
                    mainUiHandler.post {
                        pairingOpen = false
                        fullPlayer = false
                        navigationFocused = false
                        model.searchMediaAcrossSources(q)
                    }
                }
                srv.onRemoteKey = { key ->
                    mainUiHandler.post { dispatchVirtualRemoteKey(key) }
                }
                srv.onClientActivity = { ip ->
                    mainUiHandler.post { remoteLastClient = ip }
                }
                srv.statusProvider = {
                    val title = controller?.currentMediaItem?.mediaMetadata?.title?.toString().orEmpty()
                    val playing = controller?.isPlaying == true
                    title to playing
                }
                onDispose {
                    srv.onPending = null
                    srv.onRemotePlay = null
                    srv.onRemoteSearch = null
                    srv.onRemoteKey = null
                    srv.onClientActivity = null
                    srv.statusProvider = null
                }
            }
        }
        DisposableEffect(remoteServer) {
            val srv = remoteServer
            onDispose {
                runCatching { srv?.stop() }
            }
        }
        LaunchedEffect(remoteAutoStart, pairingOpen) {
            if (!remoteAutoStart && !pairingOpen) return@LaunchedEffect
            val srv = obtainRemoteServer()
            if (!srv.isRunning()) {
                startRemoteAssistant()
            } else if (pairingOpen) {
                remoteRunning = true
                remotePort = srv.localPort
                if (remoteAddress.isBlank()) remoteAddress = withContext(Dispatchers.IO) { srv.lanAddress() }
                remoteRequests = srv.pending.toList()
            }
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
                        if (result.resultCode != androidx.media3.session.SessionResult.RESULT_SUCCESS) {
                            model.message(result.extras.getString("message") ?: "加入队列失败")
                        }
                    } catch (e: Exception) { model.message(e.message?.take(150) ?: "加入队列失败") }
                    finally { addingMusic = false }
                }
            }
        }
        @OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
        CompositionLocalProvider(LocalBringIntoViewSpec provides TvPivotBringIntoViewSpec) {
        TvThemeBackdrop(Modifier.fillMaxSize(), lowPower = lowPower, showImage = !fullPlayer) {
            if (!fullPlayer) {
            val contentStartInset = if (expandRailPersistently) (196f * layout.layoutTextScale / 100).coerceAtMost(236f).dp + 16.dp else 82.dp
            val currentPage = state.page
            val detailOpen = state.detail != null
            val detailFirstAction = remember(state.detail?.id) { FocusRequester() }
            val detailContentFocus = remember(state.detail?.id) { FocusRequester() }
            val activeContentFocus = if (detailOpen) detailContentFocus else contentFocus
            Box(Modifier.fillMaxSize()) {
            Box(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.systemBars.union(WindowInsets.displayCutout)).tvControlPadding(layout)) {
                // Page-local state must not recreate the shared navigation rail; 详情页采用覆层挂载保活底层网格与海报，退出详情零重建瞬返。
                // 注意：严禁在 focusGroup 容器上设置 canFocus = true，否则外壳容器本身会截获焦点导致内容区无法操作。
                Box(
                    Modifier.fillMaxSize().padding(start = contentStartInset)
                        .pointerInput(railExpanded, expandRailPersistently) {
                            if (railExpanded && !expandRailPersistently) {
                                awaitPointerEventScope {
                                    while (true) {
                                        val event = awaitPointerEvent(PointerEventPass.Initial)
                                        if (event.changes.any { it.pressed }) {
                                            dismissFloatingRail()
                                        }
                                    }
                                }
                            }
                        },
                ) {
                contentState.SaveableStateProvider(state.page + ":" + state.activeRepository + ":" + state.enabledRepositoryOrigins.sorted().joinToString("|")) {
                val baseFocusModifier = if (detailOpen) {
                    Modifier.graphicsLayer { alpha = 0f }.focusProperties {
                        onEnter = { cancelFocusChange() }
                    }
                } else {
                    Modifier.focusRequester(contentFocus).focusProperties {
                        onEnter = {
                            // Explicit card restoration must not be redirected to the saved outer child.
                            if (requestedFocusDirection == FocusDirection.Right) contentFocus.restoreFocusedChild()
                        }
                        onExit = { contentFocus.saveFocusedChild() }
                    }
                }
                Box(Modifier.fillMaxSize().then(baseFocusModifier).focusGroup()) {
                val preflightRunning = state.runtimeBatchPreflight?.takeIf { it.running }
                Column(Modifier.fillMaxSize(),
                    verticalArrangement = Arrangement.spacedBy((if (denseTv) 6 else 12).dp)) {
                // 仅在导入批量自动预检运行包时展示进度条；普通切源/切分类不再在顶部弹出跳动加载横幅，保持界面稳定。
                if (!detailOpen && preflightRunning != null) Row(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(Color(0xCC241C14))
                        .border(1.dp, Color(0x55E5B358), RoundedCornerShape(12.dp))
                        .padding(horizontal = 14.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    val statusText = "正在自动预检并启用运行包（${preflightRunning.completedPackages}/${preflightRunning.totalPackages}）…"
                    TvLabel(statusText, color = Amber, fontSize = 15.sp, modifier = Modifier.weight(1f), maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
                when (state.page) {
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
                    "首页" -> LazyColumn(state = homeList, modifier = Modifier.weight(1f).fillMaxWidth().testTag("home-content"),
                        verticalArrangement = Arrangement.spacedBy((if (denseTv) 10 else 18).dp)) {
                        item(key = "home-resume", contentType = "home-resume") {
                            val recent = remember(state.history) { state.history.firstOrNull { it.media.domain == "vod" } }
                            val resume = remember(recent, state.sources, state.enabledRepositoryOrigins) {
                                recent?.let { homeResume(it, state.sources, state.enabledRepositoryOrigins) }
                            }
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
                            item(key = "home-continue-title") { Text("继续观看", color = Ink, fontSize = (if (denseTv) 19 else 22).sp, fontWeight = FontWeight.SemiBold) }
                            item(key = "home-continue") { BoxWithConstraints(Modifier.fillMaxWidth()) {
                                val padding = if (denseTv) 8.dp else 12.dp
                                val gap = if (denseTv) 14.dp else 16.dp
                                // 收口为 6 列舒展 2:3 海报比例，告别 7 列偏瘦截断
                                val targetCols = if (layout.userLargeText || maxWidth < 720.dp) 4 else 6
                                val historyWidth = ((maxWidth - padding * 2 - gap * (targetCols - 1)) / targetCols)
                                    .coerceIn(148.dp, 224.dp)
                                LazyRow(Modifier.focusRestorer().testTag("home-continue"), state = homeContinueList,
                                    contentPadding = PaddingValues(horizontal = padding, vertical = 6.dp),
                                    horizontalArrangement = Arrangement.spacedBy(gap)) {
                                    items(homeContinuing, key = { it.media.id }) { history ->
                                        MediaCard(history.media, true, Modifier.width(historyWidth)
                                            .then(if (homeAnchor == "continue:" + history.media.id) Modifier.focusRequester(homeRestoreFocus) else Modifier),
                                            history = history, poster = true, uniformHeight = true) {
                                            homeAnchor = "continue:" + history.media.id
                                            homeRestorePending = true
                                            val resume = homeResume(history, state.sources, state.enabledRepositoryOrigins)
                                            if (resume != null) play(resume.media, resume.episode, resume.line) else model.detail(history.media)
                                        }
                                    }
                                }
                            } }
                        }
                        item(key = "home-shortcuts-title") { Text("常用入口", color = Ink, fontSize = (if (denseTv) 19 else 22).sp, fontWeight = FontWeight.SemiBold) }
                        item(key = "home-shortcuts") {
                            val shortcutSpecs = remember {
                                listOf(
                                    Triple("影视", "点播海报墙与多源追剧", ActionGlyph.FILM),
                                    Triple("直播", "电视频道与实时节目单", ActionGlyph.LIVE),
                                    Triple("音乐", "本地无损与网络曲库", ActionGlyph.MUSIC),
                                    Triple("来源", "仓库管理与运行包预检", ActionGlyph.SOURCES),
                                )
                            }
                            if (layout.largeText) {
                                FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                    shortcutSpecs.forEach { (name, desc, glyph) ->
                                        TvAction(name, Modifier.widthIn(min = 180.dp), supportingText = desc, glyph = glyph, contentAlignment = Alignment.CenterStart) { model.page(name) }
                                    }
                                }
                            } else {
                                Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp), horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                                    shortcutSpecs.forEach { (name, desc, glyph) ->
                                        TvAction(
                                            text = name,
                                            modifier = Modifier.weight(1f).heightIn(min = 68.dp),
                                            supportingText = desc,
                                            glyph = glyph,
                                            contentAlignment = Alignment.CenterStart,
                                        ) { model.page(name) }
                                    }
                                }
                            }
                        }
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
                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                Text("影视", color = Ink, fontSize = 24.sp, fontWeight = FontWeight.SemiBold)
                                TvAction("云盘 / 局域网", glyph = ActionGlyph.IMPORT, showIcon = true, categoryChip = true) { cloudDriveOpen = true }
                            }
                            EmptyPage("尚未添加影视来源", firstAction) { model.page("来源") }
                        }
                        else {
                            FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp),
                                itemVerticalAlignment = Alignment.CenterVertically) {
                                Text("影视", Modifier.then(if (denseTv) Modifier.weight(1f) else Modifier).padding(end = 8.dp),
                                    color = Ink, fontSize = 24.sp, fontWeight = FontWeight.SemiBold)
                                TvAction(currentSource?.name?.let(::cleanSourceTitleForDisplay) ?: "选择来源", Modifier.focusRequester(firstAction).widthIn(max = 260.dp), glyph = ActionGlyph.SOURCES,
                                    showIcon = true, primary = true, categoryChip = true) { sourcePickerOverride = true }
                                TvAction("云盘 / 局域网", glyph = ActionGlyph.IMPORT, showIcon = true, categoryChip = true) { cloudDriveOpen = true }
                                TvAction("筛选", Modifier.focusRequester(filterFocus), selected = localFilters.isNotEmpty(),
                                    categoryChip = true) { filterOpen = true }
                                TvAction(if (posterWall) "海报浏览" else "紧凑浏览", glyph = ActionGlyph.DISPLAY, showIcon = true, categoryChip = true) {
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
                                    TvBadgePill("已筛选 · $filterSummary", tint = Amber, solidTint = true)
                                }
                            }
                            if (sourcePicker) TvDialog(
                                onDismissRequest = { sourcePickerOverride = false },
                                properties = androidx.compose.ui.window.DialogProperties(usePlatformDefaultWidth = false),
                            ) {
                                var pickerQuery by remember { mutableStateOf("") }
                                val filteredSources = remember(sources, pickerQuery) {
                                    val q = pickerQuery.trim()
                                    if (q.isEmpty()) sources else sources.filter { it.name.contains(q, ignoreCase = true) }
                                }
                                val selectedIndex = remember(filteredSources, state.selectedSource) {
                                    filteredSources.indexOfFirst { it.id == state.selectedSource }.coerceAtLeast(0)
                                }
                                val pickerGrid = rememberLazyGridState(initialFirstVisibleItemIndex = selectedIndex)
                                val selectedSourceFocus = remember(state.selectedSource, filteredSources.size) { FocusRequester() }
                                TvGlassDialogSurface(Modifier.fillMaxWidth(0.78f).widthIn(max = 980.dp).heightIn(max = 600.dp)) {
                                BoxWithConstraints(Modifier.fillMaxWidth().padding(22.dp)) {
                                    val pickerColumns = when {
                                        layout.userLargeText || maxWidth < 460.dp -> 1
                                        maxWidth < 720.dp -> 2
                                        else -> 3
                                    }
                                    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                            Text("选择来源", color = Ink, fontSize = 23.sp, fontWeight = FontWeight.SemiBold)
                                            TvBadgePill("共 ${filteredSources.size}/${sources.size} 个", tint = Amber, solidTint = true)
                                            Spacer(Modifier.weight(1f))
                                            Text(
                                                "当前：${currentSource?.name?.let(::cleanSourceTitleForDisplay) ?: "未选择"}",
                                                color = Muted,
                                                fontSize = 14.sp,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                        }
                                        InputField(pickerQuery, { pickerQuery = it.take(40) }, "快搜来源名称…", Modifier.fillMaxWidth())
                                        LazyVerticalGrid(
                                            columns = GridCells.Fixed(pickerColumns),
                                            modifier = Modifier.weight(1f, fill = false).fillMaxWidth(),
                                            state = pickerGrid,
                                            contentPadding = PaddingValues(6.dp),
                                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                                            verticalArrangement = Arrangement.spacedBy(10.dp),
                                        ) {
                                            itemsIndexed(filteredSources, key = { _, source -> source.id }) { index, source ->
                                                val isCurrent = state.selectedSource == source.id
                                                TvAction(
                                                    text = cleanSourceTitleForDisplay(source.name),
                                                    modifier = Modifier.fillMaxWidth().heightIn(min = 50.dp).then(
                                                        if (index == selectedIndex) Modifier.focusRequester(selectedSourceFocus) else Modifier,
                                                    ),
                                                    selected = isCurrent,
                                                    listRow = true,
                                                    showIcon = isCurrent,
                                                    glyph = ActionGlyph.CHECK,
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
                                }
                                LaunchedEffect(selectedIndex, filteredSources.size) {
                                    if (filteredSources.isNotEmpty()) {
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
                            if (state.categories.isNotEmpty()) LazyRow(modifier = Modifier.focusRestorer(), contentPadding = PaddingValues(horizontal = 6.dp, vertical = 2.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                item { TvAction("全部", selected = state.category.isBlank(), tabStyle = true) { sources.find { it.id == state.selectedSource }?.let { model.browse(it) } } }
                                items(topCategories, key = { it.id }) { category -> TvAction(category.name, selected = rootCategory == category.id, tabStyle = true) { sources.find { it.id == state.selectedSource }?.let { model.browse(it, category.id) } } }
                            }
                            if (subCategories.isNotEmpty()) LazyRow(modifier = Modifier.focusRestorer(), contentPadding = PaddingValues(horizontal = 6.dp, vertical = 2.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                items(subCategories, key = { it.id }) { category -> TvAction(category.name, selected = state.category == category.id, tabStyle = true) { sources.find { it.id == state.selectedSource }?.let { model.browse(it, category.id) } } }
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
                            val stableVisible = remember(visible) { StableList(visible) }
                            MediaGrid(stableVisible, Modifier.weight(1f), true, state.catalogAnchor, state.catalogAnchorIndex,
                                routeKey = state.catalogRoute, restoreTrigger = detailCloseSeq, onRestoreFinished = { restoringFromDetail = false },
                                leftRailFocus = navigationFocus.getValue("影视"),
                                onColumns = model::catalogColumns, onFocused = model::catalogFocused,
                                onNearEnd = { if (!appendFailed) model.loadMoreCatalog() }, open = model::detail)
                            if (visible.isEmpty() && state.items.isNotEmpty()) Text("当前筛选无结果，可清除筛选或翻页加载更多", color = Muted)
                            if (state.selectedSource.isNotBlank()) Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                if (appendFailed) Text(state.catalogAppendError, color = Amber, fontSize = 14.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                val footerText = when {
                                    state.busy && state.items.isEmpty() -> "正在加载目录…"
                                    state.items.isEmpty() -> "当前分类暂无内容"
                                    !state.catalogPaginated -> if (state.categories.isNotEmpty()) {
                                        "首页推荐 · 已加载 ${state.items.size} 项（选分类看更多）"
                                    } else {
                                        "已加载 ${state.items.size} 项"
                                    }
                                    !state.catalogHasMore -> "已加载 ${state.items.size} 项 · 共 ${state.pageNumber.coerceAtLeast(1)} 页"
                                    state.pageCountKnown -> "已加载 ${state.items.size} 项 · 第 ${state.pageNumber}/${state.pageCount} 页"
                                    else -> "已加载 ${state.items.size} 项 · 第 ${state.pageNumber} 页（总页数未知）"
                                }
                                val showPagerAction = state.catalogPaginated && state.items.isNotEmpty()
                                FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp),
                                    verticalArrangement = Arrangement.spacedBy(4.dp), itemVerticalAlignment = Alignment.CenterVertically) {
                                    Text(footerText,
                                        Modifier.then(if (denseTv) Modifier.weight(1f) else Modifier), color = Muted, fontSize = (if (denseTv) 14 else 16).sp)
                                    if (showPagerAction) {
                                        TvAction(if (state.catalogLoadingMore) "正在加载…" else if (appendFailed && state.catalogHasMore) "重试加载" else if (state.catalogHasMore) "继续加载" else "已到末尾",
                                            enabled = state.catalogHasMore, categoryChip = true, onClick = model::loadMoreCatalog)
                                    }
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
                    "音乐" -> Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        val musicSourceFocus = remember { FocusRequester() }
                        val playingMusicId = remember(controller?.currentMediaItem?.mediaId) {
                            playbackIdentity(controller?.currentMediaItem)?.takeIf { it.domain == "music" }?.mediaId.orEmpty()
                        }
                        LazyRow(modifier = Modifier.focusRestorer(), contentPadding = PaddingValues(horizontal = 4.dp, vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            items(listOf("本地音乐", "本地／USB 目录", "NAS 音乐", "WebDAV", "我的歌单", "音乐位置", "索引曲库")) { name ->
                                TvAction(name, if (name == "本地音乐") Modifier.focusRequester(musicSourceFocus) else Modifier, selected = musicTab == name, tabStyle = true) { musicTab = name }
                            }
                        }
                        Box(Modifier.weight(1f).fillMaxWidth()) {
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
                            Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(18.dp)) {
                                TvSurfaceCard(focused = false, modifier = Modifier.weight(0.65f).fillMaxHeight(), cornerRadius = 16.dp) {
                                    Column(Modifier.fillMaxSize().padding(18.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                                        FlowRow(horizontalArrangement = Arrangement.spacedBy(10.dp),
                                            verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                            TvAction("添加本地媒体", Modifier.focusRequester(firstAction).focusProperties { up = musicSourceFocus }, primary = true, onClick = pickMedia)
                                            TvAction("正在播放", Modifier.focusRequester(nowPlayingFocus)) {
                                                if (controller == null) model.message("播放服务尚未就绪")
                                                else if (controller.currentMediaItem?.mediaMetadata?.extras?.getString("domain") == "music") { returnToNowPlaying = true; fullPlayer = true }
                                                else restoreMusic()
                                            }
                                            if (!showSummary) TvBadgePill("${state.music.size} 个本地媒体", tint = Amber, solidTint = true)
                                        }
                                        if (state.music.isEmpty()) {
                                            Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                                                Column(
                                                    horizontalAlignment = Alignment.CenterHorizontally,
                                                    verticalArrangement = Arrangement.spacedBy(12.dp),
                                                ) {
                                                    Box(
                                                        Modifier.size(64.dp).clip(RoundedCornerShape(18.dp)).background(SelectedSurface),
                                                        contentAlignment = Alignment.Center,
                                                    ) {
                                                        ActionIcon(ActionGlyph.MUSIC, Amber, Modifier.size(34.dp))
                                                    }
                                                    Text("本地音乐列表为空", color = Ink, fontSize = 20.sp, fontWeight = FontWeight.SemiBold)
                                                    Text(
                                                        "点击上方「添加本地媒体」，或切换到「本地／USB 目录」「NAS 音乐」「WebDAV」浏览无损曲库。",
                                                        color = Muted,
                                                        fontSize = 14.sp,
                                                    )
                                                }
                                            }
                                        } else {
                                            LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                                items(state.music, key = { it.id }) { song ->
                                                    val firstEp = song.lines.firstOrNull()?.episodes?.firstOrNull()
                                                    val formatBadge = remember(song.id, firstEp?.url, song.title) {
                                                        extractAudioFormatBadge(firstEp?.url.orEmpty(), song.title)
                                                    }
                                                    val isCurrent = song.id == playingMusicId
                                                    TvAction(
                                                        song.title,
                                                        Modifier.fillMaxWidth().heightIn(min = 56.dp),
                                                        selected = isCurrent,
                                                        supportingText = song.summary.ifBlank { listOf(song.artist, song.album).filter(String::isNotBlank).joinToString(" · ") },
                                                        endLabel = listOfNotNull(if (isCurrent) "正在播放" else null, formatBadge.ifBlank { null }).joinToString(" · ").ifBlank { null },
                                                        glyph = ActionGlyph.MUSIC,
                                                        listRow = true,
                                                        contentAlignment = Alignment.CenterStart,
                                                    ) {
                                                        firstEp?.let { play(song, it) }
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }
                                if (showSummary) TvSurfaceCard(focused = false, modifier = Modifier.weight(0.35f).fillMaxHeight(), cornerRadius = 16.dp) {
                                    Column(Modifier.fillMaxSize().padding(20.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                            Text("音乐库", color = Amber, fontSize = 23.sp, fontWeight = FontWeight.SemiBold)
                                            TvBadgePill("${state.music.size} 首", tint = Amber, solidTint = true)
                                        }
                                        Box(Modifier.fillMaxWidth().height(1.dp).background(SubtleOutline))
                                        Text("• 支持 FLAC / DSD / APE / WAV / ALAC 无损格式与 CUE 整轨分曲。", color = Ink, fontSize = 15.sp, lineHeight = 22.sp)
                                        Text("• 可挂载本地 USB、局域网 NAS（SMB）与 WebDAV 远程曲库。", color = Muted, fontSize = 14.sp, lineHeight = 21.sp)
                                        Text("• 自动记忆上次播放队列与进度，选择「正在播放」或底部迷你条即刻续播。", color = Muted, fontSize = 14.sp, lineHeight = 21.sp)
                                        Spacer(Modifier.weight(1f))
                                        TvBadgePill("支持双向可视化均衡器与歌词/封面匹配", tint = Muted)
                                    }
                                }
                            }
                        }
                        }
                        MusicMiniPlayerBar(controller, onOpenPlayer = { returnToNowPlaying = true; fullPlayer = true })
                    }
                    "搜索" -> Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        var query by remember { mutableStateOf(state.searchText) }
                        var showSourceFilter by remember { mutableStateOf(false) }
                        var hotTerms by remember { mutableStateOf(SearchEnhancements.FALLBACK_HOT_TERMS) }
                        val searchPrefs = rememberPlaybackPreferences()
                        val searchPrefEdit = rememberPlaybackPreferenceEditor(searchPrefs)
                        val searchPrefRev by PlaybackPreferences.revision.collectAsState()
                        val disabledSourceIds = remember(searchPrefs, searchPrefRev) {
                            SearchEnhancements.parseDisabledSourceIds(searchPrefs[PlaybackPreferences.disabledSearchSourceIds])
                        }
                        val allSearchableSources = remember(state.contentSources) {
                            state.contentSources.filter { it.enabled && it.supported && it.searchable }
                        }
                        val activeSearchSourceCount = remember(allSearchableSources, disabledSourceIds) {
                            allSearchableSources.count { it.id !in disabledSourceIds }
                        }
                        LaunchedEffect(Unit) {
                            hotTerms = SearchEnhancements.fetchHotTerms()
                        }
                        LaunchedEffect(state.searchText) {
                            if (state.searchText.isNotBlank() && query != state.searchText) query = state.searchText
                        }
                        val voiceLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
                            val text = result.data?.getStringArrayListExtra(android.speech.RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()
                            if (!text.isNullOrBlank()) { query = text; model.search(text) }
                        }
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            InputField(query, { query = it; if (state.busy && state.searchStatuses.isNotEmpty()) model.cancelSearch() }, "输入影片、演员或关键词…", Modifier.weight(1f).focusRequester(firstAction),
                                imeAction = androidx.compose.ui.text.input.ImeAction.Search, onDone = { model.search(query) })
                            TvAction(
                                "搜索源 ($activeSearchSourceCount/${allSearchableSources.size})",
                                selected = disabledSourceIds.isNotEmpty(),
                                glyph = ActionGlyph.SOURCES,
                                showIcon = true,
                            ) { showSourceFilter = true }
                            TvAction("语音", glyph = ActionGlyph.MIC, showIcon = true) {
                                val intent = android.content.Intent(android.speech.RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                                    putExtra(android.speech.RecognizerIntent.EXTRA_LANGUAGE_MODEL, android.speech.RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                                    putExtra(android.speech.RecognizerIntent.EXTRA_LANGUAGE, "zh-CN")
                                    putExtra(android.speech.RecognizerIntent.EXTRA_MAX_RESULTS, 1)
                                }
                                runCatching { voiceLauncher.launch(intent) }.onFailure { model.message("语音输入不可用，请手动输入") }
                            }
                            if (state.busy && state.searchStatuses.isNotEmpty()) {
                                TvAction("停止搜索", glyph = ActionGlyph.STOP, showIcon = true) { model.cancelSearch() }
                            } else {
                                TvAction("搜索", primary = true, glyph = ActionGlyph.SEARCH, showIcon = true) { model.search(query) }
                            }
                        }
                        val completedSourceCount = remember(state.searchStatuses) { state.searchStatuses.count { it.state != "pending" } }
                        val hitSourceCount = remember(state.searchStatuses) { state.searchStatuses.count { it.count > 0 } }
                        if (state.searchStatuses.isNotEmpty() || state.items.isNotEmpty()) {
                            TvSurfaceCard(focused = false, modifier = Modifier.fillMaxWidth(), cornerRadius = 10.dp) {
                                Row(
                                    Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 6.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                                ) {
                                    val summary = if (state.busy && completedSourceCount < state.searchStatuses.size) {
                                        "正在多源聚合搜索 · $completedSourceCount/${state.searchStatuses.size} 源已完成 · 已命中 $hitSourceCount 个源 · 共 ${state.items.size} 部"
                                    } else {
                                        "多源聚合完成 · 命中 $hitSourceCount 个源 · 共 ${state.items.size} 部结果${if (state.searchText.isBlank()) "" else " · 关键词：${state.searchText}"}"
                                    }
                                    Text(
                                        summary,
                                        color = Muted,
                                        fontSize = 13.sp,
                                        modifier = Modifier.weight(1f),
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    if (state.items.isNotEmpty()) {
                                        TvBadgePill("命中 ${state.items.size} 部", tint = Amber, solidTint = true)
                                    }
                                }
                            }
                        }
                        if (state.searchStatuses.isEmpty()) {
                            if (state.items.isEmpty()) {
                                Column(
                                    Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()),
                                    verticalArrangement = Arrangement.spacedBy(14.dp),
                                ) {
                                    if (state.searches.isNotEmpty()) {
                                        TvSurfaceCard(focused = false, modifier = Modifier.fillMaxWidth(), cornerRadius = 16.dp) {
                                            Column(Modifier.fillMaxWidth().padding(18.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                                                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                                    ActionIcon(ActionGlyph.HISTORY, Amber, Modifier.size(20.dp))
                                                    Text("最近搜索", color = Ink, fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
                                                    TvBadgePill("${state.searches.size} 条", tint = Muted)
                                                }
                                                FlowRow(
                                                    Modifier.fillMaxWidth().focusRestorer(),
                                                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                                                    verticalArrangement = Arrangement.spacedBy(8.dp),
                                                ) {
                                                    state.searches.take(16).forEach { term ->
                                                        TvAction(term, categoryChip = true, showIcon = false) { query = term; model.search(term) }
                                                    }
                                                }
                                            }
                                        }
                                    }
                                    TvSurfaceCard(focused = false, modifier = Modifier.fillMaxWidth(), cornerRadius = 16.dp) {
                                        Column(Modifier.fillMaxWidth().padding(18.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                                ActionIcon(ActionGlyph.SEARCH, Amber, Modifier.size(20.dp))
                                                Text("热门榜单 · 一键直搜", color = Ink, fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
                                                TvBadgePill("豆瓣热播", tint = Amber, solidTint = true)
                                            }
                                            FlowRow(
                                                Modifier.fillMaxWidth().focusRestorer(),
                                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                                                verticalArrangement = Arrangement.spacedBy(8.dp),
                                            ) {
                                                hotTerms.forEach { term ->
                                                    TvAction(term, categoryChip = true, showIcon = false) { query = term; model.search(term) }
                                                }
                                            }
                                        }
                                    }
                                }
                            } else {
                                val stableSearchItems = remember(state.items) { StableList(state.items) }
                                MediaGrid(
                                    stableSearchItems,
                                    Modifier.weight(1f),
                                    true,
                                    state.catalogAnchor,
                                    state.catalogAnchorIndex,
                                    restoreTrigger = detailCloseSeq,
                                    onRestoreFinished = { restoringFromDetail = false },
                                    leftRailFocus = navigationFocus.getValue("搜索"),
                                    onFocused = model::catalogFocused,
                                ) { media, _ -> model.detail(media) }
                            }
                        } else {
                            SearchDualPaneResults(
                                state = state,
                                selectedSourceId = searchSelectedSourceId,
                                onSelectSource = { searchSelectedSourceId = it },
                                restoreTrigger = detailCloseSeq,
                                onRestoreFinished = { restoringFromDetail = false },
                                leftRailFocus = navigationFocus.getValue("搜索"),
                                modifier = Modifier.weight(1f),
                                onFocused = model::catalogFocused,
                                open = { media, index -> model.detail(media, index) },
                            )
                        }
                        if (showSourceFilter) {
                            TvDialog(onDismissRequest = { showSourceFilter = false }) {
                                TvGlassDialogSurface(Modifier.fillMaxWidth(0.76f).widthIn(max = 780.dp).heightIn(max = 580.dp)) {
                                    Column(Modifier.fillMaxWidth().padding(22.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                                            Text("指定聚合搜索源（已选 $activeSearchSourceCount / ${allSearchableSources.size}）", color = Ink, fontSize = 20.sp, fontWeight = FontWeight.SemiBold)
                                            TvAction("关闭", categoryChip = true, showIcon = false) { showSourceFilter = false }
                                        }
                                        Text("取消勾选慢源或低质源后，搜索将直接跳过并显著加快聚合出结果速度。", color = Muted, fontSize = 13.sp)
                                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                            TvAction("全选", categoryChip = true, showIcon = false) {
                                                searchPrefEdit.set(PlaybackPreferences.disabledSearchSourceIds, "")
                                            }
                                            TvAction("仅保留 4K 源", categoryChip = true, showIcon = false) {
                                                val onlyNon4k = allSearchableSources.filterNot {
                                                    it.name.contains("4K", ignoreCase = true) || it.name.contains("原盘") || it.name.contains("蓝光")
                                                }.map { it.id }.toSet()
                                                if (onlyNon4k.size < allSearchableSources.size) {
                                                    searchPrefEdit.set(PlaybackPreferences.disabledSearchSourceIds, SearchEnhancements.encodeDisabledSourceIds(onlyNon4k))
                                                } else {
                                                    model.message("当前仓库未识别到独立标注 4K 的搜索源，已保持原勾选")
                                                }
                                            }
                                            TvAction("清空屏蔽", categoryChip = true, showIcon = false) {
                                                searchPrefEdit.set(PlaybackPreferences.disabledSearchSourceIds, "")
                                            }
                                        }
                                        LazyColumn(Modifier.weight(1f).fillMaxWidth(), contentPadding = PaddingValues(bottom = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                            items(allSearchableSources, key = { it.id }) { src ->
                                                val checked = src.id !in disabledSourceIds
                                                TvAction(
                                                    "${if (checked) "✓ " else "○ "}${cleanSourceTitleForDisplay(src.name)}",
                                                    Modifier.fillMaxWidth(),
                                                    selected = checked,
                                                    showIcon = false,
                                                    contentAlignment = Alignment.CenterStart,
                                                ) {
                                                    val next = disabledSourceIds.toMutableSet()
                                                    if (checked) next += src.id else next -= src.id
                                                    searchPrefEdit.set(PlaybackPreferences.disabledSearchSourceIds, SearchEnhancements.encodeDisabledSourceIds(next))
                                                }
                                            }
                                        }
                                    }
                                }
                            }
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
                        Row(modifier = Modifier.focusRestorer().horizontalScroll(rememberScrollState()).padding(horizontal = 4.dp, vertical = 2.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            SourceResultFilter.entries.forEach { value -> TvAction(value.label, selected = value == filter, tabStyle = true) { statusFilter = value.name } }
                        }
                        if (managementOpen)
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            TvAction("扫码推送", primary = true, glyph = ActionGlyph.QR) { pairingOpen = true }
                            TvAction("添加配置地址") { importDialog = true }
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
                        TvSurfaceCard(focused = false, modifier = Modifier.fillMaxWidth(), cornerRadius = 12.dp) {
                            Row(
                                Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 9.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                Text(
                                    "已启用 ${state.enabledRepositoryOrigins.size} 仓 · ${state.contentSources.size}/${state.sources.size} 源 · 管理仓：${state.activeRepository?.ifBlank { "本地与旧版来源" } ?: "尚无仓库"}",
                                    color = Muted,
                                    fontSize = 13.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f),
                                )
                                TvBadgePill("显示 ${visibleSources.size}/${state.sources.size}", tint = Amber, solidTint = true)
                            }
                        }
                            } }
                            items(visibleSources, key = { it.id }) { source ->
                                var expanded by rememberSaveable(source.id) { mutableStateOf(false) }
                                val preflightFocus = remember(source.id) { FocusRequester() }
                                val checkFocus = remember(source.id) { FocusRequester() }
                                val revokeFocus = remember(source.id) { FocusRequester() }
                                val cleanName = remember(source.name) { cleanSourceTitleForDisplay(source.name) }
                                val typeLabel = if (source.kind == -1) "直播" else if (source.kind == 3) "DEX" else if (source.kind == 4) "JS" else "类型${source.kind}"
                                val (statusLabel, statusTint) = when {
                                    !source.enabled -> "已停用" to Muted
                                    source.kind == 3 && !source.runtimeApproved -> "需预检" to WarningText
                                    !source.supported -> "不支持" to ErrorText
                                    else -> "已启用" to Success
                                }
                                val searchLabel = if (source.kind != -1 && !source.searchable) " · 搜索关闭" else ""
                                val revision = state.revisions[source.origin]
                                val healthLabel = if (revision != null && revision > 0) "${source.health} · 修订 $revision" else source.health
                                val summaryLine = "$healthLabel$searchLabel"
                                TvSurfaceCard(focused = false, modifier = Modifier.fillMaxWidth(), cornerRadius = 12.dp) {
                                Column(
                                    Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
                                    verticalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    if (layout.largeText) {
                                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                                Text(cleanName, fontSize = 20.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
                                                TvBadgePill(typeLabel, tint = InfoText)
                                                TvBadgePill(statusLabel, tint = statusTint, solidTint = true)
                                            }
                                            Text(summaryLine, color = if (!source.supported) ErrorText else Muted, fontSize = 14.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                                TvAction(if (expanded) "收起" else "管理此源", selected = expanded) { expanded = !expanded }
                                                TvAction(if (source.enabled) "停用" else "启用") { model.toggle(source) }
                                            }
                                        }
                                    } else {
                                        Row(
                                            Modifier.fillMaxWidth(),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                                        ) {
                                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                                    Text(cleanName, color = Ink, fontSize = 17.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
                                                    TvBadgePill(typeLabel, tint = InfoText)
                                                    TvBadgePill(statusLabel, tint = statusTint, solidTint = true)
                                                }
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
                            openPairing = { pairingOpen = true },
                            remoteStatusSummary = if (remoteRunning && remotePort > 0) "运行中 · ${remoteAddress.ifBlank { "局域网" }}:$remotePort" else "",
                            exportMigration = exportMigration, importMigrationFile = importMigrationFile,
                            compactLayout = compactLayout, onCompactLayout = { compactLayout = !compactLayout; displayPreferences.edit().putBoolean("compactLayout", compactLayout).apply() },
                            onResetDisplay = { textScale = 100; safeInset = 0; reduceMotion = false; lowPower = false; compactLayout = true; posterWall = true; autoDayNight = false; rawPreviewTheme = null; previewTheme = null
                                chooseSeason(TvThemeId.OBSIDIAN_AMBER)
                                displayPreferences.edit().putInt("textScale", 100).putInt("safeInset", 0).putBoolean("reduceMotion", false).putBoolean("lowPower", false).putBoolean("compactLayout", true).putBoolean("posterWall", true).putBoolean("autoDayNight", false).apply() },
                            autoDayNight = autoDayNight,
                            onAutoDayNight = { autoDayNight = !autoDayNight; displayPreferences.edit().putBoolean("autoDayNight", autoDayNight).apply() },
                            onPreviewTheme = { rawPreviewTheme = it },
                            leftRailFocus = navigationFocus.getValue("设置"))
                    }
                }
                }
                FloatingToastOverlay(
                    message = state.message,
                    suppressed = detailOpen || state.busy || preflightRunning != null,
                    modifier = Modifier.align(Alignment.TopEnd),
                )
                }
                }
                if (detailOpen) {
                    Column(Modifier.fillMaxSize().focusRequester(detailContentFocus).focusGroup(),
                        verticalArrangement = Arrangement.spacedBy((if (denseTv) 6 else 12).dp)) {
                        if (!state.busy && state.message.isNotBlank()) Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            TvLabel(state.message, color = Amber, fontSize = 15.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        }
                        DetailPage(state, model, detailFirstAction, ::play, controller, onClose = ::closeDetailPreserveFocus)
                    }
                }
                }
            }
            if (railExpanded && !expandRailPersistently) {
                Box(
                    Modifier.fillMaxSize().zIndex(8f)
                        .background(LocalTvPalette.current.railExpandedScrimColor)
                        .pointerInput(Unit) {
                            detectTapGestures { dismissFloatingRail() }
                        },
                )
            }
            Box(Modifier.wrapContentWidth().fillMaxHeight().windowInsetsPadding(WindowInsets.systemBars.union(WindowInsets.displayCutout)).tvControlPadding(layout).zIndex(10f)) {
                AppNavigationRail(currentPage, denseTv, railExpanded, layout.layoutTextScale, navigationFocus, activeContentFocus,
                    blockFocus = restoringFromDetail,
                    onToggleExpand = if (!expandRailPersistently && touchNavigation) ({
                        if (railExpanded) dismissFloatingRail() else railTouchExpanded = true
                    }) else null,
                    onFocus = { navigationFocused = it }) { name ->
                    if (name == "YouTube") {
                        if (touchNavigation) dismissFloatingRail()
                        controller?.pause()
                        context.startActivity(android.content.Intent(context, com.freedesk.tv.youtube.YouTubeClientActivity::class.java))
                    } else if (currentPage == name && !detailOpen) {
                        if (touchNavigation) dismissFloatingRail()
                        else runCatching { activeContentFocus.requestFocus() }
                    } else {
                        if (touchNavigation) dismissFloatingRail()
                        model.page(name)
                    }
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
        if (cloudDriveOpen) CloudDriveDialog(
            onDismiss = { cloudDriveOpen = false },
            onPlay = { media, ep, line -> play(media, ep, line) },
            onMessage = { model.message(it) },
        )
        if (pairingOpen) PairingDialog(
            model = model,
            server = obtainRemoteServer(),
            running = remoteRunning,
            address = remoteAddress,
            port = remotePort,
            failure = remoteError,
            lastClient = remoteLastClient,
            requests = remoteRequests,
            onRefreshRequests = { remoteRequests = remoteServer?.pending?.toList().orEmpty() },
            requestLan = requestLan,
            onKeepBackground = { pairingOpen = false },
            onStopService = {
                stopRemoteAssistant()
                pairingOpen = false
            },
        )
        state.panConfigPrompt?.let { req ->
            PanConfigCenterDialog(req) { changed -> model.closePanConfigCenter(changed) }
        }
        state.actionQrDialog?.let { (title, qrText) ->
            ActionQrDialog(title, qrText, model::closeActionQr)
        }
        state.migrationPreview?.let { preview -> TvDialog(onDismissRequest = model::dismissMigration) {
            val confirm = remember { FocusRequester() }
            var replaceConflicts by remember(preview) { mutableStateOf(false) }
            TvGlassDialogSurface(Modifier.widthIn(max = 680.dp).heightIn(max = 640.dp)) {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("迁移包预览", color = Ink, fontSize = 25.sp, fontWeight = FontWeight.SemiBold)
                Text("schemaVersion ${preview.schemaVersion}${if (preview.exportedAt > 0) " · 导出于 ${java.time.Instant.ofEpochMilli(preview.exportedAt).atZone(java.time.ZoneId.systemDefault()).format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm"))}" else ""}", color = Muted, fontSize = 15.sp)
                Text("收藏 ${preview.favorites} · 历史 ${preview.history} · 歌单 ${preview.playlists} · 来源 ${preview.sources} · 搜索词 ${preview.searches}", fontSize = 17.sp)
                preview.warnings.forEach { Text(it, color = Amber, fontSize = 15.sp) }
                TvAction("冲突保留本机：已有记录不变，跳过对应迁入记录", selected = !replaceConflicts) { replaceConflicts = false }
                TvAction("冲突采用迁入：覆盖同身份记录或同名歌单，其他资料保留", selected = replaceConflicts) { replaceConflicts = true }
                Text("合并前保存私有备份；应用失败保留原库。成功后可在设置→存储中撤销最近一次有变更的迁移，后续修改会先核对冲突。", color = Muted, fontSize = 15.sp)
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    TvAction("确认合并", Modifier.focusRequester(confirm), primary = true) { model.confirmMigration(replaceConflicts) }
                    TvAction("取消", onClick = model::dismissMigration)
                }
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
            TvGlassDialogSurface(Modifier.widthIn(max = 760.dp).heightIn(max = 620.dp)) {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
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
                            else -> "保护壳执行契约已移除，此类运行包不予批准。"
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
                 if (inspection.executable) TvAction("我已核查并信任，允许此摘要执行", primary = true, onClick = model::approveRuntime)
                TvAction("关闭", Modifier.focusRequester(closeFocus), onClick = model::dismissRuntime)
            }
            }
            LaunchedEffect(Unit) { closeFocus.requestFocus() }
        } }
        state.runtimeBatchPreflight?.takeIf { it.showDialog }?.let { preflight ->
            TvDialog(onDismissRequest = model::dismissRuntimeBatchPreflight) {
                val closeFocus = remember { FocusRequester() }
                val totalPending = preflight.groups.sumOf { it.pendingApproveSources.size }
                TvGlassDialogSurface(Modifier.fillMaxWidth(0.86f).widthIn(max = 920.dp).heightIn(max = 640.dp)) {
                Column(
                    Modifier.fillMaxWidth().padding(24.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp, Alignment.Start), verticalArrangement = Arrangement.spacedBy(4.dp), itemVerticalAlignment = Alignment.CenterVertically) {
                        Text("运行包批量预检汇总", color = Ink, fontSize = 24.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(end = 8.dp))
                        TvBadgePill("共 ${preflight.groups.size} 包 · ${preflight.totalDynamicSources} 动态源", tint = InfoText, solidTint = true)
                    }
                    Text("同一仓库共用同一个运行包仅下载校验一次；点击批准将按该包 SHA-256 原子授权，包更新后自动失效。", color = Muted, fontSize = 14.sp)
                    LazyColumn(Modifier.fillMaxWidth().weight(1f, fill = false), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        items(preflight.groups, key = { it.key }) { group ->
                            val pendingCount = group.pendingApproveSources.size
                            val tierColor = when {
                                group.executableSources.isEmpty() -> ErrorText
                                group.tierLabel.contains("保护") -> WarningText
                                group.tierLabel.contains("原生") -> InfoText
                                else -> Success
                            }
                            TvSurfaceCard(focused = false, modifier = Modifier.fillMaxWidth(), cornerRadius = 12.dp) {
                            Column(
                                Modifier.fillMaxWidth().padding(14.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                            Text(group.displayName, color = Ink, fontSize = 17.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
                                            TvBadgePill(group.tierLabel, tint = tierColor, solidTint = true)
                                        }
                                        val sizeInfo = if (group.bytes > 0) "${(group.bytes / 1024).coerceAtLeast(1)} KiB · SHA-256 ${group.sha256.take(16)}…" else group.networkError.ifBlank { "无有效运行包" }
                                        Text(sizeInfo, color = Muted, fontSize = 13.sp, fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace, maxLines = 1, overflow = TextOverflow.Ellipsis)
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
                                    Text(group.riskHint, color = WarningText, fontSize = 12.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                }
                                if (group.incompatibleSources.isNotEmpty()) {
                                    val sampleErr = group.incompatibleSources.take(2).joinToString("；") { "${cleanSourceTitleForDisplay(it.first.name)}(${it.second})" }
                                    Text("未通过示例：$sampleErr", color = ErrorText, fontSize = 12.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                }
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
                    if (!touchNavigation) {
                        if (index < 0 || !runCatching { homeRestoreFocus.requestFocus() }.getOrDefault(false)) {
                            homeList.scrollToItem(0)
                            withFrameNanos { }
                            runCatching { firstAction.requestFocus() }
                        }
                    }
                    homeRestorePending = false
                }
                else if (returnToNowPlaying && state.page == "音乐" && state.detail == null) {
                    if (!touchNavigation) nowPlayingFocus.requestFocus()
                }
                else if (state.detail == null && state.page != "YouTube" && state.page != "我的" && !(state.page == "直播" && state.selectedSource.isNotBlank()) &&
                    !(state.page in listOf("影视", "搜索") && state.catalogAnchorIndex >= 0 && state.items.isNotEmpty())) {
                    if (!touchNavigation) runCatching { firstAction.requestFocus() }
                    restoringFromDetail = false
                }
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
    val qrBitmap by produceState<androidx.compose.ui.graphics.ImageBitmap?>(initialValue = null, key1 = url) {
        value = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
            val matrix = encodePairingQrMatrix(url) ?: return@withContext null
            val n = matrix.size
            if (n <= 0) return@withContext null
            val scale = (256 / n).coerceIn(4, 10)
            val dim = n * scale
            val pixels = IntArray(dim * dim) { android.graphics.Color.WHITE }
            val dark = 0xFF111111.toInt()
            for (y in 0 until n) {
                for (x in 0 until n) {
                    if (matrix.isDark(x, y)) {
                        val rowStart = y * scale
                        val colStart = x * scale
                        for (dy in 0 until scale) {
                            val base = (rowStart + dy) * dim + colStart
                            for (dx in 0 until scale) pixels[base + dx] = dark
                        }
                    }
                }
            }
            android.graphics.Bitmap.createBitmap(pixels, dim, dim, android.graphics.Bitmap.Config.ARGB_8888).asImageBitmap()
        }
    }
    Box(
        Modifier
            .size(sizeDp)
            .clip(RoundedCornerShape(14.dp))
            .background(Color.White)
            .border(1.dp, SubtleOutline, RoundedCornerShape(14.dp))
            .padding(14.dp),
        contentAlignment = Alignment.Center,
    ) {
        val bmp = qrBitmap
        if (bmp != null) {
            androidx.compose.foundation.Image(
                bitmap = bmp,
                contentDescription = "二维码",
                modifier = Modifier.fillMaxSize(),
                contentScale = androidx.compose.ui.layout.ContentScale.Fit,
                filterQuality = androidx.compose.ui.graphics.FilterQuality.None,
            )
        } else {
            Text("生成二维码…", color = Color(0xFF444444), fontSize = 14.sp)
        }
    }
}

private fun pairingSummary(request: PairingRequest, kb: Int = (request.config.toByteArray(Charsets.UTF_8).size / 1024).coerceAtLeast(1)): String = when (request.kind) {
    PairingPayloadKind.URL -> request.config
    PairingPayloadKind.FILE -> "${request.fileName.ifBlank { "未命名文件" }}（$kb KB）"
    PairingPayloadKind.JSON -> "JSON 配置文本（$kb KB）"
    PairingPayloadKind.REMOTE_AUTH -> "来自 ${request.sourceAddress} 的遥控授权请求，允许后该设备可直接遥控、搜片与推流（推配置仍需确认）"
}

@Composable private fun PairingDialog(
    model: AppModel,
    server: PairingServer,
    running: Boolean,
    address: String,
    port: Int,
    failure: String,
    lastClient: String,
    requests: List<PairingRequest>,
    onRefreshRequests: () -> Unit,
    requestLan: () -> Unit,
    onKeepBackground: () -> Unit,
    onStopService: () -> Unit,
) {
    val keepFocus = remember { FocusRequester() }
    val firstConfirmFocus = remember { FocusRequester() }
    val pairingUrl = remember(address, port) { if (address.isNotBlank() && port > 0) pairingLanHint(address, port) else "" }
    val display = LocalTvDisplay.current
    TvDialog(onDismissRequest = onKeepBackground) {
        TvGlassDialogSurface(Modifier.fillMaxWidth(0.82f).widthIn(max = 920.dp).heightIn(max = 620.dp)) {
            BoxWithConstraints(Modifier.fillMaxWidth().padding(24.dp)) {
                val stacked = maxWidth < 600.dp
                val qrSize = if (display.compactHeight || stacked) 160.dp else 206.dp
                Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text("手机扫码远程助手", color = Ink, fontSize = 22.sp, fontWeight = FontWeight.SemiBold)
                        if (failure.isBlank() && running && port > 0) {
                            TvBadgePill(
                                if (lastClient.isNotBlank()) "● 已连接 · 后台保活就绪" else "● 服务运行中 · 免码直连",
                                tint = Success,
                                solidTint = true,
                            )
                        }
                        Spacer(Modifier.weight(1f))
                        if (pairingUrl.isNotBlank()) {
                            TvBadgePill(pairingUrl, tint = Amber, solidTint = true)
                        }
                    }
                    if (failure.isNotBlank()) {
                        StatusPanel(failure, failed = true)
                        TvAction("局域网访问权限", primary = true, onClick = requestLan)
                    } else {
                        @Composable fun qrPane(paneModifier: Modifier) {
                            Column(paneModifier, horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                if (pairingUrl.isNotBlank()) {
                                    PairingQrCodeCard(pairingUrl, sizeDp = qrSize)
                                    Text("微信 / 浏览器扫码直连 · 免输配对码", color = Muted, fontSize = 14.sp)
                                } else {
                                    StatusPanel("当前网络没有局域网地址，请连接 Wi-Fi 或网线后重试", failed = true)
                                }
                            }
                        }
                        @Composable fun infoAndQueuePane(paneModifier: Modifier) {
                            Column(paneModifier, verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                TvSurfaceCard(focused = false, modifier = Modifier.fillMaxWidth(), cornerRadius = 12.dp) {
                                    Row(
                                        Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                    ) {
                                        Text(
                                            if (lastClient.isNotBlank()) "已连接设备：$lastClient" else "等待手机扫码连接（同一局域网即连）",
                                            color = Ink,
                                            fontSize = 14.sp,
                                            fontWeight = FontWeight.Medium,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.weight(1f),
                                        )
                                        if (lastClient.isNotBlank()) {
                                            TvBadgePill("实时在线", tint = Success, solidTint = true)
                                        }
                                    }
                                }
                                TvSurfaceCard(focused = false, modifier = Modifier.fillMaxWidth(), cornerRadius = 12.dp) {
                                    Column(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                        Text("支持能力：虚拟遥控 · 手机搜片 · 直链推流 · 推送配置", color = Ink, fontSize = 14.sp, fontWeight = FontWeight.Medium)
                                        Text("关闭本窗口后服务将继续在后台保活；首次遥控需在电视上允许该设备授权，此后本次会话可直接遥控与搜片。", color = Muted, fontSize = 12.sp, lineHeight = 17.sp)
                                    }
                                }
                                if (requests.isNotEmpty()) {
                                    LazyColumn(Modifier.fillMaxWidth().heightIn(max = 220.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                        itemsIndexed(requests, key = { _, it -> it.id }) { index, request ->
                                            TvSurfaceCard(focused = false, modifier = Modifier.fillMaxWidth(), cornerRadius = 12.dp) {
                                                Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                                        TvBadgePill(request.kind.label, tint = Amber, solidTint = true)
                                                        Text("来自 ${request.sourceAddress} · ${timeLabel(request.receivedAt)}", color = Muted, fontSize = 13.sp)
                                                    }
                                                    val summary = remember(request.id, request.config) { pairingSummary(request) }
                                                    Text(summary, color = Ink, fontSize = 14.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                                        TvAction(
                                                            if (request.kind == PairingPayloadKind.REMOTE_AUTH) "允许遥控" else "确认导入",
                                                            if (index == 0) Modifier.focusRequester(firstConfirmFocus) else Modifier,
                                                            primary = true,
                                                        ) {
                                                            val sessionNonce = server.nonce
                                                            val confirmed = server.takeRequest(request.id)
                                                            onRefreshRequests()
                                                            if (confirmed != null) {
                                                                onKeepBackground()
                                                                when (confirmed.kind) {
                                                                    PairingPayloadKind.REMOTE_AUTH -> {
                                                                        server.approveClient(confirmed.sourceAddress, sessionNonce)
                                                                        model.message("已允许设备 ${confirmed.sourceAddress} 遥控")
                                                                    }
                                                                    PairingPayloadKind.URL -> model.importUrl(confirmed.config)
                                                                    PairingPayloadKind.FILE -> model.importPairedFile(confirmed.fileName, confirmed.config)
                                                                    PairingPayloadKind.JSON -> model.importText(confirmed.config)
                                                                }
                                                            } else {
                                                                model.message("推送请求已过期或已处理，请重新提交")
                                                            }
                                                        }
                                                        TvAction("拒绝") {
                                                            server.rejectRequest(request.id)
                                                            onRefreshRequests()
                                                        }
                                                    }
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
                                infoAndQueuePane(Modifier.fillMaxWidth())
                            }
                        } else {
                            Row(Modifier.fillMaxWidth().weight(1f, fill = false), horizontalArrangement = Arrangement.spacedBy(24.dp), verticalAlignment = Alignment.CenterVertically) {
                                qrPane(Modifier.weight(0.38f))
                                infoAndQueuePane(Modifier.weight(0.62f))
                            }
                        }
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp, Alignment.End)) {
                        TvAction("停止远程服务", glyph = ActionGlyph.STOP, onClick = onStopService)
                        TvAction("后台保持运行（推荐）", Modifier.focusRequester(keepFocus), primary = requests.isEmpty(), showIcon = false, onClick = onKeepBackground)
                    }
                }
            }
        }
        LaunchedEffect(requests.firstOrNull()?.id) {
            withFrameNanos { }
            if (requests.isNotEmpty()) runCatching { firstConfirmFocus.requestFocus() }
            else runCatching { keepFocus.requestFocus() }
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
        val progress = watchProgress(history.position, history.duration)
        Row(modifier, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            if (!display.largeText && !display.lowPower && history.media.poster.isNotBlank()) {
                val context = LocalContext.current
                val request = remember(context, history.media.poster) {
                    buildPosterImageRequest(context, history.media.poster, 320, 180)
                }
                Box(Modifier.width(164.dp).aspectRatio(16f / 9f).clip(RoundedCornerShape(10.dp)).background(Color(0xFF14110E))) {
                    AsyncImage(request, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
                    if (progress != null) {
                        Box(Modifier.align(Alignment.BottomStart).fillMaxWidth().height(4.dp).background(Color.Black.copy(alpha = 0.65f))) {
                            val visibleProgress = if (progress > 0f) progress.coerceAtLeast(0.04f) else 0f
                            if (visibleProgress > 0f) Box(Modifier.fillMaxWidth(visibleProgress).fillMaxHeight().background(Amber))
                        }
                    }
                }
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(history.media.title, color = Ink, fontSize = 24.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text("继续上次播放 · ${history.episode}", color = Muted, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (history.duration > 0) Text("${timeLabel(history.position)} / ${timeLabel(history.duration)}", color = Amber, fontSize = 14.sp, fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace)
            }
        }
    }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("首页", color = Ink, fontSize = 24.sp, fontWeight = FontWeight.SemiBold)
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            @Composable fun heroBody() {
                // Keep the same focusable buttons mounted when the history query finishes.
                if (maxWidth >= 744.dp && !display.largeText) Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                    if (recent != null) summary(recent, Modifier.weight(1f))
                    actions()
                } else Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    if (recent != null) summary(recent, Modifier.fillMaxWidth())
                    actions()
                }
            }
            if (recent != null) {
                TvSurfaceCard(focused = false, modifier = Modifier.fillMaxWidth(), cornerRadius = 14.dp) {
                    Box(Modifier.fillMaxWidth().padding(14.dp)) { heroBody() }
                }
            } else {
                heroBody()
            }
        }
    }
}

/** 独立轻提示浮层叶子：隔离自动消失定时器引起的父级 FreedeskApp 重组。 */
@Composable
private fun FloatingToastOverlay(message: String, suppressed: Boolean, modifier: Modifier = Modifier) {
    var toastText by remember { mutableStateOf("") }
    LaunchedEffect(message, suppressed) {
        if (!suppressed && shouldShowFloatingToast(message)) {
            toastText = message
            kotlinx.coroutines.delay(FLOATING_TOAST_DURATION_MS)
            toastText = ""
        } else {
            toastText = ""
        }
    }
    if (!suppressed && toastText.isNotBlank()) {
        Row(
            modifier
                .padding(top = 4.dp, end = 4.dp)
                .widthIn(max = 680.dp)
                .clip(RoundedCornerShape(12.dp))
                .background(Color(0xE6241C14))
                .border(1.dp, Color(0x66E5B358), RoundedCornerShape(12.dp))
                .padding(horizontal = 14.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            ActionIcon(ActionGlyph.INFO, Amber, Modifier.size(16.dp))
            TvLabel(toastText, color = Amber, fontSize = 14.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable private fun MediaGrid(media: StableList<Media>, modifier: Modifier, showImages: Boolean, restoreAnchor: String = "", restoreIndex: Int = -1, routeKey: String = "", restoreTrigger: Int = 0, onRestoreFinished: () -> Unit = {}, leftRailFocus: FocusRequester? = null, onColumns: (Int) -> Unit = {}, onNearEnd: () -> Unit = {}, onFocused: (String, Int) -> Unit = { _, _ -> }, open: (Media, Int) -> Unit) {
    key(routeKey) {
        val grid = rememberLazyGridState()
        val restoreFocus = remember { FocusRequester() }
        val inputMode = LocalInputModeManager.current.inputMode
        val latestRestoreFinished by rememberUpdatedState(onRestoreFinished)
        val uniqueMedia = remember(media) { media.distinctBy { it.id } }
        var consumedRestoreTrigger by remember { mutableIntStateOf(restoreTrigger) }
        val detailReturnPending = restoreTrigger > consumedRestoreTrigger
        val targetIndex = remember(uniqueMedia, restoreAnchor, restoreIndex, detailReturnPending) {
            val anchorIndex = if (restoreAnchor.isEmpty()) -1 else uniqueMedia.indexOfFirst { it.id == restoreAnchor }
            val resolved = if (anchorIndex >= 0) anchorIndex else restoreIndex.coerceAtMost(uniqueMedia.lastIndex)
            if (resolved >= 0) resolved else if (detailReturnPending && uniqueMedia.isNotEmpty()) 0 else -1
        }
        val targetId = uniqueMedia.getOrNull(targetIndex)?.id
        var pendingRestore by remember(restoreAnchor, restoreIndex, restoreTrigger) {
            mutableStateOf(detailReturnPending || restoreAnchor.isNotBlank() || restoreIndex >= 0)
        }
        LaunchedEffect(restoreTrigger, restoreAnchor, restoreIndex, inputMode, uniqueMedia.isEmpty()) {
            val fromDetail = restoreTrigger > consumedRestoreTrigger
            if (pendingRestore && targetIndex >= 0) {
                if (grid.layoutInfo.visibleItemsInfo.none { it.key == targetId }) grid.scrollToItem(targetIndex)
                withFrameNanos { }
                // 详情页返回（fromDetail）无论当前 InputMode 均强制回焦到原海报卡片，防止焦点跌落至侧边栏。
                val allowFocus = fromDetail || inputMode == InputMode.Keyboard
                if (allowFocus && runCatching { restoreFocus.requestFocus() }.getOrDefault(false)) {
                    pendingRestore = false
                    if (fromDetail) {
                        consumedRestoreTrigger = restoreTrigger
                        latestRestoreFinished()
                    }
                } else if (fromDetail) {
                    withFrameNanos { }
                    runCatching { restoreFocus.requestFocus() }
                    pendingRestore = false
                    consumedRestoreTrigger = restoreTrigger
                    latestRestoreFinished()
                }
            } else if (fromDetail && uniqueMedia.isEmpty()) {
                consumedRestoreTrigger = restoreTrigger
                latestRestoreFinished()
            }
        }
        val display = LocalTvDisplay.current
        val densePosterWall = display.posterWall && (display.denseTv || display.compactWideLayout)
        val baseCardWidth = if (densePosterWall) DENSE_POSTER_MIN_WIDTH else if (display.posterWall) 156f else 280f
        val cardWidth = televisionCardWidth(baseCardWidth, display.layoutTextScale).dp
        val latestOnColumns by rememberUpdatedState(onColumns)
        var resolvedColumns by remember { mutableIntStateOf(1) }
        LaunchedEffect(grid) {
            snapshotFlow { grid.layoutInfo.maxSpan }.collect { columns ->
                if (columns > 0) {
                    resolvedColumns = columns
                    latestOnColumns(columns)
                }
            }
        }
        val latestNearEnd by rememberUpdatedState(onNearEnd)
        val nearEnd by remember(uniqueMedia, grid) { derivedStateOf {
            val layout = grid.layoutInfo
            val lastVisible = layout.visibleItemsInfo.lastOrNull()
            val cols = layout.maxSpan.coerceAtLeast(1)
            // 严禁首屏刚加载且未滚动时自动追页连发多页请求；仅当用户已向下滚动并接近最后一行时才静默续页。
            grid.firstVisibleItemIndex > 0 && uniqueMedia.isNotEmpty() && lastVisible != null && lastVisible.index >= uniqueMedia.size - cols
        } }
        LaunchedEffect(nearEnd, uniqueMedia.size) { if (nearEnd) latestNearEnd() }
        @Composable fun catalogGrid(columns: GridCells, gridModifier: Modifier) {
            LazyVerticalGrid(columns, gridModifier, state = grid,
                contentPadding = if (display.denseTv || display.compactWideLayout) PaddingValues(horizontal = 10.dp, vertical = DENSE_POSTER_GRID_VERTICAL_PADDING.dp) else PaddingValues(12.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(DENSE_POSTER_GRID_GAP.dp)) {
                itemsIndexed(uniqueMedia, key = { _, item -> item.id }) { index, item ->
                    val isFirstCol = resolvedColumns > 0 && index % resolvedColumns == 0
                    MediaCard(item, showImages,
                        Modifier.fillMaxWidth().onFocusChanged {
                            if (it.isFocused) {
                                onFocused(item.id, index)
                                val cols = grid.layoutInfo.maxSpan.coerceAtLeast(1)
                                if (index >= cols && index >= uniqueMedia.size - cols) latestNearEnd()
                            }
                        }
                            .then(if (leftRailFocus != null && isFirstCol) Modifier.focusProperties { left = leftRailFocus } else Modifier)
                            .then(if (item.id == targetId) Modifier.focusRequester(restoreFocus) else Modifier),
                        poster = display.posterWall) { open(item, index) }
                }
            }
        }
        BoxWithConstraints(modifier.fillMaxSize()) {
            val columns = when {
                densePosterWall && maxWidth >= 1020.dp -> TvGridColumns(160.dp, 6)
                display.posterWall -> {
                    val targetMinWidth = when {
                        display.compactHeight -> 144.dp
                        maxWidth < 520.dp -> 124.dp
                        else -> maxOf(cardWidth, 156.dp)
                    }
                    TvGridColumns(targetMinWidth, 6)
                }
                else -> GridCells.Adaptive(cardWidth.coerceAtMost((maxWidth - 24.dp).coerceAtLeast(180.dp)))
            }
            catalogGrid(columns, Modifier.fillMaxSize())
        }
    }
}
@Composable private fun SearchDualPaneResults(
    state: AppState,
    selectedSourceId: String,
    onSelectSource: (String) -> Unit,
    restoreTrigger: Int,
    onRestoreFinished: () -> Unit,
    leftRailFocus: FocusRequester,
    modifier: Modifier,
    onFocused: (String, Int) -> Unit,
    open: (Media, Int) -> Unit,
) {
    val scope = rememberCoroutineScope()
    val groups = remember(state.items) { (state.items as? GroupedSearchResults)?.bySource ?: state.items.groupBy { it.sourceId } }
    val countsBySource = remember(groups) { groups.mapValues { it.value.size } }
    val sourceNameMap = remember(state.searchStatuses) {
        state.searchStatuses.associate { it.sourceId to cleanSourceTitleForDisplay(it.name) }
    }
    var lockedSourceOrder by remember(state.searchText) { mutableStateOf<List<String>>(emptyList()) }
    val hitSources = remember(state.searchStatuses, countsBySource, lockedSourceOrder) {
        SearchEnhancements.orderSearchHitSources(
            statuses = state.searchStatuses,
            countsBySource = countsBySource,
            previousOrder = lockedSourceOrder,
            preserveExistingOrder = lockedSourceOrder.isNotEmpty(),
        )
    }
    LaunchedEffect(hitSources) {
        val nextIds = hitSources.map { it.sourceId }
        if (nextIds != lockedSourceOrder) lockedSourceOrder = nextIds
    }
    val effectiveSourceId = if (selectedSourceId.isBlank() || hitSources.none { it.sourceId == selectedSourceId }) "" else selectedSourceId
    val allAggregated = remember(state.items, hitSources, groups, sourceNameMap) {
        val seen = HashSet<String>(state.items.size)
        val ordered = ArrayList<Media>(state.items.size)
        hitSources.forEach { st ->
            val srcTag = sourceNameMap[st.sourceId].orEmpty()
            groups[st.sourceId].orEmpty().forEach { item ->
                if (seen.add(item.id)) {
                    val mergedRemark = listOf(srcTag, item.remark.trim()).filter { it.isNotBlank() }.distinct().joinToString(" · ")
                    ordered += item.copy(remark = mergedRemark)
                }
            }
        }
        if (ordered.isEmpty()) state.items.distinctBy { it.id } else ordered
    }
    val activeItems = remember(effectiveSourceId, allAggregated, groups) {
        if (effectiveSourceId.isBlank()) allAggregated
        else groups[effectiveSourceId].orEmpty().distinctBy { it.id }
    }
    var pendingHoverSourceId by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(pendingHoverSourceId) {
        val target = pendingHoverSourceId ?: return@LaunchedEffect
        kotlinx.coroutines.delay(80L)
        if (target != selectedSourceId) onSelectSource(target)
    }
    val grid = rememberLazyGridState()
    val sourceListState = rememberLazyListState()
    val sourceRequesters = remember { mutableMapOf<String, FocusRequester>() }
    fun sourceRequester(key: String): FocusRequester = sourceRequesters.getOrPut(key) { FocusRequester() }
    val rightGridFocus = remember { FocusRequester() }
    val restoreCardFocus = remember { FocusRequester() }
    val latestRestoreFinished by rememberUpdatedState(onRestoreFinished)
    // 一次性消费详情返回触发计数，严禁将 targetId 放入恢复协程依赖，避免切子源时误将焦点抢去右侧网格。
    var consumedRestoreTrigger by remember { mutableIntStateOf(restoreTrigger) }
    val detailReturnPending = restoreTrigger > consumedRestoreTrigger
    val targetIndex = remember(activeItems, state.catalogAnchor, state.catalogAnchorIndex, detailReturnPending) {
        val byId = if (state.catalogAnchor.isBlank()) -1 else activeItems.indexOfFirst { it.id == state.catalogAnchor }
        if (byId >= 0) byId else if (detailReturnPending && activeItems.isNotEmpty()) state.catalogAnchorIndex.coerceIn(0, activeItems.lastIndex) else -1
    }
    val targetId = activeItems.getOrNull(targetIndex)?.id
    LaunchedEffect(effectiveSourceId) {
        if (!detailReturnPending && grid.firstVisibleItemIndex > 0) {
            grid.scrollToItem(0)
        }
    }
    LaunchedEffect(restoreTrigger) {
        if (restoreTrigger > consumedRestoreTrigger) {
            consumedRestoreTrigger = restoreTrigger
            if (targetIndex >= 0 && targetId != null) {
                if (grid.layoutInfo.visibleItemsInfo.none { it.key == "$effectiveSourceId:$targetId" }) grid.scrollToItem(targetIndex)
                withFrameNanos { }
                runCatching { restoreCardFocus.requestFocus() }
            }
            latestRestoreFinished()
        }
    }
    if (hitSources.isEmpty() && activeItems.isEmpty()) {
        TvSurfaceCard(focused = false, modifier = modifier.fillMaxWidth(), cornerRadius = 14.dp) {
            Box(Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
                Text(
                    if (state.busy) "正在向 ${state.searchStatuses.size} 个启用源并发搜索，命中结果后将立即呈现…" else "未找到相关影视结果，可更换关键词或点击上方「搜索源」检查已勾选来源",
                    color = Muted,
                    fontSize = 16.sp,
                )
            }
        }
        return
    }
    BoxWithConstraints(modifier.fillMaxSize()) {
    val leftPaneWidth = if (maxWidth < 640.dp) 136.dp else 192.dp
    Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        // 左侧：黑金拟态玻璃子源聚合栏（首项置顶「● 全部聚合」，上下移动即时预览，按 OK 选定后焦点依然保持在左栏子源）
        TvSurfaceCard(focused = false, modifier = Modifier.width(leftPaneWidth).fillMaxHeight(), cornerRadius = 14.dp) {
            LazyColumn(
                state = sourceListState,
                modifier = Modifier.fillMaxSize().focusGroup(),
                contentPadding = PaddingValues(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                item(key = "__ALL__") {
                    val active = effectiveSourceId.isBlank()
                    val req = sourceRequester("__ALL__")
                    TvAction(
                        text = if (active) "● 全部聚合" else "全部聚合",
                        modifier = Modifier.fillMaxWidth()
                            .focusRequester(req)
                            .onFocusChanged { if (it.isFocused) pendingHoverSourceId = "" }
                            .focusProperties {
                                left = leftRailFocus
                                right = rightGridFocus
                            },
                        selected = active,
                        categoryChip = true,
                        showIcon = false,
                        endLabel = "${allAggregated.size}",
                        contentAlignment = Alignment.CenterStart,
                    ) {
                        pendingHoverSourceId = null
                        onSelectSource("")
                        scope.launch {
                            if (grid.firstVisibleItemIndex > 0) grid.scrollToItem(0)
                            runCatching { req.requestFocus() }
                        }
                    }
                }
                items(hitSources, key = { it.sourceId }) { st ->
                    val active = effectiveSourceId == st.sourceId
                    val clean = sourceNameMap[st.sourceId].orEmpty().ifBlank { st.name }
                    val count = groups[st.sourceId].orEmpty().size
                    val req = sourceRequester(st.sourceId)
                    TvAction(
                        text = if (active) "● $clean" else clean,
                        modifier = Modifier.fillMaxWidth()
                            .focusRequester(req)
                            .onFocusChanged { if (it.isFocused) pendingHoverSourceId = st.sourceId }
                            .focusProperties {
                                left = leftRailFocus
                                right = rightGridFocus
                            },
                        selected = active,
                        categoryChip = true,
                        showIcon = false,
                        endLabel = "$count",
                        contentAlignment = Alignment.CenterStart,
                    ) {
                        pendingHoverSourceId = null
                        onSelectSource(st.sourceId)
                        scope.launch {
                            if (grid.firstVisibleItemIndex > 0) grid.scrollToItem(0)
                            runCatching { req.requestFocus() }
                        }
                    }
                }
            }
        }
        // 右侧：5 列 2:3 竖向海报矩形网格（适配 1080P TV 逻辑宽度，一屏完整呈现 5 列 × 2 行海报）
        BoxWithConstraints(Modifier.weight(1f).fillMaxHeight().focusRequester(rightGridFocus).focusGroup()) {
            val cols = when {
                maxWidth >= 560.dp -> 5
                maxWidth >= 430.dp -> 4
                maxWidth >= 320.dp -> 3
                else -> 2
            }
            val backToSelectedSource = sourceRequester(effectiveSourceId.ifBlank { "__ALL__" })
            LazyVerticalGrid(
                columns = GridCells.Fixed(cols),
                state = grid,
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                itemsIndexed(activeItems, key = { _, item -> "$effectiveSourceId:${item.id}" }) { index, media ->
                    val isFirstCol = index % cols == 0
                    MediaCard(
                        media = media,
                        showImages = true,
                        modifier = Modifier.fillMaxWidth()
                            .onFocusChanged { if (it.isFocused) onFocused(media.id, index) }
                            .then(if (isFirstCol) Modifier.focusProperties { left = backToSelectedSource } else Modifier)
                            .then(if (media.id == targetId || (targetId == null && index == 0)) Modifier.focusRequester(restoreCardFocus) else Modifier),
                        poster = true,
                        uniformHeight = true,
                    ) {
                        open(media, index)
                    }
                }
            }
        }
    }
    }
}
@Composable internal fun MediaCard(media: Media, showImages: Boolean, modifier: Modifier = Modifier,
    poster: Boolean = false, history: History? = null, librarySlotRatio: Float? = null,
    uniformHeight: Boolean = false, frameless: Boolean = false,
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
        .clip(TvCardShape)
        .background(
            if (frameless) palette.transparentBrush
            else if (display.lowPower) palette.surfaceSolidBrush
            else palette.surfaceCardBrush
        )
        .drawWithContent {
            val active = focusedState.value && windowInfo.isWindowFocused
            val radius = 12.dp.toPx()
            if (active) {
                drawRoundRect(
                    brush = if (display.lowPower) palette.focusedSolidBrush else palette.focusedCardBrush,
                    cornerRadius = CornerRadius(radius, radius),
                )
            }
            drawContent()
            if (!frameless || active) {
                val strokePx = (if (active) 2.8.dp else 1.2.dp).toPx()
                val inset = strokePx / 2f
                drawRoundRect(
                    brush = if (active) palette.focusRimBrush else palette.subtleRimBrush,
                    topLeft = Offset(inset, inset),
                    size = Size(size.width - strokePx, size.height - strokePx),
                    cornerRadius = CornerRadius(radius, radius),
                    style = Stroke(width = strokePx),
                )
            }
        }
        .clickable(interactionSource = interaction, indication = null, role = Role.Button, onClick = open)
    @Composable fun artwork(modifier: Modifier) {
        val isLive = media.domain == "live"
        // 仅对透明底直播台标监听 onSuccess 隐藏默认占位图标；不透明影视/音乐海报加载后自然覆盖底图，消除进页 12-18 次二次重组风暴。
        var liveLogoLoaded by remember(media.id, media.poster, showImages) { mutableStateOf(false) }
        val isLiveLight = isLive && !palette.isDark
        val artworkBg = when {
            isLiveLight -> Color(0xFF334155).copy(alpha = 0.88f)
            !palette.isDark -> palette.outline.copy(alpha = 0.26f)
            else -> Raised.copy(alpha = 0.72f)
        }
        val placeholderTint = if (isLiveLight) Color.White.copy(alpha = 0.82f) else Muted
        Box(modifier.then(artworkModifier).background(artworkBg, TvPillShape8).clip(TvPillShape8), contentAlignment = Alignment.Center) {
            if (!isLive || !liveLogoLoaded) {
                ActionIcon(if (media.domain == "music") ActionGlyph.MUSIC else if (isLive) ActionGlyph.LIVE else ActionGlyph.FILM, placeholderTint)
            }
            if (showImages && media.poster.isNotBlank()) {
                val width = if (display.lowPower) 128 else if (poster && !landscape) 192 else 384
                val height = when { landscape -> width * 9 / 16; media.domain == "music" -> width; else -> width * 3 / 2 }
                val request = remember(context, media.poster, width, height) {
                    buildPosterImageRequest(context, media.poster, width, height)
                }
                AsyncImage(
                    model = request,
                    contentDescription = null,
                    modifier = Modifier.fillMaxSize().padding(if (isLive) 8.dp else 0.dp),
                    contentScale = if (isLive) ContentScale.Fit else ContentScale.Crop,
                    onSuccess = if (isLive) ({ liveLogoLoaded = true }) else null,
                )
            }
        }
    }
    @Composable fun information() {
        val titleLines = if (uniformHeight || (densePoster && history != null)) 1 else 2
        TvLabel(media.title, color = Ink, fontSize = (if (densePoster) 15 else 17).sp,
            lineHeight = if (densePoster) 19.sp else 21.sp, maxLines = titleLines,
            overflow = TextOverflow.Ellipsis)
        val subtitle = remember(history?.episode, history?.position, media.vodYear, media.remark) {
            history?.let { "${it.episode} · ${timeLabel(it.position)}" } ?: listOf(media.vodYear, media.remark).filter { it.isNotBlank() }.joinToString(" · ")
        }
        if ((uniformHeight || densePoster) && history != null) Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
            TvLabel(history.episode.ifBlank { "继续观看" }, color = Muted, fontSize = 13.sp, modifier = Modifier.weight(1f), lineHeight = 16.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            TvLabel(timeLabel(history.position), color = Muted, fontSize = 13.sp, lineHeight = 16.sp, maxLines = 1)
        } else if (subtitle.isNotBlank() || uniformHeight) {
            TvLabel(subtitle.ifBlank { " " }, color = Muted, fontSize = (if (densePoster) 13 else 14).sp, lineHeight = 16.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        if (progress != null) Box(Modifier.fillMaxWidth().height(3.5.dp).clip(RoundedCornerShape(2.dp)).background(ControlOutline.copy(alpha = 0.65f))) {
            val visibleProgress = if (progress > 0f) progress.coerceAtLeast(0.04f) else 0f
            if (visibleProgress > 0f) Box(Modifier.fillMaxWidth(visibleProgress).fillMaxHeight().background(Amber))
        }
    }
    // 卡片内海报左、顶、右统一采用等宽小间距，避免紧凑模式下顶边贴框、左右偏宽的不对称感
    val cardInset = (if (densePoster) 8 else 9).dp
    if (poster) Column(
        target.padding(start = cardInset, top = cardInset, end = cardInset, bottom = (if (densePoster) 7 else 9).dp),
        verticalArrangement = Arrangement.spacedBy((if (densePoster) 5 else 8).dp),
    ) {
        val artRatio = if (landscape) 16f / 9f else if (media.domain == "music") 1f else 2f / 3f
        val portraitWidth = Modifier.align(Alignment.CenterHorizontally)
            .then(if (display.largeText) Modifier.widthIn(max = 192.dp) else Modifier)
            .fillMaxWidth()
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
    TvDialog(close) {
        TvGlassDialogSurface(Modifier.widthIn(max = 660.dp).heightIn(max = 620.dp)) {
        Column(Modifier.fillMaxWidth().padding(24.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Text(title, color = Ink, fontSize = 25.sp, fontWeight = FontWeight.SemiBold)
            Column(Modifier.weight(1f, fill = false).verticalScroll(scroll), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            if (error.isNotBlank()) Text(error, color = ErrorText, modifier = Modifier.focusRequester(errorFocus).onFocusChanged { errorFocused = it.isFocused }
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
            FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) { TvAction(action, Modifier.focusRequester(readFocus), primary = true) { confirm(value) }; TvAction("取消", onClick = close) }
        }
        }
    }
    LaunchedEffect(Unit) { focus.requestFocus() }
}



