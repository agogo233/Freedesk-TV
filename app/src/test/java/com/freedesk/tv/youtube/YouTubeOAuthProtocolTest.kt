package com.freedesk.tv.youtube

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class YouTubeOAuthProtocolTest {
    private fun response() = JSONObject().put("device_code", "owned-device").put("user_code", "Case-Sensitive")
        .put("verification_url", "https://www.google.com/device").put("expires_in", 60).put("interval", 5)
    @Test fun deviceRequestErrorsAreParsedBeforeMissingVerificationUrl() {
        val error = assertThrows(YouTubeOAuthFailure::class.java) {
            parseYouTubeDeviceCode(JSONObject().put("error", "invalid_client").put("error_description", "private-secret"))
        }
        assertEquals(OAuthStage.DEVICE_CODE, error.stage)
        assertEquals("invalid_client", error.reason)
        assertFalse(error.message!!.contains("private-secret"))
        assertEquals("rate_limit_exceeded", assertThrows(YouTubeOAuthFailure::class.java) {
            parseYouTubeDeviceCode(JSONObject().put("error_code", "rate_limit_exceeded"))
        }.reason)
    }
    @Test fun codeDeadlineDoesNotExtendAfterBackgroundResumeAndCodeIsNotReformatted() {
        val code = parseYouTubeDeviceCode(response(), 10_000, "fingerprint")
        assertEquals("Case-Sensitive", code.user)
        assertEquals(60, code.remainingSeconds(10_000))
        assertEquals(1, code.remainingSeconds(69_001))
        assertEquals(0, code.remainingSeconds(70_000))
        assertEquals(0, code.remainingSeconds(90_000))
    }
    @Test fun slowDownBackoffSurvivesPauseAndAlwaysIncreases() {
        val code = parseYouTubeDeviceCode(response(), 10_000)
        code.pollIntervalSeconds = nextYouTubeOAuthInterval(code.pollIntervalSeconds, JSONObject().put("error", "slow_down"))
        code.nextPollAtMs = 30_000
        assertEquals(10, code.pollIntervalSeconds)
        assertEquals(30_000L, code.nextPollAtMs)
        assertEquals(3605, nextYouTubeOAuthInterval(3600, JSONObject().put("error", "slow_down")))
    }
    @Test fun untrustedVerificationHostsAndInvalidLifetimesAreRejected() {
        for (url in listOf("http://www.google.com/device", "https://google.com.attacker.example/device", "https://user@google.com/device", "https://google.com:444/device")) {
            assertThrows(YouTubeOAuthFailure::class.java) { parseYouTubeDeviceCode(response().put("verification_url", url)) }
        }
        assertThrows(YouTubeOAuthFailure::class.java) { parseYouTubeDeviceCode(response().put("expires_in", 0)) }
    }
    @Test fun diagnosticsNeverEchoUnknownServerErrorsAndClientBindingChangesWithConfiguration() {
        val error = assertThrows(YouTubeOAuthFailure::class.java) {
            requireYouTubeOAuthSuccess(JSONObject().put("error", "private-url-or-token"), OAuthStage.POLL)
        }
        assertFalse(error.message!!.contains("private-url-or-token"))
        val a = JSONObject().put("client_id", "owned-one").put("client_secret", "secret")
        assertNotEquals(youtubeOAuthClientFingerprint(a), youtubeOAuthClientFingerprint(JSONObject(a.toString()).put("client_id", "owned-two")))
        assertEquals(64, youtubeOAuthClientFingerprint(a).length)
        val code = parseYouTubeDeviceCode(response(), 10_000).copy(accountRevision = 3, authAttempt = 8)
        assertNotEquals(code, code.copy(accountRevision = 4))
        assertNotEquals(code, code.copy(authAttempt = 9))
    }
}
