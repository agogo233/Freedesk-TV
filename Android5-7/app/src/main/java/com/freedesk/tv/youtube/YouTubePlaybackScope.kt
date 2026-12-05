package com.freedesk.tv.youtube

import android.content.Context
import android.os.HandlerThread
import android.os.Looper
import android.os.Process
import androidx.media3.exoplayer.ExoPlayer
import java.util.IdentityHashMap

/** Main-thread owned, lazy playback thread for one module/account session. */
internal class YouTubePlaybackScope {
    private var thread: HandlerThread? = null
    private val players = IdentityHashMap<ExoPlayer, Boolean>()
    private var closed = false

    fun createPlayer(context: Context): ExoPlayer {
        checkMainThread()
        check(!closed) { "YouTube playback session is closed" }
        val playback = thread ?: HandlerThread("Freedesk:YouTubePlayback", Process.THREAD_PRIORITY_AUDIO)
            .apply { start(); thread = this }
        return ExoPlayer.Builder(context.applicationContext).setPlaybackLooper(playback.looper)
            .setLoadControl(youtubeLoadControl()).build().also { players[it] = false }
    }

    /** A prepared player is transferred to the visible component, not released. */
    fun claim(player: ExoPlayer) {
        checkMainThread()
        check(!closed && players.containsKey(player)) { "Player does not belong to the active session" }
        players[player] = true
    }

    fun discardIfUnclaimed(player: ExoPlayer?) {
        checkMainThread()
        if (player != null && players[player] == false) release(player)
    }

    fun release(player: ExoPlayer) {
        checkMainThread()
        try { if (!player.isReleased) player.release() }
        finally { players.remove(player); stopIfClosed() }
    }

    fun close() {
        checkMainThread()
        closed = true
        // A click can transfer a buffer before the visible composition is created.
        players.entries.filter { !it.value }.map { it.key }.forEach(::release)
        // Claimed players checkpoint and release in their own disposal callbacks.
        stopIfClosed()
    }

    private fun stopIfClosed() {
        if (closed && players.isEmpty()) {
            thread?.quitSafely()
            thread = null
        }
    }

    private fun checkMainThread() = check(Looper.myLooper() == Looper.getMainLooper())
}
