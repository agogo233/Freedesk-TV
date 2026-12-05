package com.freedesk.tv

import android.content.Intent
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import androidx.test.platform.app.InstrumentationRegistry
import com.freedesk.tv.youtube.*
import kotlinx.coroutines.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import okhttp3.HttpUrl.Companion.toHttpUrl
import okio.buffer

class YouTubeTvPlaybackControlsDeviceTest {
    /** Called only by a PlayerMessage.Target on the playback looper; never serializes objects. */
    private fun readPlayerScheduler(player: ExoPlayer): JSONObject {
        fun field(value: Any, name: String): Any? {
            var type: Class<*>? = value.javaClass
            while (type != null) {
                val current = type
                val found = try { current.getDeclaredField(name) } catch (_: NoSuchFieldException) { null }
                if (found != null) { found.isAccessible = true; return found.get(value) }
                type = current.superclass
            }
            throw NoSuchFieldException(name)
        }
        fun number(value: Any, name: String) = (field(value, name) as Number).toLong()
        fun unwrap(value: Any?, record: JSONObject): Any? {
            var period = value
            val wrappers = org.json.JSONArray(); record.put("wrappers", wrappers)
            repeat(4) {
                val current = period ?: return null
                val kind = when (current.javaClass.simpleName) {
                    "MaskingMediaPeriod" -> "masking"
                    "ClippingMediaPeriod" -> "clipping"
                    "TimeOffsetMediaPeriod" -> "timeOffset"
                    else -> return current
                }
                val wrapper = JSONObject().put("type", kind)
                if (kind == "timeOffset") wrapper.put("timeOffsetUs", number(current, "timeOffsetUs"))
                wrappers.put(wrapper); period = field(current, "mediaPeriod")
            }
            record.put("unwrapLimitReached", true)
            return period
        }
        fun positions(value: androidx.media3.exoplayer.source.MediaPeriod) = JSONObject()
            .put("nextLoadPositionUs", value.nextLoadPositionUs).put("bufferedPositionUs", value.bufferedPositionUs)
            .put("isLoading", value.isLoading)

        val result = JSONObject().put("sampledOnPlaybackThread", android.os.Looper.myLooper() == player.playbackLooper)
        val internal = requireNotNull(field(player, "internalPlayer"))
        result.put("shouldContinueLoading", field(internal, "shouldContinueLoading") == true)
            .put("rendererPositionUs", number(internal, "rendererPositionUs"))
        try {
            val control = requireNotNull(field(internal, "loadControl"))
            val allocator = field(control, "allocator") as androidx.media3.exoplayer.upstream.Allocator
            result.put("allocatorBytes", allocator.totalBytesAllocated)
            val playerId = field(internal, "playerId") as androidx.media3.exoplayer.analytics.PlayerId
            result.put("playerAllocatorBytes", (control as androidx.media3.exoplayer.LoadControl).getAllocator(playerId).totalBytesAllocated)
        } catch (failure: Exception) { result.put("allocatorFailureType", failure.javaClass.simpleName) }
        val queue = requireNotNull(field(internal, "queue"))
        val holder = field(queue, "loading")
        result.put("loadingHolderPresent", holder != null)
        if (holder == null) return result
        val offset = number(holder, "rendererPositionOffsetUs")
        result.put("rendererOffsetUs", offset).put("periodPlaybackPositionUs", number(internal, "rendererPositionUs") - offset)
        val merged = unwrap(field(holder, "mediaPeriod"), result) ?: return result
        val children = if (merged.javaClass.simpleName == "MergingMediaPeriod") {
            result.put("type", "merging")
            val enabled = field(merged, "enabledPeriods") as Array<*>
            result.put("usingEnabledPeriods", enabled.isNotEmpty())
            if (enabled.isNotEmpty()) enabled else field(merged, "periods") as Array<*>
        } else arrayOf(merged)
        result.put("childCount", children.size).put("childrenTruncated", children.size > 4)
        result.put("children", org.json.JSONArray(children.take(4).mapIndexed { index, outer ->
            val row = JSONObject().put("index", index)
            try {
                val period = unwrap(outer, row)
                val progressive = period?.javaClass?.simpleName == "ProgressiveMediaPeriod"
                row.put("progressive", progressive)
                if (progressive) {
                    val leaf = requireNotNull(period)
                    val prepared = field(leaf, "prepared") == true
                    row.put("prepared", prepared).put("loadingFinished", field(leaf, "loadingFinished") == true)
                        .put("pendingDeferredRetry", field(leaf, "pendingDeferredRetry") == true)
                        .put("enabledTrackCount", number(leaf, "enabledTrackCount"))
                        .put("pendingResetPositionUs", number(leaf, "pendingResetPositionUs"))
                    val condition = field(leaf, "loadCondition") as androidx.media3.common.util.ConditionVariable
                    val loader = field(leaf, "loader") as androidx.media3.exoplayer.upstream.Loader
                    row.put("loadConditionOpen", condition.isOpen).put("loaderIsLoading", loader.isLoading)
                        .put("loaderHasFatalError", loader.hasFatalError())
                    if (prepared) {
                        // Keep the outer timeline (including any TimeOffset), then the raw leaf.
                        row.put("outer", positions(outer as androidx.media3.exoplayer.source.MediaPeriod))
                            .put("leaf", positions(leaf as androidx.media3.exoplayer.source.MediaPeriod))
                    }
                }
            } catch (failure: Exception) { row.put("failureType", failure.javaClass.simpleName) }
            row
        }))
        return result
    }

    private suspend fun playerSchedulerSnapshot(player: ExoPlayer?): JSONObject {
        if (player == null) return JSONObject().put("playerAvailable", false)
        val answer = CompletableDeferred<JSONObject>()
        var message: androidx.media3.exoplayer.PlayerMessage? = null
        val application = JSONObject()
        return try {
            val value = withTimeoutOrNull(500) {
                withContext(Dispatchers.Main) {
                    if (player.isReleased) answer.complete(JSONObject().put("playerReleased", true)) else {
                        application.put("positionMs", player.currentPosition).put("bufferedPositionMs", player.bufferedPosition)
                            .put("playbackState", player.playbackState).put("isLoading", player.isLoading)
                        message = player.createMessage(androidx.media3.exoplayer.PlayerMessage.Target { _, _ ->
                            val snapshot = try { readPlayerScheduler(player) }
                            catch (failure: Throwable) { JSONObject().put("failureType", failure.javaClass.simpleName) }
                            answer.complete(snapshot)
                        }).send()
                    }
                }
                answer.await()
            }
            JSONObject().put("application", application).put("timedOut", value == null)
                .apply { if (value != null) put("internal", value) }
        } catch (failure: CancellationException) { throw failure }
        catch (failure: Exception) { JSONObject().put("failureType", failure.javaClass.simpleName) }
        finally { if (!answer.isCompleted) message?.cancel() }
    }

    @Test fun signedFixedLiveSequenceProtocolProbe() = runBlocking<Unit> {
        assumeTrue(InstrumentationRegistry.getArguments().getString("youtubeSignedPlaybackProbe") == "true")
        val proof = JSONObject().put("status", "running").put("signedUrlsExported", false)
        val file = File(context.filesDir, "youtube-live-sequence-probe-739.json")
        try {
            YouTubeDeviceAuth(YouTubeAccountStore(context)).use { auth -> YouTubeTvProvider(context).use { provider ->
                val media = provider.playback("Rh0B0Y_vhCE", auth.accessToken(), 360)
                assertTrue(media.live)
                for ((name, address) in listOf("video" to media.video, "audio" to media.audio)) {
                    val url = address.toHttpUrl(); val entry = JSONObject(); proof.put(name, entry)
                    entry.put("pathSequence", Regex("/sq/(\\d+)").find(url.encodedPath)?.groupValues?.get(1)?.toLongOrNull() ?: -1)
                        .put("querySequence", url.queryParameter("sq")?.toLongOrNull() ?: -1)
                        .put("sequenceSigned", url.queryParameter("sparams").orEmpty().split(',').contains("sq"))
                        .put("hasProof", url.queryParameter("pot") != null)
                    fun probe(label: String, target: okhttp3.HttpUrl): Long? {
                        provider.mediaHttp().newCall(okhttp3.Request.Builder().url(target).get().apply {
                            if (label.startsWith("tv")) header("User-Agent", YouTubeTvProvider.TV_AGENT).header("Origin", "https://www.youtube.com").header("Referer", "https://www.youtube.com/tv")
                        }.build()).execute().use { response ->
                            val sequence = youtubeLiveSequence(response.headers.toMultimap())
                            entry.put(label, JSONObject().put("status", response.code).put("sequence", sequence ?: -1)
                                .put("head", response.header("X-Head-Seqnum")?.toLongOrNull() ?: -1))
                            file.writeText(proof.toString(2)); return sequence
                        }
                    }
                    val sequence = probe("original", url)
                    if (sequence != null) {
                        probe("next", youtubeLiveSequenceUrl(url, sequence + 1))
                        probe("tvNext", youtubeLiveSequenceUrl(url, sequence + 1))
                        probe("tvOriginal", url)
                        try { probe("future", youtubeLiveSequenceUrl(url, sequence + 20)) }
                        catch (failure: java.io.IOException) { entry.put("future", JSONObject().put("failureType", failure.javaClass.simpleName)); file.writeText(proof.toString(2)) }
                    }
                    probe("originalAgain", url)
                }
            } }
            proof.put("status", "observed")
        } finally { file.writeText(proof.toString(2)) }
    }
    @Test fun ownedDefaultLanguagesChannelAndRefreshRetainManualPause() = runBlocking<Unit> {
        val activity = inst.startActivitySync(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
        inst.setInTouchMode(false)
        val settings = YouTubeSettings(context, "youtube-owned-language-737")
        val channel = "UC" + "a".repeat(22)
        settings.savePlaybackSpeed(1.25f); settings.saveAllowAutomaticCaptions(false)
        settings.saveChannelPreference(channel, TvChannelPreference(.75f, true, listOf("zh", "en")))
        settings.saveControlVisible("seek", false); settings.saveControlVisible("next", false)
        val bytes = withContext(Dispatchers.Default) { ownedVideoFixture(context, 30).readBytes() }
        suspend fun choose(text: String) {
            repeat(40) { if (focused(text)) { key(KeyEvent.KEYCODE_DPAD_CENTER); return }; key(KeyEvent.KEYCODE_DPAD_DOWN) }
            error("Owned language action unavailable: $text")
        }
        try {
            OwnedMediaHttpServer { request ->
                when {
                    request.path.contains(".vtt") -> OwnedMediaHttpServer.Reply(("WEBVTT\n\n00:00.000 --> 00:29.000\n" +
                        if (request.path.contains("renewed")) "Renewed preferred caption\n" else if (request.path.contains("auto")) "Excluded automatic caption\n" else "Owned preferred caption\n").toByteArray(), headers = mapOf("Content-Type" to "text/vtt"))
                    else -> OwnedMediaHttpServer.Reply(bytes, headers = mapOf("Content-Type" to "video/mp4"))
                }
            }.use { server ->
                val media = TvPlayback("${server.url}/owned.mp4", videoId = "dQw4w9WgXcQ", channelId = channel, channelTitle = "Owned channel",
                    captions = listOf(TvCaption("old-auto", "自动中文", "zh", "${server.url}/auto.vtt", true), TvCaption("old-human", "English", "en-US", "${server.url}/human.vtt")))
                var refreshes = 0; var openedChannel = ""
                withContext(Dispatchers.Main) { activity.setContent { androidx.tv.material3.MaterialTheme {
                    NativeYouTubePlayer(media, "Owned preferred language sample", playbackSettings = settings, initialPosition = 10_000, startPaused = true,
                        queue = listOf(YouTubeItem(media.videoId, "First"), YouTubeItem("9bZkp7q19f0", "Second")),
                        refreshPlayback = { refreshes++; media.copy(captions = listOf(TvCaption("new-human", "English renewed", "en-US", "${server.url}/renewed.vtt"))) },
                        onOpenChannel = { openedChannel = it }, back = {})
                } } }
                var player: ExoPlayer? = null
                waitFor("preferred cue decoded paused") { withContext(Dispatchers.Main) { player = find(activity.window.decorView)?.player as? ExoPlayer
                    player?.currentCues?.cues?.any { it.text?.contains("Owned preferred caption") == true } == true } }
                assertEquals(.75f, withContext(Dispatchers.Main) { player!!.playbackParameters.speed }, .01f)
                assertFalse(withContext(Dispatchers.Main) { player!!.playWhenReady })
                assertTrue(nodes().none { label(it).startsWith("快进10秒") || label(it).startsWith("快退10秒") || label(it) in listOf("上一个", "下一个") })
                waitFor("hidden controls pause focus") { focused("播放") }; key(KeyEvent.KEYCODE_DPAD_RIGHT)
                waitFor("hidden controls reach settings") { focused("播放设置") }; key(KeyEvent.KEYCODE_DPAD_CENTER)
                waitFor("settings initial") { focused("画面与画质") }
                choose("声音与速度")
                waitFor("initial speed control") { focused("播放速度：0.75×（本次）") }; key(KeyEvent.KEYCODE_DPAD_CENTER)
                waitFor("speed options") { focused("0.5×") }; choose("1.5×")
                assertEquals(1.5f, withContext(Dispatchers.Main) { player!!.playbackParameters.speed }, .01f)
                assertEquals(1.25f, settings.playbackSpeed(), .01f)
                waitFor("speed selected") { focused("播放速度：1.5×（本次）") }; key(KeyEvent.KEYCODE_BACK)
                waitFor("settings group restored") { focused("声音与速度") }; choose("控制与诊断")
                waitFor("settings for refresh") { focused("快进步长：10秒") }; choose("重新解析播放地址")
                waitFor("renewed language cue") { withContext(Dispatchers.Main) { refreshes == 1 && player!!.currentCues.cues.any { it.text?.contains("Renewed preferred caption") == true } } }
                assertFalse(withContext(Dispatchers.Main) { player!!.playWhenReady })
                assertEquals(1.5f, withContext(Dispatchers.Main) { player!!.playbackParameters.speed }, .01f)
                assertTrue(withContext(Dispatchers.Main) { kotlin.math.abs(player!!.currentPosition - 10_000) < 500 })
                waitFor("settings for channel") { focused("播放设置") }; key(KeyEvent.KEYCODE_DPAD_CENTER)
                waitFor("settings before channel") { focused("控制与诊断") }; key(KeyEvent.KEYCODE_DPAD_CENTER)
                waitFor("diagnostic controls shown") { focused("快进步长：10秒") }; choose("本频道播放设置")
                waitFor("channel dialog") { focused("本频道倍速：0.75×") }; choose("本频道全部使用全局设置")
                waitFor("channel override saved") { settings.playbackPreference() == settings.playbackPreference(channel) }
                assertEquals(1.5f, withContext(Dispatchers.Main) { player!!.playbackParameters.speed }, .01f)
                assertEquals(settings.playbackPreference(), settings.playbackPreference(channel))
                key(KeyEvent.KEYCODE_BACK)
                waitFor("settings back from channel") { focused("播放设置") }
                for (shortcut in listOf("清晰度", "字幕", "音轨", "进入Owned channel的频道")) {
                    key(KeyEvent.KEYCODE_DPAD_RIGHT)
                    waitFor("reach $shortcut with hidden seek and queue buttons") { focused(shortcut) }
                }
                assertAutumnPlayerFocusEdges(nodes().single { it.isFocused && it.contentDescription?.toString() == "进入Owned channel的频道" })
                key(KeyEvent.KEYCODE_DPAD_CENTER)
                waitFor("opened creator channel") { openedChannel == channel }
                File(context.filesDir, "youtube-owned-language-737.json").writeText(JSONObject().put("status", "passed").put("defaultCaptionDecoded", true)
                    .put("automaticExcluded", true).put("channelSpeedApplied", true).put("hiddenButtonsKeepSettingsReachable", true)
                    .put("avatarRemainsReachableWithHiddenButtons", true)
                    .put("renewedCaptionIdMatchedByLanguage", true).put("pausePositionAndManualSpeedPreserved", true).put("realCredentialsUsed", false).toString(2))
            }
        } finally { inst.runOnMainSync { activity.finish() }; context.getSharedPreferences("youtube-owned-language-737", 0).edit().clear().commit() }
    }

    @Test fun ownedTimedAutoNextAndQueueEditing() = runBlocking<Unit> {
        val activity = inst.startActivitySync(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
        inst.setInTouchMode(false)
        val settings = YouTubeSettings(context, "youtube-owned-queue-735").apply { saveAutoNext(true) }
        val bytes = withContext(Dispatchers.Default) { ownedVideoFixture(context, 30).readBytes() }
        val queue = androidx.compose.runtime.mutableStateOf(listOf(YouTubeItem("dQw4w9WgXcQ", "队列第一条"), YouTubeItem("9bZkp7q19f0", "队列第二条"), YouTubeItem("M7lc1UVf-VE", "队列第三条")))
        val current = androidx.compose.runtime.mutableStateOf(queue.value.first())
        val deadline = androidx.compose.runtime.mutableLongStateOf(0)
        fun click(label: String) {
            var node = nodes().first { it.text?.toString() == label }
            while (!node.isClickable) node = requireNotNull(node.parent)
            assertTrue(node.performAction(AccessibilityNodeInfo.ACTION_CLICK))
        }
        suspend fun choose(label: String) {
            repeat(40) { if (focused(label)) { key(KeyEvent.KEYCODE_DPAD_CENTER); return }; key(KeyEvent.KEYCODE_DPAD_DOWN) }
            error("Missing queue action: $label")
        }
        try {
            OwnedMediaHttpServer { OwnedMediaHttpServer.Reply(bytes, headers = mapOf("Content-Type" to "video/mp4")) }.use { server ->
                withContext(Dispatchers.Main) { activity.setContent { androidx.tv.material3.MaterialTheme {
                    androidx.compose.runtime.key(current.value.id) {
                        NativeYouTubePlayer(TvPlayback("${server.url}/owned.mp4", videoId = current.value.id), current.value.title,
                            playbackSettings = settings, sleepDeadline = deadline, queue = queue.value,
                            onQueueSelect = { current.value = it }, onQueueChange = { queue.value = it; settings.saveQueue(it, true) }, back = {})
                    }
                } } }
                var first: ExoPlayer? = null
                waitFor("first ready") { withContext(Dispatchers.Main) { first = find(activity.window.decorView)?.player as? ExoPlayer; first?.playbackState == Player.STATE_READY } }
                withContext(Dispatchers.Main) { deadline.longValue = android.os.SystemClock.elapsedRealtime() + 9000; first!!.seekTo(first!!.duration - 700); first!!.play() }
                waitFor("automatic next with active timer") { current.value.id == "9bZkp7q19f0" }
                var next: ExoPlayer? = null
                waitFor("next decoded") { withContext(Dispatchers.Main) { next = find(activity.window.decorView)?.player as? ExoPlayer; next !== first && (next?.videoDecoderCounters?.renderedOutputBufferCount ?: 0) > 2 } }
                waitFor("timer pauses automatic next") { withContext(Dispatchers.Main) { !next!!.playWhenReady && deadline.longValue == 0L } }
                waitFor("pause focus") { focused("播放") }; repeat(2) { key(KeyEvent.KEYCODE_DPAD_RIGHT) }; key(KeyEvent.KEYCODE_DPAD_CENTER)
                waitFor("settings groups") { focused("画面与画质") }; choose("内容与队列")
                waitFor("queue settings") { focused("单个视频循环：关闭") }; choose("待播队列（3）")
                waitFor("queue") { focused("队列第一条") }; key(KeyEvent.KEYCODE_DPAD_DOWN)
                waitFor("down focus") { focused("下移") }; key(KeyEvent.KEYCODE_DPAD_CENTER)
                waitFor("moved row retains focus") { queue.value.map { it.id } == listOf("9bZkp7q19f0", "dQw4w9WgXcQ", "M7lc1UVf-VE") && focused("队列第一条") }
                key(KeyEvent.KEYCODE_DPAD_DOWN); repeat(2) { key(KeyEvent.KEYCODE_DPAD_RIGHT) }
                waitFor("remove focus") { focused("移除") }; key(KeyEvent.KEYCODE_DPAD_CENTER)
                waitFor("remove entry and focus the neighboring row") {
                    queue.value.size == 2 && queue.value.none { it.id == "dQw4w9WgXcQ" } && focused("队列第三条")
                }
                assertTrue(withContext(Dispatchers.Main) { find(activity.window.decorView)?.player === next && !next!!.playWhenReady })
                assertTrue(settings.queueIsManual()); assertEquals(queue.value.map { it.id }, YouTubeSettings(context, "youtube-owned-queue-735").queue().map { it.id })
                click("清空待播队列"); waitFor("clear") { queue.value.isEmpty() }; assertFalse(settings.queueIsManual())
                assertTrue(withContext(Dispatchers.Main) { find(activity.window.decorView)?.player === next })
                waitFor("queue settings after clear") { focused("单个视频循环：关闭") }
                choose("播放后保留队列项目：开启")
                assertFalse(YouTubeSettings(context, "youtube-owned-queue-735").keepPlayed())
                withContext(Dispatchers.Main) {
                    queue.value = listOf(current.value, YouTubeItem("M7lc1UVf-VE", "队列第三条"))
                    next!!.seekTo(next!!.duration - 700); next!!.play()
                }
                waitFor("completed entry removed before auto next") { current.value.id == "M7lc1UVf-VE" && queue.value.map { it.id } == listOf("M7lc1UVf-VE") }
                File(context.filesDir, "youtube-owned-queue-735.json").writeText(JSONObject().put("status", "passed").put("autoNextWithTimer", true)
                    .put("timerPausesNext", true).put("remoteMoveRetainsFocus", true).put("removeEntryKeepsPlayer", true)
                    .put("removeEntryFocusesNextRow", true)
                    .put("clearKeepsPlayer", true).put("manualQueuePersists", true).put("completedEntryRemoval", true).put("realCredentialsUsed", false).toString(2))
            }
        } finally { inst.runOnMainSync { activity.finish() }; context.getSharedPreferences("youtube-owned-queue-735", 0).edit().clear().commit() }
    }

    @Test fun ownedSleepTimerSurvivesVideoSwitchAndExpiresBeforeStart() = runBlocking<Unit> {
        val activity = inst.startActivitySync(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
        val settings = YouTubeSettings(context, "youtube-owned-sleep-734")
        val bytes = withContext(Dispatchers.Default) { ownedVideoFixture(context, 30).readBytes() }
        val deadline = androidx.compose.runtime.mutableLongStateOf(0)
        val selected = androidx.compose.runtime.mutableIntStateOf(0)
        try {
            OwnedMediaHttpServer { OwnedMediaHttpServer.Reply(bytes, headers = mapOf("Content-Type" to "video/mp4")) }.use { server ->
                withContext(Dispatchers.Main) { activity.setContent { androidx.tv.material3.MaterialTheme {
                    androidx.compose.runtime.key(selected.intValue) {
                        NativeYouTubePlayer(TvPlayback("${server.url}/owned.mp4", videoId = if (selected.intValue == 0) "dQw4w9WgXcQ" else "9bZkp7q19f0"),
                            "会话定时自有样片", playbackSettings = settings, sleepDeadline = deadline, back = {})
                    }
                } } }
                suspend fun playerReady(): ExoPlayer {
                    var player: ExoPlayer? = null
                    waitFor("owned ready") { withContext(Dispatchers.Main) { player = find(activity.window.decorView)?.player as? ExoPlayer; player?.playbackState == Player.STATE_READY } }
                    return requireNotNull(player)
                }
                val first = playerReady()
                withContext(Dispatchers.Main) { deadline.longValue = android.os.SystemClock.elapsedRealtime() + 6000; selected.intValue = 1 }
                var second: ExoPlayer? = null
                waitFor("new player") { withContext(Dispatchers.Main) { second = find(activity.window.decorView)?.player as? ExoPlayer; second != null && second !== first && second?.playbackState == Player.STATE_READY } }
                val next = requireNotNull(second)
                waitFor("timer pauses next video") { withContext(Dispatchers.Main) { !next.playWhenReady && deadline.longValue == 0L } }
                val position = withContext(Dispatchers.Main) { next.currentPosition }; delay(1000)
                assertTrue(withContext(Dispatchers.Main) { kotlin.math.abs(next.currentPosition - position) < 300 })
                withContext(Dispatchers.Main) { deadline.longValue = android.os.SystemClock.elapsedRealtime() - 1; selected.intValue = 2 }
                waitFor("expired new player") { withContext(Dispatchers.Main) { val p = find(activity.window.decorView)?.player as? ExoPlayer; p != null && p !== next && p.playbackState == Player.STATE_READY && !p.playWhenReady } }
                File(context.filesDir, "youtube-owned-sleep-734.json").writeText(JSONObject().put("status", "passed")
                    .put("survivesVideoSwitch", true).put("pausesNextVideo", true).put("expiredTimerPreventsAutoplay", true).put("realCredentialsUsed", false).toString(2))
            }
        } finally { inst.runOnMainSync { activity.finish() }; context.getSharedPreferences("youtube-owned-sleep-734", 0).edit().clear().commit() }
    }

    @Test fun signedLiveAndShortsDecodeActualAudioVideo() = runBlocking<Unit> {
        assumeTrue(InstrumentationRegistry.getArguments().getString("youtubeSignedPlaybackProbe") == "true")
        val activity = inst.startActivitySync(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
        val liveOnly = InstrumentationRegistry.getArguments().getString("youtubeLiveOnly") == "true"
        val proof = JSONObject().put("signedUrlsExported", false).put("status", "running")
            .put("versionName", context.packageManager.getPackageInfo(context.packageName, 0).versionName)
        File(context.filesDir, "youtube-category-playback-733.json").writeText(proof.toString(2))
        try {
            YouTubeDeviceAuth(YouTubeAccountStore(context)).use { auth -> YouTubeTvProvider(context).use { provider ->
                for (section in if (liveOnly) listOf("直播") else listOf("短视频", "直播")) {
                    val fixedLive = if (section == "直播") InstrumentationRegistry.getArguments().getString("youtubeLiveVideoId")?.let {
                        require(it.matches(Regex("[A-Za-z0-9_-]{11}"))); it
                    } else null
                    val page = if (fixedLive == null) provider.category(section, accessToken = auth.accessToken()) else YouTubePage(listOf(YouTubeItem(fixedLive, "Public long-play sample")), "")
                    assertTrue("Empty category", page.items.isNotEmpty())
                    val entry = JSONObject(); proof.put(section, entry)
                    entry.put("sampleVideoId", page.items.first().id)
                    val lastHttpFailure = java.util.concurrent.atomic.AtomicReference<JSONObject>()
                    val lastHttpResponse = java.util.concurrent.atomic.AtomicReference<JSONObject>()
                    val responsesByItag = java.util.concurrent.ConcurrentHashMap<Int, JSONObject>()
                    var diagnosticPlayer: ExoPlayer? = null
                    val diagnosticHistory = java.util.ArrayDeque<JSONObject>()
                    class BodyRead(val code: Int, val sequence: Long, val length: Long) {
                        private var bytes = 0L; private var eof = false; private var closed = false
                        private var reading = false; private var failed = false
                        private var readAt = 0L; private var readStartedAt = 0L; private var readerThread = -1L
                        @Synchronized fun beginRead() {
                            reading = true; readStartedAt = android.os.SystemClock.elapsedRealtime(); readerThread = Thread.currentThread().id
                        }
                        @Synchronized fun endRead(count: Long?, failure: Boolean = false) {
                            reading = false; readAt = android.os.SystemClock.elapsedRealtime(); failed = failed || failure
                            if (count != null && count > 0) bytes += count
                            if (count == -1L) eof = true
                        }
                        @Synchronized fun close() { closed = true }
                        @Synchronized fun snapshot(itag: Int): JSONObject = JSONObject().put("itag", itag).put("code", code)
                            .put("sequence", sequence).put("contentLength", length).put("bytesRead", bytes)
                            .put("eof", eof).put("closed", closed).put("readInProgress", reading).put("readFailed", failed)
                            .put("bodyComplete", eof || length >= 0 && bytes >= length)
                            .put("readerThreadId", readerThread).put("lastReadElapsedMs", readAt).put("readStartedElapsedMs", readStartedAt)
                    }
                    val bodiesByItag = java.util.concurrent.ConcurrentHashMap<Int, BodyRead>()
                    val observedHttp = provider.mediaHttp().newBuilder().addInterceptor { chain ->
                        val request = chain.request(); val response = chain.proceed(request)
                        val responseRecord = JSONObject().put("code", response.code)
                            .put("sequence", request.url.queryParameter("sq")?.toLongOrNull() ?: -1)
                            .put("head", response.header("X-Head-Seqnum")?.toLongOrNull() ?: -1)
                            .put("receivedAtElapsedMs", android.os.SystemClock.elapsedRealtime())
                        lastHttpResponse.set(responseRecord)
                        val itag = request.url.queryParameter("itag")?.toIntOrNull()
                            ?: Regex("/itag/(\\d+)").find(request.url.encodedPath)?.groupValues?.get(1)?.toIntOrNull() ?: -1
                        responsesByItag[itag] = JSONObject(responseRecord.toString()).put("itag", itag)
                        if (response.code >= 400) lastHttpFailure.set(JSONObject().put("status", response.code)
                            .put("sequence", request.url.queryParameter("sq")?.toLongOrNull()
                                ?: Regex("/sq/(\\d+)").find(request.url.encodedPath)?.groupValues?.get(1)?.toLongOrNull() ?: -1)
                            .put("head", response.header("X-Head-Seqnum")?.toLongOrNull() ?: -1)
                            .put("hasRange", request.header("Range") != null)
                            .put("isGoogleMedia", request.url.host.endsWith(".googlevideo.com")))
                        val body = response.body
                        val bodyRead = if (itag >= 0 && body != null && response.isSuccessful && response.code != 204 &&
                            (request.url.host == "googlevideo.com" || request.url.host.endsWith(".googlevideo.com"))) synchronized(bodiesByItag) {
                            if (bodiesByItag.containsKey(itag) || bodiesByItag.size < 4)
                                BodyRead(response.code, responseRecord.optLong("sequence", -1), body.contentLength()).also { bodiesByItag[itag] = it }
                            else null
                        } else null
                        if (bodyRead == null || body == null) response else {
                            val observedSource = object : okio.ForwardingSource(body.source()) {
                                override fun read(sink: okio.Buffer, byteCount: Long): Long {
                                    bodyRead.beginRead()
                                    return try { super.read(sink, byteCount).also { bodyRead.endRead(it) } }
                                    catch (failure: Exception) { bodyRead.endRead(null, failure = true); throw failure }
                                }
                                override fun close() { try { super.close() } finally { bodyRead.close() } }
                            }.buffer()
                            response.newBuilder().body(object : okhttp3.ResponseBody() {
                                override fun contentType() = body.contentType()
                                override fun contentLength() = body.contentLength()
                                override fun source() = observedSource
                            }).build()
                        }
                    }.build()
                    var diagnosticAt = -5000L
                    suspend fun captureDiagnostics(force: Boolean = false) {
                        val now = android.os.SystemClock.elapsedRealtime()
                        if (!force && now - diagnosticAt < 5000) return
                        diagnosticAt = now
                        val runtime = Runtime.getRuntime()
                        entry.put("diagnosticElapsedMs", now).put("heapMaxBytes", runtime.maxMemory())
                            .put("heapTotalBytes", runtime.totalMemory()).put("heapFreeBytes", runtime.freeMemory())
                            .put("httpBodiesByItag", org.json.JSONArray(bodiesByItag.entries.sortedBy { it.key }.take(4).map { it.value.snapshot(it.key) }))
                        val threads = Thread.getAllStackTraces().entries.filter { (thread, _) ->
                            thread.name.startsWith("ExoPlayer:") || thread.name.startsWith("Loader:")
                        }.sortedWith(compareBy<Map.Entry<Thread, Array<StackTraceElement>>> {
                            if (it.key.name.contains("Loader")) 0 else 1
                        }.thenBy { it.key.id }).take(4)
                        entry.put("loaderThreads", org.json.JSONArray(threads.map { (thread, frames) ->
                            JSONObject().put("id", thread.id).put("kind", if (thread.name.contains("Loader")) "loader" else "player")
                                .put("state", thread.state.name).put("frames", org.json.JSONArray(frames.take(8).map { frame ->
                                    val name = frame.className.takeIf { it.matches(Regex("[A-Za-z0-9_.$]{1,180}")) } ?: "omitted"
                                    val method = frame.methodName.takeIf { it.matches(Regex("[A-Za-z0-9_$<>-]{1,120}")) } ?: "omitted"
                                    "$name#$method:${frame.lineNumber}"
                                }))
                        }))
                        val scheduling = playerSchedulerSnapshot(diagnosticPlayer)
                        entry.put("schedulerSnapshot", scheduling)
                        val snapshot = JSONObject().put("elapsedMs", now).put("scheduler", scheduling)
                        for (key in listOf("heapMaxBytes", "heapTotalBytes", "heapFreeBytes", "httpBodiesByItag", "loaderThreads"))
                            snapshot.put(key, entry.get(key))
                        diagnosticHistory.addLast(snapshot)
                        while (diagnosticHistory.size > 16) diagnosticHistory.removeFirst()
                        entry.put("diagnosticHistory", org.json.JSONArray(diagnosticHistory.toList()))
                    }
                    try {
                        val media = provider.playback(page.items.first().id, auth.accessToken(), 360)
                        entry.put("manifest", media.mime.contains("mpegURL", true) || media.mime.contains("dash"))
                            .put("hasManifestOption", media.options.any { it.id == "manifest" }).put("sabr", media.video.startsWith("sabr:")).put("separateAudio", media.audio.isNotBlank()).put("declaredLive", media.live)
                        if (section == "直播") assertTrue("Expected current live broadcast", media.live)
                        if (section == "直播" && InstrumentationRegistry.getArguments().getString("youtubeLiveHeaderProbe") == "true") {
                            for ((label, url) in listOf("videoHead" to media.video, "audioHead" to media.audio)) if (url.startsWith("https://")) {
                                provider.mediaHttp().newCall(okhttp3.Request.Builder().url(url).head().build()).execute().use { response ->
                                    entry.put(label, JSONObject().put("code", response.code)
                                        .put("headSequence", response.header("X-Head-Seqnum")?.toLongOrNull() ?: -1)
                                        .put("sequence", response.header("X-Sequence-Num")?.toLongOrNull() ?: -1)
                                        .put("length", response.header("Content-Length")?.toLongOrNull() ?: -1))
                                }
                            }
                        }
                        withContext(Dispatchers.Main) { activity.setContent { androidx.tv.material3.MaterialTheme {
                            NativeYouTubePlayer(media, "Public category playback", switchCurrentQuality = { value, option -> provider.selectQuality(option, value.options, value.sabr) }, playbackSettings = YouTubeSettings(context, "youtube-owned-category-733"), mediaHttp = observedHttp, back = {})
                        } } }
                        var player: ExoPlayer? = null
                        withTimeout(60000) { while (!withContext(Dispatchers.Main) {
                            player = find(activity.window.decorView)?.player as? ExoPlayer
                            diagnosticPlayer = player
                            entry.put("playbackState", player?.playbackState ?: -1).put("videoFrames", player?.videoDecoderCounters?.renderedOutputBufferCount ?: 0).put("audioBuffers", player?.audioDecoderCounters?.renderedOutputBufferCount ?: 0).put("positionMs", player?.currentPosition ?: 0).put("bufferedMs", player?.totalBufferedDuration ?: 0)
                            player?.playerError?.let { error(it.errorCodeName) }
                            (player?.videoDecoderCounters?.renderedOutputBufferCount ?: 0) > 15 && (player?.audioDecoderCounters?.renderedOutputBufferCount ?: 0) > 5
                        }) delay(200) }
                        if (section == "直播") {
                            val before = withContext(Dispatchers.Main) { player!!.currentPosition }; val began = System.nanoTime()
                            val targetMs = InstrumentationRegistry.getArguments().getString("youtubeLiveDurationMs")?.toLongOrNull()?.coerceIn(15000, 1800000) ?: 15000L
                            val stallMs = InstrumentationRegistry.getArguments().getString("youtubeLiveStallProbeMs")?.toLongOrNull()?.coerceIn(30000, 60000) ?: 30000L
                            val slidingWindow = media.mime.contains("mpegURL", true) || media.mime.contains("dash", true)
                            var lastVideo = -1; var lastAudio = -1
                            var videoProgressAt = System.nanoTime(); var audioProgressAt = videoProgressAt
                            entry.put("advanceTargetMs", targetMs)
                            try { withTimeout(targetMs + 60_000) { while (true) {
                                captureDiagnostics()
                                val done = withContext(Dispatchers.Main) {
                                    player!!.playerError?.let { failure ->
                                        var cause: Throwable? = failure
                                        repeat(10) {
                                            if (cause is androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException) {
                                                val response = cause as androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException
                                                entry.put("httpStatus", response.responseCode)
                                                // Numeric public sequence only; never include a signed request URI.
                                                val uri = response.dataSpec.uri
                                                entry.put("failedSequence", uri.getQueryParameter("sq")?.toLongOrNull() ?: -1)
                                            }
                                            cause = cause?.cause
                                        }
                                        error(failure.errorCodeName)
                                    }
                                    player!!.videoDecoderCounters?.ensureUpdated(); player!!.audioDecoderCounters?.ensureUpdated()
                                    val videoFrames = player!!.videoDecoderCounters?.renderedOutputBufferCount ?: 0
                                    val audioBuffers = player!!.audioDecoderCounters?.renderedOutputBufferCount ?: 0
                                    val now = System.nanoTime()
                                    if (videoFrames != lastVideo) { lastVideo = videoFrames; videoProgressAt = now }
                                    if (audioBuffers != lastAudio) { lastAudio = audioBuffers; audioProgressAt = now }
                                    entry.put("lastPositionMs", player!!.currentPosition).put("lastState", player!!.playbackState)
                                        .put("bufferedPositionMs", player!!.bufferedPosition).put("totalBufferedDurationMs", player!!.totalBufferedDuration)
                                        .put("isLoading", player!!.isLoading)
                                        .put("longVideoFrames", player!!.videoDecoderCounters?.renderedOutputBufferCount ?: 0)
                                        .put("longAudioBuffers", player!!.audioDecoderCounters?.renderedOutputBufferCount ?: 0)
                                        .put("advanceWallMs", (System.nanoTime() - began) / 1_000_000)
                                    entry.put("slidingWindow", slidingWindow)
                                    check((now - videoProgressAt) / 1_000_000 < stallMs) { "Live video decoder stalled beyond diagnostic threshold" }
                                    check((now - audioProgressAt) / 1_000_000 < stallMs) { "Live audio decoder stalled beyond diagnostic threshold" }
                                    (slidingWindow || player!!.currentPosition > before + targetMs) && (System.nanoTime() - began) / 1_000_000 >= targetMs
                                }
                                File(context.filesDir, "youtube-category-playback-733.json").writeText(proof.toString(2))
                                if (done) break
                                delay(if (targetMs > 60_000) 5000 else 200)
                            } } }
                            finally { entry.put("lastPositionMs", withContext(Dispatchers.Main) { player!!.currentPosition }).put("lastState", withContext(Dispatchers.Main) { player!!.playbackState }).put("advanceWallMs", (System.nanoTime() - began) / 1000000) }
                            entry.put("liveAdvancedFiveSeconds", true)
                            if (!withContext(Dispatchers.Main) { player!!.isCurrentMediaItemSeekable }) {
                                key(KeyEvent.KEYCODE_MEDIA_PAUSE); waitFor("live play focus") { focused("播放") }
                                key(KeyEvent.KEYCODE_DPAD_RIGHT); waitFor("live settings reachable") { focused("播放设置") }
                                entry.put("liveUnseekableSettingsReachable", true)
                                val selectedHeight = media.options.firstOrNull { it.id == media.selectedId }?.height
                                val target = media.options.filter { it.height in 144..720 && it.height != selectedHeight && it.codecs.startsWith("avc") && supportedTvQuality(it, context) }.minByOrNull { it.height }
                                assertNotNull("No alternate live format", target)
                                key(KeyEvent.KEYCODE_DPAD_CENTER)
                                waitFor("live quality setting") { nodes().any { it.isFocused && label(it).startsWith("清晰度：") } }
                                key(KeyEvent.KEYCODE_DPAD_CENTER)
                                waitFor("live quality options") { nodes().any { it.isFocused && label(it) in media.options.map { o -> o.label } } }
                                repeat(20) { if (!focused(target!!.label)) key(KeyEvent.KEYCODE_DPAD_DOWN) }
                                assertTrue("Live format cannot be focused", focused(target!!.label)); key(KeyEvent.KEYCODE_DPAD_CENTER)
                                entry.put("liveQualityTargetHeight", target.height)
                                withTimeout(45000) { while (!nodes().any { it.text?.toString() == "已切换至 " + target.label }) {
                                    entry.put("qualityHeight", withContext(Dispatchers.Main) { player!!.videoSize.height })
                                        .put("qualityState", withContext(Dispatchers.Main) { player!!.playbackState })
                                        .put("qualityPositionMs", withContext(Dispatchers.Main) { player!!.currentPosition })
                                        .put("qualityFrames", withContext(Dispatchers.Main) { player!!.videoDecoderCounters?.renderedOutputBufferCount ?: 0 })
                                    val failure = nodes().any { it.text?.toString()?.startsWith("切换未成功") == true || it.text?.toString()?.startsWith("该画质响应超时") == true }
                                    if (failure) { entry.put("qualityFailedNotice", true); error("Live quality rolled back") }
                                    delay(100)
                                } }
                                assertFalse(withContext(Dispatchers.Main) { player!!.playWhenReady })
                                assertEquals(target.height, withContext(Dispatchers.Main) { player!!.videoSize.height })
                                val pausedPosition = withContext(Dispatchers.Main) { player!!.currentPosition }
                                if (media.mime == "video/mp4") assertTrue("Live format retained stale VOD offset", pausedPosition < 2000)
                                entry.put("liveQualityPausedPositionMs", pausedPosition)
                                key(KeyEvent.KEYCODE_MEDIA_PLAY)
                                withTimeout(30000) { while (!withContext(Dispatchers.Main) { player!!.currentPosition > 3000 }) delay(200) }
                                entry.put("liveQualityHeight", target.height).put("liveQualityPausePreserved", true).put("liveQualityPlaybackAdvanced", true)
                            }
                        }
                        entry.put("decoded", true).put("live", withContext(Dispatchers.Main) { player!!.isCurrentMediaItemLive })
                            .put("videoFrames", withContext(Dispatchers.Main) { player!!.videoDecoderCounters!!.renderedOutputBufferCount })
                            .put("audioBuffers", withContext(Dispatchers.Main) { player!!.audioDecoderCounters!!.renderedOutputBufferCount })
                        withContext(Dispatchers.Main) { activity.setContent { } }; delay(300)
                    } catch (e: Exception) { entry.put("decoded", false).put("failureType", e.javaClass.simpleName)
                        lastHttpFailure.get()?.let { entry.put("lastHttpFailure", it) }
                        lastHttpResponse.get()?.let { entry.put("lastHttpResponse", it).put("httpResponseAgeMs", android.os.SystemClock.elapsedRealtime() - it.optLong("receivedAtElapsedMs")) }
                        entry.put("httpByItag", org.json.JSONArray(responsesByItag.values.map { value -> JSONObject(value.toString()).put("ageMs", android.os.SystemClock.elapsedRealtime() - value.optLong("receivedAtElapsedMs")) }))
                        throw e }
                    finally {
                        try { captureDiagnostics(force = true) }
                        catch (failure: Exception) { entry.put("diagnosticFailureType", failure.javaClass.simpleName) }
                        finally { File(context.filesDir, "youtube-category-playback-733.json").writeText(proof.toString(2)) }
                    }
                }
            } }
        } finally {
            proof.put("status", if ((liveOnly || proof.optJSONObject("短视频")?.optBoolean("decoded") == true) && proof.optJSONObject("直播")?.optBoolean("decoded") == true) "passed" else "failed")
            File(context.filesDir, "youtube-category-playback-733.json").writeText(proof.toString(2))
            inst.runOnMainSync { activity.finish() }; context.getSharedPreferences("youtube-owned-category-733", 0).edit().clear().commit()
        }
    }

    @Test fun signedAudioSwitchProducesDecodedSound() = runBlocking<Unit> {
        assumeTrue(InstrumentationRegistry.getArguments().getString("youtubeSignedPlaybackProbe") == "true")
        val activity = inst.startActivitySync(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
        inst.setInTouchMode(false)
        val settings = YouTubeSettings(context, "youtube-owned-audio-729")
        suspend fun selectSetting(prefix: String) {
            var moves = 0
            fun selected() = nodes().any { it.isFocused && label(it).startsWith(prefix) }
            while (!selected() && moves++ < 24) key(KeyEvent.KEYCODE_DPAD_DOWN)
            assertTrue("Requested settings entry is not focused", selected())
            key(KeyEvent.KEYCODE_DPAD_CENTER)
        }
        File(context.filesDir, "youtube-audio-switch-729.json").writeText(JSONObject().put("status", "running").put("signedUrlsExported", false).toString(2))
        try {
            YouTubeDeviceAuth(YouTubeAccountStore(context)).use { auth -> YouTubeTvProvider(context).use { provider ->
                val item = provider.page("HOW DOES A SPACESUIT WORK").items.first { it.kind == "video" && it.title.contains("How does a Spacesuit work", true) }
                val media = provider.playback(item.id, auth.accessToken(), 360)
                val defaultAudio = media.audioOptions.first()
                val track = media.audioOptions.firstOrNull { it.language.isNotBlank() && it.language != defaultAudio.language } ?: defaultAudio
                var player: ExoPlayer? = null
                withContext(Dispatchers.Main) { activity.setContent { androidx.tv.material3.MaterialTheme {
                    NativeYouTubePlayer(media, item.title, playbackSettings = settings, mediaHttp = provider.mediaHttp(), startPaused = true,
                        switchAudio = { value, audio -> provider.selectAudio(value, audio) },
                        refreshPlayback = { provider.playback(item.id, auth.accessToken(), 360) }, back = {})
                } } }
                waitFor("Audio test ready") { withContext(Dispatchers.Main) { player = find(activity.window.decorView)?.player as? ExoPlayer; player?.playbackState == Player.STATE_READY } }
                waitFor("Audio test focus") { focused("播放") }
                waitFor("Audio seek controls enabled") { nodes().any { it.isClickable && label(it) == "快进10秒" && it.isEnabled } }
                repeat(2) { key(KeyEvent.KEYCODE_DPAD_RIGHT) }; key(KeyEvent.KEYCODE_DPAD_CENTER)
                waitFor("Audio settings initial focus") { nodes().any { it.isFocused && label(it).startsWith("清晰度：") } }
                selectSetting("音轨：")
                waitFor("Audio option focus") { focused(defaultAudio.label + if (defaultAudio.language.isBlank()) "" else " · ${defaultAudio.language}") }
                val audioLabel = track.label + if (track.language.isBlank()) "" else " · ${track.language}"
                repeat(70) { if (!focused(audioLabel)) key(KeyEvent.KEYCODE_DPAD_DOWN) }
                assertTrue("Requested audio language cannot be selected", focused(audioLabel))
                key(KeyEvent.KEYCODE_DPAD_CENTER)
                withTimeout(50_000) { while (!nodes().any { it.text?.toString() == "音轨 已应用" }) delay(100) }
                assertFalse(withContext(Dispatchers.Main) { player!!.playWhenReady })
                key(KeyEvent.KEYCODE_MEDIA_PLAY)
                withTimeout(25_000) { while (!withContext(Dispatchers.Main) { player!!.audioFormat != null && (player!!.audioDecoderCounters?.renderedOutputBufferCount ?: 0) > 10 && player!!.currentPosition > 1000 }) delay(100) }
                var onlineCaption = false
                media.captions.firstOrNull()?.let { caption ->
                    key(KeyEvent.KEYCODE_MEDIA_PAUSE)
                    waitFor("Caption pause focus") { focused("播放") }
                    repeat(2) { key(KeyEvent.KEYCODE_DPAD_RIGHT) }
                    waitFor("Audio settings restored") { focused("播放设置") }
                    key(KeyEvent.KEYCODE_DPAD_CENTER)
                    waitFor("Caption settings initial focus") { nodes().any { it.isFocused && label(it).startsWith("清晰度：") } }
                    selectSetting("字幕：")
                    waitFor("Caption off focus") { focused("关闭字幕") }
                    key(KeyEvent.KEYCODE_DPAD_DOWN)
                    waitFor("Real caption language") { focused(caption.label) }
                    key(KeyEvent.KEYCODE_DPAD_CENTER)
                    withTimeout(45_000) { while (!nodes().any { it.text?.toString() == "字幕 已应用" }) delay(100) }
                    key(KeyEvent.KEYCODE_MEDIA_PLAY)
                    withTimeout(25_000) { while (!withContext(Dispatchers.Main) { player!!.currentCues.cues.isNotEmpty() }) delay(100) }
                    onlineCaption = true
                }
                key(KeyEvent.KEYCODE_MEDIA_PAUSE)
                waitFor("Audio refresh pause focus") { focused("播放") }
                val checkpoint = withContext(Dispatchers.Main) { player!!.currentPosition }
                repeat(2) { key(KeyEvent.KEYCODE_DPAD_RIGHT) }
                waitFor("Audio refresh settings focus") { focused("播放设置") }; key(KeyEvent.KEYCODE_DPAD_CENTER)
                waitFor("Audio refresh menu") { nodes().any { it.isFocused && label(it).startsWith("清晰度：") } }
                repeat(35) { if (!focused("重新解析播放地址")) key(KeyEvent.KEYCODE_DPAD_DOWN) }
                assertTrue(focused("重新解析播放地址")); key(KeyEvent.KEYCODE_DPAD_CENTER)
                withTimeout(45_000) { while (!nodes().any { it.text?.toString() == "重新解析 已应用" }) delay(100) }
                assertFalse(withContext(Dispatchers.Main) { player!!.playWhenReady })
                assertTrue(withContext(Dispatchers.Main) { kotlin.math.abs(player!!.currentPosition - checkpoint) < 700 })
                key(KeyEvent.KEYCODE_DPAD_CENTER)
                waitFor("Refreshed audio settings") { nodes().any { it.isFocused && label(it).startsWith("清晰度：") } }
                repeat(12) { if (!nodes().any { it.isFocused && label(it).startsWith("音轨：") }) key(KeyEvent.KEYCODE_DPAD_DOWN) }
                val refreshedAudio = nodes().firstOrNull { it.isFocused && label(it).startsWith("音轨：") }
                assertNotNull(refreshedAudio)
                assertEquals("Refreshed playback must retain the selected voice", track.label.substringBefore(" · "), label(requireNotNull(refreshedAudio)).substringAfter("音轨：").substringBefore(" · "))
                key(KeyEvent.KEYCODE_BACK); key(KeyEvent.KEYCODE_MEDIA_PLAY)
                withTimeout(25_000) { while (!withContext(Dispatchers.Main) { (player!!.audioDecoderCounters?.renderedOutputBufferCount ?: 0) > 5 }) delay(100) }
                File(context.filesDir, "youtube-audio-switch-729.json").writeText(JSONObject().put("status", "passed")
                    .put("availableAudioFormats", media.audioOptions.size).put("availableCaptionTracks", media.captions.size)
                    .put("onlineCaptionDecoded", onlineCaption)
                    .put("differentAudioLanguageSelected", track.language != defaultAudio.language)
                    .put("audioSurvivesFreshPlaybackResponse", true).put("refreshPreservesPauseAndPosition", true)
                    .put("refreshedAudioLabelMatched", true).put("selectedLanguage", track.language)
                    .put("pausedStatePreserved", true).put("decodedAudioBuffers", withContext(Dispatchers.Main) { player!!.audioDecoderCounters!!.renderedOutputBufferCount })
                    .put("signedUrlsExported", false).toString(2))
            } }
        } finally { inst.runOnMainSync { activity.finish() }; context.getSharedPreferences("youtube-owned-audio-729", 0).edit().clear().commit() }
    }
    @Test fun signedCreatorAvatarOpensMatchingChannel() = runBlocking<Unit> {
        assumeTrue(InstrumentationRegistry.getArguments().getString("youtubeSignedPlaybackProbe") == "true")
        val activity = inst.startActivitySync(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
        inst.setInTouchMode(false)
        val settings = YouTubeSettings(context, "youtube-owned-creator-729")
        val proof = JSONObject().put("status", "running").put("credentialsExported", false)
        var selected = ""; var avatarFetched = false
        try {
            YouTubeDeviceAuth(YouTubeAccountStore(context)).use { auth -> YouTubeTvProvider(context).use { provider ->
                val item = provider.page("HOW DOES A SPACESUIT WORK").items.first { it.kind == "video" && it.title.contains("How does a Spacesuit work", true) }
                val media = provider.playback(item.id, auth.accessToken(), 360)
                assertTrue(media.channelId.matches(Regex("UC[A-Za-z0-9_-]{22}")))
                withContext(Dispatchers.Main) { activity.setContent { androidx.tv.material3.MaterialTheme {
                    NativeYouTubePlayer(media, item.title, playbackSettings = settings, mediaHttp = provider.mediaHttp(),
                        loadChannelAvatar = { id -> provider.channelAvatar(id, auth.accessToken()).also { avatarFetched = it.isNotBlank() } },
                        onOpenChannel = { selected = it }, back = {})
                } } }
                waitFor("Public creator avatar") { avatarFetched }
                // Media pause keeps controls visible while the remote reaches the fixed right-hand avatar.
                key(KeyEvent.KEYCODE_MEDIA_PAUSE)
                waitFor("Creator public player") { nodes().any { it.text?.toString() == item.title } }
                inst.uiAutomation.takeScreenshot()?.let { screenshot ->
                    File(context.filesDir, "youtube-creator-controls-729.png").outputStream().use { screenshot.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }; screenshot.recycle()
                }
                val creatorLabel = "进入${media.channelTitle.ifBlank { "视频博主" }}的频道"
                waitFor("Creator control visible") { nodes().any { it.contentDescription?.toString()?.contains(creatorLabel) == true } }
                repeat(10) {
                    if (selected.isBlank()) {
                        if (nodes().any { node -> node.isFocused && generateSequence(node) { it.parent }.take(5).any { it.contentDescription?.toString()?.contains(creatorLabel) == true } }) key(KeyEvent.KEYCODE_DPAD_CENTER)
                        else key(KeyEvent.KEYCODE_DPAD_RIGHT)
                    }
                }
                if (selected.isBlank()) key(KeyEvent.KEYCODE_DPAD_CENTER)
                inst.uiAutomation.takeScreenshot()?.let { screenshot ->
                    File(context.filesDir, "youtube-creator-controls-focused-729.png").outputStream().use { screenshot.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }; screenshot.recycle()
                }
                assertEquals("Focused control: ${nodes().filter { it.isFocused }.joinToString { label(it) + it.contentDescription?.toString().orEmpty() }}", media.channelId, selected)
                val page = provider.channelVideos(selected, "", auth.accessToken())
                assertTrue("Creator page contains no videos", page.items.any { it.kind == "video" })
                assertTrue(page.items.all { it.channelId == selected })
                proof.put("avatarFetched", true).put("remoteCreatorAction", true).put("matchingChannel", true)
                    .put("channelVideoCount", page.items.count { it.kind == "video" }).put("status", "passed")
                File(context.filesDir, "youtube-creator-channel-729.json").writeText(proof.toString(2))
            } }
        } finally {
            inst.runOnMainSync { activity.finish() }
            context.getSharedPreferences("youtube-owned-creator-729", 0).edit().clear().commit()
        }
    }
    @Test fun ownedSubtitlesResumeQueueAndConfigurableControls() = runBlocking<Unit> {
        val activity = inst.startActivitySync(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
        inst.setInTouchMode(false)
        val settings = YouTubeSettings(context, "youtube-owned-extras-729")
        settings.saveAutoNext(true)
        val bytes = withContext(Dispatchers.Default) { ownedVideoFixture(context, 30).readBytes() }
        var player: ExoPlayer? = null; var chosen = ""; var reparses = 0
        val proof = JSONObject().put("status", "running").put("realCredentialsUsed", false)
        suspend fun choose(text: String) {
            repeat(45) {
                if (focused(text)) { key(KeyEvent.KEYCODE_DPAD_CENTER); return }
                key(KeyEvent.KEYCODE_DPAD_DOWN)
            }
            error("Remote action unavailable: $text; focused=${nodes().filter { it.isFocused }.joinToString { label(it) }}")
        }
        suspend fun settingsMenu() { waitFor("Settings return") { focused("播放设置") }; key(KeyEvent.KEYCODE_DPAD_CENTER) }
        try {
            OwnedMediaHttpServer { request ->
                if (request.path.startsWith("/subtitle")) OwnedMediaHttpServer.Reply("WEBVTT\n\n00:00.000 --> 00:29.000\nOwned subtitles\n".toByteArray(), headers = mapOf("Content-Type" to "text/vtt"))
                else OwnedMediaHttpServer.Reply(bytes, headers = mapOf("Content-Type" to "video/mp4"))
            }.use { server ->
                val media = TvPlayback("${server.url}/owned.mp4", videoId = "dQw4w9WgXcQ", captions = listOf(TvCaption("owned", "自有测试字幕", "en", "${server.url}/subtitle.vtt")),
                    chapters = listOf(TvChapter(0, "开始"), TvChapter(15_000, "中段")), description = "自有样片说明")
                val queue = listOf(YouTubeItem(media.videoId, "第一条", "", "", ""), YouTubeItem("9bZkp7q19f0", "第二条", "", "", ""))
                settings.saveQueue(queue)
                withContext(Dispatchers.Main) { activity.setContent { androidx.tv.material3.MaterialTheme {
                    NativeYouTubePlayer(media, "自有增强控制样本", playbackSettings = settings, initialPosition = 12_000, startPaused = true,
                        queue = queue, onQueueSelect = { chosen = it.id }, refreshPlayback = { reparses++; media }, back = {})
                } } }
                waitFor("Paused resume") { withContext(Dispatchers.Main) { player = find(activity.window.decorView)?.player as? ExoPlayer; player?.playbackState == Player.STATE_READY && player!!.currentPosition >= 11_900 && !player!!.playWhenReady } }
                assertTrue(settings.queue().map { it.id } == queue.map { it.id })
                waitFor("Owned player visible") { nodes().any { it.text?.toString() == "自有增强控制样本" } }
                waitFor("Initial resume focus") { focused("播放") }
                waitFor("Resume seek controls enabled") { nodes().any { it.isClickable && label(it) == "快进10秒" && it.isEnabled } }
                repeat(2) { key(KeyEvent.KEYCODE_DPAD_RIGHT) }; key(KeyEvent.KEYCODE_DPAD_CENTER)
                waitFor("Settings open for captions") { focused("清晰度：来源默认") }
                choose("字幕：关闭"); choose("自有测试字幕")
                waitFor("Real WebVTT cues") { withContext(Dispatchers.Main) { player!!.currentCues.cues.any { it.text?.contains("Owned subtitles") == true } } }
                assertFalse(withContext(Dispatchers.Main) { player!!.playWhenReady })
                proof.put("webVttDecoded", true).put("subtitleSwitchRetainsPauseAndPosition", true)
                settingsMenu(); choose("快进步长：10秒"); choose("30秒")
                assertEquals(30, settings.seekSeconds())
                choose("自动隐藏：4秒"); choose("保持显示")
                assertEquals(0, settings.hideSeconds())
                choose("字幕大小：22sp"); choose("32sp")
                assertEquals(32, settings.subtitleSize())
                choose("重新解析播放地址")
                waitFor("Refreshed source") { reparses == 1 && withContext(Dispatchers.Main) { player!!.playbackState == Player.STATE_READY && !player!!.playWhenReady && player!!.currentPosition >= 11_900 } }
                settingsMenu(); choose("章节（2）"); choose("0:15 中段")
                waitFor("Chapter seek") { withContext(Dispatchers.Main) { player!!.currentPosition >= 14_900 } }
                delay(5500)
                assertTrue(YouTubeSettings(context, "youtube-owned-extras-729").resumePosition(media.videoId) >= 14_900)
                key(KeyEvent.KEYCODE_MEDIA_NEXT)
                waitFor("Next queue item") { chosen == queue[1].id }
                chosen = ""
                withContext(Dispatchers.Main) { player!!.seekTo(player!!.duration - 900); player!!.play() }
                waitFor("Automatic next after end") { chosen == queue[1].id }
                proof.put("pausedResume", true).put("persistentCheckpoint", true).put("persistentQueue", true)
                    .put("remoteNext", true).put("autoNext", true).put("chapterSeek", true).put("seekAndHidePreferences", true).put("freshReparse", true).put("status", "passed")
                File(context.filesDir, "youtube-owned-extras-729.json").writeText(proof.toString(2))
            }
        } finally {
            inst.runOnMainSync { activity.finish() }
            context.getSharedPreferences("youtube-owned-extras-729", 0).edit().clear().commit()
        }
    }
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val context = inst.targetContext
    private fun nodes(): List<AccessibilityNodeInfo> {
        if (android.os.Build.VERSION.SDK_INT >= 34) inst.uiAutomation.clearCache() else inst.uiAutomation.rootInActiveWindow?.refresh()
        val result = mutableListOf<AccessibilityNodeInfo>()
        fun visit(node: AccessibilityNodeInfo?) { if (node == null) return; result += node; repeat(node.childCount) { visit(node.getChild(it)) } }
        visit(inst.uiAutomation.rootInActiveWindow); return result
    }
    private fun label(node: AccessibilityNodeInfo): String = node.text?.toString().orEmpty().ifBlank {
        (0 until node.childCount).mapNotNull { node.getChild(it) }.joinToString("") { label(it) }
    }
    private suspend fun waitFor(stage: String, check: suspend () -> Boolean) {
        withTimeoutOrNull(15_000) { while (!check()) delay(80); true }
            ?: error("$stage: focused=${nodes().filter { it.isFocused }.joinToString { label(it) }}; visible=${nodes().map { label(it).take(100) + ":" + it.contentDescription?.toString().orEmpty() }.takeLast(24)}")
    }
    private suspend fun key(code: Int) { inst.sendKeyDownUpSync(code); delay(180) }
    private fun focused(text: String) = nodes().any { it.isFocused && (label(it) == text || it.contentDescription?.toString() == text) }
    private fun find(view: View): PlayerView? {
        if (view is PlayerView) return view
        if (view is ViewGroup) repeat(view.childCount) { find(view.getChildAt(it))?.let { found -> return found } }
        return null
    }

    @Test fun ownedExpiredAndRateLimitedStreamsRecoverOnlyOnManualRetry() = runBlocking<Unit> {
        val activity = inst.startActivitySync(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
        inst.setInTouchMode(false)
        val settings = YouTubeSettings(context, "youtube-owned-recovery-740")
        val bytes = withContext(Dispatchers.Default) { ownedVideoFixture(context, 30).readBytes() }
        val results = org.json.JSONArray()
        val file = File(context.filesDir, "youtube-owned-recovery-740.json")
        val proof = JSONObject().put("status", "running").put("realCredentialsUsed", false)
            .put("loopbackOnly", true).put("cases", results)
        file.writeText(proof.toString(2))
        try {
            for (status in listOf(403, 429)) {
                val refreshes = java.util.concurrent.atomic.AtomicInteger()
                val validRequests = java.util.concurrent.atomic.AtomicInteger()
                OwnedMediaHttpServer { request ->
                    if (request.path.startsWith("/valid")) {
                        validRequests.incrementAndGet()
                        OwnedMediaHttpServer.Reply(bytes, headers = mapOf("Content-Type" to "video/mp4"))
                    } else OwnedMediaHttpServer.Reply(byteArrayOf(), code = status)
                }.use { server ->
                    var player: ExoPlayer? = null
                    withContext(Dispatchers.Main) { activity.setContent { androidx.tv.material3.MaterialTheme {
                        NativeYouTubePlayer(TvPlayback("${server.url}/expired.mp4"), "Owned recovery sample",
                            playbackSettings = settings, initialPosition = 8_000, startPaused = true,
                            refreshPlayback = {
                                refreshes.incrementAndGet(); TvPlayback("${server.url}/valid.mp4")
                            }, back = {})
                    } } }
                    withTimeout(30_000) { while (!nodes().any { it.text?.toString() == "YouTube 视频流 HTTP $status" }) delay(100) }
                    delay(1200)
                    assertEquals("A rejected stream must not silently reparse", 0, refreshes.get())
                    assertEquals("A fresh address must wait for the retry action", 0, validRequests.get())
                    waitFor("Failure control focus") { focused("播放") }
                    repeat(12) { if (!focused("重试")) key(KeyEvent.KEYCODE_DPAD_RIGHT) }
                    assertTrue("Retry must be reachable by remote", focused("重试"))
                    key(KeyEvent.KEYCODE_DPAD_CENTER)
                    withTimeout(30_000) { while (!withContext(Dispatchers.Main) {
                        player = find(activity.window.decorView)?.player as? ExoPlayer
                        player?.playbackState == Player.STATE_READY && player?.playerError == null &&
                            (player?.videoDecoderCounters?.renderedOutputBufferCount ?: 0) > 0
                    }) delay(100) }
                    assertEquals(1, refreshes.get())
                    assertTrue(validRequests.get() > 0)
                    val resumedAt = withContext(Dispatchers.Main) {
                        assertFalse("Retry must preserve the user's pause", player!!.playWhenReady)
                        player!!.currentPosition
                    }
                    assertTrue("Retry lost the paused position", kotlin.math.abs(resumedAt - 8_000) < 1000)
                    val framesBeforePlay = withContext(Dispatchers.Main) { player!!.videoDecoderCounters!!.renderedOutputBufferCount }
                    key(KeyEvent.KEYCODE_MEDIA_PLAY)
                    withTimeout(15_000) { while (!withContext(Dispatchers.Main) {
                        player!!.videoDecoderCounters!!.ensureUpdated()
                        player!!.currentPosition > resumedAt + 1000 && player!!.videoDecoderCounters!!.renderedOutputBufferCount > framesBeforePlay + 10
                    }) delay(100) }
                    results.put(JSONObject().put("httpStatus", status).put("manualRefreshes", refreshes.get())
                        .put("decodedFramesAdded", withContext(Dispatchers.Main) { player!!.videoDecoderCounters!!.renderedOutputBufferCount - framesBeforePlay })
                        .put("pauseAndPositionPreserved", true).put("videoAdvancedAfterRetry", true))
                    withContext(Dispatchers.Main) { activity.setContent { } }
                    withTimeout(3000) { while (!withContext(Dispatchers.Main) { player!!.isReleased }) delay(30) }
                    file.writeText(proof.toString(2))
                }
            }
            proof.put("status", "passed")
        } catch (failure: Throwable) {
            proof.put("status", "failed").put("failureType", failure.javaClass.simpleName); throw failure
        } finally {
            file.writeText(proof.toString(2)); inst.runOnMainSync { activity.finish() }
            context.getSharedPreferences("youtube-owned-recovery-740", 0).edit().clear().commit()
        }
    }

    @Test fun ownedRemoteControlsSettingsSeekAndAutoHide() = runBlocking<Unit> {
        val activity = inst.startActivitySync(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
        inst.setInTouchMode(false)
        val settings = YouTubeSettings(context, "youtube-owned-controls-725")
        val bytes = withContext(Dispatchers.Default) { ownedVideoFixture(context, 30).readBytes() }
        var player: ExoPlayer? = null; var exited = false
        suspend fun returnToCategories(group: String) {
            key(KeyEvent.KEYCODE_BACK)
            waitFor("Current group in settings") { focused(group) }
        }
        try {
            OwnedMediaHttpServer { OwnedMediaHttpServer.Reply(bytes, headers = mapOf("Content-Type" to "video/mp4")) }.use { server ->
                withContext(Dispatchers.Main) { activity.setContent { androidx.tv.material3.MaterialTheme {
                    NativeYouTubePlayer(TvPlayback("${server.url}/owned.mp4"), "自有电视控制样本", playbackSettings = settings) { exited = true }
                } } }
                withTimeout(20_000) { while (!withContext(Dispatchers.Main) {
                    player = find(activity.window.decorView)?.player as? ExoPlayer
                    player?.playbackState == Player.STATE_READY && player!!.duration > 20_000
                }) delay(80) }
                waitFor("Pause focus") { focused("暂停") }
                waitFor("Playing keeps screen on") { withContext(Dispatchers.Main) { find(activity.window.decorView)?.keepScreenOn == true } }
                key(KeyEvent.KEYCODE_DPAD_CENTER)
                waitFor("Pause") { withContext(Dispatchers.Main) { !player!!.isPlaying } }
                waitFor("Paused releases screen hold") { withContext(Dispatchers.Main) { find(activity.window.decorView)?.keepScreenOn == false } }
                val before = withContext(Dispatchers.Main) { player!!.currentPosition }
                key(KeyEvent.KEYCODE_DPAD_UP)
                waitFor("Timeline focus") { nodes().any { it.isFocused && it.contentDescription?.toString() == "触摸播放进度" } }
                key(KeyEvent.KEYCODE_DPAD_RIGHT)
                waitFor("Seek preview") { nodes().any { it.text?.toString()?.startsWith("定位到") == true } }
                key(KeyEvent.KEYCODE_BACK)
                assertTrue(kotlin.math.abs(withContext(Dispatchers.Main) { player!!.currentPosition } - before) < 1000)
                key(KeyEvent.KEYCODE_DPAD_RIGHT); key(KeyEvent.KEYCODE_DPAD_CENTER)
                withTimeout(10_000) { while (!withContext(Dispatchers.Main) { player!!.currentPosition >= 10_000 }) delay(80) }
                val forwardTarget = withContext(Dispatchers.Main) { (player!!.currentPosition + 10_000).coerceAtMost(player!!.duration) }
                key(KeyEvent.KEYCODE_DPAD_DOWN)
                waitFor("Pause after timeline") { focused("播放") }
                key(KeyEvent.KEYCODE_DPAD_RIGHT)
                waitFor("Forward focus") { focused("快进10秒") }
                key(KeyEvent.KEYCODE_DPAD_CENTER)
                waitFor("Forward seek") { withContext(Dispatchers.Main) { kotlin.math.abs(player!!.currentPosition - forwardTarget) < 1000 } }
                val backwardTarget = withContext(Dispatchers.Main) { (player!!.currentPosition - 10_000).coerceAtLeast(0) }
                key(KeyEvent.KEYCODE_DPAD_LEFT); key(KeyEvent.KEYCODE_DPAD_LEFT)
                waitFor("Rewind focus") { focused("快退10秒") }
                key(KeyEvent.KEYCODE_DPAD_CENTER)
                waitFor("Rewind seek") { withContext(Dispatchers.Main) { kotlin.math.abs(player!!.currentPosition - backwardTarget) < 1000 } }
                repeat(3) { key(KeyEvent.KEYCODE_DPAD_RIGHT) }
                waitFor("Settings remote focus") { focused("播放设置") }
                for ((shortcut, firstOption) in listOf("清晰度" to "关闭清晰度", "字幕" to "关闭字幕", "音轨" to "关闭音轨")) {
                    key(KeyEvent.KEYCODE_DPAD_RIGHT)
                    waitFor("Shortcut focus: $shortcut") { focused(shortcut) }
                    key(KeyEvent.KEYCODE_DPAD_CENTER)
                    waitFor("Shortcut panel: $shortcut") { focused(firstOption) }
                    key(KeyEvent.KEYCODE_BACK)
                    waitFor("Shortcut return: $shortcut") { focused(shortcut) }
                }
                repeat(3) { key(KeyEvent.KEYCODE_DPAD_LEFT) }
                waitFor("Settings focus after shortcuts") { focused("播放设置") }
                key(KeyEvent.KEYCODE_DPAD_CENTER)
                waitFor("Settings groups open") { focused("画面与画质") }
                key(KeyEvent.KEYCODE_DPAD_CENTER)
                waitFor("Resolution focus") { focused("清晰度：来源默认") }
                key(KeyEvent.KEYCODE_DPAD_DOWN); key(KeyEvent.KEYCODE_DPAD_CENTER)
                waitFor("Aspect focus") { focused("完整显示 · 居中") }
                key(KeyEvent.KEYCODE_DPAD_CENTER)
                waitFor("Picture group restored") { focused("清晰度：来源默认") }
                key(KeyEvent.KEYCODE_BACK)
                waitFor("Picture group in settings") { focused("画面与画质") }
                key(KeyEvent.KEYCODE_DPAD_DOWN); key(KeyEvent.KEYCODE_DPAD_CENTER)
                waitFor("Speed action focus") { focused("播放速度：1.0×（本次）") }
                key(KeyEvent.KEYCODE_DPAD_CENTER)
                waitFor("Speed focus") { focused("0.5×") }
                repeat(4) { key(KeyEvent.KEYCODE_DPAD_DOWN) }; key(KeyEvent.KEYCODE_DPAD_CENTER)
                assertEquals(1.5f, withContext(Dispatchers.Main) { player!!.playbackParameters.speed }, .01f)
                assertEquals("Per-video speed must not replace the global default", 1f, settings.playbackSpeed(), .01f)
                waitFor("Sound group restored") { focused("播放速度：1.5×（本次）") }
                key(KeyEvent.KEYCODE_DPAD_DOWN)
                waitFor("Mute focus") { focused("播放器静音：关闭") }; key(KeyEvent.KEYCODE_DPAD_CENTER)
                waitFor("Mute applied") { withContext(Dispatchers.Main) { player!!.volume == 0f } }
                returnToCategories("声音与速度")
                repeat(2) { key(KeyEvent.KEYCODE_DPAD_DOWN) }
                waitFor("Queue group") { focused("内容与队列") }
                key(KeyEvent.KEYCODE_DPAD_CENTER)
                waitFor("Repeat focus") { focused("单个视频循环：关闭") }
                key(KeyEvent.KEYCODE_DPAD_CENTER)
                assertEquals(Player.REPEAT_MODE_ONE, withContext(Dispatchers.Main) { player!!.repeatMode })
                returnToCategories("内容与队列")
                key(KeyEvent.KEYCODE_BACK)
                waitFor("Settings focus restored") { focused("播放设置") }
                key(KeyEvent.KEYCODE_MEDIA_PLAY)
                withTimeout(5000) { while (!withContext(Dispatchers.Main) { player!!.isPlaying }) delay(50) }
                delay(5000)
                assertFalse(nodes().any { it.text?.toString() == "播放设置" })
                key(KeyEvent.KEYCODE_DPAD_CENTER)
                assertTrue("Wake-up center must not pause playback", withContext(Dispatchers.Main) { player!!.isPlaying })
                val bounds = withContext(Dispatchers.Main) {
                    val view = requireNotNull(find(activity.window.decorView))
                    assertEquals(AspectRatioFrameLayout.RESIZE_MODE_FIT, view.resizeMode)
                    listOf(view.width, view.height, activity.window.decorView.width, activity.window.decorView.height)
                }
                assertEquals(bounds[2], bounds[0]); assertEquals(bounds[3], bounds[1])
                key(KeyEvent.KEYCODE_MEDIA_PAUSE)
                withTimeout(5000) { while (withContext(Dispatchers.Main) { player!!.isPlaying }) delay(50) }
                waitFor("Controls return") { focused("播放") }
                key(KeyEvent.KEYCODE_BACK); key(KeyEvent.KEYCODE_BACK)
                assertTrue(exited)
                File(context.filesDir, "youtube-remote-controls-725.json").writeText(JSONObject().put("status", "passed")
                    .put("remoteOnly", true).put("pauseSeekPreviewCancelCommit", true).put("settingsSpeedAndAspect", true)
                    .put("explicitRemoteSeekButtons", true).put("muteAndRepeat", true).put("wakeDoesNotPause", true)
                    .put("autoHide", true).put("fullViewport", true).put("physicalMediaKeys", true).put("returnBack", true).toString(2))
            }
        } finally {
            inst.runOnMainSync { activity.finish() }
            context.getSharedPreferences("youtube-owned-controls-725", 0).edit().clear().commit()
        }
    }

    @Test fun signedResolutionSwitchPreservesPositionAndRenders() = runBlocking<Unit> {
        assumeTrue(InstrumentationRegistry.getArguments().getString("youtubeSignedPlaybackProbe") == "true")
        val activity = inst.startActivitySync(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
        inst.setInTouchMode(false)
        val settings = YouTubeSettings(context, "youtube-owned-quality-725")
        val proof = JSONObject().put("status", "running").put("signedUrlsExported", false)
            .put("versionName", context.packageManager.getPackageInfo(context.packageName, 0).versionName)
        File(context.filesDir, "youtube-quality-switch-727.json").writeText(proof.toString(2))
        var player: ExoPlayer? = null
        try {
            YouTubeDeviceAuth(YouTubeAccountStore(context)).use { auth -> YouTubeTvProvider(context).use { provider ->
                proof.put("stage", "public-search")
                val item = provider.page("HOW DOES A SPACESUIT WORK").items.first { it.kind == "video" && it.title.contains("How does a Spacesuit work", true) }
                proof.put("stage", "stream-options")
                val media = provider.playback(item.id, auth.accessToken(), 360)
                proof.put("options", org.json.JSONArray(media.options.map { JSONObject().put("height", it.height)
                    .put("width", it.width).put("codec", it.codecs).put("supported", supportedTvQuality(it, context)) }))
                if (media.options.none { it.height == 720 }) {
                    val access = auth.accessToken()
                    val method = YouTubeTvProvider::class.java.getDeclaredMethod("call", String::class.java, JSONObject::class.java,
                        String::class.java, kotlin.coroutines.Continuation::class.java).apply { isAccessible = true }
                    val stamp = YouTubeTvProvider::class.java.getDeclaredField("signatureTimestamp").apply { isAccessible = true }.get(provider)
                    val shapes = org.json.JSONArray()
                    for (vp9 in listOf(false, true)) {
                        val body = JSONObject().put("videoId", item.id).put("contentCheckOk", true).put("racyCheckOk", true)
                            .put("cpn", java.util.UUID.randomUUID().toString().replace("-", "").take(16))
                            .put("playbackContext", JSONObject().put("contentPlaybackContext", JSONObject()
                                .put("signatureTimestamp", stamp).put("html5Preference", "HTML5_PREF_WANTS"))
                                .put("devicePlaybackCapabilities", JSONObject().put("supportXhr", false).put("supportsVp9Encoding", vp9)))
                        val response = kotlin.coroutines.suspendCoroutine<JSONObject> { continuation ->
                            try {
                                val result = method.invoke(provider, "player", body, access, continuation)
                                if (result !== kotlin.coroutines.intrinsics.COROUTINE_SUSPENDED) continuation.resumeWith(Result.success(result as JSONObject))
                            } catch (e: Exception) { continuation.resumeWith(Result.failure(e.cause ?: e)) }
                        }
                        val streams = response.optJSONObject("streamingData")
                        val shape = JSONObject().put("vp9Declared", vp9).put("abrPresent", streams?.has("serverAbrStreamingUrl") == true)
                        for (key in listOf("formats", "adaptiveFormats")) {
                            val array = streams?.optJSONArray(key)
                            shape.put(key, org.json.JSONArray((0 until (array?.length() ?: 0)).map { index ->
                                val row = array!!.getJSONObject(index)
                                JSONObject().put("height", row.optInt("height")).put("mime", row.optString("mimeType"))
                                    .put("urlPresent", row.has("url")).put("cipherPresent", row.has("signatureCipher"))
                            }))
                        }
                        shapes.put(shape)
                    }
                    proof.put("responseShapes", shapes)
                }
                val target = media.options.first { it.height == 720 && supportedTvQuality(it, context) }
                proof.put("stage", "initial-frame")
                withContext(Dispatchers.Main) { activity.setContent { androidx.tv.material3.MaterialTheme {
                    NativeYouTubePlayer(media, item.title, switchQuality = { provider.selectQuality(it, media.options, media.sabr) }, playbackSettings = settings,
                        mediaHttp = provider.mediaHttp()) {}
                } } }
                suspend fun rendered(height: Int) = withContext(Dispatchers.Main) {
                    player = find(activity.window.decorView)?.player as? ExoPlayer
                    player?.playerError?.let { throw IllegalStateException(it.errorCodeName) }
                    player?.videoSize?.height == height && (player?.videoDecoderCounters?.renderedOutputBufferCount ?: 0) > 0
                }
                withTimeout(45_000) { while (!rendered(360)) delay(100) }
                val decodedHeights = org.json.JSONArray().put(360)
                proof.put("decodedHeights", decodedHeights)
                withContext(Dispatchers.Main) { player!!.pause(); player!!.seekTo(30_000) }
                delay(1000)
                key(KeyEvent.KEYCODE_MEDIA_PAUSE)
                waitFor("Pause focus") { focused("播放") }
                key(KeyEvent.KEYCODE_DPAD_RIGHT); key(KeyEvent.KEYCODE_DPAD_RIGHT); key(KeyEvent.KEYCODE_DPAD_CENTER)
                waitFor("Quality entry") { nodes().any { it.isFocused && label(it).startsWith("清晰度：") } }
                key(KeyEvent.KEYCODE_DPAD_CENTER)
                proof.put("stage", "switched-frame")
                var moved = 0
                while (!focused(target.label) && moved++ < 20) key(KeyEvent.KEYCODE_DPAD_DOWN)
                assertTrue("720p option not reachable using remote", focused(target.label))
                key(KeyEvent.KEYCODE_DPAD_CENTER)
                withTimeout(45_000) { while (!rendered(720)) delay(100) }
                val after = withContext(Dispatchers.Main) { assertFalse(player!!.playWhenReady); player!!.currentPosition }
                assertTrue("Switch lost position", kotlin.math.abs(after - 30_000) < 3000)
                withTimeout(5000) { while (settings.preferredHeight() != 720) delay(50) }
                assertEquals(720, settings.preferredHeight())
                decodedHeights.put(720)
                key(KeyEvent.KEYCODE_MEDIA_PLAY)
                val start = withContext(Dispatchers.Main) { player!!.currentPosition }
                delay(4000)
                val advance = withContext(Dispatchers.Main) { player!!.currentPosition - start }
                assertTrue("Switched video did not advance", advance > 1000)
                val audio = withContext(Dispatchers.Main) { player!!.audioFormat != null }
                assertTrue("Switched adaptive stream has no audio format", audio)
                withContext(Dispatchers.Main) { player!!.seekTo(90_000) }
                withTimeout(30_000) { while (!withContext(Dispatchers.Main) {
                    player!!.playerError?.let { throw IllegalStateException(it.errorCodeName) }
                    player!!.playbackState == Player.STATE_READY && player!!.currentPosition >= 90_000 && player!!.videoSize.height == 720
                }) delay(100) }
                val seekStart = withContext(Dispatchers.Main) { player!!.currentPosition }
                delay(3000)
                assertTrue("SABR did not advance beyond 90 seconds", withContext(Dispatchers.Main) { player!!.currentPosition > seekStart + 1000 })
                proof.put("sabrSeekBeyond90Seconds", true)
                suspend fun changeHeight(height: Int) {
                    key(KeyEvent.KEYCODE_MEDIA_PAUSE)
                    if (focused("播放设置")) { key(KeyEvent.KEYCODE_DPAD_LEFT); key(KeyEvent.KEYCODE_DPAD_LEFT) }
                    waitFor("Pause before $height") { focused("播放") }
                    val keep = withContext(Dispatchers.Main) { player!!.currentPosition }
                    key(KeyEvent.KEYCODE_DPAD_RIGHT); key(KeyEvent.KEYCODE_DPAD_RIGHT); key(KeyEvent.KEYCODE_DPAD_CENTER)
                    waitFor("Settings before $height") { nodes().any { it.isFocused && label(it).startsWith("清晰度：") } }
                    key(KeyEvent.KEYCODE_DPAD_CENTER)
                    var steps = 0
                    while (!focused("${height}p") && steps++ < 20) key(KeyEvent.KEYCODE_DPAD_DOWN)
                    assertTrue("Height option unreachable: $height", focused("${height}p"))
                    proof.put("stage", "switch-$height")
                    key(KeyEvent.KEYCODE_DPAD_CENTER)
                    withTimeout(45_000) { while (!rendered(height) || settings.preferredHeight() != height) delay(100) }
                    withContext(Dispatchers.Main) {
                        assertFalse(player!!.playWhenReady)
                        assertTrue("Switch lost position: $height", kotlin.math.abs(player!!.currentPosition - keep) < 3000)
                        assertNotNull(player!!.audioFormat)
                    }
                    decodedHeights.put(height)
                }
                changeHeight(1080)
                key(KeyEvent.KEYCODE_MEDIA_PLAY)
                val hdPosition = withContext(Dispatchers.Main) { player!!.currentPosition }
                val hdFrames = withContext(Dispatchers.Main) { player!!.videoDecoderCounters!!.renderedOutputBufferCount }
                val hdAudio = withContext(Dispatchers.Main) { requireNotNull(player!!.audioDecoderCounters).renderedOutputBufferCount }
                delay(10_000)
                withContext(Dispatchers.Main) {
                    assertTrue("1080p did not keep playing", player!!.currentPosition > hdPosition + 7000)
                    assertTrue(player!!.videoDecoderCounters!!.renderedOutputBufferCount > hdFrames + 100)
                    assertNotNull(player!!.audioFormat)
                    assertTrue("1080p audio stopped rendering", requireNotNull(player!!.audioDecoderCounters).renderedOutputBufferCount > hdAudio + 100)
                }
                proof.put("fullHdContinuousPlaybackSeconds", 10)
                changeHeight(360)
                changeHeight(480)
                changeHeight(240)
                changeHeight(144)
                changeHeight(720)
                key(KeyEvent.KEYCODE_MEDIA_PLAY)
                val finalPosition = withContext(Dispatchers.Main) { player!!.currentPosition }
                val finalFrames = withContext(Dispatchers.Main) { player!!.videoDecoderCounters!!.renderedOutputBufferCount }
                val finalAudio = withContext(Dispatchers.Main) { requireNotNull(player!!.audioDecoderCounters).renderedOutputBufferCount }
                repeat(15) {
                    delay(5000)
                    withContext(Dispatchers.Main) {
                        player!!.playerError?.let { throw IllegalStateException(it.errorCodeName) }
                        assertTrue("Repeated switching lost playback", player!!.currentPosition > finalPosition + (it + 1) * 4000 && player!!.audioFormat != null)
                        assertEquals(720, player!!.videoSize.height)
                    }
                }
                assertTrue("HD decoder stopped producing frames", withContext(Dispatchers.Main) { player!!.videoDecoderCounters!!.renderedOutputBufferCount > finalFrames + 1500 })
                proof.put("hdContinuousPlaybackSeconds", 75)
                val audioBuffers = withContext(Dispatchers.Main) { requireNotNull(player!!.audioDecoderCounters).renderedOutputBufferCount - finalAudio }
                assertTrue("HD audio stopped after repeated quality switches", audioBuffers > 1000)
                proof.put("hdRenderedAudioBuffers", audioBuffers)
                for (seekPosition in listOf(0L, 240_000L)) {
                    withContext(Dispatchers.Main) { player!!.seekTo(seekPosition) }
                    withTimeout(30_000) { while (!withContext(Dispatchers.Main) {
                        player!!.playerError?.let { throw IllegalStateException(it.errorCodeName) }
                        player!!.playbackState == Player.STATE_READY && player!!.currentPosition >= seekPosition && player!!.videoSize.height == 720
                    }) delay(100) }
                    val seekProgress = withContext(Dispatchers.Main) { player!!.currentPosition }
                    delay(if (seekPosition == 0L) 12_000 else 3000)
                    assertTrue("HD seek did not continue at $seekPosition", withContext(Dispatchers.Main) { player!!.currentPosition > seekProgress + 1500 })
                }
                proof.put("backwardThenForwardSeekVerified", true)
                changeHeight(360)
                proof.put("status", "passed").put("initialHeight", 360).put("selectedHeight", 720)
                    .put("positionPreserved", true).put("pausedStatePreserved", true).put("advancedMs", advance).put("audioFormatPresent", audio)
                    .put("sabrSeekBeyond90Seconds", true)
                    .put("repeatedSwitchingAudioRetained", true).put("stage", "complete")
            } }
        } catch (e: Throwable) { proof.put("status", "failed").put("error", e.javaClass.simpleName)
            proof.put("playerNotice", nodes().mapNotNull { it.text?.toString() }.firstOrNull { it.startsWith("切换未成功") || it.startsWith("该画质响应超时") }.orEmpty())
            throw e }
        finally {
            inst.runOnMainSync { activity.finish() }
            context.getSharedPreferences("youtube-owned-quality-725", 0).edit().clear().commit()
            File(context.filesDir, "youtube-quality-switch-727.json").writeText(proof.toString(2))
        }
    }

    @Test fun signedHomeReturnsRealRecommendations() = runBlocking<Unit> {
        assumeTrue(InstrumentationRegistry.getArguments().getString("youtubeSignedPlaybackProbe") == "true")
        val proof = JSONObject().put("authenticated", true).put("personalizedTitlesExported", false)
        try {
            YouTubeDeviceAuth(YouTubeAccountStore(context)).use { auth -> YouTubeTvProvider(context).use { provider ->
                val page = provider.page(owner = "default", accessToken = auth.accessToken())
                val count = page.items.count { it.kind == "video" }
                proof.put("videos", count).put("nextPageAvailable", page.next.isNotBlank()).put("serverNoticePresent", page.notice.isNotBlank())
                assertTrue("Signed recommended home returned no videos", count > 0)
            } }
            proof.put("status", "passed")
        } catch (e: Throwable) { proof.put("status", "failed").put("error", e.message?.take(180)); throw e }
        finally { File(context.filesDir, "youtube-recommended-home-725.json").writeText(proof.toString(2)) }
    }
}
