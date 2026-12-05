package com.freedesk.tv

import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File

class WarehouseDirectoryDeviceTest {
    private val context get()=InstrumentationRegistry.getInstrumentation().targetContext
    private fun proof(name:String, value:JSONObject) { File(context.filesDir,name).writeText(value.put("status","passed").put("thirdPartyCodeExecuted",false).toString(2)) }
    @Test fun pureDirectoryPersistsBaseReferencesRevisionsAndDeleteKeepsSavedChild() {
        val name="owned-warehouse-directory.db"; context.deleteDatabase(name); val store=LibraryStore(context,name)
        val origin="https://example.org/owned-root.json"; val base="https://example.org/redirected/root.json"
        val raw="""{"urls":[{"name":"自有甲","url":"../a.json"},{"name":"自有乙","url":"../b.json"}]}"""
        val newer="""{"urls":[{"name":"自有乙","url":"../b.json"},{"name":"自有丙","url":"../c.json"}]}"""
        try {
            val parsed=CatalogParser.import(raw,origin,base); assertTrue(parsed.sources.isEmpty())
            assertEquals(1,store.commitImport(parsed,"自有父目录",raw).revision)
            assertEquals(2,store.repositoryChoices().single().warehouses); assertEquals(origin,store.preferredRepository())
            assertEquals(base,store.readSnapshot(origin,1)!!.base)
            val childRaw="""{"sites":[{"key":"owned","name":"自有子仓站","type":3,"api":"csp_Own"}]}"""
            val childOrigin=parsed.warehouses.first().second; val child=CatalogParser.import(childRaw,childOrigin)
            store.commitImport(child,"子仓",childRaw)
            val approved=child.sources.single().let { it.copy(runtimeSha256="a".repeat(64),runtimeConfigDigest=it.configDigest,runtimeApprovedAt=7) }
            store.saveSources(listOf(approved)); val media=Media("owned-directory-history",approved.id,"own","自有旧资料")
            store.favorite(media,true); store.saveHistory(media,"1",1234,9000)
            val next=CatalogParser.import(newer,origin,base)
            val diff=store.snapshotDiff(origin,next.sources,newWarehouses=next.warehouses)
            assertTrue(diff.any { it.contains("新增子仓引用 自有丙") }); assertTrue(diff.any { it.contains("移除子仓引用 自有甲") })
            assertEquals(2,store.commitImport(next,"",newer).revision)
            store.readableDatabase.rawQuery("SELECT name FROM repositories WHERE repository_id=?",arrayOf(stableId(origin))).use { assertTrue(it.moveToFirst());assertEquals("自有父目录",it.getString(0)) }
            val restore=store.previewRevisionRestore(origin,1); assertEquals(2,restore.preview.warehouses.size)
            assertEquals(3,store.restoreRevision(restore).revision)
            assertEquals(raw,store.readSnapshot(origin,3)!!.raw); assertEquals(base,store.readSnapshot(origin,3)!!.base)
            assertEquals(2,store.repositoryChoices().first { it.origin==origin }.warehouses)
            assertTrue(runCatching { store.previewRevisionRestore(origin,3) }.isFailure)
            val reversed=parsed.warehouses.reversed()
            assertTrue(store.snapshotDiff(origin,emptyList(),newWarehouses=reversed).any { it.contains("排列已变化") })
            store.deleteRepository(store.previewRepositoryDeletion(origin)!!)
            assertEquals(childOrigin,store.repositoryChoices().single().origin); assertEquals(approved,store.source(approved.id))
            assertEquals(1234L,store.history().single().position); assertEquals(media,store.favorites().single())
            proof("warehouse-directory-contract.json",JSONObject().put("pureDirectoryHasVerifiedSnapshotAndBase",true)
                .put("childChangesAndOrderHaveDiff",true).put("olderDirectoryRestoresAsNewRevision",true)
                .put("parentDeleteKeepsChildApprovalHistoryFavorites",true).put("databaseVersion",12))
        } finally { store.close(); context.deleteDatabase(name) }
    }
    @Test fun leafToDirectoryReplacementRollsBackAndBudgetFailureDoesNotWrite() {
        val name="owned-warehouse-rollback.db"; context.deleteDatabase(name); val store=LibraryStore(context,name)
        val origin="https://example.org/owned-replace-root.json"
        val leaf="""{"sites":[{"key":"owned","name":"自有待替换","type":3,"api":"csp_Own"}]}"""
        val raw="""{"urls":[{"name":"自有引用","url":"https://example.org/child.json"}]}"""
        try {
            val before=CatalogParser.import(leaf,origin); store.commitImport(before,"自有",leaf)
            val approved=before.sources.single().let { it.copy(runtimeSha256="a".repeat(64),runtimeConfigDigest=it.configDigest,runtimeApprovedAt=9) }
            store.saveSources(listOf(approved)); val next=CatalogParser.import(raw,origin)
            store.writableDatabase.execSQL("CREATE TRIGGER owned_directory_failure BEFORE INSERT ON config_snapshots BEGIN SELECT RAISE(ABORT,'owned failure'); END")
            assertTrue(runCatching { store.commitImport(next,"自有",raw) }.isFailure)
            assertEquals(approved,store.source(approved.id)); assertEquals(1,store.activeRevision(origin)); assertEquals(0,store.repositoryChoices().single().warehouses)
            store.writableDatabase.execSQL("DROP TRIGGER owned_directory_failure")
            val committed=store.commitImport(next,"自有",raw); assertEquals(1,committed.removed); assertTrue(committed.invalidateRuntime)
            assertNull(store.source(approved.id)); assertEquals(1,store.repositoryChoices().single().warehouses)
            val oversized="""{"urls":[${(1..21).joinToString(",") { """{"name":"自有$it","url":"https://example.org/$it.json"}""" }}]}"""
            assertTrue(runCatching { CatalogParser.import(oversized,origin) }.isFailure); assertEquals(2,store.activeRevision(origin))
            proof("warehouse-directory-rollback.json",JSONObject().put("sourceAndSnapshotReplacementAtomic",true)
                .put("successfulReplacementInvalidatesRemovedRuntime",true).put("twentyWarehouseBudgetPreserved",true))
        } finally { store.close(); context.deleteDatabase(name) }
    }
}
