package com.freedesk.tv

import android.net.Uri
import android.os.SystemClock
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class PlaybackHttpDeviceTest {
    private fun read(factory: DataSource.Factory, url: String, start: Long=0, length: Long=androidx.media3.common.C.LENGTH_UNSET.toLong(), post: Boolean=false): ByteArray {
        val source=factory.createDataSource()
        try {
            source.open(DataSpec.Builder().setUri(Uri.parse(url)).setPosition(start).setLength(length).apply {
                if(post) { setHttpMethod(DataSpec.HTTP_METHOD_POST); setHttpBody("owned-private-body".toByteArray()) }
            }.build())
            val bytes=ByteArrayOutputStream(); val buffer=ByteArray(8192)
            while(true) { val n=source.read(buffer,0,buffer.size); if(n<0) break; bytes.write(buffer,0,n) }
            return bytes.toByteArray()
        } finally { source.close() }
    }
    private fun proof(name: String, fields: JSONObject) {
        File(InstrumentationRegistry.getInstrumentation().targetContext.filesDir,name).writeText(fields.put("status","passed").put("thirdPartyCodeExecuted",false).toString(2))
    }
    @Test fun continuousPlaybackReadOutlivesCatalogTwentyFiveSecondTimeout() {
        val server=java.net.ServerSocket(0,2,java.net.InetAddress.getByName("127.0.0.1"))
        val worker=kotlin.concurrent.thread(isDaemon=true) { try { server.accept().use { socket ->
            val input=socket.getInputStream().bufferedReader(); while(!input.readLine().isNullOrEmpty()) { }
            val output=socket.getOutputStream(); output.write("HTTP/1.1 200 OK\r\nContent-Length: 28\r\nConnection: close\r\n\r\n".toByteArray())
            repeat(28) { if(it>0) Thread.sleep(1000); output.write(it); output.flush() }
        } } catch(_: Exception) { } }
        try {
            val url="http://127.0.0.1:${server.localPort}/owned-continuous"; val start=SystemClock.elapsedRealtime()
            val bytes=read(HostHttp.playbackFactory(url,emptyMap()),url); val elapsed=SystemClock.elapsedRealtime()-start
            assertArrayEquals(ByteArray(28) { it.toByte() },bytes); assertTrue(elapsed>=26_000)
            proof("playback-http-continuous.json",JSONObject().put("continuousReadPast25Seconds",true).put("elapsedMs",elapsed).put("bytes",bytes.size))
        } finally { server.close(); worker.join(2000) }
    }

    @Test fun redirectsAndAbsoluteChildrenKeepRangeWithoutLeakingPrivateHeadersOrBodies() = runBlocking<Unit> {
        val payload=ByteArray(100) { it.toByte() }
        var returnUrl=""
        OwnedMediaHttpServer { req -> if(req.path=="/return") OwnedMediaHttpServer.Reply(byteArrayOf(),302,mapOf("Location" to returnUrl)) else OwnedMediaHttpServer.Reply(payload) }.use { foreign ->
            OwnedMediaHttpServer { req -> when(req.path) {
                "/same" -> OwnedMediaHttpServer.Reply(byteArrayOf(),302,mapOf("Location" to "/data"))
                "/foreign" -> OwnedMediaHttpServer.Reply(byteArrayOf(),302,mapOf("Location" to "${foreign.url}/data"))
                "/roundtrip" -> OwnedMediaHttpServer.Reply(byteArrayOf(),302,mapOf("Location" to "${foreign.url}/return"))
                "/post" -> OwnedMediaHttpServer.Reply(byteArrayOf(),307,mapOf("Location" to "${foreign.url}/post"))
                "/loop" -> OwnedMediaHttpServer.Reply(byteArrayOf(),302,mapOf("Location" to "/loop"))
                else -> OwnedMediaHttpServer.Reply(payload,headers=mapOf("Set-Cookie" to "owned-response=1"))
            } }.use { home -> withContext(Dispatchers.IO) {
                returnUrl="${home.url}/returned"
                val private=mapOf("Authorization" to "Owned token","Cookie" to "owned-source=1","X-Private" to "owned-secret","Referer" to "${home.url}/","User-Agent" to "OwnedMediaTest")
                val factory=HostHttp.playbackFactory("${home.url}/root.m3u8",private)
                assertArrayEquals(payload.copyOfRange(10,20),read(factory,"${home.url}/same",10,10))
                assertEquals("owned-secret",home.requests.last().headers["x-private"])
                assertArrayEquals(payload.copyOfRange(10,20),read(factory,"${home.url}/foreign",10,10))
                assertArrayEquals(payload,read(factory,"${foreign.url}/absolute-child.aac"))
                assertArrayEquals(payload,read(factory,"${home.url}/roundtrip"))
                foreign.requests.forEach { req -> listOf("authorization","cookie","x-private").forEach { assertNull("Leaked $it",req.headers[it]) } }
                assertEquals("bytes=10-19",foreign.requests.first().headers["range"])
                assertEquals("OwnedMediaTest",foreign.requests.first().headers["user-agent"])
                assertNull(home.requests.last { it.path=="/returned" }.headers["x-private"])
                val before=foreign.requests.size
                assertTrue(runCatching { read(factory,"${home.url}/post",post=true) }.isFailure)
                assertEquals(before,foreign.requests.size)
                assertTrue(runCatching { read(factory,"${home.url}/loop") }.isFailure)
                assertEquals(11,home.requests.count { it.path=="/loop" })
                assertArrayEquals(payload,read(HostHttp.playbackFactory("${home.url}/anonymous",emptyMap()),"${home.url}/anonymous"))
                assertNull(home.requests.last().headers["cookie"])
                val jobs=listOf("A","B").map { id -> async(Dispatchers.IO) {
                    read(HostHttp.playbackFactory("${home.url}/$id",mapOf("X-Private" to id)),"${home.url}/$id")
                } }; jobs.awaitAll()
                listOf("A","B").forEach { id -> assertEquals(id,home.requests.single { it.path=="/$id" }.headers["x-private"]) }
                proof("playback-http-policy.json",JSONObject().put("sameOriginHeadersAndRangePreserved",true)
                    .put("foreignRedirectAndAbsoluteChildStripPrivateHeaders",true).put("roundtripDoesNotResurrectHeaders",true)
                    .put("foreignPostRejectedBeforeSending",true).put("redirectLoopBounded",true)
                    .put("responseCookiesNotStored",true).put("parallelSourceHeadersIsolated",true))
            } }
        }
    }

    @Test fun directoryAndSegmentRequestsReusePoolAndMeasureAvoidedConnectionSetup() = runBlocking<Unit> {
        val results=JSONArray()
        for (round in 1..5) for(shared in listOf(false,true)) {
            OwnedMediaHttpServer(180) { OwnedMediaHttpServer.Reply(ByteArray(32768) { 42 }) }.use { server ->
                CatalogRepository().fetchBytes("${server.url}/metadata",limit=65536)
                val factory=if(shared) HostHttp.playbackFactory("${server.url}/root.m3u8",emptyMap()) else DefaultHttpDataSource.Factory()
                val start=SystemClock.elapsedRealtime()
                withContext(Dispatchers.IO) { repeat(4) { assertEquals(32768,read(factory,"${server.url}/segment$it").size) } }
                val elapsed=SystemClock.elapsedRealtime()-start
                if(shared) assertEquals(1,server.connections.get()) else assertTrue(server.connections.get()>=2)
                assertEquals(5,server.requests.size)
                results.put(JSONObject().put("round",round).put("sharedPool",shared).put("mediaReadMs",elapsed).put("connections",server.connections.get()))
            }
        }
        proof("playback-http-pool.json",JSONObject().put("samples",results).put("setupDelayPerConnectionMs",180)
            .put("scope","Owned HTTP/1.1 loopback metadata plus four segment reads; measures connection setup, not public video startup.")
            .put("publicSourceSpeedMeasured",false))
    }
}
