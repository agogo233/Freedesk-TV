package com.freedesk.tv

import android.os.Bundle
import android.os.Debug
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.activity.compose.setContent
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class SourceBatchUiDeviceTest {
    @get:Rule val rule = createAndroidComposeRule<MainActivity>()

    @Test fun slowCompatibilityDigestLeavesMainThreadResponsive() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val first = AtomicBoolean(true)
        val ordinary = mapOf("X-Lab" to "owned")
        val heldHeaders = object : Map<String, String> by ordinary {
            override val entries: Set<Map.Entry<String, String>>
                get() {
                    if (first.compareAndSet(true, false)) {
                        entered.countDown()
                        check(release.await(10, TimeUnit.SECONDS))
                    }
                    return ordinary.entries
                }
        }
        val saved = Source("held-source", "自有慢摘要", "https://example.invalid/held", 9, headers = ordinary)
        val current = saved.copy(headers = heldHeaders)
        val progress = SourceBatchProgress(1, 1, running = false, results = mapOf(saved.id to SourceCheckResult(saved, SourceCheckState.UNSUPPORTED)))
        val activity = rule.activity
        val layout = CompletableFuture.runAsync {
            rule.runOnUiThread {
                val model = ViewModelProvider(activity)[AppModel::class.java]
                activity.setContent {
                    FreedeskApp(AppState(page = "来源", sources = listOf(current), sourceBatch = progress), model, null, {}, {}, {}, {}, 0)
                }
            }
            rule.waitForIdle()
        }
        val callback = CompletableFuture<Long>()
        var ranWhileHeld = false
        try {
            assertTrue("Expected source summary to check its saved configuration", entered.await(8, TimeUnit.SECONDS))
            val start = SystemClock.elapsedRealtime()
            Handler(Looper.getMainLooper()).post { callback.complete(SystemClock.elapsedRealtime() - start) }
            try { callback.get(1200, TimeUnit.MILLISECONDS); ranWhileHeld = true }
            catch (_: java.util.concurrent.TimeoutException) { }
        } finally { release.countDown() }
        val elapsed = callback.get(8, TimeUnit.SECONDS)
        layout.get(8, TimeUnit.SECONDS)
        InstrumentationRegistry.getInstrumentation().sendStatus(0, Bundle().apply {
            putLong("sourceSummaryMainCallbackMs", elapsed)
            putBoolean("sourceSummaryMainWhileDigestHeld", ranWhileHeld)
        })
        assertTrue("Main callback delayed $elapsed ms until digest was released", ranWhileHeld)
        rule.waitUntil(8_000) { rule.onAllNodesWithText("停用不兼容源（1）").fetchSemanticsNodes().isNotEmpty() }
    }

    @Test fun summaryAndStatusFiltersFollowCurrentConfiguration() {
        val valid = Source("active-batch", "当前不兼容样本", "https://example.invalid/a", 9, origin = "owned")
        val obsolete = valid.copy(id = "old-batch", name = "已变化样本")
        val retry = valid.copy(id = "retry-batch", name = "复测样本")
        val records = listOf(valid, obsolete.copy(url = "https://example.invalid/new"), retry)
        val checks = listOf(SourceCheckResult(valid, SourceCheckState.UNSUPPORTED), SourceCheckResult(obsolete, SourceCheckState.UNSUPPORTED),
            SourceCheckResult(retry, SourceCheckState.NETWORK_ERROR)).associateBy { it.source.id }
        val progress = SourceBatchProgress(3, 3, results = checks)
        val state = mutableStateOf(AppState(page = "来源", sources = records, sourceBatch = progress.copy(running = false),
            batchUndoCount = 1, sourceBatchHistoryPhase = SourceBatchHistoryPhase.LOADING))
        rule.runOnUiThread {
            val model = ViewModelProvider(rule.activity)[AppModel::class.java]
            rule.activity.setContent { FreedeskApp(state.value, model, null, {}, {}, {}, {}, 0) }
        }
        fun await(label: String) {
            rule.waitUntil(8_000) { rule.onAllNodesWithText(label).fetchSemanticsNodes().isNotEmpty() }
        }
        await("正在读取来源检查记录…")
        rule.onNodeWithText("停用不兼容源（…）").assertIsNotEnabled()
        rule.onNodeWithText("恢复批量停用（…）").assertIsNotEnabled()
        rule.runOnIdle { state.value = state.value.copy(sourceBatchHistoryPhase = SourceBatchHistoryPhase.FAILED) }
        await("读取来源检查记录失败")
        rule.onNodeWithText("重试读取检查记录").assertIsEnabled()
        rule.runOnIdle {
            state.value = state.value.copy(sourceBatch = progress, sourceBatchHistoryPhase = SourceBatchHistoryPhase.READY)
        }
        val disableOne = "停用不兼容源（1）"
        await(disableOne)
        rule.onNodeWithText(disableOne).assertIsNotEnabled()
        await("正在检查 3/3 · 当前版本不兼容 2 · 请求失败，需复测 1")
        rule.runOnIdle { state.value = state.value.copy(sourceBatch = progress.copy(running = false)) }
        rule.onNodeWithText(disableOne).assertIsEnabled()

        rule.onNodeWithText(SourceResultFilter.UNSUPPORTED.label).performScrollTo().performClick()
        await("显示 1 / 3 个来源")
        rule.runOnIdle { state.value = state.value.copy(sources = listOf(valid.copy(enabled = false)) + records.drop(1)) }
        await("显示 0 / 3 个来源")
        await("停用不兼容源（0）")
        rule.onNodeWithText("停用不兼容源（0）").assertIsNotEnabled()

        rule.onNodeWithText(SourceResultFilter.UNCHECKED.label).performScrollTo().performClick()
        await("显示 2 / 3 个来源")
        rule.onNodeWithText(SourceResultFilter.RETRY.label).performScrollTo().performClick()
        await("显示 1 / 3 个来源")
        rule.onNodeWithText(SourceResultFilter.ALL.label).performScrollTo().performClick()
        await("显示 3 / 3 个来源")
    }
}

class SourceBatchAlgorithmDeviceTest {
    @Test fun filterAndSummaryWorkKeepsBatchResultsAndReducesCpu() {
        val sources = List(1_200) { i ->
            Source("batch-$i", "自有来源 $i", "https://example.invalid/$i", 1,
                origin = "repo-${i % 4}", headers = mapOf("X-Lab" to "synthetic", "Referer" to "https://example.invalid/"),
                siteConfig = """{"filterable":1,"searchable":1,"note":"${"x".repeat(180)}"}""")
        }
        val allChecks = sources.mapIndexed { index, source ->
            val checkedSource = when (index % 4) {
                0 -> source.copy(url = source.url + "/previous")
                1 -> source.copy(health = "先前已检查")
                2 -> source.copy(enabled = false)
                else -> source
            }
            SourceCheckResult(checkedSource, SourceCheckState.entries[index % SourceCheckState.entries.size], checkedAt = 1234)
        }
        val batches = listOf(300, 600, 900, 1_200).map { size -> allChecks.take(size).associateBy { it.source.id } }
        val byId = sources.associateBy(Source::id)
        val filter = SourceResultFilter.UNSUPPORTED
        val query = "来源"
        val origin = "repo-1"

        fun legacyApplies(result: SourceCheckResult, current: Source): Boolean {
            val checked = result.source
            return current.id == checked.id && current.configDigest == checked.configDigest &&
                current.runtimeSha256 == checked.runtimeSha256 && current.runtimeApprovedAt == checked.runtimeApprovedAt && current.enabled == checked.enabled
        }
        fun legacySummary(results: Map<String, SourceCheckResult>): SourceBatchSummary {
            val incompatible = results.values.count { it.canDisable && byId[it.source.id]?.let { current -> legacyApplies(it, current) } == true }
            val entries = results.values.groupingBy { it.state }.eachCount().entries.joinToString(" · ") { (status, count) -> "${status.label} $count" }
            return SourceBatchSummary(incompatible, entries)
        }
        fun legacyFilter(results: Map<String, SourceCheckResult>) = sources.filter { source ->
            val result = results[source.id]?.takeIf { legacyApplies(it, source) }
            source.origin == origin && (source.name.contains(query.trim(), true) || source.siteKey.contains(query.trim(), true)) &&
                result?.state == SourceCheckState.UNSUPPORTED
        }
        val expected = batches.map { legacySummary(it) to legacyFilter(it) }
        assertSame(sources, filterSourceResults(sources, batches.last(), "  ", SourceResultFilter.ALL))
        fun replay(candidate: Boolean): Long {
            val start = Debug.threadCpuTimeNanos()
            val actual = batches.map { results ->
                if (candidate) summarizeSourceBatch(sources, results) to filterSourceResults(sources, results, query, filter, origin)
                else legacySummary(results) to legacyFilter(results)
            }
            val elapsed = Debug.threadCpuTimeNanos() - start
            assertEquals(expected, actual)
            return elapsed
        }
        repeat(2) { replay(false); replay(true) }
        val baseline = mutableListOf<Long>()
        val candidate = mutableListOf<Long>()
        repeat(3) {
            for (optimized in listOf(false, true, true, false)) {
                (if (optimized) candidate else baseline).add(replay(optimized))
            }
        }
        InstrumentationRegistry.getInstrumentation().sendStatus(0, Bundle().apply {
            putInt("sources", sources.size)
            putString("progressSamples", batches.joinToString(",") { it.size.toString() })
            putString("sourceBatchBaselineCpuNs", baseline.joinToString(","))
            putString("sourceBatchCandidateCpuNs", candidate.joinToString(","))
        })
    }
}
