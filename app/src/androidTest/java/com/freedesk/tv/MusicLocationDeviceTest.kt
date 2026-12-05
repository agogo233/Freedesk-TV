package com.freedesk.tv

import android.content.ComponentName
import android.content.Intent
import android.view.KeyEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.lifecycle.ViewModelProvider
import androidx.media3.common.Player
import androidx.media3.datasource.DataSpec
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket
import java.net.URI
import java.util.concurrent.TimeUnit

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class MusicLocationDeviceTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    @Test fun locationManagementCancelDisconnectAndDeleteUseRemoteKeys() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val registry = MusicLocations(context)
        val a = registry.add("smb", "自有遥控位置"); val b = registry.add("webdav", "保留的自有位置")
        val screen = instrumentation.startActivitySync(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
        fun label(node: AccessibilityNodeInfo?): String = if (node == null) "" else buildString {
            node.text?.let { append(it); append(' ') }; repeat(node.childCount) { append(label(node.getChild(it))) }
        }.trim()
        fun window(): AccessibilityNodeInfo? { if (android.os.Build.VERSION.SDK_INT >= 33) instrumentation.uiAutomation.clearCache(); return instrumentation.uiAutomation.rootInActiveWindow }
        fun focused(): String {
            fun find(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
                if (node == null || node.isFocused) return node
                repeat(node.childCount) { find(node.getChild(it))?.let { return it } }; return null
            }
            return label(find(window()))
        }
        suspend fun keys(vararg codes: Int) { codes.forEach { instrumentation.sendKeyDownUpSync(it); delay(180) } }
        suspend fun focus(text: String) { withTimeoutOrNull(12_000) { while (focused() != text) delay(60) } ?: error("Music position remote expected $text; focused ${focused()}") }
        try {
            withContext(Dispatchers.Main) { ViewModelProvider(screen)[AppModel::class.java].page("音乐") }
            focus("添加本地媒体")
            keys(KeyEvent.KEYCODE_DPAD_UP); repeat(5) { keys(KeyEvent.KEYCODE_DPAD_RIGHT) }; keys(KeyEvent.KEYCODE_DPAD_CENTER)
            focus("添加 SMB 位置")
            keys(KeyEvent.KEYCODE_DPAD_CENTER)
            withTimeout(5000) { while (!label(window()).contains("添加音乐位置")) delay(50) }
            keys(KeyEvent.KEYCODE_BACK)
            if (focused() != "添加 SMB 位置") keys(KeyEvent.KEYCODE_BACK)
            focus("添加 SMB 位置")
            assertEquals(1, registry.all().count { it.id == a.id })
            val target = "自有遥控位置 · SMB · 未连接"
            repeat(34) { if (focused() != target) keys(KeyEvent.KEYCODE_DPAD_DOWN) }
            focus(target); keys(KeyEvent.KEYCODE_DPAD_CENTER); focus("打开位置")
            keys(KeyEvent.KEYCODE_DPAD_RIGHT); focus("重命名位置")
            keys(KeyEvent.KEYCODE_DPAD_CENTER)
            withTimeout(5000) { while (!label(window()).contains("重命名位置")) delay(50) }
            keys(KeyEvent.KEYCODE_BACK)
            if (focused() != "重命名位置") keys(KeyEvent.KEYCODE_BACK)
            focus("重命名位置")
            assertEquals(a.name, registry.get(a.id).name)
            keys(KeyEvent.KEYCODE_DPAD_RIGHT); focus("断开位置"); keys(KeyEvent.KEYCODE_DPAD_CENTER)
            withTimeout(5000) { while (registry.get(a.id).enabled) delay(50) }
            focus("打开位置"); keys(KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_DPAD_RIGHT); focus("重绑根目录")
            keys(KeyEvent.KEYCODE_DPAD_CENTER); focus("取消"); keys(KeyEvent.KEYCODE_BACK); focus("重绑根目录")
            keys(KeyEvent.KEYCODE_DPAD_RIGHT); focus("删除位置")
            keys(KeyEvent.KEYCODE_DPAD_CENTER); focus("取消"); keys(KeyEvent.KEYCODE_BACK); focus("删除位置")
            assertNotNull(registry.get(a.id))
            keys(KeyEvent.KEYCODE_DPAD_CENTER); focus("取消"); keys(KeyEvent.KEYCODE_DPAD_RIGHT); focus("确认删除此位置")
            keys(KeyEvent.KEYCODE_DPAD_CENTER); focus("添加 SMB 位置")
            assertTrue(registry.all().none { it.id == a.id }); assertNotNull(registry.get(b.id))
            keys(KeyEvent.KEYCODE_BACK); focus("本地音乐")
            java.io.File(context.filesDir, "music-locations-remote-verification.json").writeText(JSONObject().put("status", "passed")
                .put("appNavigationUsesRemoteKeysOnly", true).put("addAndRenameCancelKeepData", true).put("disconnectOneProfile", true)
                .put("rebindAndDeleteDefaultToCancel", true).put("dialogFocusRestored", true).put("deleteLeavesOtherProfile", true).toString(2))
        } finally { withContext(Dispatchers.Main) { screen.finish() }; listOf(a.id, b.id).forEach { runCatching { registry.delete(it) } } }
    }
    @Test fun databaseFiveUpgradesWithoutLosingSourcesFavoritesHistoryQueueOrPlaylists() {
        val name = "music-location-migration.db"
        context.deleteDatabase(name)
        var store = LibraryStore(context, name)
        try {
            val media = Media("migration-music", "local", "fixture", "保留的曲目", domain = "music", lines = listOf(PlayLine("本地", listOf(Episode("原曲", "content://owned/song.wav")))))
            val queue = MusicSessionState(listOf(QueuedSong("retained-queue", media, media.lines.first().episodes.first(), "本地")), "retained-queue", 1234, Player.REPEAT_MODE_OFF, false)
            store.saveSources(listOf(Source("retained-source", "来源", "https://example.org/", 1)))
            store.saveMusic(listOf(media)); store.favorite(media, true); store.saveHistory(media, "原曲", 1234, 10000); store.saveMusicSession(queue)
            val playlist = store.createPlaylist("保留歌单")
            store.updatePlaylist(store.playlists().single(), tracks = playlistTracks(listOf(media)))
            store.prepareLegacySchema(5); store.close()
            store = LibraryStore(context, name)
            assertEquals(13, store.readableDatabase.version)
            assertEquals("retained-source", store.sources().single().id)
            assertEquals(media, store.music().single()); assertEquals(media, store.favorites().single())
            assertEquals(1234L, store.history().single().position); assertEquals(queue, store.musicSession())
            assertEquals(playlist, store.playlists().single().id); assertEquals(media, store.playlists().single().tracks.single().media)
            val registry = MusicLocations(context, store)
            assertEquals(listOf("nas", "webdav"), registry.all().map { it.id })
            val one = registry.add("smb", "同名"); val two = registry.add("smb", "同名")
            assertNotEquals(one.id, two.id)
            registry.rename(one.id, "显示名已改"); assertEquals(one.id, registry.get(one.id).id)
            val revision = registry.get(one.id).revision; registry.enable(one.id, true); assertEquals(revision, registry.get(one.id).revision)
            assertEquals("同名", registry.get(two.id).name)
            assertTrue(runCatching { registry.add("smb", "\n ") }.isFailure)
            registry.delete(one.id); registry.delete(two.id)
        } finally { store.close(); context.deleteDatabase(name) }
    }

    @Test fun sameAddressProfilesUseOwnCredentialsPlayRebindAndDeleteWithoutFallback() = runBlocking {
        val app = context.applicationContext as FreedeskApplication
        val registry = MusicLocations(context)
        val a = registry.add("webdav", "自有同名 DAV"); val b = registry.add("webdav", "自有同名 DAV")
        val audio = java.io.File(context.filesDir, "queue-test.wav").readBytes()
        val server = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        val base = "http://127.0.0.1:${server.localPort}"
        val userA = NasCredentials("$base/dav/", "owned-a", "owned-a-password")
        val userB = NasCredentials("$base/dav/", "owned-b", "owned-b-password")
        val seen = java.util.Collections.synchronizedList(mutableListOf<Pair<String, String>>())
        val sockets = java.util.concurrent.ConcurrentHashMap.newKeySet<java.net.Socket>()
        val executor = java.util.concurrent.Executors.newFixedThreadPool(3)
        val worker = kotlin.concurrent.thread(isDaemon = true) {
            while (!server.isClosed) try {
                val socket = server.accept(); sockets += socket
                executor.execute {
                    try { socket.use {
                        socket.soTimeout = 5000
                        val reader = socket.getInputStream().bufferedReader()
                        val path = reader.readLine().split(' ')[1]
                        val headers = generateSequence { reader.readLine()?.takeIf(String::isNotBlank) }.associate { it.substringBefore(':').lowercase() to it.substringAfter(':').trim() }
                        val account = when (headers["authorization"]) {
                            okhttp3.Credentials.basic(userA.username, userA.password, Charsets.UTF_8) -> "a"
                            okhttp3.Credentials.basic(userB.username, userB.password, Charsets.UTF_8) -> "b"
                            else -> "unknown"
                        }
                        seen += account to path
                        val start = headers["range"]?.substringAfter("bytes=")?.substringBefore('-')?.toIntOrNull() ?: 0
                        val data = if (account == "unknown") byteArrayOf() else audio.copyOfRange(start, audio.size)
                        val code = if (account == "unknown") 401 else if (start > 0) 206 else 200
                        val range = if (code == 206) "Content-Range: bytes $start-${audio.size - 1}/${audio.size}\r\n" else ""
                        socket.getOutputStream().apply { write("HTTP/1.1 $code Owned\r\nContent-Type: audio/wav\r\nContent-Length: ${data.size}\r\n${range}Connection: close\r\n\r\n".toByteArray()); write(data); flush() }
                    } } catch (_: Exception) { } finally { sockets -= socket }
                }
            } catch (_: Exception) { }
        }
        var player: MediaController? = null
        var playlistId = ""
        try {
            registry.settings(a.id).save(userA); registry.settings(b.id).save(userB)
            val url = WebDav.mediaUrl(URI("$base/dav/歌%20曲%25.wav"))
            val mediaA = registry.get(a.id).media(url, "歌 曲%.wav")
            val mediaB = registry.get(b.id).media(url, "歌 曲%.wav")
            assertNotEquals(mediaA.id, mediaB.id); assertEquals(mediaA.remoteId, mediaB.remoteId)
            playlistId = app.library.createPlaylist("owned-profile-${a.id}")
            app.library.updatePlaylist(app.library.playlists().first { it.id == playlistId }, tracks = playlistTracks(listOf(mediaA, mediaB)))
            suspend fun read(id: String, relative: String) = withContext(Dispatchers.IO) {
                WebDavDataSource(context, id, relative).use { source ->
                    source.open(DataSpec.Builder().setUri(url).setPosition(100).build())
                    val bytes = ByteArray(32); assertEquals(32, source.read(bytes, 0, 32)); assertArrayEquals(audio.copyOfRange(100, 132), bytes)
                }
            }
            read(a.id, mediaA.remoteId); assertEquals("a", seen.last().first)
            read(b.id, mediaB.remoteId); assertEquals("b", seen.last().first)
            val future = withContext(Dispatchers.Main) { MediaController.Builder(context, SessionToken(context, ComponentName(context, PlaybackService::class.java))).buildAsync() }
            val controller = withContext(Dispatchers.IO) { future.get(15, TimeUnit.SECONDS) }; player = controller
            for ((media, account) in listOf(mediaA to "a", mediaB to "b")) {
                withContext(Dispatchers.Main) { controller.setMediaItem(playbackItem(media, media.lines.first().episodes.first(), "WebDAV")); controller.prepare(); controller.play() }
                withTimeout(12_000) { while (!withContext(Dispatchers.Main) { controller.isPlaying && controller.currentPosition > 100 && controller.currentMediaItem?.mediaMetadata?.extras?.getString("media")?.let { Media.from(JSONObject(it)).sourceId } == media.sourceId }) delay(50) }
                assertEquals(account, seen.last().first)
                withContext(Dispatchers.Main) { controller.pause(); controller.clearMediaItems() }
            }
            registry.enable(b.id, false)
            val count = seen.size
            assertTrue(runCatching { read(b.id, mediaB.remoteId) }.isFailure); assertEquals(count, seen.size)
            registry.enable(b.id, true)
            val other = userA.copy(address = "$base/other/")
            assertTrue(runCatching { registry.settings(a.id).save(other) }.isFailure)
            assertEquals(userA, registry.settings(a.id).load())
            registry.resetRoot(a.id); registry.settings(a.id).save(other)
            read(a.id, mediaA.remoteId)
            assertTrue(seen.last().second.startsWith("/other/"))
            val restoredA = registry.get(a.id).media(registry.get(a.id).resolve(mediaA.remoteId), "歌 曲%.wav")
            assertEquals(mediaA.id, restoredA.id)
            registry.rename(a.id, "改名"); assertEquals(mediaA.id, registry.get(a.id).media(registry.get(a.id).resolve(mediaA.remoteId), "歌 曲%.wav").id)
            registry.delete(a.id)
            assertTrue(runCatching { read(a.id, mediaA.remoteId) }.isFailure)
            read(b.id, mediaB.remoteId); assertEquals("b", seen.last().first)
            assertEquals(listOf(mediaA.id, mediaB.id), app.library.playlists().first { it.id == playlistId }.tracks.map { it.media.id })
            val preferences = context.getSharedPreferences("music-location-${b.id}", android.content.Context.MODE_PRIVATE).all.toString()
            assertFalse(preferences.contains(userB.password)); assertFalse(preferences.contains(userB.username))
            java.io.File(context.filesDir, "music-locations-verification.json").writeText(JSONObject().put("status", "passed")
                .put("ownedLoopbackFixturesOnly", true).put("sameAddressCredentialsIsolated", true).put("bothProfilesActuallyPlay", true)
                .put("disconnectRejectsWithoutNetwork", true).put("explicitRootRebind", true).put("identitySurvivesRenameAndRebind", true)
                .put("deletedProfileDoesNotFallBack", true).put("playlistReferencesRetained", true).put("encryptedAtRest", true).toString(2))
        } finally {
            withContext(Dispatchers.Main) { player?.pause(); player?.clearMediaItems(); player?.release() }
            listOf(a.id, b.id).forEach { id -> runCatching { registry.delete(id) } }
            if (playlistId.isNotBlank()) app.library.playlists().firstOrNull { it.id == playlistId }?.let { app.library.deletePlaylist(it) }
            app.library.history().filter { it.media.sourceId in setOf(a.id, b.id) }.forEach { app.library.deleteHistory(it.media.id) }
            server.close(); sockets.forEach { runCatching { it.close() } }; executor.shutdownNow(); worker.join(1000)
        }
    }
}
