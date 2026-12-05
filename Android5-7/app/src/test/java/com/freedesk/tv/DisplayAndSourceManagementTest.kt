package com.freedesk.tv

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class DisplayAndSourceManagementTest {
    @Test fun displaySnapshotRoundTripsAndRejectsUnknownOrInvalidSettings() {
        val settings = TvDisplaySettings(200, 48, true, true, false, false)
        assertEquals(settings, TvDisplaySettings.from(JSONObject(settings.json().toString())))
        assertThrows(IllegalArgumentException::class.java) { TvDisplaySettings.from(settings.json().put("schema", 2)) }
        assertThrows(IllegalArgumentException::class.java) { TvDisplaySettings.from(settings.json().put("textScale", 500)) }
        assertThrows(IllegalArgumentException::class.java) { TvDisplaySettings.from(settings.json().put("safeInset", -1)) }
    }
    @Test fun largeTypeIncreasesCardSpaceAndStaticModesAreIndependent() {
        assertEquals(448f, televisionCardWidth(224f, 200), 0f)
        assertTrue(televisionCardWidth(174f, 150) > televisionCardWidth(174f, 100))
        assertTrue(TvDisplaySettings(reduceMotion = true).staticMotion)
        assertFalse(TvDisplaySettings(reduceMotion = true).lowPower)
        assertTrue(TvDisplaySettings(lowPower = true).staticMotion)
        assertFalse(TvDisplaySettings().staticMotion)
    }
    @Test fun progressNeverInventsAnUnknownDurationOrExceedsItsRange() {
        assertNull(watchProgress(200, 0))
        assertEquals(0f, watchProgress(-20, 100)!!, 0f)
        assertEquals(.5f, watchProgress(50, 100)!!, 0f)
        assertEquals(1f, watchProgress(Long.MAX_VALUE, 100)!!, 0f)
    }
    private val source = Source("source", "Alpha影视", "https://example.org/api", 1, origin = "repo-a", siteKey = "plugin-alpha")
    private val media = Media("media", source.id, "1", "Owned film", lines = listOf(PlayLine("A", listOf(Episode("1", "https://example.org/one"))),
        PlayLine("B", listOf(Episode("2", "https://example.org/two")))))
    @Test fun oneClickResumeSelectsTheActualSavedLineAndEpisode() {
        val history = History(media, "2", 100, 200, 0, "B")
        val target = homeResume(history, listOf(source), setOf(source.origin))!!
        assertEquals("B", target.line); assertEquals("2", target.episode.name)
        assertNull(homeResume(history, listOf(source.copy(enabled = false)), setOf(source.origin)))
        assertNull(homeResume(history, listOf(source), emptySet()))
    }
    @Test fun removedEpisodeNeverSilentlyStartsTheWrongEpisode() {
        assertNull(homeResume(History(media, "missing", 100, 200, 0), listOf(source), setOf(source.origin)))
        assertNull(homeResume(History(media.copy(lines = emptyList()), "1", 0, 0, 0), listOf(source), setOf(source.origin)))
    }
    @Test fun persistedCheckContainsIdentityWithoutSourceCredentialsAndRejectsStaleApproval() {
        val owned = source.copy(headers = mapOf("Authorization" to "owned-private-value"))
        val snapshot = SourceCheckSnapshot.of(SourceCheckResult(owned, SourceCheckState.UNSUPPORTED, 123))
        val encoded = snapshot.json().toString()
        assertFalse(encoded.contains("Authorization")); assertFalse(encoded.contains("owned-private-value")); assertFalse(encoded.contains("https://"))
        val restored = SourceCheckSnapshot.from(JSONObject(encoded))
        assertEquals(snapshot, restored)
        assertTrue(restored.appliesTo(owned.copy(health = "new status")))
        assertFalse(restored.appliesTo(owned.copy(url = "https://example.org/new")))
        assertFalse(restored.appliesTo(owned.copy(runtimeApprovedAt = 999)))
        assertFalse(restored.appliesTo(owned.copy(enabled = false)))
    }
    @Test fun resultFiltersSeparateRetryApprovalUnsupportedAndDisabledSources() {
        val a = source; val b = source.copy(id = "b"); val c = source.copy(id = "c"); val d = source.copy(id = "d", enabled = false)
        val sources = listOf(a,b,c,d)
        val results = mapOf(a.id to SourceCheckResult(a, SourceCheckState.UNSUPPORTED), b.id to SourceCheckResult(b, SourceCheckState.NETWORK_ERROR), c.id to SourceCheckResult(c, SourceCheckState.NEEDS_APPROVAL))
        assertEquals(listOf(a), filterSourceResults(sources, results, "", SourceResultFilter.UNSUPPORTED))
        assertEquals(listOf(b), filterSourceResults(sources, results, "", SourceResultFilter.RETRY))
        assertEquals(listOf(c), filterSourceResults(sources, results, "", SourceResultFilter.APPROVAL))
        assertEquals(listOf(d), filterSourceResults(sources, results, "", SourceResultFilter.DISABLED))
    }
    @Test fun filtersRetainRepositoryScopeAndDoNotReuseStaleCheckResults() {
        val other = source.copy(id = "b", name = "Other", origin = "repo-b", siteKey = "plugin-beta")
        val result = SourceCheckResult(source, SourceCheckState.DIRECTORY_OK)
        assertEquals(listOf(other), filterSourceResults(listOf(source, other), emptyMap(), " BETA ", SourceResultFilter.ALL, "repo-b"))
        assertTrue(filterSourceResults(listOf(source.copy(url = "https://new.example/api")), mapOf(source.id to result), "", SourceResultFilter.READABLE).isEmpty())
        assertEquals(1, filterSourceResults(listOf(source.copy(url = "https://new.example/api")), mapOf(source.id to result), "", SourceResultFilter.UNCHECKED).size)
    }
}
