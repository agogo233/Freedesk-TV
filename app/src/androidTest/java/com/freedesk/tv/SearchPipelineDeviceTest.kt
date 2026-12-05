package com.freedesk.tv

import android.os.Debug
import androidx.lifecycle.ViewModelStore
import androidx.test.platform.app.InstrumentationRegistry
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class SearchPipelineDeviceTest {
    @Test fun incrementalMergeAvoidsReprocessingUnchangedSourceBatches() {
        val pages = (1..32).map { source ->
            val rows = (1..100).map { index ->
                Media("owned-$source-$index", "source-$source", "$index", "自有结果 $index")
            }
            rows + rows.last().copy(title = "重复项")
        }
        val expected = pages.flatMap { it.dropLast(1) }
        val expectedGroups = expected.groupBy { it.sourceId }

        fun replay(incremental: Boolean): Long {
            var rows = emptyList<Media>()
            var groups = emptyMap<String, List<Media>>()
            var visibleGroups = 0
            val collector = SearchResultCollector()
            val start = Debug.threadCpuTimeNanos()
            for (incoming in pages) {
                if (incremental) {
                    val published = collector.append(incoming)
                    rows = published
                    groups = published.bySource
                } else {
                    // These are the pre-1.0.160 merge and UI grouping operations per source.
                    rows = (rows + incoming).distinctBy { it.id }
                    groups = rows.groupBy { it.sourceId }
                }
                visibleGroups += groups.size
            }
            val elapsed = Debug.threadCpuTimeNanos() - start
            assertEquals(528, visibleGroups)
            assertEquals(expected, rows)
            assertEquals(expectedGroups, groups)
            return elapsed
        }

        repeat(2) { replay(false); replay(true) }
        val baseline = mutableListOf<Long>()
        val candidate = mutableListOf<Long>()
        repeat(3) {
            for (incremental in listOf(false, true, true, false)) {
                (if (incremental) candidate else baseline).add(replay(incremental))
            }
        }
        InstrumentationRegistry.getInstrumentation().sendStatus(0, android.os.Bundle().apply {
            putInt("sources", pages.size)
            putInt("uniqueCards", expected.size)
            putString("searchMergeBaselineCpuNs", baseline.joinToString(","))
            putString("searchMergeCandidateCpuNs", candidate.joinToString(","))
        })
    }

    @Test fun visibleSearchKeepsEarlyResultsAndRejectsLateCancelledSource() = runBlocking {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as FreedeskApplication
        val name = "owned-search-${UUID.randomUUID()}"
        val library = LibraryStore(app, "$name.db")
        val prefs = app.getSharedPreferences(name, 0)
        val vod = app.getSharedPreferences("$name-vod", 0)
        val owner = ViewModelStore()
        val firstRelease = CountDownLatch(1)
        val cancelRelease = CountDownLatch(1)
        val cancelStarted = CompletableDeferred<Unit>()
        val body = { label: String ->
            val records = JSONArray()
            repeat(120) { index ->
                records.put(JSONObject().put("vod_id", "$index").put("vod_name", "$label-$index"))
            }
            records.put(JSONObject().put("vod_id", "0").put("vod_name", "应丢弃重复项"))
            JSONObject().put("list", records).toString().toByteArray()
        }
        val replies = mapOf("owned-first" to body("first"), "owned-cut" to body("cut"), "owned-next" to body("next"))
        try {
            OwnedMediaHttpServer { request ->
                val path = request.path.substringBefore('?')
                val keyword = request.path.substringAfter("wd=", "").substringBefore('&')
                when {
                    path == "/broken" -> OwnedMediaHttpServer.Reply(byteArrayOf(), 503)
                    else -> {
                        if (path == "/held" && keyword == "owned-first") firstRelease.await(12, TimeUnit.SECONDS)
                        if (path == "/held" && keyword == "owned-cut") {
                            cancelStarted.complete(Unit)
                            cancelRelease.await(12, TimeUnit.SECONDS)
                        }
                        OwnedMediaHttpServer.Reply(replies.getValue(keyword))
                    }
                }
            }.use { server ->
                val sources = listOf("fast", "held", "broken").map {
                    Source(it, it, server.url + "/$it", 1, origin = name)
                }
                library.saveSources(sources)
                prefs.edit().putString("origin", name).commit()
                val model = withContext(Dispatchers.Main) {
                    AppModel(app, library, prefs, vod).also { owner.put("owned", it); it.page("搜索") }
                }
                suspend fun state(predicate: (AppState) -> Boolean) = withTimeout(10_000) { model.state.first { predicate(it) } }
                state { it.sources.size == 3 }
                withContext(Dispatchers.Main) { model.search("owned-first") }
                val early = state { it.items.size == 120 && it.searchStatuses.any { status -> status.sourceId == "broken" && status.state == "failed" } }
                assertTrue(early.busy)
                assertEquals("pending", early.searchStatuses.single { it.sourceId == "held" }.state)
                val earlyGroups = (early.items as GroupedSearchResults).bySource
                assertEquals(setOf("fast"), earlyGroups.keys)
                firstRelease.countDown()
                val complete = state { !it.busy && it.items.size == 240 }
                assertSame(earlyGroups["fast"], (complete.items as GroupedSearchResults).bySource["fast"])
                assertEquals(listOf("first-0", "first-1"), complete.items.take(2).map { it.title })
                assertTrue(complete.items.none { it.title == "应丢弃重复项" })
                assertEquals(120, early.items.size)

                withContext(Dispatchers.Main) { model.search("owned-cut") }
                withTimeout(10_000) { cancelStarted.await() }
                state { it.items.size == 120 && it.searchText == "owned-cut" }
                withContext(Dispatchers.Main) { model.cancelSearch() }
                val cancelled = state { !it.busy && it.searchStatuses.any { status -> status.state == "cancelled" } }
                assertEquals(120, cancelled.items.size)
                assertEquals("cancelled", cancelled.searchStatuses.single { it.sourceId == "held" }.state)
                withContext(Dispatchers.Main) { model.search("owned-next") }
                val replacement = state { !it.busy && it.items.size == 240 && it.searchText == "owned-next" }
                cancelRelease.countDown()
                delay(250)
                assertTrue(replacement.items.all { it.title.startsWith("next-") })
                assertEquals(replacement.items, model.state.value.items)
            }
        } finally {
            firstRelease.countDown()
            cancelRelease.countDown()
            withContext(Dispatchers.Main) { owner.clear() }
            library.close()
            app.deleteDatabase("$name.db")
            app.deleteSharedPreferences(name)
            app.deleteSharedPreferences("$name-vod")
        }
    }
}
