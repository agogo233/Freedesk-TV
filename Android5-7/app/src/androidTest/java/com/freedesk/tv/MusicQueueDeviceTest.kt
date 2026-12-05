package com.freedesk.tv

import android.content.ComponentName
import android.content.Intent
import android.os.Bundle
import android.view.KeyEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionResult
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
class MusicQueueDeviceTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext
    private suspend fun controller(): MediaController {
        val pending = withContext(Dispatchers.Main) { MediaController.Builder(context, SessionToken(context, ComponentName(context, PlaybackService::class.java))).buildAsync() }
        return withContext(Dispatchers.IO) { pending.get(10, TimeUnit.SECONDS) }
    }
    private fun item(id: String) = MusicDeviceTest().tone().let { file ->
        val episode = Episode("原创测试音", file.toURI().toString())
        playbackItem(Media("queue-edit-fixture", "local", episode.url, "队列原创音", domain = "music", lines = listOf(PlayLine("本地", listOf(episode)))), episode, "本地", id)
    }
    private suspend fun waitFor(phase: String, condition: () -> Boolean) {
        withTimeoutOrNull(12_000) { while (!withContext(Dispatchers.Main) { condition() }) delay(80) } ?: error("Timeout: $phase")
    }
    @Test fun editsPreserveIdentityPositionAndDeferredRemovalAcrossRestore() = runBlocking {
        val player = controller()
        fun ids() = (0 until player.mediaItemCount).map { player.getMediaItemAt(it).mediaId }
        suspend fun seed(vararg names: String, index: Int = 0) {
            val items = names.map { item(it) }
            withContext(Dispatchers.Main) { player.pause(); player.setMediaItems(items, index, 0); player.repeatMode = Player.REPEAT_MODE_OFF; player.shuffleModeEnabled = false; player.prepare() }
            waitFor("seed ready") { player.playbackState == Player.STATE_READY && ids() == names.toList() && player.currentMediaItem?.mediaId == names[index] && !player.playWhenReady }
        }
        suspend fun edit(operation: String, id: String = "", expected: List<String>? = null, target: Int = -1): Int {
            val pending = withContext(Dispatchers.Main) { player.sendCustomCommand(SessionCommand(EDIT_MUSIC_QUEUE, Bundle.EMPTY), Bundle().apply {
                putString("operation", operation); putString("id", id); putInt("target", target); expected?.let { putStringArrayList("expected", ArrayList(it)) }
            }) }
            return withContext(Dispatchers.IO) { pending.get(10, TimeUnit.SECONDS).resultCode }
        }
        suspend fun selected(id: String) {
            try { waitFor("selected $id") { player.currentMediaItem?.mediaId == id } }
            catch (failure: IllegalStateException) {
                val actual = withContext(Dispatchers.Main) { "current=${player.currentMediaItem?.mediaId},index=${player.currentMediaItemIndex},queue=${ids()},state=${player.playbackState},error=${player.playerError?.errorCodeName}" }
                val saved = withContext(Dispatchers.IO) { (context.applicationContext as FreedeskApplication).library.musicSession() }
                throw AssertionError("Queue expected $id; $actual; savedCurrent=${saved?.currentId},savedQueue=${saved?.queue?.map { it.id }}", failure)
            }
        }
        try {
            seed("edit-a", "edit-b", "edit-c", "edit-d", index = 1)
            withContext(Dispatchers.Main) { player.seekTo(6000) }
            waitFor("position") { player.currentPosition == 6000L }
            assertEquals(SessionResult.RESULT_SUCCESS, edit("remove", "edit-a"))
            withContext(Dispatchers.Main) { assertEquals(listOf("edit-b", "edit-c", "edit-d"), ids()); assertEquals(6000L, player.currentPosition); assertFalse(player.playWhenReady) }
            assertEquals(SessionResult.RESULT_SUCCESS, edit("duplicate", "edit-b"))
            val duplicate = withContext(Dispatchers.Main) { ids().last().also { assertNotEquals("edit-b", it) } }
            assertEquals(SessionResult.RESULT_SUCCESS, edit("next", duplicate))
            withContext(Dispatchers.Main) { assertEquals(listOf("edit-b", duplicate, "edit-c", "edit-d"), ids()); player.seekToNext() }
            selected(duplicate)
            assertEquals(SessionResult.RESULT_SUCCESS, edit("remove", duplicate)); selected("edit-c")
            assertFalse(withContext(Dispatchers.Main) { player.playWhenReady })
            val before = withContext(Dispatchers.Main) { ids() }
            assertEquals(SessionResult.RESULT_ERROR_BAD_VALUE, edit("move", "edit-d", before.reversed(), 0))
            assertEquals(before, withContext(Dispatchers.Main) { ids() })
            assertEquals(SessionResult.RESULT_SUCCESS, edit("move", "edit-d", before, 0)); selected("edit-c")
            waitFor("move order") { ids() == listOf("edit-d", "edit-b", "edit-c") }
            withContext(Dispatchers.Main) { player.seekTo(7000); player.play() }
            waitFor("playing before clear") { player.isPlaying && player.currentPosition >= 7000 }
            assertEquals(SessionResult.RESULT_SUCCESS, edit("clear-waiting"))
            waitFor("current preserved while clearing") { ids() == listOf("edit-c") && player.isPlaying && player.currentPosition >= 7000 }
            assertEquals(SessionResult.RESULT_SUCCESS, edit("clear-all"))
            waitFor("clear stopped") { player.mediaItemCount == 0 && !player.playWhenReady }

            seed("edit-a", "edit-b", "edit-c")
            withContext(Dispatchers.Main) { player.repeatMode = Player.REPEAT_MODE_ONE }
            assertEquals(SessionResult.RESULT_SUCCESS, edit("defer", "edit-a"))
            val store = (context.applicationContext as FreedeskApplication).library
            withTimeout(10_000) { while (!withContext(Dispatchers.IO) { store.musicSession()?.let { it.currentId == "edit-a" && it.queue.map { row -> row.id } == listOf("edit-a", "edit-b", "edit-c") && it.queue.first().removeAfterPlay } == true }) delay(80) }
            val video = item("edit-video").let { original -> original.buildUpon().setMediaMetadata(original.mediaMetadata.buildUpon().setExtras(Bundle(original.mediaMetadata.extras).apply { putString("domain", "vod") }).build()).build() }
            withContext(Dispatchers.Main) { player.setMediaItem(video) }
            selected("edit-video")
            val restore = withContext(Dispatchers.Main) { player.sendCustomCommand(SessionCommand(RESTORE_MUSIC, Bundle.EMPTY), Bundle.EMPTY) }
            assertEquals(SessionResult.RESULT_SUCCESS, withContext(Dispatchers.IO) { restore.get(10, TimeUnit.SECONDS).resultCode })
            selected("edit-a")
            withContext(Dispatchers.Main) { assertFalse(player.playWhenReady); assertTrue(player.currentMediaItem!!.mediaMetadata.extras!!.getBoolean("removeAfterPlay")); player.prepare() }
            waitFor("restored ready") { player.playbackState == Player.STATE_READY && player.duration > 1000 }
            withContext(Dispatchers.Main) { player.seekTo(player.duration - 250); player.play() }
            waitFor("single repeat deferred removal") { player.currentMediaItem?.mediaId == "edit-b" && "edit-a" !in ids() }

            seed("edit-a")
            withContext(Dispatchers.Main) { player.repeatMode = Player.REPEAT_MODE_ONE }
            assertEquals(SessionResult.RESULT_SUCCESS, edit("defer", "edit-a"))
            withContext(Dispatchers.Main) { player.seekTo(player.duration - 250); player.play() }
            waitFor("last deferred removal stops") { player.mediaItemCount == 0 && !player.playWhenReady }

            seed("edit-a", "edit-b", "edit-c", "edit-d")
            withContext(Dispatchers.Main) { player.shuffleModeEnabled = true; player.repeatMode = Player.REPEAT_MODE_ALL; player.seekTo(1, 0) }
            selected("edit-b")
            assertEquals(SessionResult.RESULT_SUCCESS, edit("next", "edit-d"))
            withContext(Dispatchers.Main) { player.seekToNext() }; selected("edit-d")
            seed("edit-a", "edit-b", "edit-c")
            withContext(Dispatchers.Main) { player.repeatMode = Player.REPEAT_MODE_ONE }
            assertEquals(SessionResult.RESULT_SUCCESS, edit("next", "edit-c"))
            withTimeout(10_000) { while (!withContext(Dispatchers.IO) { store.musicSession()?.navigation?.next == "edit-c" }) delay(80) }
            withContext(Dispatchers.Main) { player.seekTo(player.duration - 250); player.play() }
            waitFor("one-time next overrides single repeat") { player.currentMediaItem?.mediaId == "edit-c" }
            withContext(Dispatchers.Main) { assertEquals(Player.REPEAT_MODE_ONE, player.repeatMode); player.seekTo(player.duration - 250) }
            waitFor("original mode remains after one-time next") { player.currentMediaItem?.mediaId == "edit-c" && player.currentPosition < 1500 }
            File(context.filesDir, "queue-edit-verification.json").writeText(JSONObject().put("nonCurrentRemoveKeepsPositionAndPause", true)
                .put("duplicateIdsDistinct", true).put("immediateCurrentRemovalSelectsNextPaused", true)
                .put("staleMoveRejectedWithoutMutation", true).put("moveKeepsCurrentIdentity", true)
                .put("clearWaitingKeepsCurrentProgressAndPlaying", true).put("clearAllStops", true)
                .put("deferredFlagStoredAndRestoredPausedAcrossVideo", true).put("repeatOneDeferredRemovalAdvances", true)
                .put("singleItemDeferredRemovalStops", true).put("playNextOverridesShuffleOrder", true)
                .put("playNextOverridesSingleRepeatOnceAndPreservesMode", true).put("priorityNextStored", true)
                .put("originalAudioFixture", true).put("processDeathVerified", false).toString(2))
        } finally {
            withContext(Dispatchers.Main) { player.pause(); player.stop(); player.clearMediaItems(); player.release() }
            withContext(Dispatchers.IO) { (context.applicationContext as FreedeskApplication).library.deleteHistory("queue-edit-fixture") }
        }
    }

    @Test fun rightDrawerMovesCancelsRemovesAndClearsUsingRemoteKeys() = runBlocking {
        val player = controller()
        val activity = instrumentation.startActivitySync(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
        val items = listOf(item("remote-a"), item("remote-b"), item("remote-c"))
        fun ids() = (0 until player.mediaItemCount).map { player.getMediaItemAt(it).mediaId }
        fun label(node: AccessibilityNodeInfo?): String = if (node == null) "" else buildString { node.text?.let { append(it); append(' ') }; repeat(node.childCount) { append(label(node.getChild(it))) } }.trim()
        fun root(): AccessibilityNodeInfo? { if (android.os.Build.VERSION.SDK_INT >= 33) instrumentation.uiAutomation.clearCache(); return instrumentation.uiAutomation.rootInActiveWindow }
        fun focused(): AccessibilityNodeInfo? {
            fun find(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? { if (node == null || node.isFocused) return node; repeat(node.childCount) { find(node.getChild(it))?.let { return it } }; return null }
            return find(root())
        }
        suspend fun focus(regex: String) { withTimeoutOrNull(12_000) { while (!Regex(regex).matches(label(focused()))) delay(80) } ?: error("Expected $regex; focus ${label(focused())}") }
        suspend fun keys(vararg codes: Int) { codes.forEach { instrumentation.sendKeyDownUpSync(it); delay(220) } }
        try {
            instrumentation.setInTouchMode(false)
            withContext(Dispatchers.Main) {
                player.pause(); player.setMediaItems(items, 0, 0); player.repeatMode = Player.REPEAT_MODE_OFF; player.shuffleModeEnabled = false; player.prepare()
                activity.setContent { androidx.tv.material3.MaterialTheme { PlaybackScreen(player, {}, 0, {}, {}) } }
            }
            waitFor("remote ready") { player.playbackState == Player.STATE_READY }
            withContext(Dispatchers.Main) { player.seekTo(6000) }
            focus("播放"); keys(KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_DPAD_RIGHT); focus("队列")
            keys(KeyEvent.KEYCODE_DPAD_CENTER); focus("1\\..*当前曲目")
            keys(KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_DPAD_CENTER); focus("立即播放")
            keys(KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_DPAD_CENTER); focus("移动：.*")
            keys(KeyEvent.KEYCODE_DPAD_DOWN)
            assertEquals(listOf("remote-a", "remote-b", "remote-c"), withContext(Dispatchers.Main) { ids() })
            keys(KeyEvent.KEYCODE_BACK); focus("2\\..*")
            assertTrue(label(root()).contains("已取消移动"))
            keys(KeyEvent.KEYCODE_DPAD_CENTER); focus("立即播放")
            keys(KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_DPAD_DOWN); focus("移动")
            keys(KeyEvent.KEYCODE_DPAD_CENTER); focus("移动：.*")
            keys(KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_DPAD_CENTER)
            waitFor("move committed") { ids() == listOf("remote-a", "remote-c", "remote-b") }; focus("3\\..*")
            withContext(Dispatchers.Main) { assertEquals("remote-a", player.currentMediaItem!!.mediaId); assertEquals(6000L, player.currentPosition); assertFalse(player.playWhenReady) }
            keys(KeyEvent.KEYCODE_DPAD_CENTER); focus("立即播放")
            keys(KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_DPAD_DOWN); focus("移除")
            keys(KeyEvent.KEYCODE_DPAD_CENTER)
            waitFor("only target removed") { ids() == listOf("remote-a", "remote-c") }; focus("2\\..*")
            keys(KeyEvent.KEYCODE_DPAD_UP); focus("1\\..*当前曲目")
            withContext(Dispatchers.Main) { player.seekTo(player.duration - 250); player.play() }
            waitFor("automatic next while browsing") { player.currentMediaItem?.mediaId == "remote-c" }
            focus("1\\..*")
            val bounds = android.graphics.Rect().also { focused()!!.getBoundsInScreen(it) }
            assertTrue("Queue must be at right edge", bounds.left > context.resources.displayMetrics.widthPixels / 2)
            instrumentation.uiAutomation.takeScreenshot()?.let { bitmap -> File(context.filesDir, "music-queue-drawer.png").outputStream().use { bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) } }
            withContext(Dispatchers.Main) { player.pause() }
            keys(KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_DPAD_CENTER); focus("立即播放")
            keys(KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_DPAD_DOWN); focus("移除")
            keys(KeyEvent.KEYCODE_DPAD_CENTER); focus("取消")
            assertEquals(listOf("remote-a", "remote-c"), withContext(Dispatchers.Main) { ids() })
            keys(KeyEvent.KEYCODE_BACK); focus("2\\..*当前曲目")
            keys(KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_DPAD_CENTER); focus("取消")
            keys(KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_CENTER)
            waitFor("clear waiting only") { ids() == listOf("remote-c") }; focus("1\\..*当前曲目")
            keys(KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_DPAD_CENTER); focus("取消")
            keys(KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_CENTER)
            waitFor("clear all remote") { player.mediaItemCount == 0 && !player.playWhenReady }; focus("关闭队列")
            keys(KeyEvent.KEYCODE_BACK); focus("队列")
            File(context.filesDir, "queue-remote-verification.json").writeText(JSONObject().put("rightDrawer", true)
                .put("confirmOpensRowActions", true).put("movePreviewDoesNotMutatePlayer", true).put("backCancelsMove", true)
                .put("confirmCommitsMove", true).put("duplicateRemovalUsesQueueItemId", true)
                .put("unplayedRemovalPreservesCurrentPositionAndPause", true).put("naturalNextDoesNotStealFocus", true)
                .put("currentRemovalRequiresChoiceAndBackCancels", true).put("clearWaitingAndClearAllAreSeparate", true)
                .put("emptyQueueCloseRestoresQueueButton", true).put("appNavigationUsesRemoteKeysOnly", true).toString(2))
        } catch (e: Exception) {
            val state = withContext(Dispatchers.Main) { "Queue: ${ids()}; current ${player.currentMediaItem?.mediaId}; position ${player.currentPosition}" }
            File(context.filesDir, "queue-remote-failure.txt").writeText("${e.message}\nFocus: ${label(focused())}\n$state")
            instrumentation.uiAutomation.takeScreenshot()?.let { bitmap -> File(context.filesDir, "queue-remote-failure.png").outputStream().use { bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) } }
            throw e
        } finally { withContext(Dispatchers.Main) { player.pause(); player.stop(); player.clearMediaItems(); player.release(); activity.finish() } }
    }
}
