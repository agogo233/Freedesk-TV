package com.freedesk.tv

import android.content.ComponentName
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket
import java.net.URI
import java.net.URLDecoder
import java.util.concurrent.TimeUnit

class RemoteSourceDeviceTest {
    @Test fun getAndPostProfilesResolveOpaqueIdsPlayWithPrivateHeadersAndAdvanceEpisodes() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val store = (context.applicationContext as FreedeskApplication).library
        val audio = MusicDeviceTest().tone().readBytes()
        val server = ServerSocket(0, 20, InetAddress.getByName("127.0.0.1"))
        data class Request(val method: String, val path: String, val params: Map<String, String>, val headers: List<String>)
        val requests = java.util.Collections.synchronizedList(mutableListOf<Request>())
        val worker = kotlin.concurrent.thread(isDaemon = true) {
            while (!server.isClosed) try { server.accept().use { socket ->
                socket.soTimeout = 5000
                val reader = socket.getInputStream().bufferedReader()
                val first = reader.readLine().split(' ')
                val headers = generateSequence { reader.readLine()?.takeIf { it.isNotEmpty() } }.toList()
                val length = headers.firstOrNull { it.startsWith("Content-Length:", true) }?.substringAfter(':')?.trim()?.toInt() ?: 0
                val form = CharArray(length); var read = 0
                while (read < length) { val n = reader.read(form, read, length - read); if (n < 0) error("Incomplete request"); read += n }
                val uri = URI(first[1])
                val raw = if (first[0] == "POST") String(form) else uri.rawQuery.orEmpty()
                val params = raw.split('&').filter { it.isNotBlank() }.associate { URLDecoder.decode(it.substringBefore('='), "UTF-8") to URLDecoder.decode(it.substringAfter('=', ""), "UTF-8") }
                requests += Request(first[0], uri.path, params, headers)
                val play = params["play"]
                val body = when {
                    uri.path == "/stream" -> audio
                    play == "web-task" -> """{"parse":1,"url":"https://example.org/web"}""".toByteArray()
                    play != null -> JSONObject().put("parse", 0).put("url", "http://127.0.0.1:${server.localPort}/stream?episode=${java.net.URLEncoder.encode(play, "UTF-8")}")
                        .put("mimeType", "audio/wav").put("header", JSONObject().put("user-agent", "resolved-fixture").put("Cookie", "own-fixture=1")).toString().toByteArray()
                    else -> """{"class":[{"type_id":"7","type_name":"测试分类"}],"page":2,"pagecount":3,"list":[{"vod_id":"video1","vod_name":"远程验证","vod_play_from":"线路A","vod_play_url":"第一集${'$'}opaque+1#第二集${'$'}opaque+2#第三集${'$'}opaque+3"}]}""".toByteArray()
                }
                socket.getOutputStream().apply {
                    write("HTTP/1.1 200 OK\r\nContent-Type: ${if (uri.path == "/stream") "audio/wav" else "application/json"}\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n".toByteArray()); write(body); flush()
                }
            } } catch (_: Exception) { }
        }
        val source = Source("remote-contract-fixture", "远程契约", "http://127.0.0.1:${server.localPort}/api?token=keep", 4,
            headers = mapOf("User-Agent" to "base-fixture"), siteConfig = """{"ext":{"key":"value"}}""")
        val failure = CompletableDeferred<Unit>()
        val future = withContext(Dispatchers.Main) { MediaController.Builder(context, SessionToken(context, ComponentName(context, PlaybackService::class.java)))
            .setListener(object : MediaController.Listener {
                override fun onError(controller: MediaController, sessionError: androidx.media3.session.SessionError) { failure.complete(Unit) }
            }).buildAsync() }
        val controller = withContext(Dispatchers.IO) { future.get(10, TimeUnit.SECONDS) }
        var phase = "初始化"
        suspend fun waitFor(check: () -> Boolean) {
            try { withTimeout(12_000) { while (!withContext(Dispatchers.Main) { check() }) delay(50) } }
            catch (failure: TimeoutCancellationException) {
                val report = withContext(Dispatchers.Main) { JSONObject().put("stage", phase)
                    .put("playing", controller.isPlaying).put("state", controller.playbackState).put("position", controller.currentPosition)
                    .put("count", controller.mediaItemCount).put("episode", originalEpisode(controller.currentMediaItem).url)
                    .put("notice", controller.currentMediaItem?.mediaMetadata?.extras?.getString("nextNotice").orEmpty()) }
                java.io.File(context.filesDir, "remote-source-failure.json").writeText(report.toString(2))
                throw failure
            }
        }
        try {
            val repository = CatalogRepository()
            for (post in listOf(false, true)) {
                val selected = source.copy(siteConfig = JSONObject(source.siteConfig).put("freedeskProfile", if (post) "catvod-post-v1" else "catvod-get-v1").toString())
                store.saveSources(listOf(selected))
                val before = requests.size
                val home = repository.page(selected)
                assertEquals("测试分类", home.categories.single().name)
                repository.page(selected, category = "7", page = 2)
                repository.page(selected, query = "中文测试", page = 2)
                val media = repository.page(selected, detail = "video1").media.single()
                val api = requests.drop(before).filter { it.path == "/api" }
                assertEquals(listOf("GET", "GET", "GET", "GET").map { if (post) "POST" else it }, api.map { it.method })
                assertEquals("true", api[0].params["filter"])
                assertFalse(api[0].params.containsKey("ac"))
                assertEquals("e30=", api[1].params["ext"])
                assertEquals("中文测试", api[2].params["wd"])
                assertEquals("video1", api[3].params["ids"])
                val line = media.lines.single()
                withContext(Dispatchers.Main) { controller.pause(); controller.setMediaItems(vodPlaybackItems(media, line.episodes.first(), line.name, true)); controller.prepare(); controller.play() }
                phase = "$post:首播"; waitFor { controller.isPlaying && controller.currentPosition > 200 && controller.mediaItemCount == 2 }
                withContext(Dispatchers.Main) {
                    assertEquals("opaque+1", originalEpisode(controller.currentMediaItem).url)
                    assertFalse(controller.currentMediaItem!!.mediaMetadata.extras.toString().contains("own-fixture"))
                    controller.seekTo(controller.duration - 100)
                }
                phase = "$post:下一集"; waitFor { originalEpisode(controller.currentMediaItem).url == "opaque+2" && controller.isPlaying && controller.mediaItemCount == 2 }
                withContext(Dispatchers.Main) { assertEquals("opaque+3", originalEpisode(controller.getMediaItemAt(1)).url); controller.pause() }
                val streams = requests.drop(before).filter { it.path == "/stream" }
                assertTrue(streams.size >= 2)
                assertTrue(streams.all { request -> request.headers.any { it.equals("User-Agent: resolved-fixture", true) } && request.headers.any { it.equals("Cookie: own-fixture=1", true) } })
                assertTrue(requests.drop(before).any { it.params["play"] == "opaque+3" && it.params["flag"] == "线路A" })
            }
            val partialLine = PlayLine("线路A", listOf(Episode("当前集", "opaque+1"), Episode("失败的下一集", "web-task")))
            val partial = Media("partial-remote", source.id, "partial", "预取失败验证", lines = listOf(partialLine))
            withContext(Dispatchers.Main) { controller.setMediaItems(vodPlaybackItems(partial, partialLine.episodes.first(), partialLine.name, true)); controller.prepare(); controller.play() }
            phase = "失败下一集提示"; waitFor { controller.isPlaying && controller.currentPosition > 200 && controller.mediaItemCount == 1 &&
                controller.currentMediaItem?.mediaMetadata?.extras?.getString("nextNotice").orEmpty().contains("当前集继续播放") }
            withContext(Dispatchers.Main) {
                assertEquals("opaque+1", originalEpisode(controller.currentMediaItem).url)
                assertTrue(controller.currentMediaItem!!.mediaMetadata.extras!!.getString("nextNotice")!!.contains("当前集继续播放"))
                controller.pause()
            }
            withContext(Dispatchers.Main) {
                val bad = Episode("网页任务", "web-task")
                val media = Media("bad-remote", source.id, "bad", "失败验证", lines = listOf(PlayLine("线路A", listOf(bad))))
                controller.pause(); controller.setMediaItem(playbackItem(media, bad, "线路A")); controller.prepare(); controller.play()
            }
            withTimeout(5000) { failure.await() }
            delay(500)
            withContext(Dispatchers.Main) { assertFalse("Failed resolution must not resume the previous episode", controller.isPlaying) }
            java.io.File(context.filesDir, "remote-source-contract.json").writeText(JSONObject().put("status", "passed").put("profiles", "GET and form POST")
                .put("requests", requests.size).put("opaqueIdsPreserved", true).put("privateHeadersArrived", true).put("thirdEpisodeResolved", true).toString(2))
        } finally {
            withContext(Dispatchers.Main) { controller.pause(); controller.stop(); controller.clearMediaItems(); controller.release() }
            store.deleteSource(source.id); server.close(); worker.join(1000)
        }
    }
}
