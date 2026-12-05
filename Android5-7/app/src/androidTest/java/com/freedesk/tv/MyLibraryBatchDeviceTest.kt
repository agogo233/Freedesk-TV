package com.freedesk.tv

import android.os.Debug
import android.os.SystemClock
import android.view.KeyEvent
import androidx.activity.compose.setContent
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ComposeTimeoutException
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasAnySibling
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performSemanticsAction
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/** Runs unchanged on baseline and candidate. No dependency on candidate-specific helpers. */
class MyLibraryBatchDeviceTest {
    @get:Rule val rule = createAndroidComposeRule<MainActivity>()

    @Test fun selectScrollAndDeleteFromLargeFavoritesKeepsFilteredAndUnselectedItems() {
        val activity = rule.activity
        check(activity.packageName == "com.freedesk.tv.performance748")
        val app = activity.applicationContext as FreedeskApplication
        val store = app.library
        check(store.favorites().isEmpty()) { "Batch test requires a clean isolated favorites table" }
        val count = 3200
        fun fixture(i: Int, domain: String = "vod") =
            Media("owned-batch-$i", "owned-batch", i.toString(), "自有收藏第${i + 1}项", domain = domain)
        val visible = (0 until count).map { fixture(it) }
        val hidden = fixture(count, "music")
        val seed = visible + hidden
        val database = store.writableDatabase
        val remote = InstrumentationRegistry.getInstrumentation()
        val measureSelection = InstrumentationRegistry.getArguments().getString("measureLibrarySelection") == "true"
        var phase = "seed"
        try {
            database.beginTransaction()
            try {
                database.compileStatement("INSERT INTO favorites(id,payload,updated) VALUES(?,?,?)").use { insert ->
                    seed.forEachIndexed { i, item ->
                        insert.bindString(1, item.id)
                        insert.bindString(2, item.json().toString())
                        insert.bindLong(3, (seed.size - i).toLong())
                        insert.executeInsert()
                    }
                }
                database.setTransactionSuccessful()
            } finally { database.endTransaction() }
            // Advance the actual personal-data revision after direct transaction seeding.
            // Hidden is music and can move to the front without altering VOD ordering.
            store.favorite(hidden, true)
            val model = rule.runOnIdle { ViewModelProvider(activity)[AppModel::class.java] }
            rule.runOnUiThread {
                if (measureSelection) {
                    // Keep the production composition on both sides of Activity recreation.
                    model.page("我的")
                } else {
                    activity.setContent {
                        val state by model.state.collectAsState()
                        FreedeskApp(state.copy(page = "我的"), model, null, {}, {}, {}, {}, 0)
                    }
                }
                model.refreshPersonal()
            }
            rule.waitUntil(20_000) { model.state.value.favorites.size == seed.size }
            fun click(label: String) = rule.onNodeWithText(label).assertIsDisplayed().performClick()
            fun picked(n: Int) = rule.onNodeWithText("删除所选 $n 项")
            fun all(n: Int) = click("全选 $n 项")
            fun grid() = rule.onNode(SemanticsMatcher.keyIsDefined(SemanticsProperties.VerticalScrollAxisRange) and
                SemanticsMatcher.keyIsDefined(SemanticsActions.ScrollToIndex) and
                hasAnyDescendant(hasText("已选") or hasText("选择") or hasText("管理此项")))
            fun keySelect(at: Int) {
                val card = rule.onNodeWithContentDescription(visible[at].title).assertIsDisplayed()
                card.performSemanticsAction(SemanticsActions.RequestFocus)
                card.assertIsFocused()
                remote.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_CENTER)
            }
            phase = "enter and clear management"
            click("收藏")
            click("批量管理"); all(seed.size); picked(seed.size).assertIsDisplayed()
            click("结束管理"); click("批量管理"); picked(0).assertIsDisplayed()
            all(seed.size)
            rule.onNode(hasText("影视") and hasAnySibling(hasText("全部"))).assertIsDisplayed().performClick()
            picked(0).assertIsDisplayed()
            all(count)
            picked(count).assertIsDisplayed()
            remote.setInTouchMode(false)
            val scrollStart = SystemClock.elapsedRealtimeNanos()
            for (at in listOf(count / 4, count / 2, count * 3 / 4)) {
                phase = "scroll to $at"
                grid().performScrollToIndex(at)
                keySelect(at)
                picked(count - 1).assertIsDisplayed()
                keySelect(at)
                picked(count).assertIsDisplayed()
            }
            val scrollNanos = SystemClock.elapsedRealtimeNanos() - scrollStart
            val selectionCpu = JSONArray()
            var selectionRestored = false
            if (measureSelection) {
                phase = "measure single-card selection"
                val card = rule.onNodeWithContentDescription(visible[count * 3 / 4].title)
                val toggle = requireNotNull(card.assertIsDisplayed().fetchSemanticsNode().config[SemanticsActions.OnClick].action)
                repeat(16) { index ->
                    val elapsed = rule.runOnIdle {
                        val start = Debug.threadCpuTimeNanos()
                        check(toggle())
                        Debug.threadCpuTimeNanos() - start
                    }
                    picked(if (index % 2 == 0) count - 1 else count).assertIsDisplayed()
                    if (index >= 4) selectionCpu.put(elapsed)
                }
                phase = "restore selected IDs after activity recreation"
                val partial = count * 3 / 4
                keySelect(partial)
                picked(count - 1).assertIsDisplayed()
                rule.activityRule.scenario.recreate()
                rule.waitUntil(5_000) { rule.onAllNodes(hasText("删除所选 ${count - 1} 项")).fetchSemanticsNodes().size == 1 }
                grid().performScrollToIndex(partial)
                keySelect(partial)
                picked(count).assertIsDisplayed()
                selectionRestored = true
            }
            phase = "retain first and last"
            grid().performScrollToIndex(0); keySelect(0)
            grid().performScrollToIndex(count - 1); keySelect(count - 1)
            val delete = picked(count - 2).assertIsDisplayed()
            val invoke = requireNotNull(delete.fetchSemanticsNode().config[SemanticsActions.OnClick].action)
            phase = "delete"
            val (cpuNs, wallNs) = rule.runOnIdle {
                val cpu = Debug.threadCpuTimeNanos()
                val start = SystemClock.elapsedRealtimeNanos()
                check(invoke())
                Pair(Debug.threadCpuTimeNanos() - cpu, SystemClock.elapsedRealtimeNanos() - start)
            }
            rule.waitUntil(20_000) { model.state.value.favorites.size == 3 }
            val remaining = store.favorites().map { it.id }
            assertEquals(listOf(hidden.id, visible.first().id, visible.last().id), remaining)
            phase = "observe stable focus after deletion"
            val expectedFocus = visible.last().title
            rule.onNodeWithContentDescription(expectedFocus).assertIsDisplayed()
            fun focusedLabels() = rule.onAllNodes(isFocused()).fetchSemanticsNodes().map { node ->
                val config = node.config
                config.getOrNull(SemanticsProperties.ContentDescription)?.firstOrNull()
                    ?: config.getOrNull(SemanticsProperties.Text)?.firstOrNull()?.text
                    ?: "(unlabelled)"
            }
            val focusTimeoutMs = 3_000L
            val focusStart = SystemClock.elapsedRealtime()
            val withinTimeout = try {
                rule.waitUntil(focusTimeoutMs) { expectedFocus in focusedLabels() }
                true
            } catch (_: ComposeTimeoutException) { false }
            val focusWaitMs = SystemClock.elapsedRealtime() - focusStart
            rule.waitForIdle()
            val actualFocus = focusedLabels()
            val restored = withinTimeout && expectedFocus in actualFocus
            File(activity.filesDir, "library-batch.json").writeText(JSONObject().put("visibleCount", count)
                .put("removed", count - 2).put("remaining", remaining.size).put("restoreIndexBeforeDelete", count - 1)
                .put("deleteCallbackUiCpuNs", cpuNs).put("deleteCallbackUiWallNs", wallNs)
                .put("singleCardSelectionCallbackUiCpuNs", selectionCpu)
                .put("selectionRestoredAfterRecreation", selectionRestored)
                .put("scrollAndSixSelectionActionsWallNs", scrollNanos).put("hiddenDomainRetained", true)
                .put("focusRestored", restored).put("focusWaitMs", focusWaitMs).put("focusTimeoutMs", focusTimeoutMs)
                .put("expectedFocusLabel", expectedFocus).put("actualFocusLabels", JSONArray(actualFocus))
                .put("realGridAndDatabase", true).toString(2))
            if (InstrumentationRegistry.getArguments().getString("requireBatchFocus") == "true") {
                assertTrue("Expected $expectedFocus after ${focusWaitMs}ms, measured $actualFocus", restored)
            }
        } catch (t: Throwable) {
            File(activity.filesDir, "library-batch-failure.json").writeText(JSONObject().put("phase", phase)
                .put("error", t.toString()).toString(2))
            throw t
        } finally {
            val current = rule.activity
            rule.runOnUiThread { current.setContent {} }
            store.deleteFavorites(seed.map { it.id })
        }
    }
}
