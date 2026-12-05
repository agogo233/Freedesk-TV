package com.freedesk.tv

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.security.MessageDigest
import androidx.activity.compose.setContent

@RunWith(AndroidJUnit4::class)
class AdditionalSourceDeviceTest {
    @Test fun liveServiceRendersVideo() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val report = JSONObject().put("checkedAt", System.currentTimeMillis()).put("path", "Actual PlaybackService via MediaController")
        val repository = CatalogRepository()
        val origin = "https://example.org/sample-a.json"
        val source = CatalogParser.import(repository.fetch(origin), origin).sources.first { it.kind == -1 && it.name == "综合直播" }
        // Refresh this imported configuration's transport settings before exercising
        // the real service, which obtains headers from persisted source identity.
        val library = (context.applicationContext as FreedeskApplication).library
        val existing = library.sources().firstOrNull { it.id == source.id }
        library.saveSources(listOf(source.copy(enabled = existing?.enabled ?: true)))
        val media = repository.page(source).media.first()
        val item = playbackItem(media, media.lines.first().episodes.first(), media.lines.first().name)
        report.put("profile", origin).put("source", source.name).put("title", media.title).put("initialLine", media.lines.first().name)
        val future = withContext(Dispatchers.Main) { androidx.media3.session.MediaController.Builder(context,
            androidx.media3.session.SessionToken(context, android.content.ComponentName(context, PlaybackService::class.java))).buildAsync() }
        val controller = withContext(Dispatchers.IO) { future.get(10, java.util.concurrent.TimeUnit.SECONDS) }
        val frame = CompletableDeferred<Unit>()
        suspend fun diagnostics(): JSONObject {
            val pending = withContext(Dispatchers.Main) { controller.sendCustomCommand(androidx.media3.session.SessionCommand(PLAYBACK_DIAGNOSTICS, android.os.Bundle.EMPTY), android.os.Bundle.EMPTY) }
            val result = withContext(Dispatchers.IO) { pending.get(5, java.util.concurrent.TimeUnit.SECONDS) }
            check(result.resultCode == androidx.media3.session.SessionResult.RESULT_SUCCESS)
            return JSONObject().apply { result.extras.keySet().forEach { key -> put(key, result.extras.get(key)) } }
        }
        var activity: MainActivity? = null
        var frameBaseline = 0L
        var continuousPlayingMs = 0L
        try {
            withContext(Dispatchers.Main) {
                controller.pause(); controller.stop(); controller.clearMediaItems()
                controller.addListener(object : androidx.media3.common.Player.Listener {
                    override fun onRenderedFirstFrame() {
                        val active = controller.currentMediaItem
                        val request = active?.mediaMetadata?.extras?.getString("liveRequest") ?: active?.mediaId
                        report.put("frameItemId", active?.mediaId).put("frameRequestId", request)
                        if (request == item.mediaId) frame.complete(Unit)
                    }
                    override fun onPlayerError(error: androidx.media3.common.PlaybackException) { report.put("lastError", error.errorCodeName) }
                })
            }
            val instrumentation = InstrumentationRegistry.getInstrumentation()
            activity = instrumentation.startActivitySync(android.content.Intent(context, MainActivity::class.java).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
            withContext(Dispatchers.Main) { activity!!.setContent { androidx.tv.material3.MaterialTheme { PlaybackScreen(controller, {}, 0, {}, {}) } } }
            withTimeout(8000) { while (diagnostics().getInt("surfaceWidth") <= 0) delay(100) }
            frameBaseline = diagnostics().getLong("videoFrames")
            withContext(Dispatchers.Main) { controller.setMediaItem(item); controller.prepare(); controller.play() }
            var lastTick = android.os.SystemClock.elapsedRealtime()
            withTimeout(45_000) {
                while (true) {
                    delay(100)
                    val native = diagnostics()
                    val now = android.os.SystemClock.elapsedRealtime()
                    if (frame.isCompleted && native.optString("nativeRequest") == item.mediaId && native.getBoolean("nativePlaying")) continuousPlayingMs += now - lastTick
                    else continuousPlayingMs = 0
                    lastTick = now
                    val hasVideo = withContext(Dispatchers.Main) { controller.videoSize.width > 0 && controller.videoSize.height > 0 }
                    if (continuousPlayingMs >= 1500 && native.getLong("videoFrames") - frameBaseline >= 10 && hasVideo) break
                }
            }
            withContext(Dispatchers.Main) {
                report.put("status", "video-frame-and-progress").put("positionMs", controller.currentPosition)
                    .put("width", controller.videoSize.width).put("height", controller.videoSize.height)
                    .put("actualLine", controller.currentMediaItem!!.mediaMetadata.extras!!.getString("line"))
                    .put("surface", "Attached PlayerView SurfaceView in resumed MainActivity")
                    .put("continuousPlayingMs", continuousPlayingMs).put("frameBaseline", frameBaseline)
            }
            instrumentation.uiAutomation.takeScreenshot()?.let { bitmap -> File(context.filesDir, "actual-live-player.png").outputStream().use { bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) } }
        } catch (e: Exception) {
            withContext(Dispatchers.Main) {
                report.put("frameObserved", frame.isCompleted).put("expectedItemId", item.mediaId)
                    .put("actualItemId", controller.currentMediaItem?.mediaId).put("playbackState", controller.playbackState)
                    .put("playWhenReady", controller.playWhenReady).put("playing", controller.isPlaying)
                    .put("positionMs", controller.currentPosition).put("width", controller.videoSize.width).put("height", controller.videoSize.height)
                    .put("actualLine", controller.currentMediaItem?.mediaMetadata?.extras?.getString("line"))
                    .put("currentError", controller.playerError?.errorCodeName)
            }
            report.put("status", "failed").put("error", "${e.javaClass.simpleName}: ${e.message}"); throw e
        }
        finally {
            report.put("nativeDiagnostics", runCatching { diagnostics() }.getOrNull())
            withContext(Dispatchers.Main) { controller.pause(); controller.stop(); activity?.finish(); controller.clearVideoSurface(); controller.clearMediaItems(); controller.release() }
            File(context.filesDir, "additional-live-service-playback.json").writeText(report.toString(2))
        }
        Unit
    }
    @Test fun staticSiteRendersVideo() = runBlocking {
        renderProfile("https://example.org/sample-c.json", false, "additional-source-playback.json")
    }
    @Test fun liveSiteRendersVideo() = runBlocking {
        renderProfile("https://example.org/sample-a.json", true, "additional-live-playback.json")
    }
    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    private suspend fun renderProfile(origin: String, live: Boolean, reportName: String) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val repository = CatalogRepository()
        val report = JSONObject().put("profile", origin).put("checkedAt", System.currentTimeMillis())
        var player: androidx.media3.exoplayer.ExoPlayer? = null
        var surface: android.view.Surface? = null
        var texture: android.graphics.SurfaceTexture? = null
        try {
            val imported = CatalogParser.import(repository.fetch(origin), origin)
            val source = imported.sources.first { if (live) it.kind == -1 && it.name == "综合直播" else it.kind == 1 && java.net.URI(it.url).host == "ffzy5.tv" }
            val first = repository.page(source).media.first()
            val media = if (live) first else repository.page(source, detail = first.remoteId).media.first()
            val line = if (live) media.lines.first() else media.lines.first { it.name.contains("m3u8", true) }
            val episode = line.episodes.first()
            CatalogParser.httpUrl(episode.url)
            report.put("source", source.name).put("title", media.title).put("line", line.name).put("episode", episode.name)
            val frame = CompletableDeferred<Unit>()
            val error = CompletableDeferred<Throwable>()
            withContext(Dispatchers.Main) {
                val http = androidx.media3.datasource.DefaultHttpDataSource.Factory().setUserAgent(source.headers.entries.firstOrNull { it.key.equals("User-Agent", true) }?.value ?: "Freedesk-TV/1.0.0")
                    .setDefaultRequestProperties(source.headers)
                    .setConnectTimeoutMs(12_000).setReadTimeoutMs(15_000)
                player = androidx.media3.exoplayer.ExoPlayer.Builder(context)
                    .setMediaSourceFactory(androidx.media3.exoplayer.source.DefaultMediaSourceFactory(http)).build().apply {
                        addListener(object : androidx.media3.common.Player.Listener {
                            override fun onPlayerError(e: androidx.media3.common.PlaybackException) { error.complete(e) }
                        })
                        addAnalyticsListener(object : androidx.media3.exoplayer.analytics.AnalyticsListener {
                            override fun onRenderedFirstFrame(eventTime: androidx.media3.exoplayer.analytics.AnalyticsListener.EventTime, output: Any, renderTimeMs: Long) { frame.complete(Unit) }
                        })
                        // A real surface is required to prove a decoded video frame.
                        texture = android.graphics.SurfaceTexture(false).apply { setDefaultBufferSize(1280, 720) }
                        setVideoSurface(android.view.Surface(texture).also { surface = it })
                        setMediaItem(playbackItem(media, episode, line.name)); prepare(); play()
                    }
            }
            withTimeout(45_000) {
                while (!frame.isCompleted || !withContext(Dispatchers.Main) { player!!.isPlaying && player!!.currentPosition > 1500 }) {
                    if (error.isCompleted) throw error.await()
                    delay(100)
                }
            }
            withContext(Dispatchers.Main) {
                report.put("status", "video-frame-and-progress").put("positionMs", player!!.currentPosition)
                    .put("width", player!!.videoSize.width).put("height", player!!.videoSize.height)
            }
        } catch (e: Exception) { report.put("status", "failed").put("error", "${e.javaClass.simpleName}: ${e.message}"); throw e }
        finally {
            withContext(Dispatchers.Main) { player?.release(); surface?.release(); texture?.release() }
            File(context.filesDir, reportName).writeText(report.toString(2))
        }
        Unit
    }
    @Test fun inspectUserAndroidProfiles() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val repository = CatalogRepository()
        val semaphore = Semaphore(3)
        val urls = listOf("https://example.org/sample-b.json", "https://example.org/sample-a.json", "https://example.org/sample-c.json")
        val results = JSONArray()
        val file = File(context.filesDir, "additional-source-audit.json")
        fun save(state: String) { file.writeText(JSONObject().put("state", state).put("checkedAt", System.currentTimeMillis())
            .put("scope", "Tablet configuration and static catalog/detail requests; no dynamic code execution or playback claim")
            .put("results", results).toString(2)) }
        for ((index, url) in urls.withIndex()) {
            val profile = JSONObject().put("url", url)
            results.put(profile)
            try {
                val text = withTimeout(40_000) { repository.fetch(url) }
                File(context.filesDir, "additional-source-${index + 1}.json").writeText(text)
                profile.put("sha256", MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).joinToString("") { "%02x".format(it) })
                val imported = CatalogParser.import(text, url)
                profile.put("configuration", "readable").put("sources", imported.sources.size)
                    .put("warehouses", JSONArray(imported.warehouses.map { JSONObject().put("name", it.first).put("url", it.second) }))
                    .put("warnings", JSONArray(imported.warnings))
                val rows = JSONArray()
                profile.put("sites", rows)
                imported.sources.map { source -> async {
                    val row = JSONObject().put("name", source.name).put("kind", source.kind)
                        .put("api", source.url).put("spider", source.spider).put("playback", "not-tested")
                    if (!source.supported) {
                        row.put("status", "runtime-not-implemented")
                        assertEquals(source.siteConfig, Source.from(source.json()).siteConfig)
                    } else semaphore.withPermit {
                        try {
                            val page = withTimeout(35_000) { repository.page(source) }
                            row.put("status", if (page.media.isEmpty()) "empty" else "catalog-readable")
                                .put("items", page.media.size).put("categories", page.categories.size)
                            page.media.firstOrNull()?.let { first ->
                                row.put("sampleTitle", first.title)
                                if (source.kind != -1) {
                                    val detail = withTimeout(35_000) { repository.page(source, detail = first.remoteId) }
                                    row.put("playLines", detail.media.firstOrNull()?.lines?.size ?: 0)
                                }
                            }
                        } catch (e: Exception) { row.put("status", "failed").put("error", "${e.javaClass.simpleName}: ${e.message}".take(300)) }
                    }
                    rows.put(row); save("running")
                } }.awaitAll()
            } catch (e: Exception) { profile.put("configuration", "failed").put("error", "${e.javaClass.simpleName}: ${e.message}".take(300)) }
            save("running")
        }
        save("finished")
        assertEquals(3, results.length())
    }
}
