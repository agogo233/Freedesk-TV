package com.freedesk.tv

import android.content.ComponentName
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Bundle
import android.os.Parcel
import android.view.KeyEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.lifecycle.ViewModelProvider
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.concurrent.TimeUnit

class LiveBrowseRestoreDeviceTest {
    private val inst get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = inst.targetContext
    private var phase = "setup"
    private fun nodes(): List<AccessibilityNodeInfo> {
        inst.uiAutomation.clearCache(); val result = mutableListOf<AccessibilityNodeInfo>()
        fun visit(n: AccessibilityNodeInfo?) { if (n == null) return; result += n; repeat(n.childCount) { visit(n.getChild(it)) } }
        visit(inst.uiAutomation.rootInActiveWindow); return result
    }
    private fun label(n: AccessibilityNodeInfo): String = n.contentDescription?.toString() ?: n.text?.toString() ?: buildString { repeat(n.childCount) { n.getChild(it)?.let { append(label(it)) } } }
    private suspend fun focus(value: String) {
        withTimeoutOrNull(12000) { while (nodes().firstOrNull { it.isFocused }?.let(::label)?.startsWith(value) != true) delay(50) }
            ?: error("Phase $phase: expected $value; focused=${nodes().firstOrNull { it.isFocused }?.let(::label)}")
    }
    private suspend fun key(code: Int) { inst.sendKeyDownUpSync(code); delay(220) }
    private fun bounds(text: String): Rect {
        var node = nodes().first { it.text?.toString() == text && it.isVisibleToUser }; while (!node.isClickable) node = node.parent!!
        return Rect().also { node.getBoundsInScreen(it) }
    }
    private fun shot(name: String) { inst.uiAutomation.takeScreenshot()?.let { image -> File(context.filesDir, name).outputStream().use { image.compress(Bitmap.CompressFormat.PNG, 100, it) }; image.recycle() } }

    @Test fun actualPageReturnAndActivityRecreationRestoreDateProgrammeAndScrollWithoutAutoplay() = runBlocking<Unit> {
        val app = context.applicationContext as FreedeskApplication
        val prefs = context.getSharedPreferences("repository-scope", 0); val hadOrigin = prefs.contains("origin"); val oldOrigin = prefs.getString("origin", null)
        val oldEnabled = prefs.getStringSet("enabled_origins", null)?.toSet()
        val id = "owned-live-state-${java.util.UUID.randomUUID()}"; var origin = ""; var epgUrl = ""
        val mediaIds = mutableSetOf<String>()
        val today = LocalDate.now(ZoneId.systemDefault()); val now = System.currentTimeMillis()
        val rows = listOf(Programme("one", "状态当前", now - 60000, now + 3600000)) + (1..60).map { index ->
            val start = today.plusDays(1).atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli() + (index - 1) * 60000L
            Programme("one", "状态明日$index", start, start + 60000)
        }
        val format = DateTimeFormatter.ofPattern("yyyyMMddHHmmss Z").withZone(ZoneOffset.UTC)
        val xml = "<tv><channel id='one'><display-name>状态频道</display-name></channel>" + rows.joinToString("") {
            "<programme channel='one' start='${format.format(Instant.ofEpochMilli(it.start))}' stop='${format.format(Instant.ofEpochMilli(it.end))}'><title>${it.title}</title></programme>"
        } + "</tv>"
        var activity: MainActivity? = null; var player: MediaController? = null; var model: AppModel? = null
        val monitor = inst.addMonitor(MainActivity::class.java.name, null, false)
        try {
            OwnedMediaHttpServer { request -> when {
                request.path.endsWith(".m3u") -> OwnedMediaHttpServer.Reply("#EXTM3U\n#EXTINF:-1 tvg-id=\"one\",状态频道\nhttp://127.0.0.1:1/must-not-autoplay.mp4\n".toByteArray())
                else -> OwnedMediaHttpServer.Reply(xml.toByteArray())
            } }.use { server ->
                origin = "${server.url}/$id-config.json"; epgUrl = "${server.url}/$id-epg.xml"
                val source = Source(id, "状态恢复来源", "${server.url}/$id-list.m3u", -1, origin = origin, epgUrl = epgUrl)
                app.library.saveSources(listOf(source))
                inst.setInTouchMode(false)
                activity = inst.startActivitySync(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
                withContext(Dispatchers.IO) { monitor.waitForActivityWithTimeout(2000) }
                val controllerFuture = withContext(Dispatchers.Main) { MediaController.Builder(context, SessionToken(context, ComponentName(context, PlaybackService::class.java))).buildAsync() }
                val controller = withContext(Dispatchers.IO) { controllerFuture.get(10, TimeUnit.SECONDS) }; player = controller
                val viewModel = withContext(Dispatchers.Main) { ViewModelProvider(activity!!)[AppModel::class.java] }; model = viewModel
                withTimeout(10000) { while (!withContext(Dispatchers.Main) { viewModel.state.value.sources.any { it.id == id } }) delay(50) }
                withContext(Dispatchers.Main) { controller.pause(); controller.stop(); controller.clearMediaItems(); viewModel.selectRepository(origin); viewModel.page("直播"); viewModel.browse(source) }
                suspend fun ready() { withTimeout(15000) { while (!withContext(Dispatchers.Main) { viewModel.state.value.selectedSource == id && viewModel.state.value.items.isNotEmpty() && viewModel.state.value.epg != null && !viewModel.state.value.busy }) delay(50) } }
                ready(); mediaIds += withContext(Dispatchers.Main) { viewModel.state.value.items.map { it.id } }; phase = "select-future-programme"
                focus("状态频道"); key(KeyEvent.KEYCODE_DPAD_RIGHT); focus("进入全屏")
                key(KeyEvent.KEYCODE_DPAD_RIGHT); focus("线路")
                key(KeyEvent.KEYCODE_DPAD_RIGHT); focus("查看节目单")
                key(KeyEvent.KEYCODE_DPAD_DOWN); focus("节目单设置"); key(KeyEvent.KEYCODE_DPAD_CENTER); focus("节目单地址")
                repeat(4) { if (nodes().firstOrNull { it.isFocused }?.let(::label)?.startsWith(programmeTime(rows.first().start)) != true) key(KeyEvent.KEYCODE_DPAD_DOWN) }
                focus(programmeTime(rows.first().start) + " 正在播 · 状态当前")
                key(KeyEvent.KEYCODE_DPAD_UP); focus("日期：$today"); key(KeyEvent.KEYCODE_DPAD_CENTER); focus(today.toString())
                key(KeyEvent.KEYCODE_DPAD_DOWN); focus(today.plusDays(1).toString()); key(KeyEvent.KEYCODE_DPAD_CENTER); focus("日期：${today.plusDays(1)}")
                key(KeyEvent.KEYCODE_DPAD_DOWN); focus(programmeTime(rows[1].start) + " 状态明日1")
                repeat(49) { key(KeyEvent.KEYCODE_DPAD_DOWN) }
                val target = programmeTime(rows[50].start) + " 状态明日50"; focus(target); delay(300)
                val before = bounds(target); val reads = server.requests.size
                val guideBeforeReturn = withContext(Dispatchers.Main) { requireNotNull(viewModel.state.value.epg) }
                shot("live-state-before-return.png")
                phase = "actual-settings-return"
                withContext(Dispatchers.Main) { viewModel.page("设置") }; delay(400)
                withContext(Dispatchers.Main) { viewModel.page("直播") }; ready(); focus(target); delay(700)
                val after = bounds(target); assertTrue("Scroll position must survive actual page navigation: $before -> $after", kotlin.math.abs(before.top - after.top) <= 2)
                assertEquals("Fresh cache restore must avoid additional playlist/EPG reads", reads, server.requests.size)
                assertSame("The unchanged guide must be reused on return", guideBeforeReturn,
                    withContext(Dispatchers.Main) { viewModel.state.value.epg })
                withContext(Dispatchers.Main) { assertFalse(controller.isPlaying); assertNull(controller.currentMediaItem) }
                shot("live-state-after-return.png")
                phase = "save-and-recreate"
                val savedState = Bundle(); withContext(Dispatchers.Main) { inst.callActivityOnSaveInstanceState(activity!!, savedState) }
                val parcel = Parcel.obtain(); val savedBytes = try { parcel.writeBundle(savedState); parcel.dataSize() } finally { parcel.recycle() }
                assertTrue("Guide/catalogue must not enter Activity saved state: $savedBytes", savedBytes < 256 * 1024)
                val previous = activity!!; withContext(Dispatchers.Main) { previous.recreate() }
                withTimeout(10000) { while (!previous.isDestroyed) delay(50) }
                activity = withContext(Dispatchers.IO) { monitor.waitForActivityWithTimeout(12000) } as? MainActivity
                assertNotNull(activity); assertNotSame(previous, activity)
                focus(target); delay(700); val recreated = bounds(target)
                assertTrue("Scroll position must survive real Activity recreation: $after -> $recreated", kotlin.math.abs(after.top - recreated.top) <= 2)
                assertEquals(reads, server.requests.size)
                withContext(Dispatchers.Main) { assertFalse(controller.isPlaying); assertNull(controller.currentMediaItem) }
                shot("live-state-after-recreate.png")
                phase = "disabled-source-not-restored"
                withContext(Dispatchers.Main) { viewModel.page("设置") }; app.library.saveSources(listOf(source.copy(enabled = false)))
                withContext(Dispatchers.Main) { viewModel.page("直播") }; delay(500)
                withContext(Dispatchers.Main) { assertTrue(viewModel.state.value.selectedSource.isBlank()); assertTrue(viewModel.state.value.items.isEmpty()) }
                assertEquals(reads, server.requests.size)
                phase = "reload-reenabled-source"
                app.library.saveSources(listOf(source)); withContext(Dispatchers.Main) { viewModel.refresh() }
                withTimeout(8000) { while (!withContext(Dispatchers.Main) { viewModel.state.value.sources.any { it.id == id && it.enabled } }) delay(50) }
                withContext(Dispatchers.Main) { viewModel.browse(source) }; ready()
                phase = "changed-source-not-restored"
                withContext(Dispatchers.Main) { viewModel.page("设置") }
                val changedReads = server.requests.size; app.library.saveSources(listOf(source.copy(url = "${server.url}/changed.m3u")))
                withContext(Dispatchers.Main) { viewModel.page("直播") }; delay(500)
                withContext(Dispatchers.Main) { assertTrue(viewModel.state.value.selectedSource.isBlank()); assertTrue(viewModel.state.value.items.isEmpty()) }
                assertEquals(changedReads, server.requests.size)
                File(context.filesDir, "live-page-state-restore.json").writeText(JSONObject().put("status", "passed").put("actualFreedeskApp", true)
                    .put("actualPageNavigation", true).put("actualActivityRecreation", true).put("futureDateAndProgramme50Restored", true)
                    .put("beforeTop", before.top).put("afterReturnTop", after.top).put("afterRecreateTop", recreated.top).put("savedStateBytes", savedBytes)
                    .put("freshRestoreMakesNoHttpRead", true).put("doesNotAutoplay", true).put("disabledAndChangedSourceRejected", true)
                    .put("unchangedGuideInstanceReused", true)
                    .put("processDeathVerified", false).put("thirdPartyExecuted", false).put("realTvVerified", false).toString(2))
            }
        } catch (e: Throwable) { shot("live-page-state-failure.png"); File(context.filesDir, "live-page-state-failure.json").writeText(JSONObject().put("phase", phase).put("message", e.message).toString(2)); throw e }
        finally {
            withContext(Dispatchers.Main) { model?.cancel(); activity?.setContent { } }; inst.waitForIdleSync()
            withContext(Dispatchers.Main) { player?.pause(); player?.stop(); player?.clearMediaItems(); player?.release(); activity?.finish() }
            inst.removeMonitor(monitor)
            app.library.deleteSource(id)
            mediaIds.forEach { app.library.deleteHistory(it) }
            if (epgUrl.isNotBlank()) android.util.AtomicFile(File(context.filesDir, "epg-cache/${stableId(epgUrl)}")).delete()
            if (prefs.getString("origin", null) == origin) prefs.edit().apply {
                if (hadOrigin) putString("origin", oldOrigin) else remove("origin")
                if (oldEnabled == null) remove("enabled_origins") else putStringSet("enabled_origins", oldEnabled)
            }.commit()
        }
    }
}
