package com.freedesk.tv

import android.os.StrictMode
import androidx.test.platform.app.InstrumentationRegistry
import com.freedesk.tv.youtube.*
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicInteger
import androidx.activity.compose.setContent
import kotlinx.coroutines.*

/** Own preferences only; no login, source execution or external network. */
class YouTubeSnapshotPersistenceDeviceTest {
    @Test fun routeEncodingReuseRetainsBothWindowsAndMeasuresWorkerTime() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val items = (0 until 1200).map {
            YouTubeItem(it.toString().padStart(11, '0'), "自有 $it \"标题\"\n第二行",
                channel = "样本频道".repeat(7), thumbnail = "https://example.test/image/$it",
                metadataText = "日期 · 简介 / \"示例\"".repeat(10))
        }
        val parent = items.takeLast(100)
        val template = YouTubeRouteState(section = "播放列表", playlist = "PLownedlist123456789",
            items = items, playlistParent = "搜索", playlistParentItems = parent, playlistParentAnchor = "video" + parent[50].id)
        fun routes(indices: IntRange) = indices.map { template.copy(anchor = "video" + items[it].id) }

        val encoder = YouTubeRouteEncoder()
        val scenarios = linkedMapOf("sameWindow" to routes(0..29), "movingWindow" to routes(600..629))
        for (sample in scenarios.values.flatten()) {
            val baseline = YouTubeRouteState.decode(sample.encode())
            val cached = YouTubeRouteState.decode(encoder.encode(sample))
            assertEquals(baseline, cached)
            assertEquals(100, cached.items.size)
            assertEquals(100, cached.playlistParentItems.size)
            assertTrue(cached.items.any { "video" + it.id == sample.anchor })
            assertTrue(cached.playlistParentItems.any { "video" + it.id == sample.playlistParentAnchor })
        }
        val original = scenarios.getValue("sameWindow").first()
        encoder.encode(original)
        val changed = items.toMutableList().also { it[0] = it[0].copy(title = "更新后仍是同一个 ID") }
        assertEquals(changed[0].title, YouTubeRouteState.decode(encoder.encode(original.copy(items = changed))).items[0].title)
        encoder.clear()

        val output = org.json.JSONObject()
        for ((name, inputs) in scenarios) {
            repeat(2) { inputs.forEach { route -> route.encode(); encoder.encode(route) } }
            val runs = org.json.JSONArray()
            repeat(3) {
                for (cached in listOf(false, true, true, false)) {
                    encoder.clear()
                    val measured = inputs.map { route ->
                        val start = android.os.Debug.threadCpuTimeNanos()
                        val encoded = if (cached) encoder.encode(route) else route.encode()
                        val elapsed = android.os.Debug.threadCpuTimeNanos() - start
                        assertTrue(encoded.startsWith("{") && elapsed > 0)
                        elapsed
                    }
                    runs.put(org.json.JSONObject().put("cached", cached).put("cpuNs", org.json.JSONArray(measured)))
                }
            }
            output.put(name, runs)
        }
        context.filesDir.resolve("youtube-route-encoding.json").writeText(output.toString(2))
    }

    @Test fun normalPlayerExitWaitsForTheFinalCheckpoint() = runBlocking<Unit> {
        val inst = InstrumentationRegistry.getInstrumentation()
        val context = inst.targetContext
        val restart = InstrumentationRegistry.getArguments().getString("verifyOwnedExitRestart") == "true"
        if (restart) check(context.packageName == "com.freedesk.tv.performance748")
        val name = if (restart) "owned-youtube-exit-v119" else "owned-youtube-exit-${java.util.UUID.randomUUID()}"
        val settings = YouTubeSettings(context, name)
        val id = "abcdefghijk"
        val held = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val returnedAt = java.util.concurrent.atomic.AtomicLong(-1)
        val video = withContext(Dispatchers.Default) { ownedVideoFixture(context, 30) }
        val bytes = video.readBytes()
        val window = inst.startActivitySync(android.content.Intent(context, MainActivity::class.java)
            .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
        fun find(view: android.view.View): androidx.media3.common.Player? = when (view) {
            is androidx.media3.ui.PlayerView -> view.player
            is android.view.ViewGroup -> (0 until view.childCount).firstNotNullOfOrNull { find(view.getChildAt(it)) }
            else -> null
        }
        fun hasSaveFailure(node: android.view.accessibility.AccessibilityNodeInfo?): Boolean =
            node != null && (node.text?.toString() == "播放进度保存失败，请重新返回" ||
                (0 until node.childCount).any { hasSaveFailure(node.getChild(it)) })
        suspend fun back() {
            repeat(3) {
                inst.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
                delay(200)
            }
        }
        var passed = false
        try {
            settings.savePosition(id, 7000, 30000)
            settings.saveLastVideo(id)
            OwnedMediaHttpServer { OwnedMediaHttpServer.Reply(bytes, headers = mapOf("Content-Type" to "video/mp4")) }.use { server ->
                withContext(Dispatchers.Main) {
                    window.setContent { androidx.tv.material3.MaterialTheme {
                        NativeYouTubePlayer(TvPlayback("${server.url}/owned.mp4", videoId = id), "退出前保存进度",
                            playbackSettings = settings, startPaused = true, initialPosition = 7000, back = {
                                returnedAt.set(settings.resumePosition(id))
                            })
                    } }
                }
                withTimeout(15_000) {
                    while (withContext(Dispatchers.Main) { (find(window.window.decorView)?.duration ?: 0) < 28_000 }) delay(20)
                }
                val rejectExitOnce = java.util.concurrent.atomic.AtomicBoolean(true)
                val prefs = context.getSharedPreferences(name, android.content.Context.MODE_PRIVATE)
                val failingPrefs = object : android.content.SharedPreferences by prefs {
                    override fun edit(): android.content.SharedPreferences.Editor {
                        val editor = prefs.edit()
                        return object : android.content.SharedPreferences.Editor by editor {
                            private var exiting = false
                            override fun remove(key: String?): android.content.SharedPreferences.Editor {
                                exiting = key == "lastVideo"
                                editor.remove(key)
                                return this
                            }
                            override fun commit() = if (exiting && rejectExitOnce.compareAndSet(true, false)) false else editor.commit()
                        }
                    }
                }
                YouTubeSettings::class.java.getDeclaredField("prefs").apply { isAccessible = true }.set(settings, failingPrefs)
                val writer = YouTubeSettings::class.java.getDeclaredField("snapshots").apply { isAccessible = true }.get(settings) as SnapshotWriteQueue
                writer.barrier {
                    held.countDown()
                    check(release.await(20, java.util.concurrent.TimeUnit.SECONDS))
                }
                assertTrue(held.await(5, java.util.concurrent.TimeUnit.SECONDS))
                withContext(Dispatchers.Main) { requireNotNull(find(window.window.decorView)).seekTo(13_000) }
                back()
                assertEquals("Exit must wait for the blocked write", -1L, returnedAt.get())
                assertEquals(id, settings.lastVideo())
                assertEquals(7000L, settings.resumePosition(id))
                release.countDown()
                withTimeout(5_000) { while (!hasSaveFailure(inst.uiAutomation.rootInActiveWindow)) delay(20) }
                assertFalse(rejectExitOnce.get())
                assertEquals("Failed write must keep the player open", -1L, returnedAt.get())
                assertEquals(id, settings.lastVideo())
                assertEquals(7000L, settings.resumePosition(id))
                back()
                withTimeout(8_000) { while (returnedAt.get() == -1L) delay(20) }
                assertEquals(13_000L, returnedAt.get())
                assertEquals("", settings.lastVideo())
            }
            if (restart) context.filesDir.resolve("owned-youtube-exit-proof.json").writeText(org.json.JSONObject()
                .put("returnedOnlyAfterCommit", true).put("failedWriteKeptPlayerOpen", true).toString())
            passed = true
        } finally {
            release.countDown()
            withContext(NonCancellable + Dispatchers.Main) { window.setContent {}; window.finish() }
            withContext(NonCancellable + Dispatchers.IO) {
                if (restart && passed) settings.awaitSnapshots() else YouTubeSettings.clearProfile(context, name)
                video.delete()
            }
        }
    }

    @Test fun committedExitSurvivesRestartAndKeepsTheNewVideoSelection() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        if (InstrumentationRegistry.getArguments().getString("verifyOwnedExitRestart") != "true") return
        check(context.packageName == "com.freedesk.tv.performance748")
        val name = "owned-youtube-exit-v119"
        val settings = YouTubeSettings(context, name)
        try {
            assertEquals(13_000L, settings.resumePosition("abcdefghijk"))
            assertEquals("", settings.lastVideo())
            settings.savePosition("lmnopqrstuv", 9000, 30000)
            settings.saveLastVideo("lmnopqrstuv")
            settings.enqueuePlayerExit("abcdefghijk", 14_000, 30_000).get(5, java.util.concurrent.TimeUnit.SECONDS)
            assertEquals(14_000L, settings.resumePosition("abcdefghijk"))
            assertEquals(9000L, settings.resumePosition("lmnopqrstuv"))
            assertEquals("lmnopqrstuv", settings.lastVideo())
            val proof = context.filesDir.resolve("owned-youtube-exit-proof.json")
            proof.writeText(org.json.JSONObject(proof.readText())
                .put("positionAfterProcessRestartMs", 13_000).put("noOldPlayerOnRestart", true)
                .put("newVideoPreservedAfterLateExit", true).toString(2))
        } finally { YouTubeSettings.clearProfile(context, name) }
    }

    @Test fun interleavedProfilesKeepSearchCheckpointsAndRemovalIsolated() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val names = List(2) { "profile-isolation-" + java.util.UUID.randomUUID().toString() }
        val first = YouTubeSettings(context, names[0])
        val second = YouTubeSettings(context, names[1])
        val item = YouTubeItem("abcdefghijk", "Owned", "Owned", "", "")
        first.searchHistory(); second.searchHistory()
        try {
            instrumentation.runOnMainSync {
                repeat(25) { round ->
                    first.rememberSearch("first-$round")
                    second.rememberSearch("second-$round")
                    first.enqueuePosition(item.id, 10_000L + round * 1000, 300_000)
                    second.enqueuePosition(item.id, 100_000L + round * 1000, 300_000)
                    first.enqueueRoute(YouTubeRouteState(section = "搜索", query = "first-$round"))
                    second.enqueueRoute(YouTubeRouteState(section = "历史", query = "second-$round"))
                }
                first.enqueueQueue(listOf(item), true)
                second.enqueueQueue(emptyList(), false)
            }
            first.awaitSnapshots(); second.awaitSnapshots()
            assertEquals(34_000L, first.resumePosition(item.id))
            assertEquals(124_000L, second.resumePosition(item.id))
            assertEquals("first-24", first.route().query)
            assertEquals("second-24", second.route().query)
            assertEquals(25, first.searchHistory().size)
            assertTrue(first.searchHistory().all { it.startsWith("first-") })
            assertEquals(25, second.searchHistory().size)
            assertTrue(second.searchHistory().all { it.startsWith("second-") })
            assertEquals(listOf(item.id), first.queue().map { it.id })
            assertTrue(first.queueIsManual())
            assertTrue(second.queue().isEmpty())
            assertFalse(second.queueIsManual())
            second.enqueuePosition(item.id, 150_000, 300_000)
            YouTubeSettings.clearProfile(context, names[0])
            assertTrue(first.enqueuePosition(item.id, 60_000, 300_000).isCompletedExceptionally)
            second.awaitSnapshots()
            assertTrue(YouTubeSettings(context, names[0]).searchHistory().isEmpty())
            assertEquals(0L, YouTubeSettings(context, names[0]).resumePosition(item.id))
            assertEquals(150_000L, second.resumePosition(item.id))
            assertEquals("second-24", second.route().query)
            assertEquals(25, second.searchHistory().size)
        } finally {
            names.forEach { name -> YouTubeSettings.clearProfile(context, name); context.deleteSharedPreferences(name) }
        }
    }

    @Test fun searchHistoryActionsUpdateImmediatelyWithoutMainThreadWrites() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val name = "search-io-test-" + java.util.UUID.randomUUID().toString()
        val mainCommits = AtomicInteger()
        val observedContext = object : android.content.ContextWrapper(context) {
            override fun getSharedPreferences(name: String, mode: Int): android.content.SharedPreferences {
                val original = super.getSharedPreferences(name, mode)
                return object : android.content.SharedPreferences by original {
                    override fun edit(): android.content.SharedPreferences.Editor {
                        val editor = original.edit()
                        return object : android.content.SharedPreferences.Editor by editor {
                            override fun putString(key: String, value: String?) = apply { editor.putString(key, value) }
                            override fun putBoolean(key: String, value: Boolean) = apply { editor.putBoolean(key, value) }
                            override fun remove(key: String) = apply { editor.remove(key) }
                            override fun commit(): Boolean {
                                if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) mainCommits.incrementAndGet()
                                return editor.commit()
                            }
                        }
                    }
                }
            }
        }
        val settings = YouTubeSettings(observedContext, name)
        val other = YouTubeSettings(observedContext, name)
        val violations = AtomicInteger()
        settings.searchHistory() // Load preferences before measuring UI write paths.
        try {
            instrumentation.runOnMainSync {
                val oldPolicy = StrictMode.getThreadPolicy()
                try {
                    StrictMode.setThreadPolicy(StrictMode.ThreadPolicy.Builder().detectDiskWrites()
                        .penaltyListener(Executor { it.run() }) { violations.incrementAndGet() }.build())
                    settings.saveSearchHistoryEnabled(true)
                    settings.saveOnlineSearchSuggestionsEnabled(true)
                    assertTrue(other.onlineSearchSuggestionsEnabled())
                    repeat(40) { settings.rememberSearch("owned-$it") }
                    assertEquals(30, other.searchHistory().size)
                    assertEquals("owned-39", other.searchHistory().first())
                    settings.rememberSearch("owned-20")
                    assertEquals("owned-20", other.searchHistory().first())
                    assertEquals(30, other.searchHistory().distinct().size)
                    settings.removeSearch("owned-20")
                    assertFalse(other.searchHistory().contains("owned-20"))
                    settings.saveSearchHistoryEnabled(false)
                    settings.rememberSearch("must-not-be-recorded")
                    assertFalse(other.searchHistory().contains("must-not-be-recorded"))
                    settings.clearSearchHistory()
                    assertTrue(other.searchHistory().isEmpty())
                    settings.saveOnlineSearchSuggestionsEnabled(false)
                    assertFalse(other.onlineSearchSuggestionsEnabled())
                } finally { StrictMode.setThreadPolicy(oldPolicy) }
            }
            assertEquals(0, violations.get())
            // commit() can wait for an IO worker without a StrictMode disk-write violation.
            assertEquals("Search UI must not synchronously wait for preference commits", 0, mainCommits.get())
        } finally {
            YouTubeSettings.clearProfile(context, name)
            context.deleteSharedPreferences(name)
        }
    }

    @Test fun catalogNodeCheckStopsRunningTraversalWhenJobIsCancelled() = runBlocking<Unit> {
        val json = org.json.JSONObject("""{"contents":{"videoRenderer":{"videoId":"abcdefghijk","title":{"simpleText":"Owned"}}}}""")
        val parsers: List<(org.json.JSONObject, () -> Unit) -> YouTubePage> = listOf(
            ::parseTvCatalog, { value, check -> parseTvSearchCatalog(value, "video", check) },
            ::parseTvPlaylistCatalog, ::parseReelCatalog, ::parseTvRecommendations)
        for (parser in parsers) {
            val entered = java.util.concurrent.CountDownLatch(1)
            val release = java.util.concurrent.CountDownLatch(1)
            val completed = java.util.concurrent.atomic.AtomicBoolean(false)
            val checks = AtomicInteger()
            val pending = launch(Dispatchers.Main) {
                decodeCancellableYouTubeCatalog(json) { value, checkActive ->
                    parser(value) {
                        assertNotSame(android.os.Looper.getMainLooper(), android.os.Looper.myLooper())
                        if (checks.incrementAndGet() == 1) {
                            entered.countDown()
                            check(release.await(3, java.util.concurrent.TimeUnit.SECONDS))
                        }
                        checkActive()
                    }.also { completed.set(true) }
                }
            }
            try {
                assertTrue(withContext(Dispatchers.IO) { entered.await(3, java.util.concurrent.TimeUnit.SECONDS) })
                pending.cancel()
            } finally { release.countDown(); pending.join() }
            assertTrue(pending.isCancelled)
            assertEquals(1, checks.get())
            assertFalse("Parser must stop internally, not merely drop its final result", completed.get())
        }
    }

    @Test fun catalogTraversalLeavesMainAndCancelledResultIsNotPublished() = runBlocking<Unit> {
        val json = org.json.JSONObject("""{"contents":{"videoRenderer":{"videoId":"abcdefghijk","title":{"simpleText":"Owned"}}}}""")
        val expected = parseTvCatalog(json)
        assertEquals(1, expected.items.size)
        withContext(Dispatchers.Main) {
            val page = decodeYouTubeCatalog(json) {
                assertNotSame(android.os.Looper.getMainLooper(), android.os.Looper.myLooper())
                parseTvCatalog(it)
            }
            assertEquals(expected, page)
            assertSame(android.os.Looper.getMainLooper(), android.os.Looper.myLooper())
        }
        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val published = java.util.concurrent.atomic.AtomicBoolean(false)
        val pending = launch(Dispatchers.Main) {
            decodeYouTubeCatalog(json) {
                entered.countDown()
                check(release.await(3, java.util.concurrent.TimeUnit.SECONDS))
                parseTvCatalog(it)
            }
            published.set(true)
        }
        try {
            assertTrue(withContext(Dispatchers.IO) { entered.await(3, java.util.concurrent.TimeUnit.SECONDS) })
            pending.cancel()
        } finally { release.countDown(); pending.join() }
        assertTrue(pending.isCancelled)
        assertFalse(published.get())
    }

    @Test fun speculativePlayerClearAndTransferHaveSingleOwner() = runBlocking<Unit> {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val bytes = ownedVideoFixture(context, 30).readBytes()
        val http = okhttp3.OkHttpClient()
        val playbackScope = com.freedesk.tv.youtube.YouTubePlaybackScope()
        val buffer = YouTubeInitialBuffer(context, http, playbackScope)
        fun retainedPlayer(): androidx.media3.exoplayer.ExoPlayer {
            val entry = YouTubeInitialBuffer::class.java.getDeclaredField("entry").apply { isAccessible = true }.get(buffer)!!
            return entry.javaClass.getDeclaredField("player").apply { isAccessible = true }.get(entry) as androidx.media3.exoplayer.ExoPlayer
        }
        try {
            OwnedMediaHttpServer { OwnedMediaHttpServer.Reply(bytes, headers = mapOf("Content-Type" to "video/mp4")) }.use { server ->
                repeat(10) { index ->
                    val key = YouTubePrepareKey("abcdefghijk", 360, false, index)
                    val media = TvPlayback("${server.url}/owned.mp4?cycle=$index", videoId = key.videoId)
                    val player = withContext(Dispatchers.Main) { buffer.prepare(key, media); retainedPlayer() }
                    withTimeout(10_000) {
                        while (!withContext(Dispatchers.Main) { player.playbackState == androidx.media3.common.Player.STATE_READY }) delay(20)
                    }
                    withContext(Dispatchers.Main) {
                        val opening = if (index % 2 == 0) key.copy(accountEpoch = key.accountEpoch + 1) else key
                        buffer.retainOnly(opening)
                        assertEquals("Only the matching request can retain the buffered player", index % 2 == 0, player.isReleased)
                    }
                    // Opening a video can suspend while its saved playback position is read.
                    delay(50)
                    withContext(Dispatchers.Main) {
                        if (index % 2 == 0) {
                            assertNull(buffer.take(key, media))
                        } else {
                            assertFalse(player.playWhenReady)
                            assertSame(player, buffer.take(key, media))
                            playbackScope.claim(player)
                            buffer.clear()
                            assertFalse("Transferred player belongs to playback, not the buffer", player.isReleased)
                            playbackScope.release(player)
                        }
                    }
                }
            }
        } finally { withContext(Dispatchers.Main) { buffer.clear(); playbackScope.close() }; http.dispatcher.executorService.shutdown(); http.connectionPool.evictAll() }
    }

    @Test fun startupDiagnosticsAreOptInAndNeverWriteOnMain() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val dir = java.io.File(inst.targetContext.cacheDir, "diagnostics-test-" + java.util.UUID.randomUUID()).apply { mkdirs() }
        val context = object : android.content.ContextWrapper(inst.targetContext) {
            override fun getFilesDir() = dir
            override fun getApplicationContext(): android.content.Context = this
        }
        val violations = AtomicInteger()
        var lookup: java.util.concurrent.Future<*>? = null
        var frame: java.util.concurrent.Future<*>? = null
        try {
            inst.runOnMainSync {
                val old = StrictMode.getThreadPolicy()
                try {
                    StrictMode.setThreadPolicy(StrictMode.ThreadPolicy.Builder().detectDiskReads().detectDiskWrites()
                        .penaltyListener(Executor { it.run() }) { violations.incrementAndGet() }.build())
                    assertNull(youtubeStartupMetrics(context, 20))
                    lookup = youtubeStartupMetrics(context, 20, true, enabled = true)
                    frame = youtubeStartupMetrics(context, enabled = true)
                } finally { StrictMode.setThreadPolicy(old) }
            }
            lookup!!.get(5, java.util.concurrent.TimeUnit.SECONDS)
            frame!!.get(5, java.util.concurrent.TimeUnit.SECONDS)
            assertEquals(0, violations.get())
            val row = org.json.JSONObject(java.io.File(dir, "youtube-startup-metrics.json").readText())
            assertEquals(20L, row.getLong("lookupMs"))
            assertTrue(row.getBoolean("initialBufferReused"))
            assertTrue(row.getLong("clickToDecodedFirstFrameMs") >= 20)
            val prior = java.io.File(dir, "youtube-startup-metrics.json").readText()
            assertNull(youtubeStartupMetrics(context, 999))
            assertEquals(prior, java.io.File(dir, "youtube-startup-metrics.json").readText())
        } finally { dir.deleteRecursively() }
    }

    @Test fun nativePausePersistsBeforePeriodicCheckpoint() = runBlocking<Unit> {
        org.junit.Assume.assumeTrue(InstrumentationRegistry.getArguments().getString("checkpointPlayerProbe") == "true")
        val playbackSeconds = InstrumentationRegistry.getArguments().getString("checkpointPlaybackSeconds")?.toLong() ?: 0L
        require(playbackSeconds in 0L..600L)
        val inst = InstrumentationRegistry.getInstrumentation()
        val context = inst.targetContext
        val name = "snapshot-player-" + java.util.UUID.randomUUID()
        val proofFile = java.io.File(context.filesDir, "youtube-owned-pause-752.json")
        proofFile.writeText(org.json.JSONObject().put("status", "running")
            .put("requestedPlaybackSeconds", playbackSeconds).toString(2))
        val settings = YouTubeSettings(context, name).apply { if (playbackSeconds > 0) saveRepeatVideo(true) }
        val playbackScope = YouTubePlaybackScope()
        val bytes = ownedVideoFixture(context, 30).readBytes()
        val activity = inst.startActivitySync(android.content.Intent(context, MainActivity::class.java)
            .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
        fun find(view: android.view.View): androidx.media3.ui.PlayerView? = when (view) {
            is androidx.media3.ui.PlayerView -> view
            is android.view.ViewGroup -> (0 until view.childCount).firstNotNullOfOrNull { find(view.getChildAt(it)) }
            else -> null
        }
        try {
            OwnedMediaHttpServer { OwnedMediaHttpServer.Reply(bytes, headers = mapOf("Content-Type" to "video/mp4")) }.use { server ->
                withContext(Dispatchers.Main) { activity.setContent { androidx.tv.material3.MaterialTheme {
                    NativeYouTubePlayer(TvPlayback("${server.url}/owned.mp4", videoId = "abcdefghijk"),
                        "自有暂停检查点测试", playbackSettings = settings, playbackScope = playbackScope, back = {})
                } } }
                withTimeout(15_000) {
                    while (!withContext(Dispatchers.Main) { find(activity.window.decorView)?.player?.isPlaying == true }) delay(20)
                }
                val playbackStart = android.os.SystemClock.elapsedRealtime()
                var samples = 0
                var movingSamples = 0
                var lastPosition = -1L
                var nextProgressAt = 0L
                while (android.os.SystemClock.elapsedRealtime() - playbackStart < playbackSeconds * 1000) {
                    withContext(Dispatchers.Main) {
                        val player = requireNotNull(find(activity.window.decorView)?.player)
                        player.playerError?.let { throw AssertionError(it.errorCodeName) }
                        assertTrue("Playback window lost focus", activity.hasWindowFocus())
                        if (player.isPlaying && player.currentPosition != lastPosition) movingSamples++
                        lastPosition = player.currentPosition
                    }
                    samples++
                    val elapsed = android.os.SystemClock.elapsedRealtime() - playbackStart
                    if (elapsed >= nextProgressAt) {
                        inst.sendStatus(2, android.os.Bundle().apply { putString("checkpointPlaybackProgress", "$elapsed ms; $samples samples") })
                        nextProgressAt = elapsed + 60_000
                    }
                    delay(500)
                }
                if (samples > 0) assertTrue("Playback did not advance reliably before pause", movingSamples >= samples * .9)
                val pauseAt = android.os.SystemClock.elapsedRealtime()
                withContext(Dispatchers.Main) {
                    val player = requireNotNull(find(activity.window.decorView)?.player)
                    player.seekTo(12_000)
                    player.pause()
                }
                // Less than the five-second periodic interval; must come from the pause path.
                withTimeout(2_000) { while (settings.resumePosition("abcdefghijk") !in 12_000L..12_500L) delay(20) }
                settings.awaitSnapshots()
                assertFalse(withContext(Dispatchers.Main) { find(activity.window.decorView)!!.player!!.playWhenReady })
                val pauseCommitMs = android.os.SystemClock.elapsedRealtime() - pauseAt
                val released = withContext(Dispatchers.Main) {
                    val player = find(activity.window.decorView)!!.player as androidx.media3.exoplayer.ExoPlayer
                    val thread = player.playbackLooper.thread
                    activity.setContent {}
                    player to thread
                }
                inst.waitForIdleSync()
                withTimeout(3000) { while (!withContext(Dispatchers.Main) { released.first.isReleased }) delay(20) }
                withContext(Dispatchers.Main) { playbackScope.close() }
                withTimeout(5000) { while (released.second.isAlive) delay(20) }
                settings.awaitSnapshots()
                assertTrue(settings.resumePosition("abcdefghijk") in 12_000L..12_500L)
                proofFile.writeText(org.json.JSONObject()
                    .put("status", "passed").put("requestedPlaybackSeconds", playbackSeconds)
                    .put("elapsedPlaybackMs", pauseAt - playbackStart).put("samples", samples)
                    .put("movingSamples", movingSamples).put("resumePositionMs", settings.resumePosition("abcdefghijk"))
                    .put("pauseCommitMs", pauseCommitMs).put("releasedAfterExit", true)
                    .put("modulePlaybackThreadStopped", true)
                    .put("processRestartVerified", false).put("fullModuleUiVerified", false).toString(2))
            }
        } catch (failure: Throwable) {
            proofFile.writeText(org.json.JSONObject().put("status", "failed")
                .put("failureType", failure.javaClass.simpleName).toString(2))
            throw failure
        } finally {
            withContext(Dispatchers.Main) { activity.setContent {}; activity.finish() }
            withContext(Dispatchers.Main) { playbackScope.close() }
            settings.awaitSnapshots()
            YouTubeSettings.clearProfile(context, name)
            context.deleteSharedPreferences(name)
        }
    }

    /** Run prepare and verify in separate instrumentation processes, with adb force-stop between. */
    @Test fun committedCheckpointsSurviveProcessRestart() {
        val args = InstrumentationRegistry.getArguments()
        val phase = args.getString("snapshotRestorePhase")
        org.junit.Assume.assumeTrue(phase in setOf("prepare", "verify"))
        val run = requireNotNull(args.getString("snapshotRestoreRun"))
        require(run.matches(Regex("[a-f0-9-]{36}")))
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "snapshot-restart-$run"
        val settings = YouTubeSettings(context, name)
        val prefs = context.getSharedPreferences(name, 0)
        val item = YouTubeItem("abcdefghijk", "Owned restart video", "Owned channel", "", "")
        val items = (0 until 150).map { index -> YouTubeItem(index.toString().padStart(11, '0'), "样本 $index") }
        val parent = items.take(100)
        val route = YouTubeRouteState(section = "播放列表", query = run, playlist = "PLownedlist123456789",
            items = items, anchor = "video" + items[120].id, playlistParentItems = parent,
            playlistParentAnchor = "video" + parent[49].id)
        if (phase == "prepare") {
            settings.enqueueRoute(route.copy(anchor = "video" + items[115].id))
            settings.enqueueRoute(route)
            settings.enqueueQueue(listOf(item), true)
            settings.enqueuePosition(item.id, 37_000, 300_000)
            settings.awaitSnapshots()
            assertTrue(prefs.edit().putInt("testPid", android.os.Process.myPid()).commit())
        } else try {
            assertTrue(prefs.contains("testPid"))
            assertNotEquals(prefs.getInt("testPid", -1), android.os.Process.myPid())
            assertEquals(YouTubeRouteState.decode(route.encode()), settings.route())
            assertEquals(100, settings.route().items.size)
            assertEquals(100, settings.route().playlistParentItems.size)
            assertEquals(listOf(item.id), settings.queue().map { it.id })
            assertTrue(settings.queueIsManual())
            assertEquals(37_000L, settings.resumePosition(item.id))
        } finally { YouTubeSettings.clearProfile(context, name); context.deleteSharedPreferences(name) }
    }

    @Test fun backgroundCheckpointsPreserveOrderingAndAvoidMainThreadDiskWrites() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val name = "snapshot-test-" + java.util.UUID.randomUUID().toString()
        val settings = YouTubeSettings(context, name)
        val other = YouTubeSettings(context, name)
        val item = YouTubeItem("abcdefghijk", "Owned video", "Owned channel", "", "")
        val second = item.copy(id = "abcdefghijl", title = "Owned next video")
        val violations = AtomicInteger()
        // Finish SharedPreferences loading outside main; measure the save paths independently.
        settings.route()
        try {
            instrumentation.runOnMainSync {
                val oldPolicy = StrictMode.getThreadPolicy()
                try {
                    StrictMode.setThreadPolicy(StrictMode.ThreadPolicy.Builder().detectDiskWrites()
                        .penaltyListener(Executor { it.run() }) { violations.incrementAndGet() }.build())
                    repeat(50) { index ->
                        settings.enqueueRoute(YouTubeRouteState(section = "搜索", query = "owned-$index", items = listOf(item)))
                        settings.enqueuePosition(item.id, 20_000L + index * 1000, 300_000)
                    }
                    other.enqueueQueue(listOf(item), true)
                    settings.enqueueHistory(item)
                    other.enqueueHistory(second)
                    settings.enqueueHistory(item.copy(title = "Updated owned video"))
                } finally { StrictMode.setThreadPolicy(oldPolicy) }
            }
            settings.awaitSnapshots()
            assertEquals(0, violations.get())
            assertEquals("owned-49", other.route().query)
            assertEquals(69_000L, other.resumePosition(item.id))
            assertEquals(listOf(item.id), other.queue().map { it.id })
            assertTrue(other.queueIsManual())
            assertEquals(listOf("Updated owned video", second.title), runBlocking { other.readHistory() }.map { it.title })
            settings.enqueueRoute(YouTubeRouteState(section = "搜索", query = "must-be-cleared"))
            other.clearRoute()
            settings.awaitSnapshots()
            assertFalse(settings.hasRoute())
            settings.enqueuePosition(item.id, 75_000, 300_000)
            settings.enqueueHistory(second)
            other.clearHistory()
            settings.awaitSnapshots()
            assertEquals(0L, settings.resumePosition(item.id))
            assertTrue(runBlocking { settings.readHistory() }.isEmpty())
            // Clearing history must not clear the independently saved manual queue.
            assertEquals(1, other.queue().size)
            YouTubeSettings.clearProfile(context, name)
            assertTrue(settings.enqueueRoute(YouTubeRouteState(query = "late-after-delete")).isCompletedExceptionally)
            assertTrue(other.enqueuePosition(item.id, 80_000, 300_000).isCompletedExceptionally)
            assertTrue(other.enqueueHistory(item).isCompletedExceptionally)
            assertFalse(YouTubeSettings(context, name).hasRoute())
            assertEquals(0L, YouTubeSettings(context, name).resumePosition(item.id))
            assertTrue(YouTubeSettings(context, name).history().isEmpty())
        } finally { YouTubeSettings.clearProfile(context, name) }
    }
}
