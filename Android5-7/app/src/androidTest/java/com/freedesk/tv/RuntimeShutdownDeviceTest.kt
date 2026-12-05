package com.freedesk.tv

import android.content.*
import android.os.*
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.TimeUnit

class RuntimeShutdownDeviceTest {
    @Test fun blockedDestroyHasDeadlineMusicSurvivesAndSourceRebinds() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val app = context.applicationContext as FreedeskApplication
        app.sourceRuntime.reset(); delay(500)
        val raw = Source("owned-shutdown", "自有退出验证", "csp_FreedeskFixture", 3, spider = "https://example.org/owned.jar",
            siteConfig = JSONObject().put("ext", JSONObject().put("stream", "https://example.org/unused").put("hangDestroy", true)).toString())
        val artifacts = RuntimeArtifacts(context)
        val bytes = instrumentation.context.assets.open("owned-runtime.jar").use { it.readBytes() }
        val inspection = artifacts.stage(raw, bytes)
        val source = raw.copy(runtimeSha256 = inspection.sha256, runtimeConfigDigest = raw.configDigest, runtimeApprovedAt = System.currentTimeMillis())
        app.library.saveSources(listOf(source))
        val reply = CompletableDeferred<String>()
        val remote = CompletableDeferred<Messenger>()
        val replies = Messenger(Handler(Looper.getMainLooper()) { message ->
            val error = message.data.getString("error").orEmpty()
            if (error.isBlank()) reply.complete(message.data.getString("result").orEmpty()) else reply.completeExceptionally(AssertionError("Owned source shutdown setup failed"))
            true
        })
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, service: IBinder?) { remote.complete(Messenger(service)) }
            override fun onServiceDisconnected(name: ComponentName?) { }
        }
        var bound = false
        var controller: MediaController? = null
        try {
            withContext(Dispatchers.Main) { bound = context.bindService(Intent(context, SourceRuntimeService::class.java), connection, Context.BIND_AUTO_CREATE) }
            assertTrue(bound)
            val messenger = withTimeout(10_000) { remote.await() }
            messenger.send(Message.obtain(null, SourceRuntimeService.CALL, 1, 0).apply {
                replyTo = replies
                data = Bundle().apply { putString("source", source.json().toString()); putString("operation", "home"); putString("args", "{}") }
            })
            val pid = JSONObject(withTimeout(10_000) { reply.await() }).getJSONArray("list").getJSONObject(0).getString("vod_remarks").toInt()
            assertNotEquals(Process.myPid(), pid)
            val future = withContext(Dispatchers.Main) { MediaController.Builder(context, SessionToken(context, ComponentName(context, PlaybackService::class.java))).buildAsync() }
            val player = withContext(Dispatchers.IO) { future.get(15, TimeUnit.SECONDS) }; controller = player
            val url = android.net.Uri.fromFile(java.io.File(context.filesDir, "queue-test.wav")).toString()
            val media = Media("owned-shutdown-music", "local", url, "原创退出验证音乐", domain = "music", lines = listOf(PlayLine("自有", listOf(Episode("原创", url)))))
            withContext(Dispatchers.Main) { player.setMediaItem(playbackItem(media, media.lines.first().episodes.first(), "自有")); player.prepare(); player.play() }
            withTimeout(10_000) { while (!withContext(Dispatchers.Main) { player.isPlaying && player.currentPosition > 100 }) delay(50) }
            val before = withContext(Dispatchers.Main) { player.currentPosition }
            val started = SystemClock.elapsedRealtime()
            withContext(Dispatchers.Main) { context.unbindService(connection); bound = false }
            withTimeout(8000) { while (java.io.File("/proc/$pid").exists()) delay(50) }
            val elapsed = SystemClock.elapsedRealtime() - started
            assertTrue("Destroy deadline should be exercised", elapsed >= 2500)
            assertTrue("Destroy must terminate within deadline tolerance", elapsed < 6000)
            withContext(Dispatchers.Main) { assertTrue(player.isPlaying); assertTrue(player.currentPosition > before + 1000); assertNull(player.playerError) }
            val nextRaw = source.copy(siteConfig = JSONObject().put("ext", JSONObject().put("stream", "https://example.org/unused")).toString())
            val next = nextRaw.copy(runtimeConfigDigest = nextRaw.configDigest)
            app.library.saveSources(listOf(next))
            val rebound = CatalogRepository(context).page(next).media.single().remark.toInt()
            assertNotEquals(pid, rebound)
            withContext(Dispatchers.Main) { assertTrue(player.isPlaying) }
            java.io.File(context.filesDir, "runtime-shutdown-verification.json").writeText(JSONObject().put("status", "passed")
                .put("ownedFixtureOnly", true).put("blockedDestroyTerminatedMs", elapsed).put("mainMusicContinues", true)
                .put("sourceRebinds", true).put("externalPackagesExecuted", 0).toString(2))
        } finally {
            if (bound) withContext(Dispatchers.Main) { context.unbindService(connection) }
            withContext(Dispatchers.Main) { controller?.pause(); controller?.clearMediaItems(); controller?.release() }
            app.sourceRuntime.reset(); app.library.deleteSource(source.id); app.library.deleteHistory("owned-shutdown-music"); artifacts.file(source.runtimeSha256).delete()
        }
    }
}
