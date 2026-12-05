package com.freedesk.tv

import android.content.ComponentName
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.net.HttpURLConnection
import java.net.URI
import java.util.concurrent.TimeUnit

class RuntimeProxyDeviceTest {
    @Test fun encryptedHlsNestedPlaylistKeySegmentsPlaybackAndRelease() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val app = context.applicationContext as FreedeskApplication
        val repository = CatalogRepository(context)
        val artifacts = RuntimeArtifacts(context)
        val key = ByteArray(16) { (it + 1).toByte() }
        val cipher = javax.crypto.Cipher.getInstance("AES/CBC/PKCS5Padding").apply {
            init(javax.crypto.Cipher.ENCRYPT_MODE, javax.crypto.spec.SecretKeySpec(key, "AES"), javax.crypto.spec.IvParameterSpec(ByteArray(16)))
        }
        val aac = withContext(Dispatchers.Default) { LiveWindowDeviceTest().originalAac() }
        val files = mapOf("master.m3u8" to "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=40000,CODECS=\"mp4a.40.2\"\nnested/list.m3u8\n".toByteArray(),
            "list.m3u8" to ("#EXTM3U\n#EXT-X-TARGETDURATION:2\n#EXT-X-MEDIA-SEQUENCE:0\n#EXT-X-KEY:METHOD=AES-128,URI=\"/proxy?id=opaque-one&url=https%3A%2F%2Fexample.org%2Fhls%2Fkey.bin\",IV=0x00000000000000000000000000000000\n" +
                (0..5).joinToString("") { "#EXTINF:1.05,\n../segment.aac\n" } + "#EXT-X-ENDLIST\n").toByteArray(),
            "key.bin" to key, "segment.aac" to cipher.doFinal(aac))
        files.forEach { (name, bytes) -> java.io.File(context.filesDir, "proxy-hls-$name").writeBytes(bytes) }
        val future = withContext(Dispatchers.Main) { MediaController.Builder(context, SessionToken(context, ComponentName(context, PlaybackService::class.java))).buildAsync() }
        val player = withContext(Dispatchers.IO) { future.get(15, TimeUnit.SECONDS) }
        suspend fun awaitHls(label: String, condition: () -> Boolean) {
            try { waitFor(condition) }
            catch (failure: TimeoutCancellationException) {
                val info = withContext(Dispatchers.Main) { "state=${player.playbackState},position=${player.currentPosition},count=${player.mediaItemCount},error=${player.playerError?.errorCodeName},causes=" +
                    generateSequence<Throwable>(player.playerError) { it.cause }.map { it.javaClass.simpleName }.joinToString(",") }
                throw AssertionError("HLS $label: $info", failure)
            }
        }
        suspend fun read(url: String): Pair<Int, ByteArray> = withContext(Dispatchers.IO) {
            val conn = URI(url).toURL().openConnection() as HttpURLConnection
            conn.connectTimeout = 5000; conn.readTimeout = 5000
            conn.setRequestProperty("User-Agent", "owned-dex-fixture")
            conn.setRequestProperty("Cookie", "owned-proxy=1"); conn.setRequestProperty("Authorization", "Bearer owned-proxy")
            try { conn.responseCode.let { it to if (it == 200) conn.inputStream.use { stream -> stream.readBytes() } else byteArrayOf() } }
            finally { conn.disconnect() }
        }
        val results = JSONArray()
        try {
            for (staticProxy in listOf(false, true)) {
                val raw = Source("owned-hls-$staticProxy", "原创加密 HLS", "csp_FreedeskFixture", 3,
                    spider = "https://example.org/hls.jar", siteConfig = JSONObject().put("ext", JSONObject().put("stream", "https://example.org/unused")
                        .put("proxy", true).put("hls", true).put("proxyScheme", staticProxy)).toString())
                val bytes = instrumentation.context.assets.open(if (staticProxy) "owned-static-runtime.jar" else "owned-runtime.jar").use { it.readBytes() }
                val inspection = artifacts.stage(raw, bytes)
                val source = raw.copy(runtimeSha256 = inspection.sha256, runtimeConfigDigest = raw.configDigest, runtimeApprovedAt = System.currentTimeMillis())
                app.library.saveSources(listOf(source))
                try {
                    val media = repository.page(source, detail = "owned-id").media.single()
                    val line = media.lines.single()
                    val direct = repository.resolve(source, line.episodes.first(), line.name)
                    val master = read(direct.url)
                    assertEquals(200, master.first)
                    val childUrl = master.second.toString(Charsets.UTF_8).lineSequence().first { it.startsWith("http") }
                    val child = read(childUrl).second.toString(Charsets.UTF_8)
                    val keyUrl = Regex("URI=\"([^\"]+)\"").find(child)!!.groupValues[1]
                    val segmentUrl = child.lineSequence().first { it.startsWith("http") }
                    assertArrayEquals(key, read(keyUrl).second)
                    assertArrayEquals(files.getValue("segment.aac"), read(segmentUrl).second)
                    assertEquals(410, read(childUrl.substringBeforeLast('/') + "/00000000-0000-0000-0000-000000000000").first)
                    for (id in listOf("bad-hls", "large-hls")) {
                        val bad = repository.resolve(source, Episode(id, id), line.name)
                        assertEquals(502, read(bad.url).first); app.sourceRuntime.release(source, bad.lease)
                    }
                    app.sourceRuntime.release(source, direct.lease)
                    withTimeout(5000) { while (runCatching { read(keyUrl).first }.getOrNull() != 410) delay(80) }
                    assertEquals(410, read(segmentUrl).first)
                    withContext(Dispatchers.Main) { player.setMediaItems(vodPlaybackItems(media, line.episodes.first(), line.name, true)); player.prepare(); player.play() }
                    awaitHls("$staticProxy start") { player.isPlaying && player.currentPosition > 100 }
                    withContext(Dispatchers.Main) { assertNull(player.playerError); player.seekTo(3000) }
                    awaitHls("$staticProxy seek") { player.isPlaying && player.currentPosition >= 2900 }
                    withContext(Dispatchers.Main) { player.seekTo(player.duration - 100) }
                    awaitHls("$staticProxy next") { player.isPlaying && originalEpisode(player.currentMediaItem).url == "opaque-two" }
                    withContext(Dispatchers.Main) { player.seekTo(player.duration - 100) }
                    awaitHls("$staticProxy end") { player.playbackState == Player.STATE_ENDED }
                    results.put(JSONObject().put("staticPackageProxy", staticProxy).put("status", "passed")
                        .put("nestedPlaylist", true).put("aes128KeyAndSegment", true).put("seekAndNaturalNext", true)
                        .put("crossOriginRejected", true).put("oversizeRejected", true).put("childLeaseRelease", true))
                } finally {
                    withContext(Dispatchers.Main) { player.pause(); player.clearMediaItems() }
                    app.sourceRuntime.reset(); delay(500)
                    app.library.deleteSource(source.id); app.library.deleteHistory(stableId(source.id, "owned-id")); artifacts.file(source.runtimeSha256).delete()
                }
            }
            java.io.File(context.filesDir, "runtime-proxy-hls-verification.json").writeText(JSONObject().put("status", "passed")
                .put("ownedOriginalAacOnly", true).put("externalPackagesExecuted", 0).put("results", results).toString(2))
        } finally {
            withContext(Dispatchers.Main) { player.pause(); player.clearMediaItems(); player.release() }
            files.keys.forEach { java.io.File(context.filesDir, "proxy-hls-$it").delete() }
        }
    }
    @Test fun instanceAndStaticProxyStreamSeekRenewAndReleaseThroughActualPlayer() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val app = context.applicationContext as FreedeskApplication
        val repository = CatalogRepository(context)
        val artifacts = RuntimeArtifacts(context)
        val audio = MusicDeviceTest().tone().readBytes()
        val future = withContext(Dispatchers.Main) { MediaController.Builder(context, SessionToken(context, ComponentName(context, PlaybackService::class.java))).buildAsync() }
        val player = withContext(Dispatchers.IO) { future.get(15, TimeUnit.SECONDS) }
        val results = JSONArray()
        var phase = "initial"
        fun mark(value: String) { phase = value; java.io.File(context.filesDir, "runtime-proxy-progress.json").writeText(JSONObject().put("phase", value).put("results", results).toString(2)) }
        suspend fun request(url: String, range: String? = null, head: Boolean = false): Pair<Int, ByteArray> = withContext(Dispatchers.IO) {
            val conn = URI(url).toURL().openConnection() as HttpURLConnection
            conn.connectTimeout = 5000; conn.readTimeout = 5000
            conn.setRequestProperty("User-Agent", "owned-dex-fixture")
            conn.setRequestProperty("Cookie", "owned-proxy=1"); conn.setRequestProperty("Authorization", "Bearer owned-proxy")
            range?.let { conn.setRequestProperty("Range", it) }; if (head) conn.requestMethod = "HEAD"
            try { val status = conn.responseCode; status to if (status in 200..299 && !head) conn.inputStream.use { it.readBytes() } else byteArrayOf() }
            catch (failure: java.io.IOException) { throw java.io.IOException("Owned proxy request failed at $phase", failure) }
            finally { conn.disconnect() }
        }
        suspend fun released(url: String) = withTimeout(5000) {
            // Revocation closes in-flight sockets. A fresh connection must subsequently return 410.
            while (runCatching { request(url).first }.getOrNull() != 410) delay(80)
        }
        try {
            for (staticProxy in listOf(false, true)) {
                val raw = Source("owned-proxy-$staticProxy", "自有代理验证", "csp_FreedeskFixture", 3,
                    spider = "https://example.org/proxy.jar", siteConfig = JSONObject().put("ext", JSONObject().put("stream", "https://example.org/unused")
                        .put("proxy", true).put("proxyScheme", staticProxy)).toString())
                val bytes = instrumentation.context.assets.open(if (staticProxy) "owned-static-runtime.jar" else "owned-runtime.jar").use { it.readBytes() }
                val inspected = artifacts.stage(raw, bytes)
                val source = raw.copy(runtimeSha256 = inspected.sha256, runtimeConfigDigest = raw.configDigest, runtimeApprovedAt = System.currentTimeMillis())
                app.library.saveSources(listOf(source))
                try {
                    mark("$staticProxy: direct proxy reads")
                    val media = repository.page(source, detail = "owned-id").media.single()
                    val line = media.lines.single()
                    val direct = repository.resolve(source, line.episodes.first(), line.name)
                    assertTrue(direct.lease.isNotBlank())
                    assertEquals("127.0.0.1", URI(direct.url).host)
                    assertArrayEquals(audio, request(direct.url).second)
                    val partial = request(direct.url, "bytes=100-")
                    assertEquals(206, partial.first); assertArrayEquals(audio.copyOfRange(100, audio.size), partial.second)
                    assertEquals(200, request(direct.url, head = true).first)
                    assertEquals(410, request(direct.url.substringBeforeLast('/') + "/00000000-0000-0000-0000-000000000000").first)
                    val bad = repository.resolve(source, Episode("坏头", "bad-header"), line.name)
                    assertEquals(502, request(bad.url).first)
                    assertTrue(runCatching { repository.resolve(source, Episode("网页任务", "web-task"), line.name) }.isFailure)
                    app.sourceRuntime.release(source, bad.lease)
                    app.sourceRuntime.call(source, "leaseKeep", JSONObject().put("lease", direct.lease))
                    app.sourceRuntime.release(source, direct.lease)
                    released(direct.url)
                    mark("$staticProxy: actual playback")
                    withContext(Dispatchers.Main) { player.setMediaItems(vodPlaybackItems(media, line.episodes.first(), line.name, true)); player.prepare(); player.play() }
                    waitFor { player.isPlaying && player.currentPosition > 200 && player.mediaItemCount == 2 }
                    val firstUrl = withContext(Dispatchers.Main) { player.currentMediaItem!!.localConfiguration!!.uri.toString() }
                    val nextUrl = withContext(Dispatchers.Main) { player.getMediaItemAt(1).localConfiguration!!.uri.toString() }
                    withContext(Dispatchers.Main) { assertFalse(player.currentMediaItem!!.mediaMetadata.extras.toString().contains("owned-proxy=1")) }
                    withContext(Dispatchers.Main) { player.pause(); player.seekTo(6000) }
                    waitFor { player.currentPosition >= 5900 && player.playbackState == Player.STATE_READY }
                    assertEquals(200, request(firstUrl, head = true).first)
                    // Two renewal ticks and past the client's 60-second idle-unbind boundary.
                    val pauseMs = if (staticProxy) 125_000L else 65_000L
                    mark("$staticProxy: paused renewal ${pauseMs}ms"); delay(pauseMs)
                    mark("$staticProxy: after idle boundary")
                    assertEquals(200, request(firstUrl, head = true).first)
                    withContext(Dispatchers.Main) { player.play(); player.seekTo(player.duration - 100) }
                    waitFor { player.isPlaying && originalEpisode(player.currentMediaItem).url == "opaque-two" }
                    mark("$staticProxy: first episode release"); released(firstUrl)
                    assertEquals(200, request(nextUrl, head = true).first)
                    withContext(Dispatchers.Main) { player.seekTo(player.duration - 100) }
                    waitFor { player.playbackState == Player.STATE_ENDED }
                    mark("$staticProxy: final episode release"); released(nextUrl)
                    // Replace a live proxy item with an unrelated local-media item.
                    withContext(Dispatchers.Main) { player.setMediaItem(playbackItem(media, line.episodes.first(), line.name)); player.prepare(); player.play() }
                    waitFor { player.isPlaying }
                    val replacementUrl = withContext(Dispatchers.Main) { player.currentMediaItem!!.localConfiguration!!.uri.toString() }
                    withContext(Dispatchers.Main) { player.pause(); player.clearMediaItems() }
                    mark("$staticProxy: queue clear release"); released(replacementUrl)
                    val revoked = repository.resolve(source, line.episodes.first(), line.name)
                    app.library.saveSources(listOf(source.copy(runtimeApprovedAt = 0)))
                    mark("$staticProxy: approval revoked")
                    assertEquals(502, request(revoked.url).first)
                    results.put(JSONObject().put("staticPackageProxy", staticProxy).put("status", "passed").put("rangeSeek", true)
                        .put("proxyScheme", staticProxy).put("privateHeadersAndCanonicalSiteContext", true).put("pausedMs", pauseMs)
                        .put("pausePastIdleBoundary", true).put("naturalNextAndEndRelease", true).put("clearReleases", true)
                        .put("unknownTokenRejected", true).put("invalidHeadersRejected", true).put("revokedSourceRejected", true))
                    mark("$staticProxy: passed")
                } finally {
                    withContext(Dispatchers.Main) { player.pause(); player.clearMediaItems() }
                    app.sourceRuntime.reset(); delay(500)
                    app.library.deleteSource(source.id); app.library.deleteHistory(stableId(source.id, "owned-id")); artifacts.file(source.runtimeSha256).delete()
                }
            }
            java.io.File(context.filesDir, "runtime-proxy-verification.json").writeText(JSONObject().put("status", "passed")
                .put("ownedFixturesOnly", true).put("externalPackagesExecuted", 0).put("results", results).toString(2))
        } finally { withContext(Dispatchers.Main) { player.pause(); player.clearMediaItems(); player.release() } }
    }
    private suspend fun waitFor(condition: () -> Boolean) = withTimeout(20_000) { while (!withContext(Dispatchers.Main) { condition() }) delay(100) }
}
