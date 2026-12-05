package com.freedesk.tv

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.platform.app.InstrumentationRegistry
import com.freedesk.tv.youtube.*
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/** Formal navigation only: no login, playback, account inspection, or exported user data. */
class YouTubeCatalogRefreshUiDeviceTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val context = inst.targetContext
    private val prefsIdle = YouTubePrefsIdleGate(context)
    private var stageChanged: ((String) -> Unit)? = null

    @Test fun formalMusicCacheRefreshAndDefaultDateSearchKeepCompleteHundredCardBatches() = runBlocking<Unit> {
        assumeTrue(InstrumentationRegistry.getArguments().getString("youtubeCatalogRefreshUiProbe") == "true")
        val started = SystemClock.elapsedRealtime()
        val proof = JSONObject().put("status", "running").put("credentialsExported", false)
            .put("userDataExported", false).put("settingsRestored", false)
        val file = File(context.filesDir, "youtube-catalog-refresh-ui-742.json")
        fun save() { proof.put("elapsedMs", SystemClock.elapsedRealtime() - started); file.writeText(proof.toString(2)) }
        stageChanged = { proof.put("stage", it); save() }
        try { returnToMainAndStopYouTube() }
        catch (failure: Throwable) {
            proof.put("status", "failed").put("setupFailed", true); save(); stageChanged = null; throw failure
        }
        val prefs = context.getSharedPreferences("youtube", Context.MODE_PRIVATE)
        // Known keys only. Keep original strings privately, including absence, for exact restoration.
        val strings = listOf("catalogRoute", "lastVideo", "queue").associateWith { prefs.getString(it, null) }
        val flags = listOf("autoLoad", "searchHistoryEnabled", "onlineSearchSuggestionsEnabled", "queueIsManual")
            .associateWith { if (prefs.contains(it)) prefs.getBoolean(it, false) else null }
        val settings = YouTubeSettings(context)
        suspend fun observe(stage: String, section: String, exactHundred: Boolean = true): YouTubeRouteState {
            waitFor(stage) { idle() && if (exactHundred) count() == 100 else count() > 0 }
            awaitSettingsRefresh()
            var route = settings.route()
            withTimeout(10_000) {
                while (route.section != section || route.items.size != count()) {
                    delay(100); awaitSettingsRefresh(); route = settings.route()
                }
            }
            proof.put("${stage}Count", count()).put("${stage}SnapshotCount", route.items.size)
                .put("${stage}SectionMatches", route.section == section)
                .put("${stage}NoPlayback", settings.lastVideo().isEmpty()); save()
            assertEquals("Formal page restored another section", section, route.section)
            assertEquals("Formal page and persisted snapshot differ", count(), route.items.size)
            assertTrue("Catalog navigation started playback", settings.lastVideo().isEmpty())
            assertTrue("Catalog contains invalid or non-video items", route.items.all {
                it.kind == "video" && youtubeVideoId(it.id) == it.id && it.title.isNotBlank()
            })
            assertEquals("Catalog contains duplicate videos", route.items.size, route.items.map { it.id }.toSet().size)
            return route
        }
        save()
        try {
            assertTrue(prefs.edit().putString("catalogRoute", YouTubeRouteState(section = "音乐").encode())
                .putString("lastVideo", "").putBoolean("autoLoad", false)
                .putBoolean("searchHistoryEnabled", false).putBoolean("onlineSearchSuggestionsEnabled", false).commit())
            inst.setInTouchMode(false)
            waitFor("main_entry") { nodes().any { it.isVisibleToUser && it.text?.toString() == "YouTube" } }
            click("YouTube")
            waitFor("module_entry") { moduleVisible() }
            observe("musicFirst", "音乐")
            proof.put("musicBackend", youtubeMusicBackend("default", YouTubeMusicFilter())); save()

            click("首页")
            observe("homeDefault", "首页", exactHundred = false)
            val sourceLimited = nodes().mapNotNull { it.text?.toString() }.any {
                it.startsWith("来源本批仅返回") && it.endsWith("已加载全部可用内容")
            }
            proof.put("homeBackend", youtubeCatalogBackend("首页", YouTubeSearchFilter(), false))
                .put("homeSourceExplicitlyLimited", sourceLimited); save()
            assertTrue("Home returned fewer than 100 without an explicit exhausted-source notice", count() == 100 || sourceLimited)

            click("音乐")
            observe("musicCached", "音乐")
            val cacheMessage = nodes().any { it.text?.toString()?.startsWith("已读取近期缓存") == true }
            proof.put("completeMusicCacheObserved", cacheMessage); save()
            assertTrue("Returning to music did not use its complete cached batch", cacheMessage)

            click("刷新")
            waitFor("music_refresh_busy", 10_000) { !idle() }
            proof.put("refreshBusyObserved", true); save()
            observe("musicRefreshed", "音乐")

            click("搜索")
            waitFor("search_input") { nodes().any { it.className?.toString() == "android.widget.EditText" } }
            val input = nodes().first { it.className?.toString() == "android.widget.EditText" }
            prefsIdle.markUiAction()
            assertTrue(input.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, "science")
            }))
            // Wait for the new editor value to finish composing before selecting the rightmost search action.
            var submit: AccessibilityNodeInfo? = null
            waitFor("search_submit_ready", 10_000) {
                val current = nodes()
                val searches = current.filter { it.isVisibleToUser && it.text?.toString() == "搜索" }
                submit = searches.maxByOrNull { it.boundsCenterX() }
                current.any { it.className?.toString() == "android.widget.EditText" && it.text?.toString() == "science" } && searches.size >= 2
            }
            // API30 may retain the previous action's virtual parent ID after a section transition.
            // Verify the real, visible submit button through an actual touch instead of that cached action.
            val bounds = android.graphics.Rect().also { requireNotNull(submit).getBoundsInScreen(it) }
            val touchAt = SystemClock.uptimeMillis()
            prefsIdle.markUiAction()
            for (action in listOf(android.view.MotionEvent.ACTION_DOWN, android.view.MotionEvent.ACTION_UP)) {
                val event = android.view.MotionEvent.obtain(touchAt, SystemClock.uptimeMillis(), action, bounds.exactCenterX(), bounds.exactCenterY(), 0)
                try { inst.sendPointerSync(event) } finally { event.recycle() }
            }
            proof.put("searchSubmitUsesActualTouch", true); save()
            val search = observe("searchDefault", "搜索")
            proof.put("searchBackend", youtubeSearchBackend(search.searchFilter, false))
                .put("ownedQueryMatches", search.query == "science")
                .put("defaultDateAndNoExtraFiltersPreserved", search.searchFilter == YouTubeSearchFilter()); save()
            assertEquals("Default search unexpectedly changed date or added filters", YouTubeSearchFilter(), search.searchFilter)
            assertTrue("Default search did not use the owned query", search.query == "science")
            proof.put("status", "passed")
        } catch (failure: Throwable) {
            val observedNodes = nodes()
            val known = setOf("搜索", "搜索筛选", "语音搜索", "搜索历史", "刷新")
            val controls = observedNodes.filter { it.className?.toString() == "android.widget.EditText" ||
                it.text?.toString() in known || it.contentDescription?.toString() in known }.map { node ->
                val bounds = android.graphics.Rect().also { node.getBoundsInScreen(it) }
                JSONObject().put("kind", if (node.className?.toString() == "android.widget.EditText") "editor" else "action")
                    .put("knownText", node.text?.toString()?.takeIf { it in known }.orEmpty())
                    .put("knownDescription", node.contentDescription?.toString()?.takeIf { it in known }.orEmpty())
                    .put("editorMatchesOwnedQuery", node.text?.toString() == "science").put("editorContainsOwnedQuery", node.text?.toString()?.contains("science") == true)
                    .put("visible", node.isVisibleToUser).put("left", bounds.left).put("right", bounds.right).put("top", bounds.top)
            }
            proof.put("status", "failed").put("failureStage", proof.optString("stage"))
                .put("failureUiCount", count()).put("failureUiBusy", !idle()).put("knownSearchControls", org.json.JSONArray(controls))
            if (moduleVisible() && observedNodes.any { it.className?.toString() == "android.widget.EditText" && it.text?.toString()?.contains("science") == true }) {
                inst.uiAutomation.takeScreenshot()?.let { bitmap ->
                    File(context.filesDir, "youtube-catalog-search-owned-failure-742.png").outputStream().use { bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }; bitmap.recycle()
                }
            }
            throw failure
        } finally {
            try {
                try { returnToMainAndStopYouTube() }
                finally {
                    stopYouTubeProcess(); awaitSettingsRefresh()
                    val editor = prefs.edit()
                    strings.forEach { (key, value) -> if (value == null) editor.remove(key) else editor.putString(key, value) }
                    flags.forEach { (key, value) -> if (value == null) editor.remove(key) else editor.putBoolean(key, value) }
                    assertTrue("Restoring test-local preferences failed", editor.commit())
                    awaitSettingsRefresh()
                    assertTrue("Original route, last video or queue was not restored", strings.all { (key, value) -> prefs.getString(key, null) == value })
                    assertTrue("Original settings were not restored", flags.all { (key, value) ->
                        if (value == null) !prefs.contains(key) else prefs.contains(key) && prefs.getBoolean(key, !value) == value
                    })
                    proof.put("settingsRestored", true)
                }
            } catch (cleanup: Throwable) {
                proof.put("status", "failed").put("cleanupFailed", true); throw cleanup
            } finally { save(); stageChanged = null }
        }
    }

    private fun nodes(): List<AccessibilityNodeInfo> {
        fun descendants(node: AccessibilityNodeInfo): List<AccessibilityNodeInfo> {
            // API30 refreshes only this node; a reused toolbar child may still say the previous page's "刷新".
            if (!node.refresh()) return emptyList()
            return listOf(node) + (0 until node.childCount).flatMap { node.getChild(it)?.let(::descendants).orEmpty() }
        }
        if (android.os.Build.VERSION.SDK_INT >= 34) inst.uiAutomation.clearCache() else inst.uiAutomation.rootInActiveWindow?.refresh()
        return inst.uiAutomation.rootInActiveWindow?.let(::descendants).orEmpty().also(prefsIdle::observeUi)
    }
    private fun idle() = nodes().none { it.text?.toString() == "正在连接 YouTube…" }
    private fun count() = nodes().mapNotNull { it.text?.toString() }.firstNotNullOfOrNull {
        Regex("^(\\d+)个视频$").matchEntire(it)?.groupValues?.get(1)?.toIntOrNull()
    } ?: 0
    private fun moduleVisible() = nodes().any { it.text?.toString() == "返回 Freedesk" }
    private fun performClick(node: AccessibilityNodeInfo) {
        var action = node
        while (!action.isClickable) action = requireNotNull(action.parent)
        prefsIdle.markUiAction()
        assertTrue("Formal action did not accept the click", action.performAction(AccessibilityNodeInfo.ACTION_CLICK))
    }
    private fun click(label: String) = performClick(nodes().first { it.isVisibleToUser && it.text?.toString() == label })
    private fun AccessibilityNodeInfo.boundsCenterX() = android.graphics.Rect().also { getBoundsInScreen(it) }.centerX()
    private fun AccessibilityNodeInfo.boundsLeft() = android.graphics.Rect().also { getBoundsInScreen(it) }.left
    private suspend fun waitFor(stage: String, timeout: Long = 90_000, condition: () -> Boolean) {
        stageChanged?.invoke(stage)
        withTimeout(timeout) { while (!condition()) delay(100) }
    }
    private suspend fun awaitSettingsRefresh() {
        withTimeout(5_000) { while (true) { nodes(); if (prefsIdle.refresh()) break; delay(100) } }
    }
    private suspend fun returnToMainAndStopYouTube() {
        prefsIdle.markUiAction()
        inst.startActivitySync(Intent(context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP))
        waitFor("main_before_setup_or_restore") { !moduleVisible() && nodes().any { it.isVisibleToUser && it.text?.toString() == "YouTube" } }
        stopYouTubeProcess(); awaitSettingsRefresh()
    }
    private suspend fun stopYouTubeProcess() {
        val manager = context.getSystemService(ActivityManager::class.java)
        fun children() = requireNotNull(manager.runningAppProcesses).filter {
            it.processName == context.packageName + ":youtube" && it.uid == context.applicationInfo.uid
        }
        children().forEach { child ->
            check(child.pid != android.os.Process.myPid())
            android.os.Process.killProcess(child.pid)
        }
        withTimeout(10_000) { while (children().isNotEmpty()) delay(100) }
    }
}
