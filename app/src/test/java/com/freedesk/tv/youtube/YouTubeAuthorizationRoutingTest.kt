package com.freedesk.tv.youtube

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class YouTubeAuthorizationRoutingTest {
    @Test fun publicEndpointsDiscardTokensButPlaybackAndSubscriptionsKeepThem() {
        assertEquals("", youtubeTvEndpointToken("browse", JSONObject().put("browseId", "default"), "READ_ONLY"))
        assertEquals("", youtubeTvEndpointToken("browse", JSONObject().put("continuation", "public-next"), "READ_ONLY"))
        assertEquals("", youtubeTvEndpointToken("search", JSONObject().put("query", "test"), "READ_ONLY"))
        assertEquals("READ_ONLY", youtubeTvEndpointToken("browse", JSONObject().put("browseId", "FEsubscriptions"), "READ_ONLY"))
        assertEquals("READ_ONLY", youtubeTvEndpointToken("browse", JSONObject().put("continuation", "subscriptions-next"), "READ_ONLY", true))
        assertEquals("EXTENDED", youtubeTvEndpointToken("player", JSONObject(), "EXTENDED"))
    }
    @Test fun catalogPermissionFailureCannotRequestPlaybackConsent() {
        val body = """{"error":{"status":"PERMISSION_DENIED","details":[{"reason":"ACCESS_TOKEN_SCOPE_INSUFFICIENT"}]}}"""
        val catalog = youtubeTvHttpFailure("/youtubei/v1/browse", 403, body)
        assertEquals(YouTubeFailureStage.PUBLIC_CATALOG, catalog.stage)
        assertFalse(catalog.needsPlaybackAuthorization)
        assertTrue(youtubeTvHttpFailure("/youtubei/v1/player", 403, body).needsPlaybackAuthorization)
        assertFalse(youtubeTvHttpFailure("/youtube/v3/subscriptions", 403, body, true).needsPlaybackAuthorization)
        assertFalse(youtubeTvHttpFailure("/youtubei/v1/player", 503, body).needsPlaybackAuthorization)
    }
    @Test fun errorsKeepOnlySafeReasonCodes() {
        val failure = youtubeTvHttpFailure("/youtubei/v1/player", 403, """{"error":{"status":"SECRET bearer token","message":"private url"}}""")
        assertTrue(failure.reasons.isEmpty())
        assertFalse(failure.message!!.contains("SECRET")); assertFalse(failure.message!!.contains("private"))
    }
}
