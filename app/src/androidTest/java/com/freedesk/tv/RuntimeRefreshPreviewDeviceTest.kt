package com.freedesk.tv

import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import org.json.JSONObject
import java.io.File

class RuntimeRefreshPreviewDeviceTest {
    @Test fun rootReferenceChangeIsVisibleBeforeSavingAndInvalidatesOnlyAfterCommitWithoutLosingMediaRecords() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val db = "owned-root-refresh.db"; context.deleteDatabase(db); val store = LibraryStore(context, db)
        val origin = "https://example.org/owned/config.json"
        val old = """{"spider":"./old.jar?token=DO_NOT_DISPLAY_PRIVATE;md5;11111111111111111111111111111111","sites":[{"key":"owned","name":"自有动态站点","type":3,"api":"csp_Owned"}]}"""
        val next = old.replace("old.jar", "new.jar").replace("11111111111111111111111111111111", "22222222222222222222222222222222")
        try {
            val first = CatalogParser.import(old, origin); store.commitImport(first, "自有", old)
            val source = store.source(first.sources.single().id)!!.let { it.copy(runtimeSha256 = "a".repeat(64), runtimeConfigDigest = it.configDigest, runtimeApprovedAt = 123, webParseApproved = true) }; store.saveSources(listOf(source))
            val media = Media("owned-root-history", source.id, "opaque", "自有收藏", lines = listOf(PlayLine("owned", listOf(Episode("1", "opaque")))))
            store.favorite(media, true); store.saveHistory(media, "1", 1234, 9000)
            val preview = CatalogParser.import(next, origin); val diff = store.snapshotDiff(origin, preview.sources, newRaw = next)
            assertTrue(diff.any { it.contains("运行包引用已变化") && it.contains("旧批准不会沿用") }); assertFalse(diff.joinToString().contains("DO_NOT_DISPLAY_PRIVATE"))
            assertTrue(store.source(source.id)!!.runtimeApproved); assertTrue(store.source(source.id)!!.webParseApproved); assertEquals(1, store.activeRevision(origin))
            val committed = store.commitImport(preview, "自有", next); assertTrue(committed.invalidateRuntime); assertEquals(2, committed.revision)
            assertFalse(store.source(source.id)!!.runtimeApproved); assertFalse(store.source(source.id)!!.webParseApproved); assertEquals("", store.source(source.id)!!.runtimeSha256)
            assertEquals(1234L, store.history().single().position); assertEquals(source.id, store.favorites().single().sourceId)
            store.restoreRevision(store.previewRevisionRestore(origin, 1)); assertFalse(store.source(source.id)!!.runtimeApproved)
            File(context.filesDir, "runtime-refresh-preview.json").writeText(JSONObject().put("status", "passed").put("rootChangeVisibleBeforeSaving", true).put("previewDoesNotMutateApproval", true)
                .put("commitInvalidatesChangedRoot", true).put("restoreDoesNotResurrectOldApproval", true).put("favoritesHistoryPreserved", true).put("noTokenInDiff", true).put("thirdPartyCodeExecuted", false).toString(2))
        } finally { store.close(); context.deleteDatabase(db) }
    }
}
