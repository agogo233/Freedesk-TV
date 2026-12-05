package com.freedesk.compatlab

import android.content.Intent
import android.graphics.Bitmap
import android.media.MediaPlayer
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Explicit opt-in only. Human authorized direct search, detail and playback testing of the fixed config. */
class FeimaoPlaybackDeviceTest {
    @Test fun searchDetailResolveAndRenderFirstReturnedEpisode() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        assumeTrue(InstrumentationRegistry.getArguments().getString("feimaoPlayback") == "true")
        val context = instrumentation.targetContext
        val reportFile = File(context.filesDir, "feimao-playback.json")
        val report = JSONObject().put("status", "running").put("mainApplicationApprovalGranted", false)
        val skipPackageInit = InstrumentationRegistry.getArguments().getString("feimaoSkipPackageInit") == "true"
        report.put("packageInitInvoked", !skipPackageInit)
        var phase = "prepare"
        fun persist() { report.put("stage", phase); reportFile.writeText(report.toString(2)) }
        val watchdog = Executors.newSingleThreadScheduledExecutor()
        watchdog.schedule({ android.os.Process.killProcess(android.os.Process.myPid()) }, 90, TimeUnit.SECONDS)
        val sourceDeadline = watchdog.schedule({ android.os.Process.killProcess(android.os.Process.myPid()) }, 30, TimeUnit.SECONDS)
        var activity: PlaybackLabActivity? = null
        var player: MediaPlayer? = null
        try {
            persist()
            if (skipPackageInit) {
                val secondary = File(context.filesDir, "soproxy-android-arm64.so")
                require(secondary.canonicalFile.parentFile == context.filesDir.canonicalFile)
                if (secondary.exists()) {
                    require(LabRuntime.hash(secondary.readBytes()) == "9a5bb61c2a0854b8a8a989b348f8b442b0f075ad9ce22802e26771474134fe33")
                    require(secondary.delete())
                }
                require(!secondary.exists()); report.put("knownSecondaryRemovedBeforeRun", true); persist()
            }
            val site = LabRuntime.sites(2).single { it.key == "csp_Jpys" }
            val prepared = LabRuntime.prepare(site)
            report.put("rootSha256", prepared.sha256).put("siteKey", site.key)
            val result = LabRuntime.search(context, prepared, "斯图尔特未能拯救世界", packageInit = !skipPackageInit, afterSearch = { spider, candidates ->
                require(candidates.length() > 0) { "No candidates" }
                val candidate = candidates.getJSONObject(0)
                report.put("selectedTitle", candidate.optString("vod_name")).put("searchCount", candidates.length())
                phase = "detail"; persist()
                val detail = JSONObject(spider.detailContent(listOf(candidate.getString("vod_id")))).getJSONArray("list").getJSONObject(0)
                val lines = detail.getString("vod_play_url").split("$$$")
                val lineNames = detail.optString("vod_play_from").split("$$$")
                val line = lines.indexOfFirst { it.isNotBlank() }; require(line >= 0)
                val episode = lines[line].split('#').first { it.isNotBlank() }
                val episodeId = episode.substringAfter('$', episode)
                report.put("lineCount", lines.size).put("episodeName", episode.substringBefore('$'))
                phase = "resolve-player"; persist()
                val resolved = JSONObject(spider.playerContent(lineNames.getOrElse(line) { "" }, episodeId, emptyList()))
                report.put("playerParse", resolved.optInt("parse", 0)).put("playerJx", resolved.optInt("jx", 0))
                    .put("hasPlayUrlPrefix", resolved.optString("playUrl").isNotBlank())
                persist()
                require(resolved.optInt("parse", 0) == 0 && resolved.optInt("jx", 0) == 0 && resolved.optString("playUrl").isBlank()) { "Web parsing required" }
                val url = resolved.getString("url")
                val uri = java.net.URI(url); require(uri.scheme in setOf("https", "http") && uri.userInfo == null && !uri.host.isNullOrBlank())
                val rawHeader = resolved.opt("header")
                val header = when (rawHeader) { is JSONObject -> rawHeader; is String -> if (rawHeader.isBlank()) JSONObject() else JSONObject(rawHeader); else -> JSONObject() }
                require(header.length() <= 32)
                val headers = header.keys().asSequence().filter { it.lowercase() in setOf("user-agent", "referer", "origin", "accept", "cookie", "authorization") }
                    .associateWith { header.getString(it).also { value -> require(value.length <= 8192 && '\r' !in value && '\n' !in value) } }
                sourceDeadline.cancel(false)
                phase = "video-prepare"; persist()
                activity = instrumentation.startActivitySync(Intent(context, PlaybackLabActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as PlaybackLabActivity
                val surface = CountDownLatch(1)
                instrumentation.runOnMainSync {
                    if (activity!!.video.holder.surface.isValid) surface.countDown()
                    else activity!!.video.holder.addCallback(object : android.view.SurfaceHolder.Callback {
                        override fun surfaceCreated(holder: android.view.SurfaceHolder) { surface.countDown() }
                        override fun surfaceChanged(holder: android.view.SurfaceHolder, format: Int, width: Int, height: Int) {}
                        override fun surfaceDestroyed(holder: android.view.SurfaceHolder) {}
                    })
                }
                require(surface.await(5, TimeUnit.SECONDS))
                val rendered = CountDownLatch(1); var videoRendered = false; var error = ""; var width = 0; var height = 0
                instrumentation.runOnMainSync {
                    player = MediaPlayer().apply {
                        setDisplay(activity!!.video.holder)
                        setOnVideoSizeChangedListener { _, w, h -> width = w; height = h }
                        setOnPreparedListener { it.start() }
                        setOnInfoListener { _, what, _ -> if (what == MediaPlayer.MEDIA_INFO_VIDEO_RENDERING_START) { videoRendered = true; rendered.countDown() }; false }
                        setOnErrorListener { _, what, extra -> error = "$what/$extra"; rendered.countDown(); true }
                        setDataSource(context, android.net.Uri.parse(url), headers); prepareAsync()
                    }
                }
                val finished = rendered.await(40, TimeUnit.SECONDS)
                val playback = JSONObject().put("videoRendered", videoRendered).put("width", width).put("height", height)
                    .put("renderWaitCompleted", finished).put("playerErrorCodes", error)
                report.put("playback", playback); persist()
                if (videoRendered) {
                    android.os.SystemClock.sleep(1500)
                    instrumentation.runOnMainSync { playback.put("positionMs", player!!.currentPosition).put("isPlaying", player!!.isPlaying) }
                    instrumentation.uiAutomation.takeScreenshot()?.let { bitmap ->
                        File(context.filesDir, "feimao-playback.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }; bitmap.recycle()
                    }
                }
                playback
            }, stage = { if (it == "释放站点") report.put("cleanupEntered", true) else phase = it; persist() })
            if (skipPackageInit) {
                val secondaryExists = File(context.filesDir, "soproxy-android-arm64.so").exists()
                val mapped = File("/proc/self/maps").readLines().any { it.contains("soproxy") }
                report.put("secondaryFileExistsAfterRun", secondaryExists).put("goProxyMappedAfterRun", mapped)
                require(!secondaryExists && !mapped)
            }
            report.put("sourceResult", result).put("status", if (result.optBoolean("playbackVerified")) "passed" else "playback-failed")
            persist(); assertTrue("No video rendered; inspect proof stage", result.optBoolean("playbackVerified"))
        } catch (failure: Throwable) {
            report.put("status", "failed").put("exceptionTypes", org.json.JSONArray(generateSequence(failure) { it.cause }.take(6).map { it.javaClass.name }.toList()))
            persist(); throw failure
        } finally {
            instrumentation.runOnMainSync { player?.release(); activity?.finish() }
            // Absolute watchdog remains active until the host force-stops this isolated process.
        }
    }
}
