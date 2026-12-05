package com.freedesk.tv

import com.freedesk.tv.youtube.*
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class YouTubeRecommendationsTest {
    private val current = "abcdefghijk"
    private fun item(index: Int) = YouTubeItem("vid" + index.toString().padStart(8, '0'), "Video $index")
    private fun card(index: Int) = JSONObject().put("compactVideoRenderer", JSONObject().put("videoId", item(index).id)
        .put("title", JSONObject().put("simpleText", item(index).title)))
    private fun shelf(index: Int, cursor: String) = JSONObject().put("shelfRenderer", JSONObject().put("content",
        JSONObject().put("horizontalListRenderer", JSONObject().put("items", JSONArray().put(card(index)))
            .put("continuations", JSONArray().put(JSONObject().put("nextContinuationData", JSONObject().put("continuation", cursor)))))))

    @Test fun pivotCombinesVideoShelvesAndNeverMetadataOrAutoplay() {
        val pivot = JSONObject().put("contents", JSONArray().put(shelf(1, "first")).put(shelf(2, "other")))
        val response = JSONObject().put("contents", JSONObject().put("singleColumnWatchNextResults",
            JSONObject().put("pivot", JSONObject().put("sectionListRenderer", pivot)).put("autoplay", card(9)).put("results", card(8))))
        val page = parseTvRecommendations(response)
        var checks = 0
        assertEquals(page, parseTvRecommendations(response) { checks++ })
        assertTrue(checks > 5)
        checks = 0
        assertThrows(kotlinx.coroutines.CancellationException::class.java) {
            parseTvRecommendations(response) { if (++checks == 5) throw kotlinx.coroutines.CancellationException("owned") }
        }
        assertEquals(5, checks)
        assertEquals(listOf(item(1).id, item(2).id), page.items.map { it.id }); assertEquals("first", page.next)
        assertTrue(parseTvRecommendations(JSONObject().put("contents", JSONObject().put("videoMetadataRenderer", card(8)))).items.isEmpty())
        assertEquals("first", youtubeRecommendationsBody(current, "first").getString("continuation"))
        assertEquals(current, youtubeRecommendationsBody(current, "").getString("videoId"))
    }

    @Test fun sectionContinuationKeepsItsOuterCursorAndIgnoresUnrelatedRootCards() {
        val section = JSONObject().put("contents", JSONArray().put(shelf(3, "")))
            .put("continuations", JSONArray().put(JSONObject().put("nextContinuationData", JSONObject().put("continuation", "outer"))))
        val page = parseTvRecommendations(JSONObject().put("continuationContents", JSONObject().put("sectionListContinuation", section))
            .put("unrelated", card(99)))
        assertEquals(listOf(item(3).id), page.items.map { it.id }); assertEquals("outer", page.next)
    }

    @Test fun aggregatesFiftyDeduplicatedVideosAndStopsAtCycleOrShortFeed() = runBlocking {
        var calls = 0
        val fifty = loadYouTubeRecommendations(current) { cursor ->
            calls++; val base = if (cursor.isBlank()) 0 else 25
            YouTubePage(listOf(YouTubeItem(current, "current"), item(1).copy(kind = "channel")) + (base until base + 30).map(::item), "more")
        }
        assertEquals(50, fifty.size); assertEquals(2, calls); assertEquals(50, fifty.map { it.id }.distinct().size)
        calls = 0
        val short = loadYouTubeRecommendations(current) { calls++; YouTubePage(listOf(item(1)), "same") }
        assertEquals(1, short.size); assertEquals(2, calls)
    }
}
