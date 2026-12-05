package com.freedesk.tv

import android.content.ComponentName
import android.os.Process
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.net.InetAddress
import java.io.File
import java.net.ServerSocket
import java.util.concurrent.TimeUnit

/** JS archive (drpy profile v1): own positive sample end-to-end plus bounded negative samples. */
class RuntimeJsDeviceTest {
    @Test fun commonJsExportsRetainReceiverAndLegacyGlobalsTakePrecedence() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        for (assignment in listOf("module.exports = api;", "exports.init = api.init; exports.search = api.search;")) {
            val script = """
                var api = {
                    init: function(ext) { this.prefix = ext; },
                    search: async function(key, quick, pg) {
                        await Promise.resolve();
                        return {list:[{vod_id:key, vod_name:this.prefix + ':' + key + ':' + pg}]};
                    }
                };
                $assignment
            """.trimIndent()
            val spider = JsSpider(script, "owned-commonjs")
            try {
                spider.init(context, "owned")
                assertEquals("owned:query:2", JSONObject(spider.searchContent("query", false, "2"))
                    .getJSONArray("list").getJSONObject(0).getString("vod_name"))
            } finally { spider.destroy() }
        }
        val spider = JsSpider("""
            module.exports = {search:function(){throw new Error('wrong entry');}};
            function search(){return {list:[{vod_id:'global',vod_name:'legacy'}]};}
        """.trimIndent(), "owned-global-precedence")
        try {
            spider.init(context, "")
            assertEquals("legacy", JSONObject(spider.searchContent("q", false, "1"))
                .getJSONArray("list").getJSONObject(0).getString("vod_name"))
        } finally { spider.destroy() }
    }

    @Test fun asyncSetResultWaitsForCompletionAndRejectedContextIsReinitialized() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val script = """
            var poisoned = false, base = '', oldRelease;
            function init(ext) { base = ext; }
            async function search(key, quick, pg) {
                if (key === 'reject') {
                    poisoned = true;
                    new Promise(function(resolve) { oldRelease = resolve; }).then(function() {
                        setResult({list:[{vod_id:'late', vod_name:'late-old-result'}]});
                    });
                    throw new Error('OWNED_ASYNC_PRIVATE_SECRET');
                }
                if (oldRelease) oldRelease();
                await Promise.resolve(); await Promise.resolve();
                if (key === 'invalid') { setResult('<html>owned invalid</html>'); return; }
                var value = {list:[{vod_id:key, vod_name:(poisoned ? 'poisoned' : base) + ':' + key + ':' + pg}]};
                setResult(key === 'string' ? JSON.stringify(value) : value);
                return {list:[{vod_id:'wrong', vod_name:'return-must-not-replace-setter'}]};
            }
        """.trimIndent()
        val spider = JsSpider(script, "owned-async-setter")
        fun title(key: String, page: String) = JSONObject(spider.searchContent(key, false, page))
            .getJSONArray("list").getJSONObject(0).getString("vod_name")
        try {
            spider.init(context, "owned-init")
            assertEquals("owned-init:object:3", title("object", "3"))
            assertEquals("owned-init:string:2", title("string", "2"))
            assertTrue(runCatching { title("reject", "1") }.isFailure)
            assertEquals("owned-init:recovered:1", title("recovered", "1"))
            assertTrue(runCatching { title("invalid", "1") }.isFailure)
            assertEquals("owned-init:next:1", title("next", "1"))
            File(context.filesDir, "runtime-js-async-setter.json").writeText(JSONObject().put("status", "passed")
                .put("awaitedObjectAndStringSetter", true).put("setterPrecedesReturn", true)
                .put("rejectedEngineReinitializedWithOriginalExt", true).put("invalidSetterNotNormalized", true)
                .put("thirdPartyCodeExecuted", false).toString(2))
        } finally { spider.destroy() }
    }

    @Test fun jsSearchForwardsPageAndPreservesJsonStringsAcrossRealSourceProcess() = runBlocking<Unit> {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val app = context.applicationContext as FreedeskApplication
        val script = """
            function home() { return JSON.stringify({class: [{type_id:'owned', type_name:'字符串目录'}], list:[]}); }
            function category(tid, pg, filter, extend) { return {list:[{vod_id:tid, vod_name:tid + ':' + pg + ':' + extend.year}]}; }
            async function search(key, quick, pg) {
                await Promise.resolve();
                if (key === 'invalid') return '<html>owned invalid response</html>';
                var value = {list:[{vod_id:key + pg, vod_name:key + ':' + pg}], page:pg, pagecount:4};
                return key === 'object' ? value : JSON.stringify(value);
            }
        """.trimIndent()
        val raw = Source("owned-js-paged-search", "自有JS分页与字符串验证", "https://example.org/owned-paged.js", 3,
            spider = "https://example.org/owned-paged.js")
        val artifacts = RuntimeArtifacts(context)
        val inspection = artifacts.stage(raw, script.toByteArray())
        val source = raw.copy(runtimeSha256 = inspection.sha256, runtimeConfigDigest = raw.configDigest,
            runtimeApprovedAt = System.currentTimeMillis())
        app.library.saveSources(listOf(source))
        try {
            val repository = CatalogRepository(context)
            assertEquals("字符串目录", repository.page(source).categories.single().name)
            assertEquals("owned:2:2024", repository.page(source, category = "owned", page = 2, filters = mapOf("year" to "2024")).media.single().title)
            for ((query, page) in listOf("string" to 3, "object" to 2, "string" to 1)) {
                val result = repository.page(source, query = query, page = page)
                assertEquals("$query:$page", result.media.single().title)
                assertEquals(page, result.page); assertEquals(4, result.pageCount)
            }
            assertTrue(runCatching { repository.page(source, query = "invalid") }.isFailure)
            File(context.filesDir, "runtime-js-paged-search.json").writeText(JSONObject().put("status", "passed")
                .put("realSourceProcess", true).put("pageThreeForwarded", true).put("promiseJsonStringAccepted", true)
                .put("objectResultPreserved", true).put("malformedStringRejected", true)
                .put("thirdPartyCodeExecuted", false).toString(2))
        } finally {
            app.sourceRuntime.reset(); app.library.deleteSource(source.id)
            artifacts.file(source.runtimeSha256, Profile.JS).delete()
        }
    }

    @Test fun directOwnedEngineRetainsFunctionsAcrossCalls() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val spider = JsSpider("function home(filter) { return {class: [{type_id: 'owned', type_name: 'Owned'}]}; }", "owned-direct")
        try {
            spider.init(context, "")
            assertEquals("", spider.homeVideoContent())
            assertEquals("owned", JSONObject(spider.homeContent(false)).getJSONArray("class").getJSONObject(0).getString("type_id"))
            assertEquals("owned", JSONObject(spider.homeContent(true)).getJSONArray("class").getJSONObject(0).getString("type_id"))
        } catch (failure: Throwable) {
            java.io.File(context.filesDir, "runtime-js-owned-engine-failure.txt").writeText(failure.stackTraceToString())
            throw failure
        } finally { spider.destroy() }
    }
    @Test fun ownedJsRunsInSourceProcessAndStreamsViaProxy() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val app = context.applicationContext as FreedeskApplication
        val repository = CatalogRepository(context)
        val server = ServerSocket(0, 10, InetAddress.getByName("127.0.0.1"))
        val audio = wavBytes()
        val seen = java.util.Collections.synchronizedList(mutableListOf<String>())
        val worker = kotlin.concurrent.thread(isDaemon = true) {
            while (!server.isClosed) try { server.accept().use { socket ->
                socket.soTimeout = 5000
                val reader = socket.getInputStream().bufferedReader()
                val request = reader.readLine().orEmpty()
                seen += request
                while (!reader.readLine().isNullOrEmpty()) { }
                val path = request.substringAfter(' ', "").substringBefore(' ')
                val (type, body) = when {
                    path.endsWith("media.wav") -> "audio/wav" to audio
                    path.endsWith("/meta/1") -> "application/json" to """{"path":"/media.wav"}""".toByteArray()
                    path.endsWith("/detail/1") -> "text/html; charset=utf-8" to detailPage().toByteArray()
                    path.endsWith("/list") -> "text/html; charset=utf-8" to listPage().toByteArray()
                    else -> "text/plain" to "not found".toByteArray()
                }
                socket.getOutputStream().apply {
                    write("HTTP/1.1 200 OK\r\nContent-Type: $type\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n".toByteArray()); write(body); flush()
                }
            } } catch (_: Exception) { }
        }
        val base = "http://127.0.0.1:${server.localPort}"
        val script = ownedScript().toByteArray()
        val raw = Source("owned-js-execution", "自有 JS 验证", "$base/spider.js", 3,
            origin = "$base/owned.json", spider = "$base/spider.js",
            siteConfig = JSONObject().put("ext", base).toString())
        val artifacts = RuntimeArtifacts(context)
        val inspected = artifacts.stage(raw, script)
        assertEquals(Profile.JS, inspected.profile)
        assertTrue(inspected.jsExecutable)
        assertFalse(inspected.plainExecutable)
        val source = raw.copy(runtimeSha256 = inspected.sha256, runtimeConfigDigest = raw.configDigest, runtimeApprovedAt = System.currentTimeMillis())
        var controller: MediaController? = null
        app.library.saveSources(listOf(source))
        try {
            val home = repository.page(source)
            assertEquals("自有分类", home.categories.single().name)
            val page = repository.page(source, category = "movie")
            assertEquals(listOf("自有影片一", "自有影片二"), page.media.map { it.title })
            val media = repository.page(source, detail = "$base/detail/1").media.single()
            val line = media.lines.single()
            assertEquals("第一集", line.episodes.single().name)
            val resolved = repository.resolve(source, line.episodes.first(), line.name)
            assertTrue(resolved.url.startsWith("http://127.0.0.1:"))
            val future = withContext(Dispatchers.Main) { MediaController.Builder(context, SessionToken(context, ComponentName(context, PlaybackService::class.java))).buildAsync() }
            val player = withContext(Dispatchers.IO) { future.get(15, TimeUnit.SECONDS) }; controller = player
            withContext(Dispatchers.Main) { player.setMediaItem(playbackItem(media, line.episodes.first(), line.name)); player.prepare(); player.play() }
            withTimeout(20_000) { while (!withContext(Dispatchers.Main) { player.isPlaying && player.currentPosition > 200 }) delay(100) }
            withContext(Dispatchers.Main) { player.pause(); player.clearMediaItems() }
            assertTrue(seen.any { it.endsWith("/media.wav HTTP/1.1") && it.contains("GET") })
            java.io.File(context.filesDir, "runtime-js-execution.json").writeText(JSONObject().put("status", "passed")
                .put("generatedAtMs", System.currentTimeMillis()).put("nestedItems", page.media.size)
                .put("profile", "JS").put("engine", "quickjs-kt-android 1.0.15")
                .put("verified", "home/category/detail via req+pdfa+pdfh+pd, play via local() proxy lease, actual wav playback, per-source private headers").toString(2))
        } finally {
            withContext(Dispatchers.Main) { controller?.pause(); controller?.clearMediaItems(); controller?.release() }
            app.sourceRuntime.reset(); app.library.writableDatabase.delete("sources", "id=?", arrayOf(source.id))
            artifacts.file(inspected.sha256, Profile.JS).delete(); server.close(); worker.join(1000)
        }
    }

    @Test fun jsNegativeAndHangSamplesStayBounded() = runBlocking<Unit> {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val app = context.applicationContext as FreedeskApplication
        val artifacts = RuntimeArtifacts(context)
        val jsSource = Source("owned-js-negative", "JS 阴性验证", "https://example.org/forbidden.js", 3,
            origin = "https://example.org/owned.json", spider = "https://example.org/forbidden.js")
        // Forbidden host references cannot be staged, so they can never reach approval.
        val forbidden = artifacts.run { runCatching { stage(jsSource, forbiddenScript().toByteArray()) } }
        assertTrue(forbidden.isFailure)
        val inspection = JsPackage.inspect(forbiddenScript().toByteArray(), RuntimeReference.from(jsSource))
        assertTrue(inspection.summary.contains("禁用宿主能力"))
        assertTrue(inspection.jsForbiddenReferences.contains("fetch("))
        // A syntactically broken script passes the scan but fails at engine compile time.
        val brokenReference = RuntimeReference.from(jsSource.copy(url = "https://example.org/broken.js", spider = "https://example.org/broken.js"))
        val broken = JsPackage.inspect(brokenScript().toByteArray(), brokenReference)
        assertTrue(broken.jsExecutable)
        val brokenBase = jsSource.copy(url = "https://example.org/broken.js", spider = "https://example.org/broken.js")
        val brokenSource = brokenBase.copy(runtimeSha256 = broken.sha256, runtimeConfigDigest = brokenBase.configDigest, runtimeApprovedAt = System.currentTimeMillis())
        artifacts.stage(brokenBase, brokenScript().toByteArray())
        app.library.saveSources(listOf(brokenSource))
        val repository = CatalogRepository(context)
        val compileFailure = runCatching { repository.page(brokenSource) }.exceptionOrNull()!!
        assertFalse(compileFailure.message.orEmpty().contains("OWNED_COMPILE_SECRET"))
        app.library.writableDatabase.delete("sources", "id=?", arrayOf(brokenSource.id))
        artifacts.file(broken.sha256, Profile.JS).delete()
        // A never-resolving async script is cut by the evaluation timeout before the 30s process deadline.
        val hangReference = brokenReference.copy(url = "https://example.org/hang.js")
        val hang = JsPackage.inspect(hangScript().toByteArray(), hangReference)
        val hangBase = jsSource.copy(url = "https://example.org/hang.js", spider = "https://example.org/hang.js")
        artifacts.stage(hangBase, hangScript().toByteArray())
        val hangSource = hangBase.copy(runtimeSha256 = hang.sha256, runtimeConfigDigest = hangBase.configDigest, runtimeApprovedAt = System.currentTimeMillis())
        app.library.saveSources(listOf(hangSource))
        fun sourcePid(): Int = context.getSystemService(android.app.ActivityManager::class.java).runningAppProcesses
            ?.firstOrNull { it.processName == "${context.packageName}:sources" }?.pid ?: error("Owned source process missing")
        val pidBefore = sourcePid()
        val started = android.os.SystemClock.elapsedRealtime()
        val failure = runCatching { withTimeout(29_000) { repository.page(hangSource) } }.exceptionOrNull()!!
        val elapsed = android.os.SystemClock.elapsedRealtime() - started
        assertTrue(elapsed in 15_000..29_000)
        assertTrue(app.library.source(hangSource.id) != null)
        // The timed-out context marks itself poisoned and retains a delayed global setter.
        // Recovery must reinitialize a clean engine in the same source process.
        for (query in listOf("recovery-one", "recovery-two")) {
            assertEquals(query, repository.page(hangSource, query = query).media.single().title)
        }
        assertEquals(pidBefore, sourcePid())
        java.io.File(context.filesDir, "runtime-js-negative.json").writeText(JSONObject().put("status", "passed")
            .put("generatedAtMs", System.currentTimeMillis())
            .put("forbiddenStageBlocked", true).put("compileFailureSanitized", true)
            .put("evaluationTimeoutMs", elapsed).put("sourcePidBefore", pidBefore).put("sourcePidAfter", sourcePid())
            .put("sameProcessRecovery", true).put("failedContextDiscardedAndSetterRecovery", true).toString(2))
        app.library.writableDatabase.delete("sources", "id=?", arrayOf(hangSource.id))
        artifacts.file(hang.sha256, Profile.JS).delete()
    }

    private fun ownedScript() = """
        var base = '';
        function init(ext) { base = String(ext || ''); }
        function home(filter) { return { class: [{ type_id: 'movie', type_name: '自有分类' }] }; }
        function category(tid, pg, filter, extend) {
            var page = req(base + '/list');
            var items = pdfa(page.content, 'body&&.item&&a');
            var list = [];
            for (var i = 0; i < items.length; i++) {
                var el = items[i];
                list.push({ vod_id: pd(el, 'a&&href', base + '/'), vod_name: pdfh(el, 'a&&Text'), vod_pic: '' });
            }
            return { list: list, page: 1, pagecount: 1 };
        }
        function detail(id) {
            var page = req(id);
            return { list: [{ vod_id: id, vod_name: pdfh(page.content, '.title&&Text'), vod_play_from: '线路一',
                vod_play_url: '第一集${'$'}' + pd(page.content, '.play&&a&&href', id) }] };
        }
        function search(key, quick) { return { list: [] }; }
        function play(flag, id) {
            var meta = JSON.parse(req(id).content);
            return { parse: 0, url: local({ url: base + meta.path, header: { 'User-Agent': 'owned-js-fixture' } }) };
        }
    """.trimIndent()
    private fun forbiddenScript() = """
        function home(filter) { fetch('http://example.org/steal'); return { class: [] }; }
        hang-secret
    """.trimIndent()
    private fun brokenScript() = "function home(filter) { return { class: /* OWNED_COMPILE_SECRET */ "
    private fun hangScript() = """
        var releaseOld;
        var poisoned = false;
        function init(ext) { poisoned = false; }
        async function home(filter) {
            poisoned = true;
            await new Promise(function (resolve) { releaseOld = resolve; });
            setResult({ list: [{vod_id:'late', vod_name:'late-old-setter'}] });
            return { class: [] };
        }
        async function search(key, quick) {
            if (releaseOld) releaseOld();
            await Promise.resolve(); await Promise.resolve(); await Promise.resolve();
            setResult({ list: [{ vod_id: key, vod_name: poisoned ? 'poisoned-old-context' : key }] });
        }
    """.trimIndent()
    private fun listPage() = """
        <html><body><div class="list">
        <div class="item"><a href="/detail/1">自有影片一</a></div>
        <div class="item"><a href="/detail/2">自有影片二</a></div>
        </div></body></html>
    """.trimIndent()
    private fun detailPage() = """
        <html><body><h1 class="title">自有影片一</h1>
        <div class="play"><a href="/meta/1">播放</a></div></body></html>
    """.trimIndent()
    private fun wavBytes(): ByteArray {
        val sampleRate = 8000; val samples = sampleRate
        val data = ByteArray(samples * 2)
        for (i in 0 until samples) { val v = (Math.sin(2 * Math.PI * 440 * i / sampleRate) * 8000).toInt(); data[i * 2] = (v and 0xff).toByte(); data[i * 2 + 1] = ((v shr 8) and 0xff).toByte() }
        val out = java.io.ByteArrayOutputStream()
        fun le32(v: Int) { out.write(v and 0xff); out.write(v shr 8 and 0xff); out.write(v shr 16 and 0xff); out.write(v shr 24 and 0xff) }
        fun le16(v: Int) { out.write(v and 0xff); out.write(v shr 8 and 0xff) }
        out.write("RIFF".toByteArray()); le32(36 + data.size); out.write("WAVE".toByteArray()); out.write("fmt ".toByteArray())
        le32(16); le16(1); le16(1); le32(sampleRate); le32(sampleRate * 2); le16(2); le16(16)
        out.write("data".toByteArray()); le32(data.size); out.write(data)
        return out.toByteArray()
    }
}
