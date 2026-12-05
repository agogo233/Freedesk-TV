package com.freedesk.tv

import androidx.test.platform.app.InstrumentationRegistry
import com.freedesk.tv.youtube.*
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/** Guest-only protocol observation. It never reads an account or resolves/plays media. */
class YouTubeTvCatalogDeviceTest {
    @Test fun guestTvPlaylistSearchAndBrowseHaveIndependentAdvancingPages() = runBlocking<Unit> {
        assumeTrue(InstrumentationRegistry.getArguments().getString("youtubeSignedPlaybackProbe") == "true")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val proof = JSONObject().put("status", "running").put("guest", true).put("dataApiUsed", false)
            .put("catalogRequests", 0).put("credentialsExported", false).put("rawResponsesExported", false)
        val file = File(context.filesDir, "youtube-tv-catalog-740.json")
        val started = android.os.SystemClock.elapsedRealtime()
        var requests = 0
        fun save() { proof.put("catalogRequests", requests).put("elapsedMs", android.os.SystemClock.elapsedRealtime() - started); file.writeText(proof.toString(2)) }
        fun counts(page: YouTubePage) = JSONObject().put("video", page.items.count { it.kind == "video" })
            .put("channel", page.items.count { it.kind == "channel" }).put("playlist", page.items.count { it.kind == "playlist" })
        suspend fun catalog(stage: String, fetch: suspend () -> YouTubePage): YouTubePage {
            check(requests < 4)
            requests++; proof.put("stage", stage); save()
            val page = fetch()
            val mismatch = page.notice.startsWith("TV_MAIN_KIND_MISMATCH:")
            proof.put("mainKindMismatch", mismatch); save()
            assertFalse("TV main results included another kind", mismatch)
            return page
        }
        save()
        try {
            withTimeout(60_000) { YouTubeTvProvider().use { provider ->
                val filter = YouTubeSearchFilter(type = "playlist", order = "relevance")
                val first = catalog("searchFirst") { provider.tvSearch("NASA", filter, "") }
                proof.put("searchFirstKinds", counts(first)); save()
                assertTrue("Guest search returned no playlists", first.items.isNotEmpty())
                assertTrue("Guest playlist search returned another item kind", first.items.all { it.kind == "playlist" && youtubePlaylistId(it.id) == it.id })
                assertTrue("Guest search has no continuation", first.next.isNotBlank())
                val second = catalog("searchNext") { provider.tvSearch("NASA", filter, first.next) }
                val newLists = second.items.count { item -> first.items.none { it.id == item.id } }
                proof.put("searchNextKinds", counts(second)).put("searchNextNewIds", newLists)
                    .put("searchCursorAdvanced", second.next.isNotBlank() && second.next != first.next); save()
                assertTrue("Guest continuation returned no playlists", second.items.isNotEmpty())
                assertTrue("Guest continuation returned another item kind", second.items.all { it.kind == "playlist" && youtubePlaylistId(it.id) == it.id })
                assertTrue("Guest search continuation did not advance", second.next.isNotBlank() && second.next != first.next)
                assertTrue("Guest search continuation repeated its ids", newLists > 0)
                val selected = (first.items + second.items).distinctBy { it.id }.maxByOrNull { item ->
                    Regex("\\d[\\d,]*").find(item.views)?.value?.replace(",", "")?.toLongOrNull() ?: 0L
                } ?: error("No public playlist candidate")
                proof.put("samplePlaylistId", selected.id)
                val videos = catalog("playlistFirst") { provider.tvPlaylistVideos(selected.id, "") }
                proof.put("playlistFirstKinds", counts(videos)); save()
                assertTrue("Guest playlist returned no videos", videos.items.isNotEmpty())
                assertTrue("Guest playlist returned another item kind", videos.items.all { it.kind == "video" && youtubeVideoId(it.id) == it.id })
                assertTrue("Guest playlist has no continuation", videos.next.isNotBlank())
                val nextVideos = catalog("playlistNext") { provider.tvPlaylistVideos(selected.id, videos.next) }
                val newVideos = nextVideos.items.count { item -> videos.items.none { it.id == item.id } }
                proof.put("playlistNextKinds", counts(nextVideos)).put("playlistNextNewIds", newVideos)
                    .put("playlistCursorAdvanced", nextVideos.next.isNotBlank() && nextVideos.next != videos.next)
                    .put("playlistTerminalObserved", nextVideos.next.isBlank()); save()
                assertTrue("Guest playlist continuation returned no videos", nextVideos.items.isNotEmpty())
                assertTrue("Guest playlist continuation returned another item kind", nextVideos.items.all { it.kind == "video" && youtubeVideoId(it.id) == it.id })
                assertTrue("Guest playlist continuation repeated its cursor", nextVideos.next.isBlank() || nextVideos.next != videos.next)
                assertTrue("Guest playlist continuation repeated its ids", newVideos > 0)
                assertEquals(4, requests)
                proof.put("status", "observed")
            } }
        } catch (failure: Throwable) {
            proof.put("status", "failed").put("failureType", failure.javaClass.simpleName)
            throw failure
        } finally { save() }
    }
}
