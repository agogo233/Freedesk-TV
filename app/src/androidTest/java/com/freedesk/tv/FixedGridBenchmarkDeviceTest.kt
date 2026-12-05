package com.freedesk.tv

import android.content.Intent
import android.graphics.Bitmap
import android.os.Handler
import android.os.HandlerThread
import android.view.FrameMetrics
import android.view.KeyEvent
import android.view.Window
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.*
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/** Production MediaCard only: not a startup, full-page, network or playback benchmark. */
class FixedGridBenchmarkDeviceTest {
    @Test fun warmLocalHundredCardGrid() = runBlocking<Unit> {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("fixedGridBenchmark") == "true")
        val label = args.getString("benchmarkLabel") ?: "probe"
        require(label.matches(Regex("[a-zA-Z0-9_-]{1,48}")))
        val inst = InstrumentationRegistry.getInstrumentation()
        val context = inst.targetContext
        val dir = File(context.cacheDir, "fixed-grid-752").apply { mkdirs() }
        val rows = (0 until 100).map { index ->
            val file = File(dir, "poster-$index.png")
            if (!file.exists()) {
                val image = Bitmap.createBitmap(192, 288, Bitmap.Config.ARGB_8888)
                image.eraseColor(android.graphics.Color.rgb((index * 31) % 200, (index * 47) % 200, (index * 67) % 200))
                file.outputStream().use { image.compress(Bitmap.CompressFormat.PNG, 100, it) }; image.recycle()
            }
            Media("grid-$index", "owned-grid", index.toString(), "本地测试影片 ${index.toString().padStart(3, '0')}",
                poster = file.toURI().toString(), remark = "固定测试资源")
        }
        val activity = inst.startActivitySync(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
        val metricIds = intArrayOf(FrameMetrics.TOTAL_DURATION, FrameMetrics.DEADLINE, FrameMetrics.UNKNOWN_DELAY_DURATION,
            FrameMetrics.INPUT_HANDLING_DURATION, FrameMetrics.ANIMATION_DURATION, FrameMetrics.LAYOUT_MEASURE_DURATION,
            FrameMetrics.DRAW_DURATION, FrameMetrics.SYNC_DURATION, FrameMetrics.COMMAND_ISSUE_DURATION,
            FrameMetrics.SWAP_BUFFERS_DURATION, FrameMetrics.GPU_DURATION)
        val metricNames = listOf("totalNs", "deadlineNs", "unknownDelayNs", "inputNs", "animationNs", "layoutNs", "drawNs", "syncNs", "commandNs", "swapNs", "gpuNs")
        val frames = java.util.Collections.synchronizedList(mutableListOf<LongArray>())
        val gridRef = java.util.concurrent.atomic.AtomicReference<LazyGridState>()
        val diagnostics = args.getString("gridDiagnostics") == "true"
        val settledInput = args.getString("settledInput") == "true"
        val keyLayouts = JSONArray()
        val collecting = AtomicBoolean(false)
        val dropped = AtomicInteger()
        val focused = AtomicInteger(-1)
        val focusedAt = AtomicLong()
        val thread = HandlerThread("owned-grid-metrics").apply { start() }
        val listener = Window.OnFrameMetricsAvailableListener { _, metrics, lost ->
            if (collecting.get() && metrics.getMetric(FrameMetrics.FIRST_DRAW_FRAME) == 0L) {
                frames.add(LongArray(metricIds.size) { metrics.getMetric(metricIds[it]) })
                dropped.addAndGet(lost)
            }
        }
        val latencies = mutableListOf<Long>()
        var refreshRate = 0f
        suspend fun layout() = withContext(Dispatchers.Main) {
            val grid = gridRef.get()
            JSONObject().put("focused", focused.get()).put("scrolling", grid?.isScrollInProgress)
                .put("visible", JSONArray(grid?.layoutInfo?.visibleItemsInfo.orEmpty().map {
                    JSONObject().put("index", it.index).put("x", it.offset.x).put("y", it.offset.y)
                        .put("width", it.size.width).put("height", it.size.height)
                }))
        }
        suspend fun key(code: Int, expected: Int, record: Boolean) {
            if (settledInput) withTimeout(2000) {
                var stable = 0
                while (stable < 3) {
                    stable = if (withContext(Dispatchers.Main) { gridRef.get()?.isScrollInProgress == false }) stable + 1 else 0
                    delay(17)
                }
            }
            val before = focused.get()
            val beforeLayout = if (diagnostics) layout() else null
            val start = System.nanoTime()
            inst.sendKeyDownUpSync(code)
            try { withTimeout(2000) { while (focused.get() != expected) delay(5) } }
            catch (e: TimeoutCancellationException) {
                val failure = JSONObject().put("status", "focus-mismatch").put("key", code)
                    .put("before", before).put("expected", expected).put("actual", focused.get())
                    .put("beforeLayout", beforeLayout).put("afterLayout", layout()).put("recording", record)
                File(context.filesDir, "grid-benchmark-752-$label-failure.json").writeText(failure.toString())
                throw AssertionError("Focus mismatch: key=$code before=$before expected=$expected actual=${focused.get()} recording=$record", e)
            }
            if (record) latencies.add(focusedAt.get() - start)
            if (diagnostics) keyLayouts.put(JSONObject().put("key", code).put("before", beforeLayout).put("after", layout()))
            delay(170)
        }
        try {
            inst.setInTouchMode(false)
            withContext(Dispatchers.Main) {
                refreshRate = activity.display!!.refreshRate
                activity.window.addOnFrameMetricsAvailableListener(listener, Handler(thread.looper))
                activity.setContent {
                    TvDisplayTheme(TvDisplaySettings()) {
                        val inherited = LocalTvDisplay.current
                        CompositionLocalProvider(LocalTvDisplay provides inherited.copy(television = true)) {
                            val first = remember { FocusRequester() }
                            val grid = rememberLazyGridState()
                            SideEffect { gridRef.set(grid) }
                            LaunchedEffect(Unit) { withFrameNanos { }; first.requestFocus() }
                            LazyVerticalGrid(GridCells.Fixed(7), Modifier.fillMaxSize().background(Color(0xFF151515)).padding(32.dp),
                                state = grid,
                                horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                                itemsIndexed(rows, key = { _, item -> item.id }) { index, item ->
                                    MediaCard(item, true, Modifier.fillMaxWidth().onFocusChanged {
                                        if (it.isFocused) { focusedAt.set(System.nanoTime()); focused.set(index) }
                                    }.then(if (index == 0) Modifier.focusRequester(first) else Modifier), poster = true) {}
                                }
                            }
                        }
                    }
                }
            }
            withTimeout(10_000) { while (focused.get() != 0) delay(20) }
            // Prime all rows, then restore the identical initial focus before recording.
            for (row in 1..14) key(KeyEvent.KEYCODE_DPAD_DOWN, row * 7, false)
            for (row in 13 downTo 0) key(KeyEvent.KEYCODE_DPAD_UP, row * 7, false)
            delay(500)
            collecting.set(true)
            repeat(2) {
                for (row in 1..12) key(KeyEvent.KEYCODE_DPAD_DOWN, row * 7, true)
                for (row in 11 downTo 0) key(KeyEvent.KEYCODE_DPAD_UP, row * 7, true)
            }
            delay(500)
            collecting.set(false)
            assertEquals(0, focused.get())
            assertEquals(48, latencies.size)
            assertTrue("No useful frame samples", frames.size > 20)
            val proof = JSONObject().put("status", "passed").put("label", label)
                .put("version", context.packageManager.getPackageInfo(context.packageName, 0).versionName)
                .put("scope", "production MediaCard; fixed test grid; warm local images; focus-state acknowledgement is not visual latency")
                .put("items", rows.size).put("columns", 7).put("refreshRate", refreshRate)
                .put("frameMetricsDropped", dropped.get()).put("focusAcknowledgementNs", JSONArray(latencies))
                .put("diagnostics", diagnostics).put("settledInput", settledInput).put("keyLayouts", keyLayouts)
                .put("frames", JSONArray(frames.map { values -> JSONObject().apply { metricNames.forEachIndexed { index, name -> put(name, values[index]) } } }))
            File(context.filesDir, "grid-benchmark-752-$label.json").writeText(proof.toString())
        } finally {
            collecting.set(false)
            withContext(Dispatchers.Main) { activity.window.removeOnFrameMetricsAvailableListener(listener); activity.setContent {}; activity.finish() }
            thread.quitSafely(); thread.join(2000)
        }
    }
}
