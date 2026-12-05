package com.freedesk.tv

import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.view.KeyEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.lifecycle.ViewModelProvider
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import androidx.test.platform.app.InstrumentationRegistry
import com.freedesk.tv.youtube.YOUTUBE_BROWSER_STUB_PACKAGE
import com.freedesk.tv.youtube.youtubeExternalHandlerProblem
import kotlinx.coroutines.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.util.concurrent.TimeUnit

class PlaybackYouTubeDeviceTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val context = inst.targetContext
    private fun nodes(): List<AccessibilityNodeInfo> {
        if (android.os.Build.VERSION.SDK_INT >= 33) inst.uiAutomation.clearCache()
        val found = mutableListOf<AccessibilityNodeInfo>()
        fun visit(node: AccessibilityNodeInfo?) { if (node == null) return; found += node; repeat(node.childCount) { visit(node.getChild(it)) } }
        visit(inst.uiAutomation.rootInActiveWindow?.apply { refresh() })
        return found
    }
    private suspend fun waitFor(stage: String = "UI", check: () -> Boolean) {
        withTimeoutOrNull(15000) { while (!check()) delay(80); true }
            ?: error("$stage: UI wait timed out: " + nodes().take(70).joinToString(" | ") { "${it.text}/${it.contentDescription}/focus=${it.isFocused}" })
    }
    private suspend fun click(label: String) {
        waitFor { nodes().any { it.isVisibleToUser && it.text?.toString() == label } }
        val node = nodes().first { it.isVisibleToUser && it.text?.toString() == label }
        var target: AccessibilityNodeInfo? = node
        while (target != null && !target.isClickable) target = target.parent
        check(target?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true) { "Cannot click $label" }
    }
    private fun key(code: Int) { inst.sendKeyDownUpSync(code) }
    private fun label(node: AccessibilityNodeInfo): String = node.text?.toString() ?: node.contentDescription?.toString()
        ?: (0 until node.childCount).mapNotNull { node.getChild(it) }.joinToString(" ") { label(it) }
    private fun screenshot(name: String) { inst.uiAutomation.takeScreenshot()?.let { bitmap -> File(context.filesDir, name).outputStream().use { bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }; bitmap.recycle() } }

    @Test fun externalYouTubeFallbackClassifiesTheSystemHandlerWithoutLaunchingIt() {
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse("https://www.youtube.com/watch?v=M7lc1UVf-VE"))
            .addCategory(Intent.CATEGORY_BROWSABLE)
        val handler = context.packageManager.resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY)?.activityInfo
        val packageName = handler?.packageName
        val problem = youtubeExternalHandlerProblem(packageName)
        assertEquals(packageName.isNullOrBlank() || packageName == YOUTUBE_BROWSER_STUB_PACKAGE, problem != null)
        File(context.filesDir, "youtube-external-handler-1.0.34.json").writeText(JSONObject()
            .put("resolved", packageName != null)
            .put("placeholderRejected", packageName == YOUTUBE_BROWSER_STUB_PACKAGE && problem != null)
            .put("usableHandler", packageName != null && problem == null)
            .put("launchAttempted", false).toString(2))
    }

    @Test fun youtubeNavigationAndMissingKeyDoNotModifySourceLibrary() = runBlocking<Unit> {
        val app = context.applicationContext as FreedeskApplication
        val sourceIds = app.library.sources().map { it.id }.toSet()
        val activity = inst.startActivitySync(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
        try {
            val model = withContext(Dispatchers.Main) { ViewModelProvider(activity)[AppModel::class.java] }
            withContext(Dispatchers.Main) { model.page("YouTube") }
            waitFor { nodes().any { it.text?.toString() == "公开热门" } }
            screenshot("youtube-module-home-1.0.30.png")
            click("模块设置")
            waitFor { nodes().any { it.text?.toString() == "YouTube Data API 配置" } }
            assertFalse(nodes().any { it.text?.toString()?.startsWith("AIza") == true })
            click("模块设置")
            click("本机记录")
            waitFor { nodes().any { it.text?.toString() == "仅本机记录，不同步 YouTube 账号" } }
            val queryField = nodes().firstOrNull { it.isEditable } ?: error("YouTube search input is not accessible")
            val setQuery = Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, "导航恢复测试") }
            check(queryField.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, setQuery)) { "Cannot set YouTube search query" }
            waitFor("搜索词已输入") { nodes().any { it.text?.toString() == "导航恢复测试" } }
            withContext(Dispatchers.Main) { model.page("来源") }
            waitFor { nodes().any { it.text?.toString() == "选择 JSON 文件" } }
            assertEquals(sourceIds, app.library.sources().map { it.id }.toSet())
            withContext(Dispatchers.Main) { model.page("YouTube") }
            waitFor("返回 YouTube") { nodes().any { it.isEditable && it.text?.toString() == "导航恢复测试" } }
            waitFor("返回本机记录栏目") { nodes().any { it.text?.toString() == "本机播放记录" } }
            File(context.filesDir, "youtube-module-1.0.30.json").writeText(JSONObject().put("navigation", true).put("settings", true)
                .put("sourceLibraryUnchanged", true).put("routeQueryRestored", true).put("routeSectionRestored", true)
                .put("onlineSearchOrPlaybackVerified", false).toString(2))
        } finally { withContext(Dispatchers.Main) { activity.finish() } }
    }

    @Test fun remoteSeekPreviewConfirmCancelAndButtonsOperateRealService() = runBlocking<Unit> {
        val app = context.applicationContext as FreedeskApplication
        val bytes = withContext(Dispatchers.IO) { ownedVideoFixture(context, 30).readBytes() }
        val sourceId = "owned-controls-695"
        val activity = inst.startActivitySync(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
        inst.setInTouchMode(false)
        val future = withContext(Dispatchers.Main) { MediaController.Builder(context, SessionToken(context, ComponentName(context, PlaybackService::class.java))).buildAsync() }
        val player = withContext(Dispatchers.IO) { future.get(10, TimeUnit.SECONDS) }
        try {
            OwnedMediaHttpServer { OwnedMediaHttpServer.Reply(bytes, headers = mapOf("Content-Type" to "video/mp4")) }.use { server ->
                app.library.saveSources(listOf(Source(sourceId, "自有控制条样本", "${server.url}/api", 1)))
                val media = Media("owned-controls-video-695", sourceId, "owned", "控制条遥控器基线")
                withContext(Dispatchers.Main) {
                    player.pause(); player.setMediaItem(playbackItem(media, Episode("片段", "${server.url}/video.mp4")))
                    player.prepare()
                    activity.setContent {
                        val systemDensity = LocalDensity.current
                        val configuration = context.resources.configuration
                        val display = context.getSharedPreferences("display", 0)
                        val compact = display.getBoolean("compactLayout", context.packageManager.hasSystemFeature("android.software.leanback"))
                        val density = televisionLayoutDensity((configuration.screenWidthDp * systemDensity.density).toInt(),
                            (configuration.screenHeightDp * systemDensity.density).toInt(), systemDensity.density, compact)
                        CompositionLocalProvider(LocalDensity provides Density(density, systemDensity.fontScale * display.getInt("textScale", 100) / 100f)) {
                            androidx.tv.material3.MaterialTheme { PlaybackScreen(player, {}, 0, {}, {}) }
                        }
                    }
                }
                withTimeout(20000) { while (!withContext(Dispatchers.Main) { player.playbackState == Player.STATE_READY && player.duration > 20000 }) delay(80) }
                suspend fun frames(): Long {
                    val pending = withContext(Dispatchers.Main) { player.sendCustomCommand(androidx.media3.session.SessionCommand(PLAYBACK_DIAGNOSTICS, Bundle.EMPTY), Bundle.EMPTY) }
                    return withContext(Dispatchers.IO) { pending.get(5, TimeUnit.SECONDS) }.extras.getLong("videoFrames")
                }
                withTimeout(15000) { while (frames() == 0L) delay(80) }
                val seekReady = withTimeoutOrNull(10_000) {
                    while (!withContext(Dispatchers.Main) {
                            player.isCurrentMediaItemSeekable && player.isCommandAvailable(Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM)
                        }) delay(80)
                    true
                } ?: false
                assertTrue("Owned ranged MP4 must expose timeline seeking: itemSeekable=${withContext(Dispatchers.Main) { player.isCurrentMediaItemSeekable }}, " +
                    "commandAvailable=${withContext(Dispatchers.Main) { player.isCommandAvailable(Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM) }}, " +
                    "duration=${withContext(Dispatchers.Main) { player.duration }}, state=${withContext(Dispatchers.Main) { player.playbackState }}", seekReady)
                var previousFrames = frames()
                suspend fun decodedAt(min: Long, max: Long) {
                    withTimeout(12000) { while (!withContext(Dispatchers.Main) { player.currentPosition in min..max && player.playbackState == Player.STATE_READY } || frames() <= previousFrames) delay(80) }
                    previousFrames = frames()
                }
                waitFor("初始播放焦点") { nodes().any { it.isFocused && label(it).trim() == "播放" } }
                key(KeyEvent.KEYCODE_DPAD_UP)
                waitFor("进度焦点") { nodes().any { it.isFocused && it.contentDescription?.toString() == "触摸播放进度" } }
                val before = withContext(Dispatchers.Main) { player.currentPosition }
                key(KeyEvent.KEYCODE_DPAD_RIGHT)
                waitFor("显示目标预览") { nodes().any { it.text?.toString()?.startsWith("定位到") == true } }
                assertEquals(before, withContext(Dispatchers.Main) { player.currentPosition })
                key(KeyEvent.KEYCODE_BACK)
                waitFor("取消预览") { nodes().none { it.text?.toString()?.startsWith("定位到") == true } }
                assertEquals(before, withContext(Dispatchers.Main) { player.currentPosition })
                key(KeyEvent.KEYCODE_DPAD_RIGHT); key(KeyEvent.KEYCODE_DPAD_CENTER)
                decodedAt(9000, 11000)
                assertFalse(withContext(Dispatchers.Main) { player.playWhenReady })
                click("快进10秒")
                decodedAt(19000, 21000)
                click("快退10秒")
                decodedAt(9000, 11000)
                screenshot("playback-controls-695.png")
                File(context.filesDir, "playback-controls-695.json").writeText(JSONObject().put("remotePreviewDoesNotSeek", true)
                    .put("backCancels", true).put("confirmSeeks", true).put("explicitButtonsSeek", true).put("pausedStatePreserved", true)
                    .put("decodedFramesAdvanceAfterEachSeek", true).put("layoutMatchesApplicationDensity", true).toString(2))
            }
        } finally {
            withContext(Dispatchers.Main) { player.pause(); player.stop(); player.clearMediaItems(); player.release(); activity.finish() }
            app.library.deleteSource(sourceId); app.library.deleteHistory("owned-controls-video-695")
        }
    }

    @Test fun youtubeApiKeyAndHistoryRemainInIsolatedStorageWithFakeValues() {
        val name = "youtube-test-${java.util.UUID.randomUUID()}"
        val settings = com.freedesk.tv.youtube.YouTubeSettings(context, name)
        val prefs = context.getSharedPreferences(name, 0)
        val fake = "owned-fake-youtube-api-key-000000000000"
        try {
            settings.saveApiKey(fake)
            assertEquals(fake, settings.apiKey())
            assertFalse(prefs.getString("apiKey", "").orEmpty().contains(fake))
            val oldTimestamp = System.currentTimeMillis() - 29L * 24 * 60 * 60 * 1000
            prefs.edit().putString("history", org.json.JSONArray().put(JSONObject().put("id", "dQw4w9WgXcQ").put("title", "自有测试记录").put("at", oldTimestamp)).toString()).commit()
            settings.enqueueHistory(com.freedesk.tv.youtube.YouTubeItem("M7lc1UVf-VE", "自有测试记录2")).get()
            val old = org.json.JSONArray(prefs.getString("history", "[]")).getJSONObject(1)
            assertEquals(oldTimestamp, old.getLong("at"))
            settings.clearApiKey(); assertEquals("", settings.apiKey())
        } finally { settings.clearApiKey(); prefs.edit().clear().commit() }
    }
}
