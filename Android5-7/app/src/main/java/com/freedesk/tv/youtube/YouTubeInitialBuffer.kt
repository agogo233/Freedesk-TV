@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
package com.freedesk.tv.youtube

import android.content.Context
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.MergingMediaSource
import okhttp3.OkHttpClient

private val startupMetricsWriter by lazy {
    java.util.concurrent.Executors.newSingleThreadExecutor { task -> Thread(task, "youtube-diagnostics").apply { isDaemon = true } }
}

/** Explicit debug probes only. Capture timestamps before dispatch; never write on the player thread. */
internal fun youtubeStartupMetrics(context: Context, lookupMs: Long? = null, buffered: Boolean = false, enabled: Boolean = false): java.util.concurrent.Future<*>? {
    if (!enabled || context.applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE == 0) return null
    val app = context.applicationContext
    val now = android.os.SystemClock.elapsedRealtime()
    return startupMetricsWriter.submit {
        val file = android.util.AtomicFile(java.io.File(app.filesDir, "youtube-startup-metrics.json"))
        val data = if (lookupMs != null) org.json.JSONObject().put("clickAtMs", now - lookupMs)
            .put("lookupMs", lookupMs).put("initialBufferReused", buffered)
        else file.openRead().bufferedReader().use { org.json.JSONObject(it.readText()) }
            .apply { if (has("clickAtMs")) put("clickToDecodedFirstFrameMs", now - getLong("clickAtMs")) }
        val stream = file.startWrite()
        try { stream.write(data.toString().toByteArray()); file.finishWrite(stream) }
        catch (e: Exception) { file.failWrite(stream); throw e }
    }
}

internal fun youtubeSourceFactory(http: OkHttpClient) = DefaultMediaSourceFactory(OkHttpDataSource.Factory(http)
    .setUserAgent(YouTubeTvProvider.TV_AGENT).setDefaultRequestProperties(mapOf("Origin" to "https://www.youtube.com",
        "Referer" to "https://www.youtube.com/tv", "Accept" to "*/*")))

internal fun youtubeLoadControl() = DefaultLoadControl.Builder().setBufferDurationsMs(5000, 20000, 250, 1000)
    .setTargetBufferBytes(8 * 1024 * 1024).build()

/** Main-thread owned, single paused player. Ownership moves to the visible player on click. */
internal class YouTubeInitialBuffer(private val context: Context, private val http: OkHttpClient,
    private val playbackScope: YouTubePlaybackScope? = null) {
    private class Entry(val key: YouTubePrepareKey, val media: TvPlayback, val player: ExoPlayer)
    private var entry: Entry? = null
    fun prepare(key: YouTubePrepareKey, media: TvPlayback) {
        if (entry?.let { it.key == key && it.media === media } == true) return
        clear()
        // SABR needs its own verified transport and is not speculatively buffered.
        if (media.live || media.video.isBlank() || media.video.startsWith("sabr:") || media.audio.startsWith("sabr:")) return
        val factory = youtubeSourceFactory(http)
        fun source(url: String) = factory.createMediaSource(MediaItem.fromUri(url))
        val player = playbackScope?.createPlayer(context) ?: ExoPlayer.Builder(context).setLoadControl(youtubeLoadControl()).build()
        entry = Entry(key, media, player)
        try {
            player.playWhenReady = false
            player.setMediaSource(if (media.audio.isBlank()) source(media.video) else MergingMediaSource(source(media.video), source(media.audio)))
            player.prepare()
        } catch (e: Exception) { clear(); throw e }
    }
    fun take(key: YouTubePrepareKey, media: TvPlayback): ExoPlayer? {
        val ready = entry
        entry = null
        if (ready != null && ready.key == key && ready.media === media && ready.player.playerError == null && ready.player.playbackState != Player.STATE_IDLE)
            return ready.player
        ready?.player?.let(::release)
        return null
    }
    fun retainOnly(key: YouTubePrepareKey) { if (entry?.key != key) clear() }
    fun clear() { val old = entry; entry = null; old?.player?.let(::release) }
    private fun release(player: ExoPlayer) { if (playbackScope != null) playbackScope.release(player) else player.release() }
}
