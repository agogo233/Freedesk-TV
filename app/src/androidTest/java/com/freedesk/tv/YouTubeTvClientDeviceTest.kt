package com.freedesk.tv

import androidx.test.platform.app.InstrumentationRegistry
import android.content.Intent
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import com.freedesk.tv.youtube.*
import com.google.zxing.BinaryBitmap
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import kotlinx.coroutines.*
import org.json.JSONObject
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

class YouTubeTvClientDeviceTest {
    /** Explicit opt-in: normal app authorization stays on device; export only public bootstrap shape and stage. */
    @Test fun signedPlaybackBootstrapStageProbe() = runBlocking<Unit> {
        assumeTrue(InstrumentationRegistry.getArguments().getString("youtubeSignedPlaybackProbe") == "true")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val proof = JSONObject().put("extendedConsentConfirmedByUser", true).put("youtubeOnlineFirstFrameVerified", false)
        YouTubeDeviceAuth(YouTubeAccountStore(context)).use { auth ->
            YouTubeTvProvider(context).use { provider ->
                val token = auth.accessToken()
                val item = provider.page("NASA").items.first { it.kind == "video" && it.title.startsWith("Artemis Acceleration") }
                try {
                    val media = provider.playback(item.id, token)
                    proof.put("mediaResolved", true).put("hasSeparateAudio", media.audio.isNotBlank())
                    val url = media.video.toHttpUrl()
                    proof.put("mime", media.mime).put("manifest", url.encodedPath.contains("/manifest/"))
                        .put("nParameterPresent", url.queryParameter("n") != null || url.encodedPath.contains("/n/"))
                        .put("proofParameterPresent", url.queryParameter("pot") != null || url.encodedPath.contains("/pot/"))
                } catch (e: kotlinx.coroutines.CancellationException) { throw e }
                catch (e: Exception) { proof.put("mediaResolved", false).put("error", e.message?.take(260)) }
                val config = YouTubeTvProvider::class.java.getDeclaredField("client").apply { isAccessible = true }.get(provider) as? JSONObject
                val script = YouTubeTvProvider::class.java.getDeclaredField("playerScript").apply { isAccessible = true }.get(provider) as? String
                val stamp = YouTubeTvProvider::class.java.getDeclaredField("signatureTimestamp").apply { isAccessible = true }.get(provider)
                proof.put("clientVersion", config?.optString("clientVersion")).put("visitorPresent", config?.optString("visitorData").orEmpty().isNotBlank())
                    .put("playerScriptVariant", script?.let { java.net.URI(it).path.split('/').drop(4).joinToString("/") })
                    .put("signatureTimestamp", stamp)
            }
        }
        File(context.filesDir, "youtube-signed-stage-723.json").writeText(proof.toString(2))
    }

    @Test fun signedNativeVideoRendersAndAdvances() = runBlocking<Unit> {
        assumeTrue(InstrumentationRegistry.getArguments().getString("youtubeSignedPlaybackProbe") == "true")
        val inst = InstrumentationRegistry.getInstrumentation(); val context = inst.targetContext
        val proof = JSONObject().put("status", "running").put("youtubeOnlineFirstFrameVerified", false)
        val activity = inst.startActivitySync(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
        var player: ExoPlayer? = null
        fun find(view: View): PlayerView? {
            if (view is PlayerView) return view
            if (view is ViewGroup) repeat(view.childCount) { find(view.getChildAt(it))?.let { found -> return found } }
            return null
        }
        try {
            YouTubeDeviceAuth(YouTubeAccountStore(context)).use { auth -> YouTubeTvProvider(context).use { provider ->
                val item = provider.page("NASA").items.first { it.kind == "video" && it.title.startsWith("Artemis Acceleration") }
                val media = provider.playback(item.id, auth.accessToken())
                withContext(Dispatchers.Main) { activity.setContent { androidx.tv.material3.MaterialTheme {
                    NativeYouTubePlayer(media, item.title) {}
                } } }
                withTimeout(30_000) { while (!withContext(Dispatchers.Main) {
                    player = find(activity.window.decorView)?.player as? ExoPlayer
                    player?.playerError?.let { failure ->
                        val http = generateSequence(failure as Throwable?) { it.cause }
                            .filterIsInstance<androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException>().firstOrNull()
                        throw java.io.IOException(if (http != null) "Video stream HTTP ${http.responseCode}" else failure.errorCodeName)
                    }
                    (player?.videoDecoderCounters?.renderedOutputBufferCount ?: 0) > 0
                }) delay(100) }
                val start = withContext(Dispatchers.Main) { player!!.currentPosition }
                delay(5000)
                val advanced = withContext(Dispatchers.Main) { player!!.currentPosition - start }
                assertTrue("Real video did not advance", advanced > 1000)
                proof.put("status", "passed").put("youtubeOnlineFirstFrameVerified", true)
                    .put("width", withContext(Dispatchers.Main) { player!!.videoSize.width }).put("advancedMs", advanced)
                val target = withContext(Dispatchers.Main) { (player!!.duration / 10 * 9).coerceAtLeast(0) }
                if (target > 10_000) {
                    withContext(Dispatchers.Main) { player!!.seekTo(target) }; delay(5000)
                    proof.put("seekTargetMs", target).put("positionAfterSeekMs", withContext(Dispatchers.Main) { player!!.currentPosition })
                }
                val surface = withContext(Dispatchers.Main) { find(activity.window.decorView)?.videoSurfaceView as? android.view.SurfaceView }
                if (surface != null) {
                    val frame = android.graphics.Bitmap.createBitmap(640, 360, android.graphics.Bitmap.Config.ARGB_8888)
                    try {
                        val copied = CompletableDeferred<Int>()
                        withContext(Dispatchers.Main) { android.view.PixelCopy.request(surface, frame, { copied.complete(it) }, android.os.Handler(android.os.Looper.getMainLooper())) }
                        assertEquals(android.view.PixelCopy.SUCCESS, withTimeout(5000) { copied.await() })
                        var samples = 0; var opaque = 0
                        for (y in 0 until frame.height step 8) for (x in 0 until frame.width step 8) {
                            val pixel = frame.getPixel(x, y)
                            if (android.graphics.Color.alpha(pixel) > 0) opaque++
                            if (android.graphics.Color.red(pixel) > 20 || android.graphics.Color.green(pixel) > 20 || android.graphics.Color.blue(pixel) > 20) samples++
                        }
                        proof.put("nonBlackFrameSamples", samples).put("opaqueFrameSamples", opaque)
                        proof.put("pixelReadbackSupported", opaque > 20).put("visiblePictureVerified", opaque > 20 && samples > 20)
                        File(context.filesDir, "youtube-video-pixels-723.png").outputStream().use { frame.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
                        if (opaque > 20) assertTrue("Decoded frame remains black after seeking", samples > 20)
                    } finally { frame.recycle() }
                }
                inst.uiAutomation.takeScreenshot()?.let { bitmap ->
                    File(context.filesDir, "youtube-online-first-frame-723.png").outputStream().use { bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }; bitmap.recycle()
                }
            } }
        } catch (e: Throwable) {
            proof.put("status", "failed").put("error", e.message?.take(200)); throw e
        } finally {
            inst.runOnMainSync { activity.finish() }
            File(context.filesDir, "youtube-native-online-723.json").writeText(proof.toString(2))
        }
    }
    @Test fun nDecoderCacheHasNoHostBindingsAndReleasesV8() = runBlocking<Unit> {
        val real = InstrumentationRegistry.getInstrumentation().targetContext
        val folder = java.io.File(real.cacheDir, "youtube-owned-n-cache-723").apply { mkdirs() }
        val context = object : android.content.ContextWrapper(real) {
            override fun getApplicationContext(): android.content.Context = this
            override fun getCacheDir(): java.io.File = folder
        }
        val player = "owned-player-source"
        val digest = java.security.MessageDigest.getInstance("SHA-256").digest(player.toByteArray()).joinToString("") { "%02x".format(it) }
        val file = java.io.File(folder, "youtube-tcl-n.json")
        val script = "if(typeof fetch!=='undefined'||typeof require!=='undefined'||typeof process!=='undefined'||typeof Java!=='undefined')throw new Error('host binding');return function(){return 'owned-output';};"
        file.writeText(JSONObject().put("solverRevision", 1).put("player", "https://www.youtube.com/s/player/owned/tcl.js").put("sha256", digest).put("code", script).toString())
        val before = com.eclipsesource.v8.V8.getActiveRuntimes()
        try {
            val result = YouTubeTvNDecoder(context).decode("https://www.youtube.com/s/player/owned/tcl.js", player, listOf("owned-input"))
            assertEquals("owned-output", result["owned-input"])
            assertEquals(before, com.eclipsesource.v8.V8.getActiveRuntimes())
            val entry = JSONObject(file.readText()).put("code", "while(true){}")
            file.writeText(entry.toString())
            val interrupted = runCatching { YouTubeTvNDecoder(context).decode("https://www.youtube.com/s/player/owned/tcl.js", player, listOf("owned-input")) }.exceptionOrNull()
            assertTrue("Bounded execution must reject an infinite fixture", interrupted is java.io.IOException)
            assertEquals(before, com.eclipsesource.v8.V8.getActiveRuntimes())
            val cancelled = launch(Dispatchers.Default) {
                YouTubeTvNDecoder(context).decode("https://www.youtube.com/s/player/owned/tcl.js", player, listOf("owned-input"))
            }
            withTimeout(5000) { while (com.eclipsesource.v8.V8.getActiveRuntimes() == before) delay(20) }
            cancelled.cancelAndJoin()
            assertEquals("Cancelled preparation must release its runtime", before, com.eclipsesource.v8.V8.getActiveRuntimes())
        } finally { file.delete(); folder.delete() }
    }
    @Test fun actualAnonymousSearchDisplaysFullCardTargetsInInternalClient() = runBlocking<Unit> {
        assumeTrue(InstrumentationRegistry.getArguments().getString("youtubeTvOnline") == "true")
        val inst = InstrumentationRegistry.getInstrumentation(); val context = inst.targetContext
        val activity = inst.startActivitySync(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
        fun nodes(): List<AccessibilityNodeInfo> {
            if (android.os.Build.VERSION.SDK_INT >= 34) inst.uiAutomation.clearCache() else inst.uiAutomation.rootInActiveWindow?.refresh()
            val result = mutableListOf<AccessibilityNodeInfo>()
            fun visit(node: AccessibilityNodeInfo?) { if (node == null) return; result += node; repeat(node.childCount) { visit(node.getChild(it)) } }
            visit(inst.uiAutomation.rootInActiveWindow); return result
        }
        suspend fun waitFor(label: String) = withTimeout(12_000) { while (nodes().none { it.text?.toString() == label }) delay(80) }
        fun click(label: String, last: Boolean = false) {
            val matches = nodes().filter { it.text?.toString() == label }
            var node = if (last) matches.last() else matches.first()
            while (!node.isClickable) node = requireNotNull(node.parent)
            assertTrue(node.performAction(AccessibilityNodeInfo.ACTION_CLICK))
        }
        var entered = false
        try {
            waitFor("YouTube"); click("YouTube"); entered = true; waitFor("返回 Freedesk")
            click("搜索")
            withTimeout(5000) { while (nodes().none { it.className?.toString() == "android.widget.EditText" }) delay(50) }
            val field = nodes().first { it.className?.toString() == "android.widget.EditText" }
            assertTrue(field.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, android.os.Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, "NASA")
            }))
            click("搜索", last = true)
            val viewport = android.graphics.Rect().also { inst.uiAutomation.rootInActiveWindow.getBoundsInScreen(it) }
            fun cards() = nodes().filter { node ->
                val rect = android.graphics.Rect().also { node.getBoundsInScreen(it) }
                node.isClickable && rect.left > viewport.width() / 5 && rect.top > viewport.height() / 8 && rect.height() > 80 && node.className?.toString() != "android.widget.EditText"
            }
            withTimeout(25_000) { while (cards().size < 3) delay(100) }
            val bounds = cards().map { node -> android.graphics.Rect().also { node.getBoundsInScreen(it) } }
            val top = bounds.minOf { it.top }
            assertEquals("Four full-card targets must share the first grid row", 4, bounds.count { it.top == top })
            inst.uiAutomation.takeScreenshot()?.let { bitmap ->
                File(context.filesDir, "youtube-public-search-722.png").outputStream().use { bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }; bitmap.recycle()
            }
            File(context.filesDir, "youtube-public-search-ui-722.json").writeText(JSONObject().put("status", "passed").put("columns", 4)
                .put("visibleFullCardTargets", cards().size).put("catalogAnonymous", true).put("metadataMayUseConfiguredOAuth", true)
                .put("apiKeyUsed", false).put("onlineFirstFrameVerified", false).toString(2))
            click("返回 Freedesk"); entered = false
        } finally {
            if (entered) runCatching { click("返回 Freedesk") }
            inst.runOnMainSync { activity.finish() }
        }
    }
    @Test fun extendedPlaybackScopeRequiresExplicitChoiceAndKeepsExistingAccountWhilePending() = runBlocking<Unit> {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "youtube-owned-scope-722"
        val store = YouTubeAccountStore(context, name)
        store.configure("owned-client-123456.apps.googleusercontent.com", "owned-fake-secret")
        store.save("tokens", JSONObject().put("access_token", "owned-existing-token"))
        val scopes = mutableListOf<String>()
        val auth = YouTubeDeviceAuth(store) { endpoint, values ->
            assertEquals("device/code", endpoint); scopes += values.getValue("scope")
            JSONObject().put("device_code", "owned-device").put("user_code", "OWNED").put("verification_url", "https://www.google.com/device").put("expires_in", 600)
        }
        try {
            auth.begin(); auth.begin(playbackAccess = true)
            assertEquals("https://www.googleapis.com/auth/youtube.readonly", scopes[0])
            assertEquals(setOf("https://www.googleapis.com/auth/youtube", "https://www.googleapis.com/auth/youtube.readonly"), scopes[1].split(" ").toSet())
            assertEquals("owned-existing-token", store.read("tokens")!!.getString("access_token"))
        } finally { auth.close(); context.getSharedPreferences(name, 0).edit().clear().commit() }
    }

    @Test fun localHistoryPreservesMetadataAcrossReloadAndIgnoresMalformedEntries() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "youtube-owned-history-722"
        val history = YouTubeSettings(context, name)
        try {
            history.enqueueHistory(YouTubeItem("M7lc1UVf-VE", "Owned", description = "Owned description", published = "2026-10-27", views = "123 次观看", metadataText = "Owned metadata")).get()
            val item = YouTubeSettings(context, name).history().single()
            assertEquals("Owned description", item.description); assertEquals("2026-10-27", item.published); assertEquals("123 次观看", item.views)
            assertEquals("Owned metadata", item.metadataText)
            val prefs = context.getSharedPreferences(name, 0)
            prefs.edit().putString("history", org.json.JSONArray().put("bad row").put(org.json.JSONArray(prefs.getString("history", "[]")).getJSONObject(0)).toString()).commit()
            assertEquals(1, history.history().size)
            history.clearHistory(); assertTrue(YouTubeSettings(context, name).history().isEmpty())
        } finally { context.getSharedPreferences(name, 0).edit().clear().commit() }
    }
    @Test fun modernLockupVideoChannelAndHomeNoticeAreParsedWithoutMixingItemKinds() {
        fun lockup(id: String, type: String, title: String) = JSONObject().put("lockupViewModel", JSONObject()
            .put("contentId", id).put("contentType", type)
            .put("contentImage", JSONObject("""{"thumbnailViewModel":{"image":{"sources":[{"url":"//i.ytimg.com/owned.jpg"}]}}}"""))
            .put("metadata", JSONObject().put("lockupMetadataViewModel", JSONObject().put("title", JSONObject().put("content", title))
                .put("metadata", JSONObject("""{"contentMetadataViewModel":{"metadataRows":[{"metadataParts":[{"text":{"content":"自有作者"}}]}]}}""")))))
        val id = "UC" + "a".repeat(22)
        val input = JSONObject().put("contents", org.json.JSONArray()
            .put(lockup(id, "LOCKUP_CONTENT_TYPE_CHANNEL", "自有频道"))
            .put(lockup("M7lc1UVf-VE", "LOCKUP_CONTENT_TYPE_VIDEO", "自有视频"))
            .put(lockup("M7lc1UVf-VE", "LOCKUP_CONTENT_TYPE_VIDEO", "自有视频"))
            .put(lockup("abcdefghijk", "LOCKUP_CONTENT_TYPE_PLAYLIST", "不能当视频")))
        val page = parseTvCatalog(input)
        assertEquals(2, page.items.size)
        assertEquals("channel", page.items[0].kind); assertEquals(id, page.items[0].channelId)
        assertEquals("video", page.items[1].kind); assertEquals("自有作者", page.items[1].channel)
        assertEquals("https://i.ytimg.com/owned.jpg", page.items[1].thumbnail)
        val nudge = parseTvCatalog(JSONObject("""{"feedNudgeRenderer":{"title":{"runs":[{"text":"登录或搜索"}]},"subtitle":{"runs":[{"text":"请使用搜索查找公开视频"}]}}}"""))
        assertTrue(nudge.items.isEmpty()); assertTrue(nudge.notice.contains("请使用搜索"))
        assertTrue(runCatching { parseTvCatalog(JSONObject("""{"error":{"code":400}}""")) }.exceptionOrNull()?.message.orEmpty().contains("400"))
    }
    @Test fun mainNavigationOpensInternalClientAndReturnsWithoutExternalApplication() = runBlocking<Unit> {
        val inst = InstrumentationRegistry.getInstrumentation(); val context = inst.targetContext
        val activity = inst.startActivitySync(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
        fun find(label: String): AccessibilityNodeInfo? {
            if (android.os.Build.VERSION.SDK_INT >= 34) inst.uiAutomation.clearCache()
            else inst.uiAutomation.rootInActiveWindow?.refresh()
            fun walk(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
                if (node == null) return null
                if (node.text?.toString() == label) return node
                repeat(node.childCount) { walk(node.getChild(it))?.let { found -> return found } }
                return null
            }
            return walk(inst.uiAutomation.rootInActiveWindow)
        }
        suspend fun waitFor(label: String) {
            val visible = withTimeoutOrNull(12_000) {
                while (find(label) == null) delay(80)
                true
            }
            assertTrue("Missing YouTube entry control: $label", visible == true)
        }
        fun click(label: String) {
            var node = requireNotNull(find(label))
            while (!node.isClickable) node = requireNotNull(node.parent)
            assertTrue(node.performAction(AccessibilityNodeInfo.ACTION_CLICK))
        }
        try {
            waitFor("YouTube"); click("YouTube"); waitFor("返回 Freedesk")
            assertEquals(context.packageName, inst.uiAutomation.rootInActiveWindow.packageName.toString())
            inst.uiAutomation.takeScreenshot()?.let { bitmap ->
                File(context.filesDir, "youtube-client-box-719.png").outputStream().use { bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }; bitmap.recycle()
            }
            repeat(4) { inst.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_DPAD_DOWN); delay(140) }
            waitFor("账号"); click("账号"); waitFor("游客 · 扫码登录 YouTube"); waitFor("生成登录二维码")
            val screen = android.graphics.Rect().also { inst.uiAutomation.rootInActiveWindow.getBoundsInScreen(it) }
            var returnNode = requireNotNull(find("返回 Freedesk"))
            while (!returnNode.isClickable) returnNode = requireNotNull(returnNode.parent)
            val returnBounds = android.graphics.Rect().also { returnNode.getBoundsInScreen(it) }
            assertTrue("Return action must be entirely inside the TV viewport", screen.contains(returnBounds))
            click("返回 Freedesk")
            withTimeout(10_000) { while (!activity.hasWindowFocus()) delay(80) }
            waitFor("Freedesk-TV")
            File(context.filesDir, "youtube-client-entry-719.json").writeText(JSONObject().put("status", "passed").put("sameApkInternalActivity", true)
                .put("accountPageReachable", true).put("returnedToHost", true).toString(2))
        } finally { inst.runOnMainSync { activity.finish() } }
    }

    private fun runtimeGcCounters(): Map<String, Long> = listOf(
        "art.gc.gc-count", "art.gc.gc-time", "art.gc.blocking-gc-count", "art.gc.blocking-gc-time",
        "art.gc.bytes-allocated", "art.gc.bytes-freed"
    ).mapNotNull { key -> android.os.Debug.getRuntimeStat(key)?.toLongOrNull()?.let { key to it } }.toMap()

    @Test fun recordRuntimeGcCounterAvailability() {
        val counters = runtimeGcCounters()
        File(InstrumentationRegistry.getInstrumentation().targetContext.filesDir, "owned-gc-counter-support-752.json")
            .writeText(JSONObject().put("gcCountAvailable", counters.containsKey("art.gc.gc-count"))
                .put("counters", JSONObject(counters)).toString(2))
    }

    @Test fun nativeModulePlayerRendersOwnedVideoAndReleasesOnExit() = runBlocking<Unit> {
        val inst = InstrumentationRegistry.getInstrumentation(); val context = inst.targetContext
        val cycleCount = InstrumentationRegistry.getArguments().getString("ownedPlayerCycles")?.toInt() ?: 10
        require(cycleCount in 1..50)
        val postActivityMemory = InstrumentationRegistry.getArguments().getString("ownedPlayerPostActivityMemory") == "true"
        val observeMemory = InstrumentationRegistry.getArguments().getString("ownedPlayerMemory") == "true"
        val diagnoseCollection = InstrumentationRegistry.getArguments().getString("ownedPlayerGcDiagnostic") == "true"
        val stableContainer = InstrumentationRegistry.getArguments().getString("ownedPlayerStableContainer") == "true"
        val exitObservationSeconds = InstrumentationRegistry.getArguments().getString("ownedPlayerExitObservationSeconds")?.toInt() ?: 90
        require(exitObservationSeconds in 90..600)
        val selectedCycle = androidx.compose.runtime.mutableIntStateOf(-1)
        val weakPlayers = mutableListOf<java.lang.ref.WeakReference<ExoPlayer>>()
        val weakViews = mutableListOf<java.lang.ref.WeakReference<PlayerView>>()
        val storage = "owned-player-cycles-" + java.util.UUID.randomUUID()
        val settings = YouTubeSettings(context, storage)
        val playbackScope = com.freedesk.tv.youtube.YouTubePlaybackScope()
        var playbackThread: Thread? = null
        val bytes = withContext(Dispatchers.Default) { ownedVideoFixture(context).readBytes() }
        var activity: MainActivity? = inst.startActivitySync(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
        val activityReference = java.lang.ref.WeakReference(activity)
        var player: ExoPlayer? = null
        var started = 0
        val cycles = org.json.JSONArray()
        val proofFile = File(context.filesDir, "youtube-native-player-719.json")
        val proof = JSONObject().put("status", "running").put("ownedLoopbackVideoOnly", true)
            .put("youtubeOnlineFirstFrameVerified", false).put("cycles", cycles)
        val memory = org.json.JSONArray()
        proof.put("memorySamples", memory).put("requestedCycles", cycleCount)
        proof.put("stableContainer", stableContainer)
        proof.put("modulePlaybackScope", true)
        proof.put("exitObservationSeconds", exitObservationSeconds)
        fun sample(label: String) {
            val info = android.os.Debug.MemoryInfo()
            android.os.Debug.getMemoryInfo(info)
            val runtime = Runtime.getRuntime()
            // Aggregate only: never persist descriptor targets, which may contain user paths.
            val descriptors = File("/proc/self/fd").listFiles()
            val descriptorKinds = sortedMapOf<String, Int>()
            descriptors?.forEach { descriptor ->
                val target = runCatching { android.system.Os.readlink(descriptor.path) }.getOrNull()
                val kind = when {
                    target == null -> "unreadableOrClosed"
                    target.startsWith("socket:") -> "socket"
                    target.startsWith("pipe:") -> "pipe"
                    target.contains("eventpoll") -> "eventpoll"
                    target.contains("eventfd") -> "eventfd"
                    target.contains("dmabuf", ignoreCase = true) -> "dmaBuffer"
                    target.contains("sync_file") -> "syncFence"
                    target.contains("ashmem") -> "ashmem"
                    target.startsWith("anon_inode:") -> "otherAnonymous"
                    target.startsWith("/dev/") -> "otherDevice"
                    else -> "fileOrOther"
                }
                descriptorKinds[kind] = (descriptorKinds[kind] ?: 0) + 1
            }
            memory.put(JSONObject().put("phase", label).put("pssKb", info.totalPss)
                .put("elapsedRealtimeMs", android.os.SystemClock.elapsedRealtime())
                .put("gcCounters", JSONObject(runtimeGcCounters()))
                .put("javaBytes", runtime.totalMemory() - runtime.freeMemory())
                .put("nativeBytes", android.os.Debug.getNativeHeapAllocatedSize())
                .put("activityReachable", activityReference.get() != null)
                .put("reachablePlayers", weakPlayers.count { it.get() != null })
                .put("reachableViews", weakViews.count { it.get() != null })
                .put("remainingPlayerCycles", org.json.JSONArray(weakPlayers.mapIndexedNotNull { index, ref -> if (ref.get() != null) index + 1 else null }))
                .put("remainingViewCycles", org.json.JSONArray(weakViews.mapIndexedNotNull { index, ref -> if (ref.get() != null) index + 1 else null }))
                .put("threads", File("/proc/self/task").list()?.size ?: -1)
                .put("fds", descriptors?.size ?: -1)
                .put("fdKinds", JSONObject(descriptorKinds)))
            proofFile.writeText(proof.toString(2))
            inst.sendStatus(2, android.os.Bundle().apply { putString("ownedPlayerMemoryPhase", label) })
        }
        proofFile.writeText(proof.toString(2))
        fun find(view: View): PlayerView? {
            if (view is PlayerView) return view
            if (view is ViewGroup) repeat(view.childCount) { find(view.getChildAt(it))?.let { found -> return found } }
            return null
        }
        try {
            OwnedMediaHttpServer { OwnedMediaHttpServer.Reply(bytes, headers = mapOf("Content-Type" to "video/mp4")) }.use { server ->
                if (stableContainer) withContext(Dispatchers.Main) { activity!!.setContent {
                    androidx.tv.material3.MaterialTheme {
                        val cycle = selectedCycle.intValue
                        if (cycle >= 0) androidx.compose.runtime.key(cycle) {
                            NativeYouTubePlayer(TvPlayback("${server.url}/owned.mp4?cycle=$cycle"), "自有视频原生播放器验证", onStarted = { started++ }, playbackSettings = settings, playbackScope = playbackScope) {}
                        } else androidx.tv.material3.Text("播放器已退出")
                    }
                } }
                if (observeMemory) sample("before")
                repeat(cycleCount) { cycle ->
                    val previous = player?.let { java.lang.ref.WeakReference(it) }
                    withContext(Dispatchers.Main) { if (stableContainer) selectedCycle.intValue = cycle else activity!!.setContent { androidx.tv.material3.MaterialTheme {
                        NativeYouTubePlayer(TvPlayback("${server.url}/owned.mp4?cycle=$cycle"), "自有视频原生播放器验证", onStarted = { started++ }, playbackSettings = settings, playbackScope = playbackScope) {}
                    } } }
                    withTimeout(20_000) {
                        while (!withContext(Dispatchers.Main) {
                            player = find(activity!!.window.decorView)?.player as? ExoPlayer
                            player?.playerError?.let { throw AssertionError(it.errorCodeName) }
                            (player?.videoDecoderCounters?.renderedOutputBufferCount ?: 0) > 0 &&
                                (player?.videoSize?.width ?: 0) > 0 && started == cycle + 1
                        }) delay(80)
                    }
                    val width = withContext(Dispatchers.Main) { player!!.videoSize.width }
                    val currentThread = withContext(Dispatchers.Main) { player!!.playbackLooper.thread }
                    if (playbackThread == null) playbackThread = currentThread else assertSame(playbackThread, currentThread)
                    withContext(Dispatchers.Main) {
                        weakPlayers += java.lang.ref.WeakReference(player!!)
                        weakViews += java.lang.ref.WeakReference(requireNotNull(find(activity!!.window.decorView)))
                    }
                    assertTrue("Rendered video size must be available", width > 0)
                    assertNotSame("Each entry must own a fresh player", previous?.get(), player)
                    assertEquals("History callback must run exactly once per entry", cycle + 1, withContext(Dispatchers.Main) { started })
                    val releaseAt = android.os.SystemClock.elapsedRealtime()
                    withContext(Dispatchers.Main) { if (stableContainer) selectedCycle.intValue = -1 else activity!!.setContent { androidx.tv.material3.Text("播放器已退出") } }
                    inst.waitForIdleSync()
                    withTimeout(3000) { while (!withContext(Dispatchers.Main) { player!!.isReleased }) delay(30) }
                    assertNull(withContext(Dispatchers.Main) { find(activity!!.window.decorView) })
                    cycles.put(JSONObject().put("cycle", cycle + 1).put("renderedWidth", width)
                        .put("releasedOnDispose", true).put("releaseMs", android.os.SystemClock.elapsedRealtime() - releaseAt))
                    proofFile.writeText(proof.toString(2))
                    if (observeMemory && (cycle + 1) % 10 == 0) { delay(3000); sample("after-${cycle + 1}") }
                }
                player = null // The test must not retain the last released player during observation.
                if (observeMemory) {
                    sample("exit-0s"); delay(30_000); sample("exit-30s"); delay(60_000); sample("exit-90s")
                    var observedSeconds = 90
                    while (observedSeconds < exitObservationSeconds) {
                        val interval = minOf(30, exitObservationSeconds - observedSeconds)
                        delay(interval * 1000L)
                        observedSeconds += interval
                        sample("exit-${observedSeconds}s")
                    }
                }
                if (diagnoseCollection) {
                    // Diagnostic only, strictly after the natural observation. Never a production fix.
                    player = null
                    repeat(3) { Runtime.getRuntime().gc(); System.runFinalization(); delay(1000) }
                    sample("diagnostic-after-gc")
                    withContext(Dispatchers.Main) { activity!!.setContent {}; activity!!.finish() }
                    withTimeout(5000) { while (!activity!!.isDestroyed) delay(50) }
                    repeat(3) { Runtime.getRuntime().gc(); System.runFinalization(); delay(1000) }
                    sample("diagnostic-after-activity-destroyed")
                    proof.put("forcedCollectionDiagnosticOnly", true)
                }
                proof.put("status", "passed").put("renderedWidth", cycles.getJSONObject(0).getInt("renderedWidth"))
                    .put("completedCycles", cycles.length()).put("releasedOnDispose", true)
            }
            if (observeMemory) { delay(3000); sample("after-fixture-server-close") }
            withContext(Dispatchers.Main) { playbackScope.close() }
            withTimeout(5000) { while (playbackThread?.isAlive == true) delay(20) }
            proof.put("modulePlaybackThreadStopped", true)
            if (observeMemory) { delay(3000); sample("after-module-scope-close") }
            if (postActivityMemory) {
                withContext(Dispatchers.Main) { activity!!.setContent {}; activity!!.finish() }
                withTimeout(5000) { while (!withContext(Dispatchers.Main) { activity!!.isDestroyed }) delay(20) }
                activity = null // Do not retain the destroyed host while observing weak references.
                proof.put("activityDestroyedBeforeObservation", true)
                sample("activity-exit-0s"); delay(30_000); sample("activity-exit-30s")
                delay(60_000); sample("activity-exit-90s")
            }
        } catch (failure: Throwable) {
            proof.put("status", "failed").put("failureType", failure.javaClass.simpleName); throw failure
        } finally {
            proofFile.writeText(proof.toString(2))
            inst.runOnMainSync { activity?.setContent {}; activity?.finish() }
            withContext(Dispatchers.Main) { playbackScope.close() }
            settings.awaitSnapshots()
            YouTubeSettings.clearProfile(context, storage)
            context.deleteSharedPreferences(storage)
        }
    }

    @Test fun recordActualYouTubeAndGoogleConnectivity() = runBlocking<Unit> {
        assumeTrue(InstrumentationRegistry.getArguments().getString("youtubeTvOnline") == "true")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        YouTubeTvProvider().use { provider ->
            File(context.filesDir, "youtube-client-network-719.json").writeText(JSONObject().put("diagnosticCompleted", true)
                .put("result", provider.connections()).put("playbackVerified", false).toString(2))
        }
    }
    @Test fun tvCatalogAndPlaybackParseOwnedRenderersAndRejectOtherHosts() {
        val page = parseTvCatalog(JSONObject("""{"contents":[
            {"tileRenderer":{"onSelectCommand":{"watchEndpoint":{"videoId":"M7lc1UVf-VE"}},"metadata":{"tileMetadataRenderer":{"title":{"simpleText":"自有电视条目"}}}}},
            {"videoRenderer":{"videoId":"M7lc1UVf-VE","title":{"runs":[{"text":"同一视频"}]}}},
            {"continuationCommand":{"token":"owned-next"}}]}"""))
        assertEquals(1, page.items.size); assertEquals("owned-next", page.next)
        assertNull(tvMediaUrl("https://googlevideo.com.evil.example/video"))
        assertNull(tvMediaUrl("http://r1.googlevideo.com/video"))
        assertNull(tvMediaUrl("https://user:password@r1.googlevideo.com/video"))
        val stream = parseTvPlayback(JSONObject("""{"playabilityStatus":{"status":"OK"},"streamingData":{"formats":[{"height":360,"audioQuality":"AUDIO_QUALITY_MEDIUM","url":"https://r1.googlevideo.com/owned"}]}}"""))
        assertEquals("https://r1.googlevideo.com/owned", stream.video)
        assertTrue(runCatching { parseTvPlayback(JSONObject("""{"playabilityStatus":{"status":"LOGIN_REQUIRED","reason":"需要登录"}}""")) }.exceptionOrNull()?.message.orEmpty().contains("需要登录"))
        assertTrue(runCatching { parseTvPlayback(JSONObject("""{"playabilityStatus":{"status":"OK"},"streamingData":{"formats":[{"signatureCipher":"owned"}]}}""")) }.isFailure)
    }

    @Test fun qrContainsOnlyGoogleVerificationAddressAndForeignAddressIsRejected() {
        val code = parseYouTubeDeviceCode(JSONObject().put("device_code", "owned-device").put("user_code", "OWNED-CODE")
            .put("verification_url", "https://www.google.com/device").put("expires_in", 900).put("interval", 5))
        val bitmap = deviceLoginQr(code.url)
        try {
            val pixels = IntArray(bitmap.width * bitmap.height)
            bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
            val decoded = QRCodeReader().decode(BinaryBitmap(HybridBinarizer(RGBLuminanceSource(bitmap.width, bitmap.height, pixels))))
            assertEquals(code.url, decoded.text); assertFalse(decoded.text.contains(code.device))
        } finally { bitmap.recycle() }
        assertTrue(runCatching { parseYouTubeDeviceCode(JSONObject().put("device_code", "owned").put("user_code", "OWNED")
            .put("verification_url", "https://www.google.com.evil.example/device").put("expires_in", 600)) }.isFailure)
    }

    @Test fun devicePollingEncryptsTokensRefreshesAndCancellationCannotSaveLateLogin() = runBlocking<Unit> {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "youtube-owned-auth-test"
        val store = YouTubeAccountStore(context, name)
        store.configure("owned-client-123456.apps.googleusercontent.com", "owned-fake-secret")
        var polls = 0
        val auth = YouTubeDeviceAuth(store) { endpoint, params ->
            assertEquals("token", endpoint)
            assertNotEquals(android.os.Looper.getMainLooper(), android.os.Looper.myLooper())
            if (params["grant_type"] == "refresh_token") JSONObject().put("token_type", "Bearer").put("access_token", "owned-refreshed").put("expires_in", 3600)
            else if (++polls == 1) JSONObject().put("error", "authorization_pending")
            else JSONObject().put("token_type", "Bearer").put("access_token", "owned-access").put("refresh_token", "owned-refresh").put("expires_in", 1)
        }
        fun code() = YouTubeDeviceCode("owned-device", "OWNED", "https://www.google.com/device", 10, 1,
            issuedAtMs = android.os.SystemClock.elapsedRealtime(), accountRevision = store.revision())
        try {
            withContext(Dispatchers.Main) { auth.await(code()) }
            assertEquals(2, polls)
            assertEquals("owned-refreshed", withContext(Dispatchers.Main) { auth.accessToken() })
            assertEquals("owned-refresh", store.read("tokens")!!.getString("refresh_token"))
            val raw = context.getSharedPreferences(name, 0).all.toString()
            assertFalse(raw.contains("owned-fake-secret")); assertFalse(raw.contains("owned-refreshed"))
            store.clearAccount()
            val requestStarted = CompletableDeferred<Unit>(); val releaseResponse = CompletableDeferred<Unit>()
            val lateAuth = YouTubeDeviceAuth(store) { _, _ -> withContext(NonCancellable) {
                requestStarted.complete(Unit); releaseResponse.await()
                JSONObject().put("token_type", "Bearer").put("access_token", "owned-late-token").put("expires_in", 3600)
            } }
            try {
                val cancelled = launch(Dispatchers.Main) { lateAuth.await(code()) }
                withTimeout(5000) { requestStarted.await() }; cancelled.cancel(); releaseResponse.complete(Unit); cancelled.join()
                assertNull(store.read("tokens"))
            } finally { releaseResponse.complete(Unit); lateAuth.close() }
        } finally { auth.close(); context.getSharedPreferences(name, 0).edit().clear().commit() }
    }

    @Test fun actualBoxPublicCatalogSearchAndPlaybackProbe() = runBlocking<Unit> {
        assumeTrue(InstrumentationRegistry.getArguments().getString("youtubeTvOnline") == "true")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val proof = JSONObject().put("status", "running").put("stage", "public-home").put("apiKeyUsed", false)
        val file = File(context.filesDir, "youtube-tv-online-719.json")
        fun save() = file.writeText(proof.toString(2))
        save()
        YouTubeTvProvider().use { provider ->
            try {
                val home = provider.page(); proof.put("homeCount", home.items.size).put("stage", "search"); save()
                val search = provider.page("NASA"); proof.put("searchCount", search.items.size).put("stage", "playback-resolution"); save()
                val video = search.items.firstOrNull { it.kind == "video" }
                assertNotNull("YouTube search returned no video", video)
                val media = provider.playback(requireNotNull(video).id)
                proof.put("mediaResolved", media.video.isNotBlank()).put("status", "passed").put("nativeFirstFrameVerified", false); save()
            } catch (e: Throwable) { proof.put("status", "failed").put("error", e.message?.take(260)); save(); throw e }
        }
    }
}
