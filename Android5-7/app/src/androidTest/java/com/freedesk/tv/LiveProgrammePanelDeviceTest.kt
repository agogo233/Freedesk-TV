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
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModelProvider
import androidx.media3.session.*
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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

class LiveProgrammePanelDeviceTest {
    private val inst get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = inst.targetContext
    private fun nodes(): List<AccessibilityNodeInfo> {
        inst.uiAutomation.clearCache(); val result = mutableListOf<AccessibilityNodeInfo>()
        fun visit(n: AccessibilityNodeInfo?) { if (n == null) return; result += n; repeat(n.childCount) { visit(n.getChild(it)) } }
        visit(inst.uiAutomation.rootInActiveWindow); return result
    }
    private fun label(n: AccessibilityNodeInfo): String = n.contentDescription?.toString() ?: n.text?.toString() ?: buildString { repeat(n.childCount) { n.getChild(it)?.let { append(label(it)) } } }
    private suspend fun focus(value: String) { withTimeoutOrNull(6000) { while (nodes().firstOrNull { it.isFocused }?.let(::label)?.startsWith(value) != true) delay(40) } ?: error("Expected $value; focused=${nodes().firstOrNull { it.isFocused }?.let(::label)}") }
    private suspend fun text(value: String) { withTimeout(8000) { while (nodes().none { it.isVisibleToUser && it.text?.toString()?.contains(value) == true }) delay(40) } }
    private suspend fun key(code: Int) { inst.sendKeyDownUpSync(code); delay(250) }
    private suspend fun click(value: String) {
        text(value); var node = nodes().first { it.isVisibleToUser && it.text?.toString() == value }
        while (!node.isClickable) node = node.parent!!
        assertTrue(node.performAction(AccessibilityNodeInfo.ACTION_CLICK)); delay(250)
    }
    private fun bounds(value: String): Rect {
        var node = nodes().first { it.isVisibleToUser && it.text?.toString() == value }; while (!node.isClickable) node = node.parent!!
        return Rect().also { node.getBoundsInScreen(it) }
    }
    private fun screenshot(name: String) { inst.uiAutomation.takeScreenshot()?.let { image -> File(context.filesDir, name).outputStream().use { image.compress(Bitmap.CompressFormat.PNG, 100, it) }; image.recycle() } }
    private fun programmeXml(rows: List<Programme>): String {
        val format = DateTimeFormatter.ofPattern("yyyyMMddHHmmss Z").withZone(ZoneOffset.UTC)
        return "<tv><channel id='one'><display-name>刷新频道</display-name></channel>" + rows.joinToString("") { row ->
            "<programme channel='one' start='${format.format(Instant.ofEpochMilli(row.start))}' stop='${format.format(Instant.ofEpochMilli(row.end))}'><title>${row.title}</title><desc>${row.description}</desc></programme>"
        } + "</tv>"
    }
    @Test fun refreshRetainsChangedRowsFindsRemovedNeighbourAndDoesNotStealHeaderFocus() = runBlocking<Unit> {
        val app = context.applicationContext as FreedeskApplication; val id = "owned-epg-refresh-${java.util.UUID.randomUUID()}"
        val gate = AtomicReference<CountDownLatch?>(null); val xml = AtomicReference("")
        val now = System.currentTimeMillis()
        val a = Programme("one", "刷新当前", now - 60000, now + 300000)
        val b = Programme("one", "刷新中间", now + 600000, now + 1200000)
        val c = Programme("one", "刷新原条目", now + 1200000, now + 1800000, "旧简介")
        val initial = listOf(a, b, c); xml.set(programmeXml(initial))
        val activity = inst.startActivitySync(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
        var url = ""
        var tracingPanel = false
        try {
            OwnedMediaHttpServer { gate.get()?.let { check(it.await(8, TimeUnit.SECONDS)) }; OwnedMediaHttpServer.Reply(xml.get().toByteArray()) }.use { server ->
                url = server.url + "/epg.xml"; val source = Source(id, "刷新焦点", server.url + "/list", -1, epgUrl = url)
                val media = Media(id, id, id, "刷新频道", domain = "live", tvgId = "one")
                app.library.saveSources(listOf(source)); app.epgCache.write(url, xml.get().toByteArray()); inst.setInTouchMode(false)
                android.os.Trace.beginSection("owned-programme-panel-752")
                tracingPanel = true
                withContext(Dispatchers.Main) { activity.setContent { androidx.tv.material3.MaterialTheme { LiveProgrammePanel(media, {}, {}) } } }
                suspend fun requested(count: Int) { withTimeout(4000) { while (server.requests.size < count) delay(40) } }
                focus(a.title); key(KeyEvent.KEYCODE_DPAD_DOWN); focus(b.title); key(KeyEvent.KEYCODE_DPAD_DOWN); focus(c.title)
                key(KeyEvent.KEYCODE_DPAD_DOWN); focus("刷新节目单")
                gate.set(CountDownLatch(1)); xml.set(programmeXml(listOf(a, b, c.copy(description = "新简介", end = c.end + 60000))))
                key(KeyEvent.KEYCODE_DPAD_CENTER); requested(1); text("正在读取节目单")
                assertTrue(nodes().any { it.text?.toString() == c.title && it.isVisibleToUser })
                key(KeyEvent.KEYCODE_DPAD_UP); focus(c.title); val oldTop = bounds(c.title).top
                gate.get()!!.countDown(); text("节目单已更新"); focus(c.title)
                assertTrue("Visible focused row must retain its scroll position", kotlin.math.abs(oldTop - bounds(c.title).top) <= 2)
                key(KeyEvent.KEYCODE_DPAD_CENTER); text("新简介"); key(KeyEvent.KEYCODE_BACK); focus(c.title)
                val d = c.copy(title = "刷新最近邻", start = c.start + 60000, end = c.end + 60000)
                gate.set(CountDownLatch(1)); xml.set(programmeXml(listOf(a, b, d)))
                key(KeyEvent.KEYCODE_DPAD_DOWN); focus("刷新节目单"); key(KeyEvent.KEYCODE_DPAD_CENTER); requested(2)
                key(KeyEvent.KEYCODE_DPAD_UP); focus(c.title); gate.get()!!.countDown(); text("节目单已更新"); focus(d.title)
                screenshot("epg-refresh-neighbour.png")
                gate.set(CountDownLatch(1)); xml.set(programmeXml(listOf(a, b, d, d.copy(title = "新增节目", start = d.start + 300000, end = d.end + 300000))))
                key(KeyEvent.KEYCODE_DPAD_DOWN); focus("刷新节目单"); key(KeyEvent.KEYCODE_DPAD_CENTER); requested(3)
                gate.get()!!.countDown(); text("节目单已更新"); focus("刷新节目单")
                gate.set(CountDownLatch(1)); xml.set("<tv/>")
                key(KeyEvent.KEYCODE_DPAD_CENTER); requested(4); key(KeyEvent.KEYCODE_DPAD_DOWN); focus("关闭节目单")
                gate.get()!!.countDown(); text("暂无匹配节目"); focus("关闭节目单")
                android.os.Trace.endSection()
                tracingPanel = false
                inst.sendStatus(0, Bundle().apply { putInt("ownedProgrammePanelPid", android.os.Process.myPid()) })
                File(context.filesDir, "epg-refresh-focus.json").writeText(JSONObject().put("status", "passed").put("oldRowsRemainWhileLoading", true)
                    .put("descriptionAndEndUpdateRetainIdentity", true).put("visibleRowScrollPositionRetained", true).put("removedRowUsesNearestTime", true).put("headerFocusNotStolen", true)
                    .put("closeFocusNotStolenOnEmptyGuide", true).put("thirdPartyExecuted", false).toString(2))
            }
        } catch (e: Throwable) { screenshot("epg-refresh-focus-failure.png"); throw e }
        finally {
            if (tracingPanel) android.os.Trace.endSection()
            gate.get()?.countDown(); withContext(Dispatchers.Main) { activity.setContent { }; activity.finish() }; app.library.deleteSource(id)
            if (url.isNotBlank()) android.util.AtomicFile(File(context.filesDir, "epg-cache/${stableId(url)}")).delete()
        }
    }

    @Test fun refreshingOpenDatePickerRetainsHoverUsesNearestDateAndRestoresEmptyGuideClose() = runBlocking<Unit> {
        val app = context.applicationContext as FreedeskApplication; val id = "owned-epg-picker-refresh-${java.util.UUID.randomUUID()}"
        val zone = ZoneId.systemDefault(); val today = LocalDate.now(zone)
        fun row(day: Int) = today.plusDays(day.toLong()).atStartOfDay(zone).toInstant().toEpochMilli().let { Programme("one", "刷新日期$day", it, it + 60000) }
        val gate = AtomicReference<CountDownLatch?>(null); val xml = AtomicReference(programmeXml(listOf(row(0), row(5), row(6), row(7))))
        val activity = inst.startActivitySync(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
        var url = ""
        try {
            OwnedMediaHttpServer { gate.get()?.let { check(it.await(8, TimeUnit.SECONDS)) }; OwnedMediaHttpServer.Reply(xml.get().toByteArray()) }.use { server ->
                url = server.url + "/epg.xml"; val source = Source(id, "日期更新焦点", server.url + "/list", -1, epgUrl = url)
                app.library.saveSources(listOf(source)); app.epgCache.write(url, xml.get().toByteArray())
                val media = Media(id, id, id, "刷新频道", domain = "live", tvgId = "one"); inst.setInTouchMode(false)
                withContext(Dispatchers.Main) { activity.setContent { androidx.tv.material3.MaterialTheme { LiveProgrammePanel(media, {}, {}) } } }
                suspend fun requested(count: Int) { withTimeout(4000) { while (server.requests.size < count) delay(40) } }
                focus("刷新日期0"); key(KeyEvent.KEYCODE_DPAD_UP); focus("日期：$today"); key(KeyEvent.KEYCODE_DPAD_CENTER); focus(today.toString())
                key(KeyEvent.KEYCODE_DPAD_DOWN); focus(today.plusDays(5).toString()); key(KeyEvent.KEYCODE_DPAD_CENTER); focus("日期：${today.plusDays(5)}")
                key(KeyEvent.KEYCODE_DPAD_DOWN); focus("刷新日期5"); key(KeyEvent.KEYCODE_DPAD_DOWN); focus("刷新节目单")
                gate.set(CountDownLatch(1)); xml.set(programmeXml(listOf(row(0), row(6), row(7), row(8))))
                key(KeyEvent.KEYCODE_DPAD_CENTER); requested(1); key(KeyEvent.KEYCODE_DPAD_UP); focus("刷新日期5")
                key(KeyEvent.KEYCODE_DPAD_UP); focus("日期：${today.plusDays(5)}"); key(KeyEvent.KEYCODE_DPAD_CENTER); focus(today.plusDays(5).toString())
                key(KeyEvent.KEYCODE_DPAD_DOWN); key(KeyEvent.KEYCODE_DPAD_DOWN); focus(today.plusDays(7).toString())
                gate.get()!!.countDown(); text(today.plusDays(8).toString()); focus(today.plusDays(7).toString())
                screenshot("epg-picker-refresh-hover.png")
                key(KeyEvent.KEYCODE_BACK); focus("日期：${today.plusDays(6)}"); key(KeyEvent.KEYCODE_DPAD_DOWN); focus("刷新日期6")
                key(KeyEvent.KEYCODE_DPAD_DOWN); focus("刷新节目单")
                gate.set(CountDownLatch(1)); xml.set(programmeXml(listOf(row(0), row(5), row(6), row(7), row(9))))
                key(KeyEvent.KEYCODE_DPAD_CENTER); requested(2); key(KeyEvent.KEYCODE_DPAD_UP); focus("刷新日期6"); key(KeyEvent.KEYCODE_DPAD_UP)
                key(KeyEvent.KEYCODE_DPAD_CENTER); focus(today.plusDays(6).toString()); key(KeyEvent.KEYCODE_DPAD_DOWN); key(KeyEvent.KEYCODE_DPAD_DOWN)
                key(KeyEvent.KEYCODE_DPAD_DOWN); focus("返回节目单"); gate.get()!!.countDown(); text(today.plusDays(9).toString()); focus("返回节目单")
                key(KeyEvent.KEYCODE_BACK); focus("日期：${today.plusDays(6)}"); key(KeyEvent.KEYCODE_DPAD_DOWN); key(KeyEvent.KEYCODE_DPAD_DOWN); focus("刷新节目单")
                gate.set(CountDownLatch(1)); xml.set("<tv/>")
                key(KeyEvent.KEYCODE_DPAD_CENTER); requested(3); key(KeyEvent.KEYCODE_DPAD_UP); key(KeyEvent.KEYCODE_DPAD_UP)
                key(KeyEvent.KEYCODE_DPAD_CENTER); focus(today.plusDays(6).toString()); gate.get()!!.countDown()
                text("暂无匹配节目"); focus("关闭节目单")
                File(context.filesDir, "epg-picker-refresh-focus.json").writeText(JSONObject().put("status", "passed").put("hoverSurvivesInsertedAndRemovedDates", true)
                    .put("removedSelectionUsesNearestDate", true).put("pickerReturnFocusNotStolen", true).put("emptyGuideDismissesPickerToClose", true).put("thirdPartyExecuted", false).toString(2))
            }
        } catch (e: Throwable) { screenshot("epg-picker-refresh-failure.png"); throw e }
        finally {
            gate.get()?.countDown(); withContext(Dispatchers.Main) { activity.setContent { }; activity.finish() }; app.library.deleteSource(id)
            if (url.isNotBlank()) android.util.AtomicFile(File(context.filesDir, "epg-cache/${stableId(url)}")).delete()
        }
    }
    private suspend fun tap(value: String) {
        val rect = bounds(value); val start = SystemClock.uptimeMillis()
        for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
            val event = MotionEvent.obtain(start, SystemClock.uptimeMillis(), action, rect.exactCenterX(), rect.exactCenterY(), 0).apply { source = InputDevice.SOURCE_TOUCHSCREEN }
            try { assertTrue(inst.uiAutomation.injectInputEvent(event, true)) } finally { event.recycle() }; delay(60)
        }
        delay(200)
    }
    private suspend fun swipeDetails() {
        val root = Rect().also { inst.uiAutomation.rootInActiveWindow.getBoundsInScreen(it) }; val start = SystemClock.uptimeMillis()
        for (step in 0..12) {
            val action = when (step) { 0 -> MotionEvent.ACTION_DOWN; 12 -> MotionEvent.ACTION_UP; else -> MotionEvent.ACTION_MOVE }
            val event = MotionEvent.obtain(start, SystemClock.uptimeMillis(), action, root.exactCenterX(), root.height() * (0.65f - step * 0.025f), 0).apply { source = InputDevice.SOURCE_TOUCHSCREEN }
            try { assertTrue(inst.uiAutomation.injectInputEvent(event, true)) } finally { event.recycle() }; delay(25)
        }
    }

    @Test fun actualVideoEpgBookingCacheFailureAndRevocationDoNotSwitchOrPause() = runBlocking<Unit> {
        val app = context.applicationContext as FreedeskApplication
        val id = "owned-fullscreen-epg-${java.util.UUID.randomUUID()}"
        val video = withContext(Dispatchers.Default) { ownedVideoFixture(context, seconds = 60) }; val bytes = video.readBytes()
        val failed = AtomicBoolean(false); val now = System.currentTimeMillis()
        val preservePermission = InstrumentationRegistry.getArguments().getString("preserveProgrammePermission") == "true"
        val permissionRequested = AtomicBoolean(false)
        val date = DateTimeFormatter.ofPattern("yyyyMMddHHmmss Z").withZone(ZoneOffset.UTC)
        fun stamp(time: Long) = date.format(Instant.ofEpochMilli(time))
        val xml = "<tv><channel id='epg'><display-name>自有节目单频道</display-name></channel>" +
            "<programme channel='epg' start='${stamp(now - 60000)}' stop='${stamp(now + 3600000)}'><title>当前节目验证</title></programme>" +
            "<programme channel='epg' start='${stamp(now + 3600000)}' stop='${stamp(now + 7200000)}'><title>未来节目验证</title><desc>" + "可滚动长简介。".repeat(150) + "末尾验证</desc></programme></tv>"
        val future = withContext(Dispatchers.Main) { MediaController.Builder(context, SessionToken(context, ComponentName(context, PlaybackService::class.java))).buildAsync() }
        val player = withContext(Dispatchers.IO) { future.get(10, TimeUnit.SECONDS) }
        val activity = inst.startActivitySync(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
        var media: Media? = null; var reminderId = ""
        suspend fun stats(): Bundle {
            val pending = withContext(Dispatchers.Main) { player.sendCustomCommand(SessionCommand(PLAYBACK_DIAGNOSTICS, Bundle.EMPTY), Bundle.EMPTY) }
            return withContext(Dispatchers.IO) { pending.get(5, TimeUnit.SECONDS).extras }
        }
        try {
            if (!preservePermission && android.os.Build.VERSION.SDK_INT >= 33) inst.uiAutomation.grantRuntimePermission(context.packageName, android.Manifest.permission.POST_NOTIFICATIONS)
            val canBook = withContext(Dispatchers.IO) { app.reminders.canNotify() }
            var playlist = ""
            OwnedMediaHttpServer { request -> if (request.path == "/list.m3u") OwnedMediaHttpServer.Reply(playlist.toByteArray())
                else if (request.path == "/epg.xml") OwnedMediaHttpServer.Reply(xml.toByteArray(), if (failed.get()) 503 else 200)
                else OwnedMediaHttpServer.Reply(bytes, headers = mapOf("Content-Type" to "video/mp4")) }.use { server ->
                val source = Source(id, "自有节目单", "${server.url}/list.m3u", -1)
                playlist = "#EXTM3U x-tvg-url=\"/epg.xml\"\n#EXTINF:-1 tvg-id=\"epg\",自有节目单频道\n${server.url}/video.mp4"
                app.library.saveSources(listOf(source))
                val channel = CatalogParser.live(playlist, id, source.url).single(); media = channel
                val episode = liveChannelEpisode(channel)!!
                withContext(Dispatchers.Main) {
                    player.setMediaItem(playbackItem(channel, episode.second, episode.first.name))
                    activity.setContent { androidx.tv.material3.MaterialTheme { PlaybackScreen(player, {}, 0, {}, {}, liveSources = listOf(source), liveChannels = listOf(channel),
                        requestNotifications = { permissionRequested.set(true) }) } }
                }
                withTimeout(6000) { while (stats().getInt("surfaceWidth") <= 0) delay(40) }
                withContext(Dispatchers.Main) { player.prepare(); player.play() }
                withTimeout(10000) { while (!withContext(Dispatchers.Main) { player.isPlaying && player.currentPosition > 100 } || stats().getLong("videoFrames") < 10) delay(40) }
                val queue = withContext(Dispatchers.Main) { player.currentMediaItem!!.mediaId }; val frames = stats().getLong("videoFrames")
                inst.setInTouchMode(false); key(KeyEvent.KEYCODE_DPAD_LEFT); focus("暂停")
                // A seekable local fixture may have a Skip Forward button between Pause and Channels.
                var passedChannels = false
                for (step in 0..5) {
                    val focused = nodes().firstOrNull { it.isFocused }?.let(::label).orEmpty()
                    if (focused.startsWith("节目单")) break
                    if (focused.startsWith("频道")) passedChannels = true
                    key(KeyEvent.KEYCODE_DPAD_RIGHT)
                }
                assertTrue("Remote traversal must pass the channel control", passedChannels)
                focus("节目单"); key(KeyEvent.KEYCODE_DPAD_CENTER); focus("当前节目验证")
                assertEquals(1, server.requests.count { it.path == "/epg.xml" })
                screenshot("live-programme-playing.png")
                key(KeyEvent.KEYCODE_DPAD_DOWN); focus("未来节目验证"); key(KeyEvent.KEYCODE_DPAD_CENTER); focus("关闭")
                click("预约提醒")
                if (canBook) {
                    text("已预约提醒")
                    reminderId = app.reminders.all().single { it.channelId == channel.id }.id
                    click("取消预约"); text("已取消预约"); assertFalse(app.reminders.all().any { it.id == reminderId })
                } else {
                    assertTrue("The original test requires notifications enabled", preservePermission)
                    text("请允许节目通知后再次预约")
                    assertTrue(permissionRequested.get())
                    assertFalse(app.reminders.all().any { it.channelId == channel.id })
                }
                key(KeyEvent.KEYCODE_BACK); focus("未来节目验证"); key(KeyEvent.KEYCODE_BACK); focus("节目单")
                key(KeyEvent.KEYCODE_DPAD_CENTER); focus("当前节目验证")
                assertEquals("Fresh cache must avoid another HTTP request", 1, server.requests.count { it.path == "/epg.xml" })
                click("预约节目"); focus("关闭"); text("未来节目验证")
                key(KeyEvent.KEYCODE_BACK); focus("预约节目"); key(KeyEvent.KEYCODE_BACK); focus("节目单")
                key(KeyEvent.KEYCODE_DPAD_CENTER); focus("当前节目验证")
                failed.set(true); key(KeyEvent.KEYCODE_DPAD_DOWN); focus("未来节目验证"); key(KeyEvent.KEYCODE_DPAD_DOWN); focus("刷新节目单"); key(KeyEvent.KEYCODE_DPAD_CENTER)
                text("刷新失败，继续使用缓存"); focus("刷新节目单")
                assertEquals(2, server.requests.count { it.path == "/epg.xml" })
                app.library.saveSources(listOf(source.copy(enabled = false)))
                key(KeyEvent.KEYCODE_DPAD_UP); focus("未来节目验证"); key(KeyEvent.KEYCODE_DPAD_CENTER); text("来源已变化，请返回频道列表")
                assertTrue(nodes().none { it.text?.toString() == "节目详情" })
                assertEquals(queue, withContext(Dispatchers.Main) { player.currentMediaItem!!.mediaId })
                assertTrue(withContext(Dispatchers.Main) { player.isPlaying }); assertTrue(stats().getLong("videoFrames") > frames)
                File(context.filesDir, "live-programme-playback.json").writeText(JSONObject().put("status", "passed").put("nativeFramesBefore", frames).put("nativeFramesAfter", stats().getLong("videoFrames"))
                    .put("sameQueueAndStillPlaying", true).put("freshCacheNoDownload", true).put("playlistHeaderEpgDiscovered", true).put("refreshFailureKeepsCache", true)
                    .put("bookCancelPersisted", canBook).put("notificationRequestOnlyVerified", !canBook && permissionRequested.get())
                    .put("backRestoresProgrammeAndControl", true).put("revokedSourceCannotOpenDetails", true).put("thirdPartyExecuted", false).put("realTvVerified", false).toString(2))
            }
        } catch (e: Throwable) { screenshot("live-programme-playback-failure.png"); throw e }
        finally {
            if (reminderId.isNotBlank()) app.reminders.cancel(reminderId)
            withContext(Dispatchers.Main) { activity.setContent { } }; inst.waitForIdleSync()
            withContext(Dispatchers.Main) { player.stop(); player.clearMediaItems(); player.release(); activity.finish() }
            delay(300); app.library.deleteSource(id); media?.let { app.library.deleteHistory(it.id) }; video.delete()
        }
    }

    @Test fun cachedManualMappingAndLongDetailsFit540dpAtDoubleText() = runBlocking<Unit> {
        val app = context.applicationContext as FreedeskApplication; val id = "owned-epg-viewport-${java.util.UUID.randomUUID()}"
        val source = Source(id, "视口节目单", "https://example.invalid/list.m3u", -1, epgUrl = "https://example.invalid/$id.xml")
        val media = Media(id, id, id, "重名频道", domain = "live")
        val now = System.currentTimeMillis(); val date = DateTimeFormatter.ofPattern("yyyyMMddHHmmss Z").withZone(ZoneOffset.UTC)
        fun stamp(time: Long) = date.format(Instant.ofEpochMilli(time))
        val xml = "<tv><channel id='a'><display-name>重名频道</display-name></channel><channel id='b'><display-name>重名频道</display-name></channel>" +
            "<programme channel='a' start='${stamp(now - 1000)}' stop='${stamp(now + 1000)}'><title>错误匹配节目</title></programme>" +
            (1..48).joinToString("") { i -> "<programme channel='b' start='${stamp(now + (i - 39) * 60000L)}' stop='${stamp(now + (i - 38) * 60000L)}'><title>手动匹配节目$i</title><desc>${"长简介滚动验证。".repeat(200)}简介末尾</desc></programme>" } + "</tv>"
        val mapping = context.getSharedPreferences("epg-mapping", 0); val mappingKey = stableId(media.id, source.epgUrl)
        val activity = inst.startActivitySync(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
        val shown = mutableStateOf(true); val scale = mutableFloatStateOf(2f); val density = context.resources.displayMetrics.heightPixels / 540f
        try {
            app.library.saveSources(listOf(source)); app.epgCache.write(source.epgUrl, xml.toByteArray()); mapping.edit().putString(mappingKey, "b").commit()
            inst.setInTouchMode(false)
            withContext(Dispatchers.Main) { activity.setContent { androidx.tv.material3.MaterialTheme { CompositionLocalProvider(LocalDensity provides Density(density, scale.floatValue)) { if (shown.value) LiveProgrammePanel(media, { shown.value = false }, {}) } } } }
            for (font in listOf(2f, 1f)) {
                withContext(Dispatchers.Main) { scale.floatValue = font; shown.value = true }; focus("手动匹配节目39")
                val root = Rect().also { inst.uiAutomation.rootInActiveWindow.getBoundsInScreen(it) }
                assertTrue(root.contains(bounds("关闭节目单"))); assertTrue(root.contains(bounds("手动匹配节目39")))
                key(KeyEvent.KEYCODE_DPAD_DOWN); focus("手动匹配节目40"); key(KeyEvent.KEYCODE_DPAD_CENTER); focus("关闭")
                assertTrue(root.contains(bounds("关闭"))); assertTrue(root.contains(bounds("预约提醒")))
                val beforeSwipe = Rect().also { rect -> nodes().first { it.text?.toString()?.startsWith("长简介滚动验证。") == true }.getBoundsInScreen(rect) }.top
                inst.setInTouchMode(true); swipeDetails(); delay(300)
                val afterSwipe = Rect().also { rect -> nodes().first { it.text?.toString()?.startsWith("长简介滚动验证。") == true }.getBoundsInScreen(rect) }.top
                assertTrue("Real touch must move the description upward", afterSwipe < beforeSwipe)
                inst.setInTouchMode(false)
                click("阅读详情"); focus("节目详情正文"); repeat(8) { key(KeyEvent.KEYCODE_DPAD_DOWN) }
                screenshot("live-programme-detail-${font.toInt()}.png")
                key(KeyEvent.KEYCODE_BACK); focus("手动匹配节目40")
                repeat(8) { key(KeyEvent.KEYCODE_DPAD_DOWN) }; focus("手动匹配节目48")
                key(KeyEvent.KEYCODE_DPAD_DOWN); focus("刷新节目单"); key(KeyEvent.KEYCODE_DPAD_DOWN); focus("关闭节目单")
                assertTrue(root.contains(bounds("关闭节目单"))); screenshot("live-programme-viewport-${font.toInt()}.png")
                key(KeyEvent.KEYCODE_BACK); assertFalse(shown.value)
            }
            File(context.filesDir, "live-programme-viewport.json").writeText(JSONObject().put("status", "passed").put("logicalHeightDp", 540).put("fontScales", "1,2")
                .put("manualMappingUsed", true).put("currentOffscreenAutofocus", true).put("fixedCloseVisible", true).put("longDetailsRemoteScroll", true)
                .put("backRestoresSelectedRow", true).put("realTouchSwipe", true).put("networkExecuted", false).put("realTvVerified", false).toString(2))
        } catch (e: Throwable) { screenshot("live-programme-viewport-failure.png"); throw e }
        finally { withContext(Dispatchers.Main) { activity.setContent { }; activity.finish() }; app.library.deleteSource(id); mapping.edit().remove(mappingKey).commit() }
    }

    @Test fun datesBeyondFortyEightRowsAndTouchRemoteReturnFit540dp() = runBlocking<Unit> {
        val app = context.applicationContext as FreedeskApplication; val id = "owned-epg-dates-${java.util.UUID.randomUUID()}"
        val source = Source(id, "日期测试", "https://example.invalid/list", -1, epgUrl = "https://example.invalid/$id.xml")
        val media = Media(id, id, id, "日期频道", domain = "live", tvgId = "one")
        val zone = ZoneId.systemDefault(); val today = LocalDate.now(zone)
        val format = DateTimeFormatter.ofPattern("yyyyMMddHHmmss Z").withZone(ZoneOffset.UTC)
        val rows = (0..2).flatMap { day -> (1..60).map { index ->
            val start = today.plusDays(day.toLong()).atStartOfDay(zone).toInstant().toEpochMilli() + (index - 1) * 60000L
            Programme("one", "${if (day == 0) "今日" else if (day == 1) "明日" else "后日"}$index", start, start + 60000, "日期浏览测试")
        } }
        val xml = "<tv><channel id='one'><display-name>日期频道</display-name></channel>" + rows.joinToString("") { row ->
            "<programme channel='one' start='${format.format(Instant.ofEpochMilli(row.start))}' stop='${format.format(Instant.ofEpochMilli(row.end))}'><title>${row.title}</title><desc>${row.description}</desc></programme>"
        } + "</tv>"
        val activity = inst.startActivitySync(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
        val shown = mutableStateOf(true); val scale = mutableFloatStateOf(2f); val density = context.resources.displayMetrics.heightPixels / 540f
        try {
            app.library.saveSources(listOf(source)); app.epgCache.write(source.epgUrl, xml.toByteArray()); inst.setInTouchMode(false)
            withContext(Dispatchers.Main) { activity.setContent { androidx.tv.material3.MaterialTheme { CompositionLocalProvider(LocalDensity provides Density(density, scale.floatValue)) { if (shown.value) LiveProgrammePanel(media, { shown.value = false }, {}) } } } }
            for (font in listOf(2f, 1f)) {
                withContext(Dispatchers.Main) { shown.value = true; scale.floatValue = font }
                val initial = rows.filter { Instant.ofEpochMilli(it.start).atZone(zone).toLocalDate() == today }.indexOfFirst { it.current(System.currentTimeMillis()) }.coerceAtLeast(0)
                focus("今日${initial + 1}"); repeat(initial) { key(KeyEvent.KEYCODE_DPAD_UP) }; focus("今日1")
                repeat(59) { key(KeyEvent.KEYCODE_DPAD_DOWN) }; focus("今日60")
                val root = Rect().also { inst.uiAutomation.rootInActiveWindow.getBoundsInScreen(it) }
                assertTrue(root.contains(bounds("今日60"))); assertTrue(root.contains(bounds("关闭节目单")))
                screenshot("epg-date-sixty-${font.toInt()}.png")
                inst.setInTouchMode(true); tap("日期：$today"); text("选择节目日期"); text("时区：${zone.id}")
                inst.setInTouchMode(false); focus(today.toString()); key(KeyEvent.KEYCODE_DPAD_DOWN); focus(today.plusDays(1).toString())
                screenshot("epg-date-picker-${font.toInt()}.png")
                key(KeyEvent.KEYCODE_DPAD_CENTER); focus("日期：${today.plusDays(1)}")
                key(KeyEvent.KEYCODE_DPAD_DOWN); focus("明日1"); key(KeyEvent.KEYCODE_DPAD_CENTER); focus("关闭")
                text("时区：${zone.id}"); text(programmeTime(rows[60].end, zone))
                key(KeyEvent.KEYCODE_BACK); focus("明日1"); key(KeyEvent.KEYCODE_DPAD_UP); focus("日期：${today.plusDays(1)}")
                key(KeyEvent.KEYCODE_DPAD_CENTER); focus(today.plusDays(1).toString()); key(KeyEvent.KEYCODE_BACK); focus("日期：${today.plusDays(1)}")
                key(KeyEvent.KEYCODE_BACK); assertFalse(shown.value)
            }
            val state = AppState(page = "直播", sources = listOf(source), activeRepository = "", selectedSource = source.id,
                items = listOf(media), epg = EpgParser.parse(xml.toByteArray()), epgUrl = source.epgUrl, epgMessage = "日期缓存测试")
            for (font in listOf(2f, 1f)) {
                // Reset the component for each size without changing persisted repository preferences.
                val model = withContext(Dispatchers.Main) { ViewModelProvider(activity)[AppModel::class.java] }
                withContext(Dispatchers.Main) { activity.setContent { androidx.tv.material3.MaterialTheme { CompositionLocalProvider(LocalDensity provides Density(density, font)) {
                    Column(Modifier.fillMaxSize().padding(16.dp)) { key(font) { LivePage(state, model, null, FocusRequester(), {}, fullscreen = {}) } }
                } } } }
                inst.setInTouchMode(false); focus("日期频道"); key(KeyEvent.KEYCODE_DPAD_RIGHT); focus("进入全屏")
                key(KeyEvent.KEYCODE_DPAD_RIGHT); focus("线路"); key(KeyEvent.KEYCODE_DPAD_RIGHT); focus("查看节目单")
                key(KeyEvent.KEYCODE_DPAD_DOWN); focus("节目单设置"); key(KeyEvent.KEYCODE_DPAD_CENTER); focus("节目单地址")
                repeat(4) { if (nodes().firstOrNull { it.isFocused }?.let(::label)?.startsWith(programmeTime(rows.first().start)) != true) key(KeyEvent.KEYCODE_DPAD_DOWN) }
                val anchor = rows.take(60).firstOrNull { it.current(System.currentTimeMillis()) } ?: rows.first()
                focus(programmeTime(anchor.start) + " " + (if (anchor.current(System.currentTimeMillis())) "正在播 · " else "") + anchor.title)
                key(KeyEvent.KEYCODE_DPAD_UP); focus("日期：$today"); key(KeyEvent.KEYCODE_DPAD_CENTER); focus(today.toString())
                key(KeyEvent.KEYCODE_DPAD_DOWN); focus(today.plusDays(1).toString()); key(KeyEvent.KEYCODE_DPAD_CENTER); focus("日期：${today.plusDays(1)}")
                key(KeyEvent.KEYCODE_DPAD_DOWN); focus(programmeTime(rows[60].start) + " 明日1")
                key(KeyEvent.KEYCODE_DPAD_CENTER); focus("关闭"); text("时区：${zone.id}")
                key(KeyEvent.KEYCODE_BACK); focus(programmeTime(rows[60].start) + " 明日1")
                screenshot("epg-date-channel-page-${font.toInt()}.png")
                key(KeyEvent.KEYCODE_DPAD_LEFT); focus("进入全屏"); key(KeyEvent.KEYCODE_DPAD_RIGHT); focus(programmeTime(rows[60].start) + " 明日1")
            }
            File(context.filesDir, "epg-date-navigation.json").writeText(JSONObject().put("status", "passed").put("rowsPerDay", 60).put("availableDays", 3)
                .put("sixtiethRowReachable", true).put("fontScales", "1,2").put("logicalHeightDp", 540).put("realTouchOpensDates", true)
                .put("remoteChangesDay", true).put("cancelRestoresDateFocus", true).put("detailShowsTimezoneAndEnd", true).put("channelPageAlsoFitsBothSizes", true).put("thirdPartyExecuted", false).toString(2))
        } catch (e: Throwable) { screenshot("epg-date-failure.png"); throw e }
        finally { withContext(Dispatchers.Main) { activity.setContent { }; activity.finish() }; app.library.deleteSource(id) }
    }

    @Test fun absentAmbiguousAndChangedDuringDownloadNeverGuessOrPublishOldGuide() = runBlocking<Unit> {
        val app = context.applicationContext as FreedeskApplication; val id = "owned-epg-invalid-${java.util.UUID.randomUUID()}"
        val activity = inst.startActivitySync(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
        val media = Media(id, id, id, "同名频道", domain = "live")
        val phase = mutableIntStateOf(0); var source = Source(id, "缺失节目单", "https://example.invalid/list", -1)
        val xml = ("<tv><channel id='a'><display-name>同名频道</display-name></channel><channel id='b'><display-name>同名频道</display-name></channel>" +
            "<programme channel='a' start='20990101000000 +0000' stop='20990101010000 +0000'><title>不应误选甲</title></programme>" +
            "<programme channel='b' start='20990101000000 +0000' stop='20990101010000 +0000'><title>不应误选乙</title></programme></tv>").toByteArray()
        try {
            OwnedMediaHttpServer { request ->
                if (request.path == "/list.m3u") OwnedMediaHttpServer.Reply("#EXTM3U\n".toByteArray()) else {
                    app.library.saveSources(listOf(source.copy(enabled = false))); OwnedMediaHttpServer.Reply(xml)
                }
            }.use { server ->
                source = source.copy(url = "${server.url}/list.m3u"); app.library.saveSources(listOf(source)); inst.setInTouchMode(false)
                withContext(Dispatchers.Main) { activity.setContent { androidx.tv.material3.MaterialTheme { key(phase.intValue) { LiveProgrammePanel(media, {}, {}) } } } }
                text("未配置节目单"); focus("关闭节目单")
                assertEquals(1, server.requests.count { it.path == "/list.m3u" })
                source = source.copy(epgUrl = "${server.url}/cached.xml"); app.library.saveSources(listOf(source)); app.epgCache.write(source.epgUrl, xml)
                withContext(Dispatchers.Main) { phase.intValue++ }
                text("暂无匹配节目"); assertTrue(server.requests.none { it.path == "/cached.xml" }); focus("关闭节目单")
                source = source.copy(epgUrl = "${server.url}/changed.xml"); app.library.saveSources(listOf(source))
                withContext(Dispatchers.Main) { phase.intValue++ }
                text("来源已变化，请返回频道列表")
                assertEquals(1, server.requests.count { it.path == "/changed.xml" }); assertNull(app.epgCache.read(source.epgUrl))
                assertTrue(nodes().none { it.text?.toString() == "节目详情" })
                File(context.filesDir, "live-programme-invalid.json").writeText(JSONObject().put("status", "passed").put("noUrlCloseReachable", true)
                    .put("ambiguousNameNotGuessed", true).put("freshCacheNoNetwork", true).put("sourceDisabledDuringGetRejectsAndDoesNotCache", true).put("thirdPartyExecuted", false).toString(2))
            }
        } finally { withContext(Dispatchers.Main) { activity.setContent { }; activity.finish() }; app.library.deleteSource(id) }
    }
}
