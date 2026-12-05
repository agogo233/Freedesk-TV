package com.freedesk.compatlab

import org.junit.Assert.*
import org.junit.Test
import java.io.File

class LabRuntimeGuardTest {
    @Test fun searchCandidatesDoNotProveExactKeywordMatch() {
        val keyword = "斯图尔特未能拯救世界"
        val candidates = LabRuntime.searchEvidence(org.json.JSONArray(listOf("斯图尔特未能拯救宇宙", "其他结果")), keyword)
        assertTrue(candidates.getBoolean("hasSearchResults")); assertFalse(candidates.getBoolean("searchMatched"))
        assertFalse(candidates.getBoolean("exactKeywordTitleMatched"))
        val exact = LabRuntime.searchEvidence(org.json.JSONArray(listOf("  $keyword  ")), keyword)
        assertTrue(exact.getBoolean("searchMatched")); assertTrue(exact.getBoolean("exactKeywordTitleMatched"))
        for (titles in listOf(org.json.JSONArray(), org.json.JSONArray(listOf(" ", org.json.JSONObject.NULL, 1)))) {
            assertFalse(LabRuntime.searchEvidence(titles, keyword).getBoolean("hasSearchResults"))
        }
    }
    @Test fun feimaoResearchScopeRejectsDifferentConfigEntryExtensionKeywordAndRoot() {
        val keyword = "斯图尔特未能拯救世界"
        val site = LabSite("csp_Jpys", "金牌影视", "com.github.catvod.spider.Jpys", FixedFeimaoScope.RUNTIME_URL,
            "https://y2s52n7.com", FixedFeimaoScope.CONFIG_SHA)
        assertTrue(FixedFeimaoScope.matches(site, keyword))
        assertTrue(FixedFeimaoScope.matches(site.copy(key = "csp_Gz360", className = "com.github.catvod.spider.Gz360", ext = ""), keyword))
        for (changed in listOf(site.copy(key = "other"), site.copy(className = "com.github.catvod.spider.Other"),
            site.copy(ext = "https://other.example"), site.copy(configHash = "changed"), site.copy(runtime = "https://other.example/jar"))) {
            assertFalse(FixedFeimaoScope.matches(changed, keyword))
        }
        assertFalse(FixedFeimaoScope.matches(site, "其他关键词"))
        val bytes = File(requireNotNull(System.getProperty("freedesk.feimaoFixture"))).readBytes()
        assertEquals(FixedFeimaoScope.ROOT_SHA, LabRuntime.inspect(site, bytes).sha256)
        assertTrue(runCatching { LabRuntime.inspect(site, bytes.copyOf().apply { this[lastIndex] = (this[lastIndex].toInt() xor 1).toByte() }) }.isFailure)
    }
    @Test fun currentFeimaoRevisionIsPinnedAndCannotMixOldConfigOrUseAnotherEntry() {
        val site = LabSite("csp_Gz360", "瓜子影视", "com.github.catvod.spider.Gz360", FixedFeimaoScope.CURRENT_RUNTIME_URL, "", FixedFeimaoScope.CURRENT_CONFIG_SHA)
        val bytes = File(requireNotNull(System.getProperty("freedesk.currentFeimaoFixture"))).readBytes()
        assertEquals(FixedFeimaoScope.CURRENT_ROOT_SHA, LabRuntime.inspect(site, bytes).sha256)
        assertFalse(FixedFeimaoScope.matches(site.copy(configHash = FixedFeimaoScope.CONFIG_SHA), "斯图尔特未能拯救世界"))
        assertTrue(runCatching { LabRuntime.inspect(site.copy(configHash = FixedFeimaoScope.CONFIG_SHA), bytes) }.isFailure)
        assertTrue(runCatching { LabRuntime.inspect(site.copy(key = "other"), bytes) }.isFailure)
        assertTrue(runCatching { LabRuntime.inspect(site, bytes.copyOf().apply { this[lastIndex] = (this[lastIndex].toInt() xor 1).toByte() }) }.isFailure)
    }
    @Test fun pinnedBytesCanBeInspectedButAnyChangeIsRejectedBeforeExecution() {
        val bytes = File(requireNotNull(System.getProperty("freedesk.auditFixture"))).readBytes()
        val site = LabSite("独播影视", "独播影视", "com.github.catvod.spider.Duboku", "http://47.120.41.246:8025/vip/jar/lubin.php", "", "config-hash")
        val inspected = LabRuntime.inspect(site, bytes)
        assertEquals("bbf12b041cafe5203221ab7ed985fe859ea726cd67bb1b09e8bfbfec62edec68", inspected.sha256)
        assertEquals(site, inspected.site)
        assertTrue(runCatching { LabRuntime.inspect(site, bytes.copyOf().apply { this[lastIndex] = (this[lastIndex].toInt() xor 1).toByte() }) }.isFailure)
        assertTrue(runCatching { LabRuntime.inspect(site, "<html>owned error</html>".toByteArray()) }.isFailure)
        assertTrue(runCatching { LabRuntime.inspect(site.copy(runtime = "http://127.0.0.1/private"), bytes) }.isFailure)
        assertEquals("https://example.org/next", LabRuntime.redirect("http://example.org/start", "https://example.org/next", 0))
        assertTrue(runCatching { LabRuntime.redirect("https://example.org/start", "http://example.org/next", 0) }.isFailure)
        assertTrue(runCatching { LabRuntime.redirect("http://example.org/start", "/next", 5) }.isFailure)
        for (address in listOf("127.0.0.1", "192.168.1.100", "::1", "fc00::1", "169.254.169.254"))
            assertTrue(runCatching { LabRuntime.publicAddresses(listOf(java.net.InetAddress.getByName(address))) }.isFailure)
    }
}
