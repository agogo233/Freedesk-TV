@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
package com.freedesk.tv

import androidx.activity.compose.setContent
import androidx.compose.runtime.*
import androidx.compose.foundation.layout.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.media3.common.MediaItem
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.compose.ContentFrame
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import kotlinx.coroutines.runBlocking

/** Instrumentation-only trial: never changes either shipping player's output path. */
class ComposeSurfaceTrialDeviceTest {
    @get:Rule val rule = createAndroidComposeRule<MainActivity>()
    @Test fun surfaceTrialKeepsPlayerAndPauseStateWhenChromeChanges() {
        val fixture = runBlocking { ownedVideoFixture(rule.activity, 5) }
        var chrome by mutableStateOf(true)
        val ready = java.util.concurrent.atomic.AtomicBoolean(false)
        lateinit var player: ExoPlayer
        rule.runOnUiThread {
            player = ExoPlayer.Builder(rule.activity).build()
            player.addListener(object : androidx.media3.common.Player.Listener { override fun onPlaybackStateChanged(state: Int) { ready.set(state == androidx.media3.common.Player.STATE_READY) } })
            player.setMediaItem(MediaItem.fromUri(android.net.Uri.fromFile(fixture)))
            player.prepare()
            rule.activity.setContent { TvDisplayTheme(TvDisplaySettings(reduceMotion = true)) {
                Box(Modifier.fillMaxSize()) {
                    ContentFrame(player, Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
                    PlayerChrome(Modifier.fillMaxWidth(), chrome) { TvAction("试点暂停状态") {} }
                }
            } }
        }
        try {
            rule.waitUntil(30000) { ready.get() }
            repeat(5) { rule.runOnUiThread { chrome = !chrome }; rule.waitForIdle() }
            rule.runOnUiThread { assertFalse(player.playWhenReady); assertEquals(1, player.mediaItemCount); assertNull(player.playerError) }
        } finally { rule.runOnUiThread { player.release() }; fixture.delete() }
    }
}
