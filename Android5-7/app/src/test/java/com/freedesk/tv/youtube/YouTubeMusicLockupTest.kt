package com.freedesk.tv.youtube

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class YouTubeMusicLockupTest {
    private fun watch(id: String) = JSONObject().put("watchEndpoint", JSONObject().put("videoId", id))
    private fun music(id: String, contentId: String = "MUSIC_COLLECTION_NOT_A_VIDEO") = JSONObject()
        .put("contentType", "LOCKUP_CONTENT_TYPE_MUSIC").put("contentId", contentId)
        .put("metadata", JSONObject().put("lockupMetadataViewModel", JSONObject()
            .put("title", JSONObject().put("content", "Owned music"))))
        .put("rendererContext", JSONObject().put("commandContext", JSONObject().put("onTap", JSONObject()
            .put("innertubeCommand", watch(id)))))
    private fun video(id: String) = JSONObject().put("videoRenderer", JSONObject().put("videoId", id)
        .put("title", JSONObject().put("simpleText", "Owned video")))
    private fun main(vararg entries: JSONObject) = JSONObject().put("contents", JSONObject().put("sectionListRenderer",
        JSONObject().put("contents", JSONArray().put(JSONObject().put("itemSectionRenderer",
            JSONObject().put("contents", JSONArray(entries.toList())))))))
    private fun continuation() = JSONObject().put("continuationItemRenderer", JSONObject().put("continuationEndpoint",
        JSONObject().put("continuationCommand", JSONObject().put("token", "owned-main-next"))))

    @Test fun twentyMusicLockupsUseExplicitWatchVideosAndRetainTheMainContinuation() {
        val ids = (0 until 20).map { it.toString().padStart(11, '0') }
        val rows = ids.map { JSONObject().put("lockupViewModel", music(it)) } + continuation()
        val response = main(*rows.toTypedArray())
        val typed = parseTvSearchCatalog(response, "video")
        assertEquals(ids, typed.items.map { it.id }); assertTrue(typed.items.all { it.kind == "video" })
        assertEquals("owned-main-next", typed.next)
        assertEquals(ids, parseTvCatalog(response).items.map { it.id })
        assertEquals("owned-main-next", parseTvCatalog(response).next)
    }

    @Test fun musicCannotDeriveAVideoFromContentIdPlaylistIdAlternateCommandsOrMenuPreviews() {
        val validId = "abcdefghijk"
        val variants = listOf(
            music("bad", validId), music("", validId),
            music("", validId).put("rendererContext", JSONObject()).put("onSelectCommand", watch(validId)),
            music("", validId).put("rendererContext", JSONObject().put("commandContext", JSONObject().put("onTap",
                JSONObject().put("innertubeCommand", JSONObject().put("watchEndpoint", JSONObject().put("playlistId", "PLabcdefghij")))))),
            music(validId).put("metadata", JSONObject())
        )
        for (record in variants) {
            record.put("videoId", validId).put("menu", main(video("preview0001"), continuation()))
            val response = main(JSONObject().put("lockupViewModel", record))
            assertTrue(parseTvSearchCatalog(response, "video").items.isEmpty())
            assertTrue(parseTvCatalog(response).items.isEmpty())
            assertEquals("", parseTvSearchCatalog(response, "video").next)
        }
    }

    @Test fun realVideosAndMusicRemainVideosWhilePlaylistLockupsAndTheirPreviewsStayOut() {
        val record = music("music000001", "not-the-watch-id").put("menu", main(video("preview0001"), continuation()))
        val playlist = music("preview0002", "PLabcdefghij").put("contentType", "LOCKUP_CONTENT_TYPE_PLAYLIST")
            .put("onSelectCommand", watch("preview0002")).put("menu", main(video("preview0003"), continuation()))
        val response = main(video("normal00001"), JSONObject().put("lockupViewModel", record),
            JSONObject().put("lockupViewModel", playlist), continuation())
        val expected = listOf("normal00001", "music000001")
        assertEquals(expected, parseTvSearchCatalog(response, "video").items.map { it.id })
        assertEquals(expected, parseTvCatalog(response).items.map { it.id })
        assertTrue(parseTvSearchCatalog(main(JSONObject().put("lockupViewModel", record)), "playlist").items.isEmpty())
        for (wrapper in listOf("playlistRenderer", "gridPlaylistRenderer", "compactPlaylistRenderer", "pivotPlaylistRenderer",
            "musicTwoRowItemRenderer", "gridRadioRenderer", "pivotRadioRenderer", "compactRadioRenderer", "radioRenderer")) {
            val preview = main(JSONObject().put(wrapper, JSONObject().put("playlistId", "PLabcdefghij")
                .put("contents", JSONArray().put(JSONObject().put("lockupViewModel", music("preview000x"))))))
            assertTrue("$wrapper must remain a preview leaf", parseTvCatalog(preview).items.isEmpty())
        }
    }
}
