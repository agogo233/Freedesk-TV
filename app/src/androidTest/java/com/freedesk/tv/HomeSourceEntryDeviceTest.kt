package com.freedesk.tv

import android.view.KeyEvent
import androidx.activity.compose.setContent
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import org.json.JSONArray
import org.json.JSONObject

class HomeSourceEntryDeviceTest {
    @get:Rule val rule = createAndroidComposeRule<MainActivity>()

    private enum class Scenario(val action: String, val destination: String, val sourceId: String?) {
        CURRENT_VOD("浏览影视", "影视", "current-vod"),
        OTHER_VOD("浏览影视", "影视", "other-vod"),
        LIVE("浏览直播", "直播", "current-live"),
        UNAVAILABLE("添加来源", "来源", null),
    }

    @Test fun emptyHistoryOpensPreferredVodOrAnotherEnabledRepository() {
        verify(Scenario.CURRENT_VOD)
        verify(Scenario.OTHER_VOD)
    }

    @Test fun emptyHistoryOpensLiveOrSourceManagerWhenVodUnavailable() {
        verify(Scenario.LIVE)
        verify(Scenario.UNAVAILABLE)
    }

    @Test fun lateHistoryKeepsRemoteFocusOnResumeLocalMediaOrSidebar() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val activity = rule.activity
        val source = Source("owned-late", "回包样本", "http://127.0.0.1/unused", 1, origin = "owned")
        val base = AppState(sources = listOf(source), activeRepository = source.origin)
        val item = Media("owned-history", "local", "owned-history", "已恢复的观看记录",
            lines = listOf(PlayLine("本地", listOf(Episode("第一集", "content://owned/unused")))))
        val history = History(item, "第一集", 12_000L, 120_000L, 1L, "本地")
        val insideHome = hasAnyAncestor(hasTestTag("home-content"))
        fun action(title: String) = hasText(title) and hasClickAction()
        fun focused(target: SemanticsMatcher) = rule.onAllNodes(target and isFocused()).fetchSemanticsNodes().size == 1
        fun focusLabels() = rule.onAllNodes(isFocused()).fetchSemanticsNodes().flatMap { node ->
            node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty() +
                node.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text }
        }.distinct()
        val results = JSONArray()
        var allKept = true
        try {
            for (expected in listOf("继续播放", "本地媒体", "影视")) {
                rule.runOnUiThread { activity.setContent {} }
                rule.waitForIdle()
                val late = MutableStateFlow(base)
                val localActions = AtomicInteger()
                inst.setInTouchMode(false)
                rule.runOnUiThread { activity.setContent {
                    val state by late.collectAsState()
                    val model = ViewModelProvider(activity)[AppModel::class.java]
                    FreedeskApp(state, model, null, {}, { localActions.incrementAndGet() }, {}, {}, 0)
                } }
                val primary = action("浏览影视") and insideHome
                rule.waitUntil(8_000) { focused(primary) }
                val target = if (expected == "影视") action(expected) and !insideHome else action(expected) and insideHome
                when (expected) {
                    "本地媒体" -> inst.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_RIGHT)
                    "影视" -> {
                        inst.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_LEFT)
                        rule.waitUntil(3_000) { focused(action("首页") and !insideHome) }
                        inst.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_DOWN)
                    }
                }
                val before = if (expected == "继续播放") primary else target
                rule.waitUntil(3_000) { focused(before) }
                rule.onNode(before and isFocused()).assertIsDisplayed()
                rule.runOnIdle { late.value = base.copy(history = listOf(history)) }
                val resume = action("继续播放") and insideHome
                rule.waitUntil(5_000) { rule.onAllNodes(resume).fetchSemanticsNodes().size == 1 }
                rule.onNode(resume).assertIsDisplayed()
                // Let layout, focus requests and any delayed navigation effects settle without further input.
                rule.mainClock.advanceTimeBy(500)
                rule.waitForIdle()
                val kept = focused(target)
                allKept = allKept && kept
                results.put(JSONObject().put("expected", expected).put("focusedAfterDelivery", JSONArray(focusLabels()))
                    .put("kept", kept))
                if (kept && expected == "本地媒体") {
                    inst.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_CENTER)
                    rule.waitUntil(3_000) { localActions.get() == 1 }
                }
            }
            assertTrue("Remote focus after late Home history: $results", allKept)
        } finally {
            activity.filesDir.resolve("home-late-history-focus.json").writeText(results.toString(2))
            rule.runOnUiThread { activity.setContent {} }
        }
    }

    private fun verify(scenario: Scenario) {
        val activity = rule.activity
        val app = activity.application as FreedeskApplication
        val name = "owned-home-source-${UUID.randomUUID()}"
        val library = LibraryStore(app, "$name.db")
        val scope = app.getSharedPreferences(name, 0)
        val vodPrefs = app.getSharedPreferences("$name-vod", 0)
        val owner = ViewModelStore()
        var modelJob: Job? = null
        val inst = InstrumentationRegistry.getInstrumentation()
        OwnedMediaHttpServer { request ->
            val id = request.path.substringBefore('?').removePrefix("/")
            val body = when (id) {
                "current-vod", "other-vod" -> """{"class":[],"page":1,"pagecount":1,"list":[{"vod_id":"one","vod_name":"目录影片 $id"}]}"""
                "current-live", "other-live" -> "#EXTM3U\n#EXTINF:-1 group-title=\"样本\",频道 $id\nhttp://${request.headers.getValue("host")}/unplayed.mp4\n"
                else -> return@OwnedMediaHttpServer OwnedMediaHttpServer.Reply(byteArrayOf(), 404)
            }
            OwnedMediaHttpServer.Reply(body.toByteArray())
        }.use { server ->
            try {
                val current = "current-warehouse"
                val other = "other-warehouse"
                fun source(id: String, origin: String, kind: Int, enabled: Boolean = true) =
                    Source(id, "样本站点 $id", "${server.url}/$id", kind, enabled = enabled, origin = origin)
                val sources = buildList {
                    add(source("off-warehouse", "disabled-warehouse", 1))
                    add(source("off-site", current, 1, enabled = false))
                    add(source("unapproved-site", current, 3))
                    if (scenario != Scenario.UNAVAILABLE) {
                        // On disk the other live source comes before both VOD and the current warehouse.
                        add(source("other-live", other, -1))
                        add(source("current-live", current, -1))
                        if (scenario != Scenario.LIVE) add(source("other-vod", other, 1))
                        if (scenario == Scenario.CURRENT_VOD) add(source("current-vod", current, 1))
                    }
                }
                library.saveSources(sources)
                assertTrue(scope.edit().putString("origin", current).putStringSet("enabled_origins", setOf(current, other)).commit())
                lateinit var model: AppModel
                rule.runOnUiThread {
                    activity.setContent {}
                    model = AppModel(app, library, scope, vodPrefs)
                    owner.put("owned", model)
                    modelJob = model.viewModelScope.coroutineContext[Job]
                }
                rule.waitUntil(8_000) { model.state.value.sources.size == sources.size }
                val enabledBefore = model.state.value.enabledRepositoryOrigins
                assertFalse("disabled-warehouse" in enabledBefore)
                assertTrue(model.state.value.history.isEmpty())
                inst.setInTouchMode(false)
                rule.runOnUiThread { activity.setContent {
                    val state by model.state.collectAsState()
                    FreedeskApp(state, model, null, {}, {}, {}, {}, 0)
                } }
                val action = hasText(scenario.action) and hasClickAction() and hasAnyAncestor(hasTestTag("home-content"))
                rule.waitUntil(8_000) { rule.onAllNodes(action and isFocused()).fetchSemanticsNodes().size == 1 }
                rule.onNode(action).assertIsDisplayed().assertIsFocused()
                assertTrue("Home should not fetch a source before confirmation", server.requests.isEmpty())
                inst.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_CENTER)
                rule.waitUntil(8_000) { model.state.value.page == scenario.destination }
                val selected = scenario.sourceId
                if (selected == null) {
                    rule.onNode(hasText("仓库管理", substring = true) and hasClickAction()).assertIsDisplayed()
                    assertEquals("", model.state.value.selectedSource)
                    assertTrue("No usable source should run", server.requests.isEmpty())
                } else {
                    val title = (if (scenario == Scenario.LIVE) "频道 " else "目录影片 ") + selected
                    rule.waitUntil(8_000) { model.state.value.let { state ->
                        !state.busy && state.selectedSource == selected && state.items.any { it.title == title }
                    } }
                    val card = (hasText(title) or hasContentDescription(title)) and hasClickAction()
                    rule.onAllNodes(card).onFirst().assertIsDisplayed()
                    assertEquals(sources.first { it.id == selected }.origin, model.state.value.activeRepository)
                    val paths = server.requests.map { it.path.substringBefore('?') }.toSet()
                    assertEquals("Only the selected directory may load", setOf("/$selected"), paths)
                }
                assertEquals("Home must not enable an inactive warehouse", enabledBefore, model.state.value.enabledRepositoryOrigins)
            } finally {
                rule.runOnUiThread { activity.setContent {}; owner.clear() }
                rule.waitForIdle()
                runBlocking { modelJob?.join() }
                library.close()
                app.deleteDatabase("$name.db")
                app.deleteSharedPreferences(name)
                app.deleteSharedPreferences("$name-vod")
            }
        }
    }
}
