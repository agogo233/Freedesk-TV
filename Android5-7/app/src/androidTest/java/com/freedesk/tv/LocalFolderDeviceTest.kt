package com.freedesk.tv

import android.content.ComponentName
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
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
import java.io.FileInputStream
import java.util.concurrent.TimeUnit

@RunWith(AndroidJUnit4::class)
class LocalFolderDeviceTest {
    @Test fun systemTreeGrantBrowsesPlaysAndRestoresDirectoryFocus() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val fixture = "Freedesk-TV-SAF-${java.util.UUID.randomUUID()}"
        val base = "/sdcard/Documents/$fixture"
        fun shell(command: String): String = instrumentation.uiAutomation.executeShellCommand(command).use { FileInputStream(it.fileDescriptor).use { input -> input.readBytes().toString(Charsets.UTF_8) } }
        shell("mkdir -p $base/专辑/空目录")
        shell("cp /data/local/tmp/freedesk-test-tone.wav $base/专辑/原创测试音.wav")
        shell("touch $base/notes.txt")
        val tree = DocumentsContract.buildTreeDocumentUri("com.android.externalstorage.documents", "primary:Documents/$fixture")
        val preferences = context.getSharedPreferences("music-folder", android.content.Context.MODE_PRIVATE)
        val oldRoot = preferences.getString("root", null)
        // Initial picker location only. No URI grant is injected; the real system picker grants access below.
        preferences.edit().putString("root", tree.toString()).commit()
        var activity = instrumentation.startActivitySync(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
        val future = withContext(Dispatchers.Main) { MediaController.Builder(context, SessionToken(context, ComponentName(context, PlaybackService::class.java))).buildAsync() }
        val controller = withContext(Dispatchers.IO) { future.get(10, TimeUnit.SECONDS) }
        fun label(node: AccessibilityNodeInfo?): String = if (node == null) "" else buildString { node.text?.let { append(it); append(' ') }; repeat(node.childCount) { append(label(node.getChild(it))) } }.trim()
        fun root(): AccessibilityNodeInfo? { if (android.os.Build.VERSION.SDK_INT >= 33) instrumentation.uiAutomation.clearCache(); return instrumentation.uiAutomation.rootInActiveWindow }
        fun focused(): String {
            fun find(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? { if (node == null || node.isFocused) return node; repeat(node.childCount) { find(node.getChild(it))?.let { return it } }; return null }
            return label(find(root()))
        }
        suspend fun focus(pattern: String) {
            withTimeoutOrNull(12_000) { while (!Regex(pattern).containsMatchIn(focused())) delay(100) } ?: run {
                instrumentation.uiAutomation.takeScreenshot()?.let { bitmap -> File(context.filesDir, "local-folder-failure.png").outputStream().use { bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) } }
                error("Expected $pattern; focus ${focused()}; tree ${label(root())}")
            }
        }
        suspend fun keys(vararg codes: Int) { codes.forEach { instrumentation.sendKeyDownUpSync(it); delay(300) } }
        suspend fun systemClick(pattern: String) {
            fun find(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
                if (node == null) return null
                if (Regex(pattern, RegexOption.IGNORE_CASE).matches(node.text?.toString().orEmpty())) return node
                repeat(node.childCount) { find(node.getChild(it))?.let { return it } }; return null
            }
            val node = withTimeoutOrNull(12_000) { var found: AccessibilityNodeInfo?; do { found = find(root()); if (found == null) delay(100) } while (found == null); found } ?: error("System button $pattern missing: ${label(root())}")
            var target: AccessibilityNodeInfo? = node
            repeat(5) { if (target?.isClickable == true) return@repeat; target = target?.parent }
            assertTrue("System button must be clickable", target?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true)
        }
        var phase = "open system tree picker"
        try {
            withContext(Dispatchers.Main) { controller.pause(); controller.clearMediaItems(); ViewModelProvider(activity)[AppModel::class.java].page("音乐") }
            focus("^添加本地媒体$")
            keys(KeyEvent.KEYCODE_DPAD_UP); focus("^本地音乐$")
            keys(KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_DPAD_CENTER); focus("^选择音乐目录$")
            keys(KeyEvent.KEYCODE_DPAD_CENTER)
            systemClick("使用此文件夹|使用这个文件夹|USE THIS FOLDER")
            systemClick("允许|ALLOW")
            focus("^目录 · 专辑$")
            assertTrue(context.contentResolver.persistedUriPermissions.any { it.uri == tree && it.isReadPermission })
            val folders = LocalFolders(context)
            val rows = folders.list(folders.root(), folders.root())
            assertEquals(listOf("专辑"), rows.map { it.name })
            keys(KeyEvent.KEYCODE_DPAD_CENTER); focus("^目录 · 空目录$")
            keys(KeyEvent.KEYCODE_DPAD_DOWN); focus("^播放 · 原创测试音.wav$")
            keys(KeyEvent.KEYCODE_DPAD_CENTER); focus("^(播放|暂停)$")
            withTimeout(12_000) { while (!withContext(Dispatchers.Main) { controller.isPlaying && controller.currentPosition > 500 }) delay(100) }
            withContext(Dispatchers.Main) { assertEquals("content", controller.currentMediaItem!!.localConfiguration!!.uri.scheme) }
            keys(KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_BACK); focus("^播放 · 原创测试音.wav$")
            assertTrue(label(root()).contains("已授权目录 / 专辑"))
            keys(KeyEvent.KEYCODE_BACK); focus("^目录 · 专辑$")
            keys(KeyEvent.KEYCODE_DPAD_CENTER); focus("^目录 · 空目录$")
            keys(KeyEvent.KEYCODE_DPAD_CENTER); focus("^上级目录$")
            assertTrue(label(root()).contains("此目录没有音频或子目录"))
            keys(KeyEvent.KEYCODE_BACK); focus("^目录 · 空目录$")
            val currentId = withContext(Dispatchers.Main) { controller.currentMediaItem!!.mediaId }
            keys(KeyEvent.KEYCODE_DPAD_UP); focus("^播放当前目录$")
            keys(KeyEvent.KEYCODE_DPAD_RIGHT); focus("^当前目录加入队列$")
            keys(KeyEvent.KEYCODE_DPAD_CENTER)
            phase = "first directory append"
            withTimeout(8000) { while (!withContext(Dispatchers.Main) { controller.mediaItemCount == 2 }) delay(100) }
            keys(KeyEvent.KEYCODE_DPAD_CENTER)
            phase = "duplicate directory append"
            withTimeout(8000) { while (!withContext(Dispatchers.Main) { controller.mediaItemCount == 3 }) delay(100) }
            withContext(Dispatchers.Main) {
                assertEquals(currentId, controller.currentMediaItem!!.mediaId)
                assertTrue(controller.isPlaying)
                assertEquals(3, (0 until 3).map { controller.getMediaItemAt(it).mediaId }.distinct().size)
                controller.pause()
            }
            keys(KeyEvent.KEYCODE_DPAD_CENTER)
            phase = "paused directory append"
            withTimeout(8000) { while (!withContext(Dispatchers.Main) { controller.mediaItemCount == 4 }) delay(100) }
            assertFalse(withContext(Dispatchers.Main) { controller.playWhenReady })
            keys(KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_CENTER); focus("^(播放|暂停)$")
            phase = "directory play replaces queue"
            withTimeout(8000) { while (!withContext(Dispatchers.Main) { controller.mediaItemCount == 1 && controller.isPlaying }) delay(100) }
            keys(KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_BACK); focus("^目录 · 空目录$")
            instrumentation.uiAutomation.takeScreenshot()?.let { bitmap -> File(context.filesDir, "local-folder-browser.png").outputStream().use { bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) } }
            withContext(Dispatchers.Main) { controller.pause(); controller.stop() }
            val cueText = "TITLE \"SAF CUE\"\nFILE \"原创测试音.wav\" WAVE\n TRACK 01 AUDIO\n TITLE \"首段\"\n INDEX 01 00:00:00\n TRACK 02 AUDIO\n TITLE \"尾段\"\n INDEX 01 00:29:00\n"
            val cueDirectory = DocumentsContract.buildDocumentUriUsingTree(tree, "primary:Documents/$fixture/专辑").toString()
            val cueDocument = DocumentsContract.createDocument(context.contentResolver, android.net.Uri.parse(cueDirectory), "application/octet-stream", "z.cue") ?: error("自有 CUE 样本创建失败")
            context.contentResolver.openOutputStream(cueDocument)!!.use { it.write(cueText.toByteArray()) }
            val cueUri = cueDocument.toString()
            assertTrue(folders.list(tree.toString(), cueDirectory).any { isCueFile(it.name) })
            val cueSongs = CueRepository.local(context, tree.toString(), cueUri, "专辑/z.cue")
            assertEquals(listOf(29000L, 1000L), cueSongs.map { it.durationMs })
            val lyricDocument = DocumentsContract.createDocument(context.contentResolver, android.net.Uri.parse(cueDirectory), "application/octet-stream", "原创测试音.lrc") ?: error("原创歌词创建失败")
            context.contentResolver.openOutputStream(lyricDocument)!!.use { it.write("[00:29.00]授权目录歌词".toByteArray()) }
            val coverDocument = DocumentsContract.createDocument(context.contentResolver, android.net.Uri.parse(cueDirectory), "image/png", "cover.png") ?: error("原创封面创建失败")
            val bitmap = android.graphics.Bitmap.createBitmap(32, 32, android.graphics.Bitmap.Config.ARGB_8888)
            try {
                bitmap.eraseColor(android.graphics.Color.rgb(220, 170, 90))
                context.contentResolver.openOutputStream(coverDocument)!!.use { check(bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)) }
            } finally { bitmap.recycle() }
            val assets = MusicAssets(context).load(cueSongs.last())
            assertEquals("授权目录歌词", assets.lyrics!!.lines.first().text)
            assertEquals("同目录封面", assets.coverStatus)
            assertTrue(folders.list(tree.toString(), cueDirectory).none { isMusicAssetFile(it.name) })
            File(context.filesDir, "music-assets-saf-verification.json").writeText(JSONObject().put("status", "passed")
                .put("realSystemTreeGrant", true).put("authorizedSameDirectoryLyricsAndCover", true)
                .put("cueRetainsAudioDirectoryAndRevision", cueSongs.last().musicDirectory.isNotBlank() && cueSongs.last().fileRevision.isNotBlank())
                .put("assetsExcludedFromPlayableDirectoryRows", true).toString(2))
            withContext(Dispatchers.Main) {
                controller.setMediaItems(cueSongs.map { playbackItem(it, it.lines.first().episodes.first(), "CUE") }, 1, 0)
                // Queue checks may leave repeat-one enabled; the end-of-segment check owns its non-looping precondition.
                controller.repeatMode = androidx.media3.common.Player.REPEAT_MODE_OFF; controller.shuffleModeEnabled = false
                controller.prepare(); controller.play()
            }
            phase = "SAF CUE last segment ready"
            withTimeout(8000) { while (!withContext(Dispatchers.Main) { controller.isPlaying && controller.duration == 1000L }) delay(30) }
            phase = "SAF CUE last segment ends"
            withTimeout(8000) { while (!withContext(Dispatchers.Main) { controller.playbackState == androidx.media3.common.Player.STATE_ENDED }) delay(30) }
            File(context.filesDir, "cue-saf-verification.json").writeText(JSONObject().put("status", "passed").put("realSystemTreeGrant", true)
                .put("authorizedSiblingResolution", true).put("localCueAppearsInDirectory", true).put("lastSegmentDurationMs", 1000)
                .put("actualContentUriClipEnds", true).toString(2))
            withContext(Dispatchers.Main) { controller.pause(); controller.stop() }
            context.contentResolver.releasePersistableUriPermission(tree, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            // The picker also granted temporary access to this Activity. Finish it before checking revocation.
            withContext(Dispatchers.Main) { activity.finish() }
            delay(500)
            val monitor = instrumentation.addMonitor(MainActivity::class.java.name, null, false)
            try {
                val launch = shell("am start -W -n ${context.packageName}/com.freedesk.tv.MainActivity -f 0x10008000")
                File(context.filesDir, "local-folder-activity-launch.txt").writeText(launch)
                check(launch.contains("Status: ok")) { "System activity launch failed: $launch" }
                activity = instrumentation.waitForMonitorWithTimeout(monitor, 12_000) as? MainActivity ?: error("New activity was not observed")
            } finally { instrumentation.removeMonitor(monitor) }
            withContext(Dispatchers.Main) { ViewModelProvider(activity)[AppModel::class.java].page("音乐") }
            focus("^添加本地媒体$")
            keys(KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_DPAD_CENTER); focus("^选择音乐目录$")
            assertTrue(label(root()).contains("目录授权已失效"))
            keys(KeyEvent.KEYCODE_DPAD_CENTER)
            systemClick("使用此文件夹|使用这个文件夹|USE THIS FOLDER")
            systemClick("允许|ALLOW")
            focus("^目录 · 专辑$")
            assertTrue(context.contentResolver.persistedUriPermissions.any { it.uri == tree && it.isReadPermission })
            File(context.filesDir, "local-folder-verification.json").writeText(JSONObject().put("realSystemTreeGrant", true)
                .put("persistedReadGrant", true).put("nativeProviderQuery", true).put("nonAudioFiltered", true)
                .put("contentUriAudioProgress", true).put("playerReturnRestoresFolderAndTrack", true)
                .put("parentReturnRestoresDirectory", true).put("emptyDirectoryState", true)
                .put("releasedGrantAndFinishedActivityShowPermissionError", true).put("reselectSameTreeRestoresBrowsing", true)
                .put("appNavigationUsesRemoteKeys", true).put("systemPickerUsesAccessibilityClick", true)
                .put("directoryEnqueuePreservesPlayback", true).put("duplicateQueueIdsDistinct", true)
                .put("pausedEnqueueDoesNotPlay", true).put("directoryPlayReplacesQueue", true)
                .put("physicalUsbVerified", false).put("processDeathVerified", false).toString(2))
        } catch (failure: Exception) {
            val snapshot = withContext(Dispatchers.Main) { JSONObject().put("phase", phase).put("count", controller.mediaItemCount)
                .put("state", controller.playbackState).put("isPlaying", controller.isPlaying).put("playWhenReady", controller.playWhenReady)
                .put("position", controller.currentPosition).put("duration", controller.duration).put("repeatMode", controller.repeatMode)
                .put("shuffle", controller.shuffleModeEnabled).put("error", controller.playerError?.errorCodeName.orEmpty()) }
            File(context.filesDir, "local-folder-playback-failure.json").writeText(snapshot.put("status", "failed").toString(2))
            throw failure
        } finally {
            if (root()?.packageName?.toString() != context.packageName) instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
            withContext(Dispatchers.Main) { controller.pause(); controller.stop(); controller.clearMediaItems(); controller.release(); activity.finish() }
            withContext(Dispatchers.IO) {
                val songUri = DocumentsContract.buildDocumentUriUsingTree(tree, "primary:Documents/$fixture/专辑/原创测试音.wav").toString()
                (context.applicationContext as FreedeskApplication).library.deleteHistory(stableId(songUri))
                val cueUri = DocumentsContract.buildDocumentUriUsingTree(tree, "primary:Documents/$fixture/专辑/z.cue").toString()
                val store = (context.applicationContext as FreedeskApplication).library
                store.history().filter { it.media.segment?.cueIdentity == stableId(tree.toString(), cueUri) }.forEach { store.deleteHistory(it.media.id) }
            }
            preferences.edit().apply { if (oldRoot == null) remove("root") else putString("root", oldRoot) }.commit()
            if (context.contentResolver.persistedUriPermissions.any { it.uri == tree }) context.contentResolver.releasePersistableUriPermission(tree, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            shell("rm -f $base/专辑/原创测试音.wav")
            shell("rm -f $base/专辑/z.cue")
            shell("rm -f $base/专辑/原创测试音.lrc")
            shell("rm -f $base/专辑/cover.png")
            shell("rm -f $base/notes.txt")
            shell("rmdir $base/专辑/空目录")
            shell("rmdir $base/专辑")
            shell("rmdir $base")
        }
        Unit
    }
}
