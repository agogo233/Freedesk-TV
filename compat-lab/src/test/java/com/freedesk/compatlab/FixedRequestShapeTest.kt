package com.freedesk.compatlab

import okhttp3.Request
import org.junit.Assert.*
import org.junit.Test

class FixedRequestShapeTest {
    // Synthetic golden vectors from an independent 48-bit Java LCG implementation. Never sent.
    private val ssid = "MTEyNzM2NDA1MDYwNzA4MDkwOTA4MTcyNjM1NDMyMQ.."
    private val first = "wMS0K73eD8VvPN96gNNpoD05uPFudq6o7nDtxTJgBN5yIlzLJIk2fmq00wnQ"
    private val second = "AEsk03mmNm7CcC2dfESbmcwP6OhnZIuaRfQ3Dg"
    private val crossed = "LEpxx3oxiKZNiURTfsU8HCNhyvIw6M3OYg1QZ9"
    private fun request(clock: String = ssid, a: String = first, b: String = second): Request = Request.Builder()
        .url("https://api.dbokutv.com/vodsearch?ssid=$clock&sign=$a&token=$b&wd=%E6%96%AF%E5%9B%BE%E5%B0%94%E7%89%B9%E6%9C%AA%E8%83%BD%E6%8B%AF%E6%95%91%E4%B8%96%E7%95%8C")
        .header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64)").header("Connection", "Keep-Alive").build()
    @Test fun goldenPatternsExposeOnlyClockAndComparisonResultsAndDetectSecondBoundary() {
        val value = FixedRequestShape.observe(request())
        assertTrue(value.getBoolean("keywordMatches")); assertTrue(value.getBoolean("headerProfileMatches"))
        assertEquals(1760000000123L, value.getLong("embeddedClockMs")); assertEquals(3, value.getInt("authFieldsPresent"))
        assertTrue(value.getBoolean("firstTimePatternMatches")); assertTrue(value.getBoolean("secondTimePatternMatches"))
        assertTrue(value.getBoolean("seedOffsetsAgree")); assertEquals(0, value.getInt("firstSeedOffset"))
        for (secret in listOf(ssid, first, second, "斯图尔特未能拯救世界", "api.dbokutv.com")) assertFalse(value.toString().contains(secret))
        val boundary = FixedRequestShape.observe(request(b = crossed))
        assertTrue(boundary.getBoolean("secondTimePatternMatches")); assertEquals(1, boundary.getInt("secondSeedOffset")); assertFalse(boundary.getBoolean("seedOffsetsAgree"))
    }
    @Test fun missingMalformedAndChangedValuesDoNotBecomeValidPatternsOrEscapeIntoRecords() {
        val absent = FixedRequestShape.observe(Request.Builder().url("https://example.org/").build())
        assertFalse(absent.getBoolean("embeddedClockPresent")); assertEquals(0, absent.getInt("authFieldsPresent")); assertFalse(absent.getBoolean("keywordMatches"))
        val malformed = FixedRequestShape.observe(request(clock = "private-malformed"))
        assertFalse(malformed.getBoolean("embeddedClockPresent")); assertFalse(malformed.toString().contains("private-malformed"))
        val changed = FixedRequestShape.observe(request(a = "private-changed"))
        assertFalse(changed.getBoolean("firstTimePatternMatches")); assertFalse(changed.toString().contains("private-changed"))
    }
}
