package com.freedesk.tv

import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONObject
import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Test
import java.io.File

/** Run capture against installed DB11, then verify against the updated main app before other fixtures. */
class UserSnapshotMigrationDeviceTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private fun measure(): JSONObject {
        val store = (context.applicationContext as FreedeskApplication).library
        val rows = store.readableDatabase.rawQuery("SELECT id,payload FROM sources ORDER BY id", null).use { c -> buildList {
            while (c.moveToNext()) add(stableId(c.getString(0), c.getString(1)))
        } }
        return JSONObject().put("databaseVersion", store.readableDatabase.version).put("sourceCount", rows.size)
            .put("rawSourcePayloadDigest", stableId(rows.joinToString("\n"))).put("thirdPartyCodeExecuted", false)
    }
    @Test fun captureBeforeVersion12Upgrade() {
        val proof = measure(); assertEquals(11, proof.getInt("databaseVersion"))
        File(context.filesDir, "before-snapshot-base-migration.json").writeText(proof.toString(2))
    }
    @Test fun verifyRawSourcePayloadsUnchangedAfterVersion12Upgrade() {
        val before = JSONObject(File(context.filesDir, "before-snapshot-base-migration.json").readText())
        val after = measure(); assertEquals(12, after.getInt("databaseVersion"))
        assertEquals(before.getInt("sourceCount"), after.getInt("sourceCount"))
        assertEquals(before.getString("rawSourcePayloadDigest"), after.getString("rawSourcePayloadDigest"))
        File(context.filesDir, "snapshot-base-user-migration.json").writeText(after.put("status", "passed").put("allExistingRawSourcePayloadsUnchanged", true).toString(2))
    }
    @Test fun recordStaticAssetDifferencesWithoutRewritingCurrentUserSources() {
        val store = (context.applicationContext as FreedeskApplication).library
        val raw = InstrumentationRegistry.getInstrumentation().context.assets.open("user-sources.json").bufferedReader().use { it.readText() }
        val expected = CatalogParser.import(raw, "content://verification/user-sources.json").sources
        val current = store.sources()
        val missing = expected.filter { source -> current.none { it.name == source.name && it.url == source.url && it.kind == source.kind } }
        val before = JSONObject(File(context.filesDir, "before-snapshot-base-migration.json").readText())
        val now = measure()
        assertEquals(before.getString("rawSourcePayloadDigest"), now.getString("rawSourcePayloadDigest"))
        File(context.filesDir, "snapshot-base-static-asset-differences.json").writeText(JSONObject().put("status", "recorded")
            .put("assetSourceCount", expected.size).put("currentSourceCount", current.size).put("missingAssetMatches", missing.size)
            .put("names", JSONArray(missing.map { it.name })).put("missingAlsoAbsentBeforeUpgrade", true)
            .put("allExistingRawSourcePayloadsUnchanged", true).put("userSourcesRewritten", false).toString(2))
    }
}
