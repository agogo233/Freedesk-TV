package com.freedesk.tv

import androidx.test.platform.app.InstrumentationRegistry
import com.freedesk.tv.youtube.*
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

class YouTubeRecommendationCountDeviceTest {
    @Test fun publicRecommendationGroupsFillTheWindow() = runBlocking<Unit> {
        assumeTrue(InstrumentationRegistry.getArguments().getString("youtubeRecommendationsProbe") == "true")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val proof = JSONObject().put("status", "running").put("credentialsRead", false)
        val file = File(context.filesDir, "youtube-recommendation-count-743.json")
        try {
            YouTubeTvProvider().use { provider ->
                val items = loadYouTubeRecommendations("LXb3EKWsInQ") { provider.recommendedVideos("LXb3EKWsInQ", it) }
                proof.put("count", items.size)
                assertEquals(items.size, items.map { it.id }.distinct().size)
                assertTrue("Expected more than the first three-item shelf", items.size > 3)
                assertTrue(items.size <= 50)
                proof.put("status", "passed")
            }
        } finally { file.writeText(proof.toString(2)) }
    }
}
