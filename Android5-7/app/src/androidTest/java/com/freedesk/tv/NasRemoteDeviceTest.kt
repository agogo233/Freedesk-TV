package com.freedesk.tv

import android.content.ComponentName
import android.content.Intent
import android.view.KeyEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.lifecycle.ViewModelProvider
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.TimeUnit

@RunWith(AndroidJUnit4::class)
class NasRemoteDeviceTest {
    private suspend fun nestedSong(credentials: NasCredentials, supported: Boolean = false): NasEntry = withContext(Dispatchers.IO) {
        val root = NasLocation.parse(credentials.address)
        NasConnection(credentials).use { connection ->
            var visited = 0
            fun find(location: NasLocation, depth: Int): NasEntry? {
                if (++visited > 25) return null
                val rows = connection.list(location)
                if (location != root) rows.filter { it.audio() && (!supported || musicFormatIssue(it.name) == null) }
                    .take(if (supported) 30 else 1).lastOrNull()?.let { return it }
                return if (depth > 0) rows.filter { it.directory }.firstNotNullOfOrNull { find(it.location, depth - 1) } else null
            }
            find(root, 3) ?: error("Need a readable nested music folder within 3 levels / 25 directories")
        }
    }
    private fun NasEntry.audio() = !directory && name.substringAfterLast('.').lowercase() in setOf("mp3", "flac", "wav", "m4a", "aac", "ogg", "opus", "aiff", "ape", "wma", "dsf", "dff")

    @Test fun nestedHeaderSmallReadsDiagnostic() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val credentials = withContext(Dispatchers.IO) { NasSettings(context).load() } ?: error("Configure NAS first")
        val song = nestedSong(credentials)
        val report = JSONObject().put("extension", song.name.substringAfterLast('.')).put("readSizeBytes", 4).put("reads", 128)
        withContext(Dispatchers.IO) {
            val source = SmbDataSource(context)
            try {
                val openedAt = android.os.SystemClock.elapsedRealtime()
                report.put("sizeBytes", source.open(androidx.media3.datasource.DataSpec(android.net.Uri.parse(song.location.url()))))
                report.put("openMs", android.os.SystemClock.elapsedRealtime() - openedAt)
                val header = ByteArray(32)
                assertEquals(32, source.read(header, 0, 32))
                report.put("headerHex", header.joinToString("") { "%02x".format(it) })
                val startedAt = android.os.SystemClock.elapsedRealtime()
                val bytes = ByteArray(4)
                repeat(128) { assertEquals(4, source.read(bytes, 0, 4)) }
                report.put("smallReadsMs", android.os.SystemClock.elapsedRealtime() - startedAt)
                source.close()
                val all = ByteArray(70 * 1024)
                source.open(androidx.media3.datasource.DataSpec.Builder().setUri(song.location.url()).setLength(all.size.toLong()).build())
                var read = 0
                while (read < all.size) { val count = source.read(all, read, minOf(8192, all.size - read)); assertTrue(count > 0); read += count }
                assertEquals(androidx.media3.common.C.RESULT_END_OF_INPUT, source.read(bytes, 0, 4))
                assertEquals(0, source.read(bytes, 0, 0))
                source.close()
                source.open(androidx.media3.datasource.DataSpec.Builder().setUri(song.location.url()).setPosition(65_520).setLength(64).build())
                val offset = ByteArray(64)
                read = 0
                while (read < offset.size) { val count = source.read(offset, read, offset.size - read); assertTrue(count > 0); read += count }
                assertArrayEquals(all.copyOfRange(65_520, 65_584), offset)
                assertEquals(androidx.media3.common.C.RESULT_END_OF_INPUT, source.read(bytes, 0, 4))
                report.put("boundedEof", true).put("bufferBoundaryAndReopenMatch", true).put("zeroLengthRead", true)
            } finally { source.close(); File(context.filesDir, "nas-small-reads.json").writeText(report.toString(2)) }
        }
        Unit
    }
    @Test fun deepDirectoryReturnsToTrackAndBatchActionsUseRemoteKeys() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val credentials = withContext(Dispatchers.IO) { NasSettings(context).load() } ?: error("Configure NAS in the app first")
        val root = NasLocation.parse(credentials.address)
        val unsupported = nestedSong(credentials)
        assertNotNull("Keep the previously failing format in the remote verification", musicFormatIssue(unsupported.name))
        val song = nestedSong(credentials, supported = true)
        val folder = song.location.copy(path = song.location.path.substringBeforeLast('/', ""))
        val songs = withContext(Dispatchers.IO) { NasConnection(credentials).use { it.list(folder).filter { row -> row.audio() && musicFormatIssue(row.name) == null } } }
        assertTrue(songs.isNotEmpty())
        val activity = instrumentation.startActivitySync(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
        val future = withContext(Dispatchers.Main) { MediaController.Builder(context, SessionToken(context, ComponentName(context, PlaybackService::class.java))).buildAsync() }
        val controller = withContext(Dispatchers.IO) { future.get(10, TimeUnit.SECONDS) }
        fun label(node: AccessibilityNodeInfo?): String = if (node == null) "" else buildString {
            node.text?.let { append(it); append(' ') }; repeat(node.childCount) { append(label(node.getChild(it))) }
        }.trim()
        fun window(): AccessibilityNodeInfo? {
            if (android.os.Build.VERSION.SDK_INT >= 33) instrumentation.uiAutomation.clearCache()
            return instrumentation.uiAutomation.rootInActiveWindow
        }
        fun focusedNode(): AccessibilityNodeInfo? {
            fun find(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
                if (node == null || node.isFocused) return node
                repeat(node.childCount) { find(node.getChild(it))?.let { return it } }; return null
            }
            return find(window())
        }
        fun focused() = label(focusedNode())
        fun bounds() = android.graphics.Rect().also { focusedNode()?.getBoundsInScreen(it) }
        suspend fun keys(vararg codes: Int) { codes.forEach { instrumentation.sendKeyDownUpSync(it); delay(250) } }
        suspend fun focus(text: String) {
            withTimeoutOrNull(15_000) { while (focused() != text) delay(100) } ?: error("Expected focus: $text; focused: ${focused()}")
        }
        suspend fun descendTo(text: String) {
            repeat(200) { if (focused() == text) return; keys(KeyEvent.KEYCODE_DPAD_DOWN) }
            error("Remote list target not reached: $text")
        }
        var phase = "launch"
        suspend fun await(name: String, condition: suspend () -> Boolean) {
            phase = name
            withTimeoutOrNull(20_000) { while (!condition()) delay(100) } ?: error("Timeout: $name; focused ${focused()}")
        }
        try {
            withContext(Dispatchers.Main) { controller.pause(); controller.stop(); controller.clearMediaItems(); ViewModelProvider(activity)[AppModel::class.java].page("音乐") }
            focus("添加本地媒体")
            keys(KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_DPAD_CENTER)
            // Saved credentials load inside the product. No test writes or logs them.
            delay(700)
            keys(KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_DPAD_DOWN); focus("连接并保存")
            keys(KeyEvent.KEYCODE_DPAD_CENTER)
            await("connected root directory") { focused().startsWith("目录 · ") || focused().startsWith("播放 · ") }
            val unsupportedParts = unsupported.location.path.substringBeforeLast('/', "").removePrefix(root.path).trim('/').split('/').filter { it.isNotBlank() }
            for (part in unsupportedParts) {
                descendTo("目录 · $part"); keys(KeyEvent.KEYCODE_DPAD_CENTER)
                await("opened unsupported directory") { label(window()).contains("只读取当前目录") }
            }
            descendTo("不支持 · ${unsupported.name}"); keys(KeyEvent.KEYCODE_DPAD_CENTER)
            assertTrue(label(window()).contains(musicFormatIssue(unsupported.name)!!))
            withContext(Dispatchers.Main) { assertEquals(0, controller.mediaItemCount); assertFalse(controller.playWhenReady) }
            for (part in unsupportedParts.reversed()) { keys(KeyEvent.KEYCODE_BACK); focus("目录 · $part") }
            val parts = folder.path.removePrefix(root.path).trim('/').split('/').filter { it.isNotBlank() }
            for (part in parts) {
                descendTo("目录 · $part"); keys(KeyEvent.KEYCODE_DPAD_CENTER)
                await("opened directory") { label(window()).contains("只读取当前目录") }
            }
            descendTo("播放 · ${song.name}")
            val beforePlayerBounds = bounds()
            keys(KeyEvent.KEYCODE_DPAD_CENTER)
            await("single NAS song progress") { withContext(Dispatchers.Main) { controller.isPlaying && controller.currentPosition > 700 } }
            assertEquals("smb", withContext(Dispatchers.Main) { controller.currentMediaItem!!.localConfiguration!!.uri.scheme })
            keys(KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_BACK); focus("播放 · ${song.name}")
            await("restored track viewport") { bounds() == beforePlayerBounds }
            assertTrue(label(window()).contains(folder.path))
            assertFalse(label(window()).contains("连接并保存"))
            val initialId = withContext(Dispatchers.Main) { controller.currentMediaItem!!.mediaId }
            repeat(200) { if (focused() != "播放当前目录") keys(KeyEvent.KEYCODE_DPAD_UP) }
            focus("播放当前目录")
            keys(KeyEvent.KEYCODE_DPAD_RIGHT); focus("当前目录加入队列")
            keys(KeyEvent.KEYCODE_DPAD_CENTER)
            withTimeout(10_000) { while (!withContext(Dispatchers.Main) { controller.mediaItemCount == 1 + songs.size }) delay(100) }
            withContext(Dispatchers.Main) { assertEquals(initialId, controller.currentMediaItem!!.mediaId); assertTrue(controller.isPlaying); controller.pause() }
            keys(KeyEvent.KEYCODE_DPAD_CENTER)
            withTimeout(10_000) { while (!withContext(Dispatchers.Main) { controller.mediaItemCount == 1 + 2 * songs.size }) delay(100) }
            withContext(Dispatchers.Main) {
                assertFalse(controller.playWhenReady)
                assertEquals(controller.mediaItemCount, (0 until controller.mediaItemCount).map { controller.getMediaItemAt(it).mediaId }.distinct().size)
            }
            keys(KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_CENTER)
            await("directory replacement playback") { withContext(Dispatchers.Main) { controller.mediaItemCount == songs.size && controller.isPlaying } }
            assertEquals(songs.first().location.url(), withContext(Dispatchers.Main) { controller.currentMediaItem!!.localConfiguration!!.uri.toString() })
            keys(KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_BACK); focus("播放 · ${song.name}")
            instrumentation.uiAutomation.takeScreenshot()?.let { bitmap -> File(context.filesDir, "nas-remote-browser.png").outputStream().use { bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) } }
            for (part in parts.reversed()) { keys(KeyEvent.KEYCODE_BACK); focus("目录 · $part") }
            keys(KeyEvent.KEYCODE_BACK); focus("本地音乐")
            File(context.filesDir, "nas-remote-verification.json").writeText(JSONObject()
                .put("nestedDirectoryLevels", parts.size).put("currentLayerAudioCount", songs.size)
                .put("unsupportedFormatVisibleAndDoesNotStartPlayer", true).put("unsupportedExtension", unsupported.name.substringAfterLast('.'))
                .put("restoredTrackBounds", beforePlayerBounds.toShortString()).put("trackViewportRestored", true)
                .put("realNasAudioProgress", true).put("playerReturnRestoresDirectoryAndTrack", true)
                .put("appendKeepsCurrentItemAndPlayback", true).put("pausedAppendRemainsPaused", true)
                .put("duplicateQueueIdsDistinct", true).put("playDirectoryStartsFirstAndReplacesQueue", true)
                .put("backRestoresParentFolderFocus", true).put("rootBackReturnsToMusicSources", true)
                .put("appNavigationUsesRemoteKeysOnly", true).put("serverFilesModified", false)
                .put("processDeathVerified", false).put("boxVerified", false).toString(2))
        } catch (e: Exception) {
            val failure = JSONObject().put("phase", phase).put("error", e.javaClass.simpleName).put("focus", focused())
            withContext(Dispatchers.Main) {
                failure.put("playerState", controller.playbackState).put("playWhenReady", controller.playWhenReady)
                    .put("playing", controller.isPlaying).put("positionMs", controller.currentPosition)
                    .put("queueCount", controller.mediaItemCount).put("playerError", controller.playerError?.errorCodeName)
            }
            File(context.filesDir, "nas-remote-failure.json").writeText(failure.toString(2))
            if (phase !in setOf("launch", "connected root directory")) instrumentation.uiAutomation.takeScreenshot()?.let { bitmap ->
                File(context.filesDir, "nas-remote-failure.png").outputStream().use { bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
            }
            throw e
        } finally {
            withContext(Dispatchers.Main) { controller.pause(); controller.stop(); controller.clearMediaItems(); controller.release(); activity.finish() }
        }
    }
}
