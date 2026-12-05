@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
package com.freedesk.tv

import android.content.Intent
import android.content.Context
import android.app.ActivityManager
import android.content.pm.ApplicationInfo
import android.hardware.display.DisplayManager
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import androidx.activity.compose.setContent
import androidx.media3.common.Format
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.video.VideoFrameMetadataListener
import androidx.media3.ui.PlayerView
import androidx.test.platform.app.InstrumentationRegistry
import com.freedesk.tv.youtube.*
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.io.InputStream
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/** Explicit, fixed-sample diagnostic. It never changes the production display/HDR policy. */
class YouTubeHdrDisplayDeviceTest {
    private data class OutputFrame(
        val present: Boolean = false, val width: Int = -1, val height: Int = -1,
        val codedWidth: Int = -1, val codedHeight: Int = -1, val transfer: Int = -1,
        val standard: Int = -1, val range: Int = -1,
        val inputWidth: Int = -1, val inputHeight: Int = -1, val inputTransfer: Int = -1,
    )
    private data class Hdmi(val readSucceeded: Boolean, val status: String)
    private class ProbeFailure : RuntimeException()

    @Test fun fixedHdr10CodecAndHdmiOutput() = runBlocking<Unit> {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("youtubeSignedPlaybackProbe") == "true" && args.getString("youtubeHdrDisplayProbe") == "true")
        val inst = InstrumentationRegistry.getInstrumentation()
        val context = inst.targetContext
        val productionSelection = args.getString("youtubeHdrProductionSelection") == "true"
        val proof = JSONObject().put("status", "running").put("sampleVideoId", SAMPLE)
            .put("globalDisplaySettingsChanged", false).put("productionSelectionUsed", productionSelection)
            .put("signedUrlsExported", false).put("rawEdidSaved", false)
            .put("actualOutputFromFrameMetadataFourthArgument", true)
        val history = JSONArray(); proof.put("history", history)
        var stage = "setup"
        var failureCode: String? = null
        var activity: MainActivity? = null
        var player: ExoPlayer? = null
        var auth: YouTubeDeviceAuth? = null
        var provider: YouTubeTvProvider? = null
        var previousCompatibility: Boolean? = null
        var before = Hdmi(false, "unknown")
        var hdrObserved = false
        val decoderName = AtomicReference("")
        val latest = AtomicReference(OutputFrame())
        val frameCallbacks = AtomicLong()
        val metadataListener = object : VideoFrameMetadataListener {
            override fun onVideoFrameAboutToBeRendered(presentationTimeUs: Long, releaseTimeNs: Long, format: Format, mediaFormat: MediaFormat?) {
                fun number(key: String) = if (mediaFormat?.containsKey(key) == true) runCatching { mediaFormat.getInteger(key) }.getOrDefault(-1) else -1
                val width = number(MediaFormat.KEY_WIDTH); val height = number(MediaFormat.KEY_HEIGHT)
                val left = number("crop-left"); val right = number("crop-right")
                val top = number("crop-top"); val bottom = number("crop-bottom")
                latest.set(OutputFrame(mediaFormat != null,
                    if (left >= 0 && right >= left) right - left + 1 else width,
                    if (top >= 0 && bottom >= top) bottom - top + 1 else height,
                    width, height, number(MediaFormat.KEY_COLOR_TRANSFER), number(MediaFormat.KEY_COLOR_STANDARD), number(MediaFormat.KEY_COLOR_RANGE),
                    format.width, format.height, format.colorInfo?.colorTransfer ?: -1))
                frameCallbacks.incrementAndGet()
            }
        }
        val analytics = object : AnalyticsListener {
            override fun onVideoDecoderInitialized(eventTime: AnalyticsListener.EventTime, name: String, initializedTimestampMs: Long, initializationDurationMs: Long) {
                decoderName.set(name.takeIf { CODEC_NAME.matches(it) }.orEmpty())
            }
        }
        fun persist() = File(context.filesDir, "youtube-hdr-display-740.json").writeText(proof.put("stage", stage).toString(2))
        fun fail(code: String): Nothing { failureCode = code; throw ProbeFailure() }
        suspend fun hdmi(): Hdmi = withContext(Dispatchers.IO) {
            try {
                // UiAutomation executes a command directly; it does not apply shell quoting.
                val bytes = inst.uiAutomation.executeShellCommand("cat /sys/class/amhdmitx/amhdmitx0/hdmi_hdr_status").use { fd ->
                    ParcelFileDescriptor.AutoCloseInputStream(fd).use { readBounded(it, 256) }
                }
                if (bytes.size > 256) return@withContext Hdmi(false, "unknown")
                val status = bytes.toString(Charsets.US_ASCII).trim()
                val recognized = status in setOf("SDR", TARGET_HDMI)
                Hdmi(recognized, if (recognized) status else "unknown")
            } catch (_: Exception) { Hdmi(false, "unknown") }
        }
        suspend fun snapshot(p: ExoPlayer, elapsed: Long): JSONObject = withContext(Dispatchers.Main) {
            p.videoDecoderCounters?.ensureUpdated(); p.audioDecoderCounters?.ensureUpdated()
            val frame = latest.get()
            JSONObject().put("elapsedMs", elapsed).put("positionMs", p.currentPosition).put("state", p.playbackState)
                .put("windowFocused", activity?.hasWindowFocus() == true)
                .put("windowShown", activity?.window?.decorView?.let { it.isShown && it.windowVisibility == View.VISIBLE } == true)
                .put("errorCode", p.playerError?.errorCode ?: 0).put("playerWidth", p.videoSize.width).put("playerHeight", p.videoSize.height)
                .put("videoFrames", p.videoDecoderCounters?.renderedOutputBufferCount ?: 0)
                .put("audioBuffers", p.audioDecoderCounters?.renderedOutputBufferCount ?: 0)
                .put("frameCallbacks", frameCallbacks.get()).put("actualOutputPresent", frame.present)
                .put("outputWidth", frame.width).put("outputHeight", frame.height)
                .put("outputCodedWidth", frame.codedWidth).put("outputCodedHeight", frame.codedHeight)
                .put("outputColorTransfer", frame.transfer).put("outputColorStandard", frame.standard).put("outputColorRange", frame.range)
                .put("inputWidth", frame.inputWidth).put("inputHeight", frame.inputHeight).put("inputColorTransfer", frame.inputTransfer)
                .put("actualDecoder", decoderName.get())
        }
        fun remember(row: JSONObject, state: Hdmi) {
            row.put("hdmiReadSucceeded", state.readSucceeded).put("hdmiHdrStatus", state.status)
            history.put(row); while (history.length() > 12) history.remove(0)
            if (state.status == TARGET_HDMI) hdrObserved = true
            persist()
        }
        persist()
        try {
            if (context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE == 0) fail("TARGET_NOT_DEBUGGABLE")
            val ownUid = Process.myUid() == context.applicationInfo.uid
            proof.put("edidReadUnderTargetUid", ownUid)
            if (!ownUid) fail("TARGET_UID_MISMATCH")
            if (productionSelection) {
                stage = "preference_isolation"; persist()
                activity = inst.startActivitySync(Intent(context, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)) as MainActivity
                delay(500)
                stopYouTubeChild(context)
                previousCompatibility = refreshedSettings(context).hdmiHdrCompatibilityEnabled()
                proof.put("originalPreferenceCapturedAfterChildStopped", true)
            }
            val version = context.packageManager.getPackageInfo(context.packageName, 0).versionName.orEmpty()
            proof.put("versionName", version.takeIf { it.matches(Regex("[0-9]+\\.[0-9]+\\.[0-9]+")) } ?: "unknown")
            val display = context.getSystemService(DisplayManager::class.java).getDisplay(0)
            proof.put("frameworkHdrTypes", JSONArray((display?.hdrCapabilities?.supportedHdrTypes ?: intArrayOf()).toList()))
            withContext(Dispatchers.IO) {
                try {
                    val bytes = File("/sys/class/amhdmitx/amhdmitx0/rawedid").inputStream().use { readBounded(it, 4096) }
                    proof.put("appUidEdidReadSucceeded", bytes.isNotEmpty() && bytes.size <= 4096).put("appUidEdidBytes", bytes.size)
                } catch (_: Exception) { proof.put("appUidEdidReadSucceeded", false).put("appUidEdidBytes", 0) }
            }
            before = hdmi()
            proof.put("beforeHdrReadSucceeded", before.readSucceeded).put("beforeHdrStatus", before.status)
            if (!before.readSucceeded || before.status != "SDR") fail("BASELINE_SDR_NOT_CONFIRMED")
            val screen = activity ?: inst.startActivitySync(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
            activity = screen
            val owned = YouTubeSettings(context, OWNED_PREFS)
            val activeAuth = YouTubeDeviceAuth(YouTubeAccountStore(context)); auth = activeAuth
            val activeProvider = YouTubeTvProvider(context) { activeAuth.accessToken() }; provider = activeProvider
            val preparationStarted = SystemClock.elapsedRealtime()
            var selectedPlayer: ExoPlayer? = null
            var eligible = emptySet<String>()
            stage = "preparation"; persist()
            withTimeout(60_000) {
                stage = "playback_request"; persist()
                val original = activeProvider.playback(SAMPLE, activeAuth.accessToken(), 360)
                val option = original.options.filter { it.height == 2160 && it.width == 3840 && it.hdr == "HDR10" &&
                    (it.codecs == "vp9.2" || it.codecs.startsWith("vp09.02.")) && it.id.startsWith("sabr-") && it.fps in 1..120 }.minByOrNull { it.fps }
                    ?: fail("FIXED_SAMPLE_HDR10_VP9_RENDITION_MISSING")
                val format = MediaFormat.createVideoFormat(MIME, option.width, option.height).apply {
                    setInteger(MediaFormat.KEY_FRAME_RATE, option.fps)
                    setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.VP9Profile2HDR)
                    setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT2020)
                    setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_ST2084)
                    setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED)
                }
                proof.put("requestedWidth", option.width).put("requestedHeight", option.height).put("requestedFps", option.fps)
                    .put("requestedProfile", MediaCodecInfo.CodecProfileLevel.VP9Profile2HDR).put("frameworkPolicyAllowsOption", supportedTvQuality(option, context))
                stage = "codec_capabilities"; persist()
                val capabilities = JSONArray()
                eligible = withContext(Dispatchers.IO) {
                    MediaCodecList(MediaCodecList.ALL_CODECS).codecInfos.filter { !it.isEncoder && CODEC_NAME.matches(it.name) && MIME in it.supportedTypes }
                        .take(64).mapNotNull { codec ->
                            try {
                                val caps = codec.getCapabilitiesForType(MIME)
                                val profile = caps.profileLevels.any { it.profile == MediaCodecInfo.CodecProfileLevel.VP9Profile2HDR }
                                val supported = profile && caps.isFormatSupported(format)
                                capabilities.put(JSONObject().put("name", codec.name).put("hdrProfileAdvertised", profile).put("realHdrFormatSupported", supported))
                                codec.name.takeIf { supported }
                            } catch (_: Exception) {
                                capabilities.put(JSONObject().put("name", codec.name).put("capabilityQueryFailed", true)); null
                            }
                        }.toSet()
                }
                proof.put("codecCapabilities", capabilities).put("eligibleDecoderCount", eligible.size); persist()
                if (eligible.isEmpty()) fail("NO_DECODER_SUPPORTS_REAL_HDR10_FORMAT")
                stage = "session_preparation"; persist()
                val media = if (productionSelection) {
                    val settings = YouTubeSettings(context)
                    if (previousCompatibility == null) fail("ORIGINAL_COMPATIBILITY_PREFERENCE_NOT_CAPTURED")
                    if (!settings.saveHdmiHdrCompatibilityEnabled(false)) fail("COMPATIBILITY_SETTING_SAVE_FAILED")
                    val whenDisabled = supportedTvQuality(option, context)
                    val frameworkEmpty = display?.hdrCapabilities?.supportedHdrTypes?.isEmpty() == true
                    proof.put("compatibilityDisabledAllowsOption", whenDisabled).put("fallbackPathExercised", frameworkEmpty)
                    if (frameworkEmpty && whenDisabled) fail("DISABLED_COMPATIBILITY_BYPASSED_FRAMEWORK_POLICY")
                    if (!settings.saveHdmiHdrCompatibilityEnabled(true)) fail("COMPATIBILITY_SETTING_SAVE_FAILED")
                    proof.put("compatibilityPreferenceTemporarilyChanged", true)
                    val whenEnabled = supportedTvQuality(option, context)
                    proof.put("compatibilityEnabledAllowsOption", whenEnabled); persist()
                    if (!whenEnabled) fail("PRODUCTION_HDR_CAPABILITY_GATE_REJECTED_OPTION")
                    activeProvider.selectQuality(option, original.options, original.sabr)
                } else {
                    val sdr = original.options.firstOrNull { it.id.startsWith("sabr-") && (it.hdr.isBlank() || it.hdr == "SDR") && supportedTvQuality(it, context) }
                        ?: fail("SUPPORTED_SDR_SABR_SESSION_PREPARATION_MISSING")
                    val prepared = activeProvider.selectQuality(sdr, original.options, original.sabr)
                    val config = prepared.sabr ?: fail("PREPARED_SABR_CONFIG_MISSING")
                    val originalConfig = original.sabr ?: fail("ORIGINAL_SABR_CONFIG_MISSING")
                    val videoKey = android.net.Uri.parse(option.video).lastPathSegment
                    val audioKey = android.net.Uri.parse(option.audio).lastPathSegment
                    if (!config.urlDecoded || config.id != originalConfig.id || !config.formats.any {
                            it.key == videoKey && "sabr-${it.itag}" == option.id && it.width == option.width && it.height == option.height && it.fps == option.fps && it.hdr == "HDR10" && it.codecs == option.codecs
                        } || !config.formats.any { it.key == audioKey && it.height == 0 }) fail("PREPARED_HDR_SESSION_FORMAT_MISMATCH")
                    prepared.copy(video = option.video, audio = option.audio, mime = option.mime, options = listOf(option), selectedId = option.id)
                }
                stage = "native_preparation"; persist()
                withContext(Dispatchers.Main) { screen.setContent { androidx.tv.material3.MaterialTheme {
                    NativeYouTubePlayer(media, "HDR display diagnostic", mediaHttp = activeProvider.mediaHttp(), playbackSettings = owned, startPaused = true) {}
                } } }
                while (selectedPlayer == null) {
                    selectedPlayer = withContext(Dispatchers.Main) { findPlayerView(screen.window.decorView)?.player as? ExoPlayer }
                    if (selectedPlayer == null) delay(50)
                }
                val p = requireNotNull(selectedPlayer); player = p
                withContext(Dispatchers.Main) {
                    p.stop(); p.addAnalyticsListener(analytics); p.setVideoFrameMetadataListener(metadataListener)
                    p.prepare(); p.play()
                }
                proof.put("listenersInstalledBeforeReprepare", true)
                var nextSampleAt = 0L
                var lastHdmi = Hdmi(false, "unknown")
                while (true) {
                    val elapsed = SystemClock.elapsedRealtime() - preparationStarted
                    val row = snapshot(p, elapsed)
                    if (row.getInt("errorCode") != 0) fail("PLAYER_PREPARATION_ERROR")
                    if (row.getInt("state") == Player.STATE_ENDED) fail("PLAYER_ENDED_DURING_PREPARATION")
                    if (elapsed >= nextSampleAt) { lastHdmi = hdmi(); remember(row, lastHdmi); nextSampleAt = elapsed + 5_000 }
                    if (outputMatches(row) && row.getInt("state") == Player.STATE_READY && row.getInt("videoFrames") > 5 &&
                        row.getInt("audioBuffers") > 0 && decoderName.get() in eligible && lastHdmi.status == TARGET_HDMI) break
                    delay(100)
                }
            }
            val p = requireNotNull(selectedPlayer)
            stage = "observation"; persist()
            val started = SystemClock.elapsedRealtime()
            val initial = snapshot(p, 0)
            var nextSampleAt = 0L
            withTimeout(15_000) {
                while (true) {
                    val elapsed = SystemClock.elapsedRealtime() - started
                    val row = snapshot(p, elapsed)
                    if (row.getInt("errorCode") != 0 || row.getInt("state") == Player.STATE_ENDED) fail("PLAYER_OBSERVATION_ERROR")
                    if (!outputMatches(row)) fail("ACTUAL_HDR_OUTPUT_FORMAT_MISMATCH")
                    if (decoderName.get() !in eligible) fail("ACTUAL_DECODER_NOT_CAPABILITY_VERIFIED")
                    if (elapsed >= nextSampleAt || elapsed >= 10_000) {
                        val state = hdmi(); remember(row, state); nextSampleAt = elapsed + 5_000
                        if (!state.readSucceeded || state.status != TARGET_HDMI) fail("HDMI_HDR10_NOT_ACTIVE_DURING_PLAYBACK")
                    }
                    if (elapsed >= 10_000) {
                        val mediaAdvance = row.getLong("positionMs") - initial.getLong("positionMs")
                        val videoAdvance = row.getInt("videoFrames") - initial.getInt("videoFrames")
                        val audioAdvance = row.getInt("audioBuffers") - initial.getInt("audioBuffers")
                        proof.put("observationElapsedMs", elapsed).put("mediaAdvanceMs", mediaAdvance)
                            .put("videoFramesAdvanced", videoAdvance).put("audioBuffersAdvanced", audioAdvance)
                        if (mediaAdvance <= 6000 || videoAdvance <= 0 || audioAdvance <= 0) fail("MEDIA_OUTPUT_DID_NOT_ADVANCE")
                        break
                    }
                    delay(100)
                }
            }
            proof.put("hdrPlaybackChecksPassed", true)
        } catch (failure: Throwable) {
            if (failureCode == null) failureCode = if (failure is TimeoutCancellationException) "BOUNDED_STAGE_TIMEOUT" else "STAGE_EXCEPTION"
            proof.put("failureStage", stage)
            proof.put("failureType", failure.javaClass.simpleName.takeIf { it.matches(Regex("[A-Za-z0-9_$]{1,100}")) } ?: "unknown")
        } finally {
            withContext(NonCancellable) {
                stage = "cleanup"
                try {
                    withContext(Dispatchers.Main) {
                        player?.takeIf { !it.isReleased }?.let { it.clearVideoFrameMetadataListener(metadataListener); it.removeAnalyticsListener(analytics) }
                        activity?.setContent { }
                        activity?.finish()
                    }
                    withTimeoutOrNull(2_000) {
                        while (withContext(Dispatchers.Main) { player?.isReleased == false }) delay(50)
                    }
                    withContext(Dispatchers.Main) { player?.takeIf { !it.isReleased }?.release() }
                    proof.put("playerReleased", withContext(Dispatchers.Main) { player?.isReleased ?: true })
                    var after = Hdmi(false, "unknown")
                    val releaseStarted = SystemClock.elapsedRealtime()
                    withTimeoutOrNull(5_000) {
                        do { after = hdmi(); if (after.readSucceeded && after.status == "SDR") break; delay(200) }
                        while (SystemClock.elapsedRealtime() - releaseStarted < 4_750)
                    }
                    val restored = before.status == "SDR" && after.readSucceeded && after.status == "SDR"
                    proof.put("hdr10Observed", hdrObserved).put("afterHdrReadSucceeded", after.readSucceeded).put("afterHdrStatus", after.status)
                        .put("afterHdrElapsedMs", SystemClock.elapsedRealtime() - releaseStarted).put("returnedToBaselineSdr", restored)
                    if (failureCode == null && !restored) failureCode = "HDMI_DID_NOT_RETURN_TO_BASELINE_SDR"
                } catch (_: Throwable) { if (failureCode == null) failureCode = "CLEANUP_OR_AFTER_HDR_OBSERVATION_FAILED" }
                try { provider?.close() } catch (_: Throwable) { if (failureCode == null) failureCode = "PROVIDER_CLEANUP_FAILED" }
                try { auth?.close() } catch (_: Throwable) { if (failureCode == null) failureCode = "AUTH_CLEANUP_FAILED" }
                previousCompatibility?.let { previous ->
                    try {
                        stopYouTubeChild(context)
                        val settings = refreshedSettings(context)
                        val committed = settings.saveHdmiHdrCompatibilityEnabled(previous)
                        val restored = committed && refreshedSettings(context).hdmiHdrCompatibilityEnabled() == previous
                        proof.put("compatibilityPreferenceRestored", restored)
                        if (!restored && failureCode == null) failureCode = "COMPATIBILITY_SETTING_RESTORE_FAILED"
                    } catch (_: Throwable) { if (failureCode == null) failureCode = "COMPATIBILITY_SETTING_RESTORE_FAILED" }
                }
                val cleared = context.getSharedPreferences(OWNED_PREFS, 0).edit().clear().commit()
                proof.put("ownedPreferencesCleared", cleared)
                if (!cleared && failureCode == null) failureCode = "OWNED_PREFERENCES_CLEANUP_FAILED"
                proof.put("status", if (failureCode == null) "passed" else "failed")
                failureCode?.let { proof.put("failureCode", it) }
                persist()
            }
        }
        failureCode?.let { throw AssertionError("HDR_DISPLAY_DIAGNOSTIC_$it") }
    }

    private fun outputMatches(row: JSONObject) = row.optBoolean("actualOutputPresent") && row.optLong("frameCallbacks") > 0 &&
        row.optBoolean("windowFocused") && row.optBoolean("windowShown") &&
        row.optInt("outputWidth") == 3840 && row.optInt("outputHeight") == 2160 && row.optInt("outputColorTransfer") == MediaFormat.COLOR_TRANSFER_ST2084 &&
        row.optInt("outputColorStandard") == MediaFormat.COLOR_STANDARD_BT2020 &&
        row.optInt("playerWidth") == 3840 && row.optInt("playerHeight") == 2160

    @Suppress("DEPRECATION")
    private fun refreshedSettings(context: Context): YouTubeSettings {
        context.getSharedPreferences("youtube", Context.MODE_MULTI_PROCESS)
        return YouTubeSettings(context)
    }

    private suspend fun stopYouTubeChild(context: Context) {
        val manager = context.getSystemService(ActivityManager::class.java)
        fun children() = requireNotNull(manager.runningAppProcesses).filter {
            it.processName == context.packageName + ":youtube" && it.uid == context.applicationInfo.uid
        }
        for (child in children()) {
            check(child.pid != Process.myPid())
            Process.killProcess(child.pid)
        }
        withTimeout(5_000) { while (children().isNotEmpty()) delay(100) }
    }

    private fun findPlayerView(view: View): PlayerView? {
        if (view is PlayerView) return view
        if (view is ViewGroup) repeat(view.childCount) { findPlayerView(view.getChildAt(it))?.let { found -> return found } }
        return null
    }

    /** Reads one sentinel byte beyond the bound, without retaining file contents anywhere. */
    private fun readBounded(input: InputStream, maximum: Int): ByteArray {
        val output = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(256)
        while (output.size() <= maximum) {
            val count = input.read(buffer, 0, minOf(buffer.size, maximum + 1 - output.size()))
            if (count < 0) break
            if (count == 0) break
            output.write(buffer, 0, count)
        }
        return output.toByteArray()
    }

    private companion object {
        const val SAMPLE = "LXb3EKWsInQ"
        const val MIME = "video/x-vnd.on2.vp9"
        const val TARGET_HDMI = "HDR10-GAMMA_ST2084"
        const val OWNED_PREFS = "youtube-owned-hdr-display-740"
        val CODEC_NAME = Regex("[A-Za-z0-9._-]{1,160}")
    }
}
