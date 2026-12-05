package com.freedesk.tv

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import android.view.KeyEvent
import androidx.activity.compose.setContent
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.test.platform.app.InstrumentationRegistry
import coil.ImageLoader
import com.freedesk.tv.youtube.*
import kotlinx.coroutines.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test

/** Actual player composition, synthetic intercepted avatars, owned local media. */
class YouTubePlayerImagesDeviceTest {
    @Test fun changingVideoKeepsSharedImageLoaderUsable() = runBlocking<Unit> {
        val inst = InstrumentationRegistry.getInstrumentation()
        val context = inst.targetContext
        val name = "owned-images-" + java.util.UUID.randomUUID()
        val settings = YouTubeSettings(context, name).apply { saveHideSeconds(0) }
        val requested = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
        val firstRequests = java.util.concurrent.atomic.AtomicInteger()
        val slowStarted = java.util.concurrent.atomic.AtomicBoolean()
        val slowCanceled = java.util.concurrent.atomic.AtomicBoolean()
        val colors = mapOf("first" to Color.GREEN, "second" to Color.MAGENTA)
        val pictures = colors.mapValues { (_, color) ->
            val bitmap = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888)
            try {
                bitmap.eraseColor(color)
                java.io.ByteArrayOutputStream().use { out ->
                    bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
                    out.toByteArray()
                }
            } finally { bitmap.recycle() }
        }
        val http = okhttp3.OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            check(request.url.host == "yt3.ggpht.com") { "Only synthetic avatar requests permitted" }
            if (request.url.encodedPath == "/slow.png") {
                slowStarted.set(true)
                val deadline = android.os.SystemClock.elapsedRealtime() + 15_000
                while (!chain.call().isCanceled() && android.os.SystemClock.elapsedRealtime() < deadline) Thread.sleep(20)
                slowCanceled.set(chain.call().isCanceled())
                throw java.io.IOException("Owned slow image completed by cancellation")
            }
            requested.add(request.url.encodedPath)
            if (request.url.encodedPath == "/first.png") firstRequests.incrementAndGet()
            val image = pictures[request.url.encodedPath.removePrefix("/").removeSuffix(".png")] ?: pictures.getValue("first")
            okhttp3.Response.Builder().request(request).protocol(okhttp3.Protocol.HTTP_1_1).code(200).message("Owned fixture")
                .body(image.toResponseBody("image/png".toMediaType())).build()
        }.build()
        val file = ownedVideoFixture(context, 2)
        val media = mutableStateOf(TvPlayback(file.toURI().toString(), videoId = "owned-first", channelId = "first", channelTitle = "图片样本0"))
        val showing = mutableStateOf(true)
        var activeImages: ImageLoader? = null
        val activity = inst.startActivitySync(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
        var avatarObservation = ""
        fun avatarDrawn(index: Int, color: Int): Boolean {
            val label = "进入图片样本${index}的频道"
            val automation = inst.uiAutomation
            if (android.os.Build.VERSION.SDK_INT >= 33) automation.clearCache()
            fun find(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
                if (node == null || node.contentDescription?.toString() == label) return node
                repeat(node.childCount) { find(node.getChild(it))?.let { found -> return found } }
                return null
            }
            val button = find(automation.rootInActiveWindow)
            if (button == null) { avatarObservation = "$label has no accessibility node"; return false }
            val bounds = Rect().also(button::getBoundsInScreen)
            val screenshot = automation.takeScreenshot()
            if (screenshot == null) { avatarObservation = "$label has no screenshot"; return false }
            try {
                val x = bounds.centerX(); val y = bounds.centerY()
                avatarObservation = "$label at $bounds in ${screenshot.width}×${screenshot.height}"
                if (x !in 0 until screenshot.width || y !in 0 until screenshot.height) return false
                val pixel = screenshot.getPixel(x, y)
                avatarObservation += ", pixel=${Integer.toHexString(pixel)}"
                return kotlin.math.abs(Color.red(pixel) - Color.red(color)) < 24 &&
                    kotlin.math.abs(Color.green(pixel) - Color.green(color)) < 24 &&
                    kotlin.math.abs(Color.blue(pixel) - Color.blue(color)) < 24
            } finally { screenshot.recycle() }
        }
        try {
            inst.setInTouchMode(false)
            withContext(Dispatchers.Main) { activity.setContent {
                androidx.tv.material3.MaterialTheme {
                    if (showing.value) {
                        val images = rememberYouTubePlaybackImages(http)
                        SideEffect { activeImages = images }
                        key(media.value) {
                            NativeYouTubePlayer(media.value, "自有图片生命周期", playbackSettings = settings,
                                mediaHttp = http, playbackImages = images, startPaused = true,
                                loadChannelAvatar = { "https://yt3.ggpht.com/$it.png" }, onOpenChannel = {}, back = {})
                        }
                    }
                }
            } }
            for ((index, id) in listOf("first", "second", "first").withIndex()) {
                if (index > 0) withContext(Dispatchers.Main) {
                    media.value = media.value.copy(videoId = "owned-$index", channelId = id, channelTitle = "图片样本$index")
                }
                val drawn = withTimeoutOrNull(10_000) {
                    while (!avatarDrawn(index, colors.getValue(id))) {
                        inst.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_RIGHT)
                        delay(150)
                    }
                    true
                }
                assertEquals("Avatar $id at step $index: $avatarObservation, requested=$requested first=${firstRequests.get()}", true, drawn)
            }
            assertTrue(requested.containsAll(listOf("/first.png", "/second.png")))
            val firstAvatarRequests = firstRequests.get()
            assertEquals("Changing video must retain the shared avatar cache", 1, firstAvatarRequests)
            val initialImages = withContext(Dispatchers.Main) { checkNotNull(activeImages) }
            val cache = checkNotNull(initialImages.memoryCache)
            val cachedBytes = cache.size
            assertEquals(4 * 1024 * 1024, cache.maxSize)
            assertTrue("Both drawn avatars should leave cached data", cachedBytes > 0)
            withContext(Dispatchers.Main) { showing.value = false }
            val cleared = withTimeoutOrNull(5_000) {
                while (cache.size != 0) delay(30)
                true
            }
            assertEquals("Leaving playback must clear its image cache on composition disposal", true, cleared)
            assertFalse("Disposing a player must not close its caller-owned HTTP executor", http.dispatcher.executorService.isShutdown)
            assertEquals(0, http.dispatcher.runningCallsCount())
            withContext(Dispatchers.Main) { showing.value = true }
            withTimeout(10_000) {
                while (firstRequests.get() < 2) {
                    inst.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_RIGHT)
                    delay(150)
                }
            }
            assertNotSame(initialImages, withContext(Dispatchers.Main) { activeImages })
            assertEquals("New composition must use a fresh image cache", 2, firstRequests.get())
            withContext(Dispatchers.Main) { media.value = media.value.copy(videoId = "owned-slow", channelId = "slow") }
            withTimeout(10_000) {
                while (!slowStarted.get()) { inst.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_RIGHT); delay(150) }
            }
            withContext(Dispatchers.Main) { showing.value = false }
            withTimeout(5_000) { while (!slowCanceled.get() || http.dispatcher.runningCallsCount() != 0) delay(20) }
            assertFalse(http.dispatcher.executorService.isShutdown)
            withContext(Dispatchers.IO) {
                http.newCall(okhttp3.Request.Builder().url("https://yt3.ggpht.com/independent.png").build()).execute().use {
                    assertTrue("Caller must still be able to make an independent request", it.isSuccessful)
                }
            }
            java.io.File(context.filesDir, "player-image-lifetime-752.json").writeText(
                org.json.JSONObject().put("status", "passed").put("videoChanges", 2)
                    .put("syntheticAvatarsFetched", 2).put("avatarsDrawnBeforeCounting", true)
                    .put("firstAvatarRequestsAcrossSwitches", firstAvatarRequests).put("cacheBudgetBytes", cache.maxSize)
                    .put("cachedBytesBeforeExit", cachedBytes).put("cachedBytesAfterExit", cache.size).put("reentryUsesFreshCache", true)
                    .put("callerHttpRetainedAfterDispose", true).put("inFlightImageCanceled", true)
                    .put("independentRequestAfterDispose", true).put("externalNetwork", false).toString(2))
        } finally {
            withContext(Dispatchers.Main) { activity.setContent {}; activity.finish() }
            settings.awaitSnapshots(); YouTubeSettings.clearProfile(context, name); context.deleteSharedPreferences(name)
            http.dispatcher.cancelAll(); http.connectionPool.evictAll(); http.dispatcher.executorService.shutdown()
        }
    }
}
