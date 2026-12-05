package com.freedesk.tv

import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CopyOnWriteArrayList

/** Actual preflight, approval and source-process call; only owned loopback script is executed. */
class JsApiSelectionDeviceTest {
    @Test fun importedJsApiWithJarOrNoSpiderReachesActualScriptAndOldApprovalIsRejected() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val app = context.applicationContext as FreedeskApplication
        val server = ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))
        val requests = CopyOnWriteArrayList<String>()
        val script = """var ext=''; function init(value){ext=value;} function home(){return {class:[],list:[{vod_id:'owned',vod_name:'原创API脚本:'+ext}]};} function search(key,quick,pg){return {list:[{vod_id:key, vod_name:key+':'+pg}]};}""".toByteArray()
        val worker = kotlin.concurrent.thread(isDaemon = true) {
            try { while (!server.isClosed) server.accept().use { socket ->
                socket.soTimeout = 3000
                val reader = socket.getInputStream().bufferedReader()
                val line = reader.readLine() ?: return@use
                val path = line.split(' ')[1]; requests += path
                while (!reader.readLine().isNullOrEmpty()) { }
                val body = if (path.startsWith("/owned.JS?")) script else "<html>wrong host jar</html>".toByteArray()
                socket.getOutputStream().apply { write("HTTP/1.1 200 OK\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n".toByteArray()); write(body); flush() }
            } } catch (_: Exception) { }
        }
        val model = withContext(Dispatchers.Main) { AppModel(app) }
        val sources = mutableListOf<Source>()
        val artifacts = RuntimeArtifacts(context)
        var stagedSha = ""
        suspend fun await(check: () -> Boolean) { withTimeout(10_000) { while (!check()) delay(30) } }
        try {
            val base = "http://127.0.0.1:${server.localPort}"
            for (withJar in listOf(true, false)) {
                val config = JSONObject().put("sites", JSONArray().put(JSONObject().put("key", "owned-js-api-$withJar").put("type", 3)
                    .put("api", "$base/owned.JS?token=Aa&mode=$withJar").put("ext", "原创配置")))
                if (withJar) config.put("spider", "$base/host.jar;md5;" + "0".repeat(32))
                val source = CatalogParser.import(config.toString(), "$base/owned-config-$withJar.json").sources.single()
                sources += source; app.library.saveSources(listOf(source))
                withContext(Dispatchers.Main) { model.inspectRuntime(source) }
                await { !model.state.value.busy }
                val inspection = model.state.value.runtimePreview?.second ?: error(model.state.value.message)
                assertEquals(Profile.JS, inspection.profile); assertTrue(inspection.jsExecutable); assertFalse(inspection.md5Checked)
                stagedSha = inspection.sha256
                withContext(Dispatchers.Main) { model.approveRuntime() }; await { !model.state.value.busy }
                val approved = app.library.source(source.id)!!; assertTrue(approved.runtimeApproved)
                val home = JSONObject(app.sourceRuntime.call(approved, "home"))
                assertEquals("原创API脚本:原创配置", home.getJSONArray("list").getJSONObject(0).getString("vod_name"))
                val search = JSONObject(app.sourceRuntime.call(approved, "search", JSONObject().put("query", "原创查询").put("page", 2)))
                assertEquals("原创查询:2", search.getJSONArray("list").getJSONObject(0).getString("vod_name"))
                val legacy = stableId(source.id, source.url, source.origin, source.configBase, source.spider, source.siteConfig, source.headers.toSortedMap().toString(), source.siteKey)
                val stale = approved.copy(runtimeConfigDigest = legacy)
                assertFalse(stale.runtimeApproved); assertTrue(runCatching { app.sourceRuntime.call(stale, "home") }.isFailure)
            }
            assertEquals(2, requests.size); assertTrue(requests.all { it.startsWith("/owned.JS?token=Aa&mode=") })
            File(context.filesDir, "js-api-selection.json").writeText(JSONObject().put("status", "passed").put("jsApiFetchedInsteadOfJar", true)
                .put("queryCasePreserved", true).put("noSpiderSupported", true).put("jarMd5NotAppliedToJs", true)
                .put("realPreflightApprovalAndSourceProcess", true).put("oldSelectionApprovalRejected", true)
                .put("requests", JSONArray(requests)).put("thirdPartyCodeExecuted", false).toString(2))
        } finally {
            withContext(Dispatchers.Main) { androidx.lifecycle.ViewModelStore().apply { put("owned", model); clear() } }
            app.sourceRuntime.reset(); sources.forEach { app.library.deleteSource(it.id) }
            if (stagedSha.isNotEmpty()) artifacts.file(stagedSha, Profile.JS).delete()
            server.close(); worker.join(1000)
        }
    }
}
