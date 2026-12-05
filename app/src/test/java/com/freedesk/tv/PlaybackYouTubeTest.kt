package com.freedesk.tv

import com.freedesk.tv.youtube.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.Locale
import javax.net.ssl.SSLException
import kotlinx.coroutines.*

class PlaybackYouTubeTest {
    private fun tvMainResults(vararg cards: JSONObject) = JSONObject().put("contents", JSONObject().put("sectionListRenderer",
        JSONObject().put("contents", JSONArray().put(JSONObject().put("itemSectionRenderer", JSONObject().put("contents", JSONArray(cards.toList())))))))

    private fun tvVideoCard(id: String) = JSONObject().put("videoRenderer", JSONObject().put("videoId", id)
        .put("title", JSONObject().put("simpleText", "Owned video")))

    private fun tvContinuation(token: String) = JSONObject().put("continuationItemRenderer", JSONObject().put("continuationEndpoint",
        JSONObject().put("continuationCommand", JSONObject().put("token", token))))

    @Test fun typedSearchBackendIsStableAcrossSignInAndDoesNotDropExactFilters() {
        for (type in listOf("video", "channel", "playlist")) {
            val basic = YouTubeSearchFilter(type = type, order = "relevance")
            assertEquals("tv-typed-v1", youtubeSearchBackend(basic, false))
            assertEquals("tv-typed-v1", youtubeSearchBackend(basic, true))
            for (exact in listOf(basic.copy(order = "date"), basic.copy(order = "viewCount"),
                basic.copy(days = 7, after = "2026-10-25T00:00:00Z"))) {
                assertEquals(if (type == "video" && exact.order == "date" && exact.days == 0) "tv-window-v2" else "data-api-v1", youtubeSearchBackend(exact, true))
            }
        }
        for (filter in listOf(YouTubeSearchFilter(order = "relevance", duration = "short"),
            YouTubeSearchFilter(order = "relevance", live = true), YouTubeSearchFilter(order = "relevance", hd = true))) {
            assertEquals("data-api-v1", youtubeSearchBackend(filter, true))
            assertEquals("data-api-v1", youtubeSearchBackend(filter, false))
        }
        assertEquals("tv-window-v2", youtubeSearchBackend(YouTubeSearchFilter(), false))
        assertEquals("tv-window-v2", youtubeSearchBackend(YouTubeSearchFilter(), true))
        assertEquals("tv-playlist-v1", youtubeCatalogBackend("播放列表", YouTubeSearchFilter(), false))
        assertEquals("tv-playlist-v1", youtubeCatalogBackend("播放列表", YouTubeSearchFilter(), true))
        val tv = YouTubePageCacheKey.create("account", "搜索|tv-typed-v1", "NASA", "same", "")
        val api = YouTubePageCacheKey.create("account", "搜索|data-api-v1", "NASA", "same", "")
        assertNotEquals(tv, api)
    }

    @Test fun tvSearchBodiesUseVerifiedTypeParamsAndRejectUnsupportedFiltersBeforeRequests() {
        val params = mapOf("video" to "EgIQAQ%3D%3D", "channel" to "EgIQAg%3D%3D", "playlist" to "EgIQAw%3D%3D")
        for ((type, value) in params) {
            val filter = YouTubeSearchFilter(type = type, order = "relevance")
            val first = youtubeTvSearchBody(" NASA ", filter, "")
            assertEquals(setOf("query", "params"), first.keys().asSequence().toSet())
            assertEquals("NASA", first.getString("query")); assertEquals(value, first.getString("params"))
            val next = youtubeTvSearchBody("NASA", filter, "owned-cursor+=&?")
            assertEquals(setOf("continuation"), next.keys().asSequence().toSet())
            assertEquals("owned-cursor+=&?", next.getString("continuation"))
        }
        val relevant = YouTubeSearchFilter(order = "relevance")
        val unsupported = listOf(YouTubeSearchFilter(), relevant.copy(order = "viewCount"), relevant.copy(duration = "short"),
            relevant.copy(days = 7).refreshed(), relevant.copy(live = true), relevant.copy(hd = true), relevant.copy(after = "2026-10-01T00:00:00Z"))
        for (filter in unsupported) for (cursor in listOf("", "owned-next"))
            assertThrows(IllegalArgumentException::class.java) { youtubeTvSearchBody("NASA", filter, cursor) }
        for (query in listOf("", "  ", "x".repeat(201), "NA\tSA"))
            assertThrows(IllegalArgumentException::class.java) { youtubeTvSearchBody(query, relevant, "") }
        assertEquals(16384, youtubeTvSearchBody("NASA", relevant, "x".repeat(16384)).getString("continuation").length)
        assertThrows(IllegalArgumentException::class.java) { youtubeTvSearchBody("NASA", relevant, "x".repeat(16385)) }
        val playlist = youtubeTvPlaylistBody("PLabcdefghij", "")
        assertEquals(setOf("browseId"), playlist.keys().asSequence().toSet()); assertEquals("VLPLabcdefghij", playlist.getString("browseId"))
        assertEquals(setOf("continuation"), youtubeTvPlaylistBody("PLabcdefghij", "next").keys().asSequence().toSet())
        for (id in listOf("tiny", "PLwith space", "https://example.com/list", "P".repeat(101)))
            assertThrows(IllegalArgumentException::class.java) { youtubeTvPlaylistBody(id, "") }
        assertThrows(IllegalArgumentException::class.java) { youtubeTvPlaylistBody("PLabcdefghij", "x".repeat(16385)) }
    }

    @Test fun typedTvSearchKeepsRealCardKindsAndNeverDescendsIntoPlaylistPreviews() {
        val channel = JSONObject().put("channelRenderer", JSONObject().put("channelId", "UCabcdefghijklmnopqrstuv")
            .put("title", JSONObject().put("simpleText", "Owned channel")))
        val playlist = JSONObject().put("playlistRenderer", JSONObject().put("playlistId", "PLabcdefghij")
            .put("title", JSONObject().put("simpleText", "Owned playlist")).put("videoCountText", JSONObject().put("simpleText", "240 videos"))
            .put("contents", JSONArray().put(tvVideoCard("preview0001")).put(tvContinuation("preview-cursor"))))
        val response = tvMainResults(tvVideoCard("abcdefghijk"), playlist, channel, JSONObject(playlist.toString()), tvContinuation("main-cursor"))
            .put("sidebar", tvMainResults(tvVideoCard("sidebar0001"), tvContinuation("sidebar-cursor")))
            .put("menu", tvMainResults(tvVideoCard("menuvideo01"), tvContinuation("menu-cursor")))
        val videos = parseTvSearchCatalog(response, "video")
        assertEquals(listOf("abcdefghijk"), videos.items.map { it.id }); assertEquals("main-cursor", videos.next)
        assertEquals("TV_MAIN_KIND_MISMATCH:3", videos.notice)
        val channels = parseTvSearchCatalog(response, "channel")
        assertEquals(listOf("UCabcdefghijklmnopqrstuv"), channels.items.map { it.id }); assertEquals("channel", channels.items.single().kind)
        assertEquals(channels.items.single().id, channels.items.single().channelId)
        val playlists = parseTvSearchCatalog(response, "playlist")
        assertEquals(listOf("PLabcdefghij"), playlists.items.map { it.id }); assertEquals("240 videos", playlists.items.single().views)
        assertEquals("main-cursor", playlists.next)
        val invalid = tvMainResults(tvVideoCard("bad"), JSONObject().put("channelRenderer", JSONObject().put("channelId", "not-a-channel").put("title", "Owned")),
            JSONObject().put("playlistRenderer", JSONObject().put("playlistId", "tiny").put("title", "Owned")))
        for (kind in listOf("video", "channel", "playlist")) assertTrue(parseTvSearchCatalog(invalid, kind).items.isEmpty())
        assertThrows(IllegalArgumentException::class.java) { parseTvSearchCatalog(response, "unknown") }
    }

    @Test fun tvTilesAndModernLockupsPreserveTypedIdsWithoutPlayingPlaylistFirstVideo() {
        fun card(wrapper: String, family: String, type: String, id: String) = JSONObject().put(wrapper,
            JSONObject().put("contentType", "${family}_CONTENT_TYPE_${type.uppercase(Locale.ROOT)}").put("contentId", id)
                .put("metadata", JSONObject().put(if (wrapper == "tileRenderer") "tileMetadataRenderer" else "lockupMetadataViewModel",
                    JSONObject().put("title", JSONObject().put(if (wrapper == "tileRenderer") "simpleText" else "content", "Owned card"))))
                .put("onSelectCommand", JSONObject().put("watchEndpoint", JSONObject().put("playlistId", id)
                    .put("videoId", if (type == "playlist") "preview0001" else if (type == "video") id else ""))))
        for ((wrapper, family) in listOf("tileRenderer" to "TILE", "lockupViewModel" to "LOCKUP")) {
            val response = tvMainResults(card(wrapper, family, "video", "abcdefghijk"), card(wrapper, family, "channel", "UCabcdefghijklmnopqrstuv"),
                card(wrapper, family, "playlist", "PLabcdefghij"), tvContinuation("next"))
            assertEquals(listOf("abcdefghijk"), parseTvSearchCatalog(response, "video").items.map { it.id })
            assertEquals(listOf("UCabcdefghijklmnopqrstuv"), parseTvSearchCatalog(response, "channel").items.map { it.id })
            val lists = parseTvSearchCatalog(response, "playlist")
            assertEquals(listOf("PLabcdefghij"), lists.items.map { it.id }); assertEquals("playlist", lists.items.single().kind)
        }
    }

    @Test fun tvTileGenericMetadataSupportsHeaderFallbackWithoutInventingStructuredFields() {
        fun metadata(title: String, vararg labels: JSONObject) = JSONObject().put("title", JSONObject().put("simpleText", title))
            .put("lines", JSONArray().put(JSONObject().put("lineRenderer", JSONObject().put("items", JSONArray(labels.map {
                JSONObject().put("lineItemRenderer", JSONObject().put("text", it))
            })))))
        fun label(value: String) = JSONObject().put("simpleText", value)
        fun tile(id: String) = JSONObject().put("contentType", "TILE_CONTENT_TYPE_VIDEO").put("contentId", id)
        val owner = JSONObject().put("runs", JSONArray().put(JSONObject().put("text", "Public\u0000 channel")
            .put("navigationEndpoint", JSONObject().put("browseEndpoint", JSONObject().put("browseId", "UCabcdefghijklmnopqrstuv")))))
        val normal = tile("abcdefghijk").put("metadata", JSONObject().put("tileMetadataRenderer",
            metadata("Direct title", owner, label("2 days ago"), label(" Public channel "), label("\u0000\t\u202e"))))
            .put("header", JSONObject().put("tileHeaderRenderer", JSONObject().put("thumbnailOverlays", JSONArray()
                .put(JSONObject().put("tileMetadataRenderer", metadata("Unused header title", label("1K views"), label("2 days ago")))))))
            .put("menu", tvMainResults(tvVideoCard("menuvideo01"), tvContinuation("menu-cursor")))
        val v4 = tile("12345678901").put("header", JSONObject().put("tileHeaderRenderer", JSONObject().put("thumbnailOverlays", JSONArray()
            .put(JSONObject().put("tileMetadataRenderer", metadata("Header title", label("Header channel"), label("3 days ago"), label("2K views")))))))
        val page = parseTvSearchCatalog(tvMainResults(JSONObject().put("tileRenderer", normal), JSONObject().put("tileRenderer", v4), tvContinuation("main-next")), "video")
        assertEquals(listOf("abcdefghijk", "12345678901"), page.items.map { it.id })
        assertEquals(listOf("Direct title", "Header title"), page.items.map { it.title })
        assertEquals(listOf("Public channel · 2 days ago · 1K views", "Header channel · 3 days ago · 2K views"), page.items.map { it.metadataText })
        assertEquals("main-next", page.next)
        for (item in page.items) {
            assertEquals("", item.channel); assertEquals("", item.channelId); assertEquals("", item.published)
            assertEquals("", item.publishedAt); assertEquals("", item.views)
            assertFalse(item.metadataText.any(Char::isISOControl)); assertFalse(item.metadataText.contains('\u202e'))
        }
    }

    @Test fun tvLockupGenericMetadataReadsOnlyRowsAndBoundsLabelsWithoutMenuPreviews() {
        fun part(value: JSONObject) = JSONObject().put("text", value)
        val parts = JSONArray().put(part(JSONObject().put("content", "Public channel")))
            .put(part(JSONObject().put("runs", JSONArray().put(JSONObject().put("text", "4 days ")).put(JSONObject().put("text", "ago")))))
            .put(part(JSONObject().put("simpleText", " Public channel "))).put(part(JSONObject().put("content", "\u0000 \t")))
        val rows = JSONArray().put(JSONObject().put("metadataParts", parts)).put(JSONObject().put("metadataParts", JSONArray()
            .put(part(JSONObject().put("content", "5K views")))))
        val metadata = JSONObject().put("title", JSONObject().put("content", "Lockup title"))
            .put("metadata", JSONObject().put("contentMetadataViewModel", JSONObject().put("metadataRows", rows)))
            .put("menuButton", tvMainResults(tvVideoCard("preview0001"), tvContinuation("preview-cursor")))
        val record = JSONObject().put("contentType", "LOCKUP_CONTENT_TYPE_VIDEO").put("contentId", "abcdefghijk")
            .put("metadata", JSONObject().put("lockupMetadataViewModel", metadata))
        val response = tvMainResults(JSONObject().put("lockupViewModel", record), tvContinuation("main-next"))
        val page = parseTvSearchCatalog(response, "video")
        assertEquals(listOf("abcdefghijk"), page.items.map { it.id }); assertEquals("main-next", page.next)
        val item = page.items.single()
        assertEquals("Public channel · 4 days ago · 5K views", item.metadataText)
        assertEquals("", item.channel); assertEquals("", item.channelId); assertEquals("", item.published)
        assertEquals("", item.publishedAt); assertEquals("", item.views)
        rows.put(JSONObject().put("metadataParts", JSONArray().put(part(JSONObject().put("content", "z".repeat(600))))))
        val bounded = parseTvSearchCatalog(response, "video").items.single().metadataText
        assertEquals(400, bounded.length); assertTrue(bounded.startsWith(item.metadataText + " · "))
    }

    @Test fun tvPlaylistVideosPreservePositionOrderAndIgnoreOtherCardKindsAndNestedMenus() {
        fun row(id: String, date: String) = JSONObject().put("playlistVideoRenderer", JSONObject().put("videoId", id)
            .put("title", JSONObject().put("simpleText", "Owned video")).put("publishedTimeText", JSONObject().put("simpleText", date))
            .put("menu", tvMainResults(tvVideoCard("menuvideo01"), tvContinuation("menu-cursor"))))
        val response = tvMainResults(row("abcdefghijk", "2020-01-01"), row("12345678901", "2025-01-01"), row("abcdefghijk", "2020-01-01"),
            row("bad", "2026-01-01"), JSONObject().put("playlistRenderer", JSONObject().put("playlistId", "PLabcdefghij").put("title", "Owned list")
                .put("contents", JSONArray().put(tvVideoCard("preview0001")))), tvContinuation("list-next"))
        val page = parseTvPlaylistCatalog(response)
        assertEquals(listOf("abcdefghijk", "12345678901"), page.items.map { it.id }); assertTrue(page.items.all { it.kind == "video" })
        assertEquals("2020-01-01", page.items.first().published); assertEquals("list-next", page.next)
        assertEquals(page.items, mergeYouTubeCatalog(emptyList(), page.items, youtubeCatalogNewestFirst("播放列表", YouTubeSearchFilter(), true)))
        val tvColumns = JSONObject().put("contents", JSONObject().put("twoColumnRenderer", JSONObject()
            .put("leftColumn", tvMainResults(tvVideoCard("preview0001")).getJSONObject("contents"))
            .put("rightColumn", response.getJSONObject("contents"))))
        assertEquals(page.items.map { it.id }, parseTvPlaylistCatalog(tvColumns).items.map { it.id })
    }

    @Test fun tvMainCursorCandidatesRejectDifferentShelvesAndAllowRepeatedSameValue() {
        fun token(value: String) = JSONObject().put("nextContinuationData", JSONObject().put("continuation", value))
        fun response(rootCursor: String, shelfCursor: String): JSONObject {
            val shelf = JSONObject().put("shelfRenderer", JSONObject().put("content", JSONObject().put("horizontalListRenderer", JSONObject()
                .put("items", JSONArray().put(tvVideoCard("abcdefghijk")).put(tvContinuation(shelfCursor)))
                .put("continuations", JSONArray().put(token(shelfCursor))))))
            return tvMainResults(shelf).apply {
                getJSONObject("contents").getJSONObject("sectionListRenderer")
                    .put("continuations", JSONArray().put(token(rootCursor)))
            }
        }
        val conflicting = response("owned-root-cursor", "owned-shelf-cursor")
        val failure = assertThrows(IOException::class.java) { parseTvSearchCatalog(conflicting, "video") }
        assertFalse(failure.message.orEmpty().contains("owned-root-cursor"))
        assertFalse(failure.message.orEmpty().contains("owned-shelf-cursor"))
        assertThrows(IOException::class.java) { parseTvPlaylistCatalog(conflicting) }
        val same = response("owned-shared-cursor", "owned-shared-cursor")
        val page = parseTvSearchCatalog(same, "video")
        assertEquals(listOf("abcdefghijk"), page.items.map { it.id })
        assertEquals("owned-shared-cursor", page.next)
        assertEquals(page, parseTvPlaylistCatalog(same))
    }

    @Test fun tvContinuationActionsRejectUnboundMultipleUpdatesAcrossBothEnvelopes() {
        fun action(wrapper: String, target: String, video: String, cursor: String) = JSONObject().put(wrapper, JSONObject()
            .put("targetId", target).put("continuationItems", JSONArray().put(tvVideoCard(video)).put(tvContinuation(cursor))))
        val append = action("appendContinuationItemsAction", "owned-main-target", "abcdefghijk", "owned-append-cursor")
        val reload = action("reloadContinuationItemsCommand", "owned-other-target", "12345678901", "owned-reload-cursor")
        val together = JSONObject().put("onResponseReceivedCommands", JSONArray().put(append).put(reload))
        assertThrows(IOException::class.java) { parseTvSearchCatalog(together, "video") }
        assertThrows(IOException::class.java) { parseTvPlaylistCatalog(together) }
        val split = JSONObject().put("onResponseReceivedActions", JSONArray().put(append))
            .put("onResponseReceivedCommands", JSONArray().put(reload))
        assertThrows(IOException::class.java) { parseTvSearchCatalog(split, "video") }
        val sameEntry = JSONObject().put("onResponseReceivedActions", JSONArray().put(JSONObject()
            .put("appendContinuationItemsAction", append.getJSONObject("appendContinuationItemsAction"))
            .put("reloadContinuationItemsCommand", reload.getJSONObject("reloadContinuationItemsCommand"))))
        assertThrows(IOException::class.java) { parseTvSearchCatalog(sameEntry, "video") }
        val beyondLimit = JSONObject().put("onResponseReceivedCommands", JSONArray((0..16).map { index ->
            when (index) { 0 -> append; 16 -> reload; else -> JSONObject() }
        }))
        assertThrows(IOException::class.java) { parseTvSearchCatalog(beyondLimit, "video") }
        val single = parseTvSearchCatalog(JSONObject().put("onResponseReceivedCommands", JSONArray().put(reload)), "video")
        assertEquals(listOf("12345678901"), single.items.map { it.id })
        assertEquals("owned-reload-cursor", single.next)
    }

    @Test fun tvContinuationRootsRejectMultipleKnownMainListsWithoutSelectingFirst() {
        fun root(id: String) = JSONObject().put("contents", JSONArray().put(tvVideoCard(id)))
        val continuations = JSONObject().put("horizontalListContinuation", root("abcdefghijk"))
            .put("gridContinuation", root("12345678901"))
        val ambiguous = JSONObject().put("continuationContents", continuations)
        assertThrows(IOException::class.java) { parseTvSearchCatalog(ambiguous, "video") }
        assertThrows(IOException::class.java) { parseTvPlaylistCatalog(ambiguous) }
        continuations.remove("horizontalListContinuation")
        assertEquals(listOf("12345678901"), parseTvSearchCatalog(ambiguous, "video").items.map { it.id })
        assertEquals(listOf("12345678901"), parseTvPlaylistCatalog(ambiguous).items.map { it.id })
    }

    @Test fun typedTvContinuationsStayInMainResultsAndHonorResourceBounds() {
        val row = tvVideoCard("abcdefghijk")
        val continued = JSONObject().put("continuationContents", JSONObject().put("itemSectionContinuation", JSONObject()
            .put("contents", JSONArray().put(row)).put("continuations", JSONArray().put(JSONObject().put("nextContinuationData", JSONObject().put("continuation", "item-next"))))))
        assertEquals("item-next", parseTvSearchCatalog(continued, "video").next)
        val appended = JSONObject().put("onResponseReceivedCommands", JSONArray().put(JSONObject().put("appendContinuationItemsAction", JSONObject()
            .put("continuationItems", JSONArray().put(row).put(tvContinuation("append-next"))))))
        assertEquals(listOf("abcdefghijk"), parseTvSearchCatalog(appended, "video").items.map { it.id })
        assertEquals("append-next", parseTvSearchCatalog(appended, "video").next)
        val columns = JSONObject().put("contents", JSONObject().put("twoColumnSearchResultsRenderer", JSONObject()
            .put("primaryContents", tvMainResults(row, tvContinuation("primary-next")).getJSONObject("contents"))
            .put("secondaryContents", tvMainResults(tvVideoCard("sidebar0001"), tvContinuation("wrong")).getJSONObject("contents"))))
        assertEquals(listOf("abcdefghijk"), parseTvSearchCatalog(columns, "video").items.map { it.id })
        assertEquals("primary-next", parseTvSearchCatalog(columns, "video").next)
        val nonMain = JSONObject().put("sidebar", tvMainResults(row, tvContinuation("wrong"))).put("menu", tvMainResults(row)).put("videoRenderer", row.getJSONObject("videoRenderer"))
        assertTrue(parseTvSearchCatalog(nonMain, "video").items.isEmpty()); assertEquals("", parseTvSearchCatalog(nonMain, "video").next)
        val emptyMain = tvMainResults(tvContinuation("cursor-without-results"))
        assertEquals("", parseTvSearchCatalog(emptyMain, "video").next)
        assertEquals(16384, parseTvSearchCatalog(tvMainResults(row, tvContinuation("x".repeat(16384))), "video").next.length)
        assertThrows(IOException::class.java) { parseTvSearchCatalog(tvMainResults(row, tvContinuation("x".repeat(16385))), "video") }
        assertThrows(IOException::class.java) { parseTvSearchCatalog(JSONObject().put("error", JSONObject().put("code", 403)), "video") }
        val atLimit = tvMainResults(*(0 until 150).map { tvVideoCard(it.toString().padStart(11, '0')) }.toTypedArray())
        assertEquals(150, parseTvSearchCatalog(atLimit, "video").items.size)
        assertEquals("", parseTvSearchCatalog(atLimit, "video").notice)
        assertThrows(IOException::class.java) { parseTvSearchCatalog(tvMainResults(*(0 until 151).map { tvVideoCard(it.toString().padStart(11, '0')) }.toTypedArray()), "video") }
        var deep = row
        repeat(40) { deep = JSONObject().put("sectionListRenderer", JSONObject().put("contents", JSONArray().put(deep))) }
        assertThrows(IOException::class.java) { parseTvSearchCatalog(JSONObject().put("contents", deep), "video") }
        val excessive = JSONObject().put("contents", JSONArray((0 until 10010).map { JSONObject() }))
        assertThrows(IOException::class.java) { parseTvSearchCatalog(excessive, "video") }
        val excessiveScalars = JSONObject().put("contents", JSONArray((0 until 10010).map { if (it % 2 == 0) JSONObject.NULL else it }))
        assertThrows(IOException::class.java) { parseTvSearchCatalog(excessiveScalars, "video") }
    }

    @Test fun onlineSuggestionsUseFixedAnonymousRequestAndIsolatedHttpConfiguration() {
        val request = youtubeSuggestionsRequest(" NASA & space ")
        assertEquals("GET", request.method); assertNull(request.body)
        assertEquals("https", request.url.scheme); assertEquals("clients1.google.com", request.url.host)
        assertEquals("/complete/search", request.url.encodedPath)
        assertEquals(setOf("client", "ds", "xhr", "oe", "xssi", "q"), request.url.queryParameterNames)
        for ((name, value) in mapOf("client" to "youtube-lr", "ds" to "yt", "xhr" to "t", "oe" to "utf-8", "xssi" to "t", "q" to "NASA & space"))
            assertEquals(value, request.url.queryParameter(name))
        for (name in listOf("Authorization", "Cookie", "X-Goog-Visitor-Id")) assertNull(request.header(name))
        assertTrue(request.headers.names().none { it.contains("token", true) || it.contains("key", true) })
        for (query in listOf("", "   ", "x".repeat(201), "NA\tSA", "NA\u0000SA", "NA\u007fSA"))
            assertThrows(IllegalArgumentException::class.java) { youtubeSuggestionsRequest(query) }
        assertEquals(200, youtubeSuggestionsRequest("x".repeat(200)).url.queryParameter("q")?.length)
        val http = youtubeSuggestionsHttp()
        try {
            assertSame(okhttp3.CookieJar.NO_COOKIES, http.cookieJar)
            assertSame(okhttp3.Authenticator.NONE, http.authenticator); assertSame(okhttp3.Authenticator.NONE, http.proxyAuthenticator)
            assertFalse(http.followRedirects); assertFalse(http.followSslRedirects); assertFalse(http.retryOnConnectionFailure)
            assertEquals(3000, http.callTimeoutMillis); assertNull(http.cache)
            assertTrue(http.interceptors.isEmpty()); assertTrue(http.networkInterceptors.isEmpty())
        } finally { http.dispatcher.executorService.shutdownNow(); http.connectionPool.evictAll() }
    }

    @Test fun suggestionsRequireMatchingEchoAndStrictJsonWithOnlyTheFixedXssiPrefix() {
        val body = "[\"NASA\",[[\"nasa live\"],[\"nasa news\"]]]"
        val expected = listOf("nasa live", "nasa news")
        assertEquals(expected, parseYouTubeSuggestions(body, " NASA "))
        assertEquals(expected, parseYouTubeSuggestions(")]}'\n" + body, "NASA"))
        for (invalid in listOf(body + "alert(1)", "callback($body)", ")]}'" + body, "while(1);" + body,
                "{}", "[\"NASA\",{}]", "[\"NASA\"]", "[\"nasa\",[[\"wrong echo\"]]]", "[\"other\",[[\"wrong query\"]]]"))
            assertTrue(parseYouTubeSuggestions(invalid, "NASA").isEmpty())
        assertTrue(parseYouTubeSuggestions("[\"NASA\",[\"not a row\",null,17,true,{},[]]]", "NASA").isEmpty())
    }

    @Test fun suggestionsBoundUtf8BytesRowsAndOutputAndDeduplicateWithRootLocale() {
        assertEquals(16 * 1024, YOUTUBE_SUGGESTIONS_MAX_BYTES)
        fun response(rows: List<Any?>) = JSONArray().put("NASA").put(JSONArray(rows)).toString()
        val originalLocale = Locale.getDefault()
        try {
            Locale.setDefault(Locale.forLanguageTag("tr-TR"))
            val rows = listOf(JSONArray().put(" I "), JSONArray().put("i"), JSONArray().put(" "), JSONArray().put("bad\tvalue"),
                JSONArray().put("bad\u007fvalue"), JSONArray().put(17), JSONArray().put(true), JSONArray().put(JSONObject.NULL),
                JSONArray().put("a".repeat(201)), JSONArray().put("a".repeat(200)))
            assertEquals(listOf("I", "a".repeat(200)), parseYouTubeSuggestions(response(rows), "NASA"))
        } finally { Locale.setDefault(originalLocale) }
        val many = response((0 until 12).map { JSONArray().put("$it" + "x".repeat(220)) })
        val limited = parseYouTubeSuggestions(many, "NASA")
        assertEquals(6, limited.size); assertTrue(limited.all { it.length == 200 })
        assertEquals((0 until 6).map { "$it" }, limited.map { it.take(1) })
        assertTrue(parseYouTubeSuggestions(response(List(50) { JSONArray().put(17) } + listOf(JSONArray().put("too late"))), "NASA").isEmpty())
        val small = response(listOf(JSONArray().put("ok")))
        val atLimit = small + " ".repeat(YOUTUBE_SUGGESTIONS_MAX_BYTES - small.toByteArray(Charsets.UTF_8).size)
        assertEquals(listOf("ok"), parseYouTubeSuggestions(atLimit, "NASA"))
        assertTrue(parseYouTubeSuggestions(atLimit + " ", "NASA").isEmpty())
        val multibyte = response(listOf(JSONArray().put("航".repeat(6000))))
        assertTrue(multibyte.length < YOUTUBE_SUGGESTIONS_MAX_BYTES)
        assertTrue(parseYouTubeSuggestions(multibyte, "NASA").isEmpty())
    }

    @Test fun directMediaNonceIsScopedAndPreservesSignatureAndSequence() {
        val original = "https://r1.googlevideo.com/videoplayback?sig=fake-signature&sq=15"
        val updated = tvMediaPlaybackNonce(original, "owned_fake_nonce").toHttpUrl()
        assertEquals("owned_fake_nonce", updated.queryParameter("cpn")); assertEquals(1, updated.queryParameterValues("cpn").size)
        assertEquals("fake-signature", updated.queryParameter("sig")); assertEquals("15", updated.queryParameter("sq"))
        for (value in listOf("", "sabr://owned/1", "https://www.youtube.com/api/timedtext", "https://example.com/videoplayback", "http://r1.googlevideo.com/videoplayback", "https://r1.googlevideo.com/api/manifest/test"))
            assertEquals(value, tvMediaPlaybackNonce(value, "owned_fake_nonce"))
        assertEquals(original + "&cpn=server", tvMediaPlaybackNonce(original + "&cpn=server", "owned_fake_nonce"))
    }
    @Test fun searchFiltersAreSentToServiceAndDateBoundaryStaysFixedAcrossPages() {
        val filter = YouTubeSearchFilter(order = "viewCount", duration = "long", days = 30, live = true, hd = true).refreshed()
        val first = youtubeSearchUrl(" NASA & space ", filter, "")
        val next = youtubeSearchUrl(" NASA & space ", filter, "next+=&?")
        assertEquals("NASA & space", first.queryParameter("q"))
        assertEquals("viewCount", first.queryParameter("order")); assertEquals("long", first.queryParameter("videoDuration"))
        assertEquals("live", first.queryParameter("eventType")); assertEquals("high", first.queryParameter("videoDefinition"))
        assertEquals(first.queryParameter("publishedAfter"), next.queryParameter("publishedAfter"))
        assertEquals("next+=&?", next.queryParameter("pageToken")); assertEquals("50", next.queryParameter("maxResults"))
        assertEquals(filter, YouTubeSearchFilter.decode(filter.encode()))
        assertNull(youtubeSearchUrl("NASA", YouTubeSearchFilter(type = "channel"), "").queryParameter("videoDuration"))
        assertTrue(runCatching { YouTubeSearchFilter(type = "channel", hd = true) }.isFailure)
        assertTrue(runCatching { youtubeSearchUrl("x", YouTubeSearchFilter(days = 7), "") }.isFailure)
    }
    @Test fun searchRoutePreservesServiceConditionsAndOldSnapshotsRemainValid() {
        val filter = YouTubeSearchFilter(type = "channel", order = "relevance", days = 7).refreshed()
        val route = YouTubeRouteState(section = "搜索", query = "science", searchFilter = filter)
        assertEquals(filter, YouTubeRouteState.decode(route.encode()).searchFilter)
        assertEquals(YouTubeSearchFilter(), YouTubeRouteState.decode("{\"section\":\"搜索\",\"query\":\"old\"}").searchFilter)
        assertEquals(YouTubeSearchFilter(type = "playlist"), YouTubeSearchFilter.decode("{\"type\":\"playlist\"}"))
    }
    @Test fun playlistSearchClearsVideoOnlyConditionsAndKeepsDateBoundaryAcrossPages() {
        val video = YouTubeSearchFilter(order = "relevance", duration = "long", days = 7, live = true, hd = true).refreshed()
        val playlist = video.forType("playlist")
        assertEquals("playlist", playlist.type); assertEquals("any", playlist.duration)
        assertFalse(playlist.live); assertFalse(playlist.hd)
        assertEquals(video.after, playlist.after); assertEquals(video.days, playlist.days); assertEquals(video.order, playlist.order)
        assertEquals(playlist, YouTubeSearchFilter.decode(playlist.encode()))
        assertTrue(playlist.badge().contains("播放列表"))
        val first = youtubeSearchUrl("NASA", playlist, "")
        val next = youtubeSearchUrl("NASA", playlist, "next+=&?")
        assertEquals("playlist", first.queryParameter("type")); assertEquals("50", first.queryParameter("maxResults"))
        assertEquals(first.queryParameter("publishedAfter"), next.queryParameter("publishedAfter"))
        assertEquals("next+=&?", next.queryParameter("pageToken"))
        for (name in listOf("videoDuration", "eventType", "videoDefinition")) assertNull(first.queryParameter(name))
        assertTrue(runCatching { YouTubeSearchFilter(type = "playlist", duration = "short") }.isFailure)
        assertTrue(runCatching { YouTubeSearchFilter(type = "playlist", live = true) }.isFailure)
        assertTrue(runCatching { YouTubeSearchFilter(type = "playlist", hd = true) }.isFailure)
    }

    @Test fun playlistSearchRejectsMismatchedKindsAndBoundsServicePages() {
        fun row(kind: String, id: String) = JSONObject().put("id", JSONObject().put("kind", "youtube#$kind")
            .put(when (kind) { "channel" -> "channelId"; "playlist" -> "playlistId"; else -> "videoId" }, id))
            .put("snippet", JSONObject().put("title", "A &amp; B").put("channelId", "UCabcdefghijklmnopqrstuv"))
        val rows = JSONArray().put(row("video", "M7lc1UVf-VE")).put(row("channel", "UCabcdefghijklmnopqrstuv"))
            .put(row("playlist", "PLabcdefghij")).put(row("playlist", "tiny")).put(row("playlist", "https://example.com/list"))
        // A mismatched response must not turn a video/channel id into a playlist card.
        val response = JSONObject().put("items", rows).put("nextPageToken", "next")
        val page = parseTvSearchPage(response, "playlist")
        assertEquals(listOf("PLabcdefghij"), page.items.map { it.id })
        assertEquals("playlist", page.items.single().kind); assertEquals("A & B", page.items.single().title)
        assertEquals("next", page.next)
        assertEquals(listOf("M7lc1UVf-VE"), parseTvSearchPage(response, "video").items.map { it.id })
        assertEquals(listOf("UCabcdefghijklmnopqrstuv"), parseTvSearchPage(response, "channel").items.map { it.id })
        val excessive = JSONArray((0 until 80).map { row("playlist", "PL" + it.toString().padStart(10, '0')) })
        assertEquals(50, parseTvSearchPage(JSONObject().put("items", excessive), "playlist").items.size)
        assertThrows(IllegalArgumentException::class.java) { parseTvSearchPage(response, "unknown") }
        assertThrows(IllegalArgumentException::class.java) { parseTvSearchPage(JSONObject(response.toString()).put("nextPageToken", "x".repeat(4097)), "playlist") }
    }

    @Test fun playlistItemsUseReadOnlyEndpointAndKeepServiceOrderWithVideoDates() {
        val url = youtubePlaylistItemsUrl("PLabcdefghij", "next+=&?")
        assertEquals("https", url.scheme); assertEquals("www.googleapis.com", url.host)
        assertEquals("/youtube/v3/playlistItems", url.encodedPath)
        assertEquals("PLabcdefghij", url.queryParameter("playlistId")); assertEquals("50", url.queryParameter("maxResults"))
        assertEquals("snippet,contentDetails", url.queryParameter("part")); assertEquals("next+=&?", url.queryParameter("pageToken"))
        assertNull(url.queryParameter("key")); assertNull(url.queryParameter("order"))
        for (id in listOf("tiny", "PLwith space", "https://example.com/list", "P".repeat(101))) {
            assertNull(youtubePlaylistId(id))
            assertThrows(IllegalArgumentException::class.java) { youtubePlaylistItemsUrl(id, "") }
        }
        assertEquals("P".repeat(10), youtubePlaylistId("P".repeat(10)))
        assertEquals("P".repeat(100), youtubePlaylistId("P".repeat(100)))
        assertThrows(IllegalArgumentException::class.java) { youtubePlaylistItemsUrl("PLabcdefghij", "x".repeat(4097)) }
        fun row(video: String, date: String) = JSONObject().put("snippet", JSONObject().put("title", "Owned")
            .put("publishedAt", "2026-10-30T00:00:00Z").put("resourceId", JSONObject().put("videoId", video)))
            .put("contentDetails", JSONObject().put("videoPublishedAt", date))
        val json = JSONObject().put("items", JSONArray().put(row("abcdefghijk", "2020-01-01T00:00:00Z"))
            .put(row("bad", "2026-01-01T00:00:00Z")).put(row("12345678901", "2025-01-01T00:00:00Z")))
            .put("nextPageToken", "next")
        val page = parseTvPlaylistPage(json)
        assertEquals(listOf("abcdefghijk", "12345678901"), page.items.map { it.id })
        assertTrue(page.items.all { it.kind == "video" })
        assertEquals("2020-01-01T00:00:00Z", page.items.first().publishedAt); assertEquals("2020-01-01", page.items.first().published)
        assertEquals("next", page.next)
        val undated = row("abcdefghijk", "").apply { remove("contentDetails") }
        val mismatch = row("12345678901", "2025-01-01T00:00:00Z").apply {
            getJSONObject("snippet").getJSONObject("resourceId").put("kind", "youtube#playlist")
        }
        val undatedPage = parseTvPlaylistPage(JSONObject().put("items", JSONArray().put(undated).put(mismatch)))
        assertEquals(listOf("abcdefghijk"), undatedPage.items.map { it.id })
        assertEquals("", undatedPage.items.single().publishedAt); assertEquals("", undatedPage.items.single().published)
        val excessive = JSONArray((0 until 80).map { row(it.toString().padStart(11, '0'), "2020-01-01T00:00:00Z") })
        assertEquals(50, parseTvPlaylistPage(JSONObject().put("items", excessive)).items.size)
        assertThrows(IllegalArgumentException::class.java) { parseTvPlaylistPage(JSONObject(json.toString()).put("nextPageToken", "x".repeat(4097))) }
        val keepOrder = youtubeCatalogNewestFirst("播放列表", YouTubeSearchFilter(), true)
        assertFalse(keepOrder)
        assertEquals(page.items.map { it.id }, mergeYouTubeCatalog(emptyList(), page.items, keepOrder).map { it.id })
        assertTrue(youtubeCatalogNewestFirst("搜索", YouTubeSearchFilter(), false))
        assertFalse(youtubeCatalogNewestFirst("搜索", YouTubeSearchFilter(type = "playlist"), true))
        assertFalse(youtubeCatalogNewestFirst("搜索", YouTubeSearchFilter(order = "relevance"), true))
        assertFalse(youtubeCatalogNewestFirst("历史", YouTubeSearchFilter(), true))
        assertFalse(youtubeCatalogNewestFirst("订阅", YouTubeSearchFilter(), true))
        assertTrue(youtubeCatalogNewestFirst("首页", YouTubeSearchFilter(), true))
    }

    @Test fun playlistBatchesKeepHundredDistinctListsAndResumeWithoutVideoCards() = runBlocking {
        val batcher = YouTubeCatalogBatcher(); var requests = 0
        suspend fun fetch(cursor: String): YouTubePage {
            val index = cursor.toIntOrNull() ?: 0; requests++
            val lists = (index * 50 until (index + 1) * 50).map { YouTubeItem("PL" + it.toString().padStart(10, '0'), "Owned", kind = "playlist") }
            return YouTubePage(listOf(YouTubeItem("M7lc1UVf-VE", "Not a playlist")) + lists + lists.take(1), if (index < 3) (index + 1).toString() else "")
        }
        val first = batcher.load("search:playlist", kind = "playlist", fetch = ::fetch)
        assertEquals(100, first.items.size); assertEquals(2, requests)
        val next = batcher.load("search:playlist", first.next, first.items.map { it.id }.toSet(), kind = "playlist", fetch = ::fetch)
        assertEquals(100, next.items.size); assertEquals(4, requests); assertEquals("", next.next)
        assertTrue((first.items + next.items).all { it.kind == "playlist" })
        assertEquals((0 until 200).map { "PL" + it.toString().padStart(10, '0') }, (first.items + next.items).map { it.id })
        assertTrue(youtubeAppendQueue(emptyList(), first.items).isEmpty())
        assertTrue(youtubeQueueForSelection(emptyList(), false, first.items, first.items.first().id).isEmpty())
    }

    @Test fun playlistRouteRetainsDeepParentAnchorWindowAndOldSnapshotsRemainCompatible() {
        val parents = (0 until 1200).map { YouTubeItem("PL" + it.toString().padStart(10, '0'), "Owned list", kind = "playlist", metadataText = "Generic list $it") }
        val selected = parents[1100]
        val route = YouTubeRouteState(section = "播放列表", query = "science", searchFilter = YouTubeSearchFilter(type = "playlist"),
            anchor = "videoabcdefghijk", items = listOf(YouTubeItem("abcdefghijk", "Owned video", metadataText = "Public channel · 2 days ago")),
            playlist = selected.id, playlistTitle = selected.title, playlistParent = "搜索", playlistParentAnchor = "playlist" + selected.id,
            playlistParentItems = parents)
        val encoded = route.encode(); val restored = YouTubeRouteState.decode(encoded)
        assertEquals("播放列表", restored.section); assertEquals("", restored.channel)
        assertEquals(selected.id, restored.playlist); assertEquals(selected.title, restored.playlistTitle)
        assertEquals("搜索", restored.playlistParent); assertEquals(route.playlistParentAnchor, restored.playlistParentAnchor)
        assertEquals(route.query, restored.query); assertEquals(route.searchFilter, restored.searchFilter)
        assertEquals(route.items, restored.items); assertEquals(100, restored.playlistParentItems.size)
        assertTrue(restored.playlistParentItems.any { "playlist" + it.id == restored.playlistParentAnchor })
        assertEquals(parents.drop(1051).take(100), restored.playlistParentItems)
        assertFalse(encoded.contains("continuation")); assertFalse(encoded.contains("pageToken"))
        val channel = route.copy(section = "频道", channel = "UCabcdefghijklmnopqrstuv", parent = "播放列表",
            channelParentAnchor = route.anchor)
        val restoredChannel = YouTubeRouteState.decode(channel.encode())
        assertEquals("播放列表", restoredChannel.parent); assertEquals(route.playlist, restoredChannel.playlist)
        assertEquals(route.anchor, restoredChannel.channelParentAnchor)
        assertEquals(restored.playlistParentItems, restoredChannel.playlistParentItems)
        val legacy = YouTubeRouteState.decode("{\"section\":\"搜索\",\"query\":\"old\"}")
        assertEquals("搜索", legacy.section); assertEquals("old", legacy.query); assertEquals("", legacy.playlist)
        assertTrue(legacy.playlistParentItems.isEmpty()); assertEquals("", legacy.channelParentAnchor)
        val invalid = YouTubeRouteState.decode(JSONObject(encoded).put("playlist", "https://example.com/list").toString())
        assertEquals("", invalid.playlist); assertNotEquals("播放列表", invalid.section)
    }
    @Test fun localSearchHistoryDeduplicatesPromotesAndBoundsStoredQueries() {
        val history = (0..40).map { "Search $it" }
        val promoted = youtubeSearchHistory(history, " SEARCH 12 ")
        assertEquals(30, promoted.size); assertEquals("SEARCH 12", promoted.first())
        assertEquals(1, promoted.count { it.equals("search 12", true) })
        assertEquals(200, youtubeSearchHistory(emptyList(), "q".repeat(210)).single().length)
        assertEquals(emptyList<String>(), youtubeSearchHistory(emptyList(), "  "))
    }
    @Test fun defaultFormatRoundTripsAllFourFieldsAndRejectsInvalidPreferences() {
        val profile = TvDefaultFormat(2160, 60, "HDR10", "vp09")
        assertEquals("2160|60|HDR10|vp09", tvFormatPreference(profile.option()))
        assertEquals(profile, TvDefaultFormat.parse(tvFormatPreference(profile.option())))
        assertEquals(3840, profile.option().width)
        assertNull(TvDefaultFormat.parse("2160|0|HDR10|vp09")); assertNull(TvDefaultFormat.parse("9999|60||avc1"))
        assertNull(TvDefaultFormat.parse("not-a-profile"))
    }
    @Test fun preferredLanguageOrderMatchesExactThenRegionAndUsesSafeFallback() {
        val values = listOf(TvAudioOption("english", "", "en-US"), TvAudioOption("chinese", "", "zh-Hans"), TvAudioOption("british", "", "en-GB"))
        assertEquals("british", tvPreferredLanguage(values, listOf("en-GB", "zh")) { it.language }?.id)
        assertEquals("chinese", tvPreferredLanguage(values, listOf("zh-CN", "en")) { it.language }?.id)
        assertNull(tvPreferredLanguage(values, listOf("ja")) { it.language })
        assertEquals(listOf("en-us", "zh"), tvLanguageList(listOf(" EN_us ", "en-US", "zh", "https://bad")))
        assertEquals(listOf("he", "id"), tvLanguageList(listOf("iw", "he", "in", "id")))
        assertTrue(youtubeLanguages.keys.containsAll(listOf("ar", "ru", "he", "zh", "en")))
    }

    @Test fun captionPreferenceCanExcludeAutomaticAndRefreshMatchesLanguageRatherThanExpiredId() {
        val automatic = TvCaption("old-auto", "auto", "zh", "https://example.com/owned-auto", true)
        val human = TvCaption("old-human", "human", "en-US", "https://example.com/owned-human")
        assertSame(human, tvPreferredCaption(listOf(automatic, human), true, listOf("zh", "en"), false))
        assertSame(automatic, tvPreferredCaption(listOf(automatic, human), true, listOf("zh"), true))
        assertNull(tvPreferredCaption(listOf(automatic, human), false, listOf("en"), true))
        val renewed = TvCaption("new-human", "new", "en-US", "https://example.com/renewed")
        assertSame(renewed, tvMatchingCaption(listOf(renewed, automatic), human))
        assertNull(tvMatchingCaption(listOf(renewed), null))
    }

    @Test fun channelPreferenceOnlyOverridesExplicitFieldsAndCanUseSourceDefaultLanguage() {
        val global = TvPlaybackPreference(1.25f, false, listOf("zh", "en"))
        assertEquals(global, tvChannelPreference(global, TvChannelPreference()))
        assertEquals(TvPlaybackPreference(.75f, true, listOf("zh", "en")), tvChannelPreference(global, TvChannelPreference(.75f, true)))
        assertEquals(emptyList<String>(), tvChannelPreference(global, TvChannelPreference(languages = emptyList())).languages)
        assertEquals(listOf("en"), tvChannelPreference(global, TvChannelPreference(languages = listOf("en"))).languages)
    }

    @Test fun musicRouteRetainsSubcategoryAndValidatedServerFilters() {
        val route = YouTubeRouteState(section = "音乐", musicTopic = "jazz", liveTopic = "gaming", musicFilter = YouTubeMusicFilter("medium", 7, "en", "2026-10-24T00:00:00Z"))
        assertEquals(route, YouTubeRouteState.decode(route.encode()))
        val bad = JSONObject(route.encode()).put("musicDuration", "arbitrary").put("musicTopic", "unknown")
        val restored = YouTubeRouteState.decode(bad.toString())
        assertEquals("default", restored.musicTopic); assertEquals(YouTubeMusicFilter(), restored.musicFilter)
        assertEquals("gaming", restored.liveTopic)
    }

    @Test fun hundredItemBatchesKeepOverflowWithoutSkippingOrDuplicatingVideos() = runBlocking {
        val batcher = YouTubeCatalogBatcher(); var requests = 0
        suspend fun fetch(cursor: String): YouTubePage {
            requests++; val index = cursor.toIntOrNull() ?: 0
            return YouTubePage((index * 70 until (index + 1) * 70).map { YouTubeItem(it.toString(), "fixture") }, if (index < 3) (index + 1).toString() else "")
        }
        val first = batcher.load("home", fetch = ::fetch)
        assertEquals(100, first.items.size); assertEquals(2, requests)
        val second = batcher.load("home", first.next, first.items.map { it.id }.toSet(), fetch = ::fetch)
        assertEquals(100, second.items.size)
        val third = batcher.load("home", second.next, (first.items + second.items).map { it.id }.toSet(), fetch = ::fetch)
        assertEquals(80, third.items.size); assertEquals("", third.next); assertTrue(third.notice.contains("80/100"))
        assertEquals((0 until 280).map { it.toString() }, (first.items + second.items + third.items).map { it.id })
    }

    @Test fun hundredItemBatchKeepsPartialResultsAndRejectsExpiredOrWrongRouteCursor() = runBlocking {
        var now = 0L; val batcher = YouTubeCatalogBatcher { now }
        val first = batcher.load("music") { YouTubePage((0 until 150).map { YouTubeItem(it.toString(), "fixture") }, "") }
        assertThrows(IllegalStateException::class.java) { runBlocking { batcher.load("live", first.next) { error("must not fetch") } } }
        now = 120_001
        assertThrows(IllegalStateException::class.java) { runBlocking { batcher.load("music", first.next) { error("must not fetch") } } }
        var requests = 0
        val partial = batcher.load("retry") { if (++requests > 1) throw IOException("owned failure") else YouTubePage(listOf(YouTubeItem("a", "fixture")), "retry") }
        assertEquals(1, partial.items.size); assertEquals("retry", partial.next); assertTrue(partial.notice.isNotBlank())
    }

    @Test fun manualQueueSurvivesUnrelatedCatalogPlaybackAndAppendReportsRealCapacity() {
        val queue = (0 until 99).map { YouTubeItem(it.toString(), "fixture") }
        val catalog = (90 until 1200).map { YouTubeItem(it.toString(), "fixture") }
        assertEquals(queue, youtubeQueueForSelection(queue, true, catalog, "1100"))
        assertTrue(youtubeQueueForSelection(queue, false, catalog, "1100").any { it.id == "1100" })
        val appended = youtubeAppendQueue(queue, catalog)
        assertEquals(100, appended.size); assertEquals(1, appended.size - queue.size)
        assertEquals(100, appended.distinctBy { it.id }.size)
        assertEquals(appended, youtubeAppendQueue(appended, catalog))
    }

    @Test fun queueEditingMovesOnlySelectedItemAndDoesNotWrapAtEnds() {
        val queue = listOf("a", "b", "c").map { YouTubeItem(it, it) }
        assertEquals(listOf("b", "a", "c"), youtubeMoveQueue(queue, "b", -1).map { it.id })
        assertEquals(listOf("a", "c", "b"), youtubeMoveQueue(queue, "b", 1).map { it.id })
        assertEquals(queue, youtubeMoveQueue(queue, "a", -1))
        assertEquals(queue, youtubeMoveQueue(queue, "c", 1))
        assertEquals(queue, youtubeMoveQueue(queue, "absent", 1))
    }

    @Test fun liveOffersOnlyImplementedTransportsWithoutChangingVodChoices() {
        val mp4 = TvStreamOption("owned", "", 360, "https://r1.googlevideo.com/videoplayback", mime = "video/mp4")
        assertTrue(tvLiveStreamCompatible(mp4))
        assertFalse(tvLiveStreamCompatible(mp4.copy(mime = "video/webm")))
        assertFalse(tvLiveStreamCompatible(mp4.copy(video = "sabr://owned/video")))
        assertTrue(tvLiveStreamCompatible(mp4.copy(mime = "application/x-mpegURL")))
        assertFalse(tvLiveStreamCompatible(mp4.copy(audio = "https://r1.googlevideo.com/videoplayback?mime=audio%2Fwebm")))
    }

    @Test fun liveSequenceOnlyChangesTheSelectedMediaSequence() {
        val origin = "https://r1.googlevideo.com/videoplayback?owned=1&sq=10".toHttpUrl()
        val next = youtubeLiveSequenceUrl(origin, 11)
        assertEquals("1", next.queryParameter("owned")); assertEquals("11", next.queryParameter("sq"))
        assertEquals(11L, youtubeLiveSequence(mapOf("x-sequence-num" to listOf("11"))))
        assertNull(youtubeLiveSequence(mapOf("X-Sequence-Num" to listOf("-1"))))
        assertThrows(IllegalArgumentException::class.java) { youtubeLiveSequenceUrl("https://example.com/videoplayback".toHttpUrl(), 11) }
    }

    @Test fun endedBroadcastIsNotTreatedAsCurrentLive() {
        val json = JSONObject().put("videoDetails", JSONObject().put("isLiveContent", true).put("lengthSeconds", "3600"))
        assertFalse(tvIsLive(json))
        json.getJSONObject("videoDetails").put("lengthSeconds", "0"); assertTrue(tvIsLive(json))
        json.getJSONObject("videoDetails").put("isLiveContent", false); assertFalse(tvIsLive(json))
    }

    @Test fun reelContinuationUsesSequenceCommandNotCommentCursor() {
        val json = JSONObject().put("sequenceParams", "old")
            .put("continuationEndpoint", JSONObject().put("continuationCommand", JSONObject().put("request", "CONTINUATION_REQUEST_TYPE_REEL_WATCH_SEQUENCE").put("token", "next")))
        assertEquals("shorts:next", parseReelCatalog(json).next)
        assertEquals("", parseReelCatalog(JSONObject().put("continuationEndpoint", JSONObject().put("continuationCommand", JSONObject().put("request", "CONTINUATION_REQUEST_TYPE_BROWSE").put("token", "comments")))).next)
    }
    @Test fun routeSnapshotRestoresSelectedDeepCatalogWithoutMediaCredentials() {
        val items = (0 until 1200).map { YouTubeItem(it.toString().padStart(11, '0'), "Title") }
        val route = YouTubeRouteState("短视频", anchor = "video" + items[1100].id, items = items)
        val restored = YouTubeRouteState.decode(route.encode())
        assertEquals("短视频", restored.section); assertEquals(route.anchor, restored.anchor)
        assertEquals(100, restored.items.size); assertTrue(restored.items.any { "video" + it.id == route.anchor })
        assertEquals(YouTubeRouteState(), YouTubeRouteState.decode("invalid"))
        assertFalse(route.encode().contains("continuation"))
    }

    @Test fun routeSnapshotBoundsGenericMetadataAndKeepsLegacyRowsCompatible() {
        val route = YouTubeRouteState(section = "搜索", items = listOf(YouTubeItem("abcdefghijk", "Owned video", metadataText = "x".repeat(401))))
        val encoded = route.encode()
        assertEquals("x".repeat(400), JSONObject(encoded).getJSONArray("items").getJSONObject(0).getString("metadataText"))
        assertEquals("x".repeat(400), YouTubeRouteState.decode(encoded).items.single().metadataText)
        val edited = JSONObject(encoded).apply { getJSONArray("items").getJSONObject(0).put("metadataText", "y".repeat(401)) }
        assertEquals("y".repeat(400), YouTubeRouteState.decode(edited.toString()).items.single().metadataText)
        edited.getJSONArray("items").getJSONObject(0).remove("metadataText")
        assertEquals("", YouTubeRouteState.decode(edited.toString()).items.single().metadataText)
    }

    @Test fun largeCatalogQueueContainsEverySelectedBoundary() {
        val items = (0 until 1200).map { YouTubeItem(it.toString(), "fixture") }
        for (index in listOf(0, 99, 100, 1199)) {
            val queue = youtubeQueueWindow(items, index.toString())
            assertEquals(100, queue.size); assertTrue(queue.any { it.id == index.toString() })
        }
        assertTrue(youtubeQueueWindow(items, "absent").isEmpty())
    }
    @Test fun firstPageIsPublishedBeforeNextRequest() = runBlocking {
        var published = false; var requests = 0
        loadYouTubeHomeBatch(onPage = { published = true }) {
            if (++requests == 2) assertTrue(published)
            YouTubePage(listOf(YouTubeItem(requests.toString(), "fixture")), if (requests < 4) requests.toString() else "")
        }
        assertEquals(4, requests)
    }
    @Test fun shortsNeverIncludesOrdinarySubscriptionCards() {
        val short = JSONObject().put("videoId", "abcdefghijk").put("title", JSONObject().put("simpleText", "Short"))
        val ordinary = JSONObject().put("videoId", "12345678901").put("title", JSONObject().put("simpleText", "Long"))
        val response = JSONObject().put("shortsShelfRenderer", JSONObject().put("videoRenderer", short)).put("videoRenderer", ordinary)
        assertEquals(listOf("abcdefghijk"), tvShortsCatalog(response).items.map { it.id })
    }

    @Test fun homeBatchFillsFourTimesDistinctVideosAndKeepsTheNextCursor() = runBlocking {
        var requests = 0
        val batch = loadYouTubeHomeBatch { cursor ->
            val page = cursor.toIntOrNull() ?: 0; requests++
            val start = if (page == 0) 0 else page * 3 - 1
            YouTubePage((start until start + 3).map { YouTubeItem(it.toString(), "") }, (page + 1).toString())
        }
        assertEquals(3, batch.baseVideos); assertEquals(12, batch.targetVideos)
        assertTrue(batch.page.items.size >= 12); assertEquals(batch.page.items.size, batch.page.items.map { it.id }.distinct().size)
        assertEquals(5, requests); assertEquals("5", batch.page.next)
    }
    @Test fun homeBatchStopsCursorCyclesAndRetainsPartialResultsForRetry() = runBlocking {
        var requests = 0
        val cycle = loadYouTubeHomeBatch { requests++; YouTubePage(listOf(YouTubeItem("owned", "")), "same") }
        assertEquals(2, requests); assertEquals(1, cycle.page.items.size); assertEquals("", cycle.page.next)
        requests = 0
        val partial = loadYouTubeHomeBatch { cursor ->
            if (++requests > 1) throw IOException("owned failure")
            YouTubePage(listOf(YouTubeItem("owned", "")), "retry")
        }
        assertEquals(1, partial.page.items.size); assertEquals("retry", partial.page.next)
        assertTrue(partial.page.notice.isNotBlank())
        assertTrue(youtubeHomeTopics.size >= 12); assertEquals(youtubeHomeTopics.size, youtubeHomeTopics.map { it.id }.distinct().size)
    }
    @Test fun videosSortByExactPublicationTimeWithStableUnknownsAndChannelSlots() {
        val old = YouTubeItem("old", "", published = "2026-10-28", publishedAt = "2026-10-28T01:00:00Z")
        val newer = old.copy(id = "new", publishedAt = "2026-10-28T10:00:00+08:00")
        val channel = YouTubeItem("channel", "", kind = "channel")
        val missing = YouTubeItem("unknown", "", published = "直播中")
        val invalid = missing.copy(id = "invalid", published = "2026-02-30")
        val rows = youtubeNewestFirst(listOf(missing, channel, old, invalid, newer, old.copy(id = "tie")))
        assertEquals(listOf("new", "channel", "old", "tie", "unknown", "invalid"), rows.map { it.id })
    }
    @Test fun relativePublicationLabelsUseCalendarDatesAndUnrecognizedLabelsStayUnknown() {
        val now = java.time.Instant.parse("2026-10-28T12:00:00Z")
        assertEquals(java.time.Instant.parse("2026-09-28T12:00:00Z"), youtubePublishedInstant(YouTubeItem("", "", published = "1个月前"), now))
        assertEquals(java.time.Instant.parse("2026-10-14T12:00:00Z"), youtubePublishedInstant(YouTubeItem("", "", published = "Streamed 2 weeks ago"), now))
        assertEquals(java.time.Instant.parse("2026-10-28T00:00:00Z"), youtubePublishedInstant(YouTubeItem("", "", published = "2026年10月28日"), now))
        assertNull(youtubePublishedInstant(YouTubeItem("", "", published = "即将首播"), now))
    }
    @Test fun publicationFormatSelectionKeepsStrictDatesAndFallbackOrder() {
        val now = java.time.Instant.parse("2026-10-28T12:00:00Z")
        val midnight = java.time.Instant.parse("2026-10-28T00:00:00Z")
        for (text in listOf("2026-10-28", "2026/10/28", "2026年10月28日", "Oct 28, 2026", "2026-10-28T01:00:00+01:00")) {
            assertEquals(text, midnight, youtubePublishedInstant(YouTubeItem("", "", published = text), now))
        }
        for (text in listOf("2026-02-29", "2026/2/29", "2026年2月29日", "Feb 29, 2026", "2026-10-28T00:00:00", "2026-10-28 trailing")) {
            assertNull(text, youtubePublishedInstant(YouTubeItem("", "", published = text), now))
        }
        val item = YouTubeItem("", "", publishedAt = "2026-02-29", published = "Oct 28, 2026")
        assertEquals(midnight, youtubePublishedInstant(item, now))
        assertEquals(now, youtubePublishedInstant(item.copy(publishedAt = "2026-10-28T12:00:00Z"), now))
        assertEquals(java.time.Instant.parse("2026-10-27T12:00:00Z"),
            youtubePublishedInstant(item.copy(published = "发布于 1天前（已修改）"), now))
        assertEquals(java.time.Instant.parse("+10000-10-28T00:00:00Z"),
            youtubePublishedInstant(item.copy(published = "+10000-10-28"), now))
    }
    @Test fun pageMergingReordersAcrossPagesUpdatesMetadataAndPreservesHistoryMode() {
        val old = YouTubeItem("old", "old", publishedAt = "2025-01-01T00:00:00Z")
        val latest = old.copy(id = "latest", publishedAt = "2026-10-28T00:00:00Z")
        val middle = old.copy(id = "middle", publishedAt = "2026-05-01T00:00:00Z")
        val rows = mergeYouTubeCatalog(listOf(old, latest), listOf(middle, old.copy(title = "updated", publishedAt = "")), true)
        assertEquals(listOf("latest", "middle", "old"), rows.map { it.id })
        assertEquals("updated", rows.last().title); assertEquals(old.publishedAt, rows.last().publishedAt)
        assertEquals(listOf("old", "latest", "middle"), mergeYouTubeCatalog(listOf(old, latest), listOf(middle), false).map { it.id })
    }
    @Test fun requestDateCachePreservesTieSlotsAndRefreshesRelativeOrderAndMetadata() {
        val cache = YouTubeCatalogDateCache()
        val first = java.time.Instant.parse("2026-03-30T12:00:00Z")
        val second = java.time.Instant.parse("2026-04-02T12:00:00Z")
        val relative = YouTubeItem("relative", "relative", published = "1个月前")
        val exact = YouTubeItem("exact", "exact", publishedAt = "2026-03-01T00:00:00Z")
        val tie = exact.copy(id = "tie")
        val channel = relative.copy(id = "channel", kind = "channel")
        val unknown = relative.copy(id = "unknown", published = "直播中")
        val initial = listOf(relative, channel, unknown, exact, tie)
        val sorted = cache.merge(emptyList(), initial, first)
        assertEquals(listOf("exact", "channel", "tie", "relative", "unknown"), sorted.map { it.id })
        assertEquals(sorted, mergeYouTubeCatalog(emptyList(), initial, true, first))
        val shifted = cache.merge(sorted, emptyList(), second)
        assertEquals(listOf("relative", "channel", "exact", "tie", "unknown"), shifted.map { it.id })
        val metadata = relative.copy(title = "updated", publishedAt = "2025-01-02T00:00:00Z")
        val updated = cache.merge(shifted, listOf(metadata), second)
        assertEquals(mergeYouTubeCatalog(shifted, listOf(metadata), true, second), updated)
        assertEquals("updated", updated.single { it.id == relative.id }.title)
        assertEquals(listOf("exact", "channel", "tie", "relative", "unknown"), updated.map { it.id })
    }
    @Test fun mediaRedirectsStayOnValidatedMediaOrAvatarRoutes() {
        val from = "https://rr1---sn-owned.googlevideo.com/videoplayback?id=owned".toHttpUrl()
        assertNotNull(youtubeMediaRedirect(from, "https://rr2---sn-owned.googlevideo.com/videoplayback?id=new"))
        for (url in listOf("https://evil.example/videoplayback", "http://rr2.googlevideo.com/videoplayback", "https://rr2.googlevideo.com:444/videoplayback", "https://rr2.googlevideo.com/not-media")) assertNull(youtubeMediaRedirect(from, url))
        assertNotNull(youtubeMediaRedirect("https://yt3.ggpht.com/avatar".toHttpUrl(), "https://yt3.googleusercontent.com/avatar"))
        assertNull(youtubeMediaRedirect("https://www.youtube.com/api/timedtext".toHttpUrl(), "https://www.youtube.com/watch"))
    }
    @Test fun queueModesRespectEndsAndRandomNeverRepeatsCurrent() {
        assertNull(tvNextQueueIndex(2, 3, "next")); assertEquals(0, tvNextQueueIndex(2, 3, "loop"))
        assertNull(tvNextQueueIndex(0, 3, "reverse")); assertEquals(1, tvNextQueueIndex(2, 3, "reverse"))
        assertNull(tvNextQueueIndex(-1, 3, "loop")); assertNull(tvNextQueueIndex(0, 0, "loop"))
        assertNull(tvNextQueueIndex(0, 1, "random")); assertNull(tvNextQueueIndex(0, 3, "exit"))
        for (random in listOf(Int.MIN_VALUE, -1, 0, 1, Int.MAX_VALUE)) assertTrue(tvNextQueueIndex(1, 3, "random", random) in listOf(0, 2))
    }
    @Test fun storyboardChoosesBoundedGridAndSelectsExactCell() {
        val root = JSONObject().put("storyboards", JSONObject().put("playerStoryboardSpecRenderer", JSONObject().put("spec",
            "https://i.ytimg.com/sb/owned/storyboard_L\$L/\$N.jpg?x=1|160#90#17#5#2#1000#M\$M#owned")))
        val board = requireNotNull(tvStoryboard(root))
        val frame = requireNotNull(board.frame(12_000))
        assertEquals(2, frame.column); assertEquals(0, frame.row)
        assertTrue(frame.url.contains("storyboard_L0/M1.jpg")); assertEquals("owned", frame.url.toHttpUrl().queryParameter("sigh"))
        assertEquals(1, board.frame(Long.MAX_VALUE)!!.row)
        root.getJSONObject("storyboards").getJSONObject("playerStoryboardSpecRenderer").put("spec", "https://evil.example/sb/owned/L\$L/\$N|160#90#17#5#2#1000#M\$M#owned")
        assertNull(tvStoryboard(root))
    }
    @Test fun creatorAvatarRejectsCredentialsAndUnrelatedHosts() {
        assertEquals("", tvChannelAvatar("https://evil.example/avatar.jpg"))
        assertEquals("", tvChannelAvatar("https://name:secret@yt3.ggpht.com/avatar.jpg"))
        assertEquals("", tvChannelAvatar("http://yt3.ggpht.com/avatar.jpg"))
        assertTrue(tvChannelAvatar("https://yt3.googleusercontent.com/avatar.jpg").isNotBlank())
    }
    @Test fun captionsAcceptOnlyOwnedYouTubeTimedTextAndRequestVtt() {
        val response = JSONObject("""{"captions":{"playerCaptionsTracklistRenderer":{"captionTracks":[
            {"baseUrl":"https://www.youtube.com/api/timedtext?v=owned&fmt=srv3","languageCode":"en","vssId":"a.en","kind":"asr","name":{"simpleText":"English"}},
            {"baseUrl":"https://evil.example/api/timedtext","languageCode":"en"},
            {"baseUrl":"http://www.youtube.com/api/timedtext","languageCode":"en"},
            {"baseUrl":"https://www.youtube.com/api/timedtext","languageCode":"bad language"}]}}}""")
        val rows = tvCaptions(response)
        assertEquals(1, rows.size); assertEquals("vtt", rows.single().url.toHttpUrl().queryParameter("fmt"))
        assertTrue(rows.single().label.contains("自动字幕")); assertFalse(rows.single().toString().contains("timedtext"))
    }
    @Test fun chaptersAreOrderedDeduplicatedAndDoNotGuessDescriptionTimes() {
        val rows = tvChapters(JSONObject("""{"items":[{"chapterRenderer":{"timeRangeStartMillis":9000,"title":{"simpleText":"Later"}}},{"chapterRenderer":{"timeRangeStartMillis":0,"title":{"runs":[{"text":"Start"}]}}},{"chapterRenderer":{"timeRangeStartMillis":9000,"title":{"simpleText":"Later"}}}],"shortDescription":"00:30 Not a chapter"}"""))
        assertEquals(listOf(0L, 9000L), rows.map { it.position }); assertEquals("Start", rows.first().title)
    }
    @Test fun languageTracksSharingItagHaveDifferentStableKeys() {
        val audio = SabrFormat(140, 1, "lang=en", 100, 1000, "audio/mp4", 0, 0, 0, "mp4a", audioId = "en.1")
        assertNotEquals(audio.key, audio.copy(xtags = "lang=fr", audioId = "fr.1").key)
        assertEquals(audio.key, audio.copy().key); assertTrue(audio.key.matches(Regex("140-[a-f0-9]{16}")))
    }
    @Test fun ultraHdResponseMayExceed32MiBWithoutRemovingPerPartBounds() {
        val output = java.io.ByteArrayOutputStream()
        val size = 12 * 1024 * 1024
        repeat(3) { output.write(21); output.write(240); repeat(4) { shift -> output.write(size ushr (shift * 8)) }; output.write(ByteArray(size)) }
        var received = 0L
        SabrUmp.parts(output.toByteArray().inputStream()) { type, bytes -> assertEquals(21, type); received += bytes.size }
        assertEquals(36L * 1024 * 1024, received)
    }
    @Test fun hdrAndHighFrameRateVariantsRemainSeparate() {
        assertEquals("https://www.youtube.com/s/_/ytmainappweb/_/js/k=owned/m=base", tvProofModuleUrl("<script src=\"/s/_/ytmainappweb/_/js/k=owned/m=base\"></script>"))
        assertEquals("HDR10", tvHdrType(JSONObject("""{"colorInfo":{"transferCharacteristics":"COLOR_TRANSFER_CHARACTERISTICS_SMPTEST2084"}}""")))
        assertEquals("HLG", tvHdrType(JSONObject("""{"colorInfo":{"transferCharacteristics":"COLOR_TRANSFER_CHARACTERISTICS_ARIB_STD_B67"}}""")))
        val sdr = TvStreamOption("sdr", "", 2160, "", fps = 30)
        assertNotEquals(tvQualityGroup(sdr), tvQualityGroup(sdr.copy(fps = 60)))
        assertNotEquals(tvQualityGroup(sdr), tvQualityGroup(sdr.copy(hdr = "HDR10")))
        assertEquals("2160p60 HDR10", tvQualityLabel(2160, 60, "HDR10"))
        assertFalse(tvColorTransferMatches("HDR10", 3))
        assertTrue(tvColorTransferMatches("HDR10", 6))
        assertFalse(tvColorTransferMatches("", 6))
        assertTrue(tvColorTransferMatches("", null))
    }
    @Test fun officialProofConfigurationIsSeparatedFromCatalogAndRejectsAmbiguousOrForeignSources() {
        val module = "https://www.youtube.com/s/_/ytmainappweb/_/js/k=owned/m=kevlar_base_module,kevlar_main_module?cb=owned"
        assertEquals("https://www.youtube.com/s/_/ytmainappweb/_/js/k=owned/m=kevlar_base_module", tvProofModuleUrl("<script src=\"$module\"></script>"))
        assertNull(tvProofModuleUrl("<script src=\"${module.replace("www.youtube.com", "youtube.com.attacker.invalid")}\"></script>"))
        assertNull(tvProofModuleUrl("<script src=\"${module.replace("https:", "http:")}\"></script>"))
        val key = "owned-public-service-configuration"
        val script = "google.internal.waa.v1.Waa/GenerateIT;J.setRequestHeader(\"X-Goog-Api-Key\",\"$key\");J.setRequestHeader(\"Content-Type\",\"application/json+protobuf\");"
        assertEquals(key, tvProofServiceKey(script))
        assertNull(tvProofServiceKey(script.replace("application/json+protobuf", "application/json")))
        assertNull(tvProofServiceKey(script + script.replace(key, "owned-different-service-configuration")))
        assertNull(tvProofServiceKey("INNERTUBE_API_KEY='$key'"))
    }
    @Test fun tvVerificationConfigurationUnescapesOnlyQuotedJsonValues() {
        assertEquals("owned-id=", tvConfigurationString("""{"LIVING_ROOM_PO_TOKEN_ID":"owned-id\u003d"}""", "LIVING_ROOM_PO_TOKEN_ID"))
        assertNull(tvConfigurationString("""{"challengeRequestKey":123}""", "challengeRequestKey"))
        assertArrayEquals(byteArrayOf(251.toByte(), 255.toByte()), decodeTvProofBase64("-_8="))
    }
    @Test fun preparedPlaybackSharesInFlightAndExpiresWithoutPersistingUrls() = runBlocking<Unit> {
        var clock = 0L; var calls = 0
        val gate = CompletableDeferred<Unit>()
        val key = YouTubePrepareKey("M7lc1UVf-VE", 720, true, 1)
        val preparation = YouTubePlaybackPreparation(this, { clock }, { 0L }) {
            calls++; gate.await(); TvPlayback("https://r1.googlevideo.com/owned")
        }
        try {
            preparation.prefetch(key); yield()
            val click = async { preparation.get(key) }; yield()
            assertEquals(1, calls)
            gate.complete(Unit)
            val first = click.await()
            assertTrue(first === preparation.get(key)); assertEquals(1, calls)
            clock = 90_001
            preparation.get(key); assertEquals(2, calls)
            preparation.get(key.copy(accountEpoch = 2)); assertEquals(3, calls)
            preparation.clear(); preparation.get(key.copy(accountEpoch = 2)); assertEquals(4, calls)
            preparation.invalidate(key.copy(accountEpoch = 2)); preparation.get(key.copy(accountEpoch = 2)); assertEquals(5, calls)
        } finally { preparation.close() }
    }

    @Test fun playbackOperationRetainsOnlyItsOwnPendingResolution() = runBlocking<Unit> {
        val requested = YouTubePrepareKey("ownedclick0", 720, false, 1)
        val other = requested.copy(videoId = "ownedfocus0")
        val selectedReady = CompletableDeferred<Unit>()
        val unrelatedStarted = CompletableDeferred<Unit>()
        val unrelatedCanceled = CompletableDeferred<Unit>()
        val resolvedKeys = mutableListOf<YouTubePrepareKey>()
        val expected = TvPlayback("https://example.invalid/owned")
        val preparation = YouTubePlaybackPreparation(this) { key ->
            resolvedKeys += key
            if (key == other) {
                unrelatedStarted.complete(Unit)
                try { awaitCancellation() } finally { unrelatedCanceled.complete(Unit) }
            }
            selectedReady.await()
            expected
        }
        try {
            preparation.prefetch(requested)
            yield()
            preparation.cancelPendingUnless(requested)
            val click = async { preparation.get(requested) }
            yield()
            assertEquals(listOf(requested), resolvedKeys)
            selectedReady.complete(Unit)
            assertSame(expected, withTimeout(1000) { click.await() })

            preparation.prefetch(other)
            withTimeout(1000) { unrelatedStarted.await() }
            preparation.cancelPendingUnless(null)
            withTimeout(1000) { unrelatedCanceled.await() }
            assertSame(expected, preparation.get(requested))
            assertEquals(listOf(requested, other), resolvedKeys)
        } finally { preparation.close() }
    }

    @Test fun sabrDiskBlocksPreserveOffsetsGapsAndEvictOldRegions() {
        val directory = java.nio.file.Files.createTempDirectory("owned-sabr-spool-").toFile()
        val length = SabrSpool.BLOCK * 6L + 100
        SabrSpool(directory, length, 3).use { spool ->
            spool.write(10, byteArrayOf(3, 4), 0, 2, 0)
            assertFalse(spool.covered(0)); assertTrue(spool.covered(10))
            spool.write(0, ByteArray(10) { it.toByte() }, 0, 10, 0)
            val bytes = ByteArray(12)
            assertEquals(12, spool.read(0, bytes, 0, 12)); assertEquals(4, bytes.last().toInt())
            for (index in 1..5) spool.write(index * SabrSpool.BLOCK.toLong(), byteArrayOf(index.toByte()), 0, 1, index * SabrSpool.BLOCK.toLong())
            assertTrue(spool.covered(0)); assertFalse(spool.covered(SabrSpool.BLOCK.toLong()))
            spool.write(length - 2, byteArrayOf(8, 9, 10, 11), 0, 4, length - 2)
            assertEquals(2, spool.read(length - 2, bytes, 0, 12)); assertEquals(-1, spool.read(length, bytes, 0, 1))
        }
        assertFalse(directory.exists())
    }
    @Test fun sabrWireSeparatesUmpAndProtobufAndRejectsTruncation() {
        val fields = SabrProto.read(SabrProto().number(1, Long.MAX_VALUE).text(17, "owned-version")
            .bytes(19, SabrProto().number(40, 2).build()).build())
        assertEquals(Long.MAX_VALUE, fields.number(1))
        assertEquals("owned-version", fields.text(17))
        assertEquals(2L, SabrProto.read(fields.bytes(19)).number(40))
        assertEquals(128L, SabrUmp.integer(byteArrayOf(0x80.toByte(), 2).inputStream()))
        assertEquals(16384L, SabrUmp.integer(byteArrayOf(0xc0.toByte(), 0, 2).inputStream()))
        assertThrows(IOException::class.java) { SabrUmp.integer(byteArrayOf(0xc0.toByte()).inputStream()) }
        assertThrows(IOException::class.java) { SabrProto.read(byteArrayOf(10, 9, 1)) }
        assertThrows(IOException::class.java) { SabrUmp.parts(byteArrayOf(20, 10, 1).inputStream()) { _, _ -> } }
    }
    @Test fun tvHomeParsesDeepRendererWithoutTraversingTelemetry() {
        var content = JSONObject("""{"videoRenderer":{"videoId":"M7lc1UVf-VE","title":{"simpleText":"Owned home"}}}""")
        repeat(72) { content = JSONObject().put("contents", content) }
        val telemetry = org.json.JSONArray()
        repeat(100_001) { telemetry.put(JSONObject().put("unused", it)) }
        val response = JSONObject().put("contents", content).put("frameworkUpdates", telemetry)
        assertEquals("Owned home", parseTvCatalog(response).items.single().title)
        var excessive = JSONObject()
        repeat(100) { excessive = JSONObject().put("contents", excessive) }
        assertThrows(IOException::class.java) { parseTvCatalog(excessive) }
    }
    @Test fun tvQualityOptionsPreserveRealResolutionAndPairAdaptiveAudio() {
        val json = JSONObject("""{"playabilityStatus":{"status":"OK"},"streamingData":{"formats":[{"itag":18,"height":360,"width":640,"audioQuality":"AUDIO_QUALITY_MEDIUM","mimeType":"video/mp4; codecs=\"avc1.42001E, mp4a.40.2\"","url":"https://r1.googlevideo.com/owned360"}],"adaptiveFormats":[{"itag":140,"mimeType":"audio/mp4","bitrate":128000,"url":"https://r1.googlevideo.com/ownedAudio"},{"itag":136,"height":720,"width":1280,"qualityLabel":"720p","mimeType":"video/mp4; codecs=\"avc1.4d401f\"","url":"https://r1.googlevideo.com/owned720"},{"itag":137,"height":1080,"qualityLabel":"1080p","mimeType":"video/mp4; codecs=\"avc1.640028\"","url":"https://r1.googlevideo.com/owned1080"},{"itag":313,"height":2160,"qualityLabel":"2160p","mimeType":"video/webm; codecs=\"vp9\"","url":"https://r1.googlevideo.com/owned2160"},{"itag":999,"height":1080,"url":"https://evil.example/foreign"}]}}""")
        val media = parseTvPlayback(json)
        assertEquals("combined-18", media.selectedId)
        assertEquals(listOf(2160, 1080, 720, 360), media.options.map { it.height })
        assertEquals("https://r1.googlevideo.com/ownedAudio", media.options.first { it.height == 720 }.audio)
        assertEquals("avc1.4d401f", media.options.first { it.height == 720 }.codecs)
        assertEquals("video/mp4", media.options.first { it.height == 720 }.mime)
        assertFalse(media.options.any { it.id.contains("999") })
    }
    @Test fun decodedTvMediaUrlsReplaceOnlyNAndRejectUnknownMappings() {
        val url = "https://r1.googlevideo.com/videoplayback?n=owned-input&sig=owned-signature&keep=1"
        val changed = tvDecodedMediaUrl(url, mapOf("owned-input" to "owned-output")).toHttpUrl()
        assertEquals("owned-output", changed.queryParameter("n")); assertEquals("owned-signature", changed.queryParameter("sig")); assertEquals("1", changed.queryParameter("keep"))
        assertEquals("", tvDecodedMediaUrl("", emptyMap()))
        assertTrue(runCatching { tvDecodedMediaUrl(url, emptyMap()) }.isFailure)
        assertTrue(runCatching { tvDecodedMediaUrl("https://evil.example/?n=owned-input", mapOf("owned-input" to "owned-output")) }.isFailure)
    }
    @Test fun tvPlayerBootstrapMatchesPublicScriptAndRejectsForeignOrigins() {
        assertEquals("https://www.youtube.com/s/player/owned/tv/base.js", tvPlayerScriptUrl("""<script>ytcfg.set({"PLAYER_JS_URL":"\/s\/player\/owned\/tv\/base.js"})</script>"""))
        assertEquals("https://www.youtube.com/s/player/owned/base.js", tvPlayerScriptUrl("""<script src="/s/player/owned/base.js"></script>"""))
        for (url in listOf("https://evil.example/s/player/base.js", "http://www.youtube.com/s/player/base.js", "https://user@www.youtube.com/s/player/base.js", "/s/player/owned.js?secret=owned", "/other/base.js")) {
            assertNull(tvPlayerScriptUrl("""<script src="$url"></script>"""))
        }
        assertEquals(20522001, tvSignatureTimestamp("signatureTimestamp:20522001,"))
        assertEquals(20522, tvSignatureTimestamp("\"sts\":20522}"))
        assertNull(tvSignatureTimestamp("signatureTimestamp:20522001999"))
        assertEquals("https://www.youtube.com/s/player/tv/tv-player-ias-tcl.js", tvLivingRoomPlayerScriptUrl("""{"WEB_PLAYER":{"jsUrl":"/s/player/web/base.js"},"WEB_PLAYER_CONTEXT_CONFIG_ID_LIVING_ROOM_WATCH":{"jsUrl":"/s/player/tv/tv-player-ias-tcl.js"}}"""))
        assertNull(tvLivingRoomPlayerScriptUrl("""{"jsUrl":"/s/player/web/base.js"}"""))
        assertNull(tvLivingRoomPlayerScriptUrl("""{"WEB_PLAYER_CONTEXT_CONFIG_ID_LIVING_ROOM_WATCH":{},"other":{"jsUrl":"/s/player/web/base.js"}}"""))
        assertEquals(20746001, tvSignatureTimestamp("requests:20745;sts:20746;signatureTimestamp:20746001;"))
    }
    @Test fun tvHttpErrorsIdentifyStageWithoutLeakingPrivateResponse() {
        val failure = youtubeTvHttpFailure("/youtubei/v1/player", 403,
            """{"error":{"status":"PERMISSION_DENIED","message":"private bearer and URL","details":[{"reason":"ACCESS_TOKEN_SCOPE_INSUFFICIENT"},{"reason":"secret-not-an-enum"}]}}""")
        assertTrue(failure.message.orEmpty().contains("播放解析 HTTP 403"))
        assertTrue(failure.message.orEmpty().contains("ACCESS_TOKEN_SCOPE_INSUFFICIENT"))
        assertFalse(failure.message.orEmpty().contains("private"))
        assertFalse(failure.message.orEmpty().contains("secret"))
        assertTrue(youtubeTvHttpFailure("/youtubei/v1/search", 403, "<html>private</html>").message.orEmpty().contains("搜索目录"))
        val quota = """{"error":{"status":"PERMISSION_DENIED","message":"private project details","errors":[{"reason":"quotaExceeded"},{"reason":"PRIVATE_CREDENTIAL_VALUE"}]}}"""
        val search = youtubeTvHttpFailure("/youtube/v3/search", 403, quota).message.orEmpty()
        assertTrue(search.contains("搜索目录 HTTP 403")); assertTrue(search.contains("QUOTA_EXCEEDED"))
        assertFalse(search.contains("private")); assertFalse(search.contains("PRIVATE_CREDENTIAL_VALUE"))
        val pageToken = """{"error":{"errors":[{"reason":"invalidPageToken"}]}}"""
        assertTrue(youtubeTvHttpFailure("/youtube/v3/playlistItems", 400, pageToken).message.orEmpty().contains("播放列表目录 HTTP 400（INVALID_PAGE_TOKEN）"))
        assertTrue(youtubeTvHttpFailure("/youtube/v3/channels", 404, "{}").message.orEmpty().contains("频道信息 HTTP 404"))
    }

    @Test fun tvCatalogPreservesPublishedViewsAndDescriptions() {
        val page = parseTvCatalog(JSONObject("""{"videoRenderer":{"videoId":"M7lc1UVf-VE","title":{"simpleText":"Owned"},"publishedTimeText":{"simpleText":"2天前"},"viewCountText":{"simpleText":"1万次观看"},"descriptionSnippet":{"runs":[{"text":"Owned description"}]}}}"""))
        assertEquals("2天前", page.items.single().published)
        assertEquals("1万次观看", page.items.single().views)
        assertEquals("Owned description", page.items.single().description)
    }
    @Test fun externalYouTubeFallbackRejectsMissingAndKnownNoOpBrowserHandlers() {
        assertTrue(youtubeExternalHandlerProblem(null).orEmpty().contains("没有检测到"))
        assertTrue(youtubeExternalHandlerProblem("").orEmpty().contains("没有检测到"))
        assertTrue(youtubeExternalHandlerProblem(YOUTUBE_BROWSER_STUB_PACKAGE).orEmpty().contains("占位组件"))
        assertNull(youtubeExternalHandlerProblem("com.example.browser"))
        assertNull(youtubeExternalHandlerProblem("com.google.android.youtube.tv"))
    }

    @Test fun seekClampsWithoutOverflowAndRejectsUnknownDuration() {
        assertNull(playbackSeekTarget(1000, 5000, -1))
        assertNull(playbackSeekTarget(0, 5000, 0))
        assertEquals(15000L, playbackSeekTarget(5000, 10000, 20000))
        assertEquals(0L, playbackSeekTarget(2000, Long.MIN_VALUE, 20000))
        assertEquals(20000L, playbackSeekTarget(5000, Long.MAX_VALUE, 20000))
        assertEquals(0L, playbackSeekTarget(-1000, 0, 20000))
    }
    @Test fun acceptsVideoIdsAndOfficialHttpsLinksOnly() {
        val id = "M7lc1UVf-VE"
        for (input in listOf(id, "https://youtu.be/$id?t=2", "https://www.youtube.com/watch?v=$id&list=abc", "https://www.youtube.com/shorts/$id")) assertEquals(id, youtubeVideoId(input))
        for (input in listOf("https://youtube.com.evil.invalid/watch?v=$id", "https://youtube.com@evil.invalid/watch?v=$id", "https://user@youtube.com/watch?v=$id", "http://youtube.com/watch?v=$id", "https://youtube.com:444/watch?v=$id", "javascript:alert(1)", "<script>bad</script>", "https://youtu.be/$id/extra")) assertNull(input, youtubeVideoId(input))
    }
    @Test fun parsesKindsAndEscapedTitlesWithoutTurningChannelsIntoVideos() {
        val page = parseYouTubePage(JSONObject("""{"items":[{"id":{"kind":"youtube#video","videoId":"M7lc1UVf-VE"},"snippet":{"title":"A &amp; B","channelId":"UCabcdefghijklmnopqrstuv"}},{"id":{"kind":"youtube#channel","channelId":"UCabcdefghijklmnopqrstuv"},"snippet":{"title":"频道"}}],"nextPageToken":"next"}"""), "search")
        assertEquals("A & B", page.items[0].title)
        assertEquals("channel", page.items[1].kind)
        assertEquals("next", page.next)
        assertEquals("M7lc1UVf-VE", parseYouTubePage(JSONObject("""{"items":[{"id":"playlist-row","snippet":{"title":"片目","resourceId":{"videoId":"M7lc1UVf-VE"}}}]}"""), "playlistItems").items.single().id)
    }
    @Test fun buildsOfficialMetadataRequestsForEveryBrowseRouteAndPage() {
        val fakeKey = "AIzaSyFakeOfflineTestKey_0123456789"
        val channel = "UCabcdefghijklmnopqrstuv"
        val search = youtubeApiUrl(fakeKey, "search", "星际 & 旅行", "next+token").also {
            assertEquals("www.googleapis.com", it.host)
            assertEquals("/youtube/v3/search", it.encodedPath)
            assertEquals("星际 & 旅行", it.queryParameter("q"))
            assertEquals("video,channel,playlist", it.queryParameter("type"))
            assertEquals("next+token", it.queryParameter("pageToken"))
        }
        assertEquals(fakeKey, search.queryParameter("key"))
        assertEquals("20", search.queryParameter("maxResults"))

        val popular = youtubeApiUrl(fakeKey, "videos")
        assertEquals("/youtube/v3/videos", popular.encodedPath)
        assertEquals("mostPopular", popular.queryParameter("chart"))
        assertEquals("US", popular.queryParameter("regionCode"))

        val uploads = youtubeApiUrl(fakeKey, "channel", owner = channel)
        assertEquals("/youtube/v3/search", uploads.encodedPath)
        assertEquals(channel, uploads.queryParameter("channelId"))
        assertEquals("video", uploads.queryParameter("type"))
        assertEquals("date", uploads.queryParameter("order"))

        val playlists = youtubeApiUrl(fakeKey, "playlists", owner = channel)
        assertEquals("/youtube/v3/playlists", playlists.encodedPath)
        assertEquals(channel, playlists.queryParameter("channelId"))
        val playlistItems = youtubeApiUrl(fakeKey, "playlistItems", token = "page-2", owner = "PLabcdefghij")
        assertEquals("/youtube/v3/playlistItems", playlistItems.encodedPath)
        assertEquals("PLabcdefghij", playlistItems.queryParameter("playlistId"))
        assertEquals("page-2", playlistItems.queryParameter("pageToken"))
        assertFalse(playlistItems.toString().contains("youtube.com/watch"))
    }
    @Test fun rejectsInvalidKeysOwnersSectionsAndOversizedPagingInputBeforeNetwork() {
        val fakeKey = "AIzaSyFakeOfflineTestKey_0123456789"
        assertThrows(IllegalArgumentException::class.java) { youtubeApiUrl("short", "videos") }
        assertThrows(IllegalArgumentException::class.java) { youtubeApiUrl(fakeKey, "unknown") }
        assertThrows(IllegalArgumentException::class.java) { youtubeApiUrl(fakeKey, "channel", owner = "invalid") }
        assertThrows(IllegalArgumentException::class.java) { youtubeApiUrl(fakeKey, "playlistItems", owner = "tiny") }
        assertThrows(IllegalArgumentException::class.java) { youtubeApiUrl(fakeKey, "search", query = "q".repeat(201)) }
        assertThrows(IllegalArgumentException::class.java) { youtubeApiUrl(fakeKey, "videos", token = "t".repeat(1025)) }
    }
    @Test fun keylessConnectivityProbeTargetsOfficialDataApiWithoutCredentials() {
        val url = YOUTUBE_API_PROBE_URL.toHttpUrl()
        assertEquals("https", url.scheme)
        assertEquals("www.googleapis.com", url.host)
        assertEquals("/youtube/v3/videos", url.encodedPath)
        assertEquals("M7lc1UVf-VE", url.queryParameter("id"))
        assertNull(url.queryParameter("key"))
    }
    @Test fun classifiesConnectionTimeoutByPhaseWithoutExposingNetworkDetails() {
        assertEquals("域名解析超时", youtubeConnectionFailureReason(SocketTimeoutException(), YouTubeConnectionPhase.DNS))
        assertEquals("TCP 建连超时", youtubeConnectionFailureReason(SocketTimeoutException(), YouTubeConnectionPhase.TCP))
        assertEquals("TLS 握手超时", youtubeConnectionFailureReason(SocketTimeoutException(), YouTubeConnectionPhase.TLS))
        assertEquals("等待 HTTP 响应超时", youtubeConnectionFailureReason(SocketTimeoutException(), YouTubeConnectionPhase.HTTP))
        assertEquals("请求超时", youtubeConnectionFailureReason(SocketTimeoutException(), YouTubeConnectionPhase.REQUEST))
        assertEquals("域名解析失败", youtubeConnectionFailureReason(UnknownHostException("private-host"), YouTubeConnectionPhase.REQUEST))
        assertEquals("TLS 握手失败", youtubeConnectionFailureReason(object : SSLException("private details") {}, YouTubeConnectionPhase.TLS))
        assertEquals("连接失败（HTTP 响应阶段）", youtubeConnectionFailureReason(IOException("private details"), YouTubeConnectionPhase.HTTP))
    }
    @Test fun playerKeepsOfficialIdentityAndNoPrivilegedJavascriptBridge() {
        val html = youtubePlayerHtml("M7lc1UVf-VE", "com.freedesk.tv.debug")
        assertTrue(html.contains("https://www.youtube.com/iframe_api"))
        assertTrue(html.contains("https://com.freedesk.tv.debug"))
        assertTrue(html.contains("controls:1"))
        assertTrue(html.contains("autoplay:0"))
        assertTrue(html.contains("stage='player-error'"))
        assertTrue(html.contains("playerState=e.data"))
        assertFalse(html.contains("apiKey"))
        assertThrows(IllegalArgumentException::class.java) { youtubePlayerHtml("';alert(1)", "com.freedesk.tv.debug") }
        assertTrue(youtubePlayerError(153).contains("身份"))
        assertTrue(youtubeApiError(403, "quotaExceeded").contains("配额"))
    }
    @Test fun playerDiagnosticsClassifyOnlyOfficialVideoHostsAndNeverExposeUrls() {
        assertEquals("YouTube 播放器", youtubePlayerResourceLabel("www.youtube.com"))
        assertEquals("YouTube 视频流", youtubePlayerResourceLabel("r1---sn-a5mekn7l.googlevideo.com"))
        assertNull(youtubePlayerResourceLabel("youtube.com.attacker.invalid"))
        assertNull(youtubePlayerWebError(-2, "unrelated.invalid", false))
        assertEquals("YouTube 视频流：请求超时", youtubePlayerWebError(android.webkit.WebViewClient.ERROR_TIMEOUT, "r1---sn-a5mekn7l.googlevideo.com", false))
        assertEquals("YouTube 视频流 请求失败（HTTP 403）", youtubePlayerHttpError(403, "r1---sn-a5mekn7l.googlevideo.com", false))
        assertNull(youtubePlayerHttpError(302, "www.youtube.com", true))
        assertEquals("正在缓冲", youtubePlayerStateLabel(3))
        assertEquals("正在播放", youtubePlayerStateLabel(1))
    }
    @Test fun videoRestoreSnapshotKeepsStableIdentityWithoutCopyingMediaUrl() {
        val episode = Episode("第2集", "https://media.example/video.m3u8?token=private")
        val media = Media("restore-media", "source-1", "remote-1", "测试视频", lines = listOf(PlayLine("主线", listOf(episode))))
        val snapshot = checkNotNull(PlaybackRestoreSnapshot.from(media, episode, "主线", 12_345, "config-digest", 10_000))
        val json = snapshot.json()
        assertFalse(json.contains("https://"))
        assertFalse(json.contains("private"))
        val parsed = PlaybackRestoreSnapshot.from(json)
        assertEquals("config-digest", parsed.sourceDigest)
        assertEquals(12_345L, parsed.position)
        assertEquals(episode, parsed.episode(media))
        assertNull(parsed.copy(episodeIndex = 0, episodeName = "missing").episode(media))
        assertTrue(parsed.fresh(10_000))
        assertFalse(parsed.copy(savedAt = 1).fresh(PlaybackRestoreSnapshot.MAX_AGE_MS + 2))
    }
    @Test fun playbackReturnRoutePersistsOnlyNavigationState() {
        val route = PlaybackReturnRoute("直播", "source-1", "digest", "", 1, "channel-1", true)
        assertEquals(route, PlaybackReturnRoute.from(route.json()))
        assertFalse(route.json().contains("https://"))
        assertThrows(IllegalArgumentException::class.java) { PlaybackReturnRoute.from("""{"page":"unknown"}""") }
    }
}
