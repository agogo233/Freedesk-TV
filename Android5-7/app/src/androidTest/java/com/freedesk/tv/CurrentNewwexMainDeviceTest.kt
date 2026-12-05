@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
package com.freedesk.tv

import android.content.ComponentName
import android.content.Intent
import androidx.activity.compose.setContent
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.session.*
import androidx.media3.ui.PlayerView
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/** Current URL, exact reviewed root, temporary source; existing user repositories are preserved. */
class CurrentNewwexMainDeviceTest {
    @Test fun mainProtectedRuntimeSearchesDetailsAndPlays() = runBlocking<Unit> {
        val args = InstrumentationRegistry.getArguments()
        val eggp = args.getString("currentEggpMainSearch") == "true"
        val feimao = args.getString("currentFeimaoGuaziMainSearch") == "true"
        val newwex = args.getString("currentNewwexMainSearch") == "true"
        assumeTrue(eggp || feimao || newwex)
        require(listOf(eggp, feimao, newwex).count { it } == 1)
        val eggpKey = args.getString("currentEggpSiteKey") ?: "瓜子影视"
        val eggpLabels = mapOf("瓜子影视" to "guazi", "爱看机器人" to "ikanbot", "热播影视" to "apprj", "荐片" to "jianpian",
            "剧圈99" to "app99", "天堂" to "tiantang", "苹果" to "pingguo", "双星" to "shuangxing", "独播影视" to "duboku")
        if (eggp) require(eggpKey in eggpLabels)
        val rootSha = when { feimao -> "6147c81ecbb15a9d77bc606f57382aa0d0434c3da255da8113350d25135c88c2"; eggp -> EggpDexProfile.ROOT_SHA; else -> ProtectedDexProfiles.ROOT_SHA }
        val configUrl = when { feimao -> "https://example.org/sample-d.json"; eggp -> "https://example.org/sample-c.json"; else -> "https://example.org/sample-a.json" }
        val sourceKey = when { feimao -> "csp_Gz360"; eggp -> eggpKey; else -> "WexAiGuaZi" }
        val proofName = when { feimao -> "current-feimao-guazi-main"; eggp && eggpKey != "瓜子影视" -> "current-eggp-${eggpLabels.getValue(eggpKey)}-main"; eggp -> "current-eggp-main"; else -> "current-newwex-main" }
        val inst = InstrumentationRegistry.getInstrumentation(); val context = inst.targetContext
        val app = context.applicationContext as FreedeskApplication
        val repo = CatalogRepository(context); val artifacts = RuntimeArtifacts(context)
        // A dedicated origin keeps the research repository out of the user's real one; ids derive
        // from the origin, so the source cannot collide with a saved site either.
        val testOrigin = "$configUrl#research-673"
        var testSourceId: String? = null
        val existed = artifacts.file(rootSha).exists()
        var controller: MediaController? = null; var activity: MainActivity? = null
        var ownedPlayback = false; var historyId: String? = null
        val proof = JSONObject().put("status", "running").put("rootSha256", rootSha)
            .put("sourceConfigUrl", configUrl).put("siteKey", sourceKey).put("keyword", "庆余年").put("playbackVerified", false)
        fun stage(value: String) { proof.put("phase", value); File(context.filesDir, "$proofName.json").writeText(proof.toString(2)) }
        try {
            withTimeout(140_000) {
                stage("read-current-config")
                val config = repo.fetchResponse(configUrl)
                stage("save-research-repository")
                // Repository-parser sites need a matching revision; a leftover one from an
                // interrupted run is cleared first so the revision always starts at 1.
                app.library.previewRepositoryDeletion(testOrigin)?.let(app.library::deleteRepository)
                proof.put("researchRevision", app.library.saveSnapshot(testOrigin, "research-673", config.text, config.url))
                val raw = CatalogParser.import(config.text, testOrigin, config.url)
                    .sources.single { it.siteKey == sourceKey }
                val id = raw.id
                testSourceId = id
                assertNull(app.library.source(id))
                stage("inspect-current-root")
                val root = repo.fetchRuntime(raw).bytes
                val inspection = artifacts.stage(raw, root)
                assertEquals(rootSha, inspection.sha256)
                assertTrue(when { feimao -> inspection.restrictedDexProfile == RestrictedDexProfiles.GZ360_CURRENT; eggp -> inspection.eggpDexExecutable; else -> inspection.protectedDexExecutable })
                assertFalse(raw.runtimeApproved)
                val source = raw.copy(runtimeSha256 = inspection.sha256, runtimeConfigDigest = raw.configDigest,
                    runtimeApprovedAt = System.currentTimeMillis(), webParseApproved = true)
                app.library.saveSources(listOf(source))
                stage("home")
                val homeText = app.sourceRuntime.call(source, "home", JSONObject().put("_hostTrace", true))
                val home = try { CatalogParser.json(homeText, source) } catch (failure: IllegalArgumentException) {
                    // Lengths only: a filters block can carry source URLs or tokens.
                    proof.put("filterShape", filterShape(homeText))
                    throw failure
                }
                proof.put("homeClassCount", home.categories.size)
                stage("search")
                val page = repo.page(source, query = "庆余年")
                assertTrue("Protected source returned an empty search", page.media.isNotEmpty())
                proof.put("searchCount", page.media.size).put("uniqueSearchIds", page.media.map { it.id }.distinct().size).put("firstTitle", page.media.first().title)
                stage("detail")
                val detail = repo.page(source, detail = page.media.first().remoteId).media.first()
                val line = detail.lines.first { it.episodes.isNotEmpty() }; val episode = line.episodes.first()
                proof.put("detailLineCount", detail.lines.size).put("firstEpisode", episode.name)
                stage("resolve-player")
                val resolved = repo.resolve(source, episode, line.name)
                assertTrue(resolved.url.startsWith("http"))
                proof.put("playerResolved", true).put("resolvedUrlScheme", java.net.URI(resolved.url).scheme)
                val playbackArg = when { feimao -> "currentFeimaoGuaziMainPlayback"; eggp -> "currentEggpMainPlayback"; else -> "currentNewwexMainPlayback" }
                if (args.getString(playbackArg) == "true") {
                    stage("connect-player")
                    val pending = withContext(Dispatchers.Main) { MediaController.Builder(context,
                        SessionToken(context, ComponentName(context, PlaybackService::class.java))).buildAsync() }
                    val player = withContext(Dispatchers.IO) { pending.get(10, java.util.concurrent.TimeUnit.SECONDS) }
                    controller = player
                    withContext(Dispatchers.Main) { check(player.mediaItemCount == 0) { "The user queue must be empty before the playback probe" } }
                    val screen = inst.startActivitySync(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
                    activity = screen
                    var view: PlayerView? = null
                    withContext(Dispatchers.Main) { screen.setContent {
                        AndroidView(factory = { ctx -> videoPlayerView(ctx, true).apply { this.player = player; view = this } })
                    } }
                    suspend fun stats(): android.os.Bundle {
                        val result = withContext(Dispatchers.Main) { player.sendCustomCommand(SessionCommand(PLAYBACK_DIAGNOSTICS, android.os.Bundle.EMPTY), android.os.Bundle.EMPTY) }
                        return withContext(Dispatchers.IO) { result.get(5, java.util.concurrent.TimeUnit.SECONDS).extras }
                    }
                    val baseline = stats().getLong("videoFrames")
                    ownedPlayback = true; historyId = detail.id
                    stage("render-actual-video")
                    withContext(Dispatchers.Main) { player.setMediaItem(playbackItem(detail, episode, line.name)); player.prepare(); player.play() }
                    val rendered = withTimeout(50_000) {
                        while (true) {
                            withContext(Dispatchers.Main) { player.playerError }?.let { throw it }
                            val state = stats()
                            if (state.getLong("videoFrames") - baseline >= 24 && state.getLong("nativePositionMs") > 5000 && state.getBoolean("nativePlaying")) return@withTimeout state
                            delay(150)
                        }
                        error("Unreachable")
                    }
                    proof.put("decodedFrames", rendered.getLong("videoFrames") - baseline).put("positionMs", rendered.getLong("nativePositionMs"))
                    stage("verify-video-pixels")
                    withTimeout(8000) {
                        while (true) {
                            val bitmap = withContext(Dispatchers.Main) { (view?.videoSurfaceView as? android.view.TextureView)?.bitmap }
                            if (bitmap != null) {
                                try {
                                    val colors = (1..9).flatMap { x -> (1..9).map { y -> bitmap.getPixel(bitmap.width * x / 10, bitmap.height * y / 10) } }.toSet()
                                    if (colors.size >= 3 && colors.any { android.graphics.Color.red(it) + android.graphics.Color.green(it) + android.graphics.Color.blue(it) > 60 }) {
                                        File(context.filesDir, "$proofName-video.png").outputStream().use { bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
                                        proof.put("actualTexturePixelsVerified", true).put("playbackVerified", true)
                                        break
                                    }
                                } finally { bitmap.recycle() }
                            }
                            delay(200)
                        }
                    }
                    if (args.getString("currentEggpDepth") == "true") {
                        suspend fun advance(minFrames: Long, minPositionMs: Long, timeoutMs: Long): android.os.Bundle {
                            val from = stats().getLong("videoFrames")
                            return withTimeout(timeoutMs) {
                                while (true) {
                                    withContext(Dispatchers.Main) { player.playerError }?.let { throw it }
                                    val current = stats()
                                    if (current.getLong("videoFrames") - from >= minFrames &&
                                        current.getLong("nativePositionMs") >= minPositionMs && current.getBoolean("nativePlaying")) return@withTimeout current
                                    delay(200)
                                }
                                error("Unreachable")
                            }
                        }
                        // 1) 换集：解析并播放同线第二集，要求帧与进度都前进。
                        val nextEpisode = line.episodes.getOrNull(1)
                        if (nextEpisode == null) proof.put("depthNextEpisode", "no-second-episode")
                        else {
                            stage("depth-next-episode")
                            // Mirror the fixed production flow: stop the old stream before the new
                            // resolve so weak devices are not decoding while parsing.
                            withContext(Dispatchers.Main) { player.pause() }
                            repo.resolve(source, nextEpisode, line.name)
                            val before = stats().getLong("videoFrames")
                            withContext(Dispatchers.Main) { player.setMediaItem(playbackItem(detail, nextEpisode, line.name)); player.prepare(); player.play() }
                            val next = advance(24, 3_000, 45_000)
                            proof.put("depthNextEpisode", true).put("depthNextEpisodeName", nextEpisode.name)
                                .put("depthNextEpisodeFrames", next.getLong("videoFrames") - before)
                                .put("depthNextEpisodePositionMs", next.getLong("nativePositionMs"))
                        }
                        // 2) 拖动：跳到 40 秒并确认实际进度跟上，不是只改了目标值。
                        stage("depth-seek")
                        val seekTarget = 40_000L
                        withContext(Dispatchers.Main) { player.seekTo(seekTarget) }
                        val seeked = withTimeout(25_000) {
                            while (true) {
                                withContext(Dispatchers.Main) { player.playerError }?.let { throw it }
                                val current = stats()
                                if (current.getLong("nativePositionMs") >= seekTarget - 2_000) return@withTimeout current
                                delay(200)
                            }
                            error("Unreachable")
                        }
                        proof.put("depthSeekTargetMs", seekTarget).put("depthSeekPositionMs", seeked.getLong("nativePositionMs"))
                        // 3) 换线：换到另一条有剧集的线路，同样要求真实出帧。
                        val altLine = detail.lines.firstOrNull { it.name != line.name && it.episodes.isNotEmpty() }
                        if (altLine == null) proof.put("depthSwitchLine", "single-line")
                        else {
                            stage("depth-switch-line")
                            val altEpisode = altLine.episodes.first()
                            withContext(Dispatchers.Main) { player.pause() }
                            repo.resolve(source, altEpisode, altLine.name)
                            val before = stats().getLong("videoFrames")
                            withContext(Dispatchers.Main) { player.setMediaItem(playbackItem(detail, altEpisode, altLine.name)); player.prepare(); player.play() }
                            val alt = advance(24, 3_000, 50_000)
                            proof.put("depthSwitchLine", true).put("depthSwitchLineName", altLine.name)
                                .put("depthSwitchLineFrames", alt.getLong("videoFrames") - before)
                                .put("depthSwitchLinePositionMs", alt.getLong("nativePositionMs"))
                        }
                        // 4) 连续 60 秒：进度必须真实推进，不能只是进程活着。
                        stage("depth-60s")
                        val start60 = stats(); val startFrames = start60.getLong("videoFrames"); val startPosition = start60.getLong("nativePositionMs")
                        withContext(Dispatchers.Main) { player.play() }
                        delay(60_000)
                        val end60 = stats()
                        val advanced = end60.getLong("nativePositionMs") - startPosition
                        proof.put("depth60sFrames", end60.getLong("videoFrames") - startFrames)
                            .put("depth60sAdvancedMs", advanced).put("depth60sPlaying", end60.getBoolean("nativePlaying"))
                        assertTrue("连续播放 60 秒进度未推进：advanced=${advanced}ms", advanced >= 45_000)
                    }
                }
                proof.put("status", "passed"); stage("complete")
            }
        } catch (failure: Throwable) {
            proof.put("status", "failed").put("errorClass", failure.javaClass.name)
                .put("hostMessage", failure.message?.takeIf { it.startsWith("来源执行失败") }?.take(500))
            stage(proof.optString("phase")); throw failure
        } finally {
            withContext(Dispatchers.Main) {
                activity?.setContent {}
                controller?.let { player -> if (ownedPlayback) { player.pause(); player.stop(); player.clearMediaItems() }; player.release() }
                activity?.finish()
            }
            app.sourceRuntime.reset(); testSourceId?.let(app.library::deleteSource)
            historyId?.let(app.library::deleteHistory)
            app.library.previewRepositoryDeletion(testOrigin)?.let(app.library::deleteRepository)
            if (!existed) artifacts.file(rootSha).delete()
        }
    }
}

/**
 * Bounded shape of a rejected `filters` block: counts, string lengths and the coordinates that
 * break the current limits. Never the source text, so a failing site cannot leak URLs or tokens.
 */
private fun filterShape(text: String): String {
    val root = runCatching { JSONObject(text).optJSONObject("filters") }.getOrNull() ?: return "no-filters"
    fun length(row: JSONObject, key: String) = if (row.has(key) && !row.isNull(key)) row.optString(key).length else -1
    var categories = 0; var rows = 0; var options = 0; var maxLabel = 0; var maxValue = 0
    val issues = mutableListOf<String>()
    for (category in root.keys().asSequence()) {
        categories++
        val group = root.optJSONArray(category) ?: continue
        for (index in 0 until group.length()) {
            val row = group.optJSONObject(index) ?: continue
            rows++
            val values = row.optJSONArray("value") ?: continue
            for (option in 0 until values.length()) {
                options++
                val entry = values.optJSONObject(option)
                if (entry == null) { issues += "cat${category.length}:r$index:o$option non-object"; continue }
                val label = length(entry, "n"); val value = length(entry, "v")
                if (label > maxLabel) maxLabel = label
                if (value > maxValue) maxValue = value
                if (label !in 1..128 || value > 1024) issues += "cat${category.length}:r$index:o$option n=$label v=$value"
            }
        }
    }
    return "cats=$categories rows=$rows options=$options maxN=$maxLabel maxV=$maxValue issues=${issues.size} " +
        issues.take(10).joinToString(";")
}
