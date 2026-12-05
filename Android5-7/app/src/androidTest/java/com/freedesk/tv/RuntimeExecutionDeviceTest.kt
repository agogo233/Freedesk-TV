package com.freedesk.tv

import android.content.ComponentName
import android.os.Process
import android.content.Intent
import android.view.KeyEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.lifecycle.ViewModelProvider
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.TimeUnit

class RuntimeExecutionDeviceTest {
    @Test fun blankDynamicSearchIsExplicitFailureWhileValidEmptyListRemainsReadable() = runBlocking<Unit> {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val app = context.applicationContext as FreedeskApplication
        val raw = Source("owned-search-shape", "自有搜索返回验证", "csp_FreedeskFixture", 3,
            spider = "https://example.org/owned-search.jar",
            siteConfig = JSONObject().put("ext", JSONObject().put("stream", "https://example.org/owned.wav")).toString())
        val artifacts = RuntimeArtifacts(context)
        val bytes = instrumentation.context.assets.open("owned-optional-init-runtime.jar").use { it.readBytes() }
        val inspection = artifacts.stage(raw, bytes)
        val source = raw.copy(runtimeSha256 = inspection.sha256, runtimeConfigDigest = raw.configDigest,
            runtimeApprovedAt = System.currentTimeMillis())
        app.library.saveSources(listOf(source))
        try {
            val repository = CatalogRepository(context)
            val blank = runCatching { repository.page(source, query = "owned-blank-search") }.exceptionOrNull()
            assertTrue(blank is IllegalArgumentException)
            assertTrue(blank!!.message.orEmpty().contains("来源未返回搜索数据"))
            assertTrue(repository.page(source, query = "owned-empty-list-search").media.isEmpty())
            assertTrue(runCatching { repository.page(source, query = "owned-malformed-search") }.isFailure)
            assertEquals("搜索:正常:1", repository.page(source, query = "正常").media.single().title)
            File(context.filesDir, "runtime-search-shape.json").writeText(JSONObject().put("status", "passed")
                .put("blankIsExplicitFailure", true).put("validEmptyListAccepted", true)
                .put("malformedNotNormalized", true).put("nonEmptySearchStillWorks", true)
                .put("externalPackagesExecuted", 0).toString(2))
        } finally {
            app.sourceRuntime.reset()
            app.library.writableDatabase.delete("sources", "id=?", arrayOf(source.id))
            artifacts.file(source.runtimeSha256).delete()
        }
    }

    @Test fun initClassWithoutOptionalContextHookDoesNotRejectPlainSource() = runBlocking<Unit> {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val app = context.applicationContext as FreedeskApplication
        val raw = Source("owned-optional-init", "自有可选初始化验证", "csp_FreedeskFixture", 3,
            spider = "https://example.org/owned-optional-init.jar",
            siteConfig = JSONObject().put("ext", JSONObject().put("stream", "https://example.org/owned.wav")).toString())
        val artifacts = RuntimeArtifacts(context)
        val bytes = instrumentation.context.assets.open("owned-optional-init-runtime.jar").use { it.readBytes() }
        val inspection = artifacts.stage(raw, bytes)
        val source = raw.copy(runtimeSha256 = inspection.sha256, runtimeConfigDigest = raw.configDigest,
            runtimeApprovedAt = System.currentTimeMillis())
        app.library.saveSources(listOf(source))
        try {
            val page = CatalogRepository(context).page(source)
            assertEquals("自有分类", page.categories.single().name)
            assertEquals("首页补充", page.media.single().title)
            assertNotEquals(Process.myPid(), page.media.single().remark.toInt())
            File(context.filesDir, "runtime-optional-init.json").writeText(JSONObject()
                .put("status", "passed").put("initClassPresent", true).put("contextHookAbsent", true)
                .put("wrongOverloadNotCalled", true).put("externalPackagesExecuted", 0)
                .put("generatedAtMs", System.currentTimeMillis()).toString(2))
        } finally {
            app.sourceRuntime.reset()
            app.library.writableDatabase.delete("sources", "id=?", arrayOf(source.id))
            artifacts.file(source.runtimeSha256).delete()
        }
    }

    @Test fun extraCodeAndProcessReferencesCannotEnterPlainExecutionProfile() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val bytes = instrumentation.context.assets.open("unreviewed-runtime.jar").use { it.readBytes() }
        val source = Source("negative-loader", "不执行样本", "csp_FreedeskLoaderFixture", 3, spider = "https://example.org/negative.jar")
        val inspection = RuntimePackage.inspect(bytes, RuntimeReference.from(source))
        assertTrue(inspection.codeLoading); assertTrue(inspection.processExecution); assertFalse(inspection.plainExecutable)
        assertTrue(runCatching { RuntimeArtifacts(instrumentation.targetContext).stage(source, bytes) }.isFailure)
    }
    @Test fun ownedDexRunsInSourceProcessPlaysAndRecoversAfterCancellation() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val app = context.applicationContext as FreedeskApplication
        val repository = CatalogRepository(context)
        val server = ServerSocket(0, 10, InetAddress.getByName("127.0.0.1"))
        val audio = java.io.File(context.filesDir, "queue-test.wav").readBytes()
        val seen = java.util.Collections.synchronizedList(mutableListOf<String>())
        val worker = kotlin.concurrent.thread(isDaemon = true) {
            while (!server.isClosed) try { server.accept().use { socket ->
                socket.soTimeout = 5000
                val reader = socket.getInputStream().bufferedReader()
                val request = reader.readLine()
                val headers = generateSequence { reader.readLine()?.takeIf(String::isNotEmpty) }.toList()
                seen += "$request\n${headers.joinToString("\n")}"
                socket.getOutputStream().apply {
                    write("HTTP/1.1 200 OK\r\nContent-Type: audio/wav\r\nContent-Length: ${audio.size}\r\nConnection: close\r\n\r\n".toByteArray()); write(audio); flush()
                }
            } } catch (_: Exception) { }
        }
        val raw = Source("owned-dex-execution", "自有 DEX 验证", "csp_FreedeskFixture", 3,
            origin = "https://example.org/owned.json", spider = "https://example.org/owned.jar",
            siteKey = "original-config-key",
            siteConfig = JSONObject().put("ext", JSONObject().put("stream", "http://127.0.0.1:${server.localPort}/stream").put("expectedSiteKey", "original-config-key")).toString())
        val artifacts = RuntimeArtifacts(context)
        val inspected = artifacts.stage(raw, ownedRuntimeDex())
        val source = raw.copy(runtimeSha256 = inspected.sha256, runtimeConfigDigest = raw.configDigest, runtimeApprovedAt = System.currentTimeMillis())
        var controller: MediaController? = null
        app.library.saveSources(listOf(source))
        try {
            val home = repository.page(source)
            assertEquals("自有分类", home.categories.single().name)
            assertEquals("首页补充", home.media.single().title)
            val pid = home.media.single().remark.toInt()
            assertNotEquals(Process.myPid(), pid)
            assertEquals("分类:7:2", repository.page(source, category = "7", page = 2).media.single().title)
            assertEquals("分类:7:2:年份:2024", repository.page(source, category = "7", page = 2, filters = mapOf("year" to "2024")).media.single().title)
            assertEquals("搜索:中文:3", repository.page(source, query = "中文", page = 3).media.single().title)
            val media = repository.page(source, detail = "owned-id").media.single()
            val line = media.lines.single()
            val resolved = repository.resolve(source, line.episodes.first(), line.name)
            assertTrue(resolved.url.endsWith("id=opaque-one"))
            assertEquals("owned-dex-fixture", resolved.headers["User-Agent"])
            val future = withContext(Dispatchers.Main) { MediaController.Builder(context, SessionToken(context, ComponentName(context, PlaybackService::class.java))).buildAsync() }
            val player = withContext(Dispatchers.IO) { future.get(15, TimeUnit.SECONDS) }; controller = player
            withContext(Dispatchers.Main) { player.setMediaItems(vodPlaybackItems(media, line.episodes.first(), line.name, true)); player.prepare(); player.play() }
            waitFor { player.isPlaying && player.currentPosition > 200 && player.mediaItemCount == 2 }
            withContext(Dispatchers.Main) { player.seekTo(player.duration - 100) }
            waitFor { player.isPlaying && originalEpisode(player.currentMediaItem).url == "opaque-two" }
            withContext(Dispatchers.Main) { player.pause(); player.clearMediaItems() }
            assertTrue(seen.any { it.contains("id=opaque-one") && it.contains("User-Agent: owned-dex-fixture", true) })
            assertTrue(seen.any { it.contains("id=opaque-two") })
            val failure = runCatching { repository.page(source, query = "throw") }.exceptionOrNull()!!
            assertFalse(failure.message.orEmpty().contains("private-test-secret"))
            val hung = launch { repository.page(source, query = "hang") }
            delay(500); hung.cancelAndJoin(); delay(1000)
            val rebound = repository.page(source).media.single().remark.toInt()
            assertNotEquals(pid, rebound)
            val emptyConfig = JSONObject(source.siteConfig).apply { getJSONObject("ext").put("emptyHome", true) }.toString()
            val emptyHomeRaw = source.copy(siteConfig = emptyConfig)
            val emptyHome = emptyHomeRaw.copy(runtimeConfigDigest = emptyHomeRaw.configDigest)
            app.library.saveSources(listOf(emptyHome))
            assertEquals("首页补充", repository.page(emptyHome).media.single().title)
            app.library.saveSources(listOf(source.copy(siteConfig = "{}")))
            assertTrue(runCatching { repository.page(source) }.isFailure)
            app.library.saveSources(listOf(source.copy(runtimeApprovedAt = 0)))
            assertTrue(runCatching { repository.page(source) }.isFailure)
            app.library.saveSources(listOf(source))
            app.sourceRuntime.reset(); delay(500)
            val artifact = artifacts.file(source.runtimeSha256)
            artifact.setWritable(true); artifact.writeBytes(byteArrayOf(1, 2, 3, 4))
            assertTrue(runCatching { repository.page(source) }.isFailure)
            java.io.File(context.filesDir, "runtime-execution.json").writeText(JSONObject().put("status", "passed")
                .put("fixture", "owned independently compiled Java-to-DEX assets").put("sourcePid", pid).put("reboundPid", rebound)
                .put("mainPid", Process.myPid()).put("streams", seen.size).put("externalPackagesExecuted", 0)
                .put("verified", "home/category/search/detail/player, empty home fallback, Gson/DNS/client/debug ABI, actual playback/next, cancellation/rebind, config/revocation/hash rejection").toString(2))
        } finally {
            withContext(Dispatchers.Main) { controller?.pause(); controller?.clearMediaItems(); controller?.release() }
            app.sourceRuntime.reset(); app.library.writableDatabase.delete("sources", "id=?", arrayOf(source.id))
            app.library.deleteHistory(stableId(source.id, "owned-id"))
            artifacts.file(source.runtimeSha256).delete(); server.close(); worker.join(1000)
        }
    }
    private suspend fun waitFor(condition: () -> Boolean) = withTimeout(20_000) {
        while (!withContext(Dispatchers.Main) { condition() }) delay(100)
    }

    @Test fun actualSourceDialogDefaultsToCloseAndRemoteApprovalCanBeRevoked() = runBlocking<Unit> {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.setInTouchMode(false)
        val context = instrumentation.targetContext
        val app = context.applicationContext as FreedeskApplication
        val bytes = ownedRuntimeDex()
        val responseBytes = java.util.concurrent.atomic.AtomicReference(bytes)
        val server = ServerSocket(0, 10, InetAddress.getByName("127.0.0.1"))
        val worker = kotlin.concurrent.thread(isDaemon = true) {
            while (!server.isClosed) try { server.accept().use { socket ->
                socket.soTimeout = 5000
                val reader = socket.getInputStream().bufferedReader()
                while (!reader.readLine().isNullOrEmpty()) { }
                val body = responseBytes.get()
                socket.getOutputStream().apply { write("HTTP/1.1 200 OK\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n".toByteArray()); write(body); flush() }
            } } catch (_: Exception) { }
        }
        val source = Source("owned-runtime-ui", "自有来源批准验证", "csp_FreedeskFixture", 3,
            spider = "http://127.0.0.1:${server.localPort}/own.jar", siteConfig = "{\"ext\":{\"stream\":\"https://example.org/owned.wav\"}}")
        app.library.saveSources(listOf(source))
        val activity = instrumentation.startActivitySync(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
        lateinit var model: AppModel
        fun label(node: AccessibilityNodeInfo?): String = if (node == null) "" else buildString {
            node.text?.let { append(it); append(' ') }; repeat(node.childCount) { append(label(node.getChild(it))) }
        }.trim()
        fun focused(): AccessibilityNodeInfo? {
            instrumentation.uiAutomation.clearCache()
            fun find(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
                if (node == null || node.isFocused) return node
                repeat(node.childCount) { find(node.getChild(it))?.let { return it } }; return null
            }
            return find(instrumentation.uiAutomation.rootInActiveWindow)
        }
        suspend fun focus(text: String) {
            try { withTimeout(12_000) { while (label(focused()) != text) delay(80) } }
            catch (failure: TimeoutCancellationException) {
                instrumentation.uiAutomation.takeScreenshot().let { bitmap ->
                    File(context.filesDir, "runtime-ui-failure.png").outputStream().use { bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }; bitmap.recycle()
                }
                File(context.filesDir, "runtime-ui-failure.json").writeText(JSONObject()
                    .put("expected", text).put("focused", label(focused())).put("tree", label(instrumentation.uiAutomation.rootInActiveWindow))
                    .put("generatedAtMs", System.currentTimeMillis()).toString(2))
                throw AssertionError("Expected '$text', actual '${label(focused())}'", failure)
            }
        }
        suspend fun key(code: Int) { instrumentation.sendKeyDownUpSync(code); delay(250) }
        try {
            withContext(Dispatchers.Main) {
                model = ViewModelProvider(activity)[AppModel::class.java]
                model.page("来源")
                activity.setContent { val state by model.state.collectAsState(); FreedeskApp(state.copy(activeRepository = source.origin, sources = state.sources.filter { it.id == source.id }), model, null, {}, {}, {}, {}, 0) }
            }
            // The header is composed before the asynchronously loaded source row.
            // Wait for that row and initial focus effects before sending the real D-pad key.
            withTimeout(10_000) {
                while (true) {
                    instrumentation.uiAutomation.clearCache()
                    val tree = label(instrumentation.uiAutomation.rootInActiveWindow)
                    if (tree.contains(source.name) && tree.contains("运行包预检")) break
                    delay(80)
                }
            }
            instrumentation.waitForIdleSync()
            focus("添加配置地址"); key(KeyEvent.KEYCODE_DPAD_DOWN); focus("运行包预检"); key(KeyEvent.KEYCODE_DPAD_CENTER)
            focus("关闭")
            assertFalse(app.library.source(source.id)!!.runtimeApproved)
            key(KeyEvent.KEYCODE_DPAD_UP); focus("我已核查并信任，允许此摘要执行"); key(KeyEvent.KEYCODE_DPAD_CENTER)
            withTimeout(10_000) { while (app.library.source(source.id)?.runtimeApproved != true) delay(80) }
            // Close returns to the invoking source action; traverse visible actions with D-pad.
            focus("运行包预检")
            withTimeout(10_000) {
                while (true) {
                    instrumentation.uiAutomation.clearCache()
                    if (label(instrumentation.uiAutomation.rootInActiveWindow).contains("核查目录")) break
                    delay(80)
                }
            }
            instrumentation.waitForIdleSync()
            key(KeyEvent.KEYCODE_DPAD_RIGHT); focus("核查目录")
            key(KeyEvent.KEYCODE_DPAD_CENTER)
            withTimeout(10_000) { while (app.library.source(source.id)?.health?.startsWith("L1") != true) delay(80) }
            key(KeyEvent.KEYCODE_DPAD_RIGHT); focus("撤销执行"); key(KeyEvent.KEYCODE_DPAD_CENTER)
            withTimeout(10_000) { while (app.library.source(source.id)?.runtimeApproved != false) delay(80) }
            instrumentation.uiAutomation.takeScreenshot()?.let { bitmap -> java.io.File(context.filesDir, "runtime-approval-remote.png").outputStream().use { bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) } }
            responseBytes.set(instrumentation.context.assets.open("unreviewed-runtime.jar").use { it.readBytes() })
            val negative = source.copy(url = "csp_FreedeskLoaderFixture")
            app.library.saveSources(listOf(negative))
            withContext(Dispatchers.Main) { model.inspectRuntime(negative) }
            focus("关闭")
            instrumentation.uiAutomation.clearCache()
            val dialog = label(instrumentation.uiAutomation.rootInActiveWindow)
            assertTrue(dialog.contains("额外代码加载引用：有")); assertTrue(dialog.contains("进程执行引用：有"))
            assertFalse(dialog.contains("我已核查并信任，允许此摘要执行"))
            assertFalse(app.library.source(source.id)!!.runtimeApproved)
            instrumentation.uiAutomation.takeScreenshot()?.let { bitmap -> java.io.File(context.filesDir, "runtime-extra-code-blocked.png").outputStream().use { bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) } }
            java.io.File(context.filesDir, "runtime-approval-remote.json").writeText(JSONObject().put("status", "passed")
                .put("ownedFixtureOnly", true).put("defaultFocus", "close").put("remoteApprovalDirectoryAndRevocation", true)
                .put("extraCodeApprovalHidden", true).toString(2))
        } finally {
            withContext(Dispatchers.Main) { activity.finish() }
            app.sourceRuntime.reset(); app.library.deleteSource(source.id)
            RuntimeArtifacts(context).file(RuntimePackage.inspect(bytes, RuntimeReference.from(source)).sha256).delete()
            server.close(); worker.join(1000)
        }
    }
}

private fun ownedRuntimeDex(): ByteArray {
    return InstrumentationRegistry.getInstrumentation().context.assets.open("owned-runtime.jar").use { it.readBytes() }
}
