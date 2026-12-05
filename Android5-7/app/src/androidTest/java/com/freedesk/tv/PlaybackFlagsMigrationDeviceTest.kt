package com.freedesk.tv

import android.content.ContentValues
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.util.UUID

class PlaybackFlagsMigrationDeviceTest {
    @Test fun upgradeRecoversOnlyMatchingSnapshotKeepsEmptyApprovalAndPreservesUnknownPayload() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "owned-flags-migration-${UUID.randomUUID()}.db"
        val origin = "https://example.org/owned-flags-migration.json"
        val raw = """{"spider":"https://example.org/owned.jar","flags":["qq","youku"],"sites":[{"key":"own","type":3,"api":"csp_Owned"}]}"""
        val imported = CatalogParser.import(raw, origin).sources.single()
        val legacy = imported.copy(id = stableId(origin, imported.url), siteKey = "", vipFlags = emptyList())
        fun approve(source: Source) = source.copy(runtimeSha256 = "a".repeat(64), runtimeConfigDigest = source.configDigest, runtimeApprovedAt = 1, webParseApproved = true)
        var store: LibraryStore? = null
        try {
            store = LibraryStore(context, name)
            store.saveSnapshot(origin, "自有", raw)
            val emptyOrigin = "https://example.org/owned-empty-migration.json"
            val emptyRaw = raw.replace("[\"qq\",\"youku\"]", "[]")
            val empty = approve(CatalogParser.import(emptyRaw, emptyOrigin).sources.single())
            store.saveSnapshot(emptyOrigin, "自有空标识", emptyRaw)
            val unmatched = approve(legacy.copy(id = "owned-unmatched", siteConfig = """{"key":"own","ext":"changed"}"""))
            val badOrigin = "https://example.org/owned-bad-snapshot.json"
            val bad = approve(CatalogParser.import(raw, badOrigin).sources.single().copy(vipFlags = emptyList()))
            store.saveSnapshot(badOrigin, "自有损坏快照", raw)
            store.writableDatabase.execSQL("UPDATE config_snapshots SET digest='invalid' WHERE repository_id=?", arrayOf(stableId(badOrigin)))
            for (source in listOf(approve(legacy), empty, unmatched, bad)) {
                val payload = source.json().apply { remove("vipFlags"); put("ownedUnknownMetadata", JSONObject().put("keep", 7)) }
                store.writableDatabase.insert("sources", null, ContentValues().apply { put("id", source.id); put("payload", payload.toString()) })
            }
            store.prepareLegacySchema(10); store.close()
            store = LibraryStore(context, name)
            assertEquals(13, store.readableDatabase.version)
            val restored = store.source(legacy.id)!!
            assertEquals(listOf("qq", "youku"), restored.vipFlags)
            assertFalse(restored.runtimeApproved); assertEquals("", restored.runtimeSha256); assertFalse(restored.webParseApproved)
            assertTrue(store.source(empty.id)!!.runtimeApproved)
            assertEquals(empty.configDigest, store.source(empty.id)!!.configDigest)
            assertTrue(store.source(unmatched.id)!!.runtimeApproved); assertTrue(store.source(unmatched.id)!!.vipFlags.isEmpty())
            assertTrue(store.source(bad.id)!!.runtimeApproved); assertTrue(store.source(bad.id)!!.vipFlags.isEmpty())
            val persisted = store.readableDatabase.rawQuery("SELECT payload FROM sources WHERE id=?", arrayOf(legacy.id)).use { it.moveToFirst(); JSONObject(it.getString(0)) }
            assertEquals(7, persisted.getJSONObject("ownedUnknownMetadata").getInt("keep"))
            val changed = CatalogParser.import(raw.replace("\"youku\"", "\"changed\""), origin).sources
            assertTrue(store.snapshotDiff(origin, changed).any { it.startsWith("更新站点") })
        } finally { store?.close(); context.deleteDatabase(name) }
    }
}
