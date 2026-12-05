package com.freedesk.tv

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.KeyEvent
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

class YouTubeTvTypedSearchUiDeviceTest {
    private var phaseChanged: ((String) -> Unit)? = null
    private var diagnosticRequested: ((String) -> Unit)? = null

    @Test fun formalRelevanceSearchLoadsHundredVideosAndChannelsAndReturnsAfterRapidChannelClicks() = runBlocking<Unit> {
        assumeTrue(InstrumentationRegistry.getArguments().getString("youtubeSignedPlaybackProbe") == "true")
        returnToMainAndStopYouTube()
        val settings = YouTubeSettings(context)
        refreshSettings()
        val oldHistory = settings.searchHistoryEnabled(); val oldOnline = settings.onlineSearchSuggestionsEnabled()
        val oldAutoLoad = settings.autoLoad(); val oldVideo = settings.lastVideo()
        val hadRoute = settings.hasRoute(); val oldRoute = settings.route()
        val oldQueue = settings.queue(); val oldManualQueue = settings.queueIsManual()
        val proof = JSONObject().put("status", "running").put("query", "science")
            .put("credentialsExported", false).put("titlesExported", false).put("channelDirectoryContentVerified", false)
        val file = File(context.filesDir, "youtube-tv-typed-search-ui-740.json")
        val diagnosticStarted = android.os.SystemClock.elapsedRealtime()
        var expectedAnchor: String? = null
        fun save() = file.writeText(proof.toString(2))
        fun diagnostic(key: String) {
            val observed = runCatching {
                refreshSettings()
                val route = settings.route(); val filter = route.searchFilter
                val anchorItem = route.items.firstOrNull { route.anchor == it.kind + it.id }
                val inputFocus = inst.uiAutomation.rootInActiveWindow?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
                val focusedText = inputFocus?.text?.toString().orEmpty()
                val knownSections = setOf("首页", "直播", "音乐", "短视频", "订阅", "搜索", "历史", "账号", "频道", "播放列表")
                JSONObject().put("phase", proof.optString("phase", "setup"))
                    .put("prefsObservation", prefsIdle.diagnostic())
                    .put("elapsedMs", android.os.SystemClock.elapsedRealtime() - diagnosticStarted)
                    .put("uiVideoCount", count("视频")).put("uiChannelCount", count("频道")).put("busy", !idle())
                    .put("routeSection", route.section.takeIf { it in knownSections } ?: "other")
                    .put("queryMatchesScience", route.query == "science")
                    .put("filterType", filter.type).put("filterOrder", filter.order).put("filterDuration", filter.duration)
                    .put("filterDays", filter.days).put("filterLive", filter.live).put("filterHd", filter.hd).put("filterAfterPresent", filter.after.isNotBlank())
                    .put("routeItemsCount", route.items.size).put("routeVideoCount", route.items.count { it.kind == "video" })
                    .put("routeChannelCount", route.items.count { it.kind == "channel" })
                    .put("anchorPresent", route.anchor.isNotBlank()).put("anchorIdMatchesSnapshotItem", anchorItem != null)
                    .put("anchorKindMatchesFilter", anchorItem?.kind == filter.type)
                    .put("inputFocusPresent", inputFocus != null)
                    .put("inputFocusMatchesSnapshotCard", route.items.any { it.title.isNotBlank() && (focusedText == it.title || focusedText.startsWith(it.title + "\n")) })
                    .put("anchorItemInputFocused", anchorItem != null && catalogInputFocused(anchorItem.title))
                    .put("expectedAnchorSet", expectedAnchor != null).put("anchorMatchesExpected", expectedAnchor != null && route.anchor == expectedAnchor)
                    .put("historyEnabled", settings.searchHistoryEnabled()).put("onlineSuggestionsEnabled", settings.onlineSearchSuggestionsEnabled())
                    .put("autoLoadEnabled", settings.autoLoad()).put("lastVideoPresent", settings.lastVideo().isNotBlank())
                    .put("queueCount", settings.queue().size).put("queueUnchanged", settings.queue() == oldQueue && settings.queueIsManual() == oldManualQueue)
            }.getOrElse { JSONObject().put("captureFailureType", it.javaClass.simpleName) }
            proof.put(key, observed)
            runCatching { save() }.exceptionOrNull()?.let { proof.put("diagnosticWriteFailureType", it.javaClass.simpleName) }
        }
        phaseChanged = { phase -> proof.put("phase", phase); save() }
        diagnosticRequested = ::diagnostic
        suspend fun noPlaybackOrQueueChange() {
            awaitSettingsRefresh()
            assertTrue("Search must not start a video", settings.lastVideo().isEmpty())
            assertTrue("Search must not change the queue", settings.queue() == oldQueue)
            assertTrue("Search must not change queue ownership", settings.queueIsManual() == oldManualQueue)
        }
        save()
        try {
            settings.saveSearchHistoryEnabled(false); settings.saveOnlineSearchSuggestionsEnabled(false)
            saveAutoLoad(false); settings.saveLastVideo(""); settings.clearRoute()
            inst.setInTouchMode(false)
            waitFor("main_entry") { nodes().any { it.text?.toString() == "YouTube" && it.isVisibleToUser } }; click("YouTube")
            waitFor("module_entry") { moduleVisible() }; click("搜索")
            waitFor("search_input") { nodes().any { it.className?.toString() == "android.widget.EditText" } }
            assertTrue(performUiAction(nodes().first { it.className?.toString() == "android.widget.EditText" },
                AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply {
                    putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, "science")
                }))
            proof.put("phase", "video_search"); save()
            click("搜索筛选")
            waitFor("video_filter_dialog") { nodes().any { it.text?.toString() == "应用搜索筛选" } }
            click("重置搜索筛选")
            filterClick("视频"); filterClick("不限日期"); filterClick("相关性"); filterClick("不限时长")
            click("应用搜索筛选")
            waitFor("video_ui_100") { count("视频") == 100 && idle() }
            waitFor("video_route_snapshot_100") {
                refreshSettings()
                settings.route().let { it.section == "搜索" && it.query == "science" && it.searchFilter == YouTubeSearchFilter(order = "relevance") && it.items.size == 100 }
            }
            noPlaybackOrQueueChange()
            refreshSettings()
            assertFalse(settings.searchHistoryEnabled()); assertFalse(settings.onlineSearchSuggestionsEnabled()); assertFalse(settings.autoLoad())
            proof.put("videoCount", count("视频")).put("videoSearchNoPlaybackOrQueueChange", true)
                .put("videoGenericMetadataCount", settings.route().items.count { it.metadataText.isNotBlank() }); save()
            proof.put("phase", "channel_search"); save()
            click("搜索筛选"); waitFor("channel_filter_dialog") { nodes().any { it.text?.toString() == "应用搜索筛选" } }
            filterClick("频道"); filterClick("不限日期"); filterClick("相关性")
            assertTrue("Channel type must hide video-only conditions", nodes().none { it.text?.toString() == "仅正在直播" || it.text?.toString() == "4分钟以内" })
            click("应用搜索筛选")
            waitFor("channel_ui_100") { count("频道") == 100 && idle() }
            waitFor("channel_route_snapshot_100") {
                refreshSettings()
                settings.route().let { it.section == "搜索" && it.query == "science" && it.searchFilter == YouTubeSearchFilter(type = "channel", order = "relevance") && it.items.size == 100 }
            }
            noPlaybackOrQueueChange()
            proof.put("channelCount", count("频道")).put("channelSearchNoPlaybackOrQueueChange", true); save()
            val selected = focusChannelByRemote(settings)
            expectedAnchor = "channel" + selected.id
            proof.put("phase", "rapid_channel_navigation"); save()
            assertTrue("Channel input focus was lost before activation", catalogInputFocused(selected.title))
            sendUiKey(KeyEvent.KEYCODE_DPAD_CENTER)
            sendUiKey(KeyEvent.KEYCODE_DPAD_CENTER)
            val heldDownAt = android.os.SystemClock.uptimeMillis()
            prefsIdle.markUiAction()
            inst.sendKeySync(KeyEvent(heldDownAt, heldDownAt, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_CENTER, 0))
            delay(550)
            prefsIdle.markUiAction()
            inst.sendKeySync(KeyEvent(heldDownAt, android.os.SystemClock.uptimeMillis(), KeyEvent.ACTION_UP, KeyEvent.KEYCODE_DPAD_CENTER, 0))
            proof.put("heldConfirmDurationMs", 550)
            proof.put("rapidCenterKeysSent", 2)
            waitFor("channel_open_after_rapid_keys") {
                refreshSettings()
                settings.route().let { it.section == "频道" && it.channel == selected.id }
            }
            proof.put("heldConfirmDidNotLeaveChannel", true)
            refreshSettings()
            assertTrue("Rapid channel clicks lost the search parent", settings.route().parent == "搜索")
            val labels = nodes().filter { it.isVisibleToUser }.mapNotNull { it.text?.toString() }
            val httpCode = labels.firstNotNullOfOrNull { Regex("(?i)\\bHTTP\\s+([1-5][0-9]{2})").find(it)?.groupValues?.get(1)?.toIntOrNull() }
            proof.put("channelDirectoryHttpCode", httpCode ?: JSONObject.NULL)
                .put("channelQuotaErrorVisible", labels.any { Regex("(?i)quotaExceeded|QUOTA_EXCEEDED|RESOURCE_EXHAUSTED|dailyLimitExceeded|rateLimitExceeded").containsMatchIn(it) })
            // Only navigation is under test here; channel contents may still require the Data API.
            sendUiKey(KeyEvent.KEYCODE_BACK)
            waitFor("return_to_channel_search_100") {
                refreshSettings()
                moduleVisible() && count("频道") == 100 && idle() && settings.route().let {
                    it.section == "搜索" && it.query == "science" && it.searchFilter == YouTubeSearchFilter(type = "channel", order = "relevance")
                } && nodes().any { it.className?.toString() == "android.widget.EditText" && it.text?.toString() == "science" }
            }
            noPlaybackOrQueueChange()
            proof.put("channelRapidClickReturnsToSearch", true).put("noPlaybackOrQueueSideEffects", true).put("status", "passed")
        } catch (failure: Throwable) {
            proof.put("status", "failed").put("failureType", failure.javaClass.simpleName).put("failurePhase", proof.optString("phase"))
            diagnostic("failureUi")
            throw failure
        } finally {
            diagnostic("finallyUi")
            try {
                try {
                    if (nodes().any { it.text?.toString() == "应用搜索筛选" }) { sendUiKey(KeyEvent.KEYCODE_BACK); delay(250) }
                    if (moduleVisible()) { click("返回 Freedesk"); waitFor("cleanup_module_exit") { !moduleVisible() } }
                } finally {
                    phaseChanged?.invoke("cleanup_stop_and_restore")
                    stopYouTubeProcess()
                    refreshSettings(); settings.saveSearchHistoryEnabled(oldHistory)
                    refreshSettings(); assertTrue("History setting restoration failed", settings.searchHistoryEnabled() == oldHistory)
                    settings.saveOnlineSearchSuggestionsEnabled(oldOnline)
                    refreshSettings(); assertTrue("Online suggestions restoration failed", settings.onlineSearchSuggestionsEnabled() == oldOnline)
                    saveAutoLoad(oldAutoLoad)
                    refreshSettings(); assertTrue("Auto-load setting restoration failed", settings.autoLoad() == oldAutoLoad)
                    settings.saveQueue(oldQueue, oldManualQueue)
                    refreshSettings(); assertTrue("Queue restoration failed", settings.queue() == oldQueue && settings.queueIsManual() == oldManualQueue)
                    settings.saveLastVideo(oldVideo)
                    refreshSettings(); assertTrue("Last video restoration failed", settings.lastVideo() == oldVideo)
                    if (hadRoute) settings.saveRoute(oldRoute) else settings.clearRoute()
                    refreshSettings(); assertTrue("Route restoration failed", settings.hasRoute() == hadRoute && settings.route() == oldRoute)
                    proof.put("localSettingsRestored", true)
                }
            } catch (cleanup: Throwable) {
                proof.put("status", "failed").put("cleanupFailureType", cleanup.javaClass.simpleName)
                diagnostic("cleanupUi")
                throw cleanup
            } finally { save(); phaseChanged = null; diagnosticRequested = null }
        }
    }

    private val inst = InstrumentationRegistry.getInstrumentation()
    private val context = inst.targetContext
    private val prefsIdle = YouTubePrefsIdleGate(context)
    private fun refreshSettings(): Boolean { nodes(); return prefsIdle.refresh() }
    private suspend fun awaitSettingsRefresh() {
        withTimeout(5_000) { while (!refreshSettings()) delay(100) }
    }
    private fun sendUiKey(code: Int) { prefsIdle.markUiAction(); inst.sendKeyDownUpSync(code) }
    private fun performUiAction(node: AccessibilityNodeInfo, action: Int, arguments: Bundle? = null): Boolean {
        prefsIdle.markUiAction()
        return node.performAction(action, arguments)
    }
    private fun saveAutoLoad(value: Boolean) {
        // Synchronous local write before another process starts or preferences are restored.
        assertTrue(context.getSharedPreferences("youtube", Context.MODE_PRIVATE).edit().putBoolean("autoLoad", value).commit())
    }
    private suspend fun stopYouTubeProcess() {
        val manager = context.getSystemService(ActivityManager::class.java)
        fun children() = requireNotNull(manager.runningAppProcesses).filter {
            it.processName == context.packageName + ":youtube" && it.uid == context.applicationInfo.uid
        }
        for (child in children()) {
            check(child.pid != android.os.Process.myPid()) { "Refusing to stop the instrumentation process" }
            android.os.Process.killProcess(child.pid)
        }
        withTimeout(10_000) { while (children().isNotEmpty()) delay(100) }
    }
    private suspend fun returnToMainAndStopYouTube() {
        prefsIdle.markUiAction()
        inst.startActivitySync(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP))
        waitFor("main_before_isolated_setup") { !moduleVisible() && nodes().any { it.text?.toString() == "YouTube" && it.isVisibleToUser } }
        stopYouTubeProcess(); refreshSettings()
    }
    private fun nodes(): List<AccessibilityNodeInfo> {
        fun descendants(node: AccessibilityNodeInfo): List<AccessibilityNodeInfo> = listOf(node) +
            (0 until node.childCount).flatMap { node.getChild(it)?.let(::descendants).orEmpty() }
        if (android.os.Build.VERSION.SDK_INT >= 34) inst.uiAutomation.clearCache() else inst.uiAutomation.rootInActiveWindow?.refresh()
        return inst.uiAutomation.rootInActiveWindow?.let(::descendants).orEmpty().also(prefsIdle::observeUi)
    }
    private fun catalogCards(title: String): List<AccessibilityNodeInfo> = buildList {
        for (entry in nodes()) {
            val text = entry.text?.toString().orEmpty()
            if (text != title && !text.startsWith("$title\n")) continue
            var target = entry
            while (!target.isClickable) target = target.parent ?: break
            if (target.isClickable && target.isVisibleToUser && target !in this) add(target)
        }
    }
    private fun inputFocused(node: AccessibilityNodeInfo): Boolean {
        node.refresh()
        val focus = inst.uiAutomation.rootInActiveWindow?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        focus?.refresh()
        fun visit(current: AccessibilityNodeInfo, depth: Int): Boolean = depth <= 32 &&
            (current.isFocused || current == focus || (0 until current.childCount).any { current.getChild(it)?.let { child -> visit(child, depth + 1) } == true })
        return visit(node, 0)
    }
    private fun catalogInputFocused(title: String) = catalogCards(title).any { inputFocused(it) }
    private fun focusedAction(text: String) = runCatching { inputFocused(action(text)) }.getOrDefault(false)
    private suspend fun key(code: Int) { sendUiKey(code); delay(180); nodes() }
    private suspend fun focusChannelByRemote(settings: YouTubeSettings): YouTubeItem {
        // Move focus only; do not activate Home or rely on ACTION_FOCUS's virtual focus.
        phaseChanged?.invoke("channel_focus_sidebar")
        repeat(6) { key(KeyEvent.KEYCODE_DPAD_LEFT) }
        repeat(12) { if (!focusedAction("首页")) key(KeyEvent.KEYCODE_DPAD_UP) }
        assertTrue("Remote cannot reach the sidebar input focus", focusedAction("首页"))
        phaseChanged?.invoke("channel_focus_grid")
        key(KeyEvent.KEYCODE_DPAD_RIGHT)
        repeat(12) {
            delay(350); awaitSettingsRefresh()
            diagnosticRequested?.invoke("focusProgress")
            val route = settings.route()
            val selected = route.items.firstOrNull { item -> item.kind == "channel" && route.anchor == "channel" + item.id &&
                item.title.isNotBlank() && catalogInputFocused(item.title) }
            if (selected != null) {
                delay(200); awaitSettingsRefresh()
                assertTrue("Channel focus must stay stable before activation", settings.route().anchor == "channel" + selected.id && catalogInputFocused(selected.title))
                return selected
            }
            key(KeyEvent.KEYCODE_DPAD_DOWN)
        }
        error("Remote cannot reach a channel card input focus")
    }
    private fun action(text: String): AccessibilityNodeInfo {
        var node = nodes().first { it.text?.toString() == text && it.isVisibleToUser }
        while (!node.isClickable) node = requireNotNull(node.parent)
        return node
    }
    private fun click(text: String) { assertTrue(performUiAction(action(text), AccessibilityNodeInfo.ACTION_CLICK)) }
    private suspend fun filterClick(text: String) {
        repeat(12) {
            if (nodes().any { it.text?.toString() == text && it.isVisibleToUser }) { click(text); delay(150); return }
            nodes().firstOrNull { it.isScrollable }?.let { performUiAction(it, AccessibilityNodeInfo.ACTION_SCROLL_FORWARD) }; delay(150)
        }
        error("Requested filter action unavailable")
    }
    private fun idle() = nodes().none { it.text?.toString() == "正在连接 YouTube…" }
    private fun count(kind: String) = nodes().mapNotNull { it.text?.toString() }
        .firstOrNull { it.matches(Regex("\\d+个$kind")) }?.removeSuffix("个$kind")?.toIntOrNull() ?: 0
    private fun moduleVisible() = nodes().any { it.text?.toString() == "返回 Freedesk" }
    private suspend fun waitFor(stage: String, condition: () -> Boolean) {
        phaseChanged?.invoke(stage)
        diagnosticRequested?.invoke("waitStart")
        try {
            withTimeout(90_000) {
                var nextDiagnostic = android.os.SystemClock.elapsedRealtime() + 5000
                while (!condition()) {
                    val now = android.os.SystemClock.elapsedRealtime()
                    if (now >= nextDiagnostic) { diagnosticRequested?.invoke("waitProgress"); nextDiagnostic = now + 5000 }
                    delay(100)
                }
            }
            diagnosticRequested?.invoke("waitDone")
        } finally { diagnosticRequested?.invoke("waitFinally") }
    }
}

/** Avoid cross-process preference recovery while the YouTube writer is updating its UI and file. */
internal class YouTubePrefsIdleGate(private val context: Context) {
    private data class UiSignature(val busy: Boolean, val labels: List<Int>, val nodes: List<List<Int>>, val inputFocus: Int?)
    private var signature: UiSignature? = null
    private var stableSince = android.os.SystemClock.elapsedRealtime()
    private var lastAction = stableSince
    private var busy = true
    private var deferred = true
    private var backupPresent = false
    private var childPresent = true

    fun markUiAction() {
        lastAction = android.os.SystemClock.elapsedRealtime()
        stableSince = lastAction
        signature = null
        deferred = true
    }

    fun observeUi(nodes: List<AccessibilityNodeInfo>) {
        val visible = nodes.filter { it.isVisibleToUser }
        val labels = visible.mapNotNull { if (it.isPassword) null else it.text?.toString() }
        busy = labels.any { it == "正在连接 YouTube…" || it == "等待手机授权…" }
        // Only private in-memory identities are compared; no labels, node IDs, or focus text are exported.
        val next = UiSignature(busy, labels.filter { label ->
            label.matches(Regex("\\d+个(?:视频(?:（有效且已去重）)?|频道|播放列表)")) ||
                label in setOf("返回 Freedesk", "YouTube模块设置", "本机搜索历史", "应用搜索筛选") ||
                listOf("首页 · ", "频道 · ", "播放列表 · ").any { label.startsWith(it) }
        }.map { it.hashCode() }, visible.map { node ->
            val bounds = android.graphics.Rect().also(node::getBoundsInScreen)
            listOf(node.hashCode(), node.className?.hashCode() ?: 0, bounds.left, bounds.top, bounds.right, bounds.bottom,
                if (node.isFocused) 1 else 0, if (node.isEnabled) 1 else 0, if (node.isSelected) 1 else 0)
        }, nodes.firstOrNull()?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)?.hashCode())
        if (next != signature) {
            signature = next
            stableSince = android.os.SystemClock.elapsedRealtime()
            deferred = true
        }
    }

    @Suppress("DEPRECATION")
    fun refresh(): Boolean {
        val now = android.os.SystemClock.elapsedRealtime()
        val processes = context.getSystemService(ActivityManager::class.java).runningAppProcesses
        childPresent = processes == null || processes.any {
            it.processName == context.packageName + ":youtube" && it.uid == context.applicationInfo.uid
        }
        backupPresent = File(context.applicationInfo.dataDir, "shared_prefs/youtube.xml.bak").exists()
        deferred = childPresent && (busy || signature == null || now - stableSince < 800 || now - lastAction < 800 || backupPresent)
        if (deferred) return false
        // With the child stopped, ordinary setup/cleanup reload may recover a leftover backup.
        context.getSharedPreferences("youtube", Context.MODE_MULTI_PROCESS)
        return true
    }

    fun diagnostic(): JSONObject {
        val now = android.os.SystemClock.elapsedRealtime()
        return JSONObject().put("prefsRefreshDeferred", deferred).put("prefsUiBusy", busy)
            .put("prefsUiStableMs", (now - stableSince).coerceAtLeast(0))
            .put("prefsSinceActionMs", (now - lastAction).coerceAtLeast(0))
            .put("prefsBackupPresent", backupPresent).put("prefsChildPresent", childPresent)
    }
}
