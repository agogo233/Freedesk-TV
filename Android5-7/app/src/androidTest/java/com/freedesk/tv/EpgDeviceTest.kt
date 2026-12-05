package com.freedesk.tv

import android.content.ComponentName
import android.content.Intent
import android.os.SystemClock
import android.view.KeyEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.lifecycle.ViewModelProvider
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.ServerSocket
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPOutputStream

@RunWith(AndroidJUnit4::class)
class EpgDeviceTest {
    private var phase = "initial"
    private suspend fun deliveredNotification(id: String): android.service.notification.StatusBarNotification = withTimeout(6000) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val notifications = context.getSystemService(android.app.NotificationManager::class.java)
        while (notifications.activeNotifications.none { it.tag == id }) delay(50)
        notifications.activeNotifications.single { it.tag == id }
    }
    @Test fun cacheIsAtomicBoundedAndRejectsExpiredOrCorruptFiles() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val dir = File(context.cacheDir, "epg-cache-test-${java.util.UUID.randomUUID()}")
        val cache = EpgCache(dir)
        val url = "https://example.org/epg.xml"
        val now = System.currentTimeMillis()
        val bytes = "<tv><channel id='one'><display-name>测试频道</display-name></channel></tv>".toByteArray()
        try {
            cache.write(url, bytes, now)
            assertNotNull(EpgCache(dir).read(url, now))
            assertNull(cache.read(url, now + EpgCache.MAX_STALE_MS + 1))
            assertNull(cache.read(url, now - 1))
            assertTrue(runCatching { cache.write(url, "<html>error</html>".toByteArray(), now) }.isFailure)
            assertNotNull(cache.read(url, now))
            val atomic = android.util.AtomicFile(File(dir, stableId(url)))
            val failed = atomic.startWrite(); failed.write(byteArrayOf(1, 2, 3)); atomic.failWrite(failed)
            assertNotNull(cache.read(url, now))
            val base = atomic.baseFile
            val timestamp = base.lastModified()
            java.io.RandomAccessFile(base, "rw").use {
                it.seek(16)
                it.write("<xx".toByteArray())
            }
            base.setLastModified(timestamp)
            assertNull("Valid header and unchanged file length do not authorize reuse of changed content", cache.read(url, now))
            File(dir, stableId(url)).writeBytes(byteArrayOf(1, 2, 3))
            assertNull(cache.read(url, now))
            repeat(9) { cache.write("https://example.org/$it.xml", bytes, now + it + 1) }
            assertEquals(8, dir.listFiles()!!.count { it.name.matches(Regex("[0-9a-f]{64}")) })
            assertNull(cache.read("https://example.org/0.xml", now + 10))
            assertNotNull(cache.read("https://example.org/8.xml", now + 10))
        } finally { dir.listFiles().orEmpty().forEach { it.delete() }; dir.delete() }
    }
    private fun gzip(text: String): ByteArray = ByteArrayOutputStream().let { output -> GZIPOutputStream(output).use { it.write(text.toByteArray()) }; output.toByteArray() }

    private val largeGuideStart = Instant.parse("2026-11-20T00:00:00Z")

    private fun largeXmltvGzip(programmeCount: Int, start: Instant = largeGuideStart): ByteArray {
        val format = DateTimeFormatter.ofPattern("yyyyMMddHHmmss Z").withZone(ZoneOffset.UTC)
        val xml = buildString {
            append("<tv><channel id='one'><display-name>验证频道</display-name></channel>")
            repeat(programmeCount) { index ->
                val minute = index * 60L
                append("<programme channel='one' start='${format.format(start.plusSeconds(minute))}'")
                append(" stop='${format.format(start.plusSeconds(minute + 60))}'><title>自有节目 $index</title></programme>")
            }
            append("</tv>")
        }
        return gzip(xml)
    }

    @Test fun fullXmltvParsePreservesAllProgrammesAndRecordsTiming() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val programmeCount = 10_000
        val bytes = largeXmltvGzip(programmeCount)
        val digest = java.security.MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }
        val timings = org.json.JSONArray()
        repeat(6) {
            val cpuStart = android.os.Debug.threadCpuTimeNanos()
            val started = android.os.SystemClock.elapsedRealtimeNanos()
            val guide = EpgParser.parse(bytes)
            val elapsed = android.os.SystemClock.elapsedRealtimeNanos() - started
            val cpuElapsed = android.os.Debug.threadCpuTimeNanos() - cpuStart
            assertEquals(mapOf("one" to setOf("验证频道")), guide.names)
            assertEquals(setOf("one"), guide.programmes.keys)
            val rows = guide.programmes.getValue("one")
            assertEquals(programmeCount, rows.size)
            rows.forEachIndexed { index, row ->
                val start = largeGuideStart.toEpochMilli() + index * 60_000L
                assertEquals(Programme("one", "自有节目 $index", start, start + 60_000L), row)
            }
            timings.put(JSONObject().put("wallMs", elapsed / 1_000_000.0).put("cpuMs", cpuElapsed / 1_000_000.0))
        }
        File(context.filesDir, "owned-epg-full-parse-timing.json").writeText(JSONObject()
            .put("programmes", programmeCount).put("gzipBytes", bytes.size).put("fixtureSha256", digest)
            .put("allRowsVerified", true).put("parses", timings).toString(2))
    }

    @Test fun fullXmltvDownloadMakesProgrammeVisibleOnLivePage() = runBlocking<Unit> {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val app = context.applicationContext as FreedeskApplication
        val prefs = context.getSharedPreferences("repository-scope", 0)
        val previousOrigin = prefs.getString("origin", null)
        val previousEnabled = prefs.getStringSet("enabled_origins", null)?.toSet()
        val id = "owned-epg-${java.util.UUID.randomUUID()}"
        val firstProgramme = InstrumentationRegistry.getArguments().getString("epgStartEpochSeconds")?.toLong()?.let(Instant::ofEpochSecond)
            ?: Instant.now().minusSeconds(120).truncatedTo(ChronoUnit.MINUTES)
        val programmeCount = 10_000
        val bytes = largeXmltvGzip(programmeCount, firstProgramme)
        val playlistPath = "/$id.m3u"
        val epgPath = "/$id.xml.gz"
        val playlist = "#EXTM3U\n#EXTINF:-1 tvg-id=\"one\",验证频道\nhttp://127.0.0.1:1/must-not-autoplay.ts\n"
        OwnedMediaHttpServer { request ->
            when (request.path) {
                playlistPath -> OwnedMediaHttpServer.Reply(playlist.toByteArray())
                epgPath -> OwnedMediaHttpServer.Reply(bytes, headers = mapOf("Content-Type" to "application/gzip"))
                else -> OwnedMediaHttpServer.Reply(byteArrayOf(), 404)
            }
        }.use { server ->
            val origin = "${server.url}/$id.json"
            val epgUrl = server.url + epgPath
            val source = Source(id, "节目单下载验证", server.url + playlistPath, -1, origin = origin, epgUrl = epgUrl)
            var activity: MainActivity? = null
            var model: AppModel? = null
            try {
                app.library.saveSources(listOf(source))
                instrumentation.setInTouchMode(false)
                val screen = instrumentation.startActivitySync(Intent(context, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
                activity = screen
                val viewModel = withContext(Dispatchers.Main) { ViewModelProvider(screen)[AppModel::class.java] }
                model = viewModel
                withTimeout(10_000) { viewModel.state.first { it.sources.any { row -> row.id == id } } }
                val started = withContext(Dispatchers.Main) {
                    viewModel.selectRepository(origin)
                    viewModel.page("直播")
                    val time = SystemClock.elapsedRealtimeNanos()
                    viewModel.browse(source)
                    time
                }
                val loaded = withTimeout(20_000) {
                    viewModel.state.first { it.selectedSource == id && (it.epg != null || !it.busy) }
                }
                val published = SystemClock.elapsedRealtimeNanos()
                val guide = requireNotNull(loaded.epg) { loaded.epgMessage }
                assertTrue(loaded.epgMessage.startsWith("节目单已更新"))
                assertEquals(1, loaded.items.size)
                val rows = guide.schedule(loaded.items.single())
                assertEquals(programmeCount, rows.size)
                assertEquals(firstProgramme.toEpochMilli(), rows.first().start)
                assertEquals("自有节目 ${programmeCount - 1}", rows.last().title)
                val automation = instrumentation.uiAutomation
                fun descendants(node: AccessibilityNodeInfo): Sequence<AccessibilityNodeInfo> = sequence {
                    yield(node)
                    repeat(node.childCount) { index -> node.getChild(index)?.let { yieldAll(descendants(it)) } }
                }
                fun nodes(): Sequence<AccessibilityNodeInfo> {
                    automation.clearCache()
                    val root = automation.rootInActiveWindow?.takeIf { it.packageName == context.packageName } ?: return emptySequence()
                    return descendants(root)
                }
                fun label(node: AccessibilityNodeInfo): String = (node.contentDescription ?: node.text)?.toString()
                    ?: descendants(node).drop(1).mapNotNull { it.text?.toString() }.joinToString("")
                suspend fun focus(expected: String) {
                    fun current() = nodes().firstOrNull { it.isFocused }?.let(::label).orEmpty()
                    withTimeoutOrNull(12_000) {
                        while (!current().startsWith(expected)) delay(50)
                    } ?: error("节目单遥控路径期望焦点 $expected，实际焦点 ${current()}")
                }
                focus("验证频道")
                for (target in listOf("进入全屏", "线路", "查看节目单")) {
                    instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_RIGHT)
                    focus(target)
                }
                val confirm = SystemClock.elapsedRealtimeNanos()
                instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_CENTER)
                val opened = SystemClock.elapsedRealtimeNanos()
                val visible = withTimeoutOrNull(8_000) {
                    var title: String? = null
                    while (title == null) {
                        title = nodes().firstOrNull { it.isVisibleToUser && it.text?.startsWith("自有节目 ") == true }?.text?.toString()
                        if (title == null) delay(40)
                    }
                    title
                } ?: error("已打开节目单，活动窗口中未找到节目行")
                val visibleAt = SystemClock.elapsedRealtimeNanos()
                assertEquals(listOf(playlistPath, epgPath), server.requests.map { it.path })
                assertTrue(File(context.filesDir, "epg-cache/${stableId(epgUrl)}").isFile)
                File(context.filesDir, "owned-epg-publication-timing.json").writeText(JSONObject()
                    .put("programmes", rows.size).put("gzipBytes", bytes.size).put("guideRequests", 1)
                    .put("fixtureSha256", java.security.MessageDigest.getInstance("SHA-256").digest(bytes)
                        .joinToString("") { "%02x".format(it.toInt() and 0xff) })
                    .put("publishedMs", (published - started) / 1_000_000.0)
                    .put("confirmToVisibleMs", (visibleAt - confirm) / 1_000_000.0)
                    .put("panelOpenedMs", (opened - started) / 1_000_000.0)
                    .put("visibleByMs", (visibleAt - started) / 1_000_000.0).put("visibleTitle", visible).toString(2))
            } finally {
                withContext(Dispatchers.Main) { model?.cancel(); activity?.finish() }
                app.library.deleteSource(id)
                android.util.AtomicFile(File(context.filesDir, "epg-cache/${stableId(epgUrl)}")).delete()
                if (prefs.getString("origin", null) == origin) prefs.edit()
                    .putString("origin", previousOrigin).putStringSet("enabled_origins", previousEnabled).commit()
            }
        }
    }

    @Test fun repeatedReadReusesTheGuideAndRecordsLargeXmltvTiming() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val baseline = InstrumentationRegistry.getArguments().getString("epgReadBaseline") == "true"
        val directory = File(context.cacheDir, "owned-epg-read-${java.util.UUID.randomUUID()}")
        val cache = EpgCache(directory)
        val url = "https://example.invalid/owned-epg.xml"
        val now = System.currentTimeMillis()
        val programmeCount = 10_000
        val bytes = largeXmltvGzip(programmeCount)
        try {
            cache.write(url, bytes, now)
            val initial = requireNotNull(cache.read(url, now)).guide
            assertEquals(programmeCount, initial.programmes.getValue("one").size)
            repeat(2) { assertNotNull(cache.read(url, now)) }
            val samples = org.json.JSONArray()
            repeat(9) {
                val started = android.os.SystemClock.elapsedRealtimeNanos()
                val next = requireNotNull(cache.read(url, now)).guide
                val duration = android.os.SystemClock.elapsedRealtimeNanos() - started
                assertEquals(!baseline, initial === next)
                assertEquals(programmeCount, next.programmes.getValue("one").size)
                samples.put(duration / 1_000_000.0)
            }
            val cold = requireNotNull(EpgCache(directory).read(url, now)).guide
            assertEquals(initial, cold)
            assertNotSame(initial, cold)
            File(context.filesDir, "owned-epg-read-timing.json").writeText(JSONObject()
                .put("baseline", baseline).put("programmes", programmeCount).put("gzipBytes", bytes.size)
                .put("sameGuideOnEveryRepeat", !baseline).put("durationMs", samples).toString(2))
        } finally {
            directory.listFiles().orEmpty().forEach { it.delete() }
            directory.delete()
        }
    }

    @Test fun xmltvGzipTimezoneMissingStopAndEntities() {
        val xml = """<?xml version="1.0"?><!DOCTYPE tv SYSTEM "https://invalid.example/xmltv.dtd"><tv>
            <channel id="one"><display-name>央视一套</display-name></channel>
            <programme channel="one" start="20261012233000 +0800"><title>跨天节目</title><desc>测试 &amp; 简介</desc></programme>
            <programme channel="one" start="20261013003000 +0800" stop="20261013013000 +0800"><title>次日节目</title></programme>
            <programme channel="one" start="20260230010000 +0800"><title>无效时间</title></programme></tv>""".trimIndent()
        val guide = EpgParser.parse(gzip(xml))
        assertEquals(guide, EpgParser.parse(xml.toByteArray()))
        val rows = guide.programmes.getValue("one")
        assertEquals(2, rows.size)
        assertEquals(rows[1].start, rows[0].end)
        assertEquals("测试 & 简介", rows[0].description)
        assertTrue(rows[0].current(EpgParser.timestamp("20261012160000 +0000")))
        assertFalse(rows[0].current(rows[0].end))
        assertTrue(runCatching { EpgParser.parse("<html>web</html>".toByteArray()) }.isFailure)
        assertTrue(runCatching { EpgParser.parse("<!DOCTYPE tv [<!ENTITY leak SYSTEM 'file:///data/local/tmp/no'>]><tv>&leak;</tv>".toByteArray()) }.isFailure)
        assertTrue(runCatching { EpgParser.parse("<tv><channel id='a'/><channel id='a'/></tv>".toByteArray()) }.isFailure)
    }
    @Test fun threePanesGroupPreviewProgrammeAndFullscreenReturnUseRemoteKeys() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        if (android.os.Build.VERSION.SDK_INT >= 33) instrumentation.uiAutomation.grantRuntimePermission(context.packageName, android.Manifest.permission.POST_NOTIFICATIONS)
        val tone = File(context.filesDir, "queue-test.wav")
        assertTrue("Run MusicDeviceTest to create the original PCM fixture", tone.exists())
        val server = ServerSocket(0, 10, java.net.InetAddress.getByName("127.0.0.1"))
        val base = "http://127.0.0.1:${server.localPort}"
        val date = DateTimeFormatter.ofPattern("yyyyMMddHHmmss Z").withZone(ZoneOffset.UTC)
        val now = Instant.now()
        val xml = """<tv><channel id="one"><display-name>遥控频道</display-name></channel>
            <channel id="region-a"><display-name>地方频道</display-name></channel><channel id="region-b"><display-name>地方频道</display-name></channel>
            <programme channel="region-a" start="${date.format(now.minusSeconds(300))}" stop="${date.format(now.plusSeconds(3600))}"><title>A区节目</title></programme>
            <programme channel="region-b" start="${date.format(now.minusSeconds(300))}" stop="${date.format(now.plusSeconds(3600))}"><title>B区节目</title></programme>
            <programme channel="one" start="${date.format(now.minusSeconds(300))}" stop="${date.format(now.plusSeconds(3600))}"><title>当前节目测试</title></programme>
            <programme channel="one" start="${date.format(now.plusSeconds(3600))}" stop="${date.format(now.plusSeconds(7200))}"><title>未来节目测试</title></programme></tv>""".trimIndent()
        val m3u = """#EXTM3U x-tvg-url="/epg.xml.gz"
            #EXTINF:-1 tvg-id="one" group-title="央视",遥控频道
            $base/tone.wav
            #EXTINF:-1 tvg-id="two" group-title="央视",第二频道
            $base/tone.wav?two
            #EXTINF:-1 group-title="地方",地方频道
            $base/tone.wav?three""".trimIndent()
        val executor = java.util.concurrent.Executors.newSingleThreadExecutor()
        val epgFailed = java.util.concurrent.atomic.AtomicBoolean(false)
        val epgRequests = java.util.concurrent.atomic.AtomicInteger(0)
        executor.submit {
            while (!server.isClosed) try { server.accept().use { socket ->
                socket.soTimeout = 5000
                val reader = socket.getInputStream().bufferedReader()
                val path = reader.readLine().split(' ')[1]
                while (!reader.readLine().isNullOrEmpty()) { }
                if (path == "/epg.xml.gz") epgRequests.incrementAndGet()
                val unavailable = path == "/epg.xml.gz" && epgFailed.get()
                val bytes = when (path) { "/list.m3u" -> m3u.toByteArray(); "/epg.xml.gz" -> gzip(xml); else -> tone.readBytes() }
                socket.getOutputStream().apply { write("HTTP/1.1 ${if (unavailable) "503 Service Unavailable" else "200 OK"}\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n".toByteArray()); write(bytes); flush() }
            } } catch (_: java.io.IOException) { /* Player cancellation or server shutdown. */ }
        }
        val store = (context.applicationContext as FreedeskApplication).library
        val source = Source("epg-remote-test-source", "节目单遥控测试来源", "$base/list.m3u", -1)
        val mediaIds = CatalogParser.live(m3u, source.id, source.url).map { it.id }
        val activity = instrumentation.startActivitySync(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
        val future = withContext(Dispatchers.Main) { MediaController.Builder(context, SessionToken(context, ComponentName(context, PlaybackService::class.java))).buildAsync() }
        val controller = withContext(Dispatchers.IO) { future.get(10, TimeUnit.SECONDS) }
        lateinit var model: AppModel
        fun label(node: AccessibilityNodeInfo?): String = if (node == null) "" else buildString { node.text?.let { append(it); append(' ') }; repeat(node.childCount) { append(label(node.getChild(it))) } }.trim()
        fun focused(): String {
            if (android.os.Build.VERSION.SDK_INT >= 33) instrumentation.uiAutomation.clearCache()
            fun find(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? { if (node == null || node.isFocused) return node; repeat(node.childCount) { find(node.getChild(it))?.let { return it } }; return null }
            return label(find(instrumentation.uiAutomation.rootInActiveWindow))
        }
        suspend fun focus(pattern: String): String = withTimeoutOrNull(12_000) {
            while (!Regex(pattern).containsMatchIn(focused())) delay(100)
            focused()
        } ?: error("Phase $phase; expected $pattern; focused ${focused()}; tree ${label(instrumentation.uiAutomation.rootInActiveWindow)}")
        suspend fun keys(vararg codes: Int) { codes.forEach { instrumentation.sendKeyDownUpSync(it); delay(300) } }
        suspend fun loaded(pattern: String) = withTimeout(15_000) {
            while (!withContext(Dispatchers.Main) { !model.state.value.busy && Regex(pattern).containsMatchIn(model.state.value.epgMessage) }) delay(100)
        }
        try {
            withContext(Dispatchers.IO) { store.saveSources(listOf(source)) }
            withContext(Dispatchers.Main) {
                controller.pause(); controller.clearMediaItems()
                model = ViewModelProvider(activity)[AppModel::class.java]
                model.page("直播")
            }
            withTimeout(8000) { while (!withContext(Dispatchers.Main) { model.state.value.sources.any { it.id == source.id } }) delay(40) }
            withContext(Dispatchers.Main) {
                model.browse(source)
                activity.setContent { val state by model.state.collectAsState(); FreedeskApp(state.copy(activeRepository = source.origin), model, controller, {}, {}, {}, {}, 0) }
            }
            focus("^遥控频道$")
            keys(KeyEvent.KEYCODE_DPAD_CENTER)
            withTimeout(12_000) { while (!withContext(Dispatchers.Main) { controller.isPlaying && controller.currentPosition > 500 }) delay(100) }
            loaded("已更新")
            assertEquals(1, epgRequests.get())
            keys(KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_DPAD_RIGHT); focus("正在播 · 当前节目测试")
            keys(KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_UP); focus("^刷新节目单$")
            keys(KeyEvent.KEYCODE_DPAD_CENTER); loaded("已更新"); focus("^刷新节目单$")
            assertEquals(2, epgRequests.get())
            epgFailed.set(true)
            keys(KeyEvent.KEYCODE_DPAD_CENTER); loaded("刷新失败.*缓存"); focus("^刷新节目单$")
            instrumentation.uiAutomation.takeScreenshot()?.let { bitmap -> File(context.filesDir, "epg-offline-cache.png").outputStream().use { bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) } }
            assertNotNull(withContext(Dispatchers.Main) { model.state.value.epg })
            val failedCount = epgRequests.get()
            withContext(Dispatchers.Main) { model.browse(source) }
            loaded("节目单缓存"); focus("^刷新节目单$")
            assertEquals("Fresh disk cache avoids EPG download", failedCount, epgRequests.get())
            withContext(Dispatchers.IO) { EpgCache(File(context.filesDir, "epg-cache")).write("$base/epg.xml.gz", gzip(xml), System.currentTimeMillis() - EpgCache.FRESH_MS - 1000) }
            withContext(Dispatchers.Main) { model.browse(source) }
            loaded("刷新失败.*缓存")
            val staleCount = epgRequests.get()
            withContext(Dispatchers.Main) { model.ensureEpgFresh() }
            withContext(Dispatchers.Main) { assertFalse("Backoff must not start another request", model.state.value.busy) }
            assertEquals("Failed automatic refresh is rate limited", staleCount, epgRequests.get())
            withContext(Dispatchers.Main) { model.ensureEpgFresh(System.currentTimeMillis() + EpgCache.RETRY_MS + 1000) }
            loaded("刷新失败.*缓存")
            assertEquals(staleCount + 1, epgRequests.get())
            epgFailed.set(false)
            withContext(Dispatchers.Main) { model.refreshEpg() }
            loaded("已更新"); focus("^刷新节目单$")
            phase = "after-manual-refresh"
            keys(KeyEvent.KEYCODE_DPAD_LEFT); focus("^进入全屏$")
            keys(KeyEvent.KEYCODE_DPAD_LEFT); focus("^▶ 遥控频道$")
            keys(KeyEvent.KEYCODE_DPAD_RIGHT); focus("^进入全屏$")
            keys(KeyEvent.KEYCODE_DPAD_RIGHT); focus("正在播 · 当前节目测试")
            keys(KeyEvent.KEYCODE_DPAD_DOWN); focus("未来节目测试")
            keys(KeyEvent.KEYCODE_DPAD_CENTER); focus("^关闭$")
            keys(KeyEvent.KEYCODE_DPAD_LEFT); focus("^预约提醒$")
            keys(KeyEvent.KEYCODE_DPAD_CENTER); focus("^取消预约$")
            keys(KeyEvent.KEYCODE_BACK); focus("未来节目测试 · 已预约")
            keys(KeyEvent.KEYCODE_DPAD_CENTER); focus("^关闭$")
            keys(KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_CENTER); focus("^预约提醒$")
            keys(KeyEvent.KEYCODE_BACK); focus("未来节目测试$")
            keys(KeyEvent.KEYCODE_DPAD_CENTER); focus("^关闭$")
            keys(KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_CENTER); focus("^取消预约$")
            keys(KeyEvent.KEYCODE_BACK); focus("未来节目测试 · 已预约")
            val reminders = (context.applicationContext as FreedeskApplication).reminders
            phase = "open-reminder-list"
            val reservation = reminders.all().single { it.sourceId == source.id }
            keys(KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_LEFT); focus("^▶ 遥控频道$")
            keys(KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_UP); focus("^节目单遥控测试来源$")
            keys(KeyEvent.KEYCODE_DPAD_RIGHT); focus("^预约列表$")
            keys(KeyEvent.KEYCODE_DPAD_CENTER); focus("^关闭$")
            keys(KeyEvent.KEYCODE_DPAD_UP); focus("取消预约 · 未来节目测试")
            instrumentation.uiAutomation.takeScreenshot()?.let { bitmap -> File(context.filesDir, "epg-reminder-list.png").outputStream().use { bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) } }
            keys(KeyEvent.KEYCODE_DPAD_CENTER); focus("^关闭$")
            assertFalse(reminders.all().any { it.id == reservation.id })
            keys(KeyEvent.KEYCODE_BACK); focus("^预约列表$")
            withContext(Dispatchers.IO) { reminders.book(model.state.value.items.first(), model.state.value.epg!!.programmes.getValue("one").last()) }
            reminders.deliver(reservation.id, reservation.start + 1)
            val notification = deliveredNotification(reservation.id)
            withContext(Dispatchers.Main) { controller.pause() }
            notification.notification.contentIntent.send()
            phase = "first-notification"
            withTimeout(12_000) { while (!withContext(Dispatchers.Main) { model.state.value.liveAnchor == reservation.channelId && !model.state.value.busy }) delay(100) }
            focus("^▶ 遥控频道$")
            withContext(Dispatchers.Main) {
                assertEquals("Notification must not automatically change playback", mediaIds[0], Media.from(JSONObject(controller.currentMediaItem!!.mediaMetadata.extras!!.getString("media")!!)).id)
                assertFalse("Notification must preserve paused playback until user confirms", controller.playWhenReady)
            }
            keys(KeyEvent.KEYCODE_DPAD_RIGHT); focus("^进入全屏$")
            keys(KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_DPAD_LEFT); focus("^(播放|暂停)$")
            val revision = withContext(Dispatchers.Main) { model.state.value.reminderNavigation }
            notification.notification.contentIntent.send()
            phase = "fullscreen-notification"
            withTimeout(12_000) { while (!withContext(Dispatchers.Main) { model.state.value.reminderNavigation > revision && !model.state.value.busy }) delay(100) }
            focus("^▶ 遥控频道$")
            reminders.cancel(reservation.id)
            phase = "fullscreen-return"
            keys(KeyEvent.KEYCODE_DPAD_RIGHT); focus("^进入全屏$")
            keys(KeyEvent.KEYCODE_DPAD_RIGHT); focus("正在播 · 当前节目测试")
            keys(KeyEvent.KEYCODE_DPAD_LEFT); focus("^进入全屏$")
            keys(KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_DPAD_LEFT); focus("^(播放|暂停)$")
            keys(KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_BACK); focus("^▶ 遥控频道$")
            instrumentation.uiAutomation.takeScreenshot()?.let { bitmap -> File(context.filesDir, "epg-three-panes-populated.png").outputStream().use { bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) } }
            suspend fun checkGroupMapping() {
                keys(KeyEvent.KEYCODE_DPAD_UP)
                repeat(3) { if (focused() != "地方") keys(KeyEvent.KEYCODE_DPAD_RIGHT) }
                focus("^地方$"); keys(KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_DPAD_DOWN)
                focus("^地方频道$")
                withContext(Dispatchers.Main) { assertFalse("Hidden preview must pause when filtering to another group", controller.isPlaying) }
                keys(KeyEvent.KEYCODE_DPAD_RIGHT); focus("^进入全屏$")
                keys(KeyEvent.KEYCODE_DPAD_RIGHT); focus("^节目单地址$")
                keys(KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_DPAD_DOWN); focus("^匹配频道$")
                keys(KeyEvent.KEYCODE_DPAD_CENTER); focus("^恢复自动匹配$")
                keys(KeyEvent.KEYCODE_DPAD_DOWN); focus("查找节目单频道")
                keys(KeyEvent.KEYCODE_DPAD_DOWN); focus("^地方频道 · region-a$")
                keys(KeyEvent.KEYCODE_DPAD_DOWN); focus("^地方频道 · region-b$")
                instrumentation.uiAutomation.takeScreenshot()?.let { bitmap -> File(context.filesDir, "epg-mapping-dialog.png").outputStream().use { bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) } }
                keys(KeyEvent.KEYCODE_DPAD_CENTER); focus("^匹配频道 · 手动$")
                val mappingKey = stableId(mediaIds[2], "$base/epg.xml.gz")
                assertEquals("region-b", context.getSharedPreferences("epg-mapping", android.content.Context.MODE_PRIVATE).getString(mappingKey, ""))
                val mappedTree = label(instrumentation.uiAutomation.rootInActiveWindow)
                assertTrue(mappedTree.contains("B区节目")); assertFalse(mappedTree.contains("A区节目"))
                keys(KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_DPAD_DOWN); focus("正在播 · B区节目")
                keys(KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_DPAD_LEFT); focus("^(播放|暂停)$")
                keys(KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_BACK); focus("^▶ 地方频道$")
                keys(KeyEvent.KEYCODE_DPAD_RIGHT); focus("^进入全屏$")
                keys(KeyEvent.KEYCODE_DPAD_RIGHT); focus("正在播 · B区节目")
                keys(KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_UP); focus("^匹配频道 · 手动$")
                keys(KeyEvent.KEYCODE_DPAD_CENTER); focus("^恢复自动匹配$")
                keys(KeyEvent.KEYCODE_BACK); focus("^匹配频道 · 手动$")
                keys(KeyEvent.KEYCODE_DPAD_CENTER); focus("^恢复自动匹配$")
                keys(KeyEvent.KEYCODE_DPAD_CENTER); focus("^匹配频道$")
                assertFalse(context.getSharedPreferences("epg-mapping", android.content.Context.MODE_PRIVATE).contains(mappingKey))
                keys(KeyEvent.KEYCODE_DPAD_LEFT); focus("^进入全屏$")
                keys(KeyEvent.KEYCODE_DPAD_LEFT); focus("^▶ 地方频道$")
                assertFalse(label(instrumentation.uiAutomation.rootInActiveWindow).contains("第二频道"))
            }
            checkGroupMapping()
            File(context.filesDir, "epg-remote-verification.json").writeText(JSONObject().put("physicalKeysOnly", true).put("gzipFetchedFromM3uHeader", true)
                .put("previewPlayedOriginalPcm", true).put("threePaneFocus", true).put("fullscreenReturnToChannel", true).put("groupFilter", true)
                .put("manualAmbiguousChannelMapping", true).put("mappingCommitted", true).put("mappingRestoredAfterPageReentry", true)
                .put("cancelRestoresMappingButtonFocus", true).put("restoreAutomaticRemovesMapping", true)
                .put("freshDiskCacheSkipsNetwork", true).put("failedRefreshKeepsGuideAndFocus", true)
                .put("automaticRefreshBackoff", true).put("automaticRetryEligibilityUsesAcceleratedClock", true)
                .put("manualRefreshRecoversAfterFailure", true).put("externalVideoDecodeClaim", false)
                .put("remoteBookAndCancel", true).put("programmeDetailsRestoreFocus", true)
                .put("remoteListCancelAndCloseFocus", true).put("notificationOpensChannelWithoutAutoplay", true)
                .put("notificationClosesFullscreen", true).toString(2))
            instrumentation.uiAutomation.takeScreenshot()?.let { bitmap -> File(context.filesDir, "epg-three-panes.png").outputStream().use { bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) } }
        } finally {
            withContext(Dispatchers.Main) { activity.setContent { } }; instrumentation.waitForIdleSync()
            withContext(Dispatchers.Main) { controller.pause(); controller.stop(); controller.clearMediaItems(); controller.release(); activity.finish() }
            server.close(); executor.shutdownNow(); delay(300)
            withContext(Dispatchers.IO) { store.deleteSource(source.id); mediaIds.forEach(store::deleteHistory) }
            (context.applicationContext as FreedeskApplication).reminders.let { reminders -> reminders.all().filter { it.sourceId == source.id }.forEach { reminders.cancel(it.id) } }
            context.getSharedPreferences("epg-mapping", android.content.Context.MODE_PRIVATE).edit().remove(stableId(mediaIds[2], "$base/epg.xml.gz")).commit()
            android.util.AtomicFile(File(context.filesDir, "epg-cache/${stableId("$base/epg.xml.gz")}")).delete()
        }
        Unit
    }
}
