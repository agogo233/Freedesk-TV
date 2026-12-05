package com.freedesk.tv

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicIntegerArray
import java.util.concurrent.atomic.AtomicLongArray

/** Uses the production directory and player UI with app-local HTTP responses in the isolated lab. */
class OwnedYouTubeCoverPriorityDeviceTest {
    @Test fun visibleCoverPaintAndClickPlaybackDoNotWaitForDirectoryContinuation() = runBlocking<Unit> {
        assumeTrue(InstrumentationRegistry.getArguments().getString("ownedCoverPriorityLab") == "true")
        val inst = InstrumentationRegistry.getInstrumentation()
        val context = inst.targetContext
        check(context.packageName == "com.freedesk.tv.performance748")
        val file = ownedVideoFixture(context, 6)
        val video = file.readBytes()
        val control = File(context.filesDir, "owned-cover-lab.txt")
        val cancellations = File(context.filesDir, "owned-cover-browse-cancelled.txt")
        val firstFrame = File(context.filesDir, "owned-cover-first-frame.txt")
        val proof = JSONObject()
        val firstStarts = AtomicLongArray(2)
        val continuations = AtomicLongArray(2)
        val continuationCalls = AtomicIntegerArray(2)
        val firstRequests = AtomicInteger()
        val gates = List(2) { CountDownLatch(1) }
        val receivedTokens = ConcurrentLinkedQueue<String>()
        val fixtureTimeouts = AtomicInteger()
        val cover = Bitmap.createBitmap(320, 180, Bitmap.Config.ARGB_8888)
        val png = try {
            cover.eraseColor(Color.rgb(27, 218, 99))
            ByteArrayOutputStream().use { stream ->
                check(cover.compress(Bitmap.CompressFormat.PNG, 100, stream))
                stream.toByteArray()
            }
        } finally { cover.recycle() }
        fun page(epoch: Int, start: Int): ByteArray {
            val rows = JSONArray()
            repeat(50) { offset ->
                val number = start + offset
                val id = "z" + number.toString().padStart(10, '0')
                rows.put(JSONObject().put("videoRenderer", JSONObject().put("videoId", id)
                    .put("title", JSONObject().put("simpleText", "优先级样本 %02d".format(number)))
                    .put("thumbnail", JSONObject().put("thumbnails", JSONArray().put(JSONObject().put("url", "https://cover-lab.invalid/cover/$epoch/$number.png"))))))
            }
            if (start == 0) rows.put(JSONObject().put("continuationCommand", JSONObject().put("token", "owned-$epoch")))
            return JSONObject().put("contents", rows).toString().toByteArray()
        }
        val pathPattern = Regex("/cover/[01]/[0-9]{1,3}\\.png")
        OwnedMediaHttpServer { request ->
            when (request.path) {
                "/tv" -> OwnedMediaHttpServer.Reply("""{"INNERTUBE_CLIENT_VERSION":"1.0.0"}""".toByteArray())
                "/owned.mp4" -> OwnedMediaHttpServer.Reply(video, headers = mapOf("Content-Type" to "video/mp4"))
                // The finite homepage tail supplies 50 items. The existing discovery fallback supplies another 50.
                "/youtubei/v1/search" -> OwnedMediaHttpServer.Reply(page(1, 100))
                "/youtubei/v1/browse" -> {
                    val token = JSONObject(request.body).optString("continuation")
                    receivedTokens.add(token)
                    if (token.isEmpty()) {
                        val epoch = firstRequests.getAndIncrement()
                        check(epoch in 0..1)
                        val response = page(epoch, 0)
                        firstStarts.set(epoch, SystemClock.elapsedRealtimeNanos())
                        OwnedMediaHttpServer.Reply(response)
                    } else {
                        val epoch = token.removePrefix("owned-").toInt()
                        val occurrence = continuationCalls.incrementAndGet(epoch)
                        if (occurrence == 1) continuations.set(epoch, SystemClock.elapsedRealtimeNanos())
                        if (!gates[epoch].await(12, TimeUnit.SECONDS)) fixtureTimeouts.incrementAndGet()
                        OwnedMediaHttpServer.Reply(page(epoch, 50))
                    }
                }
                else -> if (pathPattern.matches(request.path))
                    OwnedMediaHttpServer.Reply(png, headers = mapOf("Content-Type" to "image/png"))
                else OwnedMediaHttpServer.Reply(byteArrayOf(), 404)
            }
        }.use { server ->
            control.writeText("${server.url}\n${file.name}\ntraffic\n")
            val activity = inst.startActivitySync(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            val automation = inst.uiAutomation
            fun find(text: String, prefix: Boolean = false): AccessibilityNodeInfo? {
                if (android.os.Build.VERSION.SDK_INT >= 33) automation.clearCache()
                fun visit(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
                    if (node == null) return null
                    val label = node.text?.toString() ?: node.contentDescription?.toString().orEmpty()
                    if (node.isVisibleToUser && (if (prefix) label.startsWith(text) else label == text)) return node
                    repeat(node.childCount) { visit(node.getChild(it))?.let { found -> node.recycle(); return found } }
                    node.recycle()
                    return null
                }
                return visit(automation.rootInActiveWindow)
            }
            fun visible(text: String) = find(text)?.let { it.recycle(); true } == true
            fun activeLabels(): List<String> = buildList {
                fun visit(node: AccessibilityNodeInfo?) {
                    if (node == null) return
                    if (node.isVisibleToUser) (node.text ?: node.contentDescription)?.toString()?.let { add(it) }
                    if (size < 100) repeat(node.childCount) { visit(node.getChild(it)) }
                    node.recycle()
                }
                val root = automation.rootInActiveWindow
                if (root?.packageName?.toString() == context.packageName) visit(root)
                else root?.recycle()
            }
            fun click(text: String, prefix: Boolean = false, beforeDispatch: () -> Unit = {}): Boolean {
                var node = find(text, prefix)
                while (node != null) {
                    val acted = if (node.isEnabled && node.isClickable) {
                        beforeDispatch()
                        node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                    } else false
                    val parent = if (acted) null else node.parent
                    node.recycle()
                    if (acted) return true
                    node = parent
                }
                return false
            }
            fun firstCoverVisible(): Boolean {
                var card = find("优先级样本 00", prefix = true)
                while (card != null && !card.isClickable) {
                    val parent = card.parent
                    card.recycle()
                    card = parent
                }
                val bounds = Rect().also((card ?: return false)::getBoundsInScreen)
                card.recycle()
                val screenshot = automation.takeScreenshot() ?: return false
                try {
                    var matches = 0
                    for (column in 1..5) {
                        val x = bounds.left + bounds.width() * column / 6
                        if (x !in 0 until screenshot.width) continue
                        for (row in 1..7) {
                            val y = bounds.top + bounds.height() * row / 8
                            if (y !in 0 until screenshot.height) continue
                            val pixel = screenshot.getPixel(x, y)
                            if (Color.green(pixel) > 170 && Color.red(pixel) < 70 && Color.blue(pixel) in 45..145) matches++
                        }
                    }
                    proof.put("lastMeasuredCard", bounds.toShortString()).put("coverColorMatches", matches)
                    return matches >= 3
                } finally { screenshot.recycle() }
            }
            suspend fun await(check: () -> Boolean) = withTimeout(7_000) { while (!check()) delay(80) }
            fun stamp(file: File) = if (file.isFile) file.readLines().lastOrNull()?.toLongOrNull() ?: 0L else 0L
            suspend fun waitForPreview(epoch: Int): JSONObject {
                await { continuations.get(epoch) != 0L && visible("50个视频") }
                proof.put("stage", "preview-cover-$epoch")
                await { firstCoverVisible() }
                val painted = SystemClock.elapsedRealtimeNanos()
                assertFalse(visible("100个视频"))
                assertEquals(1L, gates[epoch].count)
                val requests = server.requests.filter { it.path.startsWith("/cover/$epoch/") }.map { it.path }.toSet().size
                assertTrue("Lazy first viewport must not request all 50 covers", requests in 1..49)
                return JSONObject().put("firstResponseToVisibleCoverMs", (painted - firstStarts.get(epoch)) / 1_000_000)
                    .put("pendingContinuationToVisibleCoverMs", (painted - continuations.get(epoch)) / 1_000_000)
                    .put("visibleCoverRequests", requests).put("previewItems", 50)
            }
            try {
                inst.setInTouchMode(false)
                proof.put("stage", "open")
                await { visible("YouTube") }
                assertTrue(click("YouTube"))
                val complete = waitForPreview(0)
                proof.put("normalBatch", complete).put("stage", "normal-batch")
                gates[0].countDown()
                await { visible("100个视频") }
                complete.put("finalItems", 100)

                proof.put("stage", "refresh")
                assertTrue(click("刷新"))
                val interrupted = waitForPreview(1)
                proof.put("interruptedBatch", interrupted).put("stage", "click")
                val before = stamp(cancellations)
                var clickedAt = 0L
                assertTrue(click("优先级样本 00", prefix = true) { clickedAt = SystemClock.elapsedRealtimeNanos() })
                await { stamp(cancellations) > before }
                interrupted.put("clickToOldHttpCancellationMs", (stamp(cancellations) - clickedAt) / 1_000_000)
                proof.put("stage", "local-first-frame")
                await { stamp(firstFrame) > clickedAt }
                assertTrue(server.requests.any { it.path == "/owned.mp4" })
                assertEquals(1L, gates[1].count)
                interrupted.put("clickToDecodedFirstFrameMs", (stamp(firstFrame) - clickedAt) / 1_000_000)
                    .put("frameBeforeContinuationReleased", true)
                gates[1].countDown()

                proof.put("stage", "return-to-directory")
                repeat(4) {
                    if (!visible("返回 Freedesk")) { inst.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK); delay(370) }
                }
                await { visible("返回 Freedesk") && visible("50个视频") }
                proof.put("stage", "resume-append")
                assertTrue(click("加载下一页"))
                await { visible("150个视频") && !visible("正在连接 YouTube…") }
                assertEquals(2, firstRequests.get())
                assertEquals(1, continuationCalls.get(0))
                assertEquals(2, continuationCalls.get(1))
                assertEquals(1, server.requests.count { it.path == "/youtubei/v1/search" })
                assertEquals(0, fixtureTimeouts.get())
                interrupted.put("resumedItems", 150).put("resumeAddedItems", 100).put("resumedWithSameContinuation", true)
                assertTrue(click("返回 Freedesk"))
                await { visible("YouTube") && !visible("返回 Freedesk") }
                proof.put("stage", "passed").put("status", "passed")
            } finally {
                gates.forEach { it.countDown() }
                if (proof.optString("status") != "passed") {
                    val labels = activeLabels()
                    proof.put("visibleLabels", JSONArray(labels))
                    if (labels.isNotEmpty()) {
                        automation.takeScreenshot()?.let { screenshot ->
                            try {
                                File(context.filesDir, "owned-cover-priority-screen.png").outputStream().use {
                                    screenshot.compress(Bitmap.CompressFormat.PNG, 100, it)
                                }
                            } finally { screenshot.recycle() }
                        }
                    }
                }
                val counts = JSONObject()
                server.requests.groupingBy { request ->
                    if (request.path.startsWith("/cover/")) request.path.substringBeforeLast('/') else request.path
                }.eachCount().forEach { (path, count) -> counts.put(path, count) }
                proof.put("requests", counts).put("browseTokens", JSONArray(receivedTokens.toList()))
                File(context.filesDir, "owned-cover-priority-proof.json").writeText(proof.toString(2))
                inst.runOnMainSync { activity.finish() }
                control.delete()
            }
        }
    }
}
