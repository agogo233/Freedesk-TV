package com.freedesk.tv

import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File

class RevisionRestoreDeviceTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val raw1 = """{"spider":"https://example.org/owned.jar","sites":[{"key":"change","name":"自有变化站","type":3,"api":"csp_Change","ext":"old"},{"key":"keep","name":"自有不变站","type":3,"api":"csp_Keep"},{"key":"gone","name":"自有旧资源","type":1,"api":"https://example.org/gone"}],"urls":[{"name":"自有引用","url":"https://example.org/child.json"}]}"""
    private val raw2 = """{"spider":"https://example.org/owned.jar","sites":[{"key":"change","name":"自有变化站","type":3,"api":"csp_Change","ext":"new"},{"key":"keep","name":"自有不变站","type":3,"api":"csp_Keep"},{"key":"added","name":"自有新资源","type":1,"api":"https://example.org/added"}]}"""
    private fun approve(source: Source) = source.copy(runtimeSha256 = "a".repeat(64), runtimeConfigDigest = source.configDigest, runtimeApprovedAt = 77, webParseApproved = true)

    @Test fun restorePublishesNewRevisionAndKeepsOnlyStillMatchingCurrentApprovals() {
        val name = "owned-revision-restore.db"; context.deleteDatabase(name)
        val store = LibraryStore(context, name); val origin = "https://example.org/owned-restore.json"
        try {
            val first = CatalogParser.import(raw1, origin); store.commitImport(first, "自有", raw1)
            store.saveSources(first.sources.filter { it.kind == 3 }.map(::approve))
            val old = first.sources.single { it.siteKey == "gone" }
            val media = Media("owned-revision-favorite", old.id, "own", "自有旧收藏")
            store.favorite(media, true); store.saveHistory(media, "1", 1234, 9000)
            val next = CatalogParser.import(raw2, origin); store.commitImport(next, "自有", raw2)
            val current = next.sources.filter { it.kind == 3 }.map { approve(it).copy(enabled = it.siteKey != "keep") }
            store.saveSources(current)
            val other = approve(CatalogParser.import(raw2, "https://example.org/other-restore.json").sources.first())
            store.saveSources(listOf(other))
            val plan = store.previewRevisionRestore(origin, 1)
            assertEquals(2, store.activeRevision(origin)); assertEquals(1, plan.preview.warehouses.size)
            assertTrue(plan.preview.warnings.any { it.contains("不自动打开子仓") })
            val result = store.restoreRevision(plan)
            assertEquals(3, result.revision); assertTrue(result.invalidateRuntime)
            assertEquals(raw1, store.readSnapshot(origin, 3)!!.raw); assertEquals(raw1, store.readSnapshot(origin, 1)!!.raw)
            assertEquals(origin, store.readSnapshot(origin, 3)!!.base)
            assertFalse(store.source(first.sources.single { it.siteKey == "change" }.id)!!.runtimeApproved)
            assertFalse(store.source(first.sources.single { it.siteKey == "change" }.id)!!.webParseApproved)
            val keep = store.source(first.sources.single { it.siteKey == "keep" }.id)!!
            assertTrue(keep.runtimeApproved); assertTrue(keep.webParseApproved); assertFalse(keep.enabled)
            assertNotNull(store.source(old.id)); assertNull(store.source(next.sources.single { it.siteKey == "added" }.id))
            assertEquals(1234L, store.history().single().position); assertEquals(old.id, store.favorites().single().sourceId)
            assertEquals(other.json().toString(), store.source(other.id)!!.json().toString())
            for (i in 4..6) assertEquals(i, store.commitImport(next, "自有", raw2).revision)
            assertEquals(listOf(6,5,4,3,2), store.revisionHistory(origin).entries.map { it.revision })
            assertTrue(runCatching { store.previewRevisionRestore(origin, 1) }.isFailure)
            File(context.filesDir, "revision-restore-contract.json").writeText(JSONObject().put("status", "passed")
                .put("restoreCreatesNewRevisionWithoutRewindingCounter", true).put("originalRawAndChildReferencesPreserved", true)
                .put("historicalApprovalNotResurrected", true).put("unchangedCurrentApprovalAndDisabledStateKept", true)
                .put("favoritesHistoryAndOtherRepositoryPreserved", true).put("latestFiveRetentionApplied", true)
                .put("thirdPartyCodeExecuted", false).toString(2))
        } finally { store.close(); context.deleteDatabase(name) }
    }

    @Test fun staleApprovalOrTargetBaseIsRejectedAndSnapshotFailureRollsBackRestore() {
        val name = "owned-revision-restore-failure.db"; context.deleteDatabase(name)
        val store = LibraryStore(context, name); val origin = "https://example.org/owned-restore-failure.json"
        try {
            store.commitImport(CatalogParser.import(raw1, origin), "自有", raw1)
            val next = CatalogParser.import(raw2, origin); store.commitImport(next, "自有", raw2)
            val source = approve(next.sources.first()); store.saveSources(listOf(source))
            val stale = store.previewRevisionRestore(origin, 1)
            store.saveSources(listOf(source.copy(runtimeApprovedAt = 78)))
            assertTrue(runCatching { store.restoreRevision(stale) }.isFailure)
            val target = store.previewRevisionRestore(origin, 1)
            store.writableDatabase.execSQL("UPDATE config_snapshots SET base='https://example.org/changed-base.json' WHERE repository_id=? AND revision=1", arrayOf(stableId(origin)))
            assertTrue(runCatching { store.restoreRevision(target) }.isFailure)
            store.writableDatabase.execSQL("UPDATE config_snapshots SET base=? WHERE repository_id=? AND revision=1", arrayOf(origin, stableId(origin)))
            val plan = store.previewRevisionRestore(origin, 1)
            val before = store.sources().map { it.json().toString() }
            store.writableDatabase.execSQL("CREATE TEMP TRIGGER owned_restore_abort BEFORE INSERT ON config_snapshots BEGIN SELECT RAISE(ABORT,'owned restore rollback'); END")
            assertTrue(runCatching { store.restoreRevision(plan) }.isFailure)
            assertEquals(2, store.activeRevision(origin)); assertEquals(before, store.sources().map { it.json().toString() })
            store.writableDatabase.execSQL("DROP TRIGGER owned_restore_abort")
            assertEquals(3, store.restoreRevision(plan).revision)
            store.writableDatabase.execSQL("UPDATE config_snapshots SET base='' WHERE repository_id=? AND revision=2", arrayOf(stableId(origin)))
            assertTrue(store.revisionHistory(origin).entries.single { it.revision == 2 }.issue.isNotBlank())
            assertTrue(runCatching { store.previewRevisionRestore(origin, 2) }.isFailure)
            assertTrue(runCatching { store.previewRevisionRestore(origin, 3) }.isFailure)
            File(context.filesDir, "revision-restore-failure.json").writeText(JSONObject().put("status", "passed")
                .put("approvalAndTargetMetadataChangesInvalidatePreview", true).put("restoreFailureAtomic", true)
                .put("retrySucceeds", true).put("unknownBaseAndCurrentRevisionNotRestorable", true)
                .put("thirdPartyCodeExecuted", false).toString(2))
        } finally { store.close(); context.deleteDatabase(name) }
    }
}
