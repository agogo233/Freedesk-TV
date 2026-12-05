package com.freedesk.tv

import androidx.test.platform.app.InstrumentationRegistry
import com.freedesk.tv.youtube.*
import kotlinx.coroutines.*
import okhttp3.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import android.content.Intent
import android.view.View
import android.view.ViewGroup
import androidx.activity.compose.setContent
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import kotlin.coroutines.*
import kotlin.coroutines.intrinsics.COROUTINE_SUSPENDED

class YouTubeSabrDeviceTest {
    @Test fun signedCatalogFocusPreparesBeforeActualClick() = runBlocking<Unit> {
        assumeTrue(InstrumentationRegistry.getArguments().getString("youtubeSignedPlaybackProbe") == "true")
        val inst = InstrumentationRegistry.getInstrumentation(); val context = inst.targetContext
        val diagnosticPrefs = context.getSharedPreferences("youtube-diagnostics", 0)
        val diagnosticWasEnabled = diagnosticPrefs.getBoolean("startupMetrics", false)
        check(diagnosticPrefs.edit().putBoolean("startupMetrics", true).commit())
        File(context.filesDir, "youtube-startup-metrics.json").delete()
        val activity = inst.startActivitySync(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
        val proof = JSONObject().put("status", "running").put("signedUrlsExported", false)
        fun stage(value: String) { proof.put("stage", value); File(context.filesDir, "youtube-catalog-prepared-startup-727.json").writeText(proof.toString(2)) }
        fun nodes(): List<android.view.accessibility.AccessibilityNodeInfo> {
            val result = mutableListOf<android.view.accessibility.AccessibilityNodeInfo>()
            fun visit(node: android.view.accessibility.AccessibilityNodeInfo?) { if (node == null) return; result += node; repeat(node.childCount) { visit(node.getChild(it)) } }
            inst.uiAutomation.rootInActiveWindow?.refresh(); visit(inst.uiAutomation.rootInActiveWindow); return result
        }
        fun click(label: String, last: Boolean = false) {
            val matches = nodes().filter { it.text?.toString() == label }
            var node = if (last) matches.last() else matches.first()
            while (!node.isClickable) node = requireNotNull(node.parent)
            assertTrue(node.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK))
        }
        suspend fun waitFor(check: () -> Boolean) = withTimeout(40_000) { while (!check()) delay(100) }
        fun activePlayback(): Long? {
            var owned = false; var playing: Long? = null
            inst.uiAutomation.executeShellCommand("dumpsys media_session").use { descriptor ->
                android.os.ParcelFileDescriptor.AutoCloseInputStream(descriptor).bufferedReader().useLines { lines -> lines.forEach { line ->
                    Regex("^\\s*package=([a-zA-Z0-9._]+)").find(line)?.let { owned = it.groupValues[1] == context.packageName }
                    if (owned) Regex("state=PlaybackState \\{state=([0-9]+), position=([0-9]+)").find(line)?.let {
                        if (it.groupValues[1] == "3" && it.groupValues[2].toLong() > 0) playing = it.groupValues[2].toLong()
                    }
                } }
            }
            return playing
        }
        var entered = false
        try {
            stage("main-entry")
            waitFor { nodes().any { it.text?.toString() == "YouTube" } }; click("YouTube"); entered = true
            stage("youtube-entry")
            waitFor { nodes().any { it.text?.toString() == "返回 Freedesk" } }; click("搜索")
            stage("search-input")
            waitFor { nodes().any { it.className?.toString() == "android.widget.EditText" } }
            val field = nodes().first { it.className?.toString() == "android.widget.EditText" }
            assertTrue(field.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_SET_TEXT, android.os.Bundle().apply {
                putCharSequence(android.view.accessibility.AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, "HOW DOES A SPACESUIT WORK")
            }))
            click("搜索", true)
            stage("search-results")
            val dateProbe = InstrumentationRegistry.getArguments().getString("youtubeDateSortProbe") == "true"
            fun verifyVisibleDates() {
                val dates = nodes().mapNotNull { it.text?.toString() }.filter { Regex("^\\d{4}-\\d{2}-\\d{2} ·").containsMatchIn(it) }.map { it.take(10) }
                assertTrue("No dated video cards visible", dates.size >= 2)
                assertTrue("Visible cards are not newest first", dates.zipWithNext().all { (a, b) -> a >= b })
            }
            fun target() = nodes().firstOrNull { it.className?.toString() != "android.widget.EditText" &&
                it.text?.toString()?.let { title -> title.contains("How does a Spacesuit work", true) && title.contains("NASA", true) } == true }
            if (dateProbe) {
                waitFor { nodes().any { it.text?.toString()?.let { text -> Regex("^\\d{4}-\\d{2}-\\d{2} ·").containsMatchIn(text) } == true } }
                verifyVisibleDates()
                repeat(20) {
                    if (target() == null) {
                        val grid = nodes().filter { it.isScrollable }.maxByOrNull { node -> android.graphics.Rect().also(node::getBoundsInScreen).left }
                        grid?.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
                        delay(180)
                    }
                }
                proof.put("actualSearchDatesNewestFirst", true)
            }
            waitFor { target() != null }
            var card = requireNotNull(target()); while (!card.isClickable) card = requireNotNull(card.parent)
            assertTrue(card.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_FOCUS))
            stage("focus-preparation")
            delay(7000)
            assertNull("Preparation must not start playback", activePlayback())
            val clicked = System.nanoTime()
            assertTrue(card.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK))
            stage("clicked-playback")
            waitFor { activePlayback() != null }
            val playingMs = (System.nanoTime() - clicked) / 1_000_000
            val position = requireNotNull(activePlayback())
            delay(1500)
            waitFor { (activePlayback() ?: 0) > position + 500 }
            proof.put("status", "passed").put("focusDwellMs", 7000).put("clickToPlayingMs", playingMs)
                .put("playbackPositionAdvanced", true).put("actualCatalogEntry", true).put("firstFrameMeasuredInThisTest", false)
            waitFor { runCatching { JSONObject(File(context.filesDir, "youtube-startup-metrics.json").readText()).has("clickToDecodedFirstFrameMs") }.getOrDefault(false) }
            val metrics = JSONObject(File(context.filesDir, "youtube-startup-metrics.json").readText())
            proof.put("catalogLookupMs", metrics.getLong("lookupMs")).put("initialBufferReused", metrics.getBoolean("initialBufferReused"))
            if (metrics.has("clickToDecodedFirstFrameMs")) proof.put("clickToDecodedFirstFrameMs", metrics.getLong("clickToDecodedFirstFrameMs"))
                .put("firstFrameMeasuredInThisTest", true)
            val actualQuality = InstrumentationRegistry.getArguments().getString("youtubeActualQualityHeight")?.toIntOrNull() ?: 0
            if (actualQuality > 0) {
                suspend fun switch(height: Int, pause: Boolean = true) {
                    if (pause) inst.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_MEDIA_PAUSE)
                    else if (nodes().none { it.text?.toString() == "播放设置" }) inst.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_DPAD_CENTER)
                    waitFor { nodes().any { it.text?.toString() == "播放设置" } }; click("播放设置")
                    waitFor { nodes().any { it.text?.toString()?.startsWith("清晰度：") == true } }
                    click(nodes().first { it.text?.toString()?.startsWith("清晰度：") == true }.text.toString())
                    waitFor { nodes().any { it.text?.toString() == "${height}p" } }; click("${height}p")
                    waitFor {
                        val failure = nodes().mapNotNull { it.text?.toString() }.firstOrNull { it.startsWith("切换未成功") || it.startsWith("该画质响应超时") }
                        if (failure != null) throw IllegalStateException(failure.replace(Regex("https?://\\S+"), "[URL omitted]"))
                        nodes().any { it.text?.toString() == "已切换至 ${height}p" }
                    }
                }
                stage("actual-module-hd")
                switch(actualQuality)
                assertNull("Quality switch must preserve pause", activePlayback())
                inst.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_MEDIA_PLAY)
                waitFor { activePlayback() != null }
                val hdStart = requireNotNull(activePlayback())
                delay(5000)
                waitFor { (activePlayback() ?: 0) > hdStart + 2000 }
                proof.put("actualModuleQualityHeight", actualQuality).put("actualModuleHdProgressVerified", true)
                    .put("actualModulePausePreserved", true)
                switch(360, pause = false)
                waitFor { activePlayback() != null }
                val resumed = requireNotNull(activePlayback())
                delay(3000)
                waitFor { (activePlayback() ?: 0) > resumed + 1500 }
                proof.put("actualModuleReturnedTo360", true).put("actualModulePlayingStatePreserved", true)
            }
            if (InstrumentationRegistry.getArguments().getString("youtubeCreatorChannelProbe") == "true") {
                stage("actual-creator-avatar")
                inst.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_MEDIA_PAUSE)
                waitFor { nodes().any { it.contentDescription?.toString()?.let { text -> text.startsWith("进入") && text.endsWith("的频道") } == true } }
                var avatar = nodes().first { it.contentDescription?.toString()?.let { text -> text.startsWith("进入") && text.endsWith("的频道") } == true }
                while (!avatar.isClickable) avatar = requireNotNull(avatar.parent)
                assertTrue(avatar.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_FOCUS))
                inst.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_DPAD_CENTER)
                stage("actual-channel-videos")
                waitFor { nodes().any { it.text?.toString()?.endsWith(" · 视频") == true } }
                waitFor { nodes().any { it.text?.toString()?.contains("次观看") == true } }
                if (dateProbe) {
                    verifyVisibleDates(); proof.put("actualChannelDatesNewestFirst", true)
                    inst.uiAutomation.takeScreenshot()?.let { screenshot ->
                        File(context.filesDir, "youtube-date-order-730.png").outputStream().use { screenshot.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }; screenshot.recycle()
                    }
                }
                assertNull("Opening channel must stop the old video", activePlayback())
                inst.uiAutomation.takeScreenshot()?.let { screenshot ->
                    File(context.filesDir, "youtube-actual-channel-729.png").outputStream().use { screenshot.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }; screenshot.recycle()
                }
                proof.put("actualModuleCreatorChannelOpened", true).put("actualChannelHasVideoCards", true)
                    .put("oldVideoStoppedBeforeChannel", true)
            }
        } catch (e: Throwable) { proof.put("status", "failed").put("error", e.javaClass.simpleName); throw e }
        finally {
            check(diagnosticPrefs.edit().putBoolean("startupMetrics", diagnosticWasEnabled).commit())
            if (entered) runCatching {
                repeat(3) { inst.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK); Thread.sleep(250) }
                if (nodes().any { it.text?.toString() == "返回 Freedesk" }) click("返回 Freedesk")
            }
            inst.runOnMainSync { activity.finish() }
            File(context.filesDir, "youtube-catalog-prepared-startup-727.json").writeText(proof.toString(2))
        }
    }
    @Test fun signedVerifiedTvSabrReceivesMediaBeyond90Seconds() = runBlocking<Unit> {
        assumeTrue(InstrumentationRegistry.getArguments().getString("youtubeSignedPlaybackProbe") == "true")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val proof = JSONObject().put("status", "running").put("signedUrlsExported", false)
        try {
            YouTubeDeviceAuth(YouTubeAccountStore(context)).use { auth -> YouTubeTvProvider(context) { auth.accessToken() }.use { provider ->
                val item = provider.page("HOW DOES A SPACESUIT WORK").items.first { it.kind == "video" && it.title.contains("How does a Spacesuit work", true) }
                val media = provider.playback(item.id, auth.accessToken(), 720)
                val config = requireNotNull(media.sabr)
                assertTrue("TV proof absent", config.poToken.isNotEmpty())
                val format = config.formats.first { "sabr-${it.itag}" == media.selectedId }
                val paired = config.formats.first { it.height == 0 }
                val http = provider.mediaHttp().newBuilder().callTimeout(25, java.util.concurrent.TimeUnit.SECONDS).build()
                var bytes = 0L; val times = mutableListOf<Long>(); val selectedHeaders = mutableSetOf<Long>()
                withContext(Dispatchers.IO) { http.newCall(Request.Builder().url(config.url)
                    .header("User-Agent", YouTubeTvProvider.TV_AGENT).header("Origin", "https://www.youtube.com")
                    .post(sabrRequest(config.version, config.ustreamer, format, 90_000, paired = paired, poToken = config.poToken)
                        .toRequestBody("application/x-protobuf".toMediaType())).build()).execute().use { reply ->
                    proof.put("httpStatus", reply.code)
                    assertTrue("SABR HTTP ${reply.code}", reply.isSuccessful)
                    SabrUmp.parts(requireNotNull(reply.body).byteStream()) { type, data ->
                        if (type == 20) {
                            val header = SabrProto.read(data)
                            val identity = SabrProto.read(header.bytes(13))
                            val range = SabrProto.read(header.bytes(15))
                            if (header.number(3, identity.number(1)) == format.itag.toLong()) {
                                selectedHeaders += header.number(1)
                                if (header.number(8) == 0L) times += header.number(11, range.number(1) * 1000 / range.number(3, 1000).coerceAtLeast(1))
                            }
                        }
                        if (type == 21) { val input = data.inputStream(); if (SabrUmp.integer(input) in selectedHeaders) bytes += input.available() }
                        if (type == 58) proof.put("protectionStatus", SabrProto.read(data).number(1))
                    }
                } }
                proof.put("mediaBytes", bytes).put("segmentTimesMs", JSONArray(times)).put("proofPresent", true)
                assertTrue("No verified media beyond 90 seconds", bytes > 1000 && times.any { it >= 85_000 })
                proof.put("status", "passed")
            } }
        } catch (e: Throwable) { proof.put("status", "failed").put("error", e.javaClass.simpleName).put("reason", e.message?.replace(Regex("https?://\\S+"), "[URL omitted]")?.take(200)); throw e }
        finally { File(context.filesDir, "youtube-sabr-verified-727.json").writeText(proof.toString(2)) }
    }
    @Test fun signedPreparedClickMeasuresFirstDecodedFrame() = runBlocking<Unit> {
        assumeTrue(InstrumentationRegistry.getArguments().getString("youtubeSignedPlaybackProbe") == "true")
        val inst = InstrumentationRegistry.getInstrumentation(); val context = inst.targetContext
        val activity = inst.startActivitySync(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
        val proof = JSONObject().put("status", "running").put("signedUrlsExported", false)
        try {
            YouTubeDeviceAuth(YouTubeAccountStore(context)).use { auth -> YouTubeTvProvider(context) { auth.accessToken() }.use { provider ->
                val item = provider.page("HOW DOES A SPACESUIT WORK").items.first { it.kind == "video" && it.title.contains("How does a Spacesuit work", true) }
                var resolutions = 0
                val preparation = YouTubePlaybackPreparation(this) { key -> resolutions++; provider.playback(key.videoId, auth.accessToken(), key.height) }
                try {
                    val key = YouTubePrepareKey(item.id, 360, true, 1)
                    val cold = System.nanoTime()
                    preparation.prefetch(key)
                    val initial = preparation.get(key)
                    proof.put("coldPreparationMs", (System.nanoTime() - cold) / 1_000_000)
                    val initialBuffer = YouTubeInitialBuffer(context, provider.mediaHttp())
                    val bufferStart = System.nanoTime()
                    val buffered = withContext(Dispatchers.Main) { initialBuffer.prepare(key, initial); requireNotNull(initialBuffer.take(key, initial)) }
                    var attached = false
                    try {
                    withTimeout(30_000) { while (!withContext(Dispatchers.Main) {
                        buffered.playerError?.let { throw IllegalStateException(it.errorCodeName) }
                        assertFalse("Initial buffering must remain paused", buffered.playWhenReady)
                        buffered.playbackState == androidx.media3.common.Player.STATE_READY
                    }) delay(50) }
                    proof.put("initialBufferPreparationMs", (System.nanoTime() - bufferStart) / 1_000_000)
                    val clicked = System.nanoTime()
                    val ready = preparation.get(key)
                    val resolutionMs = (System.nanoTime() - clicked) / 1_000_000
                    assertTrue(initial === ready); assertEquals(1, resolutions)
                    assertTrue("Cached click performed network resolution", resolutionMs < 100)
                    val frame = CompletableDeferred<Long>()
                    withContext(Dispatchers.Main) { activity.setContent { androidx.tv.material3.MaterialTheme {
                        NativeYouTubePlayer(ready, item.title, onStarted = { frame.complete((System.nanoTime() - clicked) / 1_000_000) },
                            mediaHttp = provider.mediaHttp(), initialPlayer = buffered,
                            onPlaybackError = { frame.completeExceptionally(java.io.IOException("Native player rejected prepared media")) }) {}
                    } } }
                    attached = true
                    val firstFrameMs = withTimeout(30_000) { frame.await() }
                    fun find(view: View): PlayerView? {
                        if (view is PlayerView) return view
                        if (view is ViewGroup) repeat(view.childCount) { find(view.getChildAt(it))?.let { found -> return found } }
                        return null
                    }
                    withContext(Dispatchers.Main) {
                        val player = requireNotNull(find(activity.window.decorView)?.player as? ExoPlayer)
                        assertEquals(360, player.videoSize.height); assertNotNull(player.audioFormat)
                    }
                    proof.put("status", "passed").put("cachedResolveMs", resolutionMs).put("clickToDecodedFirstFrameMs", firstFrameMs)
                        .put("networkResolutions", resolutions).put("decodedHeight", 360).put("audioFormatPresent", true)
                        .put("initialBufferReused", true)
                        .put("measurementScope", "production preparation, paused initial buffer and native player components with real network; catalog UI focus timing excluded")
                    } finally { if (!attached) withContext(Dispatchers.Main) { buffered.release() } }
                } finally { preparation.close() }
            } }
        } catch (e: Throwable) { proof.put("status", "failed").put("error", e.javaClass.simpleName); throw e }
        finally { inst.runOnMainSync { activity.finish() }; File(context.filesDir, "youtube-prepared-startup-727.json").writeText(proof.toString(2)) }
    }
    @Test fun signedTvSabrHandshakeReceivesSelectedVideo() = runBlocking<Unit> {
        assumeTrue(InstrumentationRegistry.getArguments().getString("youtubeSignedPlaybackProbe") == "true")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val proof = JSONObject().put("status", "running").put("signedUrlsExported", false)
        try {
            YouTubeDeviceAuth(YouTubeAccountStore(context)).use { auth -> YouTubeTvProvider(context).use { provider ->
                val token = auth.accessToken()
                val item = provider.page("HOW DOES A SPACESUIT WORK").items.first { it.kind == "video" && it.title.contains("How does a Spacesuit work", true) }
                provider.playback(item.id, token)
                fun field(name: String) = YouTubeTvProvider::class.java.getDeclaredField(name).apply { isAccessible = true }.get(provider)
                val method = YouTubeTvProvider::class.java.getDeclaredMethod("call", String::class.java, JSONObject::class.java, String::class.java, Continuation::class.java).apply { isAccessible = true }
                val body = JSONObject().put("videoId", item.id).put("contentCheckOk", true).put("racyCheckOk", true)
                    .put("cpn", java.util.UUID.randomUUID().toString().replace("-", "").take(16))
                    .put("playbackContext", JSONObject().put("contentPlaybackContext", JSONObject().put("signatureTimestamp", field("signatureTimestamp"))
                        .put("html5Preference", "HTML5_PREF_WANTS")).put("devicePlaybackCapabilities", JSONObject().put("supportXhr", false)))
                val response = suspendCoroutine<JSONObject> { continuation ->
                    try { val value = method.invoke(provider, "player", body, token, continuation)
                        if (value !== COROUTINE_SUSPENDED) continuation.resume(value as JSONObject)
                    } catch (e: Exception) { continuation.resumeWithException(e.cause ?: e) }
                }
                val streams = response.getJSONObject("streamingData")
                val rows = streams.getJSONArray("adaptiveFormats")
                val row = (0 until rows.length()).map(rows::getJSONObject).first { it.optInt("height") == 720 && it.optString("mimeType").contains("avc1") }
                val format = SabrFormat(row.getInt("itag"), row.optString("lastModified").toLong(), row.optString("xtags"),
                    row.optString("contentLength").toLong(), row.optString("approxDurationMs").toLong(), "video/mp4", 720, row.optInt("width"), row.optInt("fps"), "avc1")
                val configString = response.getJSONObject("playerConfig").getJSONObject("mediaCommonConfig")
                    .getJSONObject("mediaUstreamerRequestConfig").getString("videoPlaybackUstreamerConfig")
                val config = android.util.Base64.decode(configString, android.util.Base64.URL_SAFE)
                val url = streams.getString("serverAbrStreamingUrl")
                require(tvMediaUrl(url) != null)
                val n = url.toHttpUrl().queryParameter("n")
                val decoded = if (n == null) url else tvDecodedMediaUrl(url, YouTubeTvNDecoder(context)
                    .decode(field("playerScript") as String, field("playerCode") as String, listOf(n)))
                val version = (field("client") as JSONObject).getString("clientVersion")
                val http = OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
                    .connectTimeout(12, java.util.concurrent.TimeUnit.SECONDS).callTimeout(25, java.util.concurrent.TimeUnit.SECONDS).build()
                try {
                    val types = sortedMapOf<Int, Int>(); val itags = sortedSetOf<Long>(); var mediaBytes = 0L
                    withContext(Dispatchers.IO) { http.newCall(Request.Builder().url(decoded.toHttpUrl().newBuilder().setQueryParameter("rn", "0").build())
                        .header("User-Agent", YouTubeTvProvider.TV_AGENT).header("Origin", "https://www.youtube.com")
                        .post(sabrRequest(version, config, format).toRequestBody("application/x-protobuf".toMediaType())).build()).execute().use { reply ->
                        proof.put("httpStatus", reply.code)
                        assertTrue("SABR HTTP ${reply.code}", reply.isSuccessful)
                        SabrUmp.parts(requireNotNull(reply.body).byteStream()) { type, data ->
                            types[type] = (types[type] ?: 0) + 1
                            if (type == 20) itags += SabrProto.read(data).number(3)
                            if (type == 21) mediaBytes += data.size
                            if (type == 58) proof.put("protectionStatus", SabrProto.read(data).number(1))
                            if (type == 44) proof.put("protocolError", true)
                            if (type == 46) proof.put("reloadRequested", true)
                        }
                    } }
                    proof.put("partCounts", JSONObject(types.mapKeys { it.key.toString() })).put("selectedItag", format.itag)
                        .put("receivedItags", org.json.JSONArray(itags.toList())).put("mediaBytes", mediaBytes)
                    assertTrue("No selected 720p media in SABR response", mediaBytes > 1000 && format.itag.toLong() in itags)
                    proof.put("status", "passed")
                } finally { http.dispatcher.cancelAll(); http.connectionPool.evictAll() }
            } }
        } catch (e: Throwable) { proof.put("status", "failed").put("error", e.javaClass.simpleName); throw e }
        finally { File(context.filesDir, "youtube-sabr-handshake-727.json").writeText(proof.toString(2)) }
    }
}
