package com.freedesk.tv

import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class CatalogBatchTest {
    private fun media(start: Int, count: Int) = (start until start + count).map { Media("$it", "source", "$it", "同名") }
    private fun page(n: Int, count: Int = 20) = CatalogPage(emptyList(), media((n - 1) * count, count), n, 20)
    @Test fun firstBatchPublishesEveryPageUntilTwentyRowsThenNextBatchAppends() = runBlocking {
        val requests = mutableListOf<Int>(); val sizes = mutableListOf<Int>()
        val initial = CatalogBatch.Progress(media(0,20), 2, 20, true)
        val first = CatalogBatch.append(initial, { CatalogBatch.target(4) }, 5,
            load = { requests += it; page(it) }, publish = { sizes += it.items.size })
        assertEquals(listOf(2,3,4), requests); assertEquals(listOf(40,60,80), sizes)
        val second = CatalogBatch.append(first, { first.items.size + CatalogBatch.target(4) },
            load = { page(it) }, publish = {})
        assertEquals(160, second.items.size); assertEquals(first.items, second.items.take(80))
    }
    @Test fun repeatsStopAndSmallPagesCannotLoopForever() = runBlocking {
        var requests = 0
        val initial = CatalogBatch.Progress(media(0,1), 2, 100, true)
        val repeated = CatalogBatch.append(initial, { 80 }, load = { requests++; page(1,1) }, publish = {})
        assertEquals(2, requests); assertFalse(repeated.hasMore); assertTrue(repeated.repeated)
        requests = 0
        val bounded = CatalogBatch.append(initial, { 80 }, load = { requests++; page(it,1).copy(pageCount = 100) }, publish = {})
        assertEquals(6, requests); assertEquals(7, bounded.items.size); assertTrue(bounded.hasMore)
    }
    @Test fun appendErrorKeepsPublishedPagesAndRetryCursor() = runBlocking {
        val initial = CatalogBatch.Progress(media(0,20), 2, 20, true)
        var visible = initial
        try {
            CatalogBatch.append(initial, { 80 }, load = { if (it == 3) error("offline") else page(it) }, publish = { visible = it })
            fail("expected failure")
        } catch (_: IllegalStateException) { }
        assertEquals(40, visible.items.size); assertEquals(3, visible.nextPage)
    }
    @Test fun incrementalAppendKeepsFirstDuplicatesAndDoesNotMutatePublishedRows() = runBlocking {
        val a = media(0, 1).single()
        val b = media(1, 1).single()
        val c = media(2, 1).single()
        val snapshots = mutableListOf<List<Media>>()
        val initial = CatalogBatch.Progress(listOf(a, a.copy(title = "duplicate")), 2, 10, true)
        CatalogBatch.append(initial, { 8 }, pageBudget = 3, load = { number ->
            val rows = when (number) {
                2 -> listOf(a.copy(title = "replacement"), b, b.copy(title = "duplicate"))
                3 -> listOf(c)
                else -> listOf(a, c)
            }
            CatalogPage(emptyList(), rows, number, 10)
        }, publish = { snapshots += it.items })
        assertEquals(listOf(a, b), snapshots[0])
        assertEquals(listOf(a, b, c), snapshots[1])
        assertSame(snapshots[1], snapshots[2])
    }
    @Test fun searchGroupsKeepFirstResultAndReuseUnchangedSourceLists() {
        val collector = SearchResultCollector()
        val a = media(0, 1).single()
        val b = media(1, 1).single().copy(sourceId = "another")
        val c = media(2, 1).single()
        val first = collector.append(listOf(a, a.copy(title = "later duplicate")))
        val second = collector.append(listOf(a.copy(sourceId = b.sourceId), b))
        val third = collector.append(listOf(c))
        assertEquals(listOf(a), first)
        assertEquals(mapOf(a.sourceId to listOf(a)), first.bySource)
        assertEquals(listOf(a, b), second)
        assertSame(first.bySource.getValue(a.sourceId), second.bySource.getValue(a.sourceId))
        assertEquals(listOf(a, b, c), third)
        assertEquals(listOf(a, c), third.bySource.getValue(a.sourceId))
        assertSame(second.bySource.getValue(b.sourceId), third.bySource.getValue(b.sourceId))
        assertSame(third, collector.append(listOf(c)))
    }
    @Test fun cancelledOldRouteCannotPublishLateResponses() = runBlocking {
        val started = CompletableDeferred<Unit>(); var published = false
        val task = launch {
            CatalogBatch.append(CatalogBatch.Progress(emptyList(),1,20,true), { 80 }, load = {
                started.complete(Unit)
                withContext(NonCancellable) { delay(10) }
                page(it)
            }, publish = { published = true })
        }
        started.await(); task.cancelAndJoin(); assertFalse(published)
    }
    @Test fun jsonPaginationHandlesSentinelAliasesTotalLimitAndOuterWrapper() {
        val dynamic = Source("dyn", "动态源", "csp_Wex", 3)
        val cms = Source("cms", "采集站", "https://example.com/api.php/provide/vod/", 1)

        // 1. Int.MAX_VALUE 哨兵识别为总页数未知
        val sentinel = CatalogParser.json("""{"page":1,"pagecount":2147483647,"total":2147483647,"list":[{"vod_id":"1","vod_name":"甲"}]}""", dynamic)
        assertFalse(sentinel.pageCountKnown)
        assertEquals(1, sentinel.page)

        // 2. 动态源 9999 无可靠 total 识别为未知，而 CMS 真实大站 9553 保留真实总页数
        val dynPlaceholder = CatalogParser.json("""{"page":1,"pagecount":9999,"list":[{"vod_id":"1","vod_name":"甲"}]}""", dynamic)
        assertFalse(dynPlaceholder.pageCountKnown)
        val cmsLarge = CatalogParser.json("""{"page":1,"pagecount":" 9,553 ","list":[{"vod_id":"1","vod_name":"甲"}]}""", cms)
        assertTrue(cmsLarge.pageCountKnown)
        assertEquals(9553, cmsLarge.pageCount)

        // 3. 缺 pagecount 时由 total + limit 反推真实总页数
        val derived = CatalogParser.json("""{"page":2,"total":250,"limit":20,"list":[{"vod_id":"2","vod_name":"乙"}]}""", dynamic, requestedPage = 2)
        assertTrue(derived.pageCountKnown)
        assertEquals(2, derived.page)
        assertEquals(13, derived.pageCount)

        // 4. 外层放分页 + 内层 data 放 list，以及驼峰 totalPages 兼容
        val wrapped = CatalogParser.json("""{"pageIndex":3,"totalPages":"42","data":{"list":[{"vod_id":"3","vod_name":"丙"}]}}""", cms, requestedPage = 3)
        assertTrue(wrapped.pageCountKnown)
        assertEquals(3, wrapped.page)
        assertEquals(42, wrapped.pageCount)

        // 5. 省略 pagecount 与 total 时识别为未知，且回退使用 requestedPage
        val omitted = CatalogParser.json("""{"list":[{"vod_id":"4","vod_name":"丁"}]}""", dynamic, requestedPage = 4)
        assertFalse(omitted.pageCountKnown)
        assertEquals(4, omitted.page)

        // 6. 第 2 页错填 pagecount=1 但有数据时，不误判为精确末尾
        val lower = CatalogParser.json("""{"page":2,"pagecount":1,"list":[{"vod_id":"5","vod_name":"戊"}]}""", dynamic, requestedPage = 2)
        assertFalse(lower.pageCountKnown)
        assertEquals(2, lower.page)
    }
    @Test fun batchAppendsUnknownTotalUntilEmptyAndDowngradesSlidingProbe() = runBlocking {
        // 1. 未知总页数可以持续翻页，直到遇到空页并收敛为真实有效页数（不含空页）
        val unknownStart = CatalogBatch.Progress(media(0, 10), nextPage = 2, pageCount = 1, hasMore = true, pageCountKnown = false, loadedPages = 1)
        val converged = CatalogBatch.append(unknownStart, { 80 }, pageBudget = 5, load = { n ->
            when (n) {
                2 -> CatalogPage(emptyList(), media(10, 10), 2, 2, pageCountKnown = false)
                3 -> CatalogPage(emptyList(), media(20, 10), 3, 3, pageCountKnown = false)
                else -> CatalogPage(emptyList(), emptyList(), n, n, pageCountKnown = false)
            }
        }, publish = {})
        assertEquals(30, converged.items.size)
        assertFalse(converged.hasMore)
        assertTrue(converged.pageCountKnown)
        assertEquals(3, converged.loadedPages)
        assertEquals(3, converged.pageCount)

        // 2. 探针式 pg+1 假总页数（1/2 -> 2/3 -> 3/4）自动降级为未知总页数
        val probeStart = CatalogBatch.Progress(media(0, 10), nextPage = 2, pageCount = 2, hasMore = true, pageCountKnown = true, loadedPages = 1)
        val probeAfter = CatalogBatch.append(probeStart, { 30 }, pageBudget = 3, load = { n ->
            CatalogPage(emptyList(), media((n - 1) * 10, 10), n, n + 1, pageCountKnown = true)
        }, publish = {})
        assertEquals(30, probeAfter.items.size)
        assertTrue(probeAfter.hasMore)
        assertFalse(probeAfter.pageCountKnown)
        assertEquals(3, probeAfter.loadedPages)

        // 3. 后续页漏传 pagecount 时沿用前页已知总页数，避免 2/1 倒挂
        val keepKnownStart = CatalogBatch.Progress(media(0, 10), nextPage = 2, pageCount = 50, hasMore = true, pageCountKnown = true, loadedPages = 1)
        val kept = CatalogBatch.append(keepKnownStart, { 20 }, pageBudget = 1, load = { n ->
            CatalogPage(emptyList(), media(10, 10), n, n, pageCountKnown = false)
        }, publish = {})
        assertTrue(kept.hasMore)
        assertTrue(kept.pageCountKnown)
        assertEquals(50, kept.pageCount)
        assertEquals(2, kept.loadedPages)
    }
    @Test fun diskCacheHealsLegacySentinelPageCountOnRead() {
        val dir = java.io.File.createTempFile("freedesk-swr-heal", "").apply { delete(); mkdirs() }
        try {
            val base = Source("s1", "测试源", "csp_Test", 3, enabled = true)
            val source = base.copy(runtimeSha256 = "a".repeat(64), runtimeConfigDigest = base.configDigest, runtimeApprovedAt = 1L)
            val cache = RuntimeCatalogDiskCache(dir)
            val initial = CatalogPage(
                categories = listOf(Category("1", "电影")),
                media = media(0, 5),
                page = 1,
                pageCount = Int.MAX_VALUE,
                categoriesProvided = true,
                pageCountKnown = true,
            )
            cache.write(source, "1", initial)
            val restored = cache.read(source, "1")
            assertNotNull(restored)
            assertFalse(restored!!.pageCountKnown)
            assertEquals(1, restored.pageCount)
        } finally {
            dir.deleteRecursively()
        }
    }
}
