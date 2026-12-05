@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
package com.freedesk.tv

import android.content.Intent
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import androidx.activity.compose.setContent
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import androidx.test.platform.app.InstrumentationRegistry
import com.freedesk.tv.youtube.*
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.util.Locale

class YouTubeUltraHdDeviceTest {
    @Test fun actualUltraHdFormatsAndDecodedOutput() = runBlocking<Unit> {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("youtubeSignedPlaybackProbe") == "true")
        val inst = InstrumentationRegistry.getInstrumentation(); val context = inst.targetContext
        val proof = JSONObject().put("status", "running").put("signedUrlsExported", false)
            .put("versionName", context.packageManager.getPackageInfo(context.packageName, 0).versionName.orEmpty())
        fun persist() = File(context.filesDir, "youtube-ultrahd-728.json").writeText(proof.toString(2))
        fun failObservation(reason: String): Nothing {
            proof.put("failureReason", reason)
            throw AssertionError(reason)
        }
        var activity: MainActivity? = null
        persist()
        try {
            proof.put("stage", "arguments")
            val durationText = args.getString("youtubeUltraHdDurationMs")
            val targetMs = if (durationText == null) 10_000L else durationText.toLongOrNull()
                ?: failObservation("youtubeUltraHdDurationMs must be an integer")
            if (targetMs !in 10_000L..1_800_000L) failObservation("youtubeUltraHdDurationMs must be between 10000 and 1800000")
            val variant = args.getString("youtubeUltraHdVariant")?.trim()?.uppercase(Locale.ROOT)?.takeIf { it.isNotEmpty() }
            if (variant != null && variant !in setOf("SDR", "HDR10", "HLG")) failObservation("Unknown youtubeUltraHdVariant")
            val repeatOne = targetMs > 10_000
            proof.put("targetDurationMs", targetMs).put("requestedVariant", variant ?: "all_available")
                .put("longPlaybackMode", repeatOne).put("repeatOneEnabled", repeatOne)
                .put("sampleRepeated", false).put("loopCount", 0).put("stage", "sample_setup")
            persist()
            val screen = inst.startActivitySync(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
            activity = screen
            val display = context.getSystemService(android.hardware.display.DisplayManager::class.java).getDisplay(0)
            proof.put("displayModes", JSONArray(display.supportedModes.map { JSONObject().put("width", it.physicalWidth).put("height", it.physicalHeight).put("fps", it.refreshRate) }))
                .put("displayHdrTypes", JSONArray((display.hdrCapabilities?.supportedHdrTypes ?: intArrayOf()).toList()))
            YouTubeDeviceAuth(YouTubeAccountStore(context)).use { auth -> YouTubeTvProvider(context) { auth.accessToken() }.use { provider ->
                val item = provider.page("COSTA RICA IN 4K 60fps HDR").items.first { it.kind == "video" && it.title.contains("COSTA RICA", true) && it.title.contains("HDR", true) }
                item.id.takeIf { it.matches(Regex("[A-Za-z0-9_-]{11}")) }?.let { proof.put("sampleVideoId", it) }
                val original = provider.playback(item.id, auth.accessToken(), 360)
                proof.put("formats", JSONArray(original.options.map { JSONObject().put("height", it.height).put("fps", it.fps).put("codec", it.codecs).put("hdr", it.hdr).put("supported", supportedTvQuality(it, context)) }))
                val results = JSONArray(); proof.put("decodedVariants", results)
                val variants = original.options.filter { it.height == 2160 && supportedTvQuality(it, context) }
                    .groupBy { it.hdr }.values.map { it.minBy { format -> format.fps } }
                    .filter { variant == null || (if (it.hdr.isBlank() || it.hdr.equals("SDR", true)) "SDR" else it.hdr.uppercase(Locale.ROOT)) == variant }
                if (variants.isEmpty()) failObservation(if (variant == null) "No supported 2160p rendition returned" else "No supported 2160p rendition for selected variant")
                val preferences = YouTubeSettings(context, "youtube-owned-ultrahd-728")
                fun nodes(): List<android.view.accessibility.AccessibilityNodeInfo> {
                    val result = mutableListOf<android.view.accessibility.AccessibilityNodeInfo>()
                    fun visit(node: android.view.accessibility.AccessibilityNodeInfo?) { if (node == null) return; result += node; repeat(node.childCount) { visit(node.getChild(it)) } }
                    inst.uiAutomation.rootInActiveWindow?.refresh(); visit(inst.uiAutomation.rootInActiveWindow); return result
                }
                fun click(label: String) { var node = nodes().first { it.text?.toString() == label }; while (!node.isClickable) node = requireNotNull(node.parent); assertTrue(node.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK)) }
                suspend fun waitFor(check: () -> Boolean) = withTimeout(45_000) { while (!check()) delay(100) }
                fun find(view: View): PlayerView? { if (view is PlayerView) return view; if (view is ViewGroup) repeat(view.childCount) { find(view.getChildAt(it))?.let { found -> return found } }; return null }
                var totalLoops = 0
                for ((index, option) in variants.withIndex()) {
                    val row = JSONObject().put("status", "running").put("requestedHdr", option.hdr)
                        .put("targetDurationMs", targetMs).put("repeatOneEnabled", repeatOne)
                        .put("sampleRepeated", false).put("loopCount", 0)
                        .put("selectedHeight", option.height).put("selectedWidth", option.width).put("selectedFps", option.fps)
                        .put("selectedCodec", option.codecs.takeIf { it.matches(Regex("[A-Za-z0-9._,+ -]{0,160}")) } ?: "omitted")
                        .put("selectedMime", option.mime.takeIf { it.matches(Regex("[A-Za-z0-9.+-]+/[A-Za-z0-9.+-]+")) } ?: "omitted")
                        .put("selectedSabr", option.video.startsWith("sabr:"))
                    val history = JSONArray(); row.put("history", history); results.put(row)
                    val preparationHistory = JSONArray(); row.put("preparationHistory", preparationHistory)
                    val preparationStarted = SystemClock.elapsedRealtime()
                    var nextPreparationAt = 0L; var preparationComplete = false
                    suspend fun preparationSnapshot(force: Boolean = false) {
                        val now = SystemClock.elapsedRealtime()
                        if (!force && now < nextPreparationAt) return
                        try {
                            val snapshot = withContext(Dispatchers.Main) {
                                val view = find(screen.window.decorView)
                                val player = view?.player as? ExoPlayer
                                JSONObject().put("elapsedMs", now - preparationStarted).put("playerAvailable", player != null)
                                    .put("windowFocused", screen.hasWindowFocus()).put("decorShown", screen.window.decorView.isShown)
                                    .put("windowVisible", screen.window.decorView.windowVisibility == View.VISIBLE)
                                    .put("playerViewShown", view?.isShown ?: false)
                                    .put("surfaceValid", (view?.videoSurfaceView as? android.view.SurfaceView)?.holder?.surface?.isValid ?: JSONObject.NULL)
                                    .put("readinessReached", preparationComplete).apply {
                                        if (player != null) {
                                            put("playerReleased", player.isReleased)
                                            if (!player.isReleased) {
                                                player.videoDecoderCounters?.ensureUpdated(); player.audioDecoderCounters?.ensureUpdated()
                                                put("playbackState", player.playbackState).put("playWhenReady", player.playWhenReady)
                                                    .put("positionMs", player.currentPosition).put("bufferedPositionMs", player.bufferedPosition)
                                                    .put("bufferedDurationMs", player.totalBufferedDuration)
                                                    .put("videoWidth", player.videoSize.width).put("videoHeight", player.videoSize.height)
                                                    .put("decodedColorTransfer", player.videoFormat?.colorInfo?.colorTransfer ?: JSONObject.NULL)
                                                    .put("videoFrames", player.videoDecoderCounters?.renderedOutputBufferCount ?: 0)
                                                    .put("audioBuffers", player.audioDecoderCounters?.renderedOutputBufferCount ?: 0)
                                                    .put("errorCodeName", player.playerError?.errorCodeName ?: JSONObject.NULL)
                                            }
                                        }
                                    }
                            }
                            preparationHistory.put(snapshot)
                            while (preparationHistory.length() > 12) preparationHistory.remove(0)
                            row.put("lastPreparation", snapshot); nextPreparationAt = now + 5_000
                            persist()
                        } catch (cancelled: CancellationException) { throw cancelled }
                        catch (failure: Exception) { row.put("preparationDiagnosticFailureType", failure.javaClass.simpleName) }
                    }
                    proof.put("stage", "variant_preparation"); persist()
                    try { withTimeout(targetMs + 60_000) {
                        if (index == 0) {
                            val media = provider.selectQuality(option, original.options, original.sabr)
                            withContext(Dispatchers.Main) { screen.setContent { androidx.tv.material3.MaterialTheme {
                                NativeYouTubePlayer(media, "4K verification", mediaHttp = provider.mediaHttp(), playbackSettings = preferences,
                                    switchQuality = { provider.selectQuality(it, original.options, original.sabr) }) {}
                            } } }
                        } else {
                            if (nodes().none { it.text?.toString() == "播放设置" }) inst.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_DPAD_CENTER)
                            waitFor { nodes().any { it.text?.toString() == "播放设置" } }; click("播放设置")
                            waitFor { nodes().any { it.text?.toString()?.startsWith("清晰度：") == true } }
                            click(nodes().first { it.text?.toString()?.startsWith("清晰度：") == true }.text.toString())
                            waitFor { nodes().any { it.text?.toString() == option.label } }; click(option.label)
                        }
                        var foundPlayer: ExoPlayer? = null
                        withTimeout(60_000) { while (true) {
                            preparationSnapshot()
                            val ready = withContext(Dispatchers.Main) {
                                foundPlayer = find(screen.window.decorView)?.player as? ExoPlayer
                                foundPlayer?.playerError?.let { failObservation("Player error: " + it.errorCodeName) }
                                if (foundPlayer?.playbackState == Player.STATE_ENDED) failObservation("Playback ended before readiness")
                                foundPlayer?.videoSize?.height == 2160 && tvColorTransferMatches(option.hdr, foundPlayer?.videoFormat?.colorInfo?.colorTransfer) &&
                                    (foundPlayer?.videoDecoderCounters?.renderedOutputBufferCount ?: 0) > 5 && foundPlayer?.playbackState == Player.STATE_READY
                            }
                            if (ready) break
                            delay(100)
                        } }
                        preparationComplete = true; preparationSnapshot(force = true)
                        val player = requireNotNull(foundPlayer)
                        var previousRepeatMode = Player.REPEAT_MODE_OFF
                        var lastPositionMs = 0L
                        var accumulatedMediaMs = 0L
                        var loopCount = 0
                        val listener = object : Player.Listener {
                            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                                if (reason == Player.MEDIA_ITEM_TRANSITION_REASON_REPEAT) { loopCount++; totalLoops++ }
                            }
                            override fun onPositionDiscontinuity(oldPosition: Player.PositionInfo, newPosition: Player.PositionInfo, reason: Int) {
                                if (repeatOne && reason == Player.DISCONTINUITY_REASON_AUTO_TRANSITION) {
                                    accumulatedMediaMs += (oldPosition.positionMs - lastPositionMs).coerceAtLeast(0)
                                    lastPositionMs = newPosition.positionMs
                                }
                            }
                        }
                        var started = 0L
                        var lastVideoAt = 0L; var lastAudioAt = 0L; var lastMediaAt = 0L
                        var previousVideo = 0; var previousAudio = 0
                        var videoAdvance = 0L; var audioAdvance = 0L
                        var previousMediaMs = 0L
                        var nextCheckpoint = 0L
                        var maxVideoStallMs = 0L; var maxAudioStallMs = 0L; var maxMediaStallMs = 0L
                        withContext(Dispatchers.Main) {
                            previousRepeatMode = player.repeatMode
                            if (repeatOne) player.repeatMode = Player.REPEAT_MODE_ONE
                            player.videoDecoderCounters?.ensureUpdated(); player.audioDecoderCounters?.ensureUpdated()
                            previousVideo = player.videoDecoderCounters?.renderedOutputBufferCount ?: 0
                            previousAudio = player.audioDecoderCounters?.renderedOutputBufferCount ?: 0
                            lastPositionMs = player.currentPosition
                            started = SystemClock.elapsedRealtime(); lastVideoAt = started; lastAudioAt = started; lastMediaAt = started
                            nextCheckpoint = started
                            player.addListener(listener)
                        }
                        proof.put("stage", "variant_observation")
                        try {
                            while (true) {
                                var completed = false; var checkpoint = false; var failure: String? = null
                                withContext(Dispatchers.Main) {
                                    val now = SystemClock.elapsedRealtime()
                                    val wallMs = now - started
                                    val position = player.currentPosition
                                    accumulatedMediaMs += (position - lastPositionMs).coerceAtLeast(0); lastPositionMs = position
                                    val videoCounters = player.videoDecoderCounters; val audioCounters = player.audioDecoderCounters
                                    videoCounters?.ensureUpdated(); audioCounters?.ensureUpdated()
                                    val video = videoCounters?.renderedOutputBufferCount ?: 0
                                    val audio = audioCounters?.renderedOutputBufferCount ?: 0
                                    val videoDelta = if (videoCounters == null) 0 else if (video >= previousVideo) video - previousVideo else video
                                    val audioDelta = if (audioCounters == null) 0 else if (audio >= previousAudio) audio - previousAudio else audio
                                    if (videoDelta > 0) { videoAdvance += videoDelta; lastVideoAt = now }
                                    if (audioDelta > 0) { audioAdvance += audioDelta; lastAudioAt = now }
                                    if (accumulatedMediaMs > previousMediaMs) lastMediaAt = now
                                    if (videoCounters != null) previousVideo = video
                                    if (audioCounters != null) previousAudio = audio
                                    previousMediaMs = accumulatedMediaMs
                                    val videoStall = now - lastVideoAt; val audioStall = now - lastAudioAt; val mediaStall = now - lastMediaAt
                                    maxVideoStallMs = maxOf(maxVideoStallMs, videoStall); maxAudioStallMs = maxOf(maxAudioStallMs, audioStall); maxMediaStallMs = maxOf(maxMediaStallMs, mediaStall)
                                    completed = wallMs >= targetMs && (!repeatOne || accumulatedMediaMs >= targetMs)
                                    failure = when {
                                        player.playerError != null -> "Player error: " + player.playerError!!.errorCodeName
                                        player.playbackState == Player.STATE_ENDED && !completed -> "Playback ended before observation target"
                                        videoStall >= 30_000 -> "No video output for 30 seconds"
                                        audioStall >= 30_000 -> "No audio output for 30 seconds"
                                        mediaStall >= 30_000 -> "No media progress for 30 seconds"
                                        else -> null
                                    }
                                    if (now >= nextCheckpoint || completed || failure != null) {
                                        val runtime = Runtime.getRuntime()
                                        history.put(JSONObject().put("wallTimeMs", System.currentTimeMillis()).put("elapsedWallMs", wallMs)
                                            .put("positionMs", position).put("accumulatedMediaAdvanceMs", accumulatedMediaMs)
                                            .put("height", player.videoSize.height).put("width", player.videoSize.width)
                                            .put("decodedColorTransfer", player.videoFormat?.colorInfo?.colorTransfer ?: JSONObject.NULL)
                                            .put("videoFrames", video).put("audioBuffers", audio)
                                            .put("videoFramesAdvanced", videoAdvance).put("audioBuffersAdvanced", audioAdvance)
                                            .put("videoOutputStallMs", videoStall).put("audioOutputStallMs", audioStall).put("mediaProgressStallMs", mediaStall)
                                            .put("playbackState", player.playbackState).put("isPlaying", player.isPlaying).put("bufferedDurationMs", player.totalBufferedDuration)
                                            .put("playbackSpeed", player.playbackParameters.speed)
                                            .put("loopCount", loopCount).put("sampleRepeated", loopCount > 0)
                                            .put("heapTotalBytes", runtime.totalMemory()).put("heapFreeBytes", runtime.freeMemory()).put("heapMaxBytes", runtime.maxMemory()))
                                        while (history.length() > 12) history.remove(0)
                                        row.put("elapsedWallMs", wallMs).put("accumulatedMediaAdvanceMs", accumulatedMediaMs)
                                            .put("sampleRepeated", loopCount > 0).put("loopCount", loopCount)
                                            .put("videoFramesAdvanced", videoAdvance).put("audioBuffersAdvanced", audioAdvance)
                                            .put("maxVideoOutputStallMs", maxVideoStallMs).put("maxAudioOutputStallMs", maxAudioStallMs).put("maxMediaProgressStallMs", maxMediaStallMs)
                                        proof.put("sampleRepeated", totalLoops > 0).put("loopCount", totalLoops)
                                        nextCheckpoint = now + 5_000; checkpoint = true
                                    }
                                }
                                if (checkpoint) persist()
                                failure?.let { failObservation(it) }
                                if (completed) break
                                delay(100)
                            }
                            val hdmiStatus = withContext(Dispatchers.IO) { inst.uiAutomation.executeShellCommand("cat /sys/class/amhdmitx/amhdmitx0/hdmi_hdr_status").use { descriptor ->
                                android.os.ParcelFileDescriptor.AutoCloseInputStream(descriptor).bufferedReader().use { it.readText().trim().take(128) }
                            } }
                            withContext(Dispatchers.Main) {
                                player.playerError?.let { failObservation("Player error: " + it.errorCodeName) }
                                if ((!repeatOne && accumulatedMediaMs <= 6000) || (repeatOne && accumulatedMediaMs < targetMs)) failObservation("4K media progress did not reach target")
                                if (videoAdvance <= 0) failObservation("No video output during observation")
                                if (audioAdvance <= 0 || (player.audioDecoderCounters?.renderedOutputBufferCount ?: 0) <= 100) failObservation("No audio output during observation")
                                if (player.videoSize.height != 2160 || !tvColorTransferMatches(option.hdr, player.videoFormat?.colorInfo?.colorTransfer)) failObservation("Decoded resolution or HDR variant did not match")
                                row.put("height", player.videoSize.height).put("width", player.videoSize.width)
                                    .put("fps", player.videoFormat?.frameRate).put("decodedColorTransfer", player.videoFormat?.colorInfo?.colorTransfer)
                                    .put("videoFrames", player.videoDecoderCounters?.renderedOutputBufferCount).put("audioBuffers", player.audioDecoderCounters?.renderedOutputBufferCount)
                                    .put("hdmiHdrStatus", hdmiStatus).put("decodedColorSpace", player.videoFormat?.colorInfo?.colorSpace)
                                    .put("hdrStaticInfoBytes", player.videoFormat?.colorInfo?.hdrStaticInfo?.size ?: 0)
                            }
                        } finally { withContext(NonCancellable + Dispatchers.Main) { player.removeListener(listener); player.repeatMode = previousRepeatMode } }
                    } } catch (e: Throwable) { row.put("status", "failed"); throw e }
                    finally {
                        if (!preparationComplete) withContext(NonCancellable) {
                            val captured = withTimeoutOrNull(1000) { preparationSnapshot(force = true); true }
                            if (captured != true) row.put("preparationFinalSnapshotTimedOut", true)
                            persist()
                        }
                    }
                    row.put("status", "passed"); persist()
                }
                proof.put("samePlayerSdrHdrSwitchVerified", variants.any { it.hdr.isBlank() || it.hdr.equals("SDR", true) } && variants.any { it.hdr in setOf("HDR10", "HLG") })
                proof.put("status", "passed")
            } }
        } catch (e: Throwable) { proof.put("status", "failed").put("error", e.javaClass.simpleName)
            .put("reason", proof.optString("failureReason").ifBlank { "Failure during " + proof.optString("stage") }); throw e }
        finally { activity?.let { inst.runOnMainSync { it.finish() } }; context.getSharedPreferences("youtube-owned-ultrahd-728", 0).edit().clear().commit(); persist() }
    }
}
