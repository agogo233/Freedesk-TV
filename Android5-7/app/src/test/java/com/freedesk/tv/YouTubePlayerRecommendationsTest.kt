package com.freedesk.tv

import com.freedesk.tv.youtube.YouTubeItem
import com.freedesk.tv.youtube.YouTubeRecommendationsDownGesture
import com.freedesk.tv.youtube.YouTubeRecommendationsDownGesture.Result
import com.freedesk.tv.youtube.youtubePlayerRecommendations
import org.junit.Assert.*
import org.junit.Test

class YouTubePlayerRecommendationsTest {
    @Test fun twoIndependentDownPressesOpenButHoldingAndRepeatingDoNot() {
        val gesture = YouTubeRecommendationsDownGesture()
        assertEquals(Result.ARM, gesture.down(0))
        assertEquals(Result.IGNORE, gesture.down(1))
        assertEquals(Result.IGNORE, gesture.down(8))
        assertEquals(Result.IGNORE, gesture.down(0))
        gesture.up()
        assertEquals(Result.OPEN, gesture.down(0))
        assertEquals(Result.IGNORE, gesture.down(1))
        gesture.up()
        assertEquals(Result.ARM, gesture.down(0))
    }

    @Test fun repeatWithoutAnInitialDownCannotArmAndResetStartsAnotherPair() {
        val gesture = YouTubeRecommendationsDownGesture()
        assertEquals(Result.IGNORE, gesture.down(1))
        gesture.up()
        assertEquals(Result.ARM, gesture.down(0))
        gesture.up(); gesture.reset()
        assertEquals(Result.ARM, gesture.down(0))
        gesture.reset()
        assertEquals(Result.ARM, gesture.down(0))
        gesture.up()
        assertEquals(Result.OPEN, gesture.down(0))
    }

    @Test fun recommendationWindowKeepsFiftyDistinctValidVideosInSourceOrder() {
        fun video(index: Int) = YouTubeItem(index.toString().padStart(11, '0'), "Owned $index")
        val source = listOf(video(0), YouTubeItem("bad", "Invalid"), video(1).copy(kind = "channel"),
            YouTubeItem("PLabcdefghij", "List", kind = "playlist")) + (1..80).flatMap { listOf(video(it), video(it)) }
        val result = youtubePlayerRecommendations(source, video(0).id)
        assertEquals(50, result.size)
        assertEquals((1..50).map { video(it).id }, result.map { it.id })
        assertTrue(result.all { it.kind == "video" })
        assertFalse(result.any { it.id == video(0).id })
    }

    @Test fun sparseRecommendationsKeepTheirActualCountAndRejectUrlShapedIds() {
        val item = YouTubeItem("abcdefghijk", "Owned")
        assertTrue(youtubePlayerRecommendations(emptyList(), "").isEmpty())
        assertTrue(youtubePlayerRecommendations(listOf(item), item.id).isEmpty())
        val result = youtubePlayerRecommendations(listOf(item, item.copy(title = "Duplicate"), item.copy(id = "https://youtu.be/abcdefghijk")), "")
        assertEquals(listOf(item), result)
    }
}
