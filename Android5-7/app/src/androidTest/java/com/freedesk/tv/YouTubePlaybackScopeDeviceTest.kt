package com.freedesk.tv

import androidx.test.platform.app.InstrumentationRegistry
import com.freedesk.tv.youtube.YouTubePlaybackScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

class YouTubePlaybackScopeDeviceTest {
    @Test fun moduleCloseWaitsForVisiblePlayerButReleasesUnclaimedTransfer() = runBlocking<Unit> {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val scope = YouTubePlaybackScope()
        lateinit var thread: Thread
        withContext(Dispatchers.Main) {
            val visible = scope.createPlayer(context)
            scope.claim(visible)
            val unclaimed = scope.createPlayer(context)
            assertSame(visible.playbackLooper, unclaimed.playbackLooper)
            thread = visible.playbackLooper.thread
            try {
                scope.discardIfUnclaimed(visible)
                assertFalse("Visible ownership must survive parent state replacement", visible.isReleased)
                scope.close()
                assertTrue("Unclaimed click transfer must be released on exit", unclaimed.isReleased)
                assertFalse("Visible player must checkpoint before release", visible.isReleased)
                assertTrue(thread.isAlive)
                assertTrue(runCatching { scope.createPlayer(context) }.isFailure)
            } finally { scope.release(visible); scope.release(unclaimed); scope.close() }
        }
        withTimeout(5000) { while (thread.isAlive) delay(20) }
    }

    @Test fun videoReentryReusesThreadAndAccountSessionGetsIndependentOwner() = runBlocking<Unit> {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val first = YouTubePlaybackScope()
        val other = YouTubePlaybackScope()
        lateinit var firstThread: Thread
        lateinit var otherThread: Thread
        withContext(Dispatchers.Main) {
            val previous = first.createPlayer(context)
            firstThread = previous.playbackLooper.thread
            first.release(previous)
            val next = first.createPlayer(context)
            val separate = other.createPlayer(context)
            otherThread = separate.playbackLooper.thread
            try {
                assertSame(firstThread, next.playbackLooper.thread)
                assertNotSame(firstThread, otherThread)
                first.close()
                assertTrue(next.isReleased)
                assertFalse(separate.isReleased)
            } finally { first.release(next); other.release(separate); first.close(); other.close() }
        }
        withTimeout(5000) { while (firstThread.isAlive || otherThread.isAlive) delay(20) }
    }
}
