package com.freedesk.tv

import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import com.freedesk.tv.youtube.*
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/** Anonymous metadata only. Request counts are provider fetch calls, excluding client bootstrap. */
class YouTubeCatalogRegressionDeviceTest {
    @Test fun guestDefaultSearchHomeMusicAndRecommendationsHaveBoundedIndependentBatches() = runBlocking<Unit> {
        assumeTrue(InstrumentationRegistry.getArguments().getString("youtubeCatalogRegressionProbe") == "true")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val started = SystemClock.elapsedRealtime()
        val batches = JSONObject()
        val proof = JSONObject().put("status", "running").put("guest", true)
            .put("credentialsRead", false).put("rawCursorsExported", false).put("rawIdsExported", false)
            .put("requestCountIsProviderFetchCalls", true).put("batches", batches)
        val file = File(context.filesDir, "youtube-catalog-regression-742.json")
        var requests = 0
        var limitedBatches = 0
        fun save() {
            proof.put("elapsedMs", SystemClock.elapsedRealtime() - started).put("requestCount", requests)
                .put("limitedSourceBatches", limitedBatches)
            file.writeText(proof.toString(2))
        }
        fun record(page: YouTubePage, row: JSONObject, previous: Set<String>) {
            val ids = page.items.map { it.id }
            row.put("count", page.items.size).put("uniqueCount", ids.toSet().size)
                .put("validCount", page.items.count { it.kind == "video" && youtubeVideoId(it.id) == it.id && it.title.isNotBlank() })
                .put("newIds", ids.count { it !in previous }).put("cursorLength", page.next.length)
                .put("noticePresent", page.notice.isNotBlank())
                .put("noticeSourceExhausted", page.next.isBlank() && page.notice.startsWith("来源本批仅返回") && page.notice.endsWith("已加载全部可用内容"))
                .put("noticeLimitReached", page.notice.contains("达到本批请求或等待上限"))
                .put("noticePartialUnavailable", page.notice.contains("部分内容暂不可用"))
                .put("noticeWindowDateOrder", page.notice.contains("加载窗口") && page.notice.contains("日期"))
                .put("noticePublicDiscovery", page.notice.contains("公开") && page.notice.contains("发现目录"))
                .put("noticeNotPersonalized", page.notice.contains("非个性化"))
                .put("noticeKindMismatch", page.notice.startsWith("TV_MAIN_KIND_MISMATCH:"))
        }
        suspend fun batch(name: String, backend: String, batcher: YouTubeCatalogBatcher,
                          scope: String, cursor: String = "", previous: Set<String> = emptySet(),
                          fetch: suspend (String) -> YouTubePage): YouTubePage {
            val begin = SystemClock.elapsedRealtime()
            val row = JSONObject().put("status", "running").put("backend", backend)
                .put("count", 0).put("requestCount", 0).put("cursorLength", 0).put("newIds", 0)
            batches.put(name, row); save()
            try {
                val page = batcher.load(scope, cursor, previous, onPage = { partial ->
                    record(partial, row, previous); save()
                }) { token ->
                    row.put("requestCount", row.getInt("requestCount") + 1)
                    requests++; save(); fetch(token)
                }
                record(page, row, previous)
                row.put("elapsedMs", SystemClock.elapsedRealtime() - begin); save()
                assertTrue("Catalog batch returned no videos", page.items.isNotEmpty())
                assertTrue("Catalog batch exceeded its target", page.items.size <= 100)
                assertEquals("Invalid video metadata in catalog batch", page.items.size, row.getInt("validCount"))
                assertEquals("Duplicate videos in catalog batch", page.items.size, row.getInt("uniqueCount"))
                assertEquals("Next batch repeated previous videos", page.items.size, row.getInt("newIds"))
                assertFalse("Catalog kind mismatch notice", row.getBoolean("noticeKindMismatch"))
                if (page.items.size < 100) {
                    // Only an explicit terminal source notice explains a short batch; timeout/errors do not.
                    assertTrue("Short catalog batch lacks an explicit exhausted-source notice", row.getBoolean("noticeSourceExhausted"))
                    assertFalse("Short catalog batch contains a partial failure", row.getBoolean("noticePartialUnavailable"))
                    assertFalse("Short catalog batch reached its request/deadline limit", row.getBoolean("noticeLimitReached"))
                    limitedBatches++; row.put("status", "observed-source-exhausted")
                } else row.put("status", "passed")
                return page
            } catch (failure: Throwable) {
                row.put("status", "failed"); throw failure
            } finally {
                row.put("elapsedMs", SystemClock.elapsedRealtime() - begin); save()
            }
        }
        save()
        try {
            withTimeout(300_000) { YouTubeTvProvider().use { provider ->
                val searchFilter = YouTubeSearchFilter()
                val searchBackend = youtubeSearchBackend(searchFilter, false)
                val searchBatcher = YouTubeCatalogBatcher()
                val firstSearch = batch("searchFirst", searchBackend, searchBatcher, "search-default-date") {
                    provider.search("science", searchFilter, it, "")
                }
                assertTrue("Default search has no next batch", firstSearch.next.isNotBlank())
                batch("searchNext", searchBackend, searchBatcher, "search-default-date", firstSearch.next,
                    firstSearch.items.map { it.id }.toSet()) { provider.search("science", searchFilter, it, "") }

                batch("homeDefault", youtubeCatalogBackend("首页", searchFilter, false), YouTubeCatalogBatcher(), "home-default") {
                    provider.homeVideos("default", it, "")
                }
                val musicFilter = YouTubeMusicFilter()
                val musicDefaultBackend = youtubeMusicBackend("default", musicFilter)
                val musicBatcher = YouTubeCatalogBatcher()
                val firstMusic = batch("musicDefaultFirst", musicDefaultBackend, musicBatcher, "music-default") {
                    provider.topicVideos("音乐", "default", musicFilter, it, "")
                }
                assertTrue("Default music has no next batch", firstMusic.next.isNotBlank())
                batch("musicDefaultNext", musicDefaultBackend, musicBatcher, "music-default", firstMusic.next,
                    firstMusic.items.map { it.id }.toSet()) { provider.topicVideos("音乐", "default", musicFilter, it, "") }
                batch("musicChinese", youtubeMusicBackend("chinese", musicFilter), YouTubeCatalogBatcher(), "music-chinese") {
                    provider.topicVideos("音乐", "chinese", musicFilter, it, "")
                }

                val videoId = "LXb3EKWsInQ"
                val recommendationBegin = SystemClock.elapsedRealtime()
                val recommendations = JSONObject().put("status", "running").put("backend", "tv-next")
                    .put("count", 0).put("requestCount", 0).put("cursorLength", 0).put("newIds", 0)
                batches.put("recommendations", recommendations); save()
                try {
                    val items = loadYouTubeRecommendations(videoId) { token ->
                        requests++; recommendations.put("requestCount", recommendations.getInt("requestCount") + 1); save()
                        provider.recommendedVideos(videoId, token).also { page ->
                            recommendations.put("cursorLength", page.next.length).put("noticePresent", page.notice.isNotBlank())
                            save()
                        }
                    }
                    val valid = items.count { it.kind == "video" && youtubeVideoId(it.id) == it.id && it.title.isNotBlank() }
                    recommendations.put("count", items.size).put("uniqueCount", items.map { it.id }.toSet().size)
                        .put("validCount", valid).put("newIds", items.count { it.id != videoId }); save()
                    assertTrue("Public recommendations returned no videos", items.isNotEmpty())
                    assertTrue("Recommendations exceeded ten rows of five", items.size <= 50)
                    assertEquals("Invalid recommendation metadata", items.size, valid)
                    assertEquals("Duplicate recommendations", items.size, items.map { it.id }.toSet().size)
                    assertEquals("Recommendations include the playing video", items.size, items.count { it.id != videoId })
                    recommendations.put("status", "passed")
                } catch (failure: Throwable) {
                    recommendations.put("status", "failed"); throw failure
                } finally {
                    recommendations.put("elapsedMs", SystemClock.elapsedRealtime() - recommendationBegin); save()
                }
            } }
            proof.put("status", if (limitedBatches == 0) "passed" else "observed-source-exhausted")
        } catch (failure: Throwable) {
            proof.put("status", "failed"); throw failure
        } finally { save() }
    }
}
