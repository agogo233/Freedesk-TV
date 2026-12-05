package com.freedesk.tv

import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File

class RestrictedProfileDeviceTest {
    @Test fun ownedProfileUsesRestrictedLoaderInsideActualSourceProcessAndConfigurationChangesRevokeIt() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val app = context.applicationContext as FreedeskApplication
        val raw = Source("owned-restricted-main", "自有受限档案", "csp_FreedeskBoundaryFixture", 3,
            siteKey = "owned-restricted", spider = "https://example.org/owned-boundary.jar")
        val bytes = instrumentation.context.assets.open("owned-boundary-runtime.jar").use { it.readBytes() }
        val artifacts = RuntimeArtifacts(context)
        val inspection = artifacts.stage(raw, bytes)
        assertEquals(RestrictedDexProfiles.OWNED, inspection.restrictedDexProfile)
        val source = raw.copy(runtimeSha256 = inspection.sha256, runtimeConfigDigest = raw.configDigest, runtimeApprovedAt = System.currentTimeMillis())
        app.library.saveSources(listOf(source))
        fun row(text: String) = JSONObject(text).getJSONArray("list").getJSONObject(0)
        try {
            val first = row(app.sourceRuntime.call(source, "home"))
            assertEquals("owned:7", first.getString("vod_name"))
            val pid = first.getString("vod_remarks").substringBefore(':').toInt()
            assertNotEquals(android.os.Process.myPid(), pid)
            assertTrue(first.getString("vod_remarks").endsWith(":not-loaded"))
            for (key in listOf("direct", "reflected")) {
                val failure = runCatching { app.sourceRuntime.call(source, "search", JSONObject().put("query", key)) }.exceptionOrNull()
                assertTrue("Expected typed profile failure", failure?.message.orEmpty().startsWith("来源执行失败"))
                val after = row(app.sourceRuntime.call(source, "home"))
                assertEquals("$pid:not-loaded", after.getString("vod_remarks"))
            }
            val changed = source.copy(siteConfig = """{"changed":true}""")
            app.library.saveSources(listOf(changed)); assertFalse(app.library.source(source.id)!!.runtimeApproved)
            assertTrue(runCatching { app.sourceRuntime.call(source, "home") }.isFailure)
            File(context.filesDir, "restricted-profile-source.json").writeText(JSONObject().put("status", "passed").put("sourcePid", pid)
                .put("samePidAfterDeniedCalls", true).put("excludedInitializerRan", false).put("configChangeInvalidatesApproval", true)
                .put("thirdPartyCodeExecuted", false).toString(2))
        } finally {
            app.sourceRuntime.reset(); app.library.deleteSource(source.id); artifacts.file(inspection.sha256).delete()
        }
    }
}
