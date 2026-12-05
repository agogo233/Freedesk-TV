package com.freedesk.tv.youtube

import org.junit.Assert.*
import org.junit.Test

class YouTubeAccountProfilesTest {
    private val id = "12345678-1234-4234-8234-123456789abc"
    @Test fun legacySlotAndSettingsRemainAtTheirOriginalKeys() {
        assertEquals("primary", decodeAccountProfiles(null).single().id)
        assertEquals("tokens", youtubeAccountTokenKey("primary"))
        assertEquals("youtube", youtubeAccountStorage("primary"))
    }
    @Test fun guestAndNewAccountsHaveSeparateStorageAndGuestCannotHoldTokens() {
        assertNotEquals(youtubeAccountStorage(""), youtubeAccountStorage(id))
        assertNotEquals(youtubeAccountStorage(id), youtubeAccountStorage("primary"))
        assertEquals("tokens_$id", youtubeAccountTokenKey(id))
        assertThrows(IllegalArgumentException::class.java) { youtubeAccountTokenKey("") }
        assertThrows(IllegalArgumentException::class.java) { youtubeAccountStorage("../other") }
    }
    @Test fun profileLabelsAndCountAreBoundedAndIdsCannotRepeat() {
        val profile = YouTubeAccountProfile(id, "测试账号")
        assertEquals(listOf(profile), decodeAccountProfiles(encodeAccountProfiles(listOf(profile))))
        assertThrows(IllegalArgumentException::class.java) { decodeAccountProfiles(encodeAccountProfiles(listOf(profile, profile))) }
        assertThrows(IllegalArgumentException::class.java) { checkedAccountLabel("\n") }
        assertThrows(IllegalArgumentException::class.java) { checkedAccountLabel("a".repeat(25)) }
    }
}
