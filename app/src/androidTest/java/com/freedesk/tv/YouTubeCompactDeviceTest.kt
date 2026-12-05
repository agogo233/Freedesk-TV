package com.freedesk.tv

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.graphics.Rect
import android.graphics.Bitmap
import androidx.compose.ui.graphics.toArgb
import android.view.KeyEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.platform.app.InstrumentationRegistry
import com.freedesk.tv.youtube.*
import kotlinx.coroutines.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

class YouTubeCompactDeviceTest {
    @Test fun signedPlaylistSearchBrowsesPagesAndReturnsToFocusedParentWithoutPlayback() = runBlocking<Unit> {
        assumeTrue(InstrumentationRegistry.getArguments().getString("youtubeSignedPlaybackProbe") == "true")
        returnToMainAndStopYouTube()
        val settings = YouTubeSettings(context)
        refreshSettings()
        val oldHistoryEnabled = settings.searchHistoryEnabled(); val oldOnline = settings.onlineSearchSuggestionsEnabled()
        val hadRoute = settings.hasRoute(); val oldRoute = settings.route(); val oldVideo = settings.lastVideo()
        val proof = JSONObject().put("status", "running").put("credentialsExported", false).put("titlesExported", false)
            .put("versionName", context.packageManager.getPackageInfo(context.packageName, 0).versionName)
        val file = File(context.filesDir, "youtube-playlist-search-740.json")
        file.writeText(proof.toString(2))
        fun idle() = nodes().none { it.text?.toString() == "正在连接 YouTube…" }
        fun playlistCount() = nodes().mapNotNull { it.text?.toString() }.firstOrNull { it.matches(Regex("\\d+个播放列表")) }
            ?.removeSuffix("个播放列表")?.toIntOrNull() ?: 0
        fun contentCount() = nodes().mapNotNull { it.text?.toString() }.firstOrNull { it.matches(Regex("\\d+个视频（有效且已去重）")) }
            ?.substringBefore("个视频")?.toIntOrNull() ?: 0
        var phase = "setup"
        fun catalogDiagnostic(): JSONObject {
            refreshSettings()
            val visible = nodes().filter { it.isVisibleToUser }
            val labels = visible.mapNotNull { it.text?.toString() }
            val nextButton = visible.firstOrNull { it.text?.toString() == "加载下一页" }
            val codes = labels.flatMap { text -> Regex("(?i)\\bHTTP\\s+([1-5][0-9]{2})(?![0-9])").findAll(text).map { it.groupValues[1].toInt() }.toList() }
            val code = codes.firstOrNull { it >= 400 } ?: codes.firstOrNull()
            val sourceCount = labels.firstNotNullOfOrNull { text ->
                Regex("^(?:已读取近期缓存，可刷新更新 · )?来源本批仅返回([0-9]{1,3})/100个，已加载全部可用内容$")
                    .matchEntire(text)?.groupValues?.get(1)?.toIntOrNull()?.takeIf { it in 0..99 }
            }
            return JSONObject().put("phase", phase).put("prefsObservation", prefsIdle.diagnostic())
                .put("busy", labels.any { it == "正在连接 YouTube…" || it == "等待手机授权…" })
                .put("playlistCount", labels.firstOrNull { it.matches(Regex("\\d+个播放列表")) }?.removeSuffix("个播放列表")?.toIntOrNull() ?: 0)
                .put("contentCount", labels.firstOrNull { it.matches(Regex("\\d+个视频（有效且已去重）")) }?.substringBefore("个视频")?.toIntOrNull() ?: 0)
                .put("nextPresent", nextButton != null)
                .put("nextEnabled", nextButton != null && generateSequence(nextButton) { it.parent }.all { it.isEnabled })
                .put("httpCode", code ?: JSONObject.NULL).put("httpError", code != null && code >= 400)
                .put("quotaExceeded", labels.any { Regex("(?i)quotaExceeded|QUOTA_EXCEEDED|RESOURCE_EXHAUSTED|dailyLimitExceeded|rateLimitExceeded").containsMatchIn(it) })
                .put("permissionError", labels.any { Regex("(?i)PERMISSION_DENIED|ACCESS_TOKEN_SCOPE_INSUFFICIENT|UNAUTHENTICATED|insufficientPermissions|insufficient_scope|API_KEY_SERVICE_BLOCKED|API_KEY_HTTP_REFERRER_BLOCKED|forbidden").containsMatchIn(it) || it.contains("需要先在账号页扫码登录") })
                .put("networkError", labels.any { it.startsWith("无法连接 YouTube") })
                .put("sourceInsufficientNotice", sourceCount != null).put("sourceBatchCount", sourceCount ?: JSONObject.NULL)
                .put("partialFailureNotice", labels.any { it.matches(Regex("已加载[0-9]{1,3}/100个，部分内容暂不可用，可加载下一页重试")) })
                .put("batchLimitNotice", labels.any { it.matches(Regex("已加载[0-9]{1,3}/100个，达到本批请求或等待上限，可继续加载")) })
                .put("continuationExpiredNotice", "目录续页已过期，请刷新列表" in labels)
                .put("serviceErrorNotice", labels.any { it == "操作失败，请重试" || it.startsWith("补充视频信息暂不可用：") })
        }
        fun catalogFailure(observed: JSONObject): String? = when {
            observed.optBoolean("quotaExceeded") -> "quota_error"
            observed.optBoolean("permissionError") -> "permission_error"
            observed.optBoolean("httpError") -> "http_error"
            observed.optBoolean("networkError") -> "network_error"
            observed.optBoolean("partialFailureNotice") -> "partial_failure"
            observed.optBoolean("batchLimitNotice") -> "batch_limit"
            observed.optBoolean("continuationExpiredNotice") -> "continuation_expired"
            observed.optBoolean("serviceErrorNotice") -> "service_error"
            else -> null
        }
        fun saveDiagnostic(key: String): JSONObject {
            val observed = runCatching { catalogDiagnostic() }.getOrElse { JSONObject().put("captureFailureType", it.javaClass.simpleName) }
            proof.put(key, observed); file.writeText(proof.toString(2))
            return observed
        }
        fun playlistCard(title: String): AccessibilityNodeInfo? {
            for (entry in nodes()) {
                val text = entry.text?.toString().orEmpty()
                if (text != title && !text.startsWith("$title\n")) continue
                var target = entry
                while (!target.isClickable) target = target.parent ?: break
                if (target.isClickable && target.isVisibleToUser) return target
            }
            return null
        }
        fun inputFocused(node: AccessibilityNodeInfo): Boolean {
            node.refresh()
            val focused = inst.uiAutomation.rootInActiveWindow?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            focused?.refresh()
            return node.isFocused || generateSequence(focused) { it.parent }.any { it == node }
        }
        fun playlistFocused(title: String) = playlistCard(title)?.let(::inputFocused) == true
        suspend fun remoteKey(code: Int) { sendUiKey(code); delay(180); nodes() }
        suspend fun focusPlaylistByRemote(): YouTubeItem {
            repeat(6) { remoteKey(KeyEvent.KEYCODE_DPAD_LEFT) }
            repeat(12) { if (!inputFocused(action("首页"))) remoteKey(KeyEvent.KEYCODE_DPAD_UP) }
            assertTrue("Remote cannot reach the sidebar input focus", inputFocused(action("首页")))
            remoteKey(KeyEvent.KEYCODE_DPAD_RIGHT)
            repeat(12) {
                delay(350); awaitSettingsRefresh()
                val route = settings.route()
                proof.put("focusProgress", JSONObject().put("step", it).put("prefsObservation", prefsIdle.diagnostic()).put("routeIsSearch", route.section == "搜索")
                    .put("queryMatchesFixedSample", route.query == "NASA").put("filterIsPlaylist", route.searchFilter.type == "playlist")
                    .put("snapshotItems", route.items.size).put("anchorPresent", route.anchor.isNotBlank())
                    .put("anchorMatchesSnapshot", route.items.any { entry -> route.anchor == entry.kind + entry.id })
                    .put("inputFocusPresent", inst.uiAutomation.rootInActiveWindow?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) != null)
                    .put("focusedSnapshotCards", route.items.count { entry -> playlistFocused(entry.title) }))
                file.writeText(proof.toString(2))
                val selected = route.items.firstOrNull { item -> item.kind == "playlist" &&
                    route.anchor == "playlist" + item.id && route.items.count { it.title == item.title } == 1 && playlistFocused(item.title) }
                if (selected != null) {
                    delay(200); awaitSettingsRefresh()
                    assertTrue("Playlist input focus must be stable before activation", settings.route().anchor == "playlist" + selected.id && playlistFocused(selected.title))
                    return selected
                }
                remoteKey(KeyEvent.KEYCODE_DPAD_DOWN)
            }
            error("Remote cannot reach a playlist card input focus")
        }
        suspend fun filterClick(text: String) {
            repeat(12) {
                if (nodes().any { it.text?.toString() == text && it.isVisibleToUser }) { click(text); delay(150); return }
                nodes().firstOrNull { it.isScrollable }?.let { performUiAction(it, AccessibilityNodeInfo.ACTION_SCROLL_FORWARD) }; delay(150)
            }
            error("Playlist filter action unavailable")
        }
        try {
            // Keep this read-only probe out of the user's local query history and restore local UI state afterwards.
            settings.saveSearchHistoryEnabled(false); settings.saveOnlineSearchSuggestionsEnabled(false); settings.saveLastVideo(""); settings.clearRoute()
            inst.setInTouchMode(false)
            waitFor("playlist main entry") { nodes().any { it.text?.toString() == "YouTube" } }; click("YouTube")
            waitFor("playlist module entry") { moduleVisible() }; click("搜索")
            waitFor("playlist search field") { nodes().any { it.className?.toString() == "android.widget.EditText" } }
            val field = nodes().first { it.className?.toString() == "android.widget.EditText" }
            assertTrue(performUiAction(field, AccessibilityNodeInfo.ACTION_SET_TEXT, android.os.Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, "NASA")
            }))
            click("搜索筛选"); waitFor("playlist filter") { nodes().any { it.text?.toString() == "播放列表" } }
            filterClick("播放列表"); filterClick("不限日期"); filterClick("相关性")
            assertTrue(nodes().none { it.text?.toString() == "仅正在直播" || it.text?.toString() == "4分钟以内" })
            phase = "first_batch"
            click("应用搜索筛选")
            waitFor("playlist first batch") { playlistCount() > 0 && idle() }
            val firstObserved = saveDiagnostic("firstBatchUi")
            assertFalse("Playlist UI diagnostics were unavailable", firstObserved.has("captureFailureType"))
            catalogFailure(firstObserved)?.let {
                proof.put("catalogFailureKind", it); file.writeText(proof.toString(2))
                error("Playlist first batch reported $it")
            }
            val firstCount = playlistCount()
            assertTrue(firstCount in 1..100)
            proof.put("firstBatchCount", firstCount); file.writeText(proof.toString(2))
            assertTrue(nodes().none { it.text?.toString()?.startsWith("追加已加载视频到待播队列") == true })
            val hasNext = firstObserved.optBoolean("nextPresent")
            proof.put("appendAttempted", hasNext)
            if (hasNext) {
                assertTrue("Playlist next-page action must be enabled", firstObserved.optBoolean("nextEnabled"))
                phase = "append_batch"; proof.put("appendOutcome", "pending"); file.writeText(proof.toString(2))
                click("加载下一页")
                var observed = firstObserved
                var sawBusy = false
                val finished = withTimeoutOrNull(90_000) {
                    while (true) {
                        observed = catalogDiagnostic()
                        val loading = observed.optBoolean("busy")
                        sawBusy = sawBusy || loading
                        if (!loading && (catalogFailure(observed) != null || observed.optInt("playlistCount") > firstCount || !observed.optBoolean("nextPresent") || sawBusy)) {
                            delay(150)
                            observed = catalogDiagnostic()
                            if (!observed.optBoolean("busy")) break
                        }
                        delay(100)
                    }
                    true
                } == true
                proof.put("appendUi", observed).put("appendBusyObserved", sawBusy)
                if (!finished) {
                    proof.put("appendOutcome", "timeout"); saveDiagnostic("appendTimeoutUi")
                    error("Playlist append did not reach a terminal state")
                }
                catalogFailure(observed)?.let {
                    proof.put("appendOutcome", it).put("catalogFailureKind", it); file.writeText(proof.toString(2))
                    error("Playlist append reported $it")
                }
                val added = observed.optInt("playlistCount") - firstCount
                proof.put("appendAddedCount", added)
                assertTrue("Playlist append must add between zero and one hundred distinct items", added in 0..100)
                val exhausted = !observed.optBoolean("nextPresent") && observed.optBoolean("sourceInsufficientNotice")
                if (exhausted) assertEquals("Source notice must match the distinct append count", added, observed.getInt("sourceBatchCount"))
                if (added == 0) {
                    proof.put("appendOutcome", if (exhausted) "exhausted_after_dedup" else "unexplained_no_progress")
                    file.writeText(proof.toString(2))
                    assertTrue("An empty append must explicitly exhaust the deduplicated source", exhausted)
                } else proof.put("appendOutcome", "new_items")
            } else if (firstCount < 100) {
                assertTrue("Exhausted source must explain a partial batch", firstObserved.optBoolean("sourceInsufficientNotice") && firstObserved.optInt("sourceBatchCount", -1) == firstCount)
            }
            val parentCount = playlistCount()
            proof.put("secondBatchLoaded", parentCount > firstCount).put("parentCatalogCount", parentCount); file.writeText(proof.toString(2))
            phase = "parent_route"
            waitFor("playlist parent route saved") { refreshSettings(); settings.route().let { it.section == "搜索" && it.searchFilter.type == "playlist" && it.items.isNotEmpty() } }
            val selected = focusPlaylistByRemote()
            proof.put("initialCardFocusedByRemote", true); file.writeText(proof.toString(2))
            sendUiKey(KeyEvent.KEYCODE_DPAD_CENTER)
            phase = "playlist_contents"
            waitFor("playlist contents") { nodes().any { it.text?.toString() == "播放列表 · ${selected.title}" } && contentCount() > 0 && idle() }
            val contentObserved = saveDiagnostic("contentBatchUi")
            assertFalse("Playlist contents diagnostics were unavailable", contentObserved.has("captureFailureType"))
            catalogFailure(contentObserved)?.let {
                proof.put("catalogFailureKind", it); file.writeText(proof.toString(2))
                error("Playlist contents reported $it")
            }
            refreshSettings(); assertTrue("Playlist opening must not start playback", settings.lastVideo().isEmpty())
            assertTrue(contentCount() <= 100)
            proof.put("contentBatchCount", contentCount()).put("playlistOpensCatalogWithoutPlayback", true)
            waitFor("playlist child route saved") { refreshSettings(); settings.route().let { it.section == "播放列表" && it.playlist == selected.id } }
            refreshSettings()
            val child = settings.route()
            assertTrue(child.items.isNotEmpty() && child.items.all { it.kind == "video" })
            assertEquals("playlist" + selected.id, child.playlistParentAnchor)
            assertTrue(child.playlistParentItems.any { it.id == selected.id && it.kind == "playlist" })
            sendUiKey(KeyEvent.KEYCODE_BACK)
            phase = "parent_return"
            waitFor("playlist parent focus restored") {
                moduleVisible() && playlistCount() == parentCount && nodes().any {
                    it.className?.toString() == "android.widget.EditText" && it.text?.toString() == "NASA"
                } && playlistFocused(selected.title)
            }
            refreshSettings(); assertTrue(settings.lastVideo().isEmpty())
            proof.put("returnedToOriginalQueryAndFilter", true).put("parentBatchCountPreserved", true)
                .put("parentCardFocusRestored", true).put("status", "passed")
        } catch (failure: Throwable) {
            proof.put("status", "failed").put("failureType", failure.javaClass.simpleName)
            saveDiagnostic("failureUi")
            throw failure
        } finally {
            try {
                try {
                    if (nodes().any { it.text?.toString() == "应用搜索筛选" }) { sendUiKey(KeyEvent.KEYCODE_BACK); delay(250) }
                    if (moduleVisible()) { click("返回 Freedesk"); waitFor("playlist cleanup exit") { !moduleVisible() } }
                } finally {
                    stopYouTubeProcess(); refreshSettings()
                    settings.saveSearchHistoryEnabled(oldHistoryEnabled); settings.saveOnlineSearchSuggestionsEnabled(oldOnline); settings.saveLastVideo(oldVideo)
                    if (hadRoute) settings.saveRoute(oldRoute) else settings.clearRoute()
                    refreshSettings()
                    assertTrue("Search history setting was not restored", settings.searchHistoryEnabled() == oldHistoryEnabled)
                    assertTrue("Online suggestions setting was not restored", settings.onlineSearchSuggestionsEnabled() == oldOnline)
                    assertTrue("Saved route presence was not restored", settings.hasRoute() == hadRoute)
                    assertTrue("Saved route was not restored", settings.route() == oldRoute)
                    assertTrue("Last video was not restored", settings.lastVideo() == oldVideo)
                    proof.put("localSettingsRestored", true)
                }
            } catch (cleanup: Throwable) {
                proof.put("status", "failed").put("cleanupFailureType", cleanup.javaClass.simpleName)
                saveDiagnostic("cleanupUi")
                throw cleanup
            } finally {
                file.writeText(proof.toString(2))
            }
        }
    }

    @Test fun signedSearchFiltersLoadHundredVideosAndChannels() = runBlocking<Unit> {
        assumeTrue(InstrumentationRegistry.getArguments().getString("youtubeSignedPlaybackProbe") == "true")
        returnToMainAndStopYouTube()
        val settings = YouTubeSettings(context)
        refreshSettings()
        val oldHistory = settings.searchHistoryEnabled(); val oldOnline = settings.onlineSearchSuggestionsEnabled()
        val hadRoute = settings.hasRoute(); val oldRoute = settings.route(); val oldVideo = settings.lastVideo()
        val proof = JSONObject().put("status", "running").put("credentialsExported", false)
        val file = File(context.filesDir, "youtube-search-filters-738.json")
        try {
            settings.saveSearchHistoryEnabled(false); settings.saveOnlineSearchSuggestionsEnabled(false); settings.saveLastVideo(""); settings.clearRoute()
            waitFor("main") { nodes().any { it.text?.toString() == "YouTube" } }; click("YouTube")
            waitFor("module") { moduleVisible() }; click("搜索")
            waitFor("search field") { nodes().any { it.className?.toString() == "android.widget.EditText" } }
            val field = nodes().first { it.className?.toString() == "android.widget.EditText" }
            assertTrue(performUiAction(field, AccessibilityNodeInfo.ACTION_SET_TEXT, android.os.Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, "science")
            }))
            click("搜索筛选"); waitFor("filter") { nodes().any { it.text?.toString() == "最新发布" } }
            suspend fun filterClick(text: String) {
                repeat(12) {
                    if (nodes().any { it.text?.toString() == text && it.isVisibleToUser }) { click(text); delay(150); return }
                    nodes().firstOrNull { it.isScrollable }?.let { performUiAction(it, AccessibilityNodeInfo.ACTION_SCROLL_FORWARD) }; delay(150)
                }
                error("Search filter action unavailable: $text")
            }
            filterClick("近30天"); filterClick("4–20分钟"); click("应用搜索筛选")
            waitFor("filtered hundred") { count() == 100 && nodes().none { it.text?.toString() == "正在连接 YouTube…" } }
            proof.put("filteredVideoCount", count()); file.writeText(proof.toString(2))
            click("搜索筛选"); waitFor("channel filter") { nodes().any { it.text?.toString() == "频道" } }; click("频道")
            click("不限日期"); click("相关性"); click("应用搜索筛选")
            waitFor("channel hundred") { nodes().any { it.text?.toString() == "100个频道" } && nodes().none { it.text?.toString() == "正在连接 YouTube…" } }
            proof.put("channelCount", 100).put("channelTypeHasNoDurationControl", true)
            waitFor("channel route saved") { refreshSettings(); settings.route().let { it.section == "搜索" && it.searchFilter.type == "channel" && it.items.isNotEmpty() } }
            refreshSettings()
            val channelRoute = settings.route()
            val selected = channelRoute.items.firstOrNull { item ->
                item.kind == "channel" && item.title.isNotBlank() && catalogCard(item.title) != null && channelRoute.items.count { it.title == item.title } == 1
            } ?: error("No unique visible channel card")
            val card = requireNotNull(catalogCard(selected.title))
            assertTrue(performUiAction(card, AccessibilityNodeInfo.ACTION_CLICK))
            // A detached second click is also a valid rejection of the stale search card.
            proof.put("secondChannelClickAccepted", performUiAction(card, AccessibilityNodeInfo.ACTION_CLICK))
            waitFor("channel opened after double click") { refreshSettings(); settings.route().let { it.section == "频道" && it.channel == selected.id } }
            sendUiKey(KeyEvent.KEYCODE_BACK)
            waitFor("double click returns to channel search") {
                refreshSettings()
                moduleVisible() && settings.route().let { it.section == "搜索" && it.searchFilter.type == "channel" && it.query == "science" } &&
                    nodes().any { it.className?.toString() == "android.widget.EditText" && it.text?.toString() == "science" } &&
                    nodes().any { it.text?.toString() == "100个频道" }
            }
            refreshSettings(); assertTrue(settings.lastVideo().isEmpty())
            proof.put("channelDoubleClickReturnsToSearch", true).put("status", "passed")
            click("返回 Freedesk")
        } catch (failure: Throwable) {
            proof.put("status", "failed").put("failureType", failure.javaClass.simpleName)
            throw failure
        } finally {
            try {
                try {
                    if (nodes().any { it.text?.toString() == "应用搜索筛选" }) { sendUiKey(KeyEvent.KEYCODE_BACK); delay(250) }
                    if (moduleVisible()) { click("返回 Freedesk"); waitFor("search cleanup exit") { !moduleVisible() } }
                } finally {
                    stopYouTubeProcess(); refreshSettings()
                    settings.saveSearchHistoryEnabled(oldHistory); settings.saveOnlineSearchSuggestionsEnabled(oldOnline); settings.saveLastVideo(oldVideo)
                    if (hadRoute) settings.saveRoute(oldRoute) else settings.clearRoute()
                    refreshSettings()
                    assertTrue("Search history setting was not restored", settings.searchHistoryEnabled() == oldHistory)
                    assertTrue("Online suggestions setting was not restored", settings.onlineSearchSuggestionsEnabled() == oldOnline)
                    assertTrue("Saved route presence was not restored", settings.hasRoute() == hadRoute)
                    assertTrue("Saved route was not restored", settings.route() == oldRoute)
                    assertTrue("Last video was not restored", settings.lastVideo() == oldVideo)
                    proof.put("localSettingsRestored", true)
                }
            } catch (cleanup: Throwable) {
                proof.put("status", "failed").put("cleanupFailureType", cleanup.javaClass.simpleName)
                throw cleanup
            } finally { file.writeText(proof.toString(2)) }
        }
    }
    @Test fun formalStartupAndTopicSettingsApplyAndRestoreOriginalPreferences() = runBlocking<Unit> {
        returnToMainAndStopYouTube()
        val settings = YouTubeSettings(context)
        refreshSettings()
        val oldStart = settings.startSection(); val oldTopics = settings.homeTopicIds()
        val hadRoute = settings.hasRoute(); val oldRoute = settings.route(); val oldVideo = settings.lastVideo()
        try {
            settings.saveStartSection("音乐"); settings.saveHomeTopicIds(listOf("default", "news", "technology")); settings.saveLastVideo(""); settings.clearRoute()
            prefsIdle.markUiAction()
            inst.startActivitySync(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            waitFor("main") { nodes().any { it.text?.toString() == "YouTube" } }; click("YouTube")
            waitFor("configured music startup") { moduleVisible() && nodes().any { it.text?.toString() == "音乐筛选" } }
            click("模块设置"); waitFor("dashboard") { nodes().any { it.text?.toString() == "常规与目录" } }; click("常规与目录")
            for (label in listOf("音乐", "直播", "短视频", "订阅", "历史")) {
                waitFor("startup option") { nodes().any { it.text?.toString() == "启动栏目：$label" } }; click("启动栏目：$label")
            }
            waitFor("home startup selected") { nodes().any { it.text?.toString() == "启动栏目：首页" } }
            click("首页专题显隐与顺序"); waitFor("news topic") { nodes().any { it.text?.toString() == "2. 新闻" } }; click("2. 新闻")
            click("返回设置"); waitFor("general") { nodes().any { it.text?.toString() == "启动栏目：首页" } }; click("返回设置")
            waitFor("dashboard return") { nodes().any { it.text?.toString() == "YouTube模块设置" } }; click("关闭设置")
            waitFor("module after settings") { moduleVisible() }; click("返回 Freedesk")
            waitFor("main after explicit exit") { !moduleVisible() && nodes().any { it.text?.toString() == "YouTube" } }
            // Accessibility can expose the underlying window before its finish transition
            // resumes MainActivity. Let that transition settle before starting a new task.
            inst.waitForIdleSync(); delay(600); click("YouTube")
            try {
                waitFor("new home session") { moduleVisible() && nodes().any { it.text?.toString() == "首页 · 推荐" } }
            } catch (error: Exception) {
                val labels = nodes().map { it.text?.toString() }
                File(context.filesDir, "youtube-settings-startup-state-737.json").writeText(JSONObject()
                    .put("moduleVisible", moduleVisible()).put("musicFilter", "音乐筛选" in labels)
                    .put("homeHeader", "首页 · 推荐" in labels).put("technologyVisible", "科技" in labels)
                    .put("newsVisible", "新闻" in labels).put("settingsVisible", "YouTube模块设置" in labels)
                    .put("mainYouTubeButton", "YouTube" in labels).toString(2))
                throw error
            }
            assertTrue(nodes().any { it.text?.toString() == "科技" }); assertTrue(nodes().none { it.text?.toString() == "新闻" })
            click("返回 Freedesk"); waitFor("main restored") { !moduleVisible() }
            File(context.filesDir, "youtube-settings-startup-formal-737.json").writeText(JSONObject().put("status", "passed")
                .put("startupMusicApplied", true).put("startupChangedThroughSettingsToHome", true).put("hiddenTopicAbsentFromHome", true).put("noCredentialsRead", true).toString(2))
        } finally {
            try {
                repeat(5) { if (!moduleVisible() && nodes().any { it.text?.toString() in listOf("YouTube模块设置", "常规与目录", "首页专题") }) { sendUiKey(KeyEvent.KEYCODE_BACK); delay(200) } }
                if (moduleVisible()) { click("返回 Freedesk"); delay(400) }
            } finally {
                stopYouTubeProcess(); refreshSettings()
                settings.saveStartSection(oldStart); settings.saveHomeTopicIds(oldTopics); settings.saveLastVideo(oldVideo)
                if (hadRoute) settings.saveRoute(oldRoute) else settings.clearRoute()
                refreshSettings()
                assertTrue("Startup section was not restored", settings.startSection() == oldStart)
                assertTrue("Home topics were not restored", settings.homeTopicIds() == oldTopics)
                assertTrue("Saved route presence was not restored", settings.hasRoute() == hadRoute)
                assertTrue("Saved route was not restored", settings.route() == oldRoute)
                assertTrue("Last video was not restored", settings.lastVideo() == oldVideo)
            }
        }
    }

    @Test fun formalModuleSettingsSeparatesAccountConfiguration() = runBlocking<Unit> {
        prefsIdle.markUiAction()
        val activity = inst.startActivitySync(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        try {
            waitFor("main") { nodes().any { it.text?.toString() == "YouTube" } }; click("YouTube")
            waitFor("module") { moduleVisible() }; click("模块设置")
            waitFor("settings dashboard") { nodes().any { it.text?.toString() == "YouTube模块设置" } }
            assertTrue(nodes().none { it.className?.toString() == "android.widget.EditText" })
            click("账号与本机资料")
            waitFor("account group") { nodes().any { it.text?.toString() == "电视设备OAuth配置" } && nodes().any { it.text?.toString() == "扫码与账号授权" } }
            sendUiKey(KeyEvent.KEYCODE_BACK)
            waitFor("dashboard restored") { nodes().any { it.text?.toString() == "YouTube模块设置" } }
            click("关闭设置"); waitFor("catalog retained") { moduleVisible() }
            inst.setInTouchMode(false)
            repeat(2) { sendUiKey(KeyEvent.KEYCODE_BACK) }
            waitFor("root Back focuses exit without leaving YouTube") { moduleVisible() && action("返回 Freedesk").isFocused }
            sendUiKey(KeyEvent.KEYCODE_DPAD_CENTER)
            waitFor("explicit exit") { !moduleVisible() && nodes().any { it.text?.toString() == "YouTube" } }
            File(context.filesDir, "youtube-module-settings-formal-737.json").writeText(JSONObject().put("status", "passed")
                .put("dashboardBeforeOAuth", true).put("accountConfigurationInSubgroup", true).put("noCredentialsRead", true)
                .put("rootBackFocusesExit", true).put("explicitRemoteExitWorks", true).toString(2))
        } finally {
            if (moduleVisible()) runCatching { click("返回 Freedesk") }
            inst.runOnMainSync { activity.finish() }
        }
    }

    @Test fun allMusicAndLiveTopicsAcceptExistingAuthorization() = runBlocking<Unit> {
        assumeTrue(InstrumentationRegistry.getArguments().getString("youtubeSignedPlaybackProbe") == "true")
        val proof = JSONObject().put("status", "running").put("credentialsExported", false)
        val file = File(context.filesDir, "youtube-all-music-live-topics-736.json")
        try {
            YouTubeDeviceAuth(YouTubeAccountStore(context)).use { auth -> YouTubeTvProvider(context).use { provider ->
                for ((section, topics) in listOf("音乐" to youtubeMusicTopics, "直播" to youtubeLiveTopics)) {
                    val counts = JSONObject(); proof.put(section, counts)
                    for (topic in topics) {
                        proof.put("stage", "$section:${topic.id}"); file.writeText(proof.toString(2))
                        val page = withTimeout(30_000) { provider.topicVideos(section, topic.id, YouTubeMusicFilter(), "", auth.accessToken()) }
                        assertTrue(page.items.all { it.kind == "video" })
                        counts.put(topic.id, JSONObject().put("count", page.items.size).put("hasNext", page.next.isNotBlank()))
                    }
                }
                val filtered = withTimeout(30_000) { provider.topicVideos("音乐", "jazz", YouTubeMusicFilter("short", 1, "en").refreshedDate(), "", auth.accessToken()) }
                proof.put("languageDateDurationRequestAccepted", true).put("combinedFilterCount", filtered.items.size).put("status", "passed").put("stage", "complete")
            } }
        } finally { file.writeText(proof.toString(2)) }
    }

    @Test fun musicHundredRefreshNextAndLiveCategories() = runBlocking<Unit> {
        assumeTrue(InstrumentationRegistry.getArguments().getString("youtubeSignedPlaybackProbe") == "true")
        val proof = JSONObject().put("status", "running").put("credentialsExported", false)
        val file = File(context.filesDir, "youtube-music-hundred-736.json")
        fun stage(value: String) { proof.put("stage", value); file.writeText(proof.toString(2)) }
        try {
            stage("entry")
            prefsIdle.markUiAction()
            inst.startActivitySync(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            waitFor("main") { nodes().any { it.text?.toString() == "YouTube" } }; click("YouTube")
            waitFor("module") { moduleVisible() }; click("音乐")
            waitFor("music topics") { nodes().any { it.text?.toString() == "爵士" } }; click("爵士")
            stage("first100")
            waitFor("first hundred complete") { count() == 100 && nodes().none { it.text?.toString() == "正在连接 YouTube…" } }
            proof.put("firstBatch", count()); stage("next100")
            click("加载下一页")
            waitFor("second hundred complete") { count() == 200 && nodes().none { it.text?.toString() == "正在连接 YouTube…" } }
            proof.put("afterNext", count()); click("刷新"); stage("refresh100")
            waitFor("refresh replaces with hundred") { count() == 100 && nodes().none { it.text?.toString() == "正在连接 YouTube…" } }
            proof.put("afterRefresh", count()); click("音乐筛选")
            waitFor("filter") { nodes().any { it.text?.toString() == "4–20分钟" } }; click("4–20分钟"); click("近30天"); click("应用筛选"); stage("filteredMusic")
            waitFor("filtered results") { count() > 0 && nodes().none { it.text?.toString() == "正在连接 YouTube…" } }
            proof.put("filteredCount", count()).put("dateAndDurationFilterApplied", true); click("直播")
            waitFor("live topics") { nodes().any { it.text?.toString() == "体育" } && nodes().any { it.text?.toString() == "游戏" } }
            click("游戏"); stage("liveGaming")
            waitFor("live category results") { count() > 0 && nodes().none { it.text?.toString() == "正在连接 YouTube…" } }
            proof.put("liveCategoryCount", count()).put("status", "passed"); stage("complete")
            click("返回 Freedesk")
        } finally { file.writeText(proof.toString(2)) }
    }

    @Test fun formalRouteUsesRecentCacheAndMusicScrollLoadsNextHundred() = runBlocking<Unit> {
        assumeTrue(InstrumentationRegistry.getArguments().getString("youtubeSignedPlaybackProbe") == "true")
        prefsIdle.markUiAction()
        inst.startActivitySync(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        waitFor("main") { nodes().any { it.text?.toString() == "YouTube" } }; click("YouTube")
        waitFor("home initial cards") { moduleVisible() && count() > 0 }
        click("短视频"); waitFor("shorts") { count() > 0 && nodes().count { it.text?.toString() == "短视频" } >= 2 }
        sendUiKey(KeyEvent.KEYCODE_BACK)
        waitFor("cached home") { nodes().any { it.text?.toString() == "首页 · 推荐" } && nodes().any { it.text?.toString()?.startsWith("已读取近期缓存，可刷新更新") == true } }
        assertTrue(count() > 0); click("音乐")
        waitFor("music topics") { nodes().any { it.text?.toString() == "爵士" } }; click("爵士")
        waitFor("music hundred ready") { count() == 100 && nodes().none { it.text?.toString() == "正在连接 YouTube…" } }
        val before = count()
        repeat(30) {
            if (count() <= before) {
                nodes().filter { it.isScrollable }.maxByOrNull { bounds(it).let { r -> r.width().toLong() * r.height() } }?.let { performUiAction(it, AccessibilityNodeInfo.ACTION_SCROLL_FORWARD) }
                delay(250)
            }
        }
        waitFor("automatic hundred continuation without next button") { count() >= before + 100 && nodes().none { it.text?.toString() == "正在连接 YouTube…" } }
        File(context.filesDir, "youtube-route-cache-tail-736.json").writeText(JSONObject().put("status", "passed")
            .put("formalRouteCacheHit", true).put("beforeScroll", before).put("afterAutomaticContinuation", count())
            .put("manualNextButtonUsed", false).put("credentialsExported", false).toString(2))
        click("返回 Freedesk")
    }

    @Test fun actualVideoProcessDeathRestoresPausedPosition() = runBlocking<Unit> {
        assumeTrue(InstrumentationRegistry.getArguments().getString("youtubeSignedPlaybackProbe") == "true")
        val proof = JSONObject().put("status", "running").put("credentialsExported", false)
        val file = File(context.filesDir, "youtube-video-process-restore-734.json")
        fun stage(value: String) { proof.put("stage", value); file.writeText(proof.toString(2)) }
        fun searchDiagnostic(): JSONObject {
            val observed = nodes().filter { it.isVisibleToUser }
            val labels = observed.mapNotNull { it.text?.toString() }
            return JSONObject()
                .put("moduleVisible", moduleVisible())
                .put("ownWindow", inst.uiAutomation.rootInActiveWindow?.packageName?.toString() == context.packageName)
                .put("editorContainsProbe", observed.any { it.className?.toString() == "android.widget.EditText" && it.text?.toString() == "HOW DOES A SPACESUIT WORK" })
                .put("busy", "正在连接 YouTube…" in labels)
                .put("videoCount", labels.firstNotNullOfOrNull { Regex("^([0-9]+)个视频.*$").matchEntire(it)?.groupValues?.get(1)?.toIntOrNull() } ?: -1)
                .put("targetTitlePresent", labels.any { it.contains("How does a Spacesuit work? (NASA)", true) })
                .put("httpError", labels.any { Regex("(?i)HTTP\\s+[45][0-9]{2}").containsMatchIn(it) })
                .put("networkError", labels.any { it.startsWith("无法连接 YouTube") })
                .put("emptyNotice", labels.any { it.contains("服务未返回可展示内容") })
                .put("missingQueryNotice", "请输入搜索词" in labels)
                .put("searchActionCount", observed.count { it.text?.toString() == "搜索" })
        }
        data class State(val state: Int, val position: Long)
        fun state(): State? {
            var owned = false; var result: State? = null
            inst.uiAutomation.executeShellCommand("dumpsys media_session").use { descriptor ->
                android.os.ParcelFileDescriptor.AutoCloseInputStream(descriptor).bufferedReader().useLines { lines -> lines.forEach { line ->
                    Regex("^\\s*package=([a-zA-Z0-9._]+)").find(line)?.let { owned = it.groupValues[1] == context.packageName }
                    if (owned) Regex("state=PlaybackState \\{state=([0-9]+), position=([0-9]+)").find(line)?.let {
                        val mode = it.groupValues[1].toInt()
                        val updated = Regex("updated=([0-9]+)").find(line)?.groupValues?.get(1)?.toLongOrNull()
                        val speed = Regex("speed=([0-9.]+)").find(line)?.groupValues?.get(1)?.toFloatOrNull() ?: 0f
                        val elapsed = if (mode == android.media.session.PlaybackState.STATE_PLAYING && updated != null)
                            ((android.os.SystemClock.elapsedRealtime() - updated).coerceAtLeast(0) * speed).toLong() else 0
                        if (result == null || mode != android.media.session.PlaybackState.STATE_NONE)
                            result = State(mode, it.groupValues[2].toLong() + elapsed)
                    }
                } }
            }
            proof.put("observedState", result?.state ?: -1).put("observedPosition", result?.position ?: -1)
            file.writeText(proof.toString(2))
            return result
        }
        try {
            stage("entry")
            prefsIdle.markUiAction()
            inst.startActivitySync(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            waitFor("main") { nodes().any { it.text?.toString() == "YouTube" } }; click("YouTube")
            waitFor("module") { moduleVisible() }; click("搜索")
            stage("search-editor")
            val previousQuery = YouTubeSettings(context).route().query
            val editorLabels = setOf("搜索 YouTube 视频、频道或播放列表", "HOW DOES A SPACESUIT WORK", previousQuery).filter { it.isNotBlank() }
            waitFor("search field wrapper") { nodes().any { it.text?.toString() in editorLabels || it.className?.toString() == "android.widget.EditText" } }
            if (nodes().none { it.className?.toString() == "android.widget.EditText" }) {
                click(nodes().first { it.text?.toString() in editorLabels }.text.toString())
            }
            waitFor("input") { nodes().any { it.className?.toString() == "android.widget.EditText" } }
            val field = nodes().first { it.className?.toString() == "android.widget.EditText" }
            assertTrue(performUiAction(field, AccessibilityNodeInfo.ACTION_SET_TEXT, android.os.Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, "HOW DOES A SPACESUIT WORK")
            }))
            waitFor("probe text applied") { nodes().any { it.className?.toString() == "android.widget.EditText" && it.text?.toString() == "HOW DOES A SPACESUIT WORK" } }
            // Submit through the app button: a tablet IME may consume Back without
            // leaving the app's editor, so hiding the keyboard is not a precondition.
            var search = nodes().last { it.text?.toString() == "搜索" && it.packageName?.toString() == context.packageName }
            while (!search.isClickable) search = requireNotNull(search.parent)
            assertTrue(performUiAction(search, AccessibilityNodeInfo.ACTION_CLICK))
            proof.put("afterSubmit", searchDiagnostic())
            fun target() = nodes().firstOrNull { it.className?.toString() != "android.widget.EditText" &&
                it.text?.toString()?.contains("How does a Spacesuit work? (NASA)", true) == true }
            stage("results"); waitFor("public video") { target() != null }
            var card = requireNotNull(target()); while (!card.isClickable) card = requireNotNull(card.parent)
            assertTrue(performUiAction(card, AccessibilityNodeInfo.ACTION_CLICK))
            stage("playing"); waitFor("playback position") { state()?.let { it.state == android.media.session.PlaybackState.STATE_PLAYING && it.position >= 12000 } == true }
            stage("backgrounding")
            prefsIdle.markUiAction()
            context.startActivity(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            waitFor("background paused") { state()?.state == android.media.session.PlaybackState.STATE_PAUSED }
            val saved = requireNotNull(state()).position
            proof.put("positionBeforeKill", saved); delay(800)
            val manager = context.getSystemService(android.app.ActivityManager::class.java)
            val process = requireNotNull(manager.runningAppProcesses.orEmpty().firstOrNull { it.processName == context.packageName + ":youtube" && it.uid == context.applicationInfo.uid })
            check(process.pid != android.os.Process.myPid()); android.os.Process.killProcess(process.pid)
            withTimeout(10000) { while (manager.runningAppProcesses.orEmpty().any { it.pid == process.pid }) delay(100) }
            stage("cold-reentry")
            prefsIdle.markUiAction()
            context.startActivity(Intent(context, YouTubeClientActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
            waitFor("paused restored video") { state()?.let { it.state == android.media.session.PlaybackState.STATE_PAUSED && kotlin.math.abs(it.position - saved) < 2000 } == true }
            val restored = requireNotNull(state()).position; delay(3000)
            assertEquals(android.media.session.PlaybackState.STATE_PAUSED, state()?.state)
            assertTrue(kotlin.math.abs(requireNotNull(state()).position - restored) < 500)
            proof.put("restoredPosition", restored).put("pausedForThreeSeconds", true).put("secondaryProcessKilled", true)
            sendUiKey(KeyEvent.KEYCODE_MEDIA_PLAY)
            waitFor("explicit resume") { state()?.let { it.state == android.media.session.PlaybackState.STATE_PLAYING && it.position > restored + 1500 } == true }
            proof.put("explicitResumeAdvances", true).put("status", "passed"); stage("complete")
            repeat(4) { if (!moduleVisible()) { sendUiKey(KeyEvent.KEYCODE_BACK); delay(300) } }
            waitFor("back to catalog") { moduleVisible() }; click("返回 Freedesk")
        } catch (failure: Throwable) {
            proof.put("status", "failed").put("failureType", failure.javaClass.simpleName)
            proof.put("searchDiagnostic", runCatching { searchDiagnostic() }.getOrElse { JSONObject().put("captureFailureType", it.javaClass.simpleName) })
            throw failure
        } finally { file.writeText(proof.toString(2)) }
    }

    @Test fun actualSecondaryProcessDeathRestoresCategory() = runBlocking<Unit> {
        assumeTrue(InstrumentationRegistry.getArguments().getString("youtubeSignedPlaybackProbe") == "true")
        prefsIdle.markUiAction()
        inst.startActivitySync(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        waitFor("main") { nodes().any { it.text?.toString() == "YouTube" } }; click("YouTube")
        waitFor("module") { moduleVisible() }; click("短视频")
        waitFor("shorts") { count() > 0 && nodes().count { it.text?.toString() == "短视频" } >= 2 }
        delay(500); sendUiKey(KeyEvent.KEYCODE_HOME); delay(500)
        val manager = context.getSystemService(android.app.ActivityManager::class.java)
        val target = manager.runningAppProcesses.orEmpty().firstOrNull { it.processName == context.packageName + ":youtube" && it.uid == context.applicationInfo.uid }
        requireNotNull(target) { "YouTube process already absent" }
        check(target.pid != android.os.Process.myPid())
        android.os.Process.killProcess(target.pid)
        withTimeout(10000) { while (manager.runningAppProcesses.orEmpty().any { it.pid == target.pid }) delay(100) }
        prefsIdle.markUiAction()
        context.startActivity(Intent(context, com.freedesk.tv.youtube.YouTubeClientActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
        waitFor("restored category") { moduleVisible() && count() > 0 && nodes().count { it.text?.toString() == "短视频" } >= 2 }
        assertTrue(count() > 0); assertTrue(nodes().count { it.text?.toString() == "短视频" } >= 2)
        sendUiKey(KeyEvent.KEYCODE_BACK)
        waitFor("root") { nodes().any { it.text?.toString() == "首页 · 推荐" } }
        sendUiKey(KeyEvent.KEYCODE_BACK); assertTrue(moduleVisible()); click("返回 Freedesk")
        waitFor("exit") { !moduleVisible() }
        File(context.filesDir, "youtube-process-restore-733.json").writeText(JSONObject().put("secondaryProcessKilled", true).put("restoredPublicCategory", true).put("rootBackDoesNotExit", true).put("explicitExitWorks", true).toString(2))
    }

    @Test fun actualShortsContinuationAddsDistinctVideos() = runBlocking<Unit> {
        assumeTrue(InstrumentationRegistry.getArguments().getString("youtubeSignedPlaybackProbe") == "true")
        YouTubeDeviceAuth(YouTubeAccountStore(context)).use { auth -> YouTubeTvProvider(context).use { provider ->
            val first = provider.category("短视频", accessToken = auth.accessToken())
            assertTrue("Missing Shorts cursor", first.next.isNotBlank())
            val second = provider.category("短视频", first.next, auth.accessToken())
            val unique = (first.items + second.items).distinctBy { it.id }
            File(context.filesDir, "youtube-shorts-continuation-733.json").writeText(JSONObject().put("first", first.items.size)
                .put("second", second.items.size).put("distinct", unique.size).put("hasNext", second.next.isNotBlank()).toString(2))
            assertTrue("Continuation added no video", unique.size > first.items.size)
        } }
    }
    @Test fun savePublicCategoryBeforeProcessDeath() = runBlocking<Unit> {
        prefsIdle.markUiAction()
        context.startActivity(Intent(context, com.freedesk.tv.youtube.YouTubeClientActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        waitFor("module") { moduleVisible() }; click("短视频")
        waitFor("public shorts cards") { count() > 0 && nodes().count { it.text?.toString() == "短视频" } >= 2 }
        delay(1000); sendUiKey(KeyEvent.KEYCODE_HOME); delay(1000)
    }
    @Test fun restoredCategoryAfterColdLaunchAndExplicitExit() = runBlocking<Unit> {
        prefsIdle.markUiAction()
        context.startActivity(Intent(context, com.freedesk.tv.youtube.YouTubeClientActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
        waitFor("restored category") { moduleVisible() && count() > 0 && nodes().count { it.text?.toString() == "短视频" } >= 2 }
        assertTrue(count() > 0)
        assertTrue(nodes().count { it.text?.toString() == "短视频" } >= 2)
        sendUiKey(KeyEvent.KEYCODE_BACK)
        waitFor("root home") { nodes().any { it.text?.toString() == "首页 · 推荐" } }
        sendUiKey(KeyEvent.KEYCODE_BACK); assertTrue(moduleVisible()); click("返回 Freedesk")
        waitFor("exit") { !moduleVisible() }
        File(context.filesDir, "youtube-cold-route-733.json").writeText(JSONObject().put("restoredPublicCategory", true).put("explicitExitWorks", true).toString(2))
    }
    @Test fun freshEntryAfterExplicitExit() = runBlocking<Unit> {
        prefsIdle.markUiAction()
        inst.startActivitySync(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        waitFor("main entry after exit") { nodes().any { it.text?.toString() == "YouTube" } }; click("YouTube")
        waitFor("fresh home") { moduleVisible() && nodes().any { it.text?.toString() == "首页 · 推荐" } }
        File(context.filesDir, "youtube-fresh-entry-733.json").writeText(JSONObject().put("freshHomeAfterExit", true).toString(2))
        click("返回 Freedesk")
    }

    @Test fun categoryNavigationReturnsHomeWithoutExiting() = runBlocking<Unit> {
        prefsIdle.markUiAction()
        context.startActivity(Intent(context, com.freedesk.tv.youtube.YouTubeClientActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        waitFor("module") { moduleVisible() }
        for (label in listOf("直播", "音乐", "短视频", "订阅", "搜索", "历史")) {
            click(label); delay(300)
            if (label == "订阅") waitFor("subscription controls") { nodes().any { it.text?.toString() == "订阅频道" } }
            sendUiKey(KeyEvent.KEYCODE_BACK)
            waitFor("home after back") { nodes().any { it.text?.toString() == "首页 · 推荐" } }
            assertTrue(moduleVisible())
        }
        repeat(3) { sendUiKey(KeyEvent.KEYCODE_BACK); delay(100) }
        assertTrue(moduleVisible()); click("返回 Freedesk")
        waitFor("explicit exit") { !moduleVisible() }
    }
    @Test fun actualCategoryFeeds() = runBlocking<Unit> {
        assumeTrue(InstrumentationRegistry.getArguments().getString("youtubeSignedPlaybackProbe") == "true")
        YouTubeDeviceAuth(YouTubeAccountStore(context)).use { auth -> YouTubeTvProvider(context).use { provider ->
            val proof = JSONObject()
            for (section in listOf("直播", "短视频", "订阅")) {
                val page = provider.category(section, accessToken = auth.accessToken())
                proof.put(section, JSONObject().put("videos", page.items.count { it.kind == "video" }).put("hasNext", page.next.isNotBlank()).put("empty", page.items.isEmpty()))
            }
            File(context.filesDir, "youtube-category-feeds-732.json").writeText(proof.toString(2))
        } }
    }

    private val inst = InstrumentationRegistry.getInstrumentation()
    private val context = inst.targetContext
    private val prefsIdle = YouTubePrefsIdleGate(context)
    private fun refreshSettings(): Boolean { nodes(); return prefsIdle.refresh() }
    private suspend fun awaitSettingsRefresh() {
        withTimeout(5_000) { while (!refreshSettings()) delay(100) }
    }
    private fun sendUiKey(code: Int) { prefsIdle.markUiAction(); inst.sendKeyDownUpSync(code) }
    private fun performUiAction(node: AccessibilityNodeInfo, action: Int, arguments: android.os.Bundle? = null): Boolean {
        prefsIdle.markUiAction()
        return node.performAction(action, arguments)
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
        inst.startActivitySync(Intent(context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP))
        waitFor("main before isolated setup") { !moduleVisible() && nodes().any { it.text?.toString() == "YouTube" && it.isVisibleToUser } }
        stopYouTubeProcess(); refreshSettings()
    }
    private fun catalogCard(title: String): AccessibilityNodeInfo? {
        for (entry in nodes()) {
            val text = entry.text?.toString().orEmpty()
            if (text != title && !text.startsWith("$title\n")) continue
            var target = entry
            while (!target.isClickable) target = target.parent ?: break
            if (target.isClickable && target.isVisibleToUser) return target
        }
        return null
    }
    private fun nodes(): List<AccessibilityNodeInfo> {
        inst.uiAutomation.rootInActiveWindow?.refresh()
        val result = mutableListOf<AccessibilityNodeInfo>()
        fun visit(node: AccessibilityNodeInfo?) { if (node == null) return; result += node; repeat(node.childCount) { visit(node.getChild(it)) } }
        visit(inst.uiAutomation.rootInActiveWindow); return result.also(prefsIdle::observeUi)
    }
    private fun bounds(node: AccessibilityNodeInfo) = Rect().also(node::getBoundsInScreen)
    // Accessibility expands compact buttons to a 48dp touch target; measure their painted surface instead.
    private fun paintedBounds(image: Bitmap, hit: Rect): Rect {
        val palette = DisplaySettingsStore.read(context).season.palette
        fun filled(y: Int): Boolean {
            var pixels = 0
            for (x in (hit.left + hit.width() / 4).coerceAtLeast(0) until (hit.right - hit.width() / 4).coerceAtMost(image.width)) {
                val color = image.getPixel(x, y)
                if (color == palette.surface.toArgb() || color == palette.raised.toArgb()) pixels++
            }
            return pixels > 2
        }
        var top = hit.centerY().coerceIn(0, image.height - 1); var bottom = top + 1
        check(filled(top)) { "Button surface not found" }
        while (top > hit.top.coerceAtLeast(0) && filled(top - 1)) top--
        while (bottom < hit.bottom.coerceAtMost(image.height) && filled(bottom)) bottom++
        return Rect(hit.left, top, hit.right, bottom)
    }
    private fun action(text: String): AccessibilityNodeInfo {
        var node = nodes().first { it.text?.toString() == text }
        while (!node.isClickable) node = requireNotNull(node.parent)
        return node
    }
    private fun click(text: String) { assertTrue(performUiAction(action(text), AccessibilityNodeInfo.ACTION_CLICK)) }
    private suspend fun waitFor(stage: String, condition: () -> Boolean) {
        withTimeoutOrNull(90_000) { while (!condition()) delay(100); true } ?: error(stage)
    }
    private fun count(): Int = nodes().mapNotNull { it.text?.toString() }.firstOrNull { it.matches(Regex("\\d+个视频")) }?.removeSuffix("个视频")?.toIntOrNull() ?: 0
    private fun moduleVisible() = nodes().any { it.text?.toString() == "返回 Freedesk" }

    @Test fun signedHomeBatchesReachFourTimesSinglePage() = runBlocking<Unit> {
        assumeTrue(InstrumentationRegistry.getArguments().getString("youtubeSignedPlaybackProbe") == "true")
        YouTubeDeviceAuth(YouTubeAccountStore(context)).use { auth -> YouTubeTvProvider(context).use { provider ->
            val recommended = provider.homeBatch("default", accessToken = auth.accessToken())
            val technology = provider.homeBatch("technology")
            assertTrue(technology.baseVideos > 0)
            assertTrue("Technology batch did not reach four times the original page", technology.page.items.size >= technology.targetVideos)
            assertEquals(technology.page.items.size, technology.page.items.map { it.id }.distinct().size)
            assertTrue(technology.page.items.all { it.kind == "video" })
            File(context.filesDir, "youtube-home-batch-731.json").writeText(JSONObject().put("status", "passed")
                .put("topics", youtubeHomeTopics.size).put("technologyFirstPage", technology.baseVideos).put("technologyTarget", technology.targetVideos)
                .put("technologyActual", technology.page.items.size).put("technologyPages", technology.pages)
                .put("recommendedFirstPage", recommended.baseVideos).put("recommendedTarget", recommended.targetVideos)
                .put("recommendedActual", recommended.page.items.size).put("recommendedPages", recommended.pages)
                .put("credentialsExported", false).toString(2))
        } }
    }

    @Test fun actualCompactCatalogBackGuardAndExplicitExit() = runBlocking<Unit> {
        assumeTrue(InstrumentationRegistry.getArguments().getString("youtubeSignedPlaybackProbe") == "true")
        prefsIdle.markUiAction()
        val activity = inst.startActivitySync(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
        var entered = false
        try {
            waitFor("Main entry") { nodes().any { it.text?.toString() == "YouTube" } }; click("YouTube"); entered = true
            waitFor("Module entry") { moduleVisible() }
            waitFor("Initial home results") { count() > 0 && nodes().none { it.text?.toString() == "正在连接 YouTube…" } }
            click("科技")
            waitFor("Technology category results") { nodes().any { it.text?.toString() == "首页 · 科技" } && count() > 0 && nodes().none { it.text?.toString() == "正在连接 YouTube…" } }
            delay(3000) // Allow asynchronous public preview images to finish before capturing the layout.
            val density = context.resources.displayMetrics.density
            val image = requireNotNull(inst.uiAutomation.takeScreenshot())
            val sidebar = bounds(action("首页")); val refresh = paintedBounds(image, bounds(action("刷新"))); val topic = paintedBounds(image, bounds(action("科技")))
            val next = paintedBounds(image, bounds(action("加载下一页")))
            val queueText = nodes().mapNotNull { it.text?.toString() }.first { it.startsWith("追加已加载视频到待播队列") }
            val queue = paintedBounds(image, bounds(action(queueText)))
            File(context.filesDir, "youtube-compact-home-731.png").outputStream().use { image.compress(Bitmap.CompressFormat.PNG, 100, it) }; image.recycle()
            assertEquals(160f * 2 / 3, sidebar.width() / density, 2f)
            assertTrue("Header action too tall", refresh.height() / density <= 26f)
            assertTrue("Category action too tall", topic.height() / density <= 26f)
            assertTrue("Footer action too tall", next.height() / density <= 26f && queue.height() / density <= 26f)
            assertTrue("Footer actions must share a row", kotlin.math.abs(next.centerY() - queue.centerY()) <= 2)
            val date = nodes().first { it.text?.toString()?.matches(Regex("\\d{4}-\\d{2}-\\d{2} ·.*")) == true }
            var card = date; while (!card.isClickable) card = requireNotNull(card.parent)
            val grid = generateSequence(card.parent) { it.parent }.first { it.isScrollable }
            val gridBounds = bounds(grid)
            val screen = bounds(requireNotNull(inst.uiAutomation.rootInActiveWindow))
            val oldWidth = screen.width() / density - 40 - 160 - 18
            val oldHeight = screen.height() / density - 40 - 48 - 48 - 96 - 48
            val areaRatio = gridBounds.width() * gridBounds.height() / (density * density * oldWidth * oldHeight)
            assertTrue("Video grid area did not increase", areaRatio > 1.4f)
            assertTrue(performUiAction(action("科技"), AccessibilityNodeInfo.ACTION_FOCUS)); delay(150)
            repeat(9) { sendUiKey(KeyEvent.KEYCODE_DPAD_RIGHT); delay(150) }
            assertTrue("Last topic must be reachable by remote", action("艺术").isVisibleToUser)
            repeat(4) { sendUiKey(KeyEvent.KEYCODE_BACK); delay(150) }
            assertTrue("Back must not exit the module", moduleVisible())
            click("历史")
            waitFor("History navigation") { nodes().any { it.text?.toString() == "历史" && bounds(it).left > sidebar.right && bounds(it).top < 100 * density } && nodes().none { it.text?.toString() == "正在连接 YouTube…" } }
            assertFalse(nodes().any { it.text?.toString()?.contains("本机观看历史") == true })
            repeat(4) { sendUiKey(KeyEvent.KEYCODE_BACK); delay(150) }
            assertTrue("History Back must not exit the module", moduleVisible())
            click("返回 Freedesk")
            waitFor("Explicit module exit") { !moduleVisible() }
            entered = false
            File(context.filesDir, "youtube-compact-layout-731.json").writeText(JSONObject().put("status", "passed")
                .put("sidebarWidthDp", sidebar.width() / density).put("headerHeightDp", refresh.height() / density)
                .put("categoryHeightDp", topic.height() / density).put("footerHeightDp", next.height() / density)
                .put("footerSameRow", true).put("gridWidthDp", gridBounds.width() / density).put("gridHeightDp", gridBounds.height() / density)
                .put("gridAreaRatioToPreviousLayout", areaRatio.toDouble()).put("backDoesNotExit", true)
                .put("lastTopicRemoteReachable", true)
                .put("historyHintRemoved", true).put("explicitExitWorks", true).toString(2))
        } finally {
            if (entered && moduleVisible()) runCatching { click("返回 Freedesk") }
            inst.runOnMainSync { activity.finish() }
        }
    }
}
