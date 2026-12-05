@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
package com.freedesk.tv

import android.content.ComponentName
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Bundle
import android.os.SystemClock
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModelProvider
import androidx.media3.common.Player
import androidx.media3.session.*
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class LiveChannelPanelDeviceTest {
    private val inst get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = inst.targetContext
    private fun nodes(): List<AccessibilityNodeInfo> {
        inst.uiAutomation.clearCache(); val result = mutableListOf<AccessibilityNodeInfo>()
        fun visit(n: AccessibilityNodeInfo?) { if (n == null) return; result += n; repeat(n.childCount) { visit(n.getChild(it)) } }; visit(inst.uiAutomation.rootInActiveWindow); return result
    }
    private fun label(n: AccessibilityNodeInfo): String = n.contentDescription?.toString() ?: n.text?.toString() ?: buildString { repeat(n.childCount) { n.getChild(it)?.let { append(label(it)) } } }
    private suspend fun focus(prefix: String) {
        withTimeoutOrNull(5000) { while (nodes().firstOrNull { it.isFocused }?.let(::label)?.startsWith(prefix) != true) delay(40) }
            ?: error("Expected focus $prefix; actual=${nodes().firstOrNull { it.isFocused }?.let(::label)}")
    }
    private suspend fun key(code: Int) { inst.sendKeyDownUpSync(code); delay(200) }
    private suspend fun text(value: String) { withTimeout(7000) { while (nodes().none { it.isVisibleToUser && it.text?.toString()?.contains(value) == true }) delay(40) } }
    private fun bounds(text: String): Rect {
        var n = nodes().first { it.text?.toString() == text && it.isVisibleToUser }; while (!n.isClickable) n = n.parent!!
        return Rect().also { n.getBoundsInScreen(it) }
    }
    private suspend fun tap(text: String) {
        val box = bounds(text); val down = SystemClock.uptimeMillis()
        fun pointer(action: Int) {
            val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, box.exactCenterX(), box.exactCenterY(), 0).apply { source = InputDevice.SOURCE_TOUCHSCREEN }
            try { assertTrue(inst.uiAutomation.injectInputEvent(event, true)) } finally { event.recycle() }
        }
        pointer(MotionEvent.ACTION_DOWN); delay(60); pointer(MotionEvent.ACTION_UP); delay(200)
    }
    private fun screenshot(name: String) { inst.uiAutomation.takeScreenshot()?.let { image -> File(context.filesDir, name).outputStream().use { image.compress(Bitmap.CompressFormat.PNG, 100, it) }; image.recycle() } }
    @Test fun channelIdentitySkipsOtherSourcesEmptyEntriesAndEmptyFirstLine() {
        fun channel(id: String, source: String = "owned") = Media(id, source, id, id, domain = "live", lines = listOf(PlayLine("空线", emptyList()), PlayLine("可用线", listOf(Episode("频道", "https://example.org/owned")))))
        val one = channel("one"); val two = channel("two")
        assertEquals("可用线", liveChannelEpisode(one)!!.first.name)
        val result = playableLiveChannels(listOf(one, one, two, channel("one", "other"), one.copy(id = "empty", lines = emptyList()), one.copy(id = "vod", domain = "vod")), "owned")
        assertEquals(listOf("one", "two"), result.map { it.id })
        File(context.filesDir, "live-channel-contract.json").writeText(JSONObject().put("status", "passed").put("crossSourceAndNonLiveExcluded", true)
            .put("duplicateIdentityExcluded", true).put("emptyFirstLineFallsThrough", true).put("emptyChannelsExcluded", true).toString(2))
    }
    @Test fun fortyChannelsGroupsBackAndFixedCloseFit540dpAtNormalAndDoubleText() = runBlocking<Unit> {
        val activity = inst.startActivitySync(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
        val channels = (1..40).map { Media("owned-channel-$it", "owned", "$it", "自有频道$it", remark = if (it % 2 == 0) "体育" else "新闻", domain = "live", lines = listOf(PlayLine("直播", listOf(Episode("频道", "https://example.org/owned/$it"))))) }
        val shown = mutableStateOf(true); val scale = mutableFloatStateOf(2f); val selected = AtomicInteger(); val cases = JSONArray()
        val density = context.resources.displayMetrics.heightPixels / 540f
        try {
            inst.setInTouchMode(false)
            withContext(Dispatchers.Main) { activity.setContent { androidx.tv.material3.MaterialTheme {
                CompositionLocalProvider(LocalDensity provides Density(density, scale.floatValue)) {
                    if (shown.value) LiveChannelPanel(channels, channels[38].let { PlaybackIdentity(it.id, it.sourceId, it.domain) }, false, "", {}, { shown.value = false }) { selected.incrementAndGet(); shown.value = false }
                }
            } } }
            for (fontScale in listOf(2f, 1f)) {
                withContext(Dispatchers.Main) { scale.floatValue = fontScale; shown.value = true }
                focus("自有频道39")
                // Android may still be hiding transient system bars after leaving touch mode.
                delay(700)
                val root = Rect().also { inst.uiAutomation.rootInActiveWindow.getBoundsInScreen(it) }
                val current = bounds("自有频道39"); val close = bounds("关闭频道")
                assertTrue(root.contains(current)); assertTrue(root.contains(close)); assertTrue(root.height() / density <= 540.5f)
                key(KeyEvent.KEYCODE_DPAD_DOWN); focus("自有频道40"); key(KeyEvent.KEYCODE_DPAD_DOWN); focus("关闭频道")
                val focusedClose = bounds("关闭频道")
                assertEquals(close.centerX(), focusedClose.centerX()); assertEquals(close.centerY(), focusedClose.centerY())
                assertTrue(root.contains(focusedClose)); assertEquals(0, selected.get())
                screenshot("live-channel-${fontScale.toInt()}.png")
                inst.setInTouchMode(true); tap("分组：全部"); text("频道分组"); inst.setInTouchMode(false); focus("全部频道")
                key(KeyEvent.KEYCODE_DPAD_DOWN); focus("新闻"); key(KeyEvent.KEYCODE_DPAD_DOWN); focus("体育"); key(KeyEvent.KEYCODE_DPAD_CENTER); focus("自有频道2")
                assertEquals(0, selected.get())
                tap("分组：体育"); text("频道分组"); inst.setInTouchMode(false); focus("体育"); key(KeyEvent.KEYCODE_BACK); focus("分组：体育")
                key(KeyEvent.KEYCODE_BACK); delay(200); assertFalse(shown.value)
                withContext(Dispatchers.Main) { shown.value = true }; focus("自有频道39")
                key(KeyEvent.KEYCODE_DPAD_DOWN); focus("自有频道40"); key(KeyEvent.KEYCODE_DPAD_CENTER)
                assertEquals(1, selected.get()); selected.set(0); assertFalse(shown.value)
                cases.put(JSONObject().put("fontScale", fontScale).put("current", current.toString()).put("close", close.toString()))
            }
            File(context.filesDir, "live-channel-viewport.json").writeText(JSONObject().put("status", "passed").put("cases", cases).put("logicalHeightDp", 540)
                .put("fortyChannelsCurrentOffscreenFocus", true).put("filterDoesNotPlay", true).put("groupBackRestoresFilter", true)
                .put("closeFixedAndFullyVisible", true).put("realTouchOpensGroup", true).put("testUrlsExecuted", false).put("realTvVerified", false).toString(2))
        } catch (e: Throwable) { screenshot("live-channel-viewport-failure.png"); throw e }
        finally { withContext(Dispatchers.Main) { activity.finish() } }
    }
    @Test fun actualFullscreenLoadsCurrentSourceChangesChannelsRejectsRevocationAndEpgRestoresSound() = runBlocking<Unit> {
        val app = context.applicationContext as FreedeskApplication; val sourceId = "owned-fullscreen-channel-source"; assertNull(app.library.source(sourceId))
        val preview = context.getSharedPreferences("live", 0); val oldMute = preview.getBoolean("previewMute", false); val hadMute = preview.contains("previewMute")
        val repositories = context.getSharedPreferences("repository-scope", 0)
        val enabledOrigins = repositories.getStringSet("enabled_origins", null)?.toSet()
        val origin = "owned-live-channel-regression"
        val file = withContext(Dispatchers.Default) { ownedVideoFixture(context, seconds = 30) }; val bytes = file.readBytes()
        val future = withContext(Dispatchers.Main) { MediaController.Builder(context, SessionToken(context, ComponentName(context, PlaybackService::class.java))).buildAsync() }
        val player = withContext(Dispatchers.IO) { future.get(10, TimeUnit.SECONDS) }; val oldVolume = withContext(Dispatchers.Main) { player.volume }
        val activity = inst.startActivitySync(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
        val samples = JSONArray(); var channels = emptyList<Media>(); var playlist = ""
        var phase = "open-player"
        suspend fun stats(): Bundle {
            val pending = withContext(Dispatchers.Main) { player.sendCustomCommand(SessionCommand(PLAYBACK_DIAGNOSTICS, Bundle.EMPTY), Bundle.EMPTY) }
            val result = withContext(Dispatchers.IO) { pending.get(5, TimeUnit.SECONDS) }; assertEquals(0, result.resultCode); return result.extras
        }
        suspend fun playing(media: Media) {
            withTimeoutOrNull(10_000) { while (true) {
                val snapshot = stats()
                val matched = withContext(Dispatchers.Main) { player.currentMediaItem?.mediaMetadata?.extras?.getString("media")?.let { Media.from(JSONObject(it)).id } == media.id && player.isPlaying && player.currentPosition > 100 }
                if (matched && snapshot.getString("firstFrameMediaId") == snapshot.getString("nativeMediaId") && snapshot.getLong("firstFrameElapsedRealtimeMs") > 0) break
                withContext(Dispatchers.Main) { player.playerError }?.let { throw it }; delay(40)
            }; true } ?: error("$phase: ${media.title} did not render; state=" + withContext(Dispatchers.Main) {
                "${player.playbackState}, playWhenReady=${player.playWhenReady}, position=${player.currentPosition}, hasMedia=${player.currentMediaItem != null}"
            })
            samples.put(JSONObject().put("channel", media.title).put("videoFrames", stats().getLong("videoFrames")).put("nativeQueueId", stats().getString("nativeMediaId")))
        }
        suspend fun focusControl(name: String) {
            repeat(7) {
                if (nodes().firstOrNull { it.isFocused }?.let(::label)?.startsWith(name) == true) return
                key(KeyEvent.KEYCODE_DPAD_RIGHT)
            }
            focus(name)
        }
        suspend fun openChannelPanel() {
            key(KeyEvent.KEYCODE_DPAD_CENTER); focus("暂停"); focusControl("频道")
            key(KeyEvent.KEYCODE_DPAD_CENTER); focus("自有频道一")
        }
        try {
            check(repositories.edit().putStringSet("enabled_origins", setOf(origin)).commit())
            OwnedMediaHttpServer { request -> if (request.path == "/list.m3u") OwnedMediaHttpServer.Reply(playlist.toByteArray()) else OwnedMediaHttpServer.Reply(bytes, headers = mapOf("Content-Type" to "video/mp4")) }.use { server ->
                val source = Source(sourceId, "自有全屏直播", "${server.url}/list.m3u", -1, origin = origin)
                playlist = "#EXTM3U\n#EXTINF:-1 tvg-id=\"owned-epg\" group-title=\"新闻\",自有频道一\n${server.url}/one.mp4\n#EXTINF:-1 group-title=\"体育\",自有频道二\n${server.url}/two.mp4\n"
                channels = CatalogParser.live(playlist, sourceId, source.url)
                assertEquals(2, channels.size); app.library.saveSources(listOf(source))
                val initial = liveChannelEpisode(channels[0])!!
                withContext(Dispatchers.Main) { player.volume = 1f; player.setMediaItem(playbackItem(channels[0], initial.second, initial.first.name)) }
                withTimeout(5000) { while (!withContext(Dispatchers.Main) { player.currentMediaItem?.mediaMetadata?.extras?.getString("domain") == "live" }) delay(40) }
                inst.setInTouchMode(false)
                withContext(Dispatchers.Main) { activity.setContent { androidx.tv.material3.MaterialTheme { PlaybackScreen(player, {}, 0, {}, {}, liveSources = listOf(source)) } } }
                withTimeout(5000) { while (stats().getInt("surfaceWidth") <= 0) delay(40) }
                withContext(Dispatchers.Main) { player.prepare(); player.play() }
                phase = "initial-playback"
                playing(channels[0]); assertTrue(nodes().none { it.text?.toString() == "重试" && it.isVisibleToUser })
                phase = "channel-panel-navigation"
                openChannelPanel()
                assertEquals(1, server.requests.count { it.path == "/list.m3u" })
                key(KeyEvent.KEYCODE_DPAD_DOWN); focus("自有频道二")
                assertEquals(channels[0].id, withContext(Dispatchers.Main) { Media.from(JSONObject(player.currentMediaItem!!.mediaMetadata.extras!!.getString("media")!!)).id })
                phase = "channel-panel-switch"; key(KeyEvent.KEYCODE_DPAD_CENTER); playing(channels[1]); screenshot("live-channel-playing.png")
                val queueId = withContext(Dispatchers.Main) { player.currentMediaItem!!.mediaId }
                phase = "last-channel-boundary"
                key(KeyEvent.KEYCODE_DPAD_DOWN); text("最后一个可用频道"); assertEquals(queueId, withContext(Dispatchers.Main) { player.currentMediaItem!!.mediaId })
                assertEquals("The boundary key must not reload the playlist", 1, server.requests.count { it.path == "/list.m3u" })
                phase = "canvas-switch"; key(KeyEvent.KEYCODE_DPAD_UP); playing(channels[0])
                openChannelPanel(); key(KeyEvent.KEYCODE_BACK); focus("频道")
                assertEquals(1, server.requests.count { it.path == "/list.m3u" })
                key(KeyEvent.KEYCODE_DPAD_RIGHT); focus("线路")
                key(KeyEvent.KEYCODE_DPAD_CENTER); text("策略"); screenshot("live-fullscreen-routes-758.png")
                key(KeyEvent.KEYCODE_BACK); focus("线路")
                key(KeyEvent.KEYCODE_BACK); openChannelPanel()
                app.library.saveSources(listOf(source.copy(enabled = false)))
                val before = withContext(Dispatchers.Main) { player.currentMediaItem!!.mediaId }
                phase = "revoked-source-selection"
                val secondChannelReads = server.requests.count { it.path == "/two.mp4" }
                key(KeyEvent.KEYCODE_DPAD_DOWN); focus("自有频道二"); key(KeyEvent.KEYCODE_DPAD_CENTER); text("频道来源已变化")
                assertEquals("Revoked source must not request channel media", secondChannelReads, server.requests.count { it.path == "/two.mp4" })
                assertEquals(1, server.requests.count { it.path == "/list.m3u" })
                assertEquals(before, withContext(Dispatchers.Main) { player.currentMediaItem!!.mediaId }); key(KeyEvent.KEYCODE_BACK)
                app.library.saveSources(listOf(source)); preview.edit().putBoolean("previewMute", true).commit()
                val now = System.currentTimeMillis(); val programme = Programme("owned-epg", "自有当前节目", now - 60_000, now + 60_000)
                val guide = EpgGuide(mapOf("owned-epg" to setOf("自有频道一")), mapOf("owned-epg" to listOf(programme)))
                val entered = AtomicInteger()
                phase = "preview-focus"
                withContext(Dispatchers.Main) {
                    player.pause(); player.stop(); player.volume = 0f
                    val model = ViewModelProvider(activity)[AppModel::class.java]
                    activity.setContent { TvDisplayTheme(TvDisplaySettings()) { Column(Modifier.fillMaxSize().background(Back).padding(16.dp)) {
                        LivePage(AppState(page = "直播", sources = listOf(source), activeRepository = origin, selectedSource = source.id, items = channels, epg = guide), model, player, FocusRequester(), {}) { entered.incrementAndGet() }
                    } } }
                }
                inst.setInTouchMode(false)
                focus("自有频道一")
                val previous = withContext(Dispatchers.Main) { player.currentMediaItem?.mediaId }
                key(KeyEvent.KEYCODE_DPAD_RIGHT); focus("进入全屏")
                key(KeyEvent.KEYCODE_DPAD_RIGHT); focus("线路")
                key(KeyEvent.KEYCODE_DPAD_CENTER); text("策略"); screenshot("live-preview-routes-758.png")
                key(KeyEvent.KEYCODE_BACK); focus("线路")
                key(KeyEvent.KEYCODE_DPAD_RIGHT); focus("查看节目单")
                key(KeyEvent.KEYCODE_DPAD_LEFT); focus("线路")
                key(KeyEvent.KEYCODE_DPAD_LEFT); focus("进入全屏")
                key(KeyEvent.KEYCODE_DPAD_LEFT); focus("自有频道一")
                assertEquals(previous, withContext(Dispatchers.Main) { player.currentMediaItem?.mediaId })
                assertFalse(withContext(Dispatchers.Main) { player.isPlaying })
                phase = "preview-favorite-filter"
                key(KeyEvent.KEYCODE_DPAD_UP); focus("全部")
                key(KeyEvent.KEYCODE_DPAD_RIGHT); focus("收藏"); key(KeyEvent.KEYCODE_DPAD_CENTER); text("暂无收藏频道")
                key(KeyEvent.KEYCODE_DPAD_LEFT); focus("全部"); key(KeyEvent.KEYCODE_DPAD_CENTER)
                key(KeyEvent.KEYCODE_DPAD_DOWN); focus("自有频道一")
                assertEquals(previous, withContext(Dispatchers.Main) { player.currentMediaItem?.mediaId })
                phase = "preview-playback"; key(KeyEvent.KEYCODE_DPAD_CENTER); playing(channels[0]); assertEquals(0, entered.get())
                screenshot("live-preview-home-758.png")
                tap("节目单设置")
                val node = withTimeout(6000) {
                    var action: AccessibilityNodeInfo? = null
                    while (action == null) {
                        action = nodes().asSequence().filter { it.isVisibleToUser && label(it).matches(Regex("^\\d\\d-\\d\\d .*自有当前节目.*")) }
                            .mapNotNull { leaf -> generateSequence(leaf) { it.parent }.firstOrNull { it.isClickable } }.firstOrNull()
                        if (action == null) delay(40)
                    }
                    action
                }
                phase = "programme-to-fullscreen"
                assertTrue(node.performAction(AccessibilityNodeInfo.ACTION_CLICK)); withTimeout(5000) { while (entered.get() == 0) delay(30) }
                assertEquals(1f, withContext(Dispatchers.Main) { player.volume }, 0f); playing(channels[0])
                File(context.filesDir, "live-channel-service.json").writeText(JSONObject().put("status", "passed").put("samples", samples)
                    .put("loadsCurrentSourceWithoutGlobalCatalogMutation", true).put("channelFocusDoesNotPlay", true).put("dpadAndConfirmAndControlEntry", true)
                    .put("previewRoutesAndGuideFocusAreReversible", true)
                    .put("favoritesAndAllReachableWithRemoteWithoutAutoplay", true)
                    .put("boundaryDoesNotRestart", true).put("loadedCatalogRetainedOnReopen", true).put("sourceDisabledBeforeSelectRejected", true)
                    .put("epgFullscreenRestoresPreviewMute", true).put("originalVideo", "320x180 AVC owned fixture").put("thirdPartyExecuted", false).put("realTvVerified", false).toString(2))
            }
        } catch (e: Throwable) { screenshot("live-channel-service-failure.png"); throw AssertionError("Failed at $phase", e) }
        finally {
            preview.edit().apply { if (hadMute) putBoolean("previewMute", oldMute) else remove("previewMute") }.commit()
            withContext(Dispatchers.Main) { activity.setContent { } }
            inst.waitForIdleSync()
            withContext(Dispatchers.Main) { player.pause(); player.stop(); player.volume = oldVolume; player.clearMediaItems(); player.release(); activity.finish() }
            delay(300); app.library.deleteSource(sourceId); channels.forEach { app.library.deleteHistory(it.id) }; file.delete()
            check(repositories.edit().apply {
                if (enabledOrigins == null) remove("enabled_origins") else putStringSet("enabled_origins", enabledOrigins)
            }.commit())
        }
    }
}
