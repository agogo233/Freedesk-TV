package com.freedesk.tv

import android.content.ComponentName
import android.content.Intent
import android.view.KeyEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.lifecycle.ViewModelProvider
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.TimeUnit

@RunWith(AndroidJUnit4::class)
class PlaylistDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private fun song(id: String, url: String = MusicDeviceTest().tone().toURI().toString()) = Media(id, "local", id, "歌单原创音$id", domain = "music",
        lines = listOf(PlayLine("本地", listOf(Episode("原创音", url)))))

    @Test fun upgradeAndEditsArePersistentAtomicAndIndependentOfQueue() {
        val name = "playlist-verification.db"
        context.deleteDatabase(name)
        var store = LibraryStore(context, name)
        try {
            val media = song("storage-a")
            store.saveMusic(listOf(media)); store.saveHistory(media, "原创音", 6000, 30000)
            val session = MusicSessionState(listOf(QueuedSong("saved-queue-id", media, media.lines.first().episodes.first(), "本地")), "saved-queue-id", 6000, 1, false)
            store.saveMusicSession(session)
            store.saveSources(listOf(Source("playlist-migration", "迁移样本", "https://example.org/list", 1)))
            store.prepareLegacySchema(4); store.close()
            store = LibraryStore(context, name)
            assertEquals(13, store.readableDatabase.version)
            assertEquals(media, store.music().single()); assertEquals(6000L, store.history().single().position)
            assertEquals(session, store.musicSession()); assertEquals("playlist-migration", store.sources().single().id)
            assertTrue(store.playlists().isEmpty())
            val id = store.createPlaylist("  Evening Mix  ")
            assertEquals("Evening Mix", store.playlists().single().name)
            assertTrue(runCatching { store.createPlaylist("evening mix") }.isFailure)
            assertTrue(runCatching { store.createPlaylist(" \n ") }.isFailure)
            val empty = store.playlists().single()
            val tracks = playlistTracks(listOf(media, media, song("storage-b")))
            assertEquals(3, tracks.map { it.id }.distinct().size)
            store.updatePlaylist(empty, tracks = tracks)
            assertTrue("Stale rename must not overwrite additions", runCatching { store.updatePlaylist(empty, name = "stale") }.isFailure)
            var latest = store.playlists().single()
            assertEquals(tracks, latest.tracks)
            store.updatePlaylist(latest, name = "Night", tracks = listOf(tracks[2], tracks[1]))
            store.close(); store = LibraryStore(context, name)
            latest = store.playlists().single()
            assertEquals(id, latest.id); assertEquals("Night", latest.name); assertEquals(listOf(tracks[2], tracks[1]), latest.tracks)
            assertTrue("Duplicate entry IDs rejected", runCatching { store.updatePlaylist(latest, tracks = listOf(tracks[1], tracks[1])) }.isFailure)
            assertTrue(runCatching { store.updatePlaylist(latest, tracks = listOf(tracks[1].copy(media = media.copy(domain = "vod")))) }.isFailure)
            assertEquals(session, store.musicSession())
            store.deletePlaylist(latest)
            assertTrue(store.playlists().isEmpty()); assertEquals(media, store.music().single()); assertEquals(session, store.musicSession())
            assertTrue(File(java.net.URI(media.lines.first().episodes.first().url)).exists())
            File(context.filesDir, "playlist-storage-verification.json").writeText(JSONObject().put("v4ToV5PreservesMusicQueueSourcesHistory", true)
                .put("duplicateSongsHaveIndependentEntryIds", true).put("staleSnapshotRejected", true).put("reopenPreservesNameAndOrder", true)
                .put("playlistDeletionKeepsLibraryFileAndQueue", true).put("invalidNamesAndEntryIdsRejected", true).toString(2))
        } finally { store.close(); context.deleteDatabase(name) }
    }

    @Test fun remoteCrudSelectionMoveCancelAndActualPlaylistPlayback() = runBlocking {
        val store = (context.applicationContext as FreedeskApplication).library
        val testName = "TV Mix " + java.util.UUID.randomUUID().toString().take(8)
        val future = withContext(Dispatchers.Main) { MediaController.Builder(context, SessionToken(context, ComponentName(context, PlaybackService::class.java))).buildAsync() }
        val player = withContext(Dispatchers.IO) { future.get(10, TimeUnit.SECONDS) }
        val activity = instrumentation.startActivitySync(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
        val audioFixture = MusicDeviceTest().tone()
        val audio = audioFixture.readBytes()
        val server = java.net.ServerSocket(0, 10, java.net.InetAddress.getByName("127.0.0.1"))
        val worker = kotlin.concurrent.thread(isDaemon = true) {
            while (!server.isClosed) try { server.accept().use { socket ->
                socket.soTimeout = 5000
                val input = socket.getInputStream().bufferedReader()
                while (!input.readLine().isNullOrEmpty()) { }
                socket.getOutputStream().apply { write("HTTP/1.1 200 OK\r\nContent-Type: audio/wav\r\nContent-Length: ${audio.size}\r\nConnection: close\r\n\r\n".toByteArray()); write(audio); flush() }
            } } catch (_: java.io.IOException) { }
        }
        val url = "http://127.0.0.1:${server.localPort}/original.wav"
        val songs = listOf(song("remote-a", url), song("remote-b", url))
        fun label(node: AccessibilityNodeInfo?): String = if (node == null) "" else buildString { node.text?.let { append(it); append(' ') }; repeat(node.childCount) { append(label(node.getChild(it))) } }.trim()
        fun root(): AccessibilityNodeInfo? { if (android.os.Build.VERSION.SDK_INT >= 33) instrumentation.uiAutomation.clearCache(); return instrumentation.uiAutomation.rootInActiveWindow }
        fun focused(): AccessibilityNodeInfo? {
            fun find(n: AccessibilityNodeInfo?): AccessibilityNodeInfo? { if (n == null || n.isFocused) return n; repeat(n.childCount) { find(n.getChild(it))?.let { return it } }; return null }
            return find(root())
        }
        suspend fun focus(pattern: String) { withTimeoutOrNull(12_000) { while (!Regex(pattern).matches(label(focused()))) delay(80) } ?: error("Expected $pattern; focused ${label(focused())}") }
        suspend fun waitFor(phase: String, condition: suspend () -> Boolean) { withTimeoutOrNull(12_000) { while (!condition()) delay(80) } ?: error("Timeout: $phase") }
        suspend fun keys(vararg codes: Int) { codes.forEach { instrumentation.sendKeyDownUpSync(it); delay(250) } }
        suspend fun enterName(value: String) {
            val field = requireNotNull(focused()); assertTrue(field.isEditable)
            assertTrue(field.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, android.os.Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, value)
            }))
            withContext(Dispatchers.Main) {
                (context.getSystemService(android.content.Context.INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager)
                    .hideSoftInputFromWindow(activity.window.decorView.windowToken, 0)
            }
            delay(300)
        }
        suspend fun playlist() = withContext(Dispatchers.IO) { store.playlists().single { it.name in listOf(testName, testName + " Renamed") } }
        suspend fun addSelection(count: Int, cancel: Boolean = false, fromQueue: Boolean = false) {
            focus("播放歌单"); keys(KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_DPAD_RIGHT); focus("更多")
            keys(KeyEvent.KEYCODE_DPAD_CENTER); focus("选择曲目加入")
            keys(KeyEvent.KEYCODE_DPAD_CENTER); focus("本地曲库")
            if (fromQueue) { keys(KeyEvent.KEYCODE_DPAD_RIGHT); focus("当前音乐队列"); keys(KeyEvent.KEYCODE_DPAD_CENTER) }
            keys(KeyEvent.KEYCODE_DPAD_DOWN); focus("加入选中曲目")
            keys(KeyEvent.KEYCODE_DPAD_DOWN); focus("☐ 1\\..*")
            keys(KeyEvent.KEYCODE_DPAD_CENTER)
            if (count == 2) { keys(KeyEvent.KEYCODE_DPAD_DOWN); focus("☐ 2\\..*"); keys(KeyEvent.KEYCODE_DPAD_CENTER) }
            if (cancel) keys(KeyEvent.KEYCODE_BACK) else {
                repeat(count) { keys(KeyEvent.KEYCODE_DPAD_UP) }; focus("加入选中曲目"); keys(KeyEvent.KEYCODE_DPAD_CENTER)
            }
            focus("播放歌单")
        }
        try {
            withContext(Dispatchers.Main) {
                player.pause(); player.setMediaItems(songs.map { playbackItem(it, it.lines.first().episodes.first(), "本地") }, 0, 0); player.prepare()
                val model = ViewModelProvider(activity)[AppModel::class.java]
                activity.setContent { FreedeskApp(AppState(page = "音乐", music = songs), model, player, {}, {}, {}, {}, 0) }
            }
            waitFor("native queue ready") { withContext(Dispatchers.Main) { player.playbackState == Player.STATE_READY } }
            withContext(Dispatchers.Main) { player.seekTo(6000) }
            focus("添加本地媒体"); keys(KeyEvent.KEYCODE_DPAD_UP); focus("本地音乐")
            repeat(4) { keys(KeyEvent.KEYCODE_DPAD_RIGHT) }; focus("我的歌单")
            keys(KeyEvent.KEYCODE_DPAD_CENTER); focus("新建歌单")
            keys(KeyEvent.KEYCODE_DPAD_CENTER)
            waitFor("name field focused") { focused()?.isEditable == true }
            enterName(testName)
            keys(KeyEvent.KEYCODE_DPAD_DOWN); focus("保存名称"); keys(KeyEvent.KEYCODE_DPAD_CENTER); focus("新建歌单")
            keys(KeyEvent.KEYCODE_DPAD_DOWN); focus("$testName · 0 首")
            keys(KeyEvent.KEYCODE_DPAD_CENTER); focus("播放歌单")
            addSelection(2, cancel = true); assertTrue(playlist().tracks.isEmpty())
            addSelection(2); addSelection(1, fromQueue = true)
            var snapshot = playlist()
            assertEquals(3, snapshot.tracks.size); assertEquals(3, snapshot.tracks.map { it.id }.distinct().size)
            withContext(Dispatchers.Main) { assertEquals(2, player.mediaItemCount); assertEquals(6000L, player.currentPosition); assertFalse(player.playWhenReady) }
            keys(KeyEvent.KEYCODE_DPAD_DOWN); focus("1\\..*"); keys(KeyEvent.KEYCODE_DPAD_CENTER); focus("从此曲播放")
            keys(KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_DPAD_CENTER); focus("移动位置 1/3")
            keys(KeyEvent.KEYCODE_DPAD_DOWN); focus("移动位置 2/3"); assertEquals(snapshot, playlist())
            keys(KeyEvent.KEYCODE_BACK); focus("1\\..*")
            keys(KeyEvent.KEYCODE_DPAD_CENTER); focus("从此曲播放"); keys(KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_DPAD_CENTER); focus("移动位置 1/3")
            keys(KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_DPAD_CENTER); focus("2\\..*")
            assertEquals(listOf(snapshot.tracks[1], snapshot.tracks[0], snapshot.tracks[2]), playlist().tracks)
            keys(KeyEvent.KEYCODE_DPAD_CENTER); focus("从此曲播放"); keys(KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_DPAD_CENTER); focus("取消")
            keys(KeyEvent.KEYCODE_BACK); focus("2\\..*"); assertEquals(3, playlist().tracks.size)
            keys(KeyEvent.KEYCODE_DPAD_CENTER); focus("从此曲播放"); keys(KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_DPAD_CENTER); focus("取消")
            keys(KeyEvent.KEYCODE_DPAD_UP); focus("确认删除"); keys(KeyEvent.KEYCODE_DPAD_CENTER); focus("播放歌单")
            assertEquals(listOf(snapshot.tracks[1], snapshot.tracks[2]), playlist().tracks)
            snapshot = playlist(); assertEquals(2, snapshot.tracks.size)
            assertTrue(audioFixture.exists())
            keys(KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_DPAD_RIGHT); focus("更多"); keys(KeyEvent.KEYCODE_DPAD_CENTER); focus("选择曲目加入")
            keys(KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_DPAD_CENTER)
            waitFor("rename field focused") { focused()?.isEditable == true }; enterName(testName + " Renamed")
            keys(KeyEvent.KEYCODE_DPAD_DOWN); focus("保存名称"); keys(KeyEvent.KEYCODE_DPAD_CENTER); focus("播放歌单")
            assertEquals(testName + " Renamed", playlist().name)
            instrumentation.uiAutomation.takeScreenshot()?.let { bitmap -> File(context.filesDir, "music-playlist.png").outputStream().use { bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) } }
            keys(KeyEvent.KEYCODE_DPAD_RIGHT); focus("加入队列"); keys(KeyEvent.KEYCODE_DPAD_CENTER)
            waitFor("playlist appended without autoplay") { withContext(Dispatchers.Main) { player.mediaItemCount == 4 && player.currentPosition == 6000L && !player.playWhenReady } }
            keys(KeyEvent.KEYCODE_DPAD_LEFT); focus("播放歌单"); keys(KeyEvent.KEYCODE_DPAD_CENTER)
            waitFor("real playlist playback") { withContext(Dispatchers.Main) { player.isPlaying && player.currentPosition > 500 && player.mediaItemCount == 2 } }
            keys(KeyEvent.KEYCODE_BACK)
            waitFor("back first hides player controls") { !label(root()).contains("退出播放") }
            keys(KeyEvent.KEYCODE_BACK); focus("播放歌单")
            keys(KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_DPAD_DOWN); focus("2\\..*")
            keys(KeyEvent.KEYCODE_DPAD_CENTER); focus("从此曲播放"); keys(KeyEvent.KEYCODE_DPAD_CENTER)
            waitFor("start from second playlist entry") { withContext(Dispatchers.Main) { player.isPlaying && player.currentMediaItemIndex == 1 && player.currentPosition > 500 && player.mediaItemCount == 2 } }
            withContext(Dispatchers.Main) { assertEquals(songs.first().id, JSONObject(player.currentMediaItem!!.mediaMetadata.extras!!.getString("media")!!).getString("id")) }
            keys(KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_BACK); focus("2\\..*")
            keys(KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_UP); focus("播放歌单")
            withContext(Dispatchers.Main) { player.pause() }
            keys(KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_DPAD_RIGHT); focus("更多"); keys(KeyEvent.KEYCODE_DPAD_CENTER); focus("选择曲目加入")
            keys(KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_DPAD_CENTER); focus("取消")
            // Reaching the toolbar crossed row 1, which is now the most recently focused song.
            keys(KeyEvent.KEYCODE_BACK); focus("1\\..*"); assertEquals(2, playlist().tracks.size)
            keys(KeyEvent.KEYCODE_DPAD_UP); focus("播放歌单")
            keys(KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_DPAD_RIGHT); focus("更多"); keys(KeyEvent.KEYCODE_DPAD_CENTER); focus("选择曲目加入")
            keys(KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_DPAD_CENTER); focus("取消")
            keys(KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_CENTER); focus("新建歌单")
            withContext(Dispatchers.Main) { assertEquals(2, player.mediaItemCount); assertFalse(player.playWhenReady) }
            assertTrue(audioFixture.exists())
            File(context.filesDir, "playlist-remote-verification.json").writeText(JSONObject().put("actualFreedeskAppMusicEntry", true)
                .put("createAndRenameViaNativeTextInput", true).put("visibleSelectionAndDuplicateEntries", true)
                .put("movePreviewAndBackCancel", true).put("moveCommitAndTargetRemoval", true).put("removalAndDeletionDefaultToCancel", true)
                .put("multiSelectionCancelDoesNotSave", true).put("multiSelectionAddsBothSongs", true).put("appendKeepsPositionAndPause", true)
                .put("currentMusicQueueCanBeSavedToPlaylist", true).put("removeUsesExactPlaylistEntryId", true).put("startFromSelectedEntryKeepsPlaylistOrder", true)
                .put("actualPlaylistPlayback", true).put("editingAndDeletionDoNotChangeQueueOrDeleteFiles", true)
                .put("navigationUsesRemoteKeys", true).put("namesUseAccessibilityTextInput", true).put("processDeathVerified", false).toString(2))
        } catch (e: Exception) {
            val native = withContext(Dispatchers.Main) { "count=${player.mediaItemCount}; position=${player.currentPosition}; playWhenReady=${player.playWhenReady}; error=${player.playerError}" }
            File(context.filesDir, "playlist-remote-failure.txt").writeText("${e.message}\nFocus ${label(focused())}\n$native\n${label(root())}")
            instrumentation.uiAutomation.takeScreenshot()?.let { bitmap -> File(context.filesDir, "playlist-remote-failure.png").outputStream().use { bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) } }
            throw e
        } finally {
            withContext(Dispatchers.Main) { player.pause(); player.stop(); player.clearMediaItems(); player.release(); activity.finish() }
            server.close(); worker.join(1000)
            withContext(Dispatchers.IO) { store.playlists().filter { it.name in listOf(testName, testName + " Renamed") }.forEach { store.deletePlaylist(it) }; songs.forEach { store.deleteHistory(it.id) } }
        }
    }
}
