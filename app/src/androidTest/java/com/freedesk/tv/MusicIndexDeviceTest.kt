package com.freedesk.tv

import android.content.ComponentName
import android.content.Intent
import android.view.KeyEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.lifecycle.ViewModelProvider
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

class MusicIndexDeviceTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    @Test fun sixUpgradeSnapshotsScopeFailuresCancellationAndTenThousandPagination() {
        val name = "music-index-verification.db"
        context.deleteDatabase(name)
        var store = LibraryStore(context, name)
        var registry = MusicLocations(context, store)
        val location = registry.add("webdav", "自有索引存储")
        try {
            registry.settings(location.id).save(NasCredentials("https://example.org/owned/"))
            val original = registry.get(location.id)
            store.saveSources(listOf(Source("index-retained-source", "保留源", "https://example.org/", 1)))
            store.prepareLegacySchema(6); store.close()
            store = LibraryStore(context, name); registry = MusicLocations(context, store)
            assertEquals(13, store.readableDatabase.version); assertEquals(original, registry.get(location.id)); assertEquals("index-retained-source", store.sources().single().id)
            val index = MusicIndex(store)
            val indexedLocation = registry.get(location.id)
            fun begin(scope: String = "") = index.begin(registry.get(location.id), scope)
            fun item(path: String) = path to indexedLocation.media(indexedLocation.resolve(path), path.substringAfterLast('/'))
            var run = begin(); index.stage(run, listOf(item("scope%_/old.wav"), item("other/keep.wav"))); index.finish(run.copy(status = "complete"), true)
            assertEquals(2, index.count(location.id)); assertTrue(index.page(location.id).all { it.available })
            run = begin(); index.stage(run, listOf(item("cancelled/new.wav"))); index.finish(run.copy(status = "cancelled"), false)
            assertEquals(2, index.count(location.id))
            run = begin(); index.stage(run, listOf(item("scope%_/new.wav"))); index.finish(run.copy(status = "partial", failed = 1), true)
            assertEquals(3, index.count(location.id)); assertTrue(index.page(location.id).all { it.available })
            run = begin("scope%_"); index.finish(run.copy(status = "complete"), true)
            assertTrue(index.page(location.id).filter { it.path.startsWith("scope%_/") }.none { it.available })
            assertTrue(index.page(location.id).single { it.path == "other/keep.wav" }.available)
            run = begin(); index.stage(run, listOf(item("changed.wav"))); registry.enable(location.id, false); index.finish(run.copy(status = "complete"), true)
            assertEquals("changed", index.latest(location.id)!!.status); assertEquals(3, index.count(location.id))
            registry.enable(location.id, true)
            run = begin(); index.stage(run, listOf(item("cleared.wav"))); index.clear(location.id); index.finish(run.copy(status = "complete"), true)
            assertEquals(0, index.count(location.id)); assertTrue(runCatching { index.stage(run, listOf(item("stale.wav"))) }.isFailure)
            run = begin()
            for (batch in 0 until 100) index.stage(run, (0 until 100).map { item("曲目${(batch * 100 + it).toString().padStart(5, '0')}.wav") })
            index.finish(run.copy(status = "complete", processed = 10000), true)
            assertEquals(10000, index.count(location.id)); assertEquals(100, index.page(location.id).size); assertEquals(100, index.page(location.id, offset = 9900).size)
            assertEquals(1, index.page(location.id, query = "曲目00042").size)
            assertNotEquals(index.page(location.id).first().media.id, index.page(location.id, descending = true).first().media.id)
            run = begin(); val tagged = item("标签/真实曲目.flac").let { it.first to it.second.copy(title = "真实标题", artist = "真实歌手", album = "真实专辑", albumArtist = "专辑艺人", durationMs = 183456, discNumber = 2, trackNumber = 7, year = 2024, format = "FLAC") }
            index.stage(run, listOf(tagged)); index.finish(run.copy(status = "partial", failed = 1), true)
            assertEquals(listOf(IndexedGroup("", "", 0, 10000), IndexedGroup("真实歌手", "", 0, 1)), index.groups(location.id, "artist"))
            assertEquals(listOf(IndexedGroup("真实专辑", "专辑艺人", 2024, 1, location.id)), index.groups(location.id, "album"))
            assertEquals("真实标题", index.page(location.id, query = "真实歌手").single().media.title)
            assertEquals(183456, index.page(location.id, artist = "真实歌手").single().media.durationMs)
            run = begin(); index.finish(run.copy(status = "complete"), true)
            assertEquals(10001, index.count(location.id)); assertTrue(index.page(location.id, onlyAvailable = true).isEmpty())
            java.io.File(context.filesDir, "music-index-storage-verification.json").writeText(JSONObject().put("status", "passed").put("databaseSixToEight", true)
                .put("partialAndCancellationRetainOldRecords", true).put("completeEmptyScopeMarksOnlyCoveredFiles", true).put("changedAndClearedRunsCannotPublish", true)
                .put("tracks", 10000).put("pageSize", 100).put("searchAndSort", true).toString(2))
        } finally { runCatching { registry.delete(location.id) }; store.close(); context.deleteDatabase(name) }
    }

    @Test fun actualRecursiveDavIndexPartialEmptyCancelAndRemotePlaybackRestore() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.setInTouchMode(false)
        val app = context.applicationContext as FreedeskApplication
        val registry = MusicLocations(context)
        val location = registry.add("webdav", "自有后台索引")
        val indexer = app.musicIndexer
        val index = indexer.index
        val mode = AtomicReference("full")
        val hanging = AtomicBoolean(); val cancelledSocket = AtomicBoolean()
        val server = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        val root = "http://127.0.0.1:${server.localPort}/dav/"
        val audio = java.io.File(context.filesDir, "queue-test.wav").readBytes()
        val executor = java.util.concurrent.Executors.newFixedThreadPool(3)
        val sockets = java.util.concurrent.ConcurrentHashMap.newKeySet<java.net.Socket>()
        fun row(path: String, directory: Boolean = false) = "<d:response><d:href>$path</d:href><d:propstat><d:prop><d:resourcetype>${if (directory) "<d:collection/>" else ""}</d:resourcetype></d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response>"
        val accept = kotlin.concurrent.thread(isDaemon = true) {
            while (!server.isClosed) try {
                val socket = server.accept(); sockets += socket
                executor.execute {
                    try { socket.use {
                        socket.soTimeout = 60000
                        val input = socket.getInputStream()
                        fun line(): String { val value = StringBuilder(); while (true) { val n = input.read(); if (n < 0 || n == 10) return value.toString().trimEnd('\r'); value.append(n.toChar()) } }
                        val request = line().split(' '); val headers = linkedMapOf<String, String>()
                        while (true) { val text = line(); if (text.isBlank()) break; headers[text.substringBefore(':').lowercase()] = text.substringAfter(':').trim() }
                        repeat(headers["content-length"]?.toIntOrNull() ?: 0) { input.read() }
                        val path = request[1]
                        if (path == "/dav/hang/") { hanging.set(true); cancelledSocket.set(input.read() < 0); return@execute }
                        val failed = mode.get() == "partial" && path == "/dav/failed/"
                        val xml = "<d:multistatus xmlns:d=\"DAV:\">" + row(path, true) + when {
                            path == "/dav/" && mode.get() == "empty" -> ""
                            path == "/dav/" && mode.get() == "hang" -> row("/dav/hang/", true)
                            path == "/dav/" -> row("/dav/good/", true) + row("/dav/failed/", true)
                            path == "/dav/good/" -> row(if (mode.get() == "partial") "/dav/good/new.wav" else "/dav/good/a.wav")
                            path == "/dav/failed/" -> row("/dav/failed/b.wav")
                            else -> ""
                        } + "</d:multistatus>"
                        val start = headers["range"]?.substringAfter("bytes=")?.substringBefore('-')?.toIntOrNull() ?: 0
                        val code = if (failed) 403 else if (request[0] == "PROPFIND") 207 else if (start > 0) 206 else 200
                        val bytes = if (failed) byteArrayOf() else if (request[0] == "PROPFIND") xml.toByteArray() else audio.copyOfRange(start, audio.size)
                        val range = if (code == 206) "Content-Range: bytes $start-${audio.size - 1}/${audio.size}\r\n" else ""
                        socket.getOutputStream().apply { write("HTTP/1.1 $code Owned\r\nContent-Length: ${bytes.size}\r\nContent-Type: ${if (request[0] == "PROPFIND") "application/xml" else "audio/wav"}\r\n${range}Connection: close\r\n\r\n".toByteArray()); write(bytes); flush() }
                    } } catch (_: Exception) { } finally { sockets -= socket }
                }
            } catch (_: Exception) { }
        }
        var screen: MainActivity? = null; var controller: MediaController? = null
        var phase = "initial scans"
        fun mark(value: String) { phase = value; java.io.File(context.filesDir, "music-index-progress.json").writeText(JSONObject().put("phase", value).toString()) }
        suspend fun scan(): MusicScan {
            val previous = indexer.state.value?.id
            indexer.start(location.id)
            withTimeout(12000) { while (indexer.state.value?.id == previous || indexer.running(location.id)) delay(40) }
            return index.latest(location.id) ?: error("No scan result")
        }
        try {
            registry.settings(location.id).save(NasCredentials(root))
            assertEquals("complete", scan().status); assertEquals(2, index.count(location.id))
            mode.set("partial"); assertEquals("partial", scan().status); assertEquals(3, index.count(location.id)); assertTrue(index.page(location.id).all { it.available })
            mode.set("empty"); assertEquals("complete", scan().status); assertTrue(index.page(location.id).none { it.available })
            mode.set("full"); assertEquals("complete", scan().status)
            val activity = instrumentation.startActivitySync(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity; screen = activity
            val future = withContext(Dispatchers.Main) { MediaController.Builder(context, SessionToken(context, ComponentName(context, PlaybackService::class.java))).buildAsync() }
            val player = withContext(Dispatchers.IO) { future.get(15, TimeUnit.SECONDS) }; controller = player
            fun label(node: AccessibilityNodeInfo?): String = if (node == null) "" else buildString { node.text?.let { append(it); append(' ') }; repeat(node.childCount) { append(label(node.getChild(it))) } }.trim()
            fun focused(): String {
                if (android.os.Build.VERSION.SDK_INT >= 33) instrumentation.uiAutomation.clearCache()
                fun find(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? { if (node == null || node.isFocused) return node; repeat(node.childCount) { find(node.getChild(it))?.let { return it } }; return null }
                return label(find(instrumentation.uiAutomation.rootInActiveWindow))
            }
            suspend fun keys(vararg codes: Int) { codes.forEach { instrumentation.sendKeyDownUpSync(it); delay(160) } }
            suspend fun focus(text: String) { withTimeoutOrNull(12000) { while (!focused().startsWith(text)) delay(60) } ?: error("Index remote expected $text; focused ${focused()}") }
            withContext(Dispatchers.Main) { player.pause(); player.clearMediaItems(); ViewModelProvider(activity)[AppModel::class.java].page("音乐") }
            focus("添加本地媒体")
            mark("start suspended directory scan")
            mode.set("hang"); indexer.start(location.id)
            withTimeout(5000) { while (!hanging.get()) delay(40) }
            val configurationRevision = registry.get(location.id).revision
            mark("browse saved profile during scan")
            keys(KeyEvent.KEYCODE_DPAD_UP); repeat(5) { keys(KeyEvent.KEYCODE_DPAD_RIGHT) }; keys(KeyEvent.KEYCODE_DPAD_CENTER)
            focus("添加 SMB 位置")
            val profileLabel = "自有后台索引 · WebDAV · 已保存连接"
            repeat(34) { if (focused() != profileLabel) keys(KeyEvent.KEYCODE_DPAD_DOWN) }
            focus(profileLabel); keys(KeyEvent.KEYCODE_DPAD_CENTER); focus("打开位置")
            keys(KeyEvent.KEYCODE_DPAD_CENTER); focus("目录 · hang")
            assertEquals(configurationRevision, registry.get(location.id).revision)
            assertTrue(indexer.running(location.id))
            indexer.cancel(location.id)
            withTimeout(5000) { while (indexer.running(location.id) || !cancelledSocket.get()) delay(40) }
            assertEquals("cancelled", index.latest(location.id)!!.status)
            hanging.set(false); cancelledSocket.set(false)
            keys(KeyEvent.KEYCODE_BACK); focus("打开位置")
            keys(KeyEvent.KEYCODE_BACK); focus(profileLabel)
            keys(KeyEvent.KEYCODE_BACK); focus("本地音乐"); keys(KeyEvent.KEYCODE_DPAD_DOWN); focus("添加本地媒体")
            keys(KeyEvent.KEYCODE_DPAD_UP); repeat(6) { keys(KeyEvent.KEYCODE_DPAD_RIGHT) }; keys(KeyEvent.KEYCODE_DPAD_CENTER)
            mark("open indexed track")
            focus("全部位置 · 跨本地与网络曲库")
            repeat(34) { if (focused() != "索引位置 · 自有后台索引") keys(KeyEvent.KEYCODE_DPAD_DOWN) }
            focus("索引位置 · 自有后台索引"); keys(KeyEvent.KEYCODE_DPAD_CENTER); focus("返回索引位置")
            repeat(20) { if (!focused().startsWith("播放 · a")) keys(KeyEvent.KEYCODE_DPAD_DOWN) }
            focus("播放 · a"); keys(KeyEvent.KEYCODE_DPAD_CENTER)
            withTimeout(12000) { while (!withContext(Dispatchers.Main) { player.isPlaying && player.currentPosition > 100 }) delay(50) }
            keys(KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_BACK); focus("播放 · a")
            mark("cancel closes suspended directory socket")
            indexer.start(location.id)
            withTimeout(5000) { while (!hanging.get()) delay(40) }
            focus("播放 · a"); indexer.cancel(location.id)
            withTimeout(5000) { while (indexer.running(location.id) || !cancelledSocket.get()) delay(40) }
            assertEquals("cancelled", index.latest(location.id)!!.status); assertEquals(3, index.count(location.id)); focus("播放 · a")
            withContext(Dispatchers.Main) { assertTrue(player.isPlaying) }
            java.io.File(context.filesDir, "music-index-runtime-verification.json").writeText(JSONObject().put("status", "passed").put("ownedLoopbackFixtureOnly", true)
                .put("recursiveCompletePartialEmpty", true).put("cancelClosesSocketAndPreservesSnapshot", true).put("remoteIndexPlayReturnRestoresTrack", true)
                .put("scanDoesNotStealFocusOrStopMusic", true).put("browseSavedProfileDuringScanKeepsRevision", true).put("externalMetadataVerified", false).toString(2))
        } catch (failure: TimeoutCancellationException) {
            throw AssertionError("Music index timeout at $phase; scan=${indexer.state.value?.status}; hanging=${hanging.get()}; cancelledSocket=${cancelledSocket.get()}", failure)
        } finally {
            indexer.cancel(location.id)
            withContext(Dispatchers.Main) { controller?.pause(); controller?.clearMediaItems(); controller?.release(); screen?.finish() }
            withTimeoutOrNull(5000) { while (indexer.running(location.id)) delay(40) }
            index.clear(location.id); registry.delete(location.id)
            app.library.history().filter { it.media.sourceId == location.id }.forEach { app.library.deleteHistory(it.media.id) }
            server.close(); sockets.forEach { runCatching { it.close() } }; executor.shutdownNow(); accept.join(1000)
        }
    }
}
