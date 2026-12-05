package com.freedesk.tv.youtube

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.*
import org.junit.Test

class YouTubePageCacheTest {
    @Test fun catalogWalksStopAtCancellationCheckpointWithoutChangingSuccessfulResults() {
        val entries = org.json.JSONArray()
        repeat(100) { entries.put(org.json.JSONObject().put("videoRenderer", org.json.JSONObject()
            .put("videoId", "abcdefghijk").put("title", org.json.JSONObject().put("simpleText", "Owned")))) }
        val json = org.json.JSONObject().put("contents", entries)
        val parsers: List<(org.json.JSONObject, () -> Unit) -> YouTubePage> = listOf(
            ::parseTvCatalog, { value, check -> parseTvSearchCatalog(value, "video", check) },
            ::parseTvPlaylistCatalog, ::parseReelCatalog)
        for (parser in parsers) {
            val expected = parser(json) {}
            var full = 0
            assertEquals(expected, parser(json) { full++ })
            assertTrue(full > 3)
            var checks = 0
            assertThrows(kotlinx.coroutines.CancellationException::class.java) {
                parser(json) { if (++checks == 3) throw kotlinx.coroutines.CancellationException("owned cancellation") }
            }
            assertEquals(3, checks)
        }
    }

    @Test fun cancelledFetchCannotPublishPreview() = runBlocking {
        var previews = 0
        val task = launch {
            YouTubeCatalogBatcher().load("cancel-fetch", onPage = { previews++ }) {
                currentCoroutineContext().cancel()
                YouTubePage(listOf(YouTubeItem("owned", "fixture")), "")
            }
        }
        task.join()
        assertTrue(task.isCancelled)
        assertEquals(0, previews)
    }

    @Test fun cancellingPreviewStopsSynchronousContinuationFetches() = runBlocking {
        var requests = 0
        val task = launch {
            YouTubeCatalogBatcher().load("cancel-preview", onPage = { currentCoroutineContext().cancel() }) {
                requests++
                YouTubePage(listOf(YouTubeItem("owned-$requests", "fixture")), "next-$requests")
            }
        }
        task.join()
        assertTrue(task.isCancelled)
        assertEquals(1, requests)
    }

    @Test fun filteringRunsOffCallerAndPublishesTheCorrectPreviewOnCaller() = runBlocking {
        val caller = Thread.currentThread()
        val items = (1..105).map { YouTubeItem("owned-$it", "fixture $it") }
        val rows = listOf(items.first()) + items
        val checkedRows = object : AbstractList<YouTubeItem>() {
            override val size = rows.size
            override fun get(index: Int): YouTubeItem {
                assertNotSame(caller, Thread.currentThread())
                return rows[index]
            }
        }
        val batcher = YouTubeCatalogBatcher()
        val previews = mutableListOf<YouTubePage>()
        val first = batcher.load("off-caller", previous = setOf(items.first().id), onPage = {
            assertSame(caller, Thread.currentThread())
            previews += it
        }) { YouTubePage(checkedRows, "upstream-next") }
        assertEquals(items.drop(1).take(100), first.items)
        assertEquals(first, previews.single())
        val second = batcher.load("off-caller", first.next, first.items.mapTo(HashSet()) { it.id }) {
            assertEquals("upstream-next", it)
            YouTubePage(emptyList(), "")
        }
        assertEquals(items.drop(101), second.items)
        assertEquals("", second.next)
        assertEquals("来源本批仅返回4/100个，已加载全部可用内容", second.notice)
    }

    @Test fun repeatedPageAndFinalResultReusePublishedItemsWithoutFreezingTheCursor() = runBlocking {
        val previewPages = mutableListOf<YouTubePage>()
        val items = (1..100).map { YouTubeItem("owned-$it", "fixture $it") }
        val result = YouTubeCatalogBatcher().load("snapshot-reuse", onPage = { previewPages += it }) { cursor ->
            when (cursor) {
                "" -> YouTubePage(items.take(20), "duplicates")
                "duplicates" -> YouTubePage(items.take(20), "rest")
                "rest" -> YouTubePage(items.drop(20), "next-batch")
                else -> error("Unexpected continuation $cursor")
            }
        }
        assertEquals(listOf("duplicates", "rest", "next-batch"), previewPages.map { it.next })
        assertEquals(items.take(20), previewPages.first().items)
        assertSame(previewPages[0].items, previewPages[1].items)
        assertSame(previewPages[2].items, result.items)
        assertEquals(items, result.items)
        assertEquals("next-batch", result.next)
    }

    @Test fun repeatedCursorFinishesTheShortBatchWithItsActualCountAndReason() = runBlocking {
        val sent = mutableListOf<String>()
        val previews = mutableListOf<YouTubePage>()
        val rows = (1..60).map { YouTubeItem("loop-$it", "Owned") }
        val batch = YouTubeCatalogBatcher().load("cycle", onPage = { previews += it }) { cursor ->
            sent += cursor
            if (cursor.isBlank()) YouTubePage(rows.take(30), "owned-cursor")
            else YouTubePage(rows.drop(30), "owned-cursor", "保留来源提示")
        }
        assertEquals(listOf("", "owned-cursor"), sent)
        assertEquals(rows, batch.items)
        assertEquals("", batch.next)
        assertEquals("已加载60/100个，来源重复返回续页，已停止请求 · 保留来源提示", batch.notice)
        assertEquals(batch, previews.last())
    }

    @Test fun repeatedCursorStillAllowsUnshownItemsFromTheLastResponseToBeLoaded() = runBlocking {
        val batcher = YouTubeCatalogBatcher()
        val rows = (1..110).map { YouTubeItem("overflow-$it", "Owned") }
        val first = batcher.load("cycle-with-overflow", "owned-cursor") { cursor ->
            assertEquals("owned-cursor", cursor)
            YouTubePage(rows, cursor)
        }
        assertEquals(rows.take(100), first.items)
        assertTrue(first.next.isNotBlank())
        val last = batcher.load("cycle-with-overflow", first.next) { error("Repeated cursor must not contact the source") }
        assertEquals(rows.drop(100), last.items)
        assertEquals("", last.next)
        assertEquals("已加载10/100个，来源重复返回续页，已停止请求", last.notice)
    }

    @Test fun refreshingChildRouteKeepsParentCacheAndOverflowUsable() = runBlocking {
        val cache = YouTubePageCache()
        val parent = key("parent"); val child = key("child")
        cache.put(parent, page("parent")); cache.put(parent.copy(token = "next"), page("next")); cache.put(child, page("child"))
        cache.clearRoute(child)
        assertNotNull(cache.get(parent)); assertNotNull(cache.get(parent.copy(token = "next"))); assertNull(cache.get(child))
        val batcher = YouTubeCatalogBatcher()
        val rows = (0..150).map { YouTubeItem("fixture$it", "fixture") }
        val parentPage = batcher.load("parent") { YouTubePage(rows, "") }
        batcher.load("child") { YouTubePage(rows, "") }
        batcher.clearScope("child")
        val restored = batcher.load("parent", parentPage.next) { error("Parent overflow must stay in memory") }
        assertEquals(rows.drop(100), restored.items)
    }
    @Test fun totalItemBudgetIsSharedAcrossRoutesAndOversizePageIsNeverTruncatedWithWrongCursor() {
        val cache = YouTubePageCache(maxItems = 3)
        val first = key("epoch:1"); val second = key("epoch:2")
        val rows = (0 until 4).map { YouTubeItem(it.toString(), "fixture") }
        cache.put(first, YouTubePage(rows.take(2), "cursor1"))
        cache.put(second, YouTubePage(rows.take(2), "cursor2"))
        assertNull(cache.get(first)); assertNotNull(cache.get(second))
        cache.put(first, YouTubePage(rows, "cursor3"))
        assertNull(cache.get(first)); assertEquals("cursor2", cache.get(second)?.next)
        cache.clear(); assertNull(cache.get(second))
    }

    @Test fun cacheIdentitySeparatesAccountEpochTopicSubtabAndCursor() {
        fun route(epoch: String = "true:1", topic: String = "default", tab: String = "false", cursor: String = "") =
            YouTubePageCacheKey.create(epoch, "首页|$topic|$tab", "", cursor, "")
        val cache = YouTubePageCache()
        cache.put(route(), page("home"))
        assertNull(cache.get(route(epoch = "true:2")))
        assertNull(cache.get(route(topic = "technology")))
        assertNull(cache.get(route(tab = "true")))
        assertNull(cache.get(route(cursor = "next")))
        assertEquals("home", cache.get(route())?.items?.single()?.title)
    }

    private fun key(value: String) = YouTubePageCacheKey.create(value, "search", "query", "", "")
    private fun page(title: String) = YouTubePage(listOf(YouTubeItem("M7lc1UVf-VE", title)), "")

    @Test fun pageRequestSnapshotKeepsSubmittedQueryAndContinuationForRetry() {
        val first = snapshotYouTubePageRequest("search", "", "  deep space  ", "next-token", append = false)
        assertEquals(YouTubePageRequest("search", "", "deep space", "", false), first)
        val next = snapshotYouTubePageRequest("search", "", "deep space", "next-token", append = true)
        assertEquals(YouTubePageRequest("search", "", "deep space", "next-token", true), next)
        assertFalse(first.toString().contains("AIza"))
    }

    @Test fun cacheExpiresAndEvictsLeastRecentlyUsedEntry() {
        var now = 0L
        val cache = YouTubePageCache(maxEntries = 2, ttlMillis = 100, clock = { now })
        val first = key("AIzaSyFakeOfflineTestKey_0123456789")
        val second = key("AIzaSyFakeOfflineTestKey_9876543210")
        val third = key("AIzaSyFakeOfflineTestKey_abcdefghij")
        cache.put(first, page("first"))
        cache.put(second, page("second"))
        assertEquals("first", cache.get(first)?.items?.single()?.title)
        cache.put(third, page("third"))
        assertNull(cache.get(second))
        assertNotNull(cache.get(first))
        assertNotNull(cache.get(third))
        now = 100
        assertNull(cache.get(first))
        assertNull(cache.get(third))
    }

    @Test fun repositoryReusesSuccessfulRouteWithinTtlAndSeparatesProjectsAndQueries() = runBlocking {
        val requests = mutableListOf<okhttp3.HttpUrl>()
        val apiBase = "https://www.googleapis.com/youtube/v3/".toHttpUrl()
        val cache = YouTubePageCache()
        val repository = YouTubeRepository(apiBase = apiBase, cache = cache,
            pageLoader = YouTubePageLoader { url, _ -> requests += url; page("缓存测试") })
        val firstKey = "AIzaSyFakeOfflineTestKey_0123456789"
        val secondKey = "AIzaSyAnotherOfflineTestKey_0123456789"
        val first = repository.page(firstKey, "search", "alpha")
        val cached = repository.page(firstKey, "search", "alpha")
        assertEquals(first, cached)
        assertEquals(1, requests.size)
        assertEquals("https", requests.single().scheme)
        assertEquals("www.googleapis.com", requests.single().host)
        assertEquals("alpha", requests.single().queryParameter("q"))
        repository.page(firstKey, "search", "beta")
        repository.page(secondKey, "search", "alpha")
        assertEquals(3, requests.size)
        assertEquals(64, key(firstKey).credentialFingerprint.length)
        assertFalse(key(firstKey).credentialFingerprint.contains(firstKey))
        assertNotEquals(key(firstKey).credentialFingerprint, key(secondKey).credentialFingerprint)
    }
}
