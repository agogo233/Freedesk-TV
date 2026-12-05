package com.freedesk.tv

import android.content.Intent
import android.os.Process
import android.view.KeyEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

class NativeExecutionDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext
    private fun bytes() = instrumentation.context.assets.open("owned-native-runtime.jar").use { it.readBytes() }
    @Test fun unknownNativeArchiveCannotDeclareItselfReviewed() {
        val bytes = bytes()
        val modified = ByteArrayOutputStream().apply { ZipOutputStream(this).use { out ->
            ZipInputStream(bytes.inputStream()).use { input -> while (true) {
                val entry = input.nextEntry ?: break
                out.putNextEntry(ZipEntry(entry.name)); input.copyTo(out); out.closeEntry()
            } }
            out.putNextEntry(ZipEntry("unreviewed-change.txt")); out.write("changed".toByteArray()); out.closeEntry()
        } }.toByteArray()
        val source = Source("owned-native-negative", "自有负例", "csp_FreedeskNativeFixture", 3,
            spider = "https://example.org/native.jar", siteConfig = """{"nativeExecutionProfile":"owned-native-v1"}""")
        val inspected = RuntimePackage.inspect(modified, RuntimeReference.from(source))
        assertTrue(inspected.nativeLoading); assertFalse(inspected.dexLoading); assertFalse(inspected.unpackagedNativeLoading)
        assertFalse(inspected.nativeExecutable); assertFalse(inspected.executable)
        assertTrue(runCatching { RuntimeArtifacts(context).stage(source, modified) }.isFailure)
        val wrong = RuntimePackage.inspect(bytes, RuntimeReference("https://example.org/native.jar", "", "com.github.catvod.spider.Other"))
        assertFalse(wrong.nativeExecutable)
        File(context.filesDir, "native-profile-negative.json").writeText(JSONObject().put("status", "passed")
            .put("changedWholeArchiveRejected", true).put("selfDeclaredProfileIgnored", true).put("differentEntryRejected", true).put("thirdPartyCodeExecuted", false).toString(2))
    }
    @Test fun remoteApprovalLoadsReviewedNativeInSourceProcessAndReusesLoaderAcrossSites() = runBlocking {
        val app = context.applicationContext as FreedeskApplication
        val bytes = bytes()
        val server = ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))
        val worker = kotlin.concurrent.thread(isDaemon = true) {
            while (!server.isClosed) try { server.accept().use { socket ->
                socket.soTimeout = 3000; val reader = socket.getInputStream().bufferedReader()
                while (!reader.readLine().isNullOrEmpty()) { }
                socket.getOutputStream().apply { write("HTTP/1.1 200 OK\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n".toByteArray()); write(bytes); flush() }
            } } catch (_: Exception) { }
        }
        val raw = Source("owned-native-execution", "原创JNI来源", "csp_FreedeskNativeFixture", 3, spider = "http://127.0.0.1:${server.localPort}/native.jar")
        val otherRaw = raw.copy(id = raw.id + "-second", name = "原创JNI第二站点")
        val inspection = RuntimePackage.inspect(bytes, RuntimeReference.from(raw))
        var model: AppModel? = null; var activity: MainActivity? = null
        var library: File? = null; var original: ByteArray? = null
        var phase = "预检"
        fun focused(): String {
            if (android.os.Build.VERSION.SDK_INT >= 34) instrumentation.uiAutomation.clearCache()
            fun text(node: AccessibilityNodeInfo): String = node.text?.toString() ?: buildString {
                repeat(node.childCount) { node.getChild(it)?.let { child -> append(text(child)) } }
            }
            fun walk(node: AccessibilityNodeInfo?): String? {
                if (node == null) return null
                if (android.os.Build.VERSION.SDK_INT < 34 && !node.refresh()) return null
                if (node.isFocused) return text(node)
                repeat(node.childCount) { walk(node.getChild(it))?.let { found -> return found } }
                return null
            }
            return walk(instrumentation.uiAutomation.rootInActiveWindow).orEmpty()
        }
        suspend fun key(code: Int) {
            instrumentation.sendKeyDownUpSync(code)
            delay(150)
        }
        suspend fun waitFor(check: () -> Boolean) { withTimeout(10_000) { while (!check()) delay(60) } }
        fun sourcePid(): Int = (context.getSystemService(android.content.Context.ACTIVITY_SERVICE) as android.app.ActivityManager)
            .runningAppProcesses.single { it.processName == context.packageName + ":sources" }.pid
        try {
            assertTrue("Owned fixture bytes must still match their reviewed pin", inspection.nativeExecutable)
            assertFalse(inspection.plainExecutable); assertEquals("owned-native-v1", inspection.nativeExecutionProfile)
            app.library.saveSources(listOf(raw))
            model = withContext(Dispatchers.Main) { AppModel(app) }
            waitFor { model.state.value.sources.any { it.id == raw.id } }
            activity = instrumentation.startActivitySync(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
            val current = model
            withContext(Dispatchers.Main) { activity!!.setContent { androidx.tv.material3.MaterialTheme {
                val state by current.state.collectAsState()
                FreedeskApp(state.copy(page = "来源", sources = state.sources.filter { it.id == raw.id }), current, null, {}, {}, {}, {}, 0)
            } } }
            instrumentation.setInTouchMode(false)
            waitFor { activity!!.hasWindowFocus() && focused() == "添加配置地址" }
            withContext(Dispatchers.Main) { model.inspectRuntime(raw) }
            waitFor { !model.state.value.busy && model.state.value.runtimePreview != null }
            phase = "关闭默认焦点"
            waitFor { focused() == "关闭" }
            key(KeyEvent.KEYCODE_DPAD_UP)
            phase = "原生批准焦点"
            waitFor { focused() == "我已核查并信任，允许此摘要执行" }
            key(KeyEvent.KEYCODE_DPAD_CENTER)
            phase = "批准提交"
            waitFor { app.library.source(raw.id)?.runtimeApproved == true && !model.state.value.busy }
            val source = app.library.source(raw.id)!!
            val repository = CatalogRepository(context)
            assertEquals("原创JNI结果42", repository.page(source).media.single().title)
            val pid = sourcePid(); assertNotEquals(Process.myPid(), pid)
            val other = otherRaw.copy(runtimeSha256 = inspection.sha256, runtimeConfigDigest = otherRaw.configDigest, runtimeApprovedAt = System.currentTimeMillis())
            app.library.saveSources(listOf(other))
            assertEquals("原创JNI结果42", repository.page(other, query = "原创").media.single().title)
            assertEquals(pid, sourcePid())
            val dir = NativeRuntimeFiles(context).prepare(bytes, inspection.sha256, RuntimeReference.from(raw), NativeRuntimeFiles.processAbis().first())
            library = File(dir, "libfreedesk_owned_native.so"); original = library.readBytes()
            app.sourceRuntime.reset(); delay(600)
            library.setWritable(true); library.writeText("owned corrupted cache")
            val corruptFailure = runCatching { repository.page(other) }.exceptionOrNull()
            assertTrue("Must fail inside cache validation, not because of a disconnected service", corruptFailure?.message.orEmpty().contains("IllegalArgumentException"))
            library.writeBytes(original); assertTrue(library.setReadOnly())
            assertEquals("原创JNI结果42", repository.page(other).media.single().title)
            withContext(Dispatchers.Main) { model.revokeRuntime(source) }
            waitFor { app.library.source(raw.id)?.runtimeApproved == false }
            assertTrue(runCatching { repository.page(source) }.isFailure)
            File(context.filesDir, "native-source-execution.json").writeText(JSONObject().put("status", "passed")
                .put("rootSha256", inspection.sha256).put("profile", inspection.nativeExecutionProfile).put("sourcePid", pid).put("mainPid", Process.myPid())
                .put("abi", NativeRuntimeFiles.processAbis().first()).put("remoteApproval", true).put("twoSitesSameNativeLoader", true)
                .put("cacheCorruptionRejectedBeforeLoad", true).put("revocationRejected", true).put("thirdPartyCodeExecuted", false).toString(2))
        } catch (failure: Throwable) {
            File(context.filesDir, "native-execution-failure.json").writeText(JSONObject().put("phase", phase).put("focus", focused()).put("message", model?.state?.value?.message).toString(2))
            instrumentation.uiAutomation.takeScreenshot()?.let { bitmap -> File(context.filesDir, "native-execution-failure.png").outputStream().use { bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }; bitmap.recycle() }
            throw failure
        } finally {
            if (library != null && original != null) { library.setWritable(true); library.writeBytes(original); library.setReadOnly() }
            withContext(Dispatchers.Main) { model?.let { androidx.lifecycle.ViewModelStore().apply { put("owned", it); clear() } }; activity?.finish() }
            app.sourceRuntime.reset()
            app.library.deleteSource(raw.id); app.library.deleteSource(otherRaw.id)
            server.close(); worker.join(1000)
        }
    }
}
