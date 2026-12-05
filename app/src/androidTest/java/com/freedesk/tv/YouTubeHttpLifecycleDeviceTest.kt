package com.freedesk.tv

import android.os.StrictMode
import androidx.test.platform.app.InstrumentationRegistry
import com.freedesk.tv.youtube.*
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.TimeUnit

class YouTubeHttpLifecycleDeviceTest {
    @Test fun closingClientDrainsHttp2BodyReleasedAfterCancellation() = runBlocking<Unit> {
        val inst = InstrumentationRegistry.getInstrumentation()
        assumeTrue(InstrumentationRegistry.getArguments().getString("youtubeSignedPlaybackProbe") == "true")
        val client = youtubeSuggestionsHttp()
        val proof = JSONObject().put("status", "running").put("credentialsUsed", false)
        val file = File(inst.targetContext.filesDir, "youtube-http-active-lifecycle-740.json")
        var response: okhttp3.Response? = null
        try {
            response = client.newCall(youtubeSuggestionsRequest("NASA")).execute()
            assertTrue(response.isSuccessful)
            assertEquals("This regression needs an actual HTTP/2 response", okhttp3.Protocol.HTTP_2, response.protocol)
            assertTrue("Response must still own an active connection", client.connectionPool.connectionCount() > client.connectionPool.idleConnectionCount())
            inst.runOnMainSync { closeYouTubeHttp(client) }
            Thread.sleep(200)
            response.close(); response = null
            assertTrue("Delayed body release did not finish HTTP cleanup", client.dispatcher.executorService.awaitTermination(10, TimeUnit.SECONDS))
            assertEquals(0, client.connectionPool.connectionCount())
            proof.put("http2BodyHeldAcrossClose", true).put("bodyReleasedAfterMs", 200)
                .put("executorTerminated", true).put("remainingConnections", 0).put("status", "passed")
        } catch (failure: Throwable) {
            proof.put("status", "failed").put("failureType", failure.javaClass.simpleName)
            throw failure
        } finally { response?.close(); closeYouTubeHttp(client); file.writeText(proof.toString(2)) }
    }

    @Test fun closingWarmTlsClientFromMainEvictsConnectionsAndStopsOwnedExecutor() = runBlocking<Unit> {
        val inst = InstrumentationRegistry.getInstrumentation()
        assumeTrue(InstrumentationRegistry.getArguments().getString("youtubeSignedPlaybackProbe") == "true")
        val client = youtubeSuggestionsHttp()
        val proof = JSONObject().put("status", "running").put("credentialsUsed", false)
        val file = File(inst.targetContext.filesDir, "youtube-http-lifecycle-740.json")
        try {
            val suggestions = loadYouTubeSuggestions(client.newCall(youtubeSuggestionsRequest("NASA")), "NASA")
            assertTrue("Fixed anonymous TLS request returned no usable suggestions", suggestions.isNotEmpty())
            assertTrue("Test must warm an actual idle TLS connection", client.connectionPool.idleConnectionCount() > 0)
            proof.put("warmTlsIdleConnection", true)
            inst.runOnMainSync {
                val oldPolicy = StrictMode.getThreadPolicy()
                try {
                    StrictMode.setThreadPolicy(StrictMode.ThreadPolicy.Builder().detectNetwork().penaltyDeathOnNetwork().build())
                    closeYouTubeHttp(client)
                } finally { StrictMode.setThreadPolicy(oldPolicy) }
            }
            assertTrue("Owned HTTP executor was not released", client.dispatcher.executorService.awaitTermination(10, TimeUnit.SECONDS))
            assertEquals(0, client.connectionPool.connectionCount())
            inst.runOnMainSync { closeYouTubeHttp(client) }
            proof.put("mainThreadCloseReturned", true).put("executorTerminated", true)
                .put("remainingConnections", 0).put("repeatedCloseSafe", true).put("status", "passed")
        } catch (failure: Throwable) {
            proof.put("status", "failed").put("failureType", failure.javaClass.simpleName)
            throw failure
        } finally { closeYouTubeHttp(client); file.writeText(proof.toString(2)) }
    }
}
