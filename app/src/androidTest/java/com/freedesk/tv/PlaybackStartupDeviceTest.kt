package com.freedesk.tv

import android.content.ComponentName
import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import androidx.activity.compose.setContent
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.session.MediaController
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionToken
import androidx.media3.ui.PlayerView
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.util.concurrent.TimeUnit

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class PlaybackStartupDeviceTest {
    @Test fun actualServiceRendersOwnedHttpVideoAndRecordsFirstFrameAcrossTenSwitches() = runBlocking<Unit> {
        val inst=InstrumentationRegistry.getInstrumentation(); val context=inst.targetContext
        val app=context.applicationContext as FreedeskApplication
        val file=withContext(Dispatchers.Default) { ownedVideoFixture(context) }; val bytes=file.readBytes()
        val sourceId="owned-startup-video-source"; val samples=JSONArray()
        val activity=inst.startActivitySync(Intent(context,MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
        val future=withContext(Dispatchers.Main) { MediaController.Builder(context,SessionToken(context,ComponentName(context,PlaybackService::class.java))).buildAsync() }
        val controller=withContext(Dispatchers.IO) { future.get(10,TimeUnit.SECONDS) }
        suspend fun stats(): Bundle {
            val result=withContext(Dispatchers.Main) { controller.sendCustomCommand(SessionCommand(PLAYBACK_DIAGNOSTICS,Bundle.EMPTY),Bundle.EMPTY) }
            return withContext(Dispatchers.IO) { result.get(5,TimeUnit.SECONDS) }.extras
        }
        try {
            withContext(Dispatchers.Main) { activity.setContent { AndroidView(factory={ PlayerView(it).apply { player=controller; useController=false } }) } }
            OwnedMediaHttpServer(80) { req -> if(req.path.startsWith("/metadata")) OwnedMediaHttpServer.Reply("owned".toByteArray())
                else OwnedMediaHttpServer.Reply(bytes,headers=mapOf("Content-Type" to "video/mp4")) }.use { server ->
                val source=Source(sourceId,"自有首帧样本","${server.url}/metadata",1,headers=mapOf("X-Owned" to "startup"))
                app.library.saveSources(listOf(source))
                repeat(10) { index ->
                    // This is the real directory client, warming the pool used by the real PlaybackService.
                    CatalogRepository().fetchBytes("${server.url}/metadata-$index")
                    val media=Media("owned-startup-$index",sourceId,"$index","自有首帧视频")
                    val item=playbackItem(media,Episode("自有片段","${server.url}/video-$index.mp4"))
                    val start=SystemClock.elapsedRealtime()
                    withContext(Dispatchers.Main) { controller.setMediaItem(item); controller.prepare(); controller.play() }
                    var observed=Bundle()
                    withTimeout(12_000) { while(true) {
                        observed=stats()
                        if(observed.getString("firstFrameMediaId")==item.mediaId && observed.getLong("firstFrameElapsedRealtimeMs")>=start && observed.getInt("surfaceWidth")>0) break
                        withContext(Dispatchers.Main) { controller.playerError }?.let { throw it }; delay(30)
                    } }
                    val elapsed=observed.getLong("firstFrameElapsedRealtimeMs")-start
                    val size=withContext(Dispatchers.Main) { controller.videoSize }
                    assertEquals(320,size.width); assertEquals(180,size.height)
                    assertTrue("Unexpected first frame time $elapsed",elapsed>=0)
                    samples.put(elapsed); delay(250)
                    assertTrue(stats().getLong("nativePositionMs")>0)
                }
                assertTrue(server.requests.filter { it.path.endsWith(".mp4") }.all { it.headers["x-owned"]=="startup" })
                inst.uiAutomation.takeScreenshot()?.let { bitmap -> File(context.filesDir,"playback-owned-first-frame.png").outputStream().use { bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG,100,it) }; bitmap.recycle() }
                val sorted=(0 until samples.length()).map { samples.getLong(it) }.sorted(); val p95=sorted[(kotlin.math.ceil(sorted.size*0.95).toInt()-1).coerceAtLeast(0)]
                File(context.filesDir,"playback-startup.json").writeText(JSONObject().put("status","passed").put("samplesMs",samples)
                    .put("sampleCount",10).put("p95Ms",p95).put("p95TargetMs",2500).put("p95TargetMet",p95<=2500)
                    .put("actualPlaybackService",true).put("frameSource","Media3 onRenderedFirstFrame callback")
                    .put("videoWidth",320).put("videoHeight",180).put("connections",server.connections.get())
                    .put("setupDelayPerConnectionMs",80).put("thirdPartyCodeExecuted",false)
                    .put("scope","Owned HTTP/1.1 loopback on Huawei; ten sequential switches, not 100-switch or public-source acceptance.").toString(2))
                assertTrue("Controlled first-frame P95 $p95 exceeds 2500ms",p95<=2500)
            }
        } finally {
            withContext(Dispatchers.Main) { controller.pause(); controller.stop(); controller.clearMediaItems(); controller.release(); activity.finish() }
            app.library.deleteSource(sourceId); repeat(10) { app.library.deleteHistory("owned-startup-$it") }; file.delete()
        }
    }
}
