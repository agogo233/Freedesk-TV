package com.freedesk.tv.youtube

import java.io.IOException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class YouTubeCatalogRoutingTest {
    @Test fun ordinaryVideoDateSearchUsesAnExplicitPublicWindowForBothAccountStates() {
        val ordinary = YouTubeSearchFilter()
        for (signed in listOf(false, true)) {
            assertEquals("tv-window-v2", youtubeSearchBackend(ordinary, signed))
            assertEquals("tv-typed-v1", youtubeSearchBackend(ordinary.copy(order = "relevance"), signed))
            assertEquals("data-api-v1", youtubeSearchBackend(ordinary.copy(type = "channel"), signed))
            assertEquals("data-api-v1", youtubeSearchBackend(ordinary.copy(type = "playlist"), signed))
        }
        assertTrue(ordinary.badge().contains("已加载窗口按日期"))
        assertFalse(ordinary.copy(days = 7).refreshed().badge().contains("已加载窗口"))
        assertEquals("tv-home-v2", youtubeCatalogBackend("首页", ordinary, true))
    }

    @Test fun preciseConditionsNeverSilentlyTurnIntoUnfilteredTvSearch() {
        val base = YouTubeSearchFilter()
        val exact = listOf(base.copy(days = 1).refreshed(), base.copy(duration = "short"), base.copy(live = true),
            base.copy(hd = true), base.copy(order = "viewCount"), base.copy(after = "2026-11-01T00:00:00Z"))
        for (filter in exact) for (signed in listOf(false, true)) {
            assertFalse(youtubeWindowDateSearch(filter))
            assertEquals("data-api-v1", youtubeSearchBackend(filter, signed))
        }
    }

    @Test fun unfilteredMusicCategoriesArePublicAndExactFiltersKeepTheirBackend() {
        for (topic in youtubeMusicTopics) {
            assertTrue(youtubeMusicBackend(topic.id, YouTubeMusicFilter()).startsWith("tv-"))
            for (filter in listOf(YouTubeMusicFilter(duration = "long"), YouTubeMusicFilter(days = 7).refreshedDate(),
                YouTubeMusicFilter(language = "en"))) {
                assertEquals("data-api-v1", youtubeMusicBackend(topic.id, filter))
            }
        }
        assertEquals("tv-live-feed-v1", youtubeLiveBackend("default"))
        assertEquals("data-api-v1", youtubeLiveBackend("music"))
        assertThrows(IllegalArgumentException::class.java) { youtubeMusicBackend("unknown", YouTubeMusicFilter()) }
    }

    @Test fun fullLengthTvCursorsPreserveProtocolScopeAndEveryOpaqueCharacter() {
        for (length in listOf(4096, 4097, 16384)) for (backend in listOf("browse", "search")) {
            val raw = ":+/=%?&".repeat(2400).take(length)
            val encoded = youtubeCatalogCursor("music-default", backend, raw)
            assertTrue(encoded.length <= YOUTUBE_TV_CATALOG_CURSOR_MAX_LENGTH)
            assertEquals(YouTubeCatalogCursor(backend, raw), youtubeCatalogCursor("music-default", encoded))
            assertThrows(IOException::class.java) { youtubeCatalogCursor("home-default", encoded) }
        }
        assertNull(youtubeCatalogCursor("home-default", ""))
        assertEquals("", youtubeCatalogCursor("home-default", "search", ""))
    }

    @Test fun foreignMalformedAndOversizedCursorsNeverChooseAnotherProtocol() {
        for (cursor in listOf("raw-old-cursor", "tv-catalog-742:home-default:unknown:opaque",
            "tv-catalog-742:home-default:search:", "tv-catalog-742:home-default:search",
            "tv-catalog-742:home-default:discovery:not-start", "tv-catalog-742:home-default:discovery:",
            "tv-catalog-742:home-default:search:" + "x".repeat(16385), "x".repeat(YOUTUBE_TV_CATALOG_CURSOR_MAX_LENGTH + 1))) {
            assertThrows(IOException::class.java) { youtubeCatalogCursor("home-default", cursor) }
        }
        assertThrows(IOException::class.java) { youtubeCatalogCursor("home-default", "browse", "x".repeat(16385)) }
        assertThrows(IllegalArgumentException::class.java) { youtubeCatalogCursor("home:other", "search", "next") }
        assertThrows(IOException::class.java) { youtubeCatalogCursor("home-default", "discovery", "") }
    }

    @Test fun onlyAnExhaustedBrowseFeedIntroducesTheFixedDiscoveryStartStage() {
        val scope = "music-default"
        val discovery = youtubeCatalogNextCursor(scope, "browse", "")
        assertEquals(YouTubeCatalogCursor("discovery", "start"), youtubeCatalogCursor(scope, discovery))
        assertEquals(YouTubeCatalogCursor("browse", "opaque-browse"),
            youtubeCatalogCursor(scope, youtubeCatalogNextCursor(scope, "browse", "opaque-browse")))
        assertEquals("", youtubeCatalogNextCursor(scope, "search", ""))
        assertThrows(IOException::class.java) { youtubeCatalogCursor("home-default", discovery) }
    }

    @Test fun aFiniteTwelveVideoFeedIsRetainedWhenDiscoveryFillsBothHundredItemBatches() = runBlocking {
        val scope = "music-default"
        fun rows(range: IntRange, title: String = "Owned discovery") = range.map { YouTubeItem(it.toString().padStart(11, '0'), title) }
        val requests = mutableListOf<String>()
        val fetch: suspend (String) -> YouTubePage = { cursor ->
            when (val route = youtubeCatalogCursor(scope, cursor)) {
                null -> {
                    requests += "browse"
                    YouTubePage(rows(0..11, "Owned original feed"), youtubeCatalogNextCursor(scope, "browse", ""))
                }
                YouTubeCatalogCursor("discovery", "start") -> {
                    requests += "discovery"
                    // Discovery repeats the original twelve; the production batcher must retain and deduplicate them.
                    YouTubePage(rows(0..149), youtubeCatalogNextCursor(scope, "search", "owned-page-two"))
                }
                YouTubeCatalogCursor("search", "owned-page-two") -> {
                    requests += "search"
                    YouTubePage(rows(150..249), youtubeCatalogNextCursor(scope, "search", ""))
                }
                else -> error("Unexpected owned catalog stage")
            }
        }
        val batcher = YouTubeCatalogBatcher()
        val first = batcher.load(scope, fetch = fetch)
        assertEquals(rows(0..11, "Owned original feed") + rows(12..99), first.items)
        assertEquals(listOf("browse", "discovery"), requests)
        val second = batcher.load(scope, first.next, first.items.map { it.id }.toSet(), fetch = fetch)
        assertEquals(rows(100..199), second.items)
        assertEquals(listOf("browse", "discovery", "search"), requests)
        assertEquals(200, (first.items + second.items).map { it.id }.distinct().size)
        assertTrue(second.next.isNotBlank()) // Remaining actual discovery rows stay in the bounded overflow.
    }
    @Test fun dramaRouteRestoresValidatedFiltersAndPlaylistParent() {
        val route = YouTubeRouteState(section = "短剧", dramaTopic = "古装", dramaRegion = "华语", dramaPlaylists = true)
        assertEquals(route, YouTubeRouteState.decode(route.encode()))
        val bad = org.json.JSONObject(route.encode()).put("dramaTopic", "invalid").put("dramaRegion", "invalid")
        assertEquals("全部", YouTubeRouteState.decode(bad.toString()).dramaTopic)
        assertEquals("不限", YouTubeRouteState.decode(bad.toString()).dramaRegion)
        assertTrue(youtubeDramaQuery("古装", "华语", false).contains("全集"))
        assertTrue(youtubeDramaQuery("全部", "英语", true).contains("short drama"))
    }
    @Test fun playlistCollectionThumbnailUsesPrimaryImageAndKeepsUrlValidation() {
        fun parsed(url: String): YouTubeItem {
            val card = org.json.JSONObject().put("contentId", "PLabcdefghijk").put("contentType", "LOCKUP_CONTENT_TYPE_PLAYLIST")
                .put("metadata", org.json.JSONObject("""{"lockupMetadataViewModel":{"title":{"content":"Owned playlist"}}}"""))
                .put("contentImage", org.json.JSONObject().put("collectionThumbnailViewModel", org.json.JSONObject().put("primaryThumbnail",
                    org.json.JSONObject().put("thumbnailViewModel", org.json.JSONObject().put("image", org.json.JSONObject().put("sources", org.json.JSONArray().put(org.json.JSONObject().put("url", url))))))))
            val json = org.json.JSONObject().put("contents", org.json.JSONObject().put("sectionListRenderer", org.json.JSONObject().put("contents",
                org.json.JSONArray().put(org.json.JSONObject().put("itemSectionRenderer", org.json.JSONObject().put("contents", org.json.JSONArray().put(org.json.JSONObject().put("lockupViewModel", card))))))))
            return parseTvSearchCatalog(json, "playlist").items.single()
        }
        assertEquals("https://i.ytimg.com/vi/abcdefghijk/hqdefault.jpg", parsed("https://i.ytimg.com/vi/abcdefghijk/hqdefault.jpg").thumbnail)
        assertEquals("", parsed("http://example.test/image.jpg").thumbnail)
        assertEquals("", parsed("https://user:password@example.test/image.jpg").thumbnail)
    }
}
