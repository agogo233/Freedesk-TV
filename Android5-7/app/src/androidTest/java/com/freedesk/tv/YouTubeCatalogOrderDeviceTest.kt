package com.freedesk.tv

import androidx.test.platform.app.InstrumentationRegistry
import com.freedesk.tv.youtube.*
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

class YouTubeCatalogOrderDeviceTest {
    @Test fun signedMetadataAndChannelPagesSortNewestFirst() = runBlocking<Unit> {
        assumeTrue(InstrumentationRegistry.getArguments().getString("youtubeSignedPlaybackProbe") == "true")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        YouTubeDeviceAuth(YouTubeAccountStore(context)).use { auth -> YouTubeTvProvider(context).use { provider ->
            val token = auth.accessToken()
            val search = provider.metadata(provider.page("HOW DOES A SPACESUIT WORK").items, token)
            fun verify(rows: List<YouTubeItem>): Int {
                val dates = rows.filter { it.kind == "video" }.mapNotNull { youtubePublishedInstant(it) }
                assertTrue("Need multiple exact publication dates", dates.size >= 2)
                assertTrue("Publication order must remain newest first", dates.zipWithNext().all { (a, b) -> a >= b })
                return dates.size
            }
            val searchCount = verify(mergeYouTubeCatalog(emptyList(), search, true))
            val id = search.first { it.channelId.matches(Regex("UC[A-Za-z0-9_-]{22}")) }.channelId
            val first = provider.channelVideos(id, "", token)
            val firstRows = provider.metadata(first.items, token)
            val second = if (first.next.isNotBlank()) provider.channelVideos(id, first.next, token) else YouTubePage(emptyList(), "")
            val secondRows = provider.metadata(second.items, token)
            val combined = mergeYouTubeCatalog(firstRows, secondRows, true)
            val channelCount = verify(combined)
            assertEquals((firstRows + secondRows).map { it.id }.distinct().size, combined.size)
            File(context.filesDir, "youtube-date-order-730.json").writeText(JSONObject().put("status", "passed")
                .put("searchDatedVideos", searchCount).put("channelDatedVideos", channelCount)
                .put("channelPages", if (secondRows.isEmpty()) 1 else 2).put("fullTimestampsRetained", combined.any { it.publishedAt.length > 10 })
                .put("newestFirst", true).put("duplicateIds", false).put("credentialsExported", false).toString(2))
        } }
    }
}
