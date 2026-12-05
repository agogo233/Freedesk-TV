package com.freedesk.compatlab

import androidx.test.platform.app.InstrumentationRegistry
import com.freedesk.tv.OwnedMediaHttpServer
import com.github.catvod.crawler.Spider
import com.github.catvod.crawler.SpiderApi
import com.google.gson.JsonParser
import dalvik.system.DexClassLoader
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File

class SharedHostApiDeviceTest {
    @Test fun ownedJavaDexReceivesSharedApiAndPerformsOrderedUnicodeRequests() {
        val inst = InstrumentationRegistry.getInstrumentation(); val context = inst.targetContext
        OwnedMediaHttpServer { request -> OwnedMediaHttpServer.Reply(
            if (request.path == "/json") """{"owned":1}""".toByteArray() else request.body.toByteArray()) }.use { server ->
            val previousPort = com.github.catvod.Proxy.getPort()
            val archive = File.createTempFile("owned-shared-api-", ".jar", context.codeCacheDir)
            try {
                archive.outputStream().use { output ->
                    check(archive.setReadOnly())
                    inst.context.assets.open("owned-host-api-runtime.jar").use { it.copyTo(output) }
                }
                com.github.catvod.Proxy.set(java.net.URI(server.url).port)
                val loader = DexClassLoader(archive.absolutePath, context.codeCacheDir.absolutePath, null, context.classLoader)
                val spider = loader.loadClass("com.github.catvod.spider.FreedeskHostApiFixture").getDeclaredConstructor().newInstance() as Spider
                assertSame(loader, spider.javaClass.classLoader)
                spider.initApi(SpiderApi(context)); spider.init(context, server.url)
                val result = JSONObject(spider.searchContent("自有宿主验证", false, "1"))
                assertTrue(result.getBoolean("initApiBeforeInit"))
                assertEquals(1, result.getJSONArray("responses").getJSONObject(0).getInt("owned"))
                assertEquals("自有宿主验证", result.getJSONArray("responses").getJSONObject(1).getString("keyword"))
                for (name in listOf("com.freedesk.tv.CatalogRepository", "com.freedesk.tv.LibraryStore", "com.freedesk.tv.FreedeskApplication")) {
                    assertTrue("Business dependency leaked: $name", runCatching { context.classLoader.loadClass(name) }.exceptionOrNull() is ClassNotFoundException)
                }
                File(context.filesDir, "shared-host-api.json").writeText(JSONObject().put("status", "passed")
                    .put("ownedDexInitApiBeforeInit", true).put("actualOrderedUnicodeHttp", true)
                    .put("mainBusinessClassesAbsent", true).put("thirdPartyCodeExecuted", false).toString(2))
            } finally { archive.delete(); com.github.catvod.Proxy.set(previousPort) }
        }
    }

    @Test fun sharedTransportBoundsFailuresAndDoesNotForwardDummyCredentialsOrPostBodyAcrossOrigins() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        OwnedMediaHttpServer { OwnedMediaHttpServer.Reply("foreign".toByteArray()) }.use { foreign ->
            OwnedMediaHttpServer { request -> when (request.path) {
                "/redirect" -> OwnedMediaHttpServer.Reply(byteArrayOf(), 302, mapOf("Location" to foreign.url + "/allowed"))
                "/post-redirect" -> OwnedMediaHttpServer.Reply(byteArrayOf(), 307, mapOf("Location" to foreign.url + "/blocked"))
                "/form" -> OwnedMediaHttpServer.Reply(request.body.toByteArray())
                "/large" -> OwnedMediaHttpServer.Reply(ByteArray(256 * 1024 + 1) { 65 })
                else -> OwnedMediaHttpServer.Reply(byteArrayOf(), 503)
            } }.use { local ->
                val requests = JSONArray()
                    .put(JSONObject().put("url", local.url + "/redirect").put("headers", JSONObject().put("Authorization", "Bearer dummy-lab").put("Cookie", "dummy=lab")))
                    .put(JSONObject().put("url", local.url + "/form").put("method", "POST").put("postType", "form").put("data", JSONObject().put("q", "a b&中文")))
                    .put(JSONObject().put("url", local.url + "/post-redirect").put("method", "POST").put("data", "dummy-body"))
                    .put(JSONObject().put("url", local.url + "/large"))
                val result = JSONArray(SpiderApi(context).multiReq(JsonParser.parseString(requests.toString()).asJsonArray))
                assertEquals("foreign", result.getString(0))
                assertEquals("q=a+b%26%E4%B8%AD%E6%96%87", result.getString(1))
                assertEquals("", result.getString(2)); assertEquals("", result.getString(3))
                assertEquals(1, foreign.requests.size)
                assertNull(foreign.requests.single().headers["authorization"])
                assertNull(foreign.requests.single().headers["cookie"])
                assertEquals("Bearer dummy-lab", local.requests.single { it.path == "/redirect" }.headers["authorization"])
                File(context.filesDir, "shared-host-transport.json").writeText(JSONObject().put("status", "passed")
                    .put("dummyCredentialsOnly", true).put("crossOriginPrivateHeadersDropped", true)
                    .put("crossOriginPostNotReplayed", true).put("oversizedResponseRejected", true).toString(2))
            }
        }
    }
}
