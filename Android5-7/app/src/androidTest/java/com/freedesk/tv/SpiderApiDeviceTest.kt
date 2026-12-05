package com.freedesk.tv

import androidx.test.platform.app.InstrumentationRegistry
import com.github.catvod.crawler.SpiderApi
import com.google.gson.JsonParser
import kotlinx.coroutines.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File

class SpiderApiDeviceTest {
    private val inst get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = inst.targetContext
    @Test fun approvedLegacyWebTaskSniffsAndStreamsOwnedMediaThroughHostLease() = runBlocking<Unit> {
        val app = context.applicationContext as FreedeskApplication
        val video = withContext(Dispatchers.Default) { ownedVideoFixture(context) }.readBytes()
        OwnedMediaHttpServer { request -> when (request.path) {
            "/page" -> OwnedMediaHttpServer.Reply("<html><script>fetch('/video.mp4')</script></html>".toByteArray(), headers = mapOf("Content-Type" to "text/html"))
            "/video.mp4" -> OwnedMediaHttpServer.Reply(video, headers = mapOf("Content-Type" to "video/mp4"))
            else -> OwnedMediaHttpServer.Reply(byteArrayOf(), 404)
        } }.use { server ->
            val raw = Source("owned-spider-api-web", "自有宿主网页任务", "csp_FreedeskHostApiFixture", 3,
                spider = "https://example.org/owned-host-api.jar", siteConfig = JSONObject().put("ext", server.url).toString(), webParseApproved = true)
            assertNull(app.library.source(raw.id))
            val artifacts = RuntimeArtifacts(context)
            val review = artifacts.stage(raw, inst.context.assets.open("owned-host-api-runtime.jar").use { it.readBytes() })
            val source = raw.copy(runtimeSha256 = review.sha256, runtimeConfigDigest = raw.configDigest, runtimeApprovedAt = System.currentTimeMillis())
            app.library.saveSources(listOf(source))
            try {
                val result = JSONObject(app.sourceRuntime.call(source, "player", JSONObject().put("url", "opaque").put("line", "owned")))
                assertEquals(0, result.getInt("parse")); assertTrue(result.getString("url").startsWith("http://127.0.0.1:"))
                assertTrue(result.getString("freedeskLease").isNotBlank())
                assertArrayEquals(video, CatalogRepository().fetchBytes(result.getString("url")))
                assertTrue(server.requests.any { it.path == "/page" }); assertTrue(server.requests.any { it.path == "/video.mp4" })
                File(context.filesDir, "spider-api-web-stream.json").writeText(JSONObject().put("status", "passed")
                    .put("legacyWebTaskUsesHostSniffer", true).put("actualMediaBytesMatch", true).put("mediaBytes", video.size)
                    .put("sourceOptInEnabled", true).put("thirdPartyExecuted", false).toString(2))
            } finally { app.sourceRuntime.reset(); app.library.deleteSource(source.id); artifacts.file(review.sha256).delete() }
        }
    }
    @Test fun catVodMd5HintDoesNotReplaceActualShaApprovalOrStrictDigestChecks() {
        val app = context.applicationContext as FreedeskApplication
        val raw = Source("owned-md5-cache-hint", "自有缓存提示验证", "csp_FreedeskHostApiFixture", 3,
            spider = "https://example.org/owned-host-api.jar;md5;${"0".repeat(32)}")
        assertNull(app.library.source(raw.id))
        val bytes = inst.context.assets.open("owned-host-api-runtime.jar").use { it.readBytes() }
        val reference = RuntimeReference.from(raw)
        assertTrue(reference.md5IsCacheHint)
        assertTrue(runCatching { RuntimePackage.inspect(bytes, reference.copy(md5IsCacheHint = false)) }.isFailure)
        val artifacts = RuntimeArtifacts(context)
        val review = artifacts.stage(raw, bytes)
        try {
            assertFalse(review.md5Checked); assertTrue(review.md5HintMismatch); assertTrue(review.plainExecutable)
            val actual = java.security.MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
            assertEquals(actual, review.sha256); assertTrue(review.summary.contains("不自动信任"))
            app.library.saveSources(listOf(raw))
            assertFalse(app.library.source(raw.id)!!.runtimeApproved)
            assertTrue(runCatching { artifacts.checkedFile("0".repeat(64)) }.isFailure)
            File(context.filesDir, "runtime-md5-cache-hint.json").writeText(JSONObject().put("status", "passed")
                .put("actualSha256", actual).put("hintMismatchVisible", true).put("stagingDoesNotApprove", true)
                .put("explicitStrictReferenceStillRejectsMismatch", true).put("thirdPartyExecuted", false).toString(2))
        } finally { app.library.deleteSource(raw.id); artifacts.file(review.sha256).delete() }
    }
    @Test fun ownedDexReceivesApiBeforeInitAndUsesRealOrderedRequests() = runBlocking<Unit> {
        val app = context.applicationContext as FreedeskApplication
        OwnedMediaHttpServer { request -> when (request.path) {
            "/json" -> OwnedMediaHttpServer.Reply("{\"owned\":1}".toByteArray())
            "/post" -> OwnedMediaHttpServer.Reply(request.body.toByteArray())
            else -> OwnedMediaHttpServer.Reply(byteArrayOf(), 404)
        } }.use { server ->
            val raw = Source("owned-spider-api", "自有宿主ABI", "csp_FreedeskHostApiFixture", 3,
                spider = "https://example.org/owned-host-api.jar", siteConfig = JSONObject().put("ext", server.url).toString())
            assertNull(app.library.source(raw.id))
            val artifacts = RuntimeArtifacts(context)
            val bytes = inst.context.assets.open("owned-host-api-runtime.jar").use { it.readBytes() }
            val review = artifacts.stage(raw, bytes)
            assertTrue(review.plainExecutable)
            val source = raw.copy(runtimeSha256 = review.sha256, runtimeConfigDigest = raw.configDigest, runtimeApprovedAt = System.currentTimeMillis())
            app.library.saveSources(listOf(source))
            try {
                val result = JSONObject(app.sourceRuntime.call(source, "search", JSONObject().put("query", "自有请求").put("page", 1).put("_hostTrace", true)))
                val trace = JSONObject(File(context.filesDir, "source-runtime-phase.json").readText())
                assertEquals("operation-complete", trace.getString("phase")); assertEquals(result.getInt("sourceProcess"), trace.getInt("pid"))
                assertFalse(trace.toString().contains("自有请求")); assertFalse(trace.toString().contains(server.url))
                assertTrue(result.getBoolean("initApiBeforeInit")); assertNotEquals(android.os.Process.myPid(), result.getInt("sourceProcess"))
                assertEquals(1, result.getJSONArray("responses").getJSONObject(0).getInt("owned"))
                assertEquals("自有请求", result.getJSONArray("responses").getJSONObject(1).getString("keyword"))
                val post = server.requests.single { it.path == "/post" }
                assertEquals("POST", post.method); assertEquals("application/json", post.headers["content-type"]?.lowercase())
                assertEquals("GET", server.requests.single { it.path == "/json" }.method)
                val denied = runCatching { app.sourceRuntime.call(source, "player", JSONObject().put("url", "opaque").put("line", "owned")) }.exceptionOrNull()
                assertNotNull(denied)
                assertTrue(server.requests.none { it.path == "/page" })
                File(context.filesDir, "spider-api-injection.json").writeText(result.put("status", "passed")
                    .put("webTaskNeedsExistingSourceOptIn", true).put("thirdPartyExecuted", false).toString(2))
            } finally { app.sourceRuntime.reset(); app.library.deleteSource(source.id); artifacts.file(source.runtimeSha256).delete() }
        }
    }

    @Test fun multiReqFormsErrorsAndCrossOriginRedirectsUseHostPolicy() = runBlocking<Unit> {
        OwnedMediaHttpServer { OwnedMediaHttpServer.Reply("foreign".toByteArray()) }.use { foreign ->
            OwnedMediaHttpServer { request -> when (request.path) {
                "/redirect" -> OwnedMediaHttpServer.Reply(byteArrayOf(), 302, mapOf("Location" to foreign.url + "/target"))
                "/form" -> OwnedMediaHttpServer.Reply(request.body.toByteArray())
                else -> OwnedMediaHttpServer.Reply(byteArrayOf(), 503)
            } }.use { local ->
                val requests = org.json.JSONArray().put(JSONObject().put("url", local.url + "/redirect").put("headers", JSONObject().put("Authorization", "Bearer dummy-host-api").put("Cookie", "dummy=host-api")))
                    .put(JSONObject().put("url", local.url + "/form").put("method", "POST").put("postType", "form").put("data", JSONObject().put("q", "a b&c")))
                    .put(JSONObject().put("url", local.url + "/error"))
                val result = org.json.JSONArray(withContext(Dispatchers.Default) { SpiderApi().multiReq(JsonParser.parseString(requests.toString()).asJsonArray) })
                assertEquals("foreign", result.getString(0)); assertEquals("q=a+b%26c", result.getString(1)); assertEquals("", result.getString(2))
                assertNull(foreign.requests.single().headers["authorization"]); assertNull(foreign.requests.single().headers["cookie"])
                assertEquals("Bearer dummy-host-api", local.requests.single { it.path == "/redirect" }.headers["authorization"])
                val tooMany = com.google.gson.JsonArray().apply { repeat(17) { add(com.google.gson.JsonObject()) } }
                assertTrue(runCatching { SpiderApi().multiReq(tooMany) }.isFailure)
                File(context.filesDir, "spider-api-http.json").writeText(JSONObject().put("status", "passed").put("orderAndFormEncoding", true)
                    .put("perRequestFailureIsEmptyString", true).put("crossOriginDropsPrivateHeaders", true).put("dummyCredentialsOnly", true).toString(2))
            }
        }
    }

    @Test fun legacyWebTokenBecomesOptInWebTaskAndRejectsMalformedTokens() {
        val page = "http://127.0.0.1:23456/page?title=自有&n=1"
        val token = SpiderApi().webParse(page, "flag&a=1")
        val normal = JSONObject(spiderApiWebTask(JSONObject().put("url", token).put("parse", 0).toString()))
        assertEquals(CatalogParser.httpUrl(page), normal.getString("url")); assertEquals(1, normal.getInt("parse")); assertEquals(0, normal.getInt("jx"))
        val malformed = listOf("proxy://go=SuperParse&url=bad!", "$token&url=another", "proxy://go=SuperParse&url=" + java.util.Base64.getUrlEncoder().encodeToString("file:///private".toByteArray()))
        malformed.forEach { assertTrue(runCatching { spiderApiWebTask(JSONObject().put("url", it).toString()) }.isFailure) }
        File(context.filesDir, "spider-api-web-task.json").writeText(JSONObject().put("status", "passed").put("legacyTokenNormalizesToWebTask", true)
            .put("nonHttpAndDuplicateParametersRejected", true).put("webExecuted", false).toString(2))
    }
}
