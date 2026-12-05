package com.freedesk.tv

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Process
import android.os.SystemClock
import android.view.KeyEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.test.platform.app.InstrumentationRegistry
import coil.Coil
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File

/** Measures the actual Compose image loaders in the main and :youtube processes of the lab APK. */
class OwnedCoverCacheDeviceTest {
    @Test fun measureLoadedCoverCachesAcrossModuleAndPlayer() = runBlocking<Unit> {
        val args = InstrumentationRegistry.getArguments()
        val mode = args.getString("ownedCoverCacheLab")
        assumeTrue(mode == "standard" || mode == "low")
        val inst = InstrumentationRegistry.getInstrumentation()
        val context = inst.targetContext
        check(context.packageName == "com.freedesk.tv.performance748")
        val clip = ownedVideoFixture(context, 24)
        val settings = TvDisplaySettings(lowPower = mode == "low")
        assertTrue(context.getSharedPreferences("display", 0).edit().putBoolean("lowPower", settings.lowPower).commit())
        DisplaySettingsStore.publish(context, settings)
        val control = File(context.filesDir, "owned-cover-lab.txt")
        val youtubeLog = File(context.filesDir, "owned-cover-lab-youtube.csv")
        val proofFile = File(context.filesDir, "owned-cover-lab-proof.json")
        youtubeLog.delete()
        val probe = JSONObject().put("mode", mode).put("mainPid", Process.myPid())
        val samples = JSONArray()
        val image = Bitmap.createBitmap(640, 480, Bitmap.Config.ARGB_8888)
        val png = try {
            image.eraseColor(Color.rgb(43, 123, 179))
            ByteArrayOutputStream().use { output ->
                check(image.compress(Bitmap.CompressFormat.PNG, 100, output))
                output.toByteArray()
            }
        } finally { image.recycle() }
        val sizes = mapOf("main" to 100, "catalog" to 100, "player" to 50)
        val requestPaths = Regex("/(main|catalog|player)/(\\d+)\\.png")
        OwnedMediaHttpServer { request ->
            val match = requestPaths.matchEntire(request.path)
            if (match != null && match.groupValues[2].toInt() in 0 until sizes.getValue(match.groupValues[1]))
                OwnedMediaHttpServer.Reply(png, headers = mapOf("Content-Type" to "image/png", "Cache-Control" to "max-age=3600"))
            else OwnedMediaHttpServer.Reply(byteArrayOf(), code = 404)
        }.use { server ->
            control.writeText("${server.url}\n${clip.name}\n")
            val activity = inst.startActivitySync(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
            val app = context.applicationContext as FreedeskApplication
            val cache = requireNotNull(Coil.imageLoader(context).memoryCache)
            val source = Source("owned-art", "本地封面来源", server.url, 4, origin = "owned-art")
            val items = (0 until 100).map { Media("owned-$it", source.id, it.toString(), "主界面封面 %02d".format(it), "${server.url}/main/$it.png") }
            val state = AppState(page = "影视", sources = listOf(source), selectedSource = source.id, activeRepository = source.origin, items = items)
            val model = AppModel(app)
            val automation = inst.uiAutomation

            fun find(matches: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo? {
                if (android.os.Build.VERSION.SDK_INT >= 33) automation.clearCache()
                fun visit(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
                    if (node == null) return null
                    if (node.isVisibleToUser && matches(node)) return node
                    repeat(node.childCount) { visit(node.getChild(it))?.let { found -> node.recycle(); return found } }
                    node.recycle()
                    return null
                }
                return visit(automation.rootInActiveWindow)
            }
            fun label(node: AccessibilityNodeInfo) = node.text?.toString() ?: node.contentDescription?.toString().orEmpty()
            fun findTitle(prefix: String) = find { label(it).startsWith(prefix) }
            fun visible(prefix: String) = findTitle(prefix)?.let { it.recycle(); true } == true
            fun catalogVisible() = visible("返回 Freedesk") && visible("目录封面")
            fun action(from: AccessibilityNodeInfo?, command: Int): Boolean {
                var node = from
                while (node != null) {
                    val acted = node.actionList.any { it.id == command } && node.performAction(command)
                    val parent = if (acted) null else node.parent
                    node.recycle()
                    if (acted) return true
                    node = parent
                }
                return false
            }
            fun requests(group: String) = server.requests.map { it.path }.filter { it.startsWith("/$group/") }.toSet().size
            fun measurements(): List<String>? = if (!youtubeLog.isFile) null else youtubeLog.readLines().asReversed()
                .firstNotNullOfOrNull { line -> line.split(',').takeIf { it.size == 7 && it.last().toIntOrNull() != null } }
            var phase = "main"
            fun sample() {
                val row = JSONObject().put("stage", phase).put("mainBytes", cache.size).put("mainBudgetBytes", cache.maxSize)
                measurements()?.let { values ->
                    val now = SystemClock.elapsedRealtimeNanos()
                    row.put("youtubeSampleAgeMs", (now - values[0].toLong()) / 1_000_000).put("youtubePid", values[1].toInt())
                        .put("sampleType", values[2]).put("catalogBytes", values[3].toInt()).put("catalogBudgetBytes", values[4].toInt())
                        .put("playerBytes", values[5].toInt()).put("playerBudgetBytes", values[6].toInt())
                }
                samples.put(row)
            }
            suspend fun await(check: () -> Boolean) = withTimeout(10_000) { while (!check()) delay(60) }
            suspend fun key(code: Int) { inst.sendKeyDownUpSync(code); delay(160) }
            suspend fun sweep(prefix: String, group: String) {
                await { visible(prefix) && requests(group) > 0 }
                var attempts = 0
                val required = sizes.getValue(group)
                while (requests(group) < required && attempts++ < 55) {
                    if (!action(findTitle(prefix), AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)) break
                    delay(340)
                    sample()
                }
                await { requests(group) == required }
                delay(350)
                sample()
            }
            try {
                inst.setInTouchMode(false)
                withContext(Dispatchers.Main) { activity.setContent {
                    TvDisplayTheme(settings) { FreedeskApp(state, model, null, {}, {}, {}, {}, 0) }
                } }
                sweep("主界面封面", "main")
                assertTrue(cache.size > 0)
                assertEquals(settings.lowPower, DisplaySettingsStore.read(context).lowPower)
                probe.put("publishedLowPower", settings.lowPower)
                phase = "catalog"
                assertTrue(action(findTitle("YouTube"), AccessibilityNodeInfo.ACTION_CLICK))
                sweep("目录封面", "catalog")
                assertTrue(requireNotNull(measurements())[3].toInt() > 0)
                assertNotEquals(Process.myPid(), requireNotNull(measurements())[1].toInt())

                phase = "player"
                assertTrue(action(findTitle("目录封面"), AccessibilityNodeInfo.ACTION_CLICK))
                await { visible("播放设置") }
                key(KeyEvent.KEYCODE_DPAD_DOWN)
                key(KeyEvent.KEYCODE_DPAD_DOWN)
                await { visible("推荐视频") }
                sweep("推荐封面", "player")
                assertTrue(requireNotNull(measurements())[5].toInt() > 0)

                phase = "player-exit"
                probe.put("exitStep", "close-recommendations")
                assertTrue(action(findTitle("关闭推荐"), AccessibilityNodeInfo.ACTION_CLICK))
                await { !visible("推荐视频") }
                probe.put("exitStep", "back-to-catalog")
                val backSteps = JSONArray()
                probe.put("backSteps", backSteps)
                // Back can dismiss the seek preview and controls before returning to the grid.
                repeat(4) {
                    if (!catalogVisible()) {
                        key(KeyEvent.KEYCODE_BACK)
                        delay(280)
                        backSteps.put(JSONObject().put("controls", visible("播放设置")).put("catalog", catalogVisible())
                            .put("checkpointError", visible("播放进度保存失败")))
                    }
                }
                await { catalogVisible() }
                probe.put("exitStep", "observe-player-cache-release")
                await { measurements()?.get(5) == "0" }
                sample()
                phase = "module-exit"
                assertTrue(action(findTitle("返回 Freedesk"), AccessibilityNodeInfo.ACTION_CLICK))
                await { visible("主界面封面") && measurements()?.get(2) == "disposed" }
                val disposed = requireNotNull(measurements())
                assertEquals(0, disposed[3].toInt())
                assertEquals(0, disposed[5].toInt())
                sample()
                assertTrue(server.requests.all { requestPaths.matches(it.path) })
                probe.put("status", "passed").put("crossProcess", true)
            } finally {
                val counts = JSONObject()
                sizes.keys.forEach { counts.put(it, requests(it)) }
                probe.put("lastStage", phase).put("imageRequestsByScope", counts).put("samples", samples)
                proofFile.writeText(probe.toString(2))
                withContext(Dispatchers.Main) { activity.finish() }
                control.delete()
            }
        }
    }
}
