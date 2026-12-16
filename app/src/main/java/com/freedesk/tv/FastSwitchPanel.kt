package com.freedesk.tv

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Text
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock

internal data class FastSwitchCandidate(
    val media: Media,
    val source: Source,
    val latencyMs: Long,
    val qualityBadge: String,
    val isCurrent: Boolean,
)

private val EPISODE_NUMBER_REGEX = Regex("(?:第\\s*0*(\\d+)|[Ee]\\s*0*(\\d+)|\\b0*(\\d{1,4})\\b)")

internal fun inferFastSwitchBadge(media: Media, sourceName: String): String {
    val combined = "${media.title} ${media.remark} $sourceName".lowercase()
    return when {
        "iso" in combined || "原盘" in combined || "remux" in combined -> "4K 蓝光原盘"
        "4k" in combined && ("hdr" in combined || "杜比" in combined || "dv" in combined) -> "4K HDR"
        "4k" in combined || "2160" in combined || "原画" in combined -> "4K 原画"
        "1080" in combined || "蓝光" in combined || "bd" in combined -> "1080P"
        "webdav" in combined || "nas" in combined || "局域网" in combined -> "局域网直连"
        media.remark.isNotBlank() -> media.remark.take(12)
        else -> "可用源"
    }
}

internal fun extractEpisodeNumber(name: String): Int? {
    val m = EPISODE_NUMBER_REGEX.find(name) ?: return null
    val numStr = m.groupValues.drop(1).firstOrNull { it.isNotBlank() } ?: return null
    return numStr.toIntOrNull()
}

internal fun matchEpisodeForFastSwitch(
    target: Media,
    currentEpisodeName: String,
    preferredEpisodeIndex: Int = 0,
): Pair<PlayLine, Episode>? {
    val lines = target.lines.filter { it.episodes.isNotEmpty() }
    if (lines.isEmpty()) return null
    val cleanTarget = currentEpisodeName.trim()
    val targetNum = extractEpisodeNumber(cleanTarget)

    // 1. 优先精确集名匹配
    if (cleanTarget.isNotEmpty()) {
        for (line in lines) {
            line.episodes.firstOrNull { it.name.trim().equals(cleanTarget, ignoreCase = true) }?.let {
                return line to it
            }
        }
    }
    // 2. 其次按集数编号匹配（兼容 第03集 / 03 / E03）
    if (targetNum != null) {
        for (line in lines) {
            line.episodes.firstOrNull { extractEpisodeNumber(it.name) == targetNum }?.let {
                return line to it
            }
        }
    }
    // 3. 其次按同索引回退
    val firstLine = lines.first()
    val byIndex = firstLine.episodes.getOrNull(preferredEpisodeIndex) ?: firstLine.episodes.first()
    return firstLine to byIndex
}

@Composable
internal fun FastSwitchPanel(
    currentMedia: Media,
    currentEpisodeName: String,
    currentPositionMs: Long,
    inPlayer: Boolean,
    onClose: () -> Unit,
    onSelect: (Media, PlayLine, Episode, Long) -> Unit,
) {
    val context = LocalContext.current
    val app = context.applicationContext as FreedeskApplication
    val library = app.library
    val repository = remember(context) { CatalogRepository(context.applicationContext) }
    val prefs = rememberPlaybackPreferences()
    val scope = rememberCoroutineScope()
    val firstFocus = remember { FocusRequester() }

    val normalizedQuery = remember(currentMedia.title) { SourceSearchScheduler.normalizeMediaTitle(currentMedia.title) }
    val concurrency = remember(prefs) { prefs[PlaybackPreferences.searchConcurrency].coerceIn(2, 12) }

    var candidates by remember(currentMedia.id) { mutableStateOf<List<FastSwitchCandidate>>(emptyList()) }
    var totalSources by remember(currentMedia.id) { mutableIntStateOf(0) }
    var completedSources by remember(currentMedia.id) { mutableIntStateOf(0) }
    var elapsedSec by remember(currentMedia.id) { mutableStateOf("0.0") }
    var searching by remember(currentMedia.id) { mutableStateOf(true) }
    var resolvingId by remember(currentMedia.id) { mutableStateOf("") }
    var errorMsg by remember(currentMedia.id) { mutableStateOf("") }

    LaunchedEffect(currentMedia.id, normalizedQuery) {
        searching = true
        errorMsg = ""
        candidates = emptyList()
        val startedAt = android.os.SystemClock.elapsedRealtime()
        val allSources = withContext(Dispatchers.IO) {
            val scopePrefs = context.getSharedPreferences("repository-scope", android.content.Context.MODE_PRIVATE)
            val enabledOrigins = scopePrefs.getStringSet("enabled_origins", null)
            val activeOrigin = scopePrefs.getString("origin", null)
            library.sources().filter { s ->
                s.enabled && s.supported && s.searchable && s.kind != -1 &&
                    (enabledOrigins?.let { s.origin in it } ?: (activeOrigin == null || s.origin == activeOrigin))
            }
        }
        val preferredOrigin = allSources.firstOrNull { it.id == currentMedia.sourceId }?.origin.orEmpty()
        val ordered = SourceSearchScheduler.prioritize(allSources, preferredOrigin = preferredOrigin)
        totalSources = ordered.size
        completedSources = 0
        if (ordered.isEmpty()) {
            searching = false
            errorMsg = "没有已启用且支持搜索的来源"
            return@LaunchedEffect
        }

        val semaphore = Semaphore(concurrency)
        val mutex = Mutex()
        val acc = mutableListOf<FastSwitchCandidate>()
        coroutineScope {
            ordered.map { source ->
                launch {
                    semaphore.acquire()
                    val t0 = android.os.SystemClock.elapsedRealtime()
                    try {
                        val page = withTimeout(8_000L) { repository.page(source, query = normalizedQuery) }
                        val cost = (android.os.SystemClock.elapsedRealtime() - t0).coerceAtLeast(1L)
                        SourceSearchScheduler.recordSuccess(source.id, cost)
                        val exact = page.media.filter { m ->
                            val norm = SourceSearchScheduler.normalizeMediaTitle(m.title)
                            norm.equals(normalizedQuery, ignoreCase = true) ||
                                norm.contains(normalizedQuery, ignoreCase = true) ||
                                normalizedQuery.contains(norm, ignoreCase = true)
                        }.take(2)
                        if (exact.isNotEmpty()) {
                            mutex.withLock {
                                exact.forEach { m ->
                                    if (acc.none { it.media.id == m.id }) {
                                        acc += FastSwitchCandidate(
                                            media = m,
                                            source = source,
                                            latencyMs = cost,
                                            qualityBadge = inferFastSwitchBadge(m, source.name),
                                            isCurrent = m.sourceId == currentMedia.sourceId && m.remoteId == currentMedia.remoteId,
                                        )
                                    }
                                }
                                candidates = acc.sortedWith(
                                    compareBy<FastSwitchCandidate>(
                                        { if (it.isCurrent) 0 else 1 },
                                        { if (it.qualityBadge.startsWith("4K")) 0 else 1 },
                                        { it.latencyMs },
                                    )
                                )
                            }
                        }
                    } catch (c: CancellationException) {
                        throw c
                    } catch (_: Throwable) {
                        SourceSearchScheduler.recordFailure(source.id)
                    } finally {
                        mutex.withLock {
                            completedSources++
                            elapsedSec = String.format(
                                java.util.Locale.US,
                                "%.1f",
                                (android.os.SystemClock.elapsedRealtime() - startedAt) / 1000.0,
                            )
                        }
                        semaphore.release()
                    }
                }
            }.joinAll()
        }
        searching = false
        if (candidates.isEmpty()) errorMsg = "未在其他来源搜到同名片源"
    }

    fun pickCandidate(item: FastSwitchCandidate) {
        if (resolvingId.isNotBlank()) return
        resolvingId = item.media.id
        errorMsg = ""
        scope.launch {
            try {
                val detailed = if (item.media.lines.any { it.episodes.isNotEmpty() }) {
                    item.media
                } else {
                    withTimeout(12_000L) {
                        repository.page(item.source, detail = item.media.remoteId).media.firstOrNull()
                            ?.let { loaded ->
                                if (loaded.lines.isNotEmpty()) loaded.copy(sourceId = item.source.id) else item.media
                            } ?: item.media
                    }
                }
                val matched = matchEpisodeForFastSwitch(detailed, currentEpisodeName)
                if (matched == null) {
                    errorMsg = "${item.source.name} 暂无可播线路"
                } else {
                    onSelect(detailed, matched.first, matched.second, currentPositionMs.coerceAtLeast(0L))
                }
            } catch (c: CancellationException) {
                throw c
            } catch (e: Throwable) {
                errorMsg = e.message?.take(60) ?: "拉取目标源详情失败"
            } finally {
                resolvingId = ""
            }
        }
    }

    LiveSidePanel("快速换源", inPlayer, onClose, 0.45f) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
            Column(Modifier.weight(1f)) {
                Text("快速换源 · $normalizedQuery", color = Ink, fontSize = 23.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(
                    if (searching) "${concurrency} 线程并发检索 $completedSources/$totalSources 源 · 已命中 ${candidates.size} 个（${elapsedSec}s）"
                    else "${concurrency} 线程检索完成（${elapsedSec}s）· 命中 ${candidates.size} 个可用源",
                    color = Muted,
                    fontSize = 14.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (currentPositionMs > 0L) {
                Text(
                    "保留 ${timeLabel(currentPositionMs)}",
                    Modifier
                        .clip(RoundedCornerShape(999.dp))
                        .background(Success.copy(alpha = 0.18f))
                        .border(1.dp, Success.copy(alpha = 0.45f), RoundedCornerShape(999.dp))
                        .padding(horizontal = 10.dp, vertical = 4.dp),
                    color = Success,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                )
            }
        }

        if (errorMsg.isNotBlank()) {
            Text(errorMsg, color = Amber, fontSize = 15.sp, maxLines = 2)
        }

        LazyColumn(Modifier.weight(1f).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            if (searching && candidates.isEmpty()) {
                item {
                    TvSurfaceCard(focused = false, modifier = Modifier.fillMaxWidth(), cornerRadius = 14.dp) {
                        Row(
                            Modifier.fillMaxWidth().padding(18.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            ActionIcon(ActionGlyph.REFRESH, Amber)
                            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text("正在并发检索同名高质量片源…", color = Ink, fontSize = 17.sp, fontWeight = FontWeight.Medium)
                                Text("已扫描 $completedSources / $totalSources 源（${elapsedSec}s），命中结果将实时展示", color = Muted, fontSize = 13.sp)
                            }
                        }
                    }
                }
            }
            itemsIndexed(candidates, key = { _, it -> it.media.id }) { idx, item ->
                val isResolving = resolvingId == item.media.id
                val endText = when {
                    isResolving -> "匹配中…"
                    item.isCurrent -> "当前 · ${item.latencyMs}ms"
                    else -> "${item.latencyMs} ms"
                }
                val sub = listOfNotNull(
                    item.qualityBadge,
                    if (currentEpisodeName.isNotBlank()) "自动匹配 $currentEpisodeName" else null,
                    item.media.title.takeIf { !it.equals(normalizedQuery, true) }?.take(22),
                ).joinToString(" · ")
                TvAction(
                    text = item.source.name,
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 56.dp)
                        .then(if (idx == 0) Modifier.focusRequester(firstFocus) else Modifier),
                    selected = item.isCurrent,
                    supportingText = sub,
                    endLabel = endText,
                    contentAlignment = Alignment.CenterStart,
                    showIcon = item.isCurrent,
                    glyph = ActionGlyph.PLAY,
                    listRow = true,
                    enabled = resolvingId.isBlank(),
                ) { pickCandidate(item) }
            }
        }

        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Text("按确认无缝切源续播 · 返回键关闭", color = Muted, fontSize = 13.sp)
            TvAction("关闭", onClick = onClose)
        }

        LaunchedEffect(candidates.isNotEmpty()) {
            if (candidates.isNotEmpty()) {
                withFrameNanos { }
                runCatching { firstFocus.requestFocus() }
            }
        }
    }
}
