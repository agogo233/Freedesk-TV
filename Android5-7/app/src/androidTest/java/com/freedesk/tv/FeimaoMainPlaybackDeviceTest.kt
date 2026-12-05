package com.freedesk.tv

import android.content.ComponentName
import android.content.Intent
import android.graphics.Bitmap
import android.view.accessibility.AccessibilityNodeInfo
import androidx.lifecycle.ViewModelProvider
import androidx.media3.session.MediaController
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionToken
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.TimeUnit

/** Opt-in, fixed root only; user authorized main-app search/detail/playback on Huawei. */
class FeimaoMainPlaybackDeviceTest {
    @Test fun fixedJpysSearchDetailAndActualMainPlayer() = runBlocking<Unit> {
        assumeTrue(InstrumentationRegistry.getArguments().getString("feimaoMainPlayback") == "true")
        val inst = InstrumentationRegistry.getInstrumentation()
        val context = inst.targetContext
        val app = context.applicationContext as FreedeskApplication
        val source = app.library.sources().single { it.origin == "http://xn--z7x900a.net/tv" && it.siteKey == "csp_Jpys" }
        val proof = JSONObject().put("status", "running").put("stage", "review")
            .put("sourceId", source.id).put("profile", RestrictedDexProfiles.JPYS)
            .put("mainApplicationExecutionAuthorized", true).put("aggregatedSearchVerified", false)
        val activity = inst.startActivitySync(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
        var controller: MediaController? = null
        fun save() = File(context.filesDir, "feimao-main-playback.json").writeText(proof.toString(2))
        fun screenshot(name: String) {
            inst.uiAutomation.takeScreenshot()?.let { bitmap ->
                File(context.filesDir, name).outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }; bitmap.recycle()
            }
        }
        fun nodes(): List<AccessibilityNodeInfo> {
            inst.uiAutomation.clearCache()
            val result = mutableListOf<AccessibilityNodeInfo>()
            fun visit(node: AccessibilityNodeInfo?) { if (node == null) return; result += node; repeat(node.childCount) { visit(node.getChild(it)) } }
            visit(inst.uiAutomation.rootInActiveWindow)
            return result
        }
        suspend fun click(label: String, scroll: Boolean = false): Long {
            var clickedAt = 0L
            withTimeout(12_000) {
                while (true) {
                    val tree = nodes()
                    var node = tree.firstOrNull { it.text?.toString() == label && it.isVisibleToUser }
                    while (node != null && !node.isClickable) node = node.parent
                    val attemptedAt = android.os.SystemClock.elapsedRealtime()
                    if (node?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true) { clickedAt = attemptedAt; break }
                    if (scroll) tree.firstOrNull { it.isScrollable }?.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
                    delay(150)
                }
            }
            delay(300)
            return clickedAt
        }
        try {
            withTimeout(110_000) {
                val model = withContext(Dispatchers.Main) { ViewModelProvider(activity)[AppModel::class.java] }
                withTimeout(5000) { while (model.state.value.sources.none { it.id == source.id }) delay(50) }
                withContext(Dispatchers.Main) { model.page("来源"); model.inspectRuntime(source) }
                withTimeout(30_000) { while (model.state.value.busy) delay(50) }
                val inspection = model.state.value.runtimePreview?.second ?: error(model.state.value.message)
                RestrictedDexProfiles.validate(source, inspection)
                assertEquals("b169ae61cf618e7637b0687f91e594796546dc2903a6c921eed7404bdfa33007", inspection.sha256)
                proof.put("rootSha256", inspection.sha256).put("configDigest", source.configDigest)
                click("我已核查并信任，允许此摘要执行")
                withTimeout(5000) { while (model.state.value.busy || !app.library.source(source.id)!!.runtimeApproved) delay(50) }
                val approved = app.library.source(source.id)!!
                assertEquals(source.configDigest, approved.runtimeConfigDigest)
                proof.put("mainExecutionApproved", true).put("stage", "search"); save()
                val start = android.os.SystemClock.elapsedRealtime()
                withContext(Dispatchers.Main) { model.selectRepository(approved.origin); model.page("搜索"); model.search("斯图尔特未能拯救世界") }
                withTimeout(35_000) { while (model.state.value.busy) delay(50) }
                assertEquals(listOf(approved.id), model.state.value.searchStatuses.map { it.sourceId })
                val results = model.state.value.items
                proof.put("searchDurationMs", android.os.SystemClock.elapsedRealtime() - start).put("searchCount", results.size)
                    .put("aggregatedSearchVerified", true).put("searchSourceCount", model.state.value.searchStatuses.size)
                    .put("activeRepository", model.state.value.activeRepository)
                val candidate = results.firstOrNull() ?: error("金牌搜索返回空列表：${model.state.value.message}")
                proof.put("selectedTitle", candidate.title).put("stage", "detail"); save()
                withContext(Dispatchers.Main) { model.page("搜索"); model.detail(candidate) }
                withTimeout(30_000) { while (model.state.value.busy) delay(50) }
                val detail = model.state.value.detail ?: error(model.state.value.message)
                val line = detail.lines.firstOrNull { it.episodes.isNotEmpty() } ?: error("详情无剧集")
                val episode = line.episodes.first()
                proof.put("lineCount", detail.lines.size).put("episode", episode.name)
                val future = withContext(Dispatchers.Main) { MediaController.Builder(context, SessionToken(context, ComponentName(context, PlaybackService::class.java))).buildAsync() }
                controller = withContext(Dispatchers.IO) { future.get(10, TimeUnit.SECONDS) }
                val c = controller!!
                suspend fun diagnostics() = withContext(Dispatchers.Main) {
                    c.sendCustomCommand(SessionCommand(PLAYBACK_DIAGNOSTICS, android.os.Bundle.EMPTY), android.os.Bundle.EMPTY)
                }.let { withContext(Dispatchers.IO) { it.get(5, TimeUnit.SECONDS) }.extras }
                val baselineFrames = diagnostics().getLong("videoFrames")
                delay(500); screenshot("feimao-main-detail.png")
                proof.put("stage", "playback"); save()
                val playStart = click(episode.name, scroll = true)
                var frames = 0L; var position = 0L
                withTimeout(40_000) {
                    while (true) {
                        val stats = diagnostics()
                        frames = stats.getLong("videoFrames") - baselineFrames
                        position = stats.getLong("nativePositionMs")
                        val currentMatches = withContext(Dispatchers.Main) { c.currentMediaItem?.mediaMetadata?.extras?.getString("media")?.let { Media.from(JSONObject(it)).id == detail.id } == true }
                        if (currentMatches && frames >= 24 && position > 5000 && stats.getBoolean("nativePlaying") && stats.getInt("surfaceWidth") > 0) break
                        val error = withContext(Dispatchers.Main) { c.playerError }
                        if (error != null) throw error
                        delay(150)
                    }
                }
                delay(2500); screenshot("feimao-main-playing.png")
                val size = withContext(Dispatchers.Main) { c.videoSize }
                val rendered = diagnostics()
                val currentId = withContext(Dispatchers.Main) { c.currentMediaItem!!.mediaId }
                assertEquals(currentId, rendered.getString("firstFrameMediaId"))
                assertTrue(rendered.getBoolean("loadTimingKnown"))
                assertTrue(rendered.getBoolean("sourceResolutionRequired"))
                assertTrue(rendered.getLong("sourceResolutionMs", -1) >= 0)
                assertTrue(rendered.getLong("selectedToFirstFrameMs", -1) >= 0)
                val firstFrameMs = rendered.getLong("firstFrameElapsedRealtimeMs") - playStart
                assertTrue(firstFrameMs >= 0)
                proof.put("status", "passed").put("stage", "complete").put("videoFrames", frames)
                    .put("positionMs", position).put("width", size.width).put("height", size.height)
                    .put("clickToPlaybackEvidenceMs", android.os.SystemClock.elapsedRealtime() - playStart)
                    .put("clickToFirstRenderedFrameMs", firstFrameMs).put("firstFrameSource", "Media3 onRenderedFirstFrame callback")
                    .put("sourceResolutionMs", rendered.getLong("sourceResolutionMs"))
                    .put("selectedToFirstFrameMs", rendered.getLong("selectedToFirstFrameMs"))
                    .put("completedLoadBytes", rendered.getLong("completedLoadBytes"))
                    .put("completedLoadDurationMs", rendered.getLong("completedLoadDurationMs"))
                    .put("completedLoads", rendered.getInt("completedLoads")).put("mediaLoadErrors", rendered.getInt("mediaLoadErrors"))
                    .put("actualDetailEpisodeActionClicked", true).put("mainMedia3PlaybackVerified", true)
                save()
            }
        } catch (failure: Throwable) {
            proof.put("status", "failed").put("errorType", failure.javaClass.simpleName).put("error", failure.message?.take(200))
            screenshot("feimao-main-failure.png"); save(); throw failure
        } finally {
            withContext(Dispatchers.Main) { controller?.let { it.pause(); it.stop(); it.clearMediaItems(); it.release() }; activity.finish() }
            app.sourceRuntime.reset()
        }
    }
}
