package com.freedesk.tv

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Requires an Android device; JVM test success does not stand in for these database checks. */
@RunWith(AndroidJUnit4::class)
class SourceBatchPersistenceTest {
    @Test fun batchUndoAndCancelledSummarySurviveDatabaseReopen() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "source-batch-${System.nanoTime()}.db"
        val source = Source("owned", "Owned", "https://example.org/api", 1)
        try {
            LibraryStore(context, name).use { store ->
                store.saveSources(listOf(source)); store.startSourceBatch(1)
                store.recordSourceBatch(SourceCheckResult(source, SourceCheckState.UNSUPPORTED))
                store.finishSourceBatch(false)
                assertEquals(1, store.setSourcesEnabled(listOf(source), false).size)
            }
            LibraryStore(context, name).use { store ->
                assertFalse(store.source(source.id)!!.enabled)
                assertEquals(1, store.sourceBatchUndo().size)
                assertEquals(1, store.setSourcesEnabled(store.sourceBatchUndo(), true).size)
                assertTrue(store.source(source.id)!!.enabled)
                assertTrue(store.sourceBatchUndo().isEmpty())
                assertEquals(1, store.sourceBatchProgress()!!.completed)
            }
        } finally { context.deleteDatabase(name) }
    }
    @Test fun changedConfigurationIsNeverReenabledFromOldUndo() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "source-batch-${System.nanoTime()}.db"
        try {
            LibraryStore(context, name).use { store ->
                val source = Source("owned", "Owned", "https://example.org/api", 1)
                store.saveSources(listOf(source)); store.setSourcesEnabled(listOf(source), false)
                val current = store.source(source.id)!!.copy(url = "https://changed.example/api")
                store.saveSources(listOf(current))
                assertTrue(store.sourceBatchUndo().isEmpty())
                assertFalse(store.source(source.id)!!.enabled)
            }
        } finally { context.deleteDatabase(name) }
    }
    @Test fun interruptedTaskIsReportedAndNeverAutomaticallyResumes() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "source-batch-${System.nanoTime()}.db"
        try {
            LibraryStore(context, name).use { it.startSourceBatch(10) }
            LibraryStore(context, name).use {
                val restored = it.sourceBatchProgress()!!
                assertFalse(restored.running); assertTrue(restored.cancelled); assertEquals(10, restored.total)
            }
        } finally { context.deleteDatabase(name) }
    }
}
