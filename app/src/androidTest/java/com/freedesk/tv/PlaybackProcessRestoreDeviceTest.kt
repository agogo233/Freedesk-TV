@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
package com.freedesk.tv

import android.content.ComponentName
import android.content.Intent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.lifecycle.ViewModelProvider
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.TimeUnit

/** Run each seed/verify pair with an adb force-stop between them to exercise a real process restart. */
class PlaybackProcessRestoreDeviceTest {
    private val inst get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = inst.targetContext
    private val app get() = context.applicationContext as FreedeskApplication
    private fun nodes(): List<AccessibilityNodeInfo> {
        val result = mutableListOf<AccessibilityNodeInfo>()
        fun visit(node: AccessibilityNodeInfo?) { if (node == null) return; result += node; repeat(node.childCount) { visit(node.getChild(it)) } }
        visit(inst.uiAutomation.rootInActiveWindow)
        return result
    }
    private fun label(node: AccessibilityNodeInfo): String = node.text?.toString() ?: node.contentDescription?.toString()
        ?: buildString { repeat(node.childCount) { node.getChild(it)?.let { append(label(it)) } } }
    private suspend fun text(value: String) {
        val found = withTimeoutOrNull(15_000) { while (nodes().none { it.isVisibleToUser && label(it) == value }) delay(50); true } ?: false
        if (!found) error("Expected visible UI label '$value'; actual=${nodes().filter { it.isVisibleToUser }.map(::label).filter(String::isNotBlank).distinct().take(40)}")
    }
    private suspend fun ready(check: () -> Boolean) = withTimeout(15_000) { while (!withContext(Dispatchers.Main) { check() }) delay(50) }
    private suspend fun controller(): MediaController {
        val future = withContext(Dispatchers.Main) {
            MediaController.Builder(context, SessionToken(context, ComponentName(context, PlaybackService::class.java))).buildAsync()
        }
        return withContext(Dispatchers.IO) { future.get(10, TimeUnit.SECONDS) }
    }
    private fun backupPreferences(file: java.io.File) {
        val json = org.json.JSONObject()
        context.getSharedPreferences("playback-restore", 0).all.forEach { (key, value) -> json.put(key, value) }
        file.writeText(json.toString())
    }
    private fun restorePreferences(file: java.io.File) {
        val json = org.json.JSONObject(file.readText())
        val editor = context.getSharedPreferences("playback-restore", 0).edit().clear()
        json.keys().forEach { key -> when (val value = json.get(key)) {
            is String -> editor.putString(key, value)
            is Boolean -> editor.putBoolean(key, value)
            is Int -> editor.putInt(key, value)
            is Long -> editor.putLong(key, value)
            is Float -> editor.putFloat(key, value)
        } }
        check(editor.commit())
    }

    @Test fun seedVodForExternalProcessKill() = runBlocking { seed("vod") }
    @Test fun verifyVodAfterExternalProcessKill() = runBlocking { verify("vod") }
    @Test fun seedLiveForExternalProcessKill() = runBlocking { seed("live") }
    @Test fun verifyLiveAfterExternalProcessKill() = runBlocking { verify("live") }

    @Test fun libraryPlaybackIdentityKeepsResolvedAndLegacyItemsCompatible() {
        val episode = Episode("自有直播", "file:///owned-live.ts")
        val lines = List(1600) { index -> PlayLine("测试线路 $index", listOf(episode)) }
        val media = Media("owned-library-id", "owned-source", "owned-remote-id", "自有频道", domain = "live", lines = lines)
        val item = playbackItem(media, episode, lines.last().name, queueId = "owned-session-id")
        val expected = PlaybackIdentity(media.id, media.sourceId, media.domain)
        val extras = requireNotNull(item.mediaMetadata.extras)
        val payload = requireNotNull(extras.getString("media"))
        val resolved = item.buildUpon().setUri("file:///resolved-owned-live.ts").build()
        val legacy = android.os.Bundle(extras).apply { remove("libraryMediaId"); remove("librarySourceId"); remove("domain") }
        assertEquals(expected, playbackIdentity(resolved))
        assertEquals(expected, playbackIdentity(item.buildUpon().setMediaMetadata(item.mediaMetadata.buildUpon().setExtras(legacy).build()).build()))
        assertNull(playbackIdentity(null))

        fun oldRead(): PlaybackIdentity {
            val parsed = Media.from(org.json.JSONObject(payload))
            return PlaybackIdentity(parsed.id, parsed.sourceId, parsed.domain)
        }
        repeat(12) { assertEquals(expected, oldRead()); assertEquals(expected, playbackIdentity(resolved)) }
        val order = "ABBA".repeat(3)
        val samples = order.map { arm ->
            val start = android.os.Debug.threadCpuTimeNanos()
            repeat(20) { assertEquals(expected, if (arm == 'A') oldRead() else playbackIdentity(resolved)) }
            android.os.Debug.threadCpuTimeNanos() - start
        }
        assertTrue(samples.all { it > 0 })
        val runs = org.json.JSONArray()
        samples.forEachIndexed { index, time ->
            runs.put(org.json.JSONObject().put("arm", order[index].toString()).put("threadCpuNs", time))
        }
        context.filesDir.resolve("owned-playback-identity.json").writeText(org.json.JSONObject()
            .put("lineCount", lines.size).put("readsPerRun", 20).put("runs", runs)
            .put("resolvedIdentityMatches", true).put("legacyIdentityMatches", true).toString(2))
    }

    @Test fun fastVideoExitKeepsItsFinalHistoryWhileTheNextVideoStarts() = runBlocking<Unit> {
        val backup = context.filesDir.resolve("owned-exit-restore-backup.json")
        val file = withContext(Dispatchers.Default) { ownedVideoFixture(context, 30) }
        val episode = Episode("第1集", android.net.Uri.fromFile(file).toString())
        val id = "owned-fast-exit-${java.util.UUID.randomUUID()}"
        val episodeIndex = if (InstrumentationRegistry.getArguments().getString("longCheckpointFixture") == "true") 1599 else 0
        val episodes = List(episodeIndex) { Episode("占位剧集 ${it + 1}", "file:///owned-checkpoint-placeholder/$it") } + episode
        val first = Media(id, "local", id, "自有退出测试", lines = listOf(PlayLine("测试线路", episodes)))
        val second = first.copy(id = "$id-next", title = "自有紧接播放")
        val acquired = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val exited = java.util.concurrent.atomic.AtomicBoolean()
        var activity: MainActivity? = null
        var player: MediaController? = null
        var writer: Thread? = null
        var acknowledgedArm32Notice = false
        val allowArm32Notice = InstrumentationRegistry.getArguments().getString("acknowledgeOwnedArm32Warning") == "true"
        if (allowArm32Notice) {
            check(context.packageName == "com.freedesk.tv.performance748" && !android.os.Process.is64Bit())
        }
        suspend fun persisted(check: () -> Boolean) = withTimeout(12_000) {
            withContext(Dispatchers.IO) { while (!check()) delay(40) }
        }
        backupPreferences(backup)
        try {
            inst.sendStatus(2, android.os.Bundle().apply { putInt("playbackCheckpointPid", android.os.Process.myPid()) })
            inst.setInTouchMode(false)
            val screen = inst.startActivitySync(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
            activity = screen
            val control = controller()
            player = control
            assertEquals(0, withContext(Dispatchers.Main) { control.mediaItemCount })
            suspend fun select(media: Media, position: Long) {
                withContext(Dispatchers.Main) { control.setMediaItem(playbackItem(media, episode, "测试线路"), position); control.prepare() }
                ready { control.currentPosition == position && control.playbackState == androidx.media3.common.Player.STATE_READY }
            }
            suspend fun openAndExit() {
                exited.set(false)
                val display = withContext(Dispatchers.IO) { DisplaySettingsStore.read(context) }
                withContext(Dispatchers.Main) {
                    screen.setContent { TvDisplayTheme(display) { PlaybackScreen(control, {}, 0, { exited.set(true) }, {}) } }
                }
                if (allowArm32Notice && !acknowledgedArm32Notice) {
                    withTimeout(10_000) {
                        while (true) {
                            val visible = nodes().filter { it.isVisibleToUser }
                            val warning = visible.find { it.packageName?.toString() == "android" &&
                                label(it) == "此应用与最新版 Android 不兼容。请检查是否有更新，或与应用开发者联系。" }
                            if (warning != null) {
                                val confirm = visible.single { it.packageName == warning.packageName && it.isClickable && label(it) == "确定" }
                                assertTrue(confirm.performAction(AccessibilityNodeInfo.ACTION_CLICK))
                                acknowledgedArm32Notice = true
                                break
                            }
                            if (visible.any { label(it) == "播放画面，轻点显示或隐藏控件" }) break
                            delay(50)
                        }
                    }
                }
                text("播放画面，轻点显示或隐藏控件")
                repeat(3) {
                    if (!exited.get()) { inst.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK); delay(220) }
                }
                ready { exited.get() && control.mediaItemCount == 0 }
            }
            select(first, 3000)
            persisted { app.library.history(first.id)?.position == 3000L && PlaybackRestoreStore.snapshot(context)?.let {
                it.mediaId == first.id && it.position == 3000L && it.episodeIndex == episodeIndex && it.episode(first) == episode
            } == true }
            writer = kotlin.concurrent.thread(isDaemon = true, name = "owned-blocked-video-writer") {
                val database = app.library.writableDatabase
                database.beginTransaction()
                try {
                    acquired.countDown()
                    check(release.await(40, TimeUnit.SECONDS))
                    database.setTransactionSuccessful()
                } finally { database.endTransaction() }
            }
            assertTrue(acquired.await(5, TimeUnit.SECONDS))
            withContext(Dispatchers.Main) { control.seekTo(9000) }
            ready { control.currentPosition == 9000L }
            delay(350)
            withContext(Dispatchers.Main) { control.seekTo(19000) }
            ready { control.currentPosition == 19000L && control.playbackState == androidx.media3.common.Player.STATE_READY }
            openAndExit()
            assertEquals("UI must finish while the history writer is blocked", 3000L, app.library.history(first.id)?.position)
            select(second, 22000)
            release.countDown()
            persisted { PlaybackRestoreStore.snapshot(context)?.let {
                it.mediaId == second.id && it.position == 22000L && it.episodeIndex == episodeIndex && it.episode(second) == episode
            } == true && app.library.history(second.id)?.position == 22000L }
            assertEquals("The stopped video's final position survives a blocked write and a new video", 19000L, app.library.history(first.id)?.position)
            openAndExit()
            persisted { PlaybackRestoreStore.snapshot(context) == null && PlaybackRestoreStore.lastDomain(context) == "none" }
            assertEquals(22000L, app.library.history(second.id)?.position)
            context.filesDir.resolve("owned-fast-video-exit.json").writeText(org.json.JSONObject()
                .put("exitCompletedWithBlockedDatabase", true).put("firstFinalPosition", 19000).put("episodeIndex", episodeIndex)
                .put("androidCompatibilityNoticeAcknowledged", acknowledgedArm32Notice)
                .put("newVideoSnapshotSurvived", true).put("secondFinalPosition", 22000)
                .put("stoppedVideoSnapshotCleared", true).toString(2))
        } finally {
            release.countDown()
            writer?.join(5_000)
            withContext(Dispatchers.Main) {
                player?.run { pause(); stop(); clearMediaItems(); this.release() }
                activity?.finish()
            }
            delay(250)
            app.library.deleteHistory(first.id)
            app.library.deleteHistory(second.id)
            restorePreferences(backup)
            backup.delete()
            file.delete()
        }
    }

    @Test fun pausedVideoSkipsUnchangedCheckpointsAndRetriesFailedWrite() = runBlocking<Unit> {
        val file = withContext(Dispatchers.Default) { ownedVideoFixture(context, 30) }
        val backup = context.filesDir.resolve("owned-paused-checkpoint-backup.json")
        val id = "owned-paused-${java.util.UUID.randomUUID()}"
        val episode = Episode("第1集", android.net.Uri.fromFile(file).toString())
        val media = Media(id, "local", id, "自有进度写入测试", lines = listOf(PlayLine("测试线路", listOf(episode))))
        val library = app.library
        var player: MediaController? = null
        fun persisted(position: Long): Boolean = PlaybackRestoreStore.snapshot(context)?.let {
            it.mediaId == id && it.position == position
        } == true && library.history(id)?.position == position
        suspend fun waitForSave(position: Long) = withTimeout(12_000) {
            withContext(Dispatchers.IO) { while (!persisted(position)) delay(40) }
        }
        backupPreferences(backup)
        try {
            val control = controller()
            player = control
            withContext(Dispatchers.Main) {
                assertEquals(0, control.mediaItemCount)
                control.setMediaItem(playbackItem(media, episode, "测试线路"), 3000)
                control.prepare()
                control.play()
            }
            ready { control.isPlaying && control.currentPosition > 3500 }
            val pausedAt = 7000L
            withContext(Dispatchers.Main) { control.pause(); control.seekTo(pausedAt) }
            ready { !control.playWhenReady && !control.isPlaying && control.currentPosition == pausedAt &&
                control.playbackState == androidx.media3.common.Player.STATE_READY }
            waitForSave(pausedAt)
            delay(600)
            val revision = library.personalDataChanges.value.history
            val savedAt = requireNotNull(PlaybackRestoreStore.snapshot(context)).savedAt
            delay(16_000)
            val repeatWrites = library.personalDataChanges.value.history - revision
            val repeatedSnapshot = requireNotNull(PlaybackRestoreStore.snapshot(context)).savedAt != savedAt
            assertEquals(pausedAt, withContext(Dispatchers.Main) { control.currentPosition })
            withContext(Dispatchers.IO) {
                library.writableDatabase.execSQL("CREATE TRIGGER owned_paused_failure BEFORE INSERT ON history " +
                    "WHEN NEW.id = '$id' BEGIN SELECT RAISE(ABORT, 'owned checkpoint failure'); END")
            }
            withContext(Dispatchers.Main) { control.seekTo(19000) }
            ready { control.currentPosition == 19000L && !control.isPlaying }
            delay(5500)
            assertTrue("Keep the last good checkpoint while writing fails", withContext(Dispatchers.IO) { persisted(pausedAt) })
            withContext(Dispatchers.IO) { library.writableDatabase.execSQL("DROP TRIGGER owned_paused_failure") }
            waitForSave(19000)
            context.filesDir.resolve("owned-paused-checkpoint.json").writeText(org.json.JSONObject()
                .put("observationMs", 16000).put("unchangedHistoryWrites", repeatWrites)
                .put("unchangedSnapshotRewritten", repeatedSnapshot)
                .put("lastGoodCheckpointSurvivedFailure", true).put("samePausedPositionRetried", true).toString(2))
            assertEquals("Unchanged paused checkpoint wrote history", 0L, repeatWrites)
            assertFalse("Unchanged paused checkpoint rewrote restore preferences", repeatedSnapshot)
        } finally {
            withContext(NonCancellable + Dispatchers.Main) {
                player?.run { pause(); stop(); clearMediaItems(); this.release() }
            }
            delay(250)
            withContext(NonCancellable + Dispatchers.IO) {
                library.writableDatabase.execSQL("DROP TRIGGER IF EXISTS owned_paused_failure")
                library.deleteHistory(id)
                restorePreferences(backup)
                backup.delete()
                file.delete()
            }
        }
    }

    @Test fun playbackStopCannotEraseNewerRouteOrMusicDomain() {
        val backup = context.filesDir.resolve("owned-exit-order-backup.json")
        backupPreferences(backup)
        try {
            val store = PlaybackRestoreStore
            val start = store.captureTime()
            val episode = Episode("第一集", "file:///owned.mp4")
            val media = Media("owned-order", "local", "owned-order", "回放顺序", lines = listOf(PlayLine("测试线路", listOf(episode))))
            val old = requireNotNull(PlaybackRestoreSnapshot.from(media, episode, "测试线路", 4000, savedAt = start))
            val current = old.copy(position = 8000, savedAt = start + 3)
            val oldRoute = PlaybackReturnRoute("我的", "", "", "", 1, "", true)
            val currentRoute = oldRoute.copy(page = "影视")
            assertTrue(store.saveSnapshot(context, old))
            store.saveRoute(context, oldRoute, start + 1)
            assertTrue(store.saveSnapshot(context, current))
            store.saveRoute(context, currentRoute, start + 4)
            assertTrue(store.clearSession(context, start + 2))
            assertFalse(store.saveSnapshot(context, old))
            store.saveRoute(context, oldRoute, start + 1)
            assertEquals(current, store.snapshot(context))
            assertEquals(currentRoute, store.route(context))
            assertTrue(store.saveLastDomain(context, "music", start + 6))
            assertTrue(store.clearSession(context, start + 5))
            assertNull(store.snapshot(context))
            assertNull(store.route(context))
            assertEquals("music", store.lastDomain(context))
        } finally {
            restorePreferences(backup)
            backup.delete()
        }
    }

    @Test fun liveChannelListOpensVisibleFullscreen() = runBlocking<Unit> {
        val backup = context.filesDir.resolve("process-restore-backup.json")
        check(!backup.exists()) { "Unresolved restore backup" }
        val scope = context.getSharedPreferences("repository-scope", 0)
        val origin = requireNotNull(scope.getString("origin", null)?.takeIf {
            it in scope.getStringSet("enabled_origins", null).orEmpty() && app.library.sources().any { row -> row.origin == it }
        })
        val sourceId = "owned-live-entry-${java.util.UUID.randomUUID()}"
        val server = liveFixture(video = true)
        val source = Source(sourceId, "本地选台验证", "${server.url}/channels.m3u", -1, origin = origin)
        var activity: MainActivity? = null
        var player: MediaController? = null
        var mediaId: String? = null
        backupPreferences(backup)
        try {
            player = controller()
            delay(1500)
            withContext(Dispatchers.Main) {
                if (player!!.mediaItemCount > 0) {
                    check(player!!.mediaItemCount == 1 && !player!!.playWhenReady && !player!!.isPlaying &&
                        player!!.playbackState == androidx.media3.common.Player.STATE_IDLE &&
                        player!!.currentMediaItem?.mediaMetadata?.extras?.getBoolean("processRestored") == true) {
                        "Do not replace active user playback"
                    }
                    player!!.clearMediaItems()
                }
            }
            check(context.getSharedPreferences("playback-restore", 0).edit().clear().commit())
            app.library.saveSources(listOf(source))
            activity = inst.startActivitySync(Intent(context, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)) as MainActivity
            val model = withContext(Dispatchers.Main) { ViewModelProvider(activity!!)[AppModel::class.java] }
            ready { model.state.value.contentSources.any { it.id == sourceId } }
            val started = android.os.SystemClock.elapsedRealtime()
            // Exercise the production catalogue fetch/parser and UI; never mount a test player.
            withContext(Dispatchers.Main) { model.page("直播"); model.browse(source) }
            ready { !model.state.value.busy && model.state.value.selectedSource == sourceId && model.state.value.items.size == 1 }
            mediaId = withContext(Dispatchers.Main) { model.state.value.items.single().id }
            assertTrue(server.requests.any { it.path == "/channels.m3u" })
            assertFalse("Listing must not start the stream", server.requests.any { it.path == "/live.m3u8" })
            text("本地动态图案频道")
            val channel = nodes().first { it.isVisibleToUser && it.isClickable && label(it) == "本地动态图案频道" }
            val selectedAt = android.os.SystemClock.elapsedRealtime()
            assertTrue(channel.performAction(AccessibilityNodeInfo.ACTION_CLICK))
            ready { player!!.isPlaying && player!!.isCurrentMediaItemLive }
            text("进入全屏")
            assertTrue(nodes().first { it.isVisibleToUser && it.isClickable && label(it) == "进入全屏" }
                .performAction(AccessibilityNodeInfo.ACTION_CLICK))
            text("播放画面，轻点显示或隐藏控件")
            val observedAt = verifyOwnedLiveVideoMotion(activity!!)
            assertEquals(mediaId, withContext(Dispatchers.Main) {
                player!!.currentMediaItem!!.mediaMetadata.extras!!.getString("media")!!.let { org.json.JSONObject(it).getString("id") }
            })
            delay(1500)
            assertTrue(withContext(Dispatchers.Main) { player!!.isPlaying })
            val exitProof = org.json.JSONObject()
            val backgroundProof = org.json.JSONObject()
            if (InstrumentationRegistry.getArguments().getString("verifyLiveBackground") == "true") {
                inst.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_HOME)
                ready { !activity!!.lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED) && !player!!.playWhenReady }
                val before = server.requests.size
                delay(5000)
                val afterFive = server.requests.size
                delay(5000)
                val afterTen = server.requests.size
                val stopped = withContext(Dispatchers.Main) { player!!.playbackState == androidx.media3.common.Player.STATE_IDLE }
                if (InstrumentationRegistry.getArguments().getString("requireLiveBackgroundStopped") == "true") {
                    assertTrue("Background live playback must stop loading", stopped)
                    assertEquals("No live requests after background settling", afterFive, afterTen)
                }
                withContext(Dispatchers.Main) {
                    context.startActivity(Intent(context, MainActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or Intent.FLAG_ACTIVITY_SINGLE_TOP))
                }
                ready { activity!!.lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED) }
                text("播放画面，轻点显示或隐藏控件")
                assertFalse("Returning to foreground must not autoplay", withContext(Dispatchers.Main) { player!!.playWhenReady })
                // Tap the actual video canvas to reveal controls, then use its play action.
                if (nodes().none { it.isVisibleToUser && it.isClickable && label(it) == "播放" }) {
                    val canvas = nodes().first { it.isVisibleToUser && label(it) == "播放画面，轻点显示或隐藏控件" }
                    val bounds = android.graphics.Rect().also(canvas::getBoundsInScreen)
                    val down = android.os.SystemClock.uptimeMillis()
                    for (action in listOf(android.view.MotionEvent.ACTION_DOWN, android.view.MotionEvent.ACTION_UP)) {
                        val event = android.view.MotionEvent.obtain(down, android.os.SystemClock.uptimeMillis(), action,
                            bounds.exactCenterX(), bounds.exactCenterY(), 0).apply { this.source = android.view.InputDevice.SOURCE_TOUCHSCREEN }
                        try { assertTrue(inst.uiAutomation.injectInputEvent(event, true)) } finally { event.recycle() }
                    }
                }
                text("播放")
                assertTrue(nodes().first { it.isVisibleToUser && it.isClickable && label(it) == "播放" }
                    .performAction(AccessibilityNodeInfo.ACTION_CLICK))
                ready { player!!.isPlaying && player!!.isCurrentMediaItemLive }
                verifyOwnedLiveVideoMotion(activity!!)
                backgroundProof.put("actualHomeKey", true).put("activityStopped", true).put("playerIdle", stopped)
                    .put("requestsFirstFiveSeconds", afterFive - before).put("requestsNextFiveSeconds", afterTen - afterFive)
                    .put("noForegroundAutoplay", true).put("explicitResumeVideoMotion", true)
            }
            if (InstrumentationRegistry.getArguments().getString("verifyLivePageExit") == "true") {
                val sourceLoads = AppModel::class.java.getDeclaredField("libraryGeneration").apply { isAccessible = true }
                val beforeExitLoads = withContext(Dispatchers.Main) { sourceLoads.getLong(model) }
                // Back may first hide controls; stop as soon as the normal live preview returns.
                repeat(3) {
                    if (nodes().none { it.isVisibleToUser && label(it) == "进入全屏" }) {
                        inst.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
                        delay(350)
                    }
                }
                text("进入全屏")
                ready { player!!.isPlaying }
                val afterExitLoads = withContext(Dispatchers.Main) { sourceLoads.getLong(model) }
                exitProof.put("sourceReloadsOnFullscreenExit", afterExitLoads - beforeExitLoads)
                if (InstrumentationRegistry.getArguments().getString("requireScopedPlaybackRefresh") == "true") {
                    assertEquals("Video fullscreen exit must not reload all sources", beforeExitLoads, afterExitLoads)
                }
                verifyOwnedLiveVideoMotion(activity!!)
                text("首页")
                assertTrue(nodes().first { it.isVisibleToUser && it.isClickable && label(it) == "首页" }
                    .performAction(AccessibilityNodeInfo.ACTION_CLICK))
                ready { model.state.value.page == "首页" && !player!!.playWhenReady && !player!!.isPlaying }
                fun countPlayerViews(view: android.view.View): Int =
                    (if (view is androidx.media3.ui.PlayerView) 1 else 0) +
                        if (view is android.view.ViewGroup) (0 until view.childCount).sumOf { countPlayerViews(view.getChildAt(it)) } else 0
                ready { countPlayerViews(activity!!.window.decorView) == 0 }
                val requestsAtExit = server.requests.size
                delay(5000)
                val requestsAfterFive = server.requests.size
                delay(5000)
                val requestsAfterTen = server.requests.size
                assertFalse(withContext(Dispatchers.Main) { player!!.isPlaying })
                if (InstrumentationRegistry.getArguments().getString("requireLiveExitStopped") == "true") {
                    assertEquals("Leaving live must stop loading", androidx.media3.common.Player.STATE_IDLE,
                        withContext(Dispatchers.Main) { player!!.playbackState })
                    assertEquals("No continuing HLS refresh after leaving live", requestsAfterFive, requestsAfterTen)
                    withContext(Dispatchers.Main) { model.page("直播"); model.browse(source) }
                    withTimeout(15_000) {
                        while (nodes().none { it.isVisibleToUser && it.isClickable && label(it).removePrefix("▶ ") == "本地动态图案频道" }) delay(50)
                    }
                    assertTrue(nodes().first { it.isVisibleToUser && it.isClickable && label(it).removePrefix("▶ ") == "本地动态图案频道" }
                        .performAction(AccessibilityNodeInfo.ACTION_CLICK))
                    ready { player!!.isPlaying && player!!.isCurrentMediaItemLive }
                    verifyOwnedLiveVideoMotion(activity!!)
                    exitProof.put("explicitChannelReplayVerified", true)
                }
                exitProof.put("previewResumedAfterBack", true).put("homeClicked", true)
                    .put("pausedOnHome", true).put("attachedPlayerViewsOnHome", 0)
                    .put("requestsFirstFiveSeconds", requestsAfterFive - requestsAtExit)
                    .put("requestsNextFiveSeconds", requestsAfterTen - requestsAfterFive)
                    .put("scope", "View detachment and pause only; service decoder and memory release not proven")
            }
            context.filesDir.resolve("owned-live-entry-752.json").writeText(org.json.JSONObject()
                .put("status", "passed").put("productionActivity", true).put("catalogueFetchedAndParsed", true)
                .put("channelClicked", true).put("fullscreenClicked", true).put("visibleVideoMotion", true)
                .put("browseToObservedFullscreenMs", observedAt - started)
                .put("channelClickToObservedFullscreenMs", observedAt - selectedAt)
                .put("exitObservation", exitProof)
                .put("backgroundObservation", backgroundProof)
                .put("scope", "Local M3U catalogue via AppModel; real channel and fullscreen buttons; includes test polling")
                .toString(2))
        } finally {
            withContext(NonCancellable + Dispatchers.Main) {
                val owned = player?.currentMediaItem?.mediaMetadata?.extras?.getString("media")?.let {
                    org.json.JSONObject(it).optString("sourceId") == sourceId || org.json.JSONObject(it).optString("id") == mediaId
                } == true
                if (owned) { player?.pause(); player?.stop(); player?.clearMediaItems() }
                activity?.finish(); player?.release()
            }
            mediaId?.let { app.library.deleteHistory(it) }
            app.library.deleteSource(sourceId)
            restorePreferences(backup); backup.delete(); server.close()
        }
    }

    @Test fun inspectExistingPlaybackWithoutClearingIt() = runBlocking<Unit> {
        val player = controller()
        try {
            // Allow the service's asynchronous restoration to settle; never clear or play it.
            delay(1500)
            val proof = withContext(Dispatchers.Main) {
                val extras = player.currentMediaItem?.mediaMetadata?.extras
                org.json.JSONObject().put("status", "observed")
                    .put("itemCount", player.mediaItemCount)
                    .put("playWhenReady", player.playWhenReady)
                    .put("isPlaying", player.isPlaying)
                    .put("playbackState", player.playbackState)
                    .put("processRestored", extras?.getBoolean("processRestored") == true)
                    .put("domain", extras?.getString("domain")?.takeIf { it in setOf("vod", "live", "music") } ?: "unknown")
                    .put("contentsExported", false)
            }
            context.filesDir.resolve("existing-playback-observation-752.json").writeText(proof.toString(2))
        } finally { withContext(Dispatchers.Main) { player.release() } }
    }

    /** Samples only the formal player's video surface while the owned fixture is selected. */
    private suspend fun verifyOwnedLiveVideoMotion(activity: MainActivity): Long {
        fun findPlayer(view: android.view.View): androidx.media3.ui.PlayerView? {
            if (view is androidx.media3.ui.PlayerView && view.isAttachedToWindow) return view
            if (view is android.view.ViewGroup) repeat(view.childCount) {
                findPlayer(view.getChildAt(it))?.let { found -> return found }
            }
            return null
        }
        suspend fun pixels(): IntArray? {
            val result = CompletableDeferred<IntArray?>()
            withContext(Dispatchers.Main) {
                val image = android.graphics.Bitmap.createBitmap(64, 36, android.graphics.Bitmap.Config.ARGB_8888)
                fun finish(success: Boolean) {
                    try {
                        result.complete(if (success) IntArray(64 * 36).also { image.getPixels(it, 0, 64, 0, 0, 64, 36) } else null)
                    } finally { image.recycle() }
                }
                when (val surface = findPlayer(activity.window.decorView)?.videoSurfaceView) {
                    is android.view.SurfaceView -> try {
                        android.view.PixelCopy.request(surface, image,
                            { finish(it == android.view.PixelCopy.SUCCESS) }, android.os.Handler(android.os.Looper.getMainLooper()))
                    } catch (_: IllegalArgumentException) { finish(false) }
                    is android.view.TextureView -> finish(surface.getBitmap(image) != null)
                    else -> finish(false)
                }
            }
            return withTimeout(5000) { result.await() }
        }
        fun hasPattern(pixels: IntArray) = pixels.count {
            val r = android.graphics.Color.red(it); val g = android.graphics.Color.green(it); val b = android.graphics.Color.blue(it)
            maxOf(r, g, b) > 70 && maxOf(r, g, b) - minOf(r, g, b) > 50
        } > 50
        return withTimeout(15_000) {
            var observedAt = 0L
            while (observedAt == 0L) {
                val first = pixels()
                val firstSampleAt = android.os.SystemClock.elapsedRealtime()
                delay(350)
                val second = pixels()
                if (first != null && second != null && hasPattern(first) && hasPattern(second) &&
                    first.indices.count { first[it] != second[it] } > 12) observedAt = firstSampleAt
            }
            observedAt
        }
    }

    private suspend fun liveFixture(port: Int = 0, video: Boolean = false): OwnedMediaHttpServer {
        val payload = withContext(Dispatchers.Default) {
            if (video) inst.context.assets.open("owned-live-video-752.ts").use { it.readBytes() }.also { bytes ->
                val hash = java.security.MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
                check(hash == "3ab6e77de0053f7768b128c3145b4c0e94764bf9f554c11ab80107c45898d85a")
            } else LiveWindowDeviceTest().originalAac()
        }
        val extension = if (video) "ts" else "aac"
        val started = android.os.SystemClock.elapsedRealtime()
        return OwnedMediaHttpServer(port = port) { request ->
            when {
                request.path == "/channels.m3u" -> OwnedMediaHttpServer.Reply(
                    "#EXTM3U\n#EXTINF:-1 group-title=\"本地验证\",本地动态图案频道\n/live.m3u8\n".toByteArray(),
                    headers = mapOf("Content-Type" to "audio/x-mpegurl"))
                request.path == "/live.m3u8" -> {
                    val first = (android.os.SystemClock.elapsedRealtime() - started) / 1000
                    val playlist = "#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:1\n#EXT-X-MEDIA-SEQUENCE:$first\n#EXT-X-DISCONTINUITY-SEQUENCE:$first\n" +
                        (first until first + 20).joinToString("") { "#EXT-X-DISCONTINUITY\n#EXTINF:1.0,\n/segment$it.$extension\n" }
                    OwnedMediaHttpServer.Reply(playlist.toByteArray(), headers = mapOf("Content-Type" to "application/vnd.apple.mpegurl"))
                }
                request.path.matches(Regex("/segment[0-9]+\\.$extension")) -> OwnedMediaHttpServer.Reply(payload,
                    headers = mapOf("Content-Type" to if (video) "video/mp2t" else "audio/aac"))
                else -> OwnedMediaHttpServer.Reply(byteArrayOf(), code = 404)
            }
        }
    }

    private suspend fun seed(domain: String) {
        val playbackSeconds = InstrumentationRegistry.getArguments().getString("restorePlaybackSeconds")?.toInt() ?: 0
        require(playbackSeconds in 0..600)
        val liveVideo = domain == "live" && InstrumentationRegistry.getArguments().getString("restoreLiveVideo") == "true"
        require(!liveVideo || playbackSeconds > 0)
        val initialVideo = InstrumentationRegistry.getArguments().getString("verifyInitialLiveVideo") == "true"
        require(!initialVideo || liveVideo)
        val id = "process-restore-$domain-${java.util.UUID.randomUUID()}"
        val mediaSourceId = if (domain == "live") id else "local"
        val testSource = if (domain == "live") {
            val scopePreferences = context.getSharedPreferences("repository-scope", 0)
            val enabled = scopePreferences.getStringSet("enabled_origins", null).orEmpty()
            val knownOrigins = app.library.sources().map { it.origin }.toSet()
            val origin = requireNotNull(scopePreferences.getString("origin", null)?.takeIf { it in enabled && it in knownOrigins }) {
                "Live restoration requires an existing active enabled repository; do not change the user's selection"
            }
            Source(id, "进程恢复验证直播", "", -1, origin = origin)
        } else null
        val backup = context.filesDir.resolve("process-restore-backup.json")
        var activity: MainActivity? = null
        var player: MediaController? = null
        var keepForRestart = false
        var liveServer: OwnedMediaHttpServer? = null
        check(!backup.exists()) { "An earlier restore test still has an unresolved backup" }
        backupPreferences(backup)
        try {
            testSource?.let { app.library.saveSources(listOf(it)) }
            if (playbackSeconds > 0 && domain == "live") {
                liveServer = liveFixture(video = liveVideo)
            }
            val episode = Episode("第1集", if (liveServer != null) "${liveServer.url}/live.m3u8" else if (playbackSeconds > 0)
                android.net.Uri.fromFile(ownedVideoFixture(context, 30)).toString()
                else "http://127.0.0.1:18999/restore-$domain.m3u8")
            val media = Media(id, mediaSourceId, id, "进程恢复验证视频", domain = domain,
                lines = listOf(PlayLine("测试线路", listOf(episode))))
            val monitor = inst.addMonitor(MainActivity::class.java.name, null, false)
            try {
                activity = inst.startActivitySync(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)) as MainActivity
                withContext(Dispatchers.IO) { monitor.waitForActivityWithTimeout(2000) }
                player = controller()
                withContext(Dispatchers.Main) {
                    if (player!!.mediaItemCount != 0 &&
                        InstrumentationRegistry.getArguments().getString("isolatePausedRestoredSession") == "true") {
                        val extras = player!!.currentMediaItem?.mediaMetadata?.extras
                        check(player!!.mediaItemCount == 1 && !player!!.playWhenReady && !player!!.isPlaying &&
                            player!!.playbackState == androidx.media3.common.Player.STATE_IDLE &&
                            extras?.getBoolean("processRestored") == true && extras.getString("domain") in setOf("vod", "live")) {
                            "Only an unprepared paused restored video session may be isolated"
                        }
                        // Its original history stays in the library; restorePreferences reinstates
                        // the backed-up selection after verification (or a preparation failure).
                        player!!.clearMediaItems()
                    }
                }
                assertEquals("Do not overwrite an existing player session", 0, withContext(Dispatchers.Main) { player!!.mediaItemCount })
                val startPosition = if (domain == "live") 0L else 12_345L
                withContext(Dispatchers.Main) { player!!.setMediaItem(playbackItem(media, episode, "测试线路"), startPosition) }
                ready { player!!.currentMediaItem?.mediaMetadata?.extras?.getString("media")?.let { org.json.JSONObject(it).optString("id") == id } == true }
                val sourceDigest = testSource?.configDigest.orEmpty()
                var playedMs = 0L
                var samples = 0
                var moving = 0
                var initialVisibleFrameMs = -1L
                val snapshot = if (playbackSeconds > 0) {
                    if (initialVideo) {
                        val display = withContext(Dispatchers.IO) { DisplaySettingsStore.read(context) }
                        val visiblePlayer = checkNotNull(player)
                        withContext(Dispatchers.Main) { activity!!.setContent {
                            TvDisplayTheme(display) { PlaybackScreen(visiblePlayer, {}, 0, {}, {}) }
                        } }
                        text("播放画面，轻点显示或隐藏控件")
                        assertTrue("Initial player must not fetch before prepare", liveServer!!.requests.isEmpty())
                    }
                    var prepareAt = 0L
                    withContext(Dispatchers.Main) {
                        player!!.repeatMode = if (domain == "live") androidx.media3.common.Player.REPEAT_MODE_OFF else androidx.media3.common.Player.REPEAT_MODE_ONE
                        prepareAt = android.os.SystemClock.elapsedRealtime()
                        player!!.prepare(); player!!.play()
                    }
                    ready { player!!.isPlaying }
                    if (domain == "live") ready { player!!.isCurrentMediaItemLive }
                    if (initialVideo) initialVisibleFrameMs = verifyOwnedLiveVideoMotion(activity!!) - prepareAt
                    val started = android.os.SystemClock.elapsedRealtime()
                    var previous = withContext(Dispatchers.Main) { player!!.currentPosition }
                    while (android.os.SystemClock.elapsedRealtime() - started < playbackSeconds * 1000L) {
                        delay(500)
                        val state = withContext(Dispatchers.Main) { player!!.isPlaying to player!!.currentPosition }
                        samples++
                        if (state.first && state.second != previous) moving++
                        previous = state.second
                    }
                    playedMs = android.os.SystemClock.elapsedRealtime() - started
                    assertTrue("Local video must advance during the observation", moving * 10 >= samples * 9)
                    withContext(Dispatchers.Main) { player!!.pause(); if (domain != "live") player!!.seekTo(startPosition) }
                    withTimeout(10_000) {
                        while (withContext(Dispatchers.IO) {
                            val saved = PlaybackRestoreStore.snapshot(context)
                            saved?.mediaId != id || (domain != "live" && kotlin.math.abs(saved.position - startPosition) >= 500) || app.library.history(id) == null
                        }) delay(50)
                    }
                    checkNotNull(PlaybackRestoreStore.snapshot(context))
                } else checkNotNull(PlaybackRestoreSnapshot.from(media, episode, "测试线路", startPosition, sourceDigest))
                withContext(Dispatchers.IO) {
                    if (playbackSeconds == 0) {
                        app.library.saveHistory(media, episode.name, startPosition, 60_000, "测试线路")
                        check(PlaybackRestoreStore.saveSnapshot(context, snapshot))
                    }
                    PlaybackRestoreStore.saveRoute(context, PlaybackReturnRoute(if (domain == "live") "直播" else "我的",
                        testSource?.id.orEmpty(), sourceDigest, "", 1, "", true))
                }
                assertFalse("The compact snapshot must not contain a stream URL", snapshot.json().contains("http"))
                context.filesDir.resolve("process-restore-$domain.json").writeText(
                    org.json.JSONObject().put("mediaId", id).put("domain", domain).put("position", snapshot.position)
                        .put("actualPlaybackMs", playedMs).put("samples", samples).put("movingSamples", moving)
                        .put("initialVisibleFrameObservedMs", initialVisibleFrameMs)
                        .put("initialVideoScope", if (initialVideo) "Formal PlaybackScreen mounted in MainActivity; prepare-to-observed-video, excludes channel selection and source resolution" else "not-measured")
                        .put("slidingHlsAudioOnly", liveServer != null && !liveVideo)
                        .put("slidingHlsVideo", liveServer != null && liveVideo)
                        .put("ownedLivePort", liveServer?.url?.let { java.net.URI(it).port } ?: 0)
                        .put("playlistRequests", liveServer?.requests?.count { it.path == "/live.m3u8" } ?: 0)
                        .put("snapshotWrittenByPlaybackService", playbackSeconds > 0).toString())
                keepForRestart = true
            } finally { inst.removeMonitor(monitor) }
        } finally {
            liveServer?.close()
            withContext(Dispatchers.Main) {
                if (!keepForRestart && player?.currentMediaItem?.mediaId?.startsWith("restored-") != true &&
                    runCatching { player?.currentMediaItem?.mediaMetadata?.extras?.getString("media")?.let { org.json.JSONObject(it).optString("id") == id } }.getOrDefault(false) == true) {
                    player?.pause(); player?.stop(); player?.clearMediaItems()
                }
                if (initialVideo) activity?.setContent {}
                player?.release()
                if (!keepForRestart) activity?.finish()
            }
            if (!keepForRestart) {
                app.library.deleteHistory(id)
                testSource?.let { app.library.deleteSource(it.id) }
                if (backup.exists()) restorePreferences(backup)
                backup.delete()
            }
        }
    }

    private suspend fun verify(domain: String) {
        val fixtureFile = context.filesDir.resolve("process-restore-$domain.json")
        val fixture = org.json.JSONObject(fixtureFile.readText())
        val id = fixture.getString("mediaId")
        require(id.startsWith("process-restore-$domain-")) { "Unexpected restoration fixture" }
        val savedPosition = fixture.getLong("position")
        val backup = context.filesDir.resolve("process-restore-backup.json")
        val monitor = inst.addMonitor(MainActivity::class.java.name, null, false)
        var activity: MainActivity? = null
        var player: MediaController? = null
        var verificationFailure: Throwable? = null
        var phase = "connect-controller"
        var resumeServer: OwnedMediaHttpServer? = null
        val explicitResume = InstrumentationRegistry.getArguments().getString("verifyExplicitResume") == "true"
        try {
            if (explicitResume && domain == "live") {
                check(fixture.optBoolean("slidingHlsAudioOnly") || fixture.optBoolean("slidingHlsVideo"))
                val port = fixture.getInt("ownedLivePort")
                require(port in 1024..65535)
                resumeServer = liveFixture(port, video = fixture.optBoolean("slidingHlsVideo"))
            }
            activity = inst.startActivitySync(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)) as MainActivity
            withContext(Dispatchers.IO) { monitor.waitForActivityWithTimeout(2000) }
            player = controller()
            phase = "restore-player"
            ready {
                val item = player!!.currentMediaItem
                item?.mediaMetadata?.extras?.getBoolean("processRestored") == true &&
                    runCatching { item.mediaMetadata.extras?.getString("media")?.let { org.json.JSONObject(it).optString("id") } == id }.getOrDefault(false)
            }
            withContext(Dispatchers.Main) {
                assertFalse("Restored playback must remain paused", player!!.playWhenReady)
                assertEquals(androidx.media3.common.Player.STATE_IDLE, player!!.playbackState)
                assertTrue("VOD position should be restored", domain == "live" || kotlin.math.abs(player!!.currentPosition - savedPosition) < 500)
            }
            val positionAfterRestore = withContext(Dispatchers.Main) { player!!.currentPosition }
            val model = withContext(Dispatchers.Main) { ViewModelProvider(activity!!)[AppModel::class.java] }
            phase = "restore-page"
            ready { model.state.value.page == if (domain == "live") "直播" else "我的" }
            phase = "visible-player"
            text("播放画面，轻点显示或隐藏控件")
            val snapshotJson = withContext(Dispatchers.IO) { context.getSharedPreferences("playback-restore", 0).getString("session", "").orEmpty() }
            assertFalse("No stream URL should be duplicated in the restore record", snapshotJson.contains("http"))
            var resumedFromUi = false
            var renderedVideoMotion = false
            var scopedVodExit = false
            if (explicitResume) {
                check(fixture.optLong("actualPlaybackMs") > 0 && (domain == "vod" || resumeServer != null)) {
                    "Explicit resume requires an owned playable fixture"
                }
                assertTrue("Paused restored live playback must not fetch its stream", resumeServer?.requests?.isEmpty() != false)
                phase = "explicit-ui-resume"
                if (nodes().none { it.isVisibleToUser && label(it) == "播放" && it.isClickable }) {
                    val canvas = nodes().first { it.isVisibleToUser && label(it) == "播放画面，轻点显示或隐藏控件" }
                    val bounds = android.graphics.Rect().also(canvas::getBoundsInScreen)
                    val down = android.os.SystemClock.uptimeMillis()
                    for (action in listOf(android.view.MotionEvent.ACTION_DOWN, android.view.MotionEvent.ACTION_UP)) {
                        val event = android.view.MotionEvent.obtain(down, android.os.SystemClock.uptimeMillis(), action,
                            bounds.exactCenterX(), bounds.exactCenterY(), 0).apply { source = android.view.InputDevice.SOURCE_TOUCHSCREEN }
                        try { assertTrue(inst.uiAutomation.injectInputEvent(event, true)) } finally { event.recycle() }
                    }
                }
                text("播放")
                val play = nodes().first { it.isVisibleToUser && label(it) == "播放" && it.isClickable }
                assertTrue("Playback button must accept a user action", play.performAction(AccessibilityNodeInfo.ACTION_CLICK))
                ready { player!!.isPlaying && if (domain == "live") player!!.isCurrentMediaItemLive else player!!.videoSize.width > 0 }
                if (fixture.optBoolean("slidingHlsVideo")) {
                    ready { player!!.videoSize.width == 320 && player!!.videoSize.height == 180 }
                    verifyOwnedLiveVideoMotion(activity!!)
                    renderedVideoMotion = true
                }
                val startedAt = withContext(Dispatchers.Main) { player!!.currentPosition }
                delay(1500)
                withContext(Dispatchers.Main) {
                    assertTrue("Explicitly resumed media must keep advancing", player!!.isPlaying &&
                        if (domain == "live") player!!.currentPosition != startedAt else player!!.currentPosition > startedAt + 500)
                    player!!.pause()
                }
                resumedFromUi = true
            }
            if (domain == "vod" && InstrumentationRegistry.getArguments().getString("requireScopedPlaybackRefresh") == "true") {
                assertTrue("Exercise exit after the real VOD resume action", resumedFromUi)
                phase = "vod-fullscreen-exit"
                val sourceGeneration = AppModel::class.java.getDeclaredField("libraryGeneration").apply { isAccessible = true }
                val personalGeneration = AppModel::class.java.getDeclaredField("personalGeneration").apply { isAccessible = true }
                val (sourcesBefore, personalBefore) = withContext(Dispatchers.Main) {
                    sourceGeneration.getLong(model) to personalGeneration.getLong(model)
                }
                repeat(3) {
                    if (nodes().any { it.isVisibleToUser && label(it) == "播放画面，轻点显示或隐藏控件" }) {
                        inst.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
                        delay(350)
                    }
                }
                text("我的")
                ready { player!!.mediaItemCount == 0 && !player!!.playWhenReady }
                withContext(Dispatchers.Main) {
                    assertEquals("VOD exit must not reload all sources", sourcesBefore, sourceGeneration.getLong(model))
                    assertTrue("VOD exit must request a personal history refresh", personalGeneration.getLong(model) > personalBefore)
                }
                ready { model.state.value.history.any { it.media.id == id } }
                scopedVodExit = true
            }
            context.filesDir.resolve("process-restore-$domain-verified.json").writeText(
                org.json.JSONObject().put("status", "passed").put("processKilledExternally", true).put("domain", domain)
                    .put("mediaId", id).put("paused", true).put("stateIdleUntilUserResumes", true)
                    .put("explicitUiResumeVerified", resumedFromUi)
                    .put("scopedVodFullscreenExitVerified", scopedVodExit)
                    .put("resumePlaylistRequests", resumeServer?.requests?.count { it.path == "/live.m3u8" } ?: 0)
                    .put("noLiveRequestsBeforeResumeVerified", resumedFromUi && domain == "live")
                    .put("positionRestored", domain == "live" || kotlin.math.abs(positionAfterRestore - savedPosition) < 500)
                    .put("actualPlaybackMs", fixture.optLong("actualPlaybackMs"))
                    .put("initialVisibleFrameObservedMs", fixture.optLong("initialVisibleFrameObservedMs", -1))
                    .put("initialVideoScope", fixture.optString("initialVideoScope", "not-measured"))
                    .put("slidingHlsAudioOnly", fixture.optBoolean("slidingHlsAudioOnly"))
                    .put("slidingHlsVideo", fixture.optBoolean("slidingHlsVideo"))
                    .put("ownedVideoMotionAfterUiResume", renderedVideoMotion)
                    .put("playlistRequests", fixture.optInt("playlistRequests"))
                    .put("samples", fixture.optInt("samples")).put("movingSamples", fixture.optInt("movingSamples"))
                    .put("snapshotWrittenByPlaybackService", fixture.optBoolean("snapshotWrittenByPlaybackService"))
                    .put("screenRestored", true).put("urlCopiedIntoSnapshot", false).toString(2))
        } catch (failure: Throwable) {
            verificationFailure = failure
            val diagnostic = withContext(NonCancellable + Dispatchers.Main) {
                val item = player?.currentMediaItem
                val actualDomain = item?.mediaMetadata?.extras?.getString("domain")
                org.json.JSONObject().put("status", "failed").put("phase", phase)
                    .put("itemCount", player?.mediaItemCount ?: -1)
                    .put("restored", item?.mediaMetadata?.extras?.getBoolean("processRestored") == true)
                    .put("domainMatches", actualDomain == domain)
                    .put("state", player?.playbackState ?: -1)
                    .put("paused", player?.playWhenReady == false)
                    .put("expectedPage", activity?.let { ViewModelProvider(it)[AppModel::class.java].state.value.page } == if (domain == "live") "直播" else "我的")
            }
            context.filesDir.resolve("process-restore-$domain-failed.json").writeText(diagnostic.toString(2))
            throw failure
        } finally {
            val cleanupFailure = runCatching {
                withContext(NonCancellable + Dispatchers.Main) {
                    val owned = player?.currentMediaItem?.mediaMetadata?.extras?.getString("media")?.let {
                        runCatching { org.json.JSONObject(it).optString("id") == id }.getOrDefault(false)
                    } == true
                    if (owned) { player?.pause(); player?.stop(); player?.clearMediaItems() }
                }
                app.library.deleteHistory(id)
                if (domain == "live") app.library.deleteSource(id)
                if (backup.exists()) restorePreferences(backup)
                backup.delete(); fixtureFile.delete()
            }.exceptionOrNull()
            try {
                withContext(NonCancellable + Dispatchers.Main) { player?.release(); activity?.finish() }
            } finally { resumeServer?.close(); inst.removeMonitor(monitor) }
            if (cleanupFailure != null) {
                if (verificationFailure != null) verificationFailure.addSuppressed(cleanupFailure)
                else throw cleanupFailure
            }
        }
    }
}
