@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
package com.freedesk.tv

import android.content.ComponentName
import android.content.Intent
import androidx.activity.compose.setContent
import androidx.compose.runtime.*
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.session.*
import androidx.media3.ui.PlayerView
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/** Current requested URL and exact reviewed root; package init/GoProxy remain excluded. */
class CurrentFeimaoMainSearchDeviceTest {
    @Test fun currentJpysUsesMainSourceServiceAndActualFirstPageSearch() = runBlocking<Unit> {
        assumeTrue(InstrumentationRegistry.getArguments().getString("currentFeimaoMainSearch") == "true")
        val inst = InstrumentationRegistry.getInstrumentation(); val context = inst.targetContext
        val app = context.applicationContext as FreedeskApplication; val repo = CatalogRepository(context)
        val id = "research-current-feimao-jpys"; assertNull(app.library.source(id))
        val expected = "6147c81ecbb15a9d77bc606f57382aa0d0434c3da255da8113350d25135c88c2"
        val artifacts = RuntimeArtifacts(context); val existed = artifacts.file(expected).exists()
        val productionScreen = InstrumentationRegistry.getArguments().getString("currentFeimaoProductionScreen") == "true"
        val cachedMetadata = InstrumentationRegistry.getArguments().getString("currentFeimaoCachedMetadata") == "true"
        val preferences = context.getSharedPreferences("playback", 0)
        val hadCompatibility = preferences.contains("compatibilityOutput"); val oldCompatibility = preferences.getBoolean("compatibilityOutput", false)
        var activity: MainActivity? = null; var controller: MediaController? = null; var ownedPlayback = false; var historyId: String? = null
        val proof = JSONObject().put("status", "running").put("packageInitSkipped", true).put("goProxyExcluded", true)
            .put("playbackVerified", false).put("sourceUrl", "http://xn--z7x900a.net/tv")
            .put("configurationAndRuntimeFromRecordedSnapshot", cachedMetadata).put("searchDetailAndMediaAreLive", true)
        fun save() = File(context.filesDir, "current-feimao-main-search.json").writeText(proof.toString(2))
        save()
        try {
            withTimeout(95_000) {
                val config = if (cachedMetadata) CatalogRepository.Response(inst.context.assets.open("research/feimao-config-614.json").use { it.readBytes() }, "http://xn--z7x900a.net/tv")
                    else repo.fetchResponse("http://xn--z7x900a.net/tv")
                val raw = CatalogParser.import(config.text, "http://xn--z7x900a.net/tv", config.url).sources.single { it.siteKey == "csp_Jpys" }.copy(id = id)
                val root = if (cachedMetadata) inst.context.assets.open("research/feimao-root-614.jar").use { it.readBytes() } else repo.fetchRuntime(raw).bytes
                val inspection = artifacts.stage(raw, root)
                assertEquals(expected, inspection.sha256); assertEquals(RestrictedDexProfiles.JPYS_CURRENT, inspection.restrictedDexProfile)
                proof.put("rootSha256", inspection.sha256).put("md5HintMismatch", inspection.md5HintMismatch).put("stage", "search"); save()
                val source = raw.copy(runtimeSha256 = inspection.sha256, runtimeConfigDigest = raw.configDigest, runtimeApprovedAt = System.currentTimeMillis())
                app.library.saveSources(listOf(source))
                val start = android.os.SystemClock.elapsedRealtime()
                val text = app.sourceRuntime.call(source, "search", JSONObject().put("query", "斯图尔特未能拯救世界").put("page", 1).put("_hostTrace", true))
                val page = CatalogParser.json(text, source)
                proof.put("searchMs", android.os.SystemClock.elapsedRealtime() - start).put("searchCount", page.media.size)
                    .put("titles", JSONArray(page.media.map { it.title })).put("stage", "search-returned"); save()
                assertTrue("Current Jpys returned no matches", page.media.isNotEmpty())
                if (InstrumentationRegistry.getArguments().getString("currentFeimaoMainPlayback") == "true") {
                    proof.put("stage", "detail"); save()
                    val candidate = page.media.first()
                    val detail = repo.page(source, detail = candidate.remoteId).media.first()
                    val line = detail.lines.first { it.episodes.isNotEmpty() }; val episode = line.episodes.first()
                    proof.put("selectedTitle", detail.title).put("lineCount", detail.lines.size).put("episode", episode.name).put("stage", "playback"); save()
                    val future = withContext(Dispatchers.Main) { MediaController.Builder(context, SessionToken(context, ComponentName(context, PlaybackService::class.java))).buildAsync() }
                    val player = withContext(Dispatchers.IO) { future.get(10, java.util.concurrent.TimeUnit.SECONDS) }; controller = player
                    withContext(Dispatchers.Main) { check(player.mediaItemCount == 0) { "Test requires an empty queue" } }
                    val screen = inst.startActivitySync(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
                    activity = screen
                    var playerView: PlayerView? = null
                    val textureProbe = InstrumentationRegistry.getArguments().getString("currentFeimaoTextureProbe") == "true"
                    proof.put("surfaceType", if (textureProbe) "TextureView" else "SurfaceView")
                    if (productionScreen) preferences.edit().putBoolean("compatibilityOutput", false).commit()
                    withContext(Dispatchers.Main) { screen.setContent {
                        if (productionScreen) androidx.tv.material3.MaterialTheme {
                            PlaybackScreen(player, {}, 0, {}, {})
                        } else AndroidView(factory = { ctx -> videoPlayerView(ctx, textureProbe).apply { useController = false; this.player = player; playerView = this } })
                    } }
                    fun findPlayer(view: android.view.View): PlayerView? {
                        if (view is PlayerView && view.isAttachedToWindow) return view
                        if (view is android.view.ViewGroup) repeat(view.childCount) { index -> findPlayer(view.getChildAt(index))?.let { return it } }
                        return null
                    }
                    suspend fun stats(): android.os.Bundle {
                        val pending = withContext(Dispatchers.Main) { player.sendCustomCommand(SessionCommand(PLAYBACK_DIAGNOSTICS, android.os.Bundle.EMPTY), android.os.Bundle.EMPTY) }
                        return withContext(Dispatchers.IO) { pending.get(5, java.util.concurrent.TimeUnit.SECONDS).extras }
                    }
                    val baseline = stats().getLong("videoFrames"); val started = android.os.SystemClock.elapsedRealtime()
                    ownedPlayback = true; historyId = detail.id
                    withContext(Dispatchers.Main) { player.setMediaItem(playbackItem(detail, episode, line.name)); player.prepare(); player.play() }
                    val rendered = withTimeout(40_000) {
                        var found: android.os.Bundle
                        while (true) {
                            found = stats()
                            val error = withContext(Dispatchers.Main) { player.playerError }; if (error != null) throw error
                            if (found.getLong("videoFrames") - baseline >= 24 && found.getLong("nativePositionMs") > 5000 && found.getBoolean("nativePlaying") && found.getInt("surfaceWidth") > 0) break
                            delay(150)
                        }; found
                    }
                    assertEquals(withContext(Dispatchers.Main) { player.currentMediaItem?.mediaId }, rendered.getString("firstFrameMediaId"))
                    assertTrue(rendered.getBoolean("sourceResolutionRequired")); assertTrue(rendered.getLong("sourceResolutionMs", -1) >= 0)
                    val firstFrame = rendered.getLong("firstFrameElapsedRealtimeMs") - started; assertTrue(firstFrame >= 0)
                    proof.put("decoderCallbacksVerified", true).put("firstRenderedFrameMs", firstFrame)
                        .put("videoFrames", rendered.getLong("videoFrames") - baseline).put("positionMs", rendered.getLong("nativePositionMs"))
                        .put("stage", "surface-pixels"); save()
                    if (productionScreen) {
                        val before = withContext(Dispatchers.Main) { Triple(player.currentMediaItem!!.mediaId, player.currentPosition, player.playWhenReady) }
                        if (nodes().none { it.text?.toString() == "更多" && it.isVisibleToUser }) inst.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_DPAD_DOWN)
                        click("更多"); click("兼容显示：关", scroll = true)
                        withTimeout(5000) { while (!withContext(Dispatchers.Main) { findPlayer(screen.window.decorView)?.videoSurfaceView is android.view.TextureView }) delay(40) }
                        withContext(Dispatchers.Main) {
                            assertEquals(before.first, player.currentMediaItem!!.mediaId)
                            assertTrue(player.currentPosition >= before.second - 250); assertEquals(before.third, player.playWhenReady)
                            assertTrue(preferences.getBoolean("compatibilityOutput", false))
                        }
                        proof.put("actualProductionPlaybackScreen", true).put("productionCompatibilitySwitchVerified", true)
                            .put("switchRetainsItemPositionAndPlayState", true); save()
                        inst.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
                    }
                    // Hardware overlays may be black in UiAutomation screenshots on TV boxes.
                    // Read the actual decoder surface and require visible, non-uniform content.
                    var contentPoints = 0; var copied: android.graphics.Bitmap? = null
                    try {
                        withTimeout(8000) {
                            while (copied == null) {
                                val pending = CompletableDeferred<Pair<Int, android.graphics.Bitmap?>>()
                                withContext(Dispatchers.Main) {
                                    if (productionScreen) playerView = findPlayer(screen.window.decorView)
                                    when (val surface = playerView?.videoSurfaceView) {
                                        is android.view.TextureView -> pending.complete(android.view.PixelCopy.SUCCESS to surface.bitmap)
                                        is android.view.SurfaceView -> {
                                            val width = minOf(surface.width, 1280).coerceAtLeast(1)
                                            val height = (surface.height.toLong() * width / surface.width.coerceAtLeast(1)).toInt().coerceAtLeast(1)
                                            val image = android.graphics.Bitmap.createBitmap(width, height, android.graphics.Bitmap.Config.ARGB_8888)
                                            android.view.PixelCopy.request(surface, image, { pending.complete(it to image) }, android.os.Handler(android.os.Looper.getMainLooper()))
                                        }
                                        else -> pending.complete(android.view.PixelCopy.ERROR_SOURCE_INVALID to null)
                                    }
                                }
                                val (code, bitmap) = withTimeout(2500) { pending.await() }
                                proof.put("lastSurfaceReadCode", code)
                                if (code == android.view.PixelCopy.SUCCESS && bitmap != null) {
                                    val samples = (1..15).flatMap { y -> (1..15).map { x -> bitmap.getPixel(bitmap.width * x / 16, bitmap.height * y / 16) } }
                                    contentPoints = samples.count { pixel -> maxOf(android.graphics.Color.red(pixel), android.graphics.Color.green(pixel), android.graphics.Color.blue(pixel)) > 40 }
                                    if (contentPoints >= 5 && samples.distinct().size >= 5) copied = bitmap
                                }
                                if (copied == null) { bitmap?.recycle(); delay(200) }
                            }
                        }
                        File(context.filesDir, "current-feimao-main-surface.png").outputStream().use { copied!!.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
                    } finally { copied?.recycle() }
                    inst.uiAutomation.takeScreenshot().also { bitmap ->
                        File(context.filesDir, "current-feimao-main-playing.png").outputStream().use { bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }; bitmap.recycle()
                    }
                    val size = withContext(Dispatchers.Main) { player.videoSize }
                    proof.put("playbackVerified", true).put("firstRenderedFrameMs", firstFrame).put("videoFrames", rendered.getLong("videoFrames") - baseline)
                        .put("positionMs", rendered.getLong("nativePositionMs")).put("videoWidth", size.width).put("videoHeight", size.height)
                        .put("sourceResolutionMs", rendered.getLong("sourceResolutionMs")).put("actualMainSourceServiceAndMedia3", true)
                        .put("decodedSurfacePixelsVerified", true).put("pixelCopyActualSurfaceVerified", !textureProbe)
                        .put("textureBitmapVerified", textureProbe).put("visibleSamplePoints", contentPoints)
                }
                proof.put("status", "passed").put("firstPageSearchVerified", true); save()
            }
        } catch (failure: Throwable) {
            proof.put("status", "failed").put("errorClass", failure.javaClass.simpleName)
                .put("hostMessage", failure.message?.takeIf { it.startsWith("来源执行失败") } ?: "Source test did not complete"); save(); throw failure
        } finally {
            withContext(Dispatchers.Main) { activity?.setContent {} }; inst.waitForIdleSync()
            withContext(Dispatchers.Main) { controller?.let { if (ownedPlayback) { it.pause(); it.stop(); it.clearMediaItems() }; it.release() }; activity?.finish() }
            app.sourceRuntime.reset(); app.library.deleteSource(id); historyId?.let(app.library::deleteHistory)
            if (!existed) artifacts.file(expected).delete()
            if (productionScreen) preferences.edit().apply { if (hadCompatibility) putBoolean("compatibilityOutput", oldCompatibility) else remove("compatibilityOutput") }.commit()
        }
    }
    private fun nodes(): List<android.view.accessibility.AccessibilityNodeInfo> {
        val inst = InstrumentationRegistry.getInstrumentation()
        if (android.os.Build.VERSION.SDK_INT >= 34) inst.uiAutomation.clearCache()
        else inst.uiAutomation.rootInActiveWindow?.refresh()
        fun visit(node: android.view.accessibility.AccessibilityNodeInfo?): List<android.view.accessibility.AccessibilityNodeInfo> =
            if (node == null) emptyList() else listOf(node) + (0 until node.childCount).flatMap { visit(node.getChild(it)) }
        return visit(inst.uiAutomation.rootInActiveWindow)
    }
    private suspend fun click(label: String, scroll: Boolean = false) {
        withTimeout(8000) {
            while (true) {
                val tree = nodes(); var node = tree.firstOrNull { it.text?.toString() == label && it.isVisibleToUser }
                while (node != null && !node.isClickable) node = node.parent
                if (node?.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK) == true) return@withTimeout
                if (scroll) tree.firstOrNull { it.isScrollable }?.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
                delay(150)
            }
        }
    }
}
