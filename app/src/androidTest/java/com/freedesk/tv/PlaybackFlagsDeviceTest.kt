package com.freedesk.tv

import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File

class PlaybackFlagsDeviceTest {
    @Test fun importedFlagsReachDexAndJsPlayerAndChangesInvalidateApproval() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val app = context.applicationContext as FreedeskApplication
        val runtime = RuntimeArtifacts(context)
        val flags = listOf("qq", "youku", "原创线路")
        val config = JSONObject().put("flags", JSONArray(flags)).put("spider", "https://example.org/owned-flags.jar")
            .put("sites", JSONArray().put(JSONObject().put("key", "dex").put("type", 3).put("api", "csp_FreedeskFlagsFixture"))
                .put(JSONObject().put("key", "js").put("type", 3).put("api", "https://example.org/owned-flags.js"))).toString()
        val sources = CatalogParser.import(config, "https://example.org/owned-flags-config.json").sources
        val script = """function play(flag,id,flags) { return {parse:0,jx:0,url:'https://example.org/owned.mp4',flagsSeen:flags}; }""".toByteArray()
        val approved = mutableListOf<Source>()
        try {
            for (original in sources) {
                val raw = original
                val bytes = if (raw.siteKey == "js") script else instrumentation.context.assets.open("owned-flags-runtime.jar").use { it.readBytes() }
                val inspection = runtime.stage(raw, bytes)
                val source = Source.from(raw.copy(runtimeSha256 = inspection.sha256, runtimeConfigDigest = raw.configDigest, runtimeApprovedAt = System.currentTimeMillis()).json())
                app.library.saveSources(listOf(source)); approved += source
                assertEquals(flags, app.library.source(source.id)!!.vipFlags)
                val args = JSONObject().put("line", "原创").put("url", "owned-id")
                val result = JSONObject(app.sourceRuntime.call(source, "player", args))
                assertEquals(flags, result.getJSONArray("flagsSeen").let { array -> (0 until array.length()).map(array::getString) })
                assertEquals("https://example.org/owned.mp4", result.getString("url"))
                app.library.saveSources(listOf(source.copy(vipFlags = listOf("changed"))))
                assertFalse(app.library.source(source.id)!!.runtimeApproved)
                assertTrue(runCatching { app.sourceRuntime.call(source, "player", args) }.isFailure)
            }
            File(context.filesDir, "playback-flags.json").writeText(JSONObject().put("status", "passed")
                .put("rootFlagsPersisted", true).put("dexPlayerFlags", true).put("jsThirdArgument", true)
                .put("flagsChangeInvalidatesApproval", true).put("mediaUrlOpened", false).put("thirdPartyCodeExecuted", false).toString(2))
        } finally {
            app.sourceRuntime.reset()
            approved.forEach { source -> app.library.deleteSource(source.id); runtime.file(source.runtimeSha256, RuntimeReference.from(source).profile).delete() }
        }
    }
}
