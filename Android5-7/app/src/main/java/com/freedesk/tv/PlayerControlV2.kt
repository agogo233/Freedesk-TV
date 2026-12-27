package com.freedesk.tv

import android.net.TrafficStats
import android.os.Process
import androidx.annotation.OptIn
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import androidx.tv.material3.Text
import kotlinx.coroutines.delay
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

internal enum class PlaybackAspectMode(val key: String, val label: String) {
    FIT("FIT", "适应"),
    ZOOM("ZOOM", "满屏裁切"),
    RATIO_16_9("RATIO_16_9", "16:9"),
    RATIO_4_3("RATIO_4_3", "4:3"),
    FILL("FILL", "拉伸填充"),
    ORIGINAL("ORIGINAL", "原始"),
    ;

    companion object {
        fun fromKey(key: String?): PlaybackAspectMode =
            entries.firstOrNull { it.key.equals(key, ignoreCase = true) } ?: FIT
    }
}

internal enum class PlaybackBufferPreset(val key: String, val label: String, val summary: String) {
    FAST("FAST", "极速起播", "600ms · 32M"),
    BALANCED("BALANCED", "均衡缓冲", "1.0s · 64M"),
    LARGE("LARGE", "大缓冲 128M", "2.5s · 128M"),
    ;

    companion object {
        fun fromKey(key: String?): PlaybackBufferPreset =
            entries.firstOrNull { it.key.equals(key, ignoreCase = true) } ?: BALANCED
    }
}

@OptIn(UnstableApi::class)
internal fun applyPlaybackAspectMode(view: PlayerView, mode: PlaybackAspectMode) {
    val targetResize = when (mode) {
        PlaybackAspectMode.FIT -> AspectRatioFrameLayout.RESIZE_MODE_FIT
        PlaybackAspectMode.ZOOM -> AspectRatioFrameLayout.RESIZE_MODE_ZOOM
        PlaybackAspectMode.RATIO_16_9 -> AspectRatioFrameLayout.RESIZE_MODE_FILL
        PlaybackAspectMode.RATIO_4_3 -> AspectRatioFrameLayout.RESIZE_MODE_FILL
        PlaybackAspectMode.FILL -> AspectRatioFrameLayout.RESIZE_MODE_FILL
        PlaybackAspectMode.ORIGINAL -> AspectRatioFrameLayout.RESIZE_MODE_FIT
    }
    if (view.resizeMode != targetResize) {
        view.resizeMode = targetResize
    }
}

internal fun aspectModeContainerModifier(mode: PlaybackAspectMode): Modifier = when (mode) {
    PlaybackAspectMode.RATIO_16_9 -> Modifier.fillMaxHeight().aspectRatio(16f / 9f, matchHeightConstraintsFirst = true)
    PlaybackAspectMode.RATIO_4_3 -> Modifier.fillMaxHeight().aspectRatio(4f / 3f, matchHeightConstraintsFirst = true)
    PlaybackAspectMode.ORIGINAL -> Modifier.fillMaxSize(0.88f)
    else -> Modifier.fillMaxSize()
}

internal fun formatNetworkSpeedLabel(bytesPerSec: Long): String {
    if (bytesPerSec <= 0L) return "0 KB/s"
    val kib = bytesPerSec / 1024.0
    return if (kib >= 1024.0) {
        String.format(Locale.US, "%.1f MB/s", kib / 1024.0)
    } else {
        "${kib.toInt().coerceAtLeast(1)} KB/s"
    }
}

internal fun formatClockHm(nowMs: Long = System.currentTimeMillis()): String =
    SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(nowMs))

/**
 * 仅在 [active] 为 true 时按 1000ms 节流采样本应用实时下载速率与系统时钟。
 * 当控条隐藏且用户未开启微 HUD（默认全关）时，完全不启动协程，保持静置 0 帧零开销。
 */
@Composable
internal fun rememberPlayerTelemetry(active: Boolean): Pair<String, String> {
    var speedLabel by remember { mutableStateOf("") }
    var clockLabel by remember { mutableStateOf(formatClockHm()) }
    LaunchedEffect(active) {
        if (!active) return@LaunchedEffect
        val uid = Process.myUid()
        var lastBytes = TrafficStats.getUidRxBytes(uid)
        var lastAt = android.os.SystemClock.elapsedRealtime()
        clockLabel = formatClockHm()
        while (true) {
            delay(1_000L)
            val nowBytes = TrafficStats.getUidRxBytes(uid)
            val nowAt = android.os.SystemClock.elapsedRealtime()
            val dt = (nowAt - lastAt).coerceAtLeast(1L)
            if (lastBytes != TrafficStats.UNSUPPORTED.toLong() && nowBytes != TrafficStats.UNSUPPORTED.toLong() && nowBytes >= lastBytes) {
                val bps = (nowBytes - lastBytes) * 1000L / dt
                speedLabel = formatNetworkSpeedLabel(bps)
            }
            lastBytes = nowBytes
            lastAt = nowAt
            clockLabel = formatClockHm()
        }
    }
    return speedLabel to clockLabel
}

/** 对应概念图 01 / 06 顶部双微透暖烟玻璃胶囊（左：标题/线路/画质/音频徽章；右：网速/缓冲/时钟）。 */
@Composable
internal fun PlayerTopGlassCapsules(
    visible: Boolean,
    title: String,
    subtitle: String,
    videoBadge: String,
    audioBadge: String,
    live: Boolean,
    speedLabel: String,
    bufferedAheadSec: Long,
    clockLabel: String,
    safeInset: Int,
    modifier: Modifier = Modifier,
    onBack: (() -> Unit)? = null,
) {
    val static = LocalReduceMotion.current
    val glassBg = remember {
        Brush.linearGradient(listOf(Color(0xB8302820), Color(0x9E181410)))
    }
    val glassRim = Color(0x3DFFF3D1)

    AnimatedVisibility(
        visible = visible,
        modifier = modifier.fillMaxWidth(),
        enter = if (static) EnterTransition.None else fadeIn(tween(140)),
        exit = if (static) ExitTransition.None else fadeOut(tween(100)),
    ) {
        val horizontalPad = (24 + safeInset).dp
        val topPad = (18 + safeInset).dp
        Box(
            Modifier
                .fillMaxWidth()
                .background(Brush.verticalGradient(listOf(Color(0xC00E0B08), Color(0x400E0B08), Color.Transparent)))
                .padding(start = horizontalPad, end = horizontalPad, top = topPad, bottom = 22.dp),
        ) {
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                // 左胶囊：触屏返回按钮 + 片名、集数/线路、4K/LIVE 与音频徽章
                Row(
                    Modifier
                        .weight(1f, fill = false)
                        .clip(RoundedCornerShape(16.dp))
                        .background(glassBg)
                        .border(1.dp, glassRim, RoundedCornerShape(16.dp))
                        .padding(horizontal = if (onBack != null) 12.dp else 16.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    if (onBack != null) {
                        val backInteraction = remember { MutableInteractionSource() }
                        Box(
                            Modifier
                                .size(38.dp)
                                .clip(RoundedCornerShape(10.dp))
                                .background(Color(0x28FFF8E8))
                                .border(1.dp, Color(0x45FFF3D1), RoundedCornerShape(10.dp))
                                .focusProperties { canFocus = false }
                                .clickable(interactionSource = backInteraction, indication = null, role = Role.Button, onClick = onBack),
                            contentAlignment = Alignment.Center,
                        ) {
                            ActionIcon(ActionGlyph.BACK, Color(0xFFFAF6EE), Modifier.size(20.dp))
                        }
                    }
                    Column(Modifier.weight(1f, fill = false)) {
                        Text(
                            title,
                            color = Color(0xFFFAF6EE),
                            fontSize = 20.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        if (subtitle.isNotBlank()) {
                            Text(
                                subtitle,
                                color = Color(0xFFD7CBB8),
                                fontSize = 13.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                    if (live) {
                        CapsulePill("LIVE", Color(0x2E4AC48A), Color(0x7062E0A4), Color(0xFFA6F4CC))
                    }
                    if (videoBadge.isNotBlank()) {
                        CapsulePill(videoBadge, Color(0x33D8A24A), Color(0x7AE5B358), Color(0xFFF8DDA0))
                    }
                    if (audioBadge.isNotBlank()) {
                        CapsulePill(audioBadge, Color(0x1AFFF8E8), Color(0x38FFF3D1), Color(0xFFEAE1D3))
                    }
                }

                Spacer(Modifier.width(12.dp))

                // 右胶囊：实时网速 + 缓冲秒数 + 当前时间
                Row(
                    Modifier
                        .clip(RoundedCornerShape(16.dp))
                        .background(glassBg)
                        .border(1.dp, glassRim, RoundedCornerShape(16.dp))
                        .padding(horizontal = 15.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    if (speedLabel.isNotBlank()) {
                        Text("↓ $speedLabel", color = Color(0xFFF8DDA0), fontSize = 15.sp, fontWeight = FontWeight.Bold)
                        Box(Modifier.width(1.dp).height(14.dp).background(Color(0x38FFF3D1)))
                    }
                    if (!live && bufferedAheadSec > 0L) {
                        Text("已缓冲 ${bufferedAheadSec}s", color = Color(0xFFEFE6D8), fontSize = 14.sp)
                        Box(Modifier.width(1.dp).height(14.dp).background(Color(0x38FFF3D1)))
                    }
                    Text(clockLabel, color = Color(0xFFFAF6EE), fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                }
            }
        }
    }
}

@Composable
private fun CapsulePill(text: String, bg: Color, border: Color, ink: Color) {
    Text(
        text,
        Modifier
            .clip(RoundedCornerShape(999.dp))
            .background(bg)
            .border(1.dp, border, RoundedCornerShape(999.dp))
            .padding(horizontal = 9.dp, vertical = 3.dp),
        color = ink,
        fontSize = 12.sp,
        fontWeight = FontWeight.SemiBold,
        maxLines = 1,
    )
}

/** 对应概念图 02 可选纯净观影微 HUD（默认均关闭，仅在用户手动开启且控条隐藏时渲染）。 */
@Composable
internal fun BoxScope.PlayerHiddenMinimalHud(
    showSpeedHud: Boolean,
    showMiniProgress: Boolean,
    speedLabel: String,
    clockLabel: String,
    position: Long,
    duration: Long,
    safeInset: Int,
) {
    if (!showSpeedHud && !showMiniProgress) return
    if (showSpeedHud) {
        Row(
            Modifier
                .align(Alignment.TopEnd)
                .padding(top = (20 + safeInset).dp, end = (28 + safeInset).dp)
                .clip(RoundedCornerShape(12.dp))
                .background(Color(0x7014100C))
                .border(1.dp, Color(0x28FFF3D1), RoundedCornerShape(12.dp))
                .padding(horizontal = 12.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (speedLabel.isNotBlank()) {
                Text("↓ $speedLabel", color = Color(0xFFF8DDA0), fontSize = 13.sp, fontWeight = FontWeight.Bold)
                Box(Modifier.width(1.dp).height(12.dp).background(Color(0x33FFF3D1)))
            }
            Text(clockLabel, color = Color(0xE0F7F4EE), fontSize = 13.sp, fontWeight = FontWeight.Medium)
        }
    }
    if (showMiniProgress && duration > 0L) {
        val fraction = (position.toFloat() / duration.toFloat()).coerceIn(0f, 1f)
        Box(
            Modifier
                .align(Alignment.BottomStart)
                .fillMaxWidth()
                .height(4.dp)
                .background(Color(0x24FFF5E0)),
        ) {
            Box(
                Modifier
                    .fillMaxHeight()
                    .fillMaxWidth(fraction)
                    .background(Brush.horizontalGradient(listOf(Color(0xFFD89A32), Color(0xFFF8DDA0)))),
            )
        }
    }
}

/** 对应概念图 01 左下角 4 秒柔和自动跳过片头提示 Toast（按返回键撤销）。 */
@Composable
internal fun BoxScope.SkipIntroUndoToast(
    introMs: Long,
    visible: Boolean,
    controlsVisible: Boolean,
    safeInset: Int,
    onUndo: (() -> Unit)? = null,
) {
    val static = LocalReduceMotion.current
    val isTv = LocalTvDisplay.current.television
    val undoInteraction = remember { MutableInteractionSource() }
    AnimatedVisibility(
        visible = visible && introMs > 0L,
        modifier = Modifier
            .align(Alignment.BottomStart)
            .padding(
                start = (28 + safeInset).dp,
                bottom = (if (controlsVisible) 210 else 44 + safeInset).dp,
            ),
        enter = if (static) EnterTransition.None else fadeIn(tween(180)),
        exit = if (static) ExitTransition.None else fadeOut(tween(220)),
    ) {
        Row(
            Modifier
                .clip(RoundedCornerShape(14.dp))
                .background(Brush.horizontalGradient(listOf(Color(0xCC48361C), Color(0xBE241D16))))
                .border(1.dp, Color(0x7AF0B84B), RoundedCornerShape(14.dp))
                .then(
                    if (onUndo != null) Modifier.focusProperties { canFocus = false }
                        .clickable(interactionSource = undoInteraction, indication = null, role = Role.Button, onClick = onUndo)
                    else Modifier,
                )
                .padding(horizontal = 16.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Box(Modifier.size(8.dp).clip(CircleShape).background(Color(0xFFF0B84B)))
            Text(
                "已自动跳过片头 ${timeLabel(introMs)}（本剧已记忆）",
                color = Color(0xFFFAF2DF),
                fontSize = 15.sp,
                fontWeight = FontWeight.Medium,
            )
            Box(Modifier.width(1.dp).height(14.dp).background(Color(0x38FFF3D1)))
            Text(if (isTv) "按返回键撤销" else "轻点撤销", color = Color(0xFFD7CBB8), fontSize = 14.sp)
        }
    }
}

/** 对应概念图 04 左侧「片头 / 片尾跳过」右侧拟态玻璃抽屉。 */
@Composable
internal fun SkipIntroOutroDrawer(
    title: String,
    currentPositionMs: Long,
    durationMs: Long,
    onSyncWebDav: (() -> Unit)? = null,
    syncStatus: String = "",
    onClose: () -> Unit,
) {
    val revision by SkipMemoryStore.revision.collectAsState()
    val saved = remember(title, revision) { SkipMemoryStore.get(title) }
    val enabled = saved?.enabled ?: true
    val introMs = saved?.introMs ?: 0L
    val outroMs = saved?.outroMs ?: 0L
    val firstFocus = remember { FocusRequester() }

    fun update(newIntro: Long = introMs, newOutro: Long = outroMs, newEnabled: Boolean = enabled) {
        SkipMemoryStore.save(title, newIntro.coerceAtLeast(0L), newOutro.coerceAtLeast(0L), newEnabled)
    }

    TvSidePanel(onClose) {
        TvGlassDrawerSurface(Modifier.fillMaxSize()) {
            LazyColumn(
                Modifier.fillMaxSize().padding(22.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                item {
                    Column {
                        Text("片头 / 片尾跳过", fontSize = 24.sp, fontWeight = FontWeight.SemiBold, color = Ink)
                        Text("${SourceSearchScheduler.normalizeMediaTitle(title)} · 跨源同剧自动记忆", fontSize = 14.sp, color = Muted)
                    }
                }
                item {
                    TvAction(
                        if (enabled) "自动跳过片头与片尾：已开启" else "自动跳过片头与片尾：已关闭",
                        Modifier.fillMaxWidth().focusRequester(firstFocus),
                        selected = enabled,
                        contentAlignment = Alignment.CenterStart,
                    ) { update(newEnabled = !enabled) }
                }
                item {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("片头跳过时长：${if (introMs > 0L) timeLabel(introMs) else "未设置"}（当前播放 ${timeLabel(currentPositionMs)}）", color = Amber, fontSize = 15.sp, fontWeight = FontWeight.Medium)
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            TvAction("−15秒", showIcon = false, categoryChip = true) { update(newIntro = introMs - 15_000L) }
                            TvAction("+15秒", showIcon = false, categoryChip = true) { update(newIntro = introMs + 15_000L) }
                            TvAction("设为当前", primary = true, showIcon = false, categoryChip = true) {
                                update(newIntro = currentPositionMs.coerceIn(0L, 15 * 60_000L), newEnabled = true)
                            }
                            TvAction("清零", showIcon = false, categoryChip = true) { update(newIntro = 0L) }
                        }
                    }
                }
                item {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        val remainMs = if (durationMs > 0L) (durationMs - currentPositionMs).coerceAtLeast(0L) else 0L
                        Text("片尾跳过时长：${if (outroMs > 0L) timeLabel(outroMs) else "未设置"}（距结尾自动切下集）", color = Amber, fontSize = 15.sp, fontWeight = FontWeight.Medium)
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            TvAction("−15秒", showIcon = false, categoryChip = true) { update(newOutro = outroMs - 15_000L) }
                            TvAction("+15秒", showIcon = false, categoryChip = true) { update(newOutro = outroMs + 15_000L) }
                            TvAction("设为当前剩余", primary = true, showIcon = false, categoryChip = true, enabled = remainMs > 0L) {
                                update(newOutro = remainMs.coerceIn(0L, 15 * 60_000L), newEnabled = true)
                            }
                            TvAction("清零", showIcon = false, categoryChip = true) { update(newOutro = 0L) }
                        }
                    }
                }
                if (syncStatus.isNotBlank()) {
                    item { Text(syncStatus, color = Amber, fontSize = 14.sp, maxLines = 2) }
                }
                item {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        TvAction("清空本剧记忆") { SkipMemoryStore.clear(title) }
                        if (onSyncWebDav != null) {
                            TvAction("同步至 WebDAV 备份", selected = true) { onSyncWebDav() }
                        }
                        TvAction("完成", onClick = onClose)
                    }
                }
            }
        }
        LaunchedEffect(Unit) {
            withFrameNanos { }
            runCatching { firstFocus.requestFocus() }
        }
    }
}

/** 对应概念图 05 左侧「弹幕设置」完整抽屉（默认关闭，开启后实时调整区域/透明度/字号/速度与手动搜弹幕）。 */
@Composable
internal fun DanmakuSettingsDrawer(
    danmakuEnabled: Boolean,
    area: DanmakuArea,
    alphaPercent: Int,
    fontSizeSp: Int,
    speedPercent: Int,
    filterSpecial: Boolean,
    matchedSummary: String,
    searching: Boolean,
    onToggle: () -> Unit,
    onArea: (DanmakuArea) -> Unit,
    onAlpha: (Int) -> Unit,
    onFontSize: (Int) -> Unit,
    onSpeed: (Int) -> Unit,
    onToggleFilterSpecial: () -> Unit,
    onManualSearch: () -> Unit,
    onClose: () -> Unit,
) {
    val firstFocus = remember { FocusRequester() }
    TvSidePanel(onClose) {
        TvGlassDrawerSurface(Modifier.fillMaxSize()) {
            LazyColumn(
                Modifier.fillMaxSize().padding(22.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                item {
                    Column {
                        Text("弹幕设置", fontSize = 24.sp, fontWeight = FontWeight.SemiBold, color = Ink)
                        Text(
                            matchedSummary.ifBlank { "默认关闭保持纯净观影 · 关闭态零内存与渲染开销" },
                            fontSize = 14.sp,
                            color = Muted,
                            maxLines = 2,
                        )
                    }
                }
                item {
                    TvAction(
                        if (danmakuEnabled) "弹幕总开关：已开启" else "弹幕总开关：已关闭（默认）",
                        Modifier.fillMaxWidth().focusRequester(firstFocus),
                        selected = danmakuEnabled,
                        contentAlignment = Alignment.CenterStart,
                    ) { onToggle() }
                }
                item {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("显示区域（防遮挡人物与字幕）", color = Amber, fontSize = 15.sp, fontWeight = FontWeight.Medium)
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            DanmakuArea.entries.forEach { entry ->
                                val isCur = area == entry
                                TvAction(
                                    if (isCur) "✓ ${entry.label}" else entry.label,
                                    selected = isCur,
                                    showIcon = false,
                                    categoryChip = true,
                                ) { onArea(entry) }
                            }
                        }
                    }
                }
                item {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("不透明度（当前 ${alphaPercent}%）", color = Amber, fontSize = 15.sp, fontWeight = FontWeight.Medium)
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            listOf(50, 75, 90, 100).forEach { pct ->
                                val isCur = alphaPercent == pct
                                TvAction(
                                    if (isCur) "✓ ${pct}%" else "${pct}%",
                                    selected = isCur,
                                    showIcon = false,
                                    categoryChip = true,
                                ) { onAlpha(pct) }
                            }
                        }
                    }
                }
                item {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("字号与滚动速度", color = Amber, fontSize = 15.sp, fontWeight = FontWeight.Medium)
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            listOf(20 to "小", 24 to "中", 28 to "大").forEach { (spVal, label) ->
                                val isCur = fontSizeSp == spVal
                                TvAction(if (isCur) "✓ 字号$label" else "字号$label", selected = isCur, showIcon = false, categoryChip = true) { onFontSize(spVal) }
                            }
                            listOf(80 to "0.8×", 100 to "1.0×", 125 to "1.25×").forEach { (spd, label) ->
                                val isCur = speedPercent == spd
                                TvAction(if (isCur) "✓ $label" else label, selected = isCur, showIcon = false, categoryChip = true) { onSpeed(spd) }
                            }
                        }
                    }
                }
                item {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        TvAction(if (searching) "正在检索弹幕…" else "手动搜弹幕", primary = true, enabled = !searching) { onManualSearch() }
                        TvAction(if (filterSpecial) "✓ 屏蔽底部/彩色" else "屏蔽底部/彩色", selected = filterSpecial) { onToggleFilterSpecial() }
                        TvAction("返回播放", onClick = onClose)
                    }
                }
            }
        }
        LaunchedEffect(Unit) {
            withFrameNanos { }
            runCatching { firstFocus.requestFocus() }
        }
    }
}
