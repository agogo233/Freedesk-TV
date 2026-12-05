package com.freedesk.tv

import android.content.Intent
import android.os.SystemClock
import androidx.activity.compose.setContent
import androidx.compose.runtime.SideEffect
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicReference

class PerformanceCmsDeviceTest {
    @Test fun cmsFallbackCacheExpiryDigestEmptyAndHttpErrors() = runBlocking<Unit> {
        assumeTrue(InstrumentationRegistry.getArguments().getString("performanceCmsProbe") == "true")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val requests = CopyOnWriteArrayList<String>()
        val mode = AtomicReference("fallback")
        val valid = """{"list":[{"vod_id":"1","vod_name":"Owned"}],"page":1,"pagecount":1}"""
        val empty = """{"list":[],"page":1,"pagecount":1}"""
        val keys = mutableSetOf<String>()
        val prefs = context.getSharedPreferences("cms-capabilities", 0)
        val proof = JSONObject().put("status", "running").put("externalRequests", false)
        try {
            OwnedMediaHttpServer { request ->
                val ac = java.net.URI(request.path).rawQuery.orEmpty().split('&').firstOrNull { it.startsWith("ac=") }?.substringAfter('=').orEmpty()
                requests.add(ac)
                when {
                    mode.get() == "http" -> OwnedMediaHttpServer.Reply("owned failure".toByteArray(), 503)
                    mode.get() == "empty" -> OwnedMediaHttpServer.Reply(empty.toByteArray())
                    ac == "videolist" -> OwnedMediaHttpServer.Reply("<html>owned unsupported response</html>".toByteArray())
                    else -> OwnedMediaHttpServer.Reply(valid.toByteArray())
                }
            }.use { server ->
                val source = Source("owned-cms-" + java.util.UUID.randomUUID(), "Owned", server.url + "/cms", 0)
                fun key(value: Source): String = stableId(value.id, value.configDigest, "cms-strategy-v1").also { keys.add(it) }
                val cacheKey = key(source)
                assertEquals(1, CatalogRepository(context).page(source, category = "owned").media.size)
                assertEquals(listOf("videolist", "detail"), requests.toList())
                requests.clear()
                CatalogRepository(context).page(source, category = "owned")
                assertEquals(listOf("detail"), requests.toList())
                prefs.edit().putLong(cacheKey + "-time", System.currentTimeMillis() - 86_400_001).commit()
                requests.clear(); CatalogRepository(context).page(source, category = "owned")
                assertEquals(listOf("videolist", "detail"), requests.toList())
                val changed = source.copy(url = server.url + "/changed"); key(changed)
                requests.clear(); CatalogRepository(context).page(changed, category = "owned")
                assertEquals(listOf("videolist", "detail"), requests.toList())
                mode.set("empty"); requests.clear()
                assertTrue(CatalogRepository(context).page(source, category = "owned").media.isEmpty())
                assertEquals(1, requests.size)
                mode.set("http"); requests.clear()
                try { CatalogRepository(context).page(source, category = "owned"); fail("HTTP failure expected") }
                catch (failure: IllegalArgumentException) { assertEquals("接口返回 HTTP 503", failure.message) }
                assertEquals(1, requests.size)
                proof.put("status", "passed").put("fallbackOnce", true).put("cacheAcrossRepositoryInstances", true)
                    .put("expiryAndDigestIsolation", true).put("emptyAndHttpDoNotFallback", true)
            }
        } finally {
            val edit = prefs.edit(); keys.forEach { edit.remove(it).remove(it + "-time") }; edit.commit()
            proof.put("ownedCacheRemoved", true)
            File(context.filesDir, "cms-performance-748.json").writeText(proof.toString(2))
        }
    }

    @Test fun displayFileLockDoesNotBlockComposition() = runBlocking<Unit> {
        assumeTrue(InstrumentationRegistry.getArguments().getString("performanceCmsProbe") == "true")
        val inst = InstrumentationRegistry.getInstrumentation(); val context = inst.targetContext
        val held = CountDownLatch(1); val release = CountDownLatch(1)
        val holder = Thread { synchronized(DisplaySettingsStore) { held.countDown(); release.await(8, TimeUnit.SECONDS) } }.apply { start() }
        assertTrue(held.await(2, TimeUnit.SECONDS))
        val observed = AtomicReference("not-composed")
        val activity = inst.startActivitySync(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
        val proof = JSONObject().put("status", "running")
        try {
            val started = SystemClock.elapsedRealtime()
            inst.runOnMainSync { activity.setContent {
                val display = rememberTvDisplay()
                SideEffect { observed.set(if (display == null) "loading" else "loaded") }
                androidx.tv.material3.Text(if (display == null) "读取测试" else "读取完成")
            } }
            withTimeout(2000) { while(observed.get() == "not-composed") delay(20) }
            assertEquals("loading", observed.get())
            val responsive = SystemClock.elapsedRealtime() - started
            release.countDown()
            withTimeout(5000) { while(observed.get() != "loaded") delay(20) }
            proof.put("status", "passed").put("compositionWhileLockHeld", true).put("settingsLoadedAfterRelease", true).put("readyMs", responsive)
        } finally {
            release.countDown(); holder.join(1000)
            inst.runOnMainSync { activity.finish() }
            File(context.filesDir, "display-lock-performance-748.json").writeText(proof.toString(2))
        }
    }
}
