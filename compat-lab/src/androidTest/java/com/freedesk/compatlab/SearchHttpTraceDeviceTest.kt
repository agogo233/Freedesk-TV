package com.freedesk.compatlab

import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.TimeUnit

class SearchHttpTraceDeviceTest {
    @Test fun cachedNetworkClockIsObservedWithoutChangingSystemTime() {
        val value = LabClock.observe()
        assertFalse(value.getBoolean("systemTimeChanged")); assertTrue(value.getLong("elapsedRealtimeMs") > 0)
        if (value.optBoolean("cachedNetworkClockAvailable")) assertTrue(value.getLong("deviceMinusNetworkLowerMs") <= value.getLong("deviceMinusNetworkUpperMs"))
        proof("clock", value)
    }
    private fun proof(name: String, json: JSONObject) {
        val context = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().targetContext
        java.io.File(context.filesDir, "owned-http-trace-$name.json").writeText(json.put("status", "passed").put("thirdPartyCodeExecuted", false).toString(2))
    }
    private fun withServer(body: String, status: Int = 200, run: (String) -> Unit) {
        val server = ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))
        val worker = kotlin.concurrent.thread(isDaemon = true) {
            while (!server.isClosed) try { server.accept().use { socket ->
                val input = socket.getInputStream().bufferedReader()
                while (!input.readLine().isNullOrEmpty()) { }
                val bytes = body.toByteArray(Charsets.UTF_8)
                socket.getOutputStream().apply {
                    write("HTTP/1.1 $status Owned\r\nDate: Wed, 21 Oct 2015 07:28:00 GMT\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n".toByteArray())
                    write(bytes); flush()
                }
            } } catch (_: Exception) { }
        }
        try { run("http://127.0.0.1:${server.localPort}") } finally { server.close(); worker.join(1000) }
    }
    @Test fun observationPreservesResponseAndClientSettingsWithoutRetainingPayloadQueryOrHeaders() {
        for (body in listOf("[]", """[{"title":"private-payload"}]""", """{"list":[{},{}],"secret":"private-payload"}""")) withServer(body) { base ->
            var persisted = ""
            val trace = SearchHttpTrace("127.0.0.1", "/search") { persisted = it.toString() }
            val original = OkHttpClient.Builder().callTimeout(3, TimeUnit.SECONDS).addInterceptor { chain ->
                chain.proceed(chain.request().newBuilder().header("Cookie", "private-cookie").build())
            }.build()
            val builder = original.newBuilder(); builder.interceptors().add(0, trace)
            val observed = builder.build()
            assertSame(original.connectionPool, observed.connectionPool); assertSame(original.dns, observed.dns)
            assertEquals(original.callTimeoutMillis, observed.callTimeoutMillis)
            observed.newCall(Request.Builder().url("$base/search?token=private-query").build()).execute().use { response ->
                assertEquals(200, response.code); assertEquals(body, response.body!!.string())
            }
            val event = trace.snapshot().getJSONArray("events").getJSONObject(0)
            assertEquals(200, event.getInt("status")); assertTrue(event.getBoolean("previewComplete"))
            assertTrue(event.has("serverEpochMs")); assertTrue(event.has("deviceMinusServerMs"))
            if (body.startsWith('[')) assertEquals(if (body == "[]") 0 else 1, event.getInt("arrayCount"))
            else assertEquals(2, event.getInt("listCount"))
            for (private in listOf("private-payload", "private-query", "private-cookie", base, "/search", "token")) assertFalse(persisted.contains(private))
        }
        proof("response", JSONObject().put("responsePreserved", true).put("clientSettingsPreserved", true).put("privateFieldsAbsent", true).put("bodyCases", 3))
    }
    @Test fun previewIsBoundedFailuresAreTypedAndNonTargetCallsAreExcluded() {
        val large = "[\"" + "x".repeat(SearchHttpTrace.MAX_PREVIEW + 50) + "\"]"
        withServer(large, 403) { base ->
            val trace = SearchHttpTrace("127.0.0.1", "/search") { }
            val client = OkHttpClient.Builder().addInterceptor(trace).build()
            client.newCall(Request.Builder().url("$base/search").build()).execute().use { response -> assertEquals(403, response.code); assertEquals(large, response.body!!.string()) }
            val event = trace.snapshot().getJSONArray("events").getJSONObject(0)
            assertEquals("truncated", event.getString("shape")); assertEquals(SearchHttpTrace.MAX_PREVIEW + 1, event.getInt("previewBytes"))
            assertFalse(event.getBoolean("previewComplete")); assertEquals(403, event.getInt("status"))
            client.newCall(Request.Builder().url("$base/other?secret=unobserved").build()).execute().close()
            assertEquals(1, trace.snapshot().getInt("excludedCalls")); assertEquals(1, trace.snapshot().getJSONArray("events").length())
        }
        val reserved = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")); val port = reserved.localPort; reserved.close()
        val trace = SearchHttpTrace("127.0.0.1", "/search") { }
        val client = OkHttpClient.Builder().connectTimeout(200, TimeUnit.MILLISECONDS).callTimeout(500, TimeUnit.MILLISECONDS).addInterceptor(trace).build()
        assertTrue(runCatching { client.newCall(Request.Builder().url("http://127.0.0.1:$port/search?secret=hidden").build()).execute().close() }.isFailure)
        assertTrue(trace.snapshot().getJSONArray("events").getJSONObject(0).has("failureType"))
        assertFalse(trace.snapshot().toString().contains("hidden"))
        proof("bounds", JSONObject().put("previewLimit", SearchHttpTrace.MAX_PREVIEW).put("responsePreserved", true).put("networkFailureTyped", true).put("nonTargetExcluded", true))
    }
}
