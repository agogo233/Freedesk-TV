package com.freedesk.tv

import android.app.ActivityManager
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.SystemClock
import android.view.KeyEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File

class OwnedYouTubeLifecycleDeviceTest {
    @Test fun realModulePlaybackCyclesSampleNaturalProcessMemory() = runBlocking<Unit> {
        val args = InstrumentationRegistry.getArguments()
        val count = args.getString("ownedModuleLifecycle")?.toIntOrNull() ?: 0
        assumeTrue(count == 3 || count == 50)
        val replayAfterIdle = args.getString("ownedIdleReplay") == "true"
        require(!replayAfterIdle || count == 3)
        val inst = InstrumentationRegistry.getInstrumentation()
        val context = inst.targetContext
        check(context.packageName == "com.freedesk.tv.performance748")
        val mainPid = Process.myPid()
        val moduleName = "${context.packageName}:youtube"
        val manager = context.getSystemService(ActivityManager::class.java)
        val label = "目录封面 00"
        val clip = ownedVideoFixture(context, 10)
        val video = clip.readBytes()
        val control = File(context.filesDir, "owned-cover-lab.txt")
        val frames = File(context.filesDir, "owned-cover-first-frame.txt")
        val releases = File(context.filesDir, "owned-youtube-player-release.csv")
        val cache = File(context.filesDir, "owned-cover-lab-youtube.csv")
        val output = File(context.filesDir, "owned-youtube-module-lifecycle.json")
        listOf(frames, releases, cache).forEach { it.delete() }
        val picture = Bitmap.createBitmap(320, 180, Bitmap.Config.ARGB_8888)
        val cover = try {
            picture.eraseColor(Color.rgb(35, 86, 159))
            ByteArrayOutputStream().use { buffer ->
                check(picture.compress(Bitmap.CompressFormat.PNG, 100, buffer))
                buffer.toByteArray()
            }
        } finally { picture.recycle() }
        val samples = JSONArray()
        val cycles = JSONArray()
        val proof = JSONObject().put("status", "running").put("requestedCycles", count)
            .put("mainPid", mainPid).put("memory", samples).put("cycles", cycles).put("forcedGc", false)
        var stage = "before-module"
        fun flush() { output.writeText(proof.put("stage", stage).toString(2)) }
        fun shell(command: String): String =
            ParcelFileDescriptor.AutoCloseInputStream(inst.uiAutomation.executeShellCommand(command))
                .bufferedReader().use { it.readText() }
        fun processId() = manager.runningAppProcesses.orEmpty().firstOrNull { it.processName == moduleName }?.pid
        val totalPattern = Regex("(?m)^\\s*TOTAL PSS:\\s*(\\d+)")
        fun memory(pid: Int): JSONObject {
            val value = shell("dumpsys meminfo $pid")
            val total = totalPattern.find(value)?.groupValues?.get(1)?.toIntOrNull()
            if (total == null && pid != processId() && pid != mainPid) return JSONObject().put("endedDuringSample", pid)
            checkNotNull(total) { "PSS missing for PID $pid" }
            val result = JSONObject().put("pid", pid).put("pssKiB", total)
            for ((name, field) in mapOf("javaHeapKiB" to "Java Heap", "nativeHeapKiB" to "Native Heap", "graphicsKiB" to "Graphics")) {
                Regex("(?m)^\\s*$field:\\s*(\\d+)").find(value)?.let { result.put(name, it.groupValues[1].toInt()) }
            }
            return result
        }
        fun at(phase: String): JSONObject {
            stage = phase
            val row = JSONObject().put("atMs", SystemClock.elapsedRealtime()).put("phase", phase).put("main", memory(mainPid))
            processId()?.let { pid ->
                val youtube = memory(pid)
                val resources = shell("dumpsys -t 5 media.resource_manager").lineSequence().toList()
                if ("  Processes:" in resources && processId() == pid) {
                    val owned = resources.dropWhile { it.trim() != "Pid: $pid" }.drop(1)
                        .takeWhile { !it.startsWith("    Pid:") && !it.startsWith("  Events logs") && !it.startsWith("  Process Pid override") }
                    val videoCodec = Regex("^\\s+(?:non-secure|secure)-codec/video-codec:\\[.*\\]:(\\d+)\\s*$")
                    youtube.put("videoDecoders", owned.sumOf { videoCodec.matchEntire(it)?.groupValues?.get(1)?.toInt() ?: 0 })
                }
                row.put("youtube", youtube)
            }
            samples.put(row)
            flush()
            return row
        }
        val automation = inst.uiAutomation
        fun find(text: String): AccessibilityNodeInfo? {
            if (android.os.Build.VERSION.SDK_INT >= 33) automation.clearCache()
            fun visit(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
                if (node == null) return null
                val label = node.text?.toString() ?: node.contentDescription?.toString()
                if (node.isVisibleToUser && (label == text || label?.startsWith("$text\n") == true)) return node
                repeat(node.childCount) { visit(node.getChild(it))?.let { found -> node.recycle(); return found } }
                node.recycle()
                return null
            }
            return visit(automation.rootInActiveWindow)
        }
        fun visible(text: String) = find(text)?.let { it.recycle(); true } == true
        fun click(text: String) {
            var node = find(text)
            while (node != null) {
                val acted = node.isEnabled && node.isClickable && node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                val parent = if (acted) null else node.parent
                node.recycle()
                if (acted) return
                node = parent
            }
            error("No click target for $text")
        }
        suspend fun await(description: String, test: () -> Boolean) {
            try { withTimeout(12_000) { while (!test()) delay(70) } }
            catch (failure: kotlinx.coroutines.TimeoutCancellationException) { throw AssertionError(description, failure) }
        }
        fun recorded(file: File) = if (file.isFile) file.readLines().filter { it.isNotBlank() } else emptyList()
        val catalogVisible = { visible("返回 Freedesk") && visible(label) }
        OwnedMediaHttpServer { request ->
            when {
                request.path == "/owned.mp4" -> OwnedMediaHttpServer.Reply(video, headers = mapOf("Content-Type" to "video/mp4"))
                Regex("/catalog/\\d+\\.png").matches(request.path) -> OwnedMediaHttpServer.Reply(cover, headers = mapOf("Content-Type" to "image/png"))
                else -> OwnedMediaHttpServer.Reply(byteArrayOf(), code = 404)
            }
        }.use { server ->
            control.writeText("${server.url}\n${clip.name}\nlifecycle\n")
            val activity = inst.startActivitySync(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            try {
                inst.setInTouchMode(false)
                await("Freedesk navigation") { visible("YouTube") }
                at("before-module")
                assertNull(processId())
                click("YouTube")
                await("Local catalogue in the YouTube process") { catalogVisible() && server.requests.isNotEmpty() }
                val pid = requireNotNull(processId())
                assertNotEquals(mainPid, pid)
                proof.put("youtubePid", pid)
                at("directory-before-cycles")
                repeat(count) { index ->
                    val number = index + 1
                    if (replayAfterIdle && number == count) {
                        delay(20_000)
                        val idle = at("directory-before-idle-replay").getJSONObject("youtube")
                        assertEquals("Unused video decoder must expire before replay", 0, idle.getInt("videoDecoders"))
                    }
                    stage = "cycle-$number-start"
                    val started = SystemClock.elapsedRealtimeNanos()
                    click(label)
                    await("Decoded first frame at cycle $number") { recorded(frames).size == number }
                    val frame = recorded(frames).last().toLong()
                    assertTrue("First frame must belong to the current entry", frame > started)
                    if (number == 1 || number == count) at("playing-$number")
                    stage = "cycle-$number-back"
                    repeat(4) {
                        if (!catalogVisible()) { inst.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK); delay(390) }
                    }
                    await("Player release and catalogue at cycle $number") { catalogVisible() && recorded(releases).size == number }
                    val release = recorded(releases).last().split(',')
                    assertEquals(3, release.size)
                    assertEquals(pid, release[1].toInt())
                    assertEquals("true", release[2])
                    assertEquals(pid, processId())
                    cycles.put(JSONObject().put("cycle", number).put("clickToDecodedFrameMs", (frame - started) / 1_000_000)
                        .put("releasedAtMs", release[0].toLong() / 1_000_000))
                    if (number % 10 == 0) at("directory-after-$number") else flush()
                }
                at("directory-idle-0s")
                if (count == 50) {
                    delay(30_000); at("directory-idle-30s")
                    delay(60_000); at("directory-idle-90s")
                }
                stage = "explicit-module-exit"
                click("返回 Freedesk")
                await("Return to the main process") { visible("YouTube") && !visible("返回 Freedesk") }
                await("Zero strong cache after module disposal") {
                    recorded(cache).lastOrNull()?.split(',')?.let { it.size == 7 && it[2] == "disposed" && it[3] == "0" && it[5] == "0" } == true
                }
                at("module-exit-0s")
                if (count == 50) {
                    delay(30_000); at("module-exit-30s")
                    delay(60_000); at("module-exit-90s")
                }
                assertEquals(count, recorded(frames).size)
                assertEquals(count, recorded(releases).size)
                assertTrue(server.requests.any { it.path == "/owned.mp4" })
                stage = "passed"
                proof.put("status", "passed").put("strongImageCachesDisposed", true).put("replayedAfterIdle", replayAfterIdle)
            } catch (failure: Throwable) {
                proof.put("status", "failed").put("failureType", failure.javaClass.simpleName)
                throw failure
            } finally {
                proof.put("loopbackVideoRequests", server.requests.count { it.path == "/owned.mp4" })
                flush()
                control.delete()
                inst.runOnMainSync { activity.finish() }
            }
        }
    }
}
