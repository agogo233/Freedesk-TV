package com.freedesk.tv

import android.content.ComponentName
import android.content.Intent
import android.view.KeyEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.lifecycle.ViewModelProvider
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.TimeUnit

@RunWith(AndroidJUnit4::class)
class EpisodeRemoteTest {
    @Test fun pagingSortAndPlaybackReturnUseOnlyRemoteKeys() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val playbackPreferences = context.getSharedPreferences("playback", android.content.Context.MODE_PRIVATE)
        val originalAutoNext = playbackPreferences.getBoolean("autoNext", true)
        val activity = instrumentation.startActivitySync(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
        val future = withContext(Dispatchers.Main) { MediaController.Builder(context, SessionToken(context, ComponentName(context, PlaybackService::class.java))).buildAsync() }
        val controller = withContext(Dispatchers.IO) { future.get(10, TimeUnit.SECONDS) }
        // Deliberately unavailable content tests navigation and error return, not successful video decoding.
        val episodes = (1..103).map { Episode("第${it}集", "content://com.freedesk.tv.verification/episode/$it") }
        val media = Media("remote-episode-fixture", "test", "fixture", "剧集遥控测试", lines = listOf(PlayLine("主线", episodes), PlayLine("备用线", episodes)))
        fun label(node: AccessibilityNodeInfo?): String = if (node == null) "" else buildString {
            node.text?.let { append(it); append(' ') }
            repeat(node.childCount) { append(label(node.getChild(it))) }
        }.trim()
        fun focused(): String {
            if (android.os.Build.VERSION.SDK_INT >= 33) instrumentation.uiAutomation.clearCache()
            fun find(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
                if (node == null) return null
                if (node.isFocused && node.isVisibleToUser) return node
                repeat(node.childCount) { find(node.getChild(it))?.let { return it } }
                return null
            }
            val node = find(instrumentation.uiAutomation.rootInActiveWindow)
            return node?.contentDescription?.toString()?.takeIf { it.isNotBlank() } ?: label(node)
        }
        suspend fun focus(pattern: Regex): String = withTimeoutOrNull(15_000) {
            var current = focused()
            while (!pattern.containsMatchIn(current)) { delay(100); current = focused() }
            current
        } ?: run {
            File(context.filesDir, "episode-focus-failure.txt").writeText("Expected $pattern; actual ${focused()}\n" + label(instrumentation.uiAutomation.rootInActiveWindow))
            instrumentation.uiAutomation.takeScreenshot()?.let { bitmap -> File(context.filesDir, "episode-focus-failure.png").outputStream().use { bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) } }
            error("Expected focus $pattern; actual ${focused()}")
        }
        suspend fun keys(vararg codes: Int) { for (code in codes) { instrumentation.sendKeyDownUpSync(code); delay(300) } }
        suspend fun moveTo(target: String, direction: Int, limit: Int = 8) {
            repeat(limit) {
                if (focused() == target) return
                keys(direction)
            }
            focus(Regex("^${Regex.escape(target)}$"))
        }
        try {
            withContext(Dispatchers.Main) {
                val model = ViewModelProvider(activity)[AppModel::class.java]
                activity.setContent { FreedeskApp(AppState(page = "影视", detail = media), model, controller,
                    pickConfig = {}, pickMedia = {}, requestLan = {}, pickLyrics = {}, lyricsRevision = 0) }
            }
            focus(Regex("^播放$"))
            keys(KeyEvent.KEYCODE_DPAD_DOWN)
            focus(Regex("^主线$"))
            moveTo("备用线", KeyEvent.KEYCODE_DPAD_RIGHT)
            keys(KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_DPAD_DOWN)
            moveTo("剧集：正序", KeyEvent.KEYCODE_DPAD_LEFT)
            moveTo("下一段", KeyEvent.KEYCODE_DPAD_RIGHT)
            keys(KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_DPAD_DOWN)
            val beforeSort = focus(Regex("^第[0-9]+集$"))
            val number = beforeSort.removePrefix("第").removeSuffix("集").toInt()
            assertTrue("Second section must contain episodes 21 through 40", number in 21..40)
            keys(KeyEvent.KEYCODE_DPAD_UP)
            moveTo("剧集：正序", KeyEvent.KEYCODE_DPAD_LEFT)
            keys(KeyEvent.KEYCODE_DPAD_CENTER)
            focus(Regex("剧集：倒序"))
            keys(KeyEvent.KEYCODE_DPAD_DOWN)
            val selected = focus(Regex("^第[0-9]+集$"))
            keys(KeyEvent.KEYCODE_DPAD_CENTER)
            focus(Regex("^(播放|暂停)$"))
            moveTo("更多", KeyEvent.KEYCODE_DPAD_RIGHT)
            keys(KeyEvent.KEYCODE_DPAD_CENTER)
            focus(Regex("^倍速 [0-9.]+×$"))
            moveTo("选集", KeyEvent.KEYCODE_DPAD_DOWN)
            keys(KeyEvent.KEYCODE_DPAD_CENTER)
            focus(Regex("^${Regex.escape(selected)}$"))
            keys(KeyEvent.KEYCODE_DPAD_RIGHT)
            if (focused() == selected) keys(KeyEvent.KEYCODE_DPAD_LEFT)
            val neighbour = focus(Regex("^第[0-9]+集$"))
            assertNotEquals(selected, neighbour)
            keys(KeyEvent.KEYCODE_DPAD_CENTER)
            focus(Regex("^更多$"))
            val playerEpisode = withContext(Dispatchers.Main) { controller.currentMediaItem!!.mediaMetadata.extras!!.getString("episode") }
            assertNotEquals(selected, playerEpisode)
            assertEquals(neighbour, playerEpisode)
            keys(KeyEvent.KEYCODE_DPAD_CENTER)
            focus(Regex("^倍速 [0-9.]+×$"))
            moveTo("线路", KeyEvent.KEYCODE_DPAD_DOWN)
            keys(KeyEvent.KEYCODE_DPAD_CENTER)
            focus(Regex("^备用线$"))
            moveTo("主线", KeyEvent.KEYCODE_DPAD_UP)
            keys(KeyEvent.KEYCODE_DPAD_CENTER)
            focus(Regex("^更多$"))
            assertEquals("主线", withContext(Dispatchers.Main) { controller.currentMediaItem!!.mediaMetadata.extras!!.getString("line") })
            assertEquals(playerEpisode, withContext(Dispatchers.Main) { controller.currentMediaItem!!.mediaMetadata.extras!!.getString("episode") })
            keys(KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_BACK)
            assertEquals(selected, focus(Regex("^${Regex.escape(selected)}$")))
            val text = label(instrumentation.uiAutomation.rootInActiveWindow)
            assertTrue(text.contains("剧集：倒序"))
            val expectedPage = episodePageFor(episodes, true, episodeKey(episodes[number - 1])) + 1
            assertTrue(text.contains("$expectedPage / 6 段"))
            File(context.filesDir, "episode-remote-verification.json").writeText(org.json.JSONObject()
                .put("input", "D-pad, center and back only").put("episodes", 103)
                .put("secondSection", true).put("sortPreservesAnchorSection", true)
                .put("returnedEpisode", selected).put("descendingPreserved", true)
                .put("playerEpisodeSelection", playerEpisode).put("lineSwitchPreservesEpisode", true)
                .put("videoDecode", "not-tested; unavailable content fixture").toString(2))
        } finally {
            withContext(Dispatchers.Main) { controller.pause(); controller.stop(); controller.clearMediaItems(); controller.release() }
            delay(300)
            withContext(Dispatchers.IO) { (context.applicationContext as FreedeskApplication).library.deleteHistory(media.id) }
            playbackPreferences.edit().putBoolean("autoNext", originalAutoNext).commit()
        }
    }
}
