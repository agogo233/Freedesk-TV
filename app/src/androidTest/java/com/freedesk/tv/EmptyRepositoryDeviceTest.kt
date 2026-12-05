package com.freedesk.tv

import androidx.test.platform.app.InstrumentationRegistry
import android.content.ContentValues
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File

class EmptyRepositoryDeviceTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private fun approve(source: Source) = source.copy(runtimeSha256 = "a".repeat(64), runtimeConfigDigest = source.configDigest, runtimeApprovedAt = 77, webParseApproved = true)

    @Test fun emptyMetadataRemainsSelectableCurrentRevisionRebuildsAndLastDeleteLeavesNoScope() {
        val name = "owned-empty-repository.db"; context.deleteDatabase(name)
        val store = LibraryStore(context, name); val origin = "https://example.org/owned-empty.json"
        val raw = """{"sites":[{"key":"own","name":"自有空仓站","type":3,"api":"csp_Own"}]}"""
        try {
            val parsed = CatalogParser.import(raw, origin); store.commitImport(parsed, "自有", raw)
            val source = approve(parsed.sources.single()); store.saveSources(listOf(source)); store.deleteSource(source.id)
            assertEquals(LibraryStore.RepositoryChoice(origin, 0, 1), store.repositoryChoices().single())
            assertEquals(origin, store.preferredRepository())
            val legacy = Source("owned-legacy-choice", "自有旧来源", "https://example.org/legacy", 1)
            store.saveSources(listOf(legacy))
            assertEquals("", store.preferredRepository()); assertEquals(2, store.repositoryChoices().size)
            store.deleteSource(legacy.id)
            val plan = store.previewRevisionRestore(origin, 1)
            assertTrue(plan.preview.revisionDiff.any { it.startsWith("新增站点") && it.contains(source.name) })
            assertEquals(2, store.restoreRevision(plan).revision)
            assertFalse(store.source(source.id)!!.runtimeApproved); assertFalse(store.source(source.id)!!.webParseApproved)
            assertTrue(runCatching { store.previewRevisionRestore(origin, 2) }.exceptionOrNull()!!.message.orEmpty().contains("一致"))
            store.deleteRepository(store.previewRepositoryDeletion(origin)!!)
            assertTrue(store.repositoryChoices().isEmpty()); assertNull(store.preferredRepository())
            val stub = "https://example.org/owned-empty-stub"
            store.writableDatabase.insertOrThrow("repositories", null, ContentValues().apply {
                put("repository_id", stableId(stub)); put("origin", stub); put("name", "自有空元数据"); put("updated", 1)
            })
            assertEquals(0, store.repositoryChoices().single().sources)
            val deletion = store.previewRepositoryDeletion(stub)!!
            assertEquals(0, deletion.sources); assertEquals(0, deletion.snapshots)
            assertTrue(store.deleteRepository(deletion).isEmpty())
            assertTrue(store.repositoryChoices().isEmpty()); assertNull(store.preferredRepository())
            File(context.filesDir, "empty-repository-contract.json").writeText(JSONObject().put("status", "passed")
                .put("emptyMetadataListedAndDefaultedWhenNoContentRemains", true).put("legacySourcesIncludedAndNonEmptyPreferred", true)
                .put("currentRevisionAddsMissingSitesAsNewRevision", true).put("missingHistoricalApprovalNotInherited", true)
                .put("noChangeReapplyRejected", true).put("lastRepositoryAndZeroRevisionStubDeleteLeavesNoScope", true)
                .put("thirdPartyCodeExecuted", false).toString(2))
        } finally { store.close(); context.deleteDatabase(name) }
    }

    @Test fun partialCurrentRevisionReapplyPreservesMatchingCurrentApprovalAndOverrides() {
        val name = "owned-partial-reapply.db"; context.deleteDatabase(name)
        val store = LibraryStore(context, name); val origin = "https://example.org/owned-partial.json"
        val raw = """{"sites":[{"key":"keep","name":"自有保留","type":3,"api":"csp_Keep"},{"key":"gone","name":"自有缺失","type":3,"api":"csp_Gone"}]}"""
        try {
            val parsed = CatalogParser.import(raw, origin); store.commitImport(parsed, "自有", raw)
            val keep = approve(parsed.sources.first()).copy(enabled = false)
            val gone = approve(parsed.sources.last()); store.saveSources(listOf(keep, gone)); store.deleteSource(gone.id)
            val plan = store.previewRevisionRestore(origin, 1)
            assertEquals(1, plan.preview.revisionDiff.count { it.startsWith("新增站点") })
            assertTrue(plan.preview.revisionDiff.none { it.contains("没有站点变化") })
            store.restoreRevision(plan)
            assertTrue(store.source(keep.id)!!.runtimeApproved); assertTrue(store.source(keep.id)!!.webParseApproved)
            assertFalse(store.source(keep.id)!!.enabled); assertFalse(store.source(gone.id)!!.runtimeApproved)
            assertTrue(runCatching { store.previewRevisionRestore(origin, 2) }.isFailure)
            File(context.filesDir, "partial-revision-reapply.json").writeText(JSONObject().put("status", "passed")
                .put("diffUsesActualSavedSites", true).put("unchangedCurrentApprovalAndDisabledStatePreserved", true)
                .put("restoredMissingSourceRequiresFreshApproval", true).put("noDuplicateNoopRevision", true)
                .put("thirdPartyCodeExecuted", false).toString(2))
        } finally { store.close(); context.deleteDatabase(name) }
    }
}
