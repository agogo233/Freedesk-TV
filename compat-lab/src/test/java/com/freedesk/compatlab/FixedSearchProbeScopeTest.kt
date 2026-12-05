package com.freedesk.compatlab

import org.junit.Assert.*
import org.junit.Test

class FixedSearchProbeScopeTest {
    @Test fun diagnosticHookRequiresEveryAuthorizedIdentityFieldAndExactKeyword() {
        val site = LabSite("独播影视", "独播影视", "com.github.catvod.spider.Duboku", "http://47.120.41.246:8025/vip/jar/lubin.php", "",
            "cffab365e4351b52cb6c733b5e18d5b9ea39b0ba89b68c1b1a7fb5f0d5adf934")
        val prepared = LabRuntime.Prepared(site, byteArrayOf(), "bbf12b041cafe5203221ab7ed985fe859ea726cd67bb1b09e8bfbfec62edec68")
        val keyword = "斯图尔特未能拯救世界"
        assertTrue(FixedSearchProbe.matches(prepared, keyword))
        assertFalse(FixedSearchProbe.matches(prepared, "other keyword"))
        for (changed in listOf(site.copy(key = "other"), site.copy(className = "other"), site.copy(runtime = "https://example.org/other"), site.copy(configHash = "changed")))
            assertFalse(FixedSearchProbe.matches(prepared.copy(site = changed), keyword))
        assertFalse(FixedSearchProbe.matches(prepared.copy(sha256 = "changed"), keyword))
        // This is the identity matcher only; install additionally hashes the complete bytes before reflection.
    }
}
