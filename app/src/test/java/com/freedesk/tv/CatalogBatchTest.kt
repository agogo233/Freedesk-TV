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
}
