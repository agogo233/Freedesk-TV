package com.freedesk.tv

import androidx.compose.foundation.layout.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Text
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal data class SourceBatchSummary(val incompatible: Int, val entries: String)

internal fun summarizeSourceBatch(sources: List<Source>, results: Map<String, SourceCheckResult>): SourceBatchSummary {
    val byId = sources.associateBy(Source::id)
    val counts = linkedMapOf<SourceCheckState, Int>()
    var incompatible = 0
    for (result in results.values) {
        counts[result.state] = (counts[result.state] ?: 0) + 1
        if (result.canDisable && byId[result.source.id]?.let(result::appliesTo) == true) incompatible++
    }
    return SourceBatchSummary(incompatible, counts.entries.joinToString(" · ") { (status, count) -> "${status.label} $count" })
}

private data class BatchSummarySnapshot(val sources: List<Source>, val results: Map<String, SourceCheckResult>, val summary: SourceBatchSummary)

@OptIn(ExperimentalLayoutApi::class)
@Composable internal fun SourceBatchControls(state: AppState, model: AppModel, currentScopeOnly: Boolean = false) {
    val phase = state.sourceBatchHistoryPhase
    val historyReady = phase == SourceBatchHistoryPhase.READY
    val progress = state.sourceBatch.takeIf { historyReady }
    val running = progress?.running == true
    val runtimePreflight = state.runtimeBatchPreflight
    val preflightRunning = runtimePreflight?.running == true
    val dynamicCount = state.sources.count {
        it.kind == 3 && (!currentScopeOnly || state.activeRepository == null || it.origin == state.activeRepository)
    }
    val results = progress?.results.orEmpty()
    val snapshot by produceState<BatchSummarySnapshot?>(null, state.sources, results) {
        value = if (results.isEmpty()) null else withContext(Dispatchers.Default) {
            BatchSummarySnapshot(state.sources, results, summarizeSourceBatch(state.sources, results))
        }
    }
    val summary = snapshot?.takeIf { it.results == results && it.sources == state.sources }?.summary
    val incompatible = summary?.incompatible
    val count = incompatible?.toString() ?: if (historyReady && results.isEmpty()) "0" else "…"
    val undo = if (historyReady) state.batchUndoCount.toString() else "…"
    FlowRow(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        TvAction("一键检查全部源", enabled = !running && !preflightRunning) { model.checkAllSources() }
        TvAction("检查当前仓", enabled = !running && !preflightRunning && state.activeRepository != null) { model.checkAllSources(currentRepositoryOnly = true) }
        TvAction(
            if (currentScopeOnly) "当前仓运行包预检（$dynamicCount）" else "全部运行包预检（$dynamicCount）",
            enabled = !running && !preflightRunning && dynamicCount > 0,
            primary = dynamicCount > 0,
        ) { model.preflightAllRuntimes(currentRepositoryOnly = currentScopeOnly) }
        if (preflightRunning) TvAction("取消预检", onClick = model::cancelRuntimeBatchPreflight)
        if (!preflightRunning && runtimePreflight != null && runtimePreflight.groups.isNotEmpty()) {
            TvAction("查看预检汇总", onClick = model::openRuntimeBatchPreflight)
        }
        if (running) TvAction("取消检查", onClick = model::cancelSourceChecks)
        TvAction("停用不兼容源（$count）", enabled = historyReady && !running && incompatible != null && incompatible > 0, onClick = model::disableIncompatibleSources)
        TvAction("恢复批量停用（$undo）", enabled = historyReady && !running && state.batchUndoCount > 0, onClick = model::undoBatchDisable)
        if (phase == SourceBatchHistoryPhase.FAILED) TvAction("重试读取检查记录", onClick = model::retrySourceBatchHistory)
    }
    val hasStatus = phase != SourceBatchHistoryPhase.READY || runtimePreflight != null || progress != null
    if (hasStatus) {
        TvSurfaceCard(focused = false, modifier = androidx.compose.ui.Modifier.fillMaxWidth(), cornerRadius = 10.dp) {
            Column(androidx.compose.ui.Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                when (phase) {
                    SourceBatchHistoryPhase.LOADING -> Text("正在读取来源检查记录…", color = Muted, fontSize = 13.sp)
                    SourceBatchHistoryPhase.FAILED -> Text("读取来源检查记录失败", color = ErrorText, fontSize = 13.sp)
                    SourceBatchHistoryPhase.READY -> Unit
                }
                runtimePreflight?.let { pre ->
                    val pendingCount = pre.groups.sumOf { it.pendingApproveSources.size }
                    val statusText = when {
                        pre.running -> "正在预检运行包 ${pre.completedPackages}/${pre.totalPackages}（去重覆盖 ${pre.totalDynamicSources} 个动态源）…"
                        pre.cancelled -> "运行包预检已取消（已完成 ${pre.completedPackages}/${pre.totalPackages} 个包）"
                        else -> "运行包预检完成：${pre.groups.size} 个包 · 待批准 $pendingCount 个子源"
                    }
                    Text(statusText, color = Amber, fontSize = 13.sp)
                }
                progress?.let {
                    val label = if (it.running) "正在检查" else if (it.cancelled) "上次检查已取消或中断" else "检查完成"
                    val entries = summary?.entries?.takeIf(String::isNotEmpty)?.let { " · $it" }.orEmpty()
                    Text("$label ${it.completed}/${it.total}$entries", color = Amber, fontSize = 13.sp)
                }
            }
        }
    }
}
