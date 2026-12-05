package com.freedesk.tv

import android.os.Debug
import android.os.Process
import androidx.test.platform.app.InstrumentationRegistry
import com.freedesk.tv.youtube.*
import kotlinx.coroutines.*
import okhttp3.*
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.BufferedSource
import okio.Source
import okio.Timeout
import okio.buffer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicLong

/** Synthetic interceptor responses only; no socket, real token or account data. */
class YouTubeCatalogDataDecodeDeviceTest {
    @Test fun ownedLongCatalogMeasuresTenProgressiveDateSorts() {
        val now = java.time.Instant.parse("2026-11-21T12:00:00Z")
        val cached = InstrumentationRegistry.getArguments().getString("useRequestDateCache") != "false"
        val all = List(1200) { index ->
            val id = "owned-date-$index"
            when (index % 8) {
                0 -> YouTubeItem(id, id, kind = "channel")
                1 -> YouTubeItem(id, id, published = "${index % 60 + 1}天前")
                2 -> YouTubeItem(id, id, published = "Streamed ${index % 20 + 1} weeks ago")
                3 -> YouTubeItem(id, id, published = "2025/${index % 12 + 1}/${index % 28 + 1}")
                4 -> YouTubeItem(id, id, published = "直播中")
                else -> YouTubeItem(id, id, publishedAt = now.minusSeconds(index * 61L).toString())
            }
        }
        val previous = youtubeNewestFirst(all.take(1100), now)
        val incoming = all.drop(1100)
        val previews = (10..100 step 10).map { incoming.take(it) }
        val firstTimes = mutableListOf<Long>()
        val allTimes = mutableListOf<Long>()
        val initialBatchTimes = mutableListOf<Long>()
        var orderDigest = ""
        repeat(8) { run ->
            val cache = if (cached) YouTubeCatalogDateCache() else null
            var rows = previous
            var firstElapsed = 0L
            val started = Debug.threadCpuTimeNanos()
            for ((index, partial) in previews.withIndex()) {
                rows = cache?.merge(rows, partial, now) ?: mergeYouTubeCatalog(rows, partial, true, now)
                if (index == 0) firstElapsed = Debug.threadCpuTimeNanos() - started
                assertEquals(previous.size + partial.size, rows.size)
            }
            val elapsed = Debug.threadCpuTimeNanos() - started
            assertEquals(1200, rows.map { it.id }.toSet().size)
            val digest = MessageDigest.getInstance("SHA-256").digest(rows.joinToString("\n") { it.id }.toByteArray())
                .joinToString("") { "%02x".format(it) }
            if (run > 0) assertEquals(orderDigest, digest)
            orderDigest = digest
            val batchCache = if (cached) YouTubeCatalogDateCache() else null
            val batchStarted = Debug.threadCpuTimeNanos()
            val firstBatch = batchCache?.merge(emptyList(), incoming, now)
                ?: mergeYouTubeCatalog(emptyList(), incoming, true, now)
            val batchElapsed = Debug.threadCpuTimeNanos() - batchStarted
            assertEquals(100, firstBatch.size)
            if (run >= 2) {
                firstTimes.add(firstElapsed)
                allTimes.add(elapsed)
                initialBatchTimes.add(batchElapsed)
            }
        }
        InstrumentationRegistry.getInstrumentation().sendStatus(0, android.os.Bundle().apply {
            putString("catalogFirstCpuNs", firstTimes.joinToString(","))
            putString("catalogAllPreviewsCpuNs", allTimes.joinToString(","))
            putString("catalogInitialHundredCpuNs", initialBatchTimes.joinToString(","))
            putString("catalogOrderSha256", orderDigest)
        })
    }

    @Test fun ownedJsonConstructionWithoutDirectoryWork() {
        val results = JSONObject()
        val warmupCount = 12
        val sampleCount = 20
        val gcKeys = listOf("art.gc.gc-count", "art.gc.gc-time", "art.gc.blocking-gc-count", "art.gc.blocking-gc-time")
        fun gcCounters() = JSONObject().apply {
            for (key in gcKeys) Debug.getRuntimeStat(key)?.toLongOrNull()?.let { put(key, it) }
        }
        for ((kind, decorativeNodes) in listOf("wide" to 2048, "compact" to 8)) {
            val body = browseFixture(1, decorativeNodes, "owned-second")
            val text = body.toString(Charsets.UTF_8)
            val hash = MessageDigest.getInstance("SHA-256").digest(body).joinToString("") { "%02x".format(it) }
            fun construct(): JSONObject {
                val started = System.nanoTime()
                val cpuStarted = Debug.threadCpuTimeNanos()
                val parsed = JSONObject(text)
                val cpuElapsed = Debug.threadCpuTimeNanos() - cpuStarted
                val wallElapsed = System.nanoTime() - started
                val entries = parsed.getJSONArray("contents")
                assertEquals(decorativeNodes + 51, entries.length())
                assertEquals(ownedVideoId(1), entries.getJSONObject(decorativeNodes).getJSONObject("videoRenderer").getString("videoId"))
                assertEquals("owned-second", entries.getJSONObject(entries.length() - 1).getJSONObject("continuationCommand").getString("token"))
                assertTrue(cpuElapsed > 0 && wallElapsed > 0)
                return JSONObject().put("wallNs", wallElapsed).put("cpuNs", cpuElapsed)
            }
            val first = construct()
            repeat(warmupCount) { construct() }
            val gcBefore = gcCounters()
            val samples = JSONArray()
            repeat(sampleCount) { samples.put(construct()) }
            results.put(kind, JSONObject().put("bodyBytes", body.size).put("bodySha256", hash)
                .put("first", first).put("samples", samples).put("gcBefore", gcBefore).put("gcAfter", gcCounters()))
        }
        val proof = JSONObject().put("status", "passed").put("externalRequests", false)
            .put("processId", Process.myPid()).put("is64Bit", Process.is64Bit())
            .put("warmupCount", warmupCount).put("sampleCount", sampleCount).put("decode", results)
        File(InstrumentationRegistry.getInstrumentation().targetContext.filesDir, "owned-youtube-json-only.json").writeText(proof.toString(2))
    }

    @Test fun ownedBrowseTimingSeparatesJsonWalkAndBatchPublication() = runBlocking<Unit> {
        val firstBody = browseFixture(1, 2048, "owned-second")
        val secondBody = browseFixture(51, 2048, "")
        val smallBody = browseFixture(1, 8, "owned-second")
        val receivedAt = AtomicLong()
        val browseRequests = mutableListOf<String>()
        val provider = browseProvider { request ->
            val requestBuffer = Buffer().also { request.body!!.writeTo(it) }
            val cursor = JSONObject(requestBuffer.readUtf8()).optString("continuation")
            browseRequests += cursor
            check(cursor.isBlank() || cursor == "owned-second")
            receivedAt.set(System.nanoTime())
            if (cursor.isBlank()) firstBody else secondBody
        }
        val batches = JSONArray()
        try {
            withContext(Dispatchers.Main) {
                repeat(8) {
                    var initial = 0L
                    var completed = 0L
                    val sizes = mutableListOf<Int>()
                    val started = System.nanoTime()
                    val batch = YouTubeCatalogBatcher().load("owned-browse", onPage = { preview ->
                        val elapsed = System.nanoTime() - receivedAt.get()
                        sizes += preview.items.size
                        if (sizes.size == 1) initial = elapsed else completed = elapsed
                    }) { provider.page(continuation = it) }
                    val full = System.nanoTime() - started
                    assertEquals(listOf(50, 100), sizes)
                    assertEquals((1..100).map(::ownedVideoId), batch.items.map { it.id })
                    assertEquals("", batch.next)
                    assertMetadata(batch.items.first(), 1)
                    assertMetadata(batch.items.last(), 100)
                    batches.put(JSONObject().put("firstResponseToPreviewNs", initial)
                        .put("secondResponseToFullNs", completed).put("fullBatchNs", full))
                }
            }
        } finally { provider.close() }
        assertEquals(List(8) { listOf("", "owned-second") }.flatten(), browseRequests)
        val decode = withContext(Dispatchers.Default) {
            JSONObject().apply {
                for ((kind, body) in listOf("compact" to smallBody, "wide" to firstBody)) {
                    val text = body.toString(Charsets.UTF_8)
                    val parsed = JSONObject(text)
                    val construction = JSONArray()
                    val traversal = JSONArray()
                    repeat(12) {
                        val jsonStart = System.nanoTime()
                        val current = JSONObject(text)
                        construction.put(System.nanoTime() - jsonStart)
                        assertTrue(current.has("contents"))
                        val scanStart = System.nanoTime()
                        val page = parseTvCatalog(parsed)
                        traversal.put(System.nanoTime() - scanStart)
                        assertEquals((1..50).map(::ownedVideoId), page.items.map { it.id })
                        assertEquals("owned-second", page.next)
                        assertMetadata(page.items.first(), 1)
                    }
                    put(kind, JSONObject().put("bodyBytes", body.size).put("jsonConstructionNs", construction).put("catalogTraversalNs", traversal))
                }
            }
        }
        val proof = JSONObject().put("status", "passed").put("externalRequests", false).put("mediaPerPage", 50)
            .put("mediaPerBatch", 100).put("batches", batches).put("decode", decode).put("browseRequests", browseRequests.size)
        File(InstrumentationRegistry.getInstrumentation().targetContext.filesDir, "owned-youtube-catalog-timing.json").writeText(proof.toString(2))
    }

    @Test fun browseReadsExactByteLimitAndRejectsLargerUnannouncedResponse() = runBlocking<Unit> {
        val sample = browseFixture(1, 0, "")
        val limit = 8 * 1024 * 1024
        val exact = ByteArray(limit) { ' '.code.toByte() }.also { sample.copyInto(it) }
        val oversized = exact.copyOf(limit + 1).also { it[limit] = ' '.code.toByte() }
        val provider = browseProvider { request ->
            val buffer = Buffer().also { request.body!!.writeTo(it) }
            if (JSONObject(buffer.readUtf8()).optString("continuation").isBlank()) exact else oversized
        }
        try {
            val accepted = provider.page()
            assertEquals((1..50).map(::ownedVideoId), accepted.items.map { it.id })
            assertMetadata(accepted.items.first(), 1)
            val failure = runCatching { provider.page(continuation = "owned-too-large") }.exceptionOrNull()
            assertTrue(failure is IllegalArgumentException)
            assertEquals("文件超过读取上限", failure?.message)
        } finally { provider.close() }
    }

    private fun ownedVideoId(number: Int) = "t" + number.toString().padStart(10, '0')

    private fun assertMetadata(item: YouTubeItem, number: Int) {
        assertEquals("潮汐灯塔 $number 🌊", item.title)
        assertEquals("自有频道", item.channel)
        assertEquals("2 天前", item.published)
        assertEquals("1 万次观看", item.views)
        assertEquals("离线说明 $number", item.description)
        assertEquals("https://example.invalid/${item.id}.jpg", item.thumbnail)
    }

    private fun browseFixture(first: Int, unrelatedNodes: Int, cursor: String): ByteArray {
        val entries = JSONArray()
        repeat(unrelatedNodes) { index ->
            entries.put(JSONObject().put("decorativeRow", JSONObject().put("title", JSONObject().put("simpleText", "装饰内容 $index"))
                .put("trackingParams", "ignored-".repeat(45)).put("layout", JSONObject().put("hint", "owned"))))
        }
        repeat(50) { offset ->
            val number = first + offset
            val id = ownedVideoId(number)
            entries.put(JSONObject().put("videoRenderer", JSONObject().put("videoId", id)
                .put("title", JSONObject().put("runs", JSONArray().put(JSONObject().put("text", "潮汐灯塔 $number 🌊"))))
                .put("shortBylineText", JSONObject().put("simpleText", "自有频道"))
                .put("publishedTimeText", JSONObject().put("simpleText", "2 天前"))
                .put("viewCountText", JSONObject().put("simpleText", "1 万次观看"))
                .put("descriptionSnippet", JSONObject().put("simpleText", "离线说明 $number"))
                .put("thumbnail", JSONObject().put("thumbnails", JSONArray().put(JSONObject().put("url", "https://example.invalid/$id.jpg"))))))
        }
        if (cursor.isNotEmpty()) entries.put(JSONObject().put("continuationCommand", JSONObject().put("token", cursor)))
        return JSONObject().put("contents", entries).toString().toByteArray(Charsets.UTF_8)
    }

    private fun browseProvider(contents: (Request) -> ByteArray): YouTubeTvProvider {
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            check(request.url.host == "www.youtube.com")
            val bytes = when (request.url.encodedPath) {
                "/tv" -> """{"INNERTUBE_CLIENT_VERSION":"1.0.0"}""".toByteArray(Charsets.UTF_8)
                "/youtubei/v1/browse" -> contents(request)
                else -> error("Unexpected local request")
            }
            val streamed = object : Source {
                private var offset = 0
                override fun read(sink: Buffer, byteCount: Long): Long {
                    if (offset == bytes.size) return -1
                    val count = minOf(byteCount, 4093L, (bytes.size - offset).toLong()).toInt()
                    sink.write(bytes, offset, count)
                    offset += count
                    return count.toLong()
                }
                override fun close() = Unit
                override fun timeout() = Timeout.NONE
            }.buffer()
            val body = object : ResponseBody() {
                override fun contentType(): MediaType? = null
                override fun contentLength() = -1L
                override fun source(): BufferedSource = streamed
            }
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("Owned").body(body).build()
        }.build()
        return YouTubeTvProvider().also { provider ->
            YouTubeTvProvider::class.java.getDeclaredField("http").apply { isAccessible = true }.set(provider, client)
        }
    }

    @Test fun fullMusicBatchDoesNotOfferTheRepeatedCursorFromItsLastHttpResponse() = runBlocking<Unit> {
        val repeated = "owned-page+/="
        val requested = java.util.concurrent.CopyOnWriteArrayList<String>()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            check(request.url.host == "www.googleapis.com" && request.url.encodedPath == "/youtube/v3/search")
            check(request.url.queryParameter("maxResults") == "50")
            val cursor = request.url.queryParameter("pageToken").orEmpty()
            check(cursor.isEmpty() || cursor == repeated)
            requested += cursor
            check(requested.size <= 2)
            val first = if (cursor.isEmpty()) 1 else 51
            val items = JSONArray()
            repeat(50) { offset ->
                val number = first + offset
                items.put(JSONObject().put("id", JSONObject().put("videoId", number.toString().padStart(11, '0')))
                    .put("snippet", JSONObject().put("title", "自有音乐 $number")))
            }
            val body = JSONObject().put("items", items).put("nextPageToken", repeated).toString()
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("Owned")
                .body(body.toResponseBody()).build()
        }.build()
        val provider = YouTubeTvProvider()
        YouTubeTvProvider::class.java.getDeclaredField("http").apply { isAccessible = true }.set(provider, client)
        try {
            withContext(Dispatchers.Main) {
                val previews = mutableListOf<YouTubePage>()
                val batch = YouTubeCatalogBatcher().load("owned-music-cycle", onPage = { previews += it }) {
                    provider.topicVideos("音乐", "default", YouTubeMusicFilter(duration = "short"), it, "owned-fake")
                }
                assertEquals(listOf(50, 100), previews.map { it.items.size })
                assertEquals((1..100).map { it.toString().padStart(11, '0') }, batch.items.map { it.id })
                assertEquals("", batch.next)
                assertEquals(batch, previews.last())
                assertEquals("来源重复返回续页，已停止请求", batch.notice)
            }
            assertEquals(listOf("", repeated), requested)
        } finally { provider.close() }
    }

    @Test fun musicSubscriptionsAndMetadataKeepTheirDataFromMainCaller() = runBlocking<Unit> {
        val channel = "UC" + "a".repeat(22)
        val paths = java.util.concurrent.CopyOnWriteArrayList<String>()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            check(request.url.host == "www.googleapis.com")
            paths += request.url.encodedPath
            val body = when (request.url.encodedPath) {
                "/youtube/v3/search" -> {
                    check(request.url.queryParameter("videoDuration") == "short")
                    """{"nextPageToken":"next-music","items":[{"id":{"videoId":"abcdefghijk"},"snippet":{"title":"A &amp; B","channelId":"$channel","publishedAt":"2026-11-17T01:00:00Z"}}]}"""
                }
                "/youtube/v3/subscriptions" -> """{"nextPageToken":"next-sub","items":[{"snippet":{"title":"Owned channel","resourceId":{"channelId":"$channel"}}}]}"""
                "/youtube/v3/videos" -> """{"items":[{"id":"abcdefghijk","snippet":{"description":"Owned description","channelId":"$channel","publishedAt":"2026-11-17T01:00:00Z"},"statistics":{"viewCount":"123"}}]}"""
                else -> error("Unexpected synthetic endpoint")
            }
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("Owned")
                .body(body.toResponseBody()).build()
        }.build()
        val provider = YouTubeTvProvider()
        YouTubeTvProvider::class.java.getDeclaredField("http").apply { isAccessible = true }.set(provider, client)
        try {
            withContext(Dispatchers.Main) {
                val music = provider.topicVideos("音乐", "default", YouTubeMusicFilter(duration = "short"), "", "owned-fake")
                assertEquals("A & B", music.items.single().title)
                assertEquals("next-music", music.next)
                val subscriptions = provider.subscriptions("owned-fake")
                assertEquals(channel, subscriptions.items.single().id)
                assertEquals("channel", subscriptions.items.single().kind)
                assertEquals("next-sub", subscriptions.next)
                val updated = provider.metadata(music.items, "owned-fake").single()
                assertEquals("Owned description", updated.description)
                assertEquals("123 次观看", updated.views)
                assertEquals(music.items.single().id, updated.id)
                assertSame(android.os.Looper.getMainLooper(), android.os.Looper.myLooper())
            }
            assertEquals(listOf("/youtube/v3/search", "/youtube/v3/subscriptions", "/youtube/v3/videos"), paths)
        } finally { provider.close() }
    }
}
