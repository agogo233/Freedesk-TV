package com.freedesk.tv

import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File

class RepositoryCommitDeviceTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private fun approved(source: Source) = source.copy(runtimeSha256 = "a".repeat(64), runtimeConfigDigest = source.configDigest,
        runtimeApprovedAt = 123, webParseApproved = true)

    @Test fun refreshRemovesOnlyDeclaredRepositoryAndInvalidatesChangedApprovals() {
        val name = "owned-repository-commit.db"; context.deleteDatabase(name)
        val store = LibraryStore(context, name)
        val origin = "https://example.org/owned-repo.json"
        val oldRaw = """{"sites":[{"key":"keep","name":"保留","type":3,"api":"csp_Keep"},{"key":"gone","name":"移除","type":3,"api":"csp_Gone"},{"key":"change","name":"更新","type":3,"api":"csp_Change","ext":"old"},{"key":"old-key","name":"同名","type":3,"api":"csp_Same"}]}"""
        val newRaw = """{"sites":[{"key":"keep","name":"保留","type":3,"api":"csp_Keep"},{"key":"change","name":"更新","type":3,"api":"csp_Change","ext":"new"},{"key":"new-key","name":"同名","type":3,"api":"csp_Same"}]}"""
        try {
            val first = CatalogParser.import(oldRaw, origin)
            assertEquals(1, store.commitImport(first, "自有", oldRaw).revision)
            val originals = first.sources.map(::approved)
            store.saveSources(originals.map { if (it.siteKey == "keep") it.copy(enabled = false) else it })
            val stale = approved(originals.first().copy(id = stableId(origin, "stale"), siteKey = "stale", name = "自有历史遗留"))
            store.saveSources(listOf(stale))
            val other = approved(CatalogParser.import(oldRaw, "https://example.org/other-repo.json").sources.first())
            store.saveSources(listOf(other))
            val gone = originals.single { it.siteKey == "gone" }
            val oldKey = originals.single { it.siteKey == "old-key" }
            val media = Media("owned-removed-favorite", gone.id, "own", "旧站收藏")
            val sameNameMedia = media.copy(id = "owned-same-name-history", sourceId = oldKey.id)
            store.favorite(media, true); store.saveHistory(media, "1", 1234, 9000); store.favorite(sameNameMedia, true)
            val next = CatalogParser.import(newRaw, origin)
            assertTrue(store.snapshotDiff(origin, next.sources).any { it.startsWith("移除站点") && it.contains("收藏与历史保留") })
            assertTrue(store.snapshotDiff(origin, next.sources).any { it.startsWith("处理遗留站点") && it.contains(stale.name) })
            val result = store.commitImport(next, "自有", newRaw)
            assertEquals(2, result.revision); assertEquals(3, result.removed); assertTrue(result.invalidateRuntime)
            assertNull(store.source(stale.id))
            assertNull(store.source(gone.id)); assertNull(store.source(oldKey.id))
            assertEquals(next.sources.map { it.id }.toSet(), store.sources().filter { it.origin == origin }.map { it.id }.toSet())
            val keep = store.source(next.sources.single { it.siteKey == "keep" }.id)!!
            assertFalse(keep.enabled); assertTrue(keep.runtimeApproved); assertTrue(keep.webParseApproved)
            val changed = store.source(next.sources.single { it.siteKey == "change" }.id)!!
            assertFalse(changed.runtimeApproved); assertFalse(changed.webParseApproved)
            assertFalse(store.source(next.sources.single { it.siteKey == "new-key" }.id)!!.runtimeApproved)
            assertEquals(other.json().toString(), store.source(other.id)!!.json().toString())
            assertEquals(gone.id, store.favorites().single { it.id == media.id }.sourceId)
            assertEquals(1234L, store.history().single { it.media.id == media.id }.position)
            assertEquals(oldKey.id, store.favorites().single { it.id == sameNameMedia.id }.sourceId)
            val raws = store.readableDatabase.rawQuery("SELECT raw FROM config_snapshots WHERE repository_id=? ORDER BY revision", arrayOf(stableId(origin))).use { c -> buildList { while (c.moveToNext()) add(c.getString(0)) } }
            assertEquals(listOf(oldRaw, newRaw), raws)
            File(context.filesDir, "repository-commit.json").writeText(JSONObject().put("status", "passed")
                .put("removedSourcesCannotRetainApproval", true).put("sameConfigurationPreservesDisabledAndApprovedState", true)
                .put("changedConfigurationRevokesBothApprovals", true).put("otherRepositoryUnchanged", true)
                .put("modernSameNameDifferentKeysNotMerged", true).put("removedFavoritesAndHistoryPreserved", true)
                .put("historicalLeftoversIncludedInPreviewAndRemoved", true)
                .put("originalRevisionBytesPreserved", true).put("thirdPartyCodeExecuted", false).toString(2))
        } finally { store.close(); context.deleteDatabase(name) }
    }

    @Test fun failedSnapshotRollsBackSiteRekeyAndLibraryChangesThenRetrySucceeds() {
        val name = "owned-repository-rollback.db"; context.deleteDatabase(name)
        val store = LibraryStore(context, name)
        val origin = "https://example.org/owned-legacy-repo.json"
        val raw = """{"sites":[{"key":"own","name":"自有旧身份","type":3,"api":"csp_Own"}]}"""
        try {
            val preview = CatalogParser.import(raw, origin)
            val current = preview.sources.single()
            val legacy = approved(current.copy(id = stableId(origin, current.url), siteKey = ""))
            val media = Media("owned-legacy-favorite", legacy.id, "own", "自有旧收藏")
            store.saveSources(listOf(legacy)); store.favorite(media, true)
            store.writableDatabase.execSQL("CREATE TEMP TRIGGER owned_abort_snapshot BEFORE INSERT ON config_snapshots BEGIN SELECT RAISE(ABORT,'owned rollback'); END")
            assertTrue(runCatching { store.commitImport(preview, "自有", raw) }.isFailure)
            assertEquals(legacy.json().toString(), store.source(legacy.id)!!.json().toString())
            assertNull(store.source(current.id)); assertEquals(0, store.activeRevision(origin))
            assertEquals(legacy.id, store.favorites().single().sourceId)
            store.writableDatabase.execSQL("DROP TRIGGER owned_abort_snapshot")
            val result = store.commitImport(preview, "自有", raw)
            assertEquals(1, result.revision); assertTrue(result.invalidateRuntime)
            assertNull(store.source(legacy.id)); assertFalse(store.source(current.id)!!.runtimeApproved)
            assertEquals(current.id, store.favorites().single().sourceId)
            File(context.filesDir, "repository-rollback.json").writeText(JSONObject().put("status", "passed")
                .put("siteRekeyAndFavoriteRollbackOnSnapshotFailure", true).put("noPartialRevision", true)
                .put("retryMigratesOnlyKnownLegacyIdentity", true).put("thirdPartyCodeExecuted", false).toString(2))
        } finally { store.close(); context.deleteDatabase(name) }
    }
}
